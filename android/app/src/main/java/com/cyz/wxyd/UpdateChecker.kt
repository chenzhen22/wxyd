package com.cyz.wxyd

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 原生升级检查：MainActivity.onCreate（冷启动）/ onResume（回前台）调用 [check]。
 *
 * 流程：带 WebView Cookie 调 `/api/app/version/check?code=` → 有新版弹窗
 * （强制：不可关闭、返回键退出；非强制：稍后 / 本版本不再提示）→
 * DownloadManager 匿名下载（断点续传由服务端 Range 支持）→ MD5 校验 → FileProvider 拉起安装器。
 *
 * 未登录（401）/ 网络失败 / 无新版 / 已忽略的版本 → 静默返回。
 * 见 docs/superpowers/specs/2026-11-10-apk-upgrade-design.md。
 */
object UpdateChecker {

    private val ORIGIN = Uri.parse(MainActivity.START_URL).let { "${it.scheme}://${it.host}" }
    private val main = Handler(Looper.getMainLooper())

    /** 下载中标记：下载期间重复 check 不再弹窗 */
    @Volatile private var downloading = false
    /** 5 秒内重复 check 跳过（onCreate 紧接 onResume 会连查两次） */
    @Volatile private var lastCheckAt = 0L

    fun check(activity: Activity) {
        val now = System.currentTimeMillis()
        if (downloading || now - lastCheckAt < 5_000) return
        lastCheckAt = now
        Thread {
            try {
                val conn = URL("$ORIGIN/api/app/version/check?code=${BuildConfig.VERSION_CODE}").openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                CookieManagerBridge.cookie().let { if (it != null) conn.setRequestProperty("Cookie", it) }
                if (conn.responseCode != 200) return@Thread
                val body = JSONObject(conn.inputStream.bufferedReader().readText())
                if (body.optString("errorCode") != "000000") return@Thread
                val update = body.optJSONObject("body") ?: return@Thread
                val versionCode = update.optInt("versionCode")
                if (versionCode <= BuildConfig.VERSION_CODE) return@Thread
                val force = update.optInt("force") == 1
                val versionName = update.optString("versionName")
                // 非强制且用户已勾选「本版本不再提示」→ 不弹
                if (!force && activity.getSharedPreferences("wxyd_ignored_update", Context.MODE_PRIVATE)
                        .getBoolean("ignored_$versionCode", false)) return@Thread
                val remark = update.optString("remark")
                val downloadUrl = update.optString("downloadUrl")
                val md5 = update.optString("md5")
                main.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    // 未知来源安装权限未授予 → 先跳设置页，下次触发再走升级流程
                    if (!activity.packageManager.canRequestPackageInstalls()) {
                        try {
                            activity.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}")))
                        } catch (_: Exception) {}
                        return@post
                    }
                    showUpdateDialog(activity, versionCode, versionName, force, remark, downloadUrl, md5)
                }
            } catch (_: Exception) {
                // 静默：网络失败/未登录下次触发再查
            }
        }.start()
    }

    private fun showUpdateDialog(
        activity: Activity, versionCode: Int, versionName: String, force: Boolean,
        remark: String, downloadUrl: String, md5: String,
    ) {
        val msg = "发现新版本 v$versionName${if (remark.isNotEmpty()) "\n\n$remark" else ""}"
        val builder = AlertDialog.Builder(activity)
            .setTitle(if (force) "强制更新" else "发现新版本")
            .setMessage(msg)
        if (force) {
            // 强制：不可取消 + 吃掉返回键，返回键 = 退出应用
            builder.setCancelable(false)
                .setPositiveButton("立即升级") { d, _ -> d.dismiss(); startDownload(activity, versionName, downloadUrl, md5) }
                .setNegativeButton("退出应用") { _, _ -> activity.finishAffinity() }
                .setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }
        } else {
            builder.setPositiveButton("立即升级") { d, _ -> d.dismiss(); startDownload(activity, versionName, downloadUrl, md5) }
                .setNegativeButton("稍后", null)
                .setNeutralButton("本版本不再提示") { d, _ ->
                    activity.getSharedPreferences("wxyd_ignored_update", Context.MODE_PRIVATE)
                        .edit().putBoolean("ignored_$versionCode", true).apply()
                    d.dismiss()
                }
        }
        builder.show()
    }

    private fun startDownload(activity: Activity, versionName: String, downloadUrl: String, md5: String) {
        downloading = true
        val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val req = DownloadManager.Request(Uri.parse(ORIGIN + downloadUrl)).apply {
            setTitle("小泽助手 $versionName")
            setMimeType("application/vnd.android.package-archive")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, "wxyd-$versionName.apk")
        }
        val downloadId = try { dm.enqueue(req) } catch (e: Exception) { downloading = false; return }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != downloadId) return
                downloading = false
                try { context.unregisterReceiver(this) } catch (_: Exception) {}
                val q = DownloadManager.Query().setFilterById(downloadId)
                dm.query(q).use { c ->
                    if (!c.moveToFirst()) return
                    when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            val uri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
                            val f = File(Uri.parse(uri).path ?: return)
                            if (md5.isNotEmpty() && md5(f) != md5) {
                                f.delete()
                                Toast.makeText(context, "安装包校验失败，已删除", Toast.LENGTH_LONG).show()
                                return
                            }
                            val contentUri = FileProviderBridge.uriForFile(context, f)
                            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(contentUri, "application/vnd.android.package-archive")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                        }
                        DownloadManager.STATUS_FAILED -> Toast.makeText(context, "下载失败，请稍后重试", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        // minSdk 26：非 exported 广播在 33+ 必须 RECEIVER_NOT_EXPORTED
        val flags = if (android.os.Build.VERSION.SDK_INT >= 33)
            Context.RECEIVER_NOT_EXPORTED else 0
        activity.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), flags)
    }

    /** 64K 分块 MD5，避免大文件整读内存 */
    private fun md5(f: File): String {
        val d = MessageDigest.getInstance("MD5")
        FileInputStream(f).use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf); if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }
}

/** 间接引用避免测试/编译环境差异；CookieManager 必须在 WebView 创建后调用 */
private object CookieManagerBridge {
    fun cookie(): String? = android.webkit.CookieManager.getInstance().getCookie(MainActivity.START_URL)
}

private object FileProviderBridge {
    fun uriForFile(context: Context, f: File): Uri =
        androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
}
