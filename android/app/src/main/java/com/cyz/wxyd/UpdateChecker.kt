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
        NativeUpdateState.downloadProgress = 0
        NativeUpdateState.downloadingVersion = versionName
        val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val req = DownloadManager.Request(Uri.parse(ORIGIN + downloadUrl)).apply {
            setTitle("小泽助手 $versionName")
            setMimeType("application/vnd.android.package-archive")
            // 进度已在 H5 页内展示，通知栏只保留完成后的安装提示，避免重复
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN)
            // 显式允许 Wi-Fi + 移动数据：部分 ROM 默认策略下任务会 PAUSED 等待特定网络类型，
            // 表现为进度永远 0%（COLUMN_REASON=1004 等待 Wi-Fi）
            setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI or DownloadManager.Request.NETWORK_MOBILE)
            setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, "wxyd-$versionName.apk")
        }
        val downloadId = try { dm.enqueue(req) } catch (e: Exception) { downloading = false; return }
        Toast.makeText(activity, "开始下载 v$versionName，可在通知栏查看进度", Toast.LENGTH_SHORT).show()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != downloadId) return
                handleDownloadFinished(context, dm, downloadId, md5)
                try { context.unregisterReceiver(this) } catch (_: Exception) {}
            }
        }
        // minSdk 26：非 exported 广播在 33+ 必须 RECEIVER_NOT_EXPORTED。
        // 但 ACTION_DOWNLOAD_COMPLETE 的发送方是下载提供者（com.android.providers.downloads），
        // 其 UID 不在系统白名单内，targetSdk 34 + NOT_EXPORTED 会把该广播静默丢弃
        // （Google issue tracker 已知问题）→ 表现为下载完成但永远不拉起安装器。
        // 该广播是受保护广播（仅系统/下载提供者可发），用 RECEIVER_EXPORTED 注册是安全的。
        val flags = if (android.os.Build.VERSION.SDK_INT >= 33)
            Context.RECEIVER_EXPORTED else 0
        activity.registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), flags)

        // 兜底轮询 + 进度上报：即使完成广播被系统吞掉也能推进安装流程；
        // 下载中每 1 秒查一次状态并把百分比写入 NativeUpdateState（H5 我的页经 JS 桥轮询展示）
        main.postDelayed(object : Runnable {
            override fun run() {
                var done = false
                try {
                    dm.query(DownloadManager.Query().setFilterById(downloadId)).use { c ->
                        if (c.moveToFirst()) {
                            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                            when (status) {
                                DownloadManager.STATUS_SUCCESSFUL -> { handleDownloadFinished(activity, dm, downloadId, md5); done = true }
                                DownloadManager.STATUS_FAILED -> {
                                    NativeUpdateState.downloadProgress = -1
                                    NativeUpdateState.downloadingVersion = ""
                                    downloading = false
                                    Toast.makeText(activity, "下载失败，请稍后重试", Toast.LENGTH_LONG).show()
                                    done = true
                                }
                                DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> {
                                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                                    val got = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                                    if (total > 0) NativeUpdateState.downloadProgress = (got * 100 / total).toInt().coerceIn(0, 100)
                                    // PAUSED 时把原因透给 H5（负数区展示原因文案），常见 1004=等待 Wi-Fi
                                    if (status == DownloadManager.STATUS_PAUSED) {
                                        NativeUpdateState.pausedReason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                                    } else {
                                        NativeUpdateState.pausedReason = 0
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
                if (!done) main.postDelayed(this, 1_000)
            }
        }, 1_000)
    }

    /** 已处理完成的 downloadId，防止广播 + 轮询兜底双触发 */
    @Volatile private var handledId = -1L

    /** 下载完成/失败统一处理（广播与轮询兜底共用，幂等） */
    private fun handleDownloadFinished(context: Context, dm: DownloadManager, downloadId: Long, md5: String) {
        if (handledId == downloadId) return
        handledId = downloadId
        downloading = false
        NativeUpdateState.downloadProgress = 100   // 完成态：H5 显示 100% 直至装完重启
        NativeUpdateState.downloadingVersion = ""
        dm.query(DownloadManager.Query().setFilterById(downloadId)).use { c ->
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
