package ooo.penguin.remote

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Process
import android.widget.Toast
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

class MainActivity : Activity() {
    private sealed interface Destination {
        data object Idle : Destination
        data object Devices : Destination
        data object SignIn : Destination
        data class Harness(val target: Uri) : Destination
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var webView: WebView
    private lateinit var screen: RemoteScreen
    private val connectionMenuScript by lazy {
        assets.open("connection-menu.js").bufferedReader().use { it.readText() }
    }
    private val preferences by lazy { getSharedPreferences("remote", MODE_PRIVATE) }
    private var destination: Destination = Destination.Idle
    private var mainPage: Uri? = null
    private var gatewaySigningIn = false
    private var harnessOpened = false
    private var showingConnectionOptions = false
    private var systemBackCallback: OnBackInvokedCallback? = null
    private var timeout: Runnable? = null
    private var deviceProbe: String? = null
    private var popup: WebView? = null
    private val popupTimeout = Runnable { closePopup() }
    private var fileChooser: ValueCallback<Array<Uri>>? = null
    private var fileChooserOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        screen = RemoteScreen(this, webView)
        configureWebView()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            showUnavailable(R.string.connection_failed, R.string.webview_update)
            return
        }
        WebViewCompat.addWebMessageListener(
            webView, RemoteWebFlow.LOGIN_BRIDGE, setOf(RemoteWebFlow.GO_ORIGIN)
        ) { _, message, origin, isMainFrame, _ ->
            if (isMainFrame && RemoteWebFlow.isGo(origin)) receiveDevices(message.data)
        }
        if (preferences.getBoolean(SESSION_HINT, false)) connect() else showSignIn()
    }

    private fun configureWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams,
            ): Boolean {
                if (view !== webView || activeHarness() == null) return false
                return openFileChooser(callback, params)
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture || activeHarness() == null) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                closePopup()
                val child = WebView(this@MainActivity)
                child.settings.apply {
                    allowFileAccess = false
                    allowContentAccess = false
                }
                child.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        request.isForMainFrame && handlePopupNavigation(view, request.url, request.method)

                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                        handlePopupNavigation(view, Uri.parse(url), null)
                    }
                }
                child.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView) {
                        if (popup === window) closePopup()
                    }
                }
                popup = child
                handler.postDelayed(popupTimeout, POPUP_TIMEOUT_MS)
                transport.webView = child
                resultMsg.sendToTarget()
                return true
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                if (acceptMainNavigation(request.url)) return false
                if (request.hasGesture() && !request.isRedirect && request.method == "GET" && activeHarness() != null) {
                    openSystemBrowser(request.url)
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                finishFileChooser(null)
                if (url == "about:blank" && destination != Destination.Idle) return
                if (!acceptMainNavigation(Uri.parse(url))) view.stopLoading()
            }

            override fun onPageFinished(view: WebView, url: String) {
                val uri = Uri.parse(url)
                if (uri == mainPage && url == view.url) finishMainNavigation(uri)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && request.url == mainPage) showNavigationFailure()
            }

            override fun onReceivedHttpError(
                view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse
            ) {
                if (request.isForMainFrame && request.url == mainPage && (!harnessOpened || isLogin())) {
                    showNavigationFailure()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun openFileChooser(callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
        val multiple = params.mode == FileChooserParams.MODE_OPEN_MULTIPLE
        if (!multiple && params.mode != FileChooserParams.MODE_OPEN) return false
        if (fileChooserOpen) {
            callback.onReceiveValue(null)
            return true
        }

        val types = params.acceptTypes.flatMap { it.split(',') }.mapNotNull { accept ->
            val type = accept.trim().lowercase()
            when {
                type.startsWith(".") -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.drop(1))
                '/' in type -> type
                else -> null
            }
        }.distinct()
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = types.singleOrNull() ?: "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        }

        fileChooser = callback
        fileChooserOpen = true
        try {
            startActivityForResult(intent, FILE_CHOOSER_REQUEST)
        } catch (_: ActivityNotFoundException) {
            fileChooserOpen = false
            finishFileChooser(null)
            Toast.makeText(this, R.string.file_picker_unavailable, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    @Deprecated("Receives the platform document picker's result.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_CHOOSER_REQUEST) return
        fileChooserOpen = false
        if (resultCode != RESULT_OK || data == null || activeHarness() == null) {
            finishFileChooser(null)
            return
        }
        val files = data.clipData?.let { clip ->
            List(clip.itemCount) { index -> clip.getItemAt(index).uri }
        } ?: listOf(data.data)
        // Only return document URIs for which the picker granted read access.
        val readable = files.filterNotNull().filter { uri ->
            uri.scheme == "content" &&
                checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        }.toTypedArray().takeIf { it.isNotEmpty() }
        finishFileChooser(readable)
    }

    private fun finishFileChooser(files: Array<Uri>?) {
        val callback = fileChooser
        fileChooser = null
        callback?.onReceiveValue(files)
    }

    private fun activeHarness(): Destination.Harness? {
        val harness = destination as? Destination.Harness ?: return null
        val page = mainPage ?: return null
        return harness.takeIf {
            harnessOpened && !gatewaySigningIn && !showingConnectionOptions && RemoteWebFlow.sameOrigin(page, it.target)
        }
    }

    private fun handlePopupNavigation(child: WebView, url: Uri, method: String?): Boolean {
        if (popup !== child) return true
        // Model authorization opens a blank window on the click, then navigates it once the server replies.
        if (url.toString() == "about:blank") return false
        closePopup()
        val harness = activeHarness() ?: return true
        if (method == "GET") {
            if (RemoteWebFlow.sameOrigin(url, harness.target) || RemoteWebFlow.isGatewayLogin(url, harness.target)) {
                webView.loadUrl(url.toString())
            } else {
                openSystemBrowser(url)
            }
        }
        return true
    }

    private fun closePopup() {
        handler.removeCallbacks(popupTimeout)
        val child = popup ?: return
        popup = null
        child.stopLoading()
        handler.post { child.destroy() }
    }

    private fun openSystemBrowser(url: Uri) {
        if (!RemoteWebFlow.isBrowserLink(url)) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.browser_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSignIn(message: Int? = null) {
        unload()
        screen.signIn(message) { open(RemoteWebFlow.loginUrl, Destination.SignIn) }
    }

    private fun connect() = open(RemoteWebFlow.LANDING_URL, Destination.Devices)

    private fun open(url: String, target: Destination) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            showUnavailable(R.string.connection_failed, R.string.webview_update)
            return
        }
        stop()
        destination = target
        mainPage = Uri.parse(url)
        if (target is Destination.Harness) registerConnectionBridge(target)
        waitForPage(target == Destination.SignIn)
        webView.loadUrl(url)
    }

    private fun registerConnectionBridge(harness: Destination.Harness) {
        val origin = "https://${harness.target.host}"
        WebViewCompat.addWebMessageListener(webView, CONNECTION_BRIDGE, setOf(origin)) {
            view, message, sourceOrigin, isMainFrame, _ ->
            if (!isMainFrame || message.data != "open" || destination != harness ||
                !harnessOpened || showingConnectionOptions || isLogin()
            ) return@addWebMessageListener
            val page = view.url?.let(Uri::parse) ?: return@addWebMessageListener
            if (RemoteWebFlow.sameOrigin(sourceOrigin, harness.target) && RemoteWebFlow.sameOrigin(page, harness.target)) {
                showConnectionOptions()
            }
        }
    }

    private fun waitForPage(isLogin: Boolean) {
        clearTimeout()
        closePopup()
        webView.settings.setSupportMultipleWindows(false)
        showingConnectionOptions = false
        updateSystemBack()
        screen.progress(isLogin) { showSignIn() }
        timeout = Runnable {
            if (isLogin) showSignIn(R.string.login_timeout) else showConnectionFailure()
        }.also { handler.postDelayed(it, PAGE_TIMEOUT_MS) }
    }

    private fun clearTimeout() {
        timeout?.let(handler::removeCallbacks)
        timeout = null
    }

    private fun stop() {
        clearTimeout()
        closePopup()
        finishFileChooser(null)
        webView.settings.setSupportMultipleWindows(false)
        if (destination is Destination.Harness) {
            WebViewCompat.removeWebMessageListener(webView, CONNECTION_BRIDGE)
        }
        deviceProbe = null
        destination = Destination.Idle
        mainPage = null
        gatewaySigningIn = false
        harnessOpened = false
        showingConnectionOptions = false
        updateSystemBack()
        webView.stopLoading()
    }

    private fun unload() {
        stop()
        webView.loadUrl("about:blank")
    }

    private fun acceptMainNavigation(url: Uri): Boolean {
        when (val target = destination) {
            Destination.Idle -> return url.toString() == "about:blank"
            Destination.Devices -> if (!RemoteWebFlow.isLanding(url)) return false
            Destination.SignIn -> {
                if (RemoteWebFlow.isLoginFailure(url)) {
                    showSignIn(R.string.login_failed)
                    return false
                }
                if (RemoteWebFlow.isLanding(url)) {
                    if (timeout == null) waitForPage(true)
                } else if (!RemoteWebFlow.isTrustedLoginPage(url)) {
                    handleUnsupportedLogin()
                    return false
                }
            }
            is Destination.Harness -> when {
                RemoteWebFlow.sameOrigin(url, target.target) -> {
                    if (gatewaySigningIn && timeout == null) waitForPage(true)
                }
                RemoteWebFlow.isGatewayLogin(url, target.target) -> {
                    if (!gatewaySigningIn) {
                        gatewaySigningIn = true
                        waitForPage(true)
                    }
                }
                gatewaySigningIn && RemoteWebFlow.isGo(url) && url.path == "/remote/access-denied" -> {
                    showUnavailable(R.string.access_denied, R.string.access_denied_detail)
                    return false
                }
                gatewaySigningIn && !RemoteWebFlow.isTrustedLoginPage(url) -> {
                    handleUnsupportedLogin()
                    return false
                }
                !gatewaySigningIn -> return false
            }
        }
        mainPage = url
        return true
    }

    private fun finishMainNavigation(url: Uri) {
        if (isLogin() && !RemoteWebFlow.isGo(url) && RemoteWebFlow.isTrustedLoginPage(url)) {
            clearTimeout()
            screen.showLogin { showSignIn() }
            return
        }
        when (val target = destination) {
            Destination.Idle -> Unit
            Destination.Devices, Destination.SignIn -> if (RemoteWebFlow.isLanding(url) && deviceProbe == null) {
                destination = Destination.Devices
                waitForPage(false)
                val probe = UUID.randomUUID().toString()
                deviceProbe = probe
                webView.evaluateJavascript(RemoteWebFlow.devicesScript(probe), null)
            }
            is Destination.Harness -> if (RemoteWebFlow.sameOrigin(url, target.target)) {
                clearTimeout()
                gatewaySigningIn = false
                harnessOpened = true
                webView.settings.setSupportMultipleWindows(true)
                updateSystemBack()
                if (!showingConnectionOptions) {
                    screen.showHarness()
                    webView.evaluateJavascript(connectionMenuScript, null)
                }
            }
        }
    }

    private fun receiveDevices(data: String?) {
        val activeProbe = deviceProbe ?: return
        if (destination != Destination.Devices || mainPage?.let(RemoteWebFlow::isLanding) != true) return
        if (data == null) return
        try {
            val payload = JSONObject(data)
            if (payload.optString("probe") != activeProbe) return
            deviceProbe = null
            when (payload.getInt("status")) {
                200 -> {
                    val tunnel = RemoteWebFlow.tunnelUrl(payload.getString("body"))
                    rememberSession(true)
                    if (tunnel == null) showUnavailable(R.string.no_tunnel, R.string.no_tunnel_detail)
                    else open(tunnel.toString(), Destination.Harness(tunnel))
                }
                401 -> {
                    rememberSession(false)
                    showSignIn()
                }
                403 -> {
                    rememberSession(true)
                    showUnavailable(R.string.access_denied, R.string.access_denied_detail)
                }
                else -> showConnectionFailure()
            }
        } catch (_: JSONException) {
            showConnectionFailure()
        }
    }

    private fun isLogin() = destination == Destination.SignIn || gatewaySigningIn

    private fun handleUnsupportedLogin() {
        if (timeout != null) showSignIn(R.string.unsupported_login)
        else android.widget.Toast.makeText(this, R.string.unsupported_login, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun showNavigationFailure() {
        if (destination == Destination.Idle) return
        if (isLogin()) showSignIn(R.string.login_failed) else showConnectionFailure()
    }

    private fun showConnectionFailure() =
        showUnavailable(R.string.connection_failed, R.string.connection_failed_detail)

    private fun showUnavailable(title: Int, detail: Int) {
        unload()
        screen.unavailable(title, detail, ::connect, ::signOut)
    }

    private fun rememberSession(present: Boolean) {
        preferences.edit().putBoolean(SESSION_HINT, present).apply()
        CookieManager.getInstance().flush()
    }

    private fun signOut() {
        unload()
        screen.progress(false) {}
        preferences.edit().remove(SESSION_HINT).apply()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            android.webkit.WebStorage.getInstance().deleteAllData()
            if (!isDestroyed) showSignIn()
        }
        webView.clearHistory()
    }

    @Deprecated("Handles back navigation within the active WebView")
    override fun onBackPressed() {
        if (canHandleBack()) handleBack() else super.onBackPressed()
    }

    private fun canHandleBack() = isLogin() || (harnessOpened && !showingConnectionOptions)

    private fun updateSystemBack() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (canHandleBack()) {
            if (systemBackCallback == null) {
                val callback = OnBackInvokedCallback(::handleBack)
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                systemBackCallback = callback
            }
        } else {
            systemBackCallback?.let(onBackInvokedDispatcher::unregisterOnBackInvokedCallback)
            systemBackCallback = null
        }
    }

    private fun handleBack() {
        if (isLogin()) {
            showSignIn()
            return
        }
        val harness = destination as? Destination.Harness ?: return
        if (canReturnWithinHarness(harness.target)) webView.goBack() else showConnectionOptions()
    }

    private fun showConnectionOptions() {
        showingConnectionOptions = true
        updateSystemBack()
        screen.connectionOptions(
            resume = {
                showingConnectionOptions = false
                updateSystemBack()
                screen.showHarness()
            },
            reconnect = ::connect,
            signOut = ::signOut,
        )
    }

    private fun canReturnWithinHarness(target: Uri): Boolean {
        val history = webView.copyBackForwardList()
        if (history.currentIndex < 1) return false
        val previous = history.getItemAtIndex(history.currentIndex - 1)?.url ?: return false
        return RemoteWebFlow.sameOrigin(Uri.parse(previous), target)
    }

    override fun onDestroy() {
        stop()
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    private companion object {
        const val FILE_CHOOSER_REQUEST = 1
        const val CONNECTION_BRIDGE = "PenguinRemoteConnection"
        const val PAGE_TIMEOUT_MS = 20_000L
        const val POPUP_TIMEOUT_MS = 60_000L
        const val SESSION_HINT = "session_may_exist"
    }
}
