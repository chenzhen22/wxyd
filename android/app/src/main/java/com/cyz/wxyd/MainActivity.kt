package com.cyz.wxyd

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout

/**
 * 安卓客户端外壳：直接加载服务端 H5 页面（h5.html），原生界面全面退役。
 *
 * - 入口 `/api/login.html`：未登录进登录页，已登录 H5 内部跳 h5.html；
 * - Cookie 由 [CookieManager] 持久化（跨进程保留 JSESSIONID），
 *   服务端会话有效期 30 天（application.yml `server.servlet.session`）；
 * - 返回键优先让 WebView 回退页面历史，无历史才退出；
 * - H5 里的文件上传（`<input type=file>`）经 [onShowFileChooser] 桥接到系统选择器。
 */
class MainActivity : Activity() {

    companion object {
        /** 服务端入口：与 SettingsStore.DEFAULT_BASE_URL 同源的登录页。 */
        const val START_URL = "https://wxyd.us.ci/api/login.html"
        /** 离线兜底页：SW 缓存壳（h5.html 自带离线模式） */
        const val H5_URL = "https://wxyd.us.ci/api/h5.html"
    }

    private lateinit var webView: WebView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    /** 防止缓存兜底重载再次失败时 onReceivedError 无限循环 */
    private var loadError = false
    /** 离线态标记：兜底加载触发后禁用下拉刷新（离线时下拉必然再次报错「网页无法打开」），
        H5 经 JS 桥 setOnline(true)（任意请求恢复成功）重新开启 */
    private var offlineMode = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        swipeRefresh = SwipeRefreshLayout(this).apply {
            addView(webView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            setColorSchemeColors(0xFF3EB575.toInt())   // 薄荷绿转圈
            setOnRefreshListener { reloadFresh() }
        }
        setContentView(swipeRefresh)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // H5 群聊消息存 localStorage
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        /* 下拉刷新使能：H5 的滚动发生在内部 .h5-main 容器（非 WebView 本体），
           原生层无法感知。由 H5 在 JS 注入后主动上报滚动位置（见 h5.js appPullRefresh），
           页面滚到顶才允许下拉刷新，其余时候手势完全交给页面滚动。 */
        webView.addJavascriptInterface(object : Any() {
            @android.webkit.JavascriptInterface
            fun onScrollState(atTop: Boolean) {
                // 离线态下不上报（否则每 120ms 把离线时禁用的下拉刷新重新打开）
                if (!offlineMode) runOnUiThread { swipeRefresh.isEnabled = atTop }
            }

            /** H5 我的页展示当前 App 版本名（如 "0.3.1"） */
            @android.webkit.JavascriptInterface
            fun appVersion(): String = BuildConfig.VERSION_NAME

            /** H5 我的页轮询升级下载进度：-1=无下载；0..100=百分比 */
            @android.webkit.JavascriptInterface
            fun downloadProgress(): Int = NativeUpdateState.downloadProgress

            /** 下载暂停原因（DownloadManager COLUMN_REASON），0=非暂停态 */
            @android.webkit.JavascriptInterface
            fun pausedReason(): Int = NativeUpdateState.pausedReason

            /** H5 联网恢复后上报：重新启用下拉刷新 */
            @android.webkit.JavascriptInterface
            fun setOnline(online: Boolean) {
                if (online) runOnUiThread { offlineMode = false; swipeRefresh.isEnabled = true }
            }
        }, "WxydNative")
        // 会话 Cookie 持久化：WebView CookieManager 落盘，重启 App 不掉登录态
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, false)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // 站外链接（如 GitHub OAuth 授权页）交给系统浏览器
                val url = request.url
                if (url.host == Uri.parse(START_URL).host) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, url)); true
                } catch (e: Exception) { true }
            }

            override fun onPageFinished(view: WebView, url: String) {
                swipeRefresh.isRefreshing = false
                loadError = false
                if (!offlineMode) swipeRefresh.isEnabled = true
                // 离线兜底走缓存加载完成后，恢复默认缓存模式（此处恢复而非定时器，避免与兜底加载竞态）
                view.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                // 注入滚动上报脚本：监听所有滚动容器，滚到顶上报 true（允许下拉刷新）
                view.evaluateJavascript(
                    "(function(){var r=function(){" +
                            "var m=document.querySelector('.h5-main');" +
                            "var top=m?(m.scrollTop<=0):true;" +
                            "if(window.WxydNative)WxydNative.onScrollState(top);}; " +
                            "r();" +
                            "var w=window.__wxydScrollTimer;if(w)clearInterval(w);" +
                            "window.__wxydScrollTimer=setInterval(r,120);" +
                            "document.addEventListener('scroll',r,true);})();", null)
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest?, err: android.webkit.WebResourceError?) {
                // 主框架加载失败（离线时下拉刷新/冷启动拿不到 h5.html）：兜底改走缓存，
                // 避免停在系统错误页「网页无法打开」——缓存里通常是上次成功加载的页面，
                // H5 内部有离线模式（localStorage 快照 + 薄荷账本地记账）可正常使用。
                if (req != null && req.isForMainFrame && !loadError) {
                    loadError = true
                    // 兜底加载 h5.html：SW（sw.js 在 h5.html 注册，scope 覆盖 /api/ 根）缓存壳里
                    // 有 h5.html/login.html，加载后 H5 自身检测 user/info 失败 → 进离线模式
                    // （localStorage 快照 + 薄荷账本地记账）。login.html 入口失败时直接跳壳页面，
                    // 比重试原 URL（no-cache 头离线 revalidate 必失败）可靠。
                    view.settings.cacheMode = android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK
                    view.loadUrl(H5_URL)
                    // 离线态：禁用下拉刷新（离线下拉 = 重新请求网络 = 必报「网页无法打开」），
                    // H5 检测联网恢复后经 JS 桥 setOnline(true) 重新开启
                    offlineMode = true
                    swipeRefresh.isEnabled = false
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    startActivityForResult(params.createIntent(), REQ_FILE); true
                } catch (e: Exception) {
                    filePathCallback = null; false
                }
            }
        }
        if (savedInstanceState != null) webView.restoreState(savedInstanceState)
        else loadUrlFresh(START_URL)

        // 升级检查：冷启动查一次；回前台再查（onResume，见下）
        UpdateChecker.check(this)
    }

    /** 强制绕过缓存加载（每次启动/下拉刷新都向服务器校验新鲜度，保证 H5 更新即时可见）。
     *  注意用 LOAD_NO_CACHE 而非 LOAD_DEFAULT+no-cache 头：LOAD_NO_CACHE 不读缓存但仍会
     *  把成功响应写入缓存，这样离线兜底 LOAD_CACHE_ELSE_NETWORK 才有内容可用。 */
    private fun loadUrlFresh(url: String) {
        webView.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        webView.loadUrl(url)
    }

    /** 下拉刷新：重载当前页并绕过缓存。 */
    private fun reloadFresh() {
        // 双保险：离线态理论上触发不了（isEnabled=false），万一进来直接回退，不发起必失败的网络请求
        if (offlineMode) {
            swipeRefresh.isRefreshing = false
            return
        }
        webView.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        webView.reload()
        // onPageFinished 恢复默认缓存模式（页面内跳转走缓存更快）
        webView.postDelayed({
            webView.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        }, 1500)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILE) {
            val uris = WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            filePathCallback?.onReceiveValue(uris)
            filePathCallback = null
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()   // 立即落盘会话 Cookie
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        UpdateChecker.check(this)   // 回前台再查一次新版本
        // 离线态回前台时探测网络：已恢复则重新启用下拉刷新
        if (offlineMode) {
            val connected = (getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                .activeNetwork?.let { n ->
                    (getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                        .getNetworkCapabilities(n)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                } ?: false
            if (connected) { offlineMode = false; swipeRefresh.isEnabled = true }
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // 兼容部分机型的返回键分发路径
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.canGoBack()) {
            webView.goBack(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    private object Keys { const val REQ_FILE = 1001 }
    private val REQ_FILE get() = Keys.REQ_FILE
}