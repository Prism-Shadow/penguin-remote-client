package ooo.penguin.remote

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.os.SystemClock
import android.widget.Toast
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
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
import androidx.webkit.CookieManagerCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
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

    private data class FileSelection(val requestCode: Int, val callback: ValueCallback<Array<Uri>>)

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var webView: WebView
    private lateinit var screen: RemoteScreen
    private val updates by lazy {
        AppUpdateManager(this, canPrompt = {
            !completionNotifications.requestingPermission && !requestingMicrophonePermission &&
                notificationReloadDialog == null && pendingNotificationPage == null &&
                fileSelection == null && popup == null && loginRetry == null &&
                (destination == Destination.Idle || (harnessOpened && !isLogin()))
        }, onChecking = { screen.updateChecking(it) }, onOffer = { screen.dismissAbout() })
    }
    private val connectionMenuScript by lazy {
        assets.open("connection-menu.js").bufferedReader().use { it.readText() }
    }
    private val notificationScript by lazy {
        assets.open("harness-notifications.js").bufferedReader().use { it.readText() }
    }
    private val completionNotifications by lazy { CompletionNotifications(this) }
    private var notificationScriptHandler: ScriptHandler? = null
    private val downloadScript by lazy {
        assets.open("harness-download.js").bufferedReader().use { it.readText() }
    }
    private val downloads = HarnessDownload(this)
    private var downloadScriptHandler: ScriptHandler? = null
    private val preferences by lazy { getSharedPreferences("remote", MODE_PRIVATE) }
    private var destination: Destination = Destination.Idle
    private var pendingLanguageSync: Any? = null
    private var mainPage: Uri? = null
    private var mainFrameStarted = false
    private var pendingPageFinish: Uri? = null
    private var pendingMainHttpError: Runnable? = null
    private var lastHarnessPage: Uri? = null
    private var resumePage: Uri? = null
    private var remotePushTarget: Pair<String, String>? = null
    private var currentDeviceId: String? = null
    private var currentAccountId: String? = null
    private var pendingPushTap = false
    private var notificationReloadDialog: AlertDialog? = null
    private var pendingNotificationPage: Uri? = null
    private var gatewaySigningIn = false
    private var sessionConfirmed = false
    private var harnessOpened = false
    private var showingConnectionOptions = false
    private var systemBackCallback: OnBackInvokedCallback? = null
    private var timeout: Runnable? = null
    private var pendingLoginMessage: Int? = null
    private var loginRetry: Runnable? = null
    private var didRetryLogin = false
    private var harnessRetry: Runnable? = null
    private var didRetryHarness = false
    private var deviceProbe: String? = null
    private var popup: WebView? = null
    private val popupTimeout = Runnable { closePopup() }
    private var fileSelection: FileSelection? = null
    private var pendingMicrophoneRequest: PermissionRequest? = null
    private var pendingMicrophonePage: String? = null
    private var microphoneScriptHandler: ScriptHandler? = null
    private val microphoneScript by lazy {
        assets.open("microphone-authorization.js").bufferedReader().use { it.readText() }
    }
    private var preparedMicrophoneToken: String? = null
    private var preparedMicrophonePage: String? = null
    private var preparedMicrophoneUntil = 0L
    private var requestingMicrophonePermission = false
    private var nextFileRequest = 1
    private var selectFilesAgain = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RemotePush.start(applicationContext)
        remotePushTarget = takeRemotePush(intent)
        pendingPushTap = remotePushTarget != null
        downloads.removeAbandonedDownloads()
        resumePage = completionNotifications.takePage(intent)
            ?: savedInstanceState?.getString(STATE_HARNESS_PAGE)?.let(Uri::parse)
        selectFilesAgain = savedInstanceState?.getBoolean(STATE_SELECT_FILES_AGAIN) == true
        nextFileRequest = savedInstanceState?.getInt(STATE_NEXT_FILE_REQUEST, 1) ?: 1
        updates.restore(savedInstanceState)
        createBrowser()
        if (!supportsHarnessWebView()) {
            showUnavailable(R.string.connection_failed, R.string.webview_update)
            return
        }
        if (preferences.getBoolean(SESSION_HINT, false)) connect() else showSignIn()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        screen.dismissAbout()
        takeRemotePush(intent)?.let { target ->
            val current = loadedHarness()
            if (current != null && currentDeviceId == target.first && RemotePush.confirmTap(applicationContext, currentAccountId)) {
                openCompletedConversation(current.target.buildUpon().path("/chat/" + target.second).build())
            } else if (current != null) {
                confirmNotificationReload {
                    remotePushTarget = target
                    pendingPushTap = true
                }
            } else {
                remotePushTarget = target
                pendingPushTap = true
                if (preferences.getBoolean(SESSION_HINT, false)) connect()
            }
            return
        }
        val page = completionNotifications.takePage(intent) ?: return
        openCompletedConversation(page)
    }

    private fun openCompletedConversation(page: Uri) {
        notificationReloadDialog?.dismiss()
        notificationReloadDialog = null
        pendingNotificationPage = null
        if (!preferences.getBoolean(SESSION_HINT, false)) {
            resumePage = page
            return
        }
        val current = loadedHarness()
        if (current != null) {
            pendingNotificationPage = page
            val sameOrigin = RemoteWebFlow.sameOrigin(page, current.target)
            if (sameOrigin && showingConnectionOptions) {
                showingConnectionOptions = false
                updateSystemBack()
                screen.showHarness()
            }
            dismissHarnessKeyboard()
            val path = if (sameOrigin) JSONObject.quote(page.path ?: "") else "null"
            val script = "window.PenguinRemoteOpenConversation?.($path) === true ? 'opened' : " +
                "window.PenguinRemoteCanReload?.() === true ? 'reload' : 'confirm'"
            val source = webView
            source.evaluateJavascript(script) { result ->
                if (source !== webView || pendingNotificationPage != page || loadedHarness() != current) return@evaluateJavascript
                when (result) {
                    "\"opened\"" -> {
                        pendingNotificationPage = null
                        updates.present()
                    }
                    "\"reload\"" -> {
                        pendingNotificationPage = null
                        resumePage = page
                        connect()
                    }
                    else -> confirmNotificationReload {
                        resumePage = page
                        val device = currentDeviceId
                        val session = page.lastPathSegment
                        if (sameOrigin && device != null && session != null) {
                            remotePushTarget = device to session
                            pendingPushTap = false
                        }
                    }
                }
            }
        } else {
            resumePage = page
            connect()
        }
    }

    private fun takeRemotePush(intent: Intent) = RemotePush.takeTarget(applicationContext, intent)

    private fun confirmNotificationReload(prepare: () -> Unit) {
        pendingNotificationPage = null
        notificationReloadDialog?.dismiss()
        updates.dismissForNotification()
        notificationReloadDialog = AlertDialog.Builder(this)
            .setTitle(R.string.notification_reload_title)
            .setMessage(R.string.notification_reload_detail)
            .setPositiveButton(R.string.notification_reload_open) { dialog, _ ->
                if (notificationReloadDialog !== dialog) return@setPositiveButton
                notificationReloadDialog = null
                prepare()
                connect()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                if (notificationReloadDialog === it) {
                    notificationReloadDialog = null
                    updates.present()
                }
            }
            .show()
    }

    private fun dismissHarnessKeyboard() {
        if (!::webView.isInitialized || activeHarness() == null) return
        webView.evaluateJavascript("document.activeElement?.blur?.()", null)
        val keyboard = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        keyboard.hideSoftInputFromWindow(webView.windowToken, 0)
        webView.clearFocus()
    }

    override fun onPause() {
        updates.pause()
        RemotePush.activityResumed(false, false)
        dismissHarnessKeyboard()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        RemotePush.activityResumed(true, hasWindowFocus())
        RemotePush.synchronize(applicationContext)
        dismissHarnessKeyboard()
        updates.resume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        RemotePush.windowFocusChanged(hasFocus)
        if (hasFocus) {
            completionNotifications.requestOnFirstLaunch()
            updates.present()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            CompletionNotifications.REQUEST_PERMISSION -> completionNotifications.onPermissionResult(grantResults)
            REQUEST_MICROPHONE -> finishMicrophonePermission(grantResults)
        }
        updates.present()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        updates.save(outState)
        outState.putString(STATE_HARNESS_PAGE, (resumePage ?: lastHarnessPage)?.toString())
        outState.putBoolean(STATE_SELECT_FILES_AGAIN, selectFilesAgain || fileSelection != null)
        outState.putInt(STATE_NEXT_FILE_REQUEST, nextFileRequest)
    }

    private fun createBrowser() {
        webView = WebView(android.view.ContextThemeWrapper(this, R.style.Theme_PenguinRemote_WebView))
        screen = RemoteScreen(this, webView, ::openSystemBrowser, updates)
        configureWebView()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        WebViewCompat.addWebMessageListener(
            webView, RemoteWebFlow.LOGIN_BRIDGE, setOf(RemoteWebFlow.GO_ORIGIN)
        ) { source, message, origin, isMainFrame, _ ->
            if (source === webView && isMainFrame && RemoteWebFlow.isGo(origin)) receiveDevices(message.data)
        }
    }

    private val selectionScript by lazy {
        assets.open("web-selection.js").bufferedReader().use { it.readText() }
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
        val browser = webView
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(browser, selectionScript, setOf("*"))
        }
        browser.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress == 100 && view === webView) {
                    pendingPageFinish?.let { finishLoadedPage(view, it) }
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                if (browser !== webView || !hasWindowFocus() || requestingMicrophonePermission ||
                    pendingMicrophoneRequest != null || !canRequestMicrophone(request) ||
                    !takeMicrophonePreparation()
                ) {
                    request.deny()
                    return
                }
                pendingMicrophoneRequest = request
                pendingMicrophonePage = browser.url
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    answerMicrophoneRequest(request, true)
                } else {
                    requestingMicrophonePermission = true
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingMicrophoneRequest === request) clearMicrophoneRequest()
            }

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

                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        if (popup === view) {
                            closePopup()
                            if (activeHarness() != null) {
                                Toast.makeText(this@MainActivity, R.string.browser_window_closed, Toast.LENGTH_SHORT).show()
                            }
                        }
                        return true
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
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // A reload can reuse the URL and stall before onPageStarted. Enqueue this
                // boundary before Chromium can deliver the new response on the UI thread.
                if (request.isForMainFrame) {
                    handler.post {
                        if (!isDestroyed && isCurrentMainRequest(view, request)) resetMainFrame()
                    }
                }
                return null
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === webView) recoverBrowser(view)
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (view !== webView) return true
                if (!request.isForMainFrame) return false
                if (acceptMainNavigation(request.url)) return false
                if (request.hasGesture() && !request.isRedirect && request.method == "GET" && activeHarness() != null) {
                    openSystemBrowser(request.url)
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (view !== webView) return
                if (notificationReloadDialog != null) {
                    notificationReloadDialog?.dismiss()
                    notificationReloadDialog = null
                }
                if (pendingNotificationPage != null) {
                    pendingNotificationPage = null
                    handler.post { updates.present() }
                }
                clearMicrophonePreparation()
                cancelMicrophoneRequest()
                finishFileChooser(null)
                completionNotifications.cancelPermissionReply()
                downloads.cancelTransfer()
                if (url == "about:blank" && destination != Destination.Idle) return
                if (!acceptMainNavigation(Uri.parse(url))) {
                    view.stopLoading()
                    return
                }
                // On some WebViews the new response's HTTP error arrives before its first start.
                if (mainFrameStarted) clearMainHttpError()
                pendingPageFinish = null
                mainFrameStarted = true
            }

            override fun onPageFinished(view: WebView, url: String) {
                finishLoadedPage(view, Uri.parse(url))
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                val target = destination as? Destination.Harness ?: return
                val page = Uri.parse(url)
                if (view === webView && RemoteWebFlow.sameOrigin(page, target.target)) lastHarnessPage = page
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!isCurrentMainRequest(view, request)) return
                when (error.errorCode) {
                    ERROR_TIMEOUT, ERROR_CONNECT, ERROR_HOST_LOOKUP, ERROR_IO -> if (retryLoginOnce()) return
                }
                showNavigationFailure()
            }

            override fun onReceivedHttpError(
                view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse
            ) {
                if (!isCurrentMainRequest(view, request) || (harnessOpened && !isLogin())) return
                // Navigating inside Chromium's HTTP error callback can crash WebView. Prefer
                // onPageFinished, but don't wait for stalled resources on an error document.
                if (pendingMainHttpError != null) return
                val page = mainPage ?: return
                val status = errorResponse.statusCode
                val retryable = status in setOf(408, 500, 502, 503, 504) &&
                    errorResponse.responseHeaders?.keys?.none { it.equals("Retry-After", ignoreCase = true) } != false
                pendingMainHttpError = object : Runnable {
                    override fun run() {
                        if (pendingMainHttpError !== this || view !== webView || mainPage != page) return
                        clearMainHttpError()
                        // The same origin also handles ?remote_code=... during gateway sign-in.
                        val tunnel = (destination as? Destination.Harness)?.target
                        if (tunnel != null && !harnessOpened && page.query == null &&
                            RemoteWebFlow.sameOrigin(page, tunnel)) {
                            if (retryable && request.method == "GET" && status in setOf(502, 503, 504) &&
                                retryHarnessOnce(tunnel, page)) return
                            if (!fallBackFromMissingPage(page, status)) showConnectionFailure()
                            return
                        }
                        if (retryable && retryLoginOnce()) return
                        if (!fallBackFromMissingPage(page, status)) showNavigationFailure()
                    }
                }.also { handler.postDelayed(it, HTTP_ERROR_GRACE_MS) }
            }
        }
    }

    private fun isCurrentMainRequest(view: WebView, request: WebResourceRequest): Boolean =
        view === webView && request.isForMainFrame && request.url.withoutFragment() == mainPage?.withoutFragment()

    private fun finishLoadedPage(view: WebView, page: Uri) {
        if (view !== webView || !mainFrameStarted || page != mainPage || page.toString() != view.url) return
        // A late finish from a previous load can have the same URL. Wait for the
        // current load to complete, even if progress reaches 100 after onPageFinished.
        if (view.progress < 100) {
            pendingPageFinish = page
            return
        }
        // Progress and the real finish can both signal completion for this frame.
        mainFrameStarted = false
        pendingPageFinish = null
        if (consumeMainHttpError()) return
        view.evaluateJavascript(selectionScript, null)
        finishMainNavigation(page)
    }

    private fun resetMainFrame() {
        pendingPageFinish = null
        mainFrameStarted = false
        clearMainHttpError()
    }

    private fun clearMainHttpError() {
        pendingMainHttpError?.let(handler::removeCallbacks)
        pendingMainHttpError = null
    }

    private fun consumeMainHttpError(): Boolean {
        val error = pendingMainHttpError ?: return false
        error.run()
        return true
    }

    private fun fallBackFromMissingPage(url: Uri, status: Int): Boolean {
        if (status != 404 && status != 410) return false
        val tunnel = (destination as? Destination.Harness)?.target ?: return false
        val requestedPage = url.withoutFragment()
        if (resumePage?.withoutFragment() != requestedPage || tunnel.withoutFragment() == requestedPage) return false

        resumePage = null
        openHarness(tunnel)
        return true
    }

    private fun Uri.withoutFragment(): Uri = if (fragment == null) this else buildUpon().fragment(null).build()

    @Suppress("DEPRECATION")
    private fun openFileChooser(callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
        val multiple = params.mode == FileChooserParams.MODE_OPEN_MULTIPLE
        if (!multiple && params.mode != FileChooserParams.MODE_OPEN) return false
        if (fileSelection != null) {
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

        val requestCode = nextFileRequest
        nextFileRequest = if (requestCode == 0xffff) 1 else requestCode + 1
        fileSelection = FileSelection(requestCode, callback)
        try {
            startActivityForResult(intent, requestCode)
        } catch (_: ActivityNotFoundException) {
            finishFileChooser(null)
            Toast.makeText(this, R.string.file_picker_unavailable, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    @Deprecated("Receives the platform document picker's result.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == HarnessDownload.REQUEST_CODE) {
            downloads.complete(resultCode, data?.data)
            return
        }
        if (requestCode != fileSelection?.requestCode) return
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

    private fun finishMicrophonePermission(grantResults: IntArray) {
        requestingMicrophonePermission = false
        val request = pendingMicrophoneRequest ?: return
        answerMicrophoneRequest(request, grantResults.singleOrNull() == PackageManager.PERMISSION_GRANTED)
    }

    private fun answerMicrophoneRequest(request: PermissionRequest, allow: Boolean) {
        if (pendingMicrophoneRequest !== request) return
        val page = pendingMicrophonePage
        clearMicrophoneRequest()
        if (allow && page != null && webView.url == page &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            canRequestMicrophone(request)
        ) {
            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        } else {
            request.deny()
        }
    }

    private fun canRequestMicrophone(request: PermissionRequest): Boolean {
        val harness = activeHarness() ?: return false
        val page = webView.url?.let(Uri::parse) ?: return false
        return request.resources.singleOrNull() == PermissionRequest.RESOURCE_AUDIO_CAPTURE &&
            RemoteWebFlow.sameOrigin(request.origin, harness.target) &&
            RemoteWebFlow.sameOrigin(page, harness.target)
    }

    private fun takeMicrophonePreparation(): Boolean {
        val prepared = preparedMicrophoneToken != null && preparedMicrophonePage == webView.url &&
            SystemClock.elapsedRealtime() <= preparedMicrophoneUntil
        clearMicrophonePreparation()
        return prepared
    }

    private fun clearMicrophonePreparation() {
        preparedMicrophoneToken = null
        preparedMicrophonePage = null
        preparedMicrophoneUntil = 0L
    }

    private fun cancelMicrophoneRequest() {
        pendingMicrophoneRequest?.let { answerMicrophoneRequest(it, false) }
    }

    private fun clearMicrophoneRequest() {
        pendingMicrophoneRequest = null
        pendingMicrophonePage = null
    }

    private fun finishFileChooser(files: Array<Uri>?) {
        val callback = fileSelection?.callback ?: return
        fileSelection = null
        callback.onReceiveValue(files)
        handler.post { updates.present() }
    }

    private fun activeHarness(): Destination.Harness? =
        loadedHarness()?.takeUnless { showingConnectionOptions }

    private fun loadedHarness(): Destination.Harness? {
        val harness = destination as? Destination.Harness ?: return null
        val page = mainPage ?: return null
        return harness.takeIf {
            harnessOpened && !gatewaySigningIn && RemoteWebFlow.sameOrigin(page, it.target)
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
        handler.post {
            child.destroy()
            updates.present()
        }
    }

    private fun recoverBrowser(deadView: WebView) {
        resumePage = resumePage ?: lastHarnessPage
        selectFilesAgain = selectFilesAgain || fileSelection != null
        fileSelection = null
        notificationScriptHandler = null
        downloads.cancelTransfer()
        downloadScriptHandler = null
        resetNavigation()

        val oldPopup = popup
        // A shared renderer can trigger a separate callback for the popup in the same batch.
        if (oldPopup != null) handler.post { if (popup === oldPopup) closePopup() }
        screen.dismissAbout()
        destroyBrowser(deadView)
        createBrowser()
        screen.unavailable(R.string.webview_closed, R.string.webview_closed_detail, sessionConfirmed, ::connect, ::signOut)
        updates.present()
    }

    private fun openSystemBrowser(url: Uri) {
        if (!RemoteWebFlow.isBrowserLink(url)) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            showBrowserUnavailable()
        } catch (_: SecurityException) {
            showBrowserUnavailable()
        }
    }

    private fun showBrowserUnavailable() {
        Toast.makeText(this, R.string.browser_unavailable, Toast.LENGTH_SHORT).show()
    }

    private fun showSignIn(message: Int? = null) {
        sessionConfirmed = false
        unload()
        updates.present()
        screen.signIn(message) {
            didRetryLogin = false
            open(RemoteWebFlow.loginUrl, Destination.SignIn)
        }
    }

    // Restart from the login entry point, never replay a form or single-use callback.
    private fun retryLoginOnce(): Boolean {
        if (destination != Destination.SignIn || didRetryLogin) return false
        didRetryLogin = true
        stop()
        screen.progress(R.string.retrying_login) { showSignIn() }
        loginRetry = Runnable {
            loginRetry = null
            open(RemoteWebFlow.loginUrl, Destination.SignIn)
        }.also { handler.postDelayed(it, 800L) }
        updateSystemBack()
        return true
    }

    private fun supportsHarnessWebView(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    private fun connect() {
        sessionConfirmed = false
        RemotePush.beginProbe(applicationContext)
        open(RemoteWebFlow.LANDING_URL, Destination.Devices)
    }

    private fun open(url: String, target: Destination) {
        if (!supportsHarnessWebView()) {
            showUnavailable(R.string.connection_failed, R.string.webview_update)
            return
        }
        stop()
        destination = target
        // Chromium adds "/" to a bare origin, sometimes before onPageStarted.
        mainPage = Uri.parse(url).let { page ->
            if (target is Destination.Harness && page.path.isNullOrEmpty()) page.buildUpon().path("/").build()
            else page
        }
        if (target is Destination.Harness) registerConnectionBridge(target)
        if (target == Destination.SignIn) {
            waitForPage(if (didRetryLogin) R.string.retrying_login else R.string.opening_login)
        } else waitForPage()
        val cookies = CookieManager.getInstance()
        if ((target == Destination.SignIn || target == Destination.Devices) && authCenterLanguagePreference(cookies) == null) {
            val sync = Any()
            pendingLanguageSync = sync
            cookies.setCookie(
                RemoteWebFlow.AUTH_CENTER_ORIGIN,
                RemoteWebFlow.authCenterLanguageCookie(getString(R.string.auth_center_language)),
            ) {
                if (pendingLanguageSync === sync) {
                    pendingLanguageSync = null
                    webView.loadUrl(url)
                }
            }
        } else {
            webView.loadUrl(url)
        }
    }

    private fun authCenterLanguagePreference(cookies: CookieManager): String? {
        val origin = RemoteWebFlow.AUTH_CENTER_ORIGIN
        return if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
            CookieManagerCompat.getCookieInfo(cookies, origin)
                .firstOrNull(RemoteWebFlow::isSavedAuthCenterLanguageCookie)
        } else {
            // Older WebViews only expose name/value pairs. Preserve a possible manual choice.
            cookies.getCookie(origin)?.split(';')?.firstOrNull(RemoteWebFlow::isAuthCenterLanguageCookie)
        }
    }

    private fun registerConnectionBridge(harness: Destination.Harness) {
        val origin = "https://${harness.target.host}"
        WebViewCompat.addWebMessageListener(webView, CompletionNotifications.BRIDGE, setOf(origin)) {
            view, message, sourceOrigin, isMainFrame, reply ->
            if (view === webView && isMainFrame && destination == harness &&
                RemoteWebFlow.sameOrigin(sourceOrigin, harness.target) && message.type == WebMessageCompat.TYPE_STRING
            ) {
                val active = loadedHarness() == harness &&
                    view.url?.let { RemoteWebFlow.sameOrigin(Uri.parse(it), harness.target) } == true
                message.data?.let { completionNotifications.receive(it, harness.target, active, reply::postMessage) }
            }
        }
        WebViewCompat.addWebMessageListener(webView, HarnessDownload.BRIDGE, setOf(origin)) {
            view, message, sourceOrigin, isMainFrame, reply ->
            val page = view.url?.let(Uri::parse)
            val data = if (message.type == WebMessageCompat.TYPE_STRING) message.data else null
            if (view === webView && isMainFrame && activeHarness() == harness && page != null && data != null &&
                RemoteWebFlow.sameOrigin(sourceOrigin, harness.target) && RemoteWebFlow.sameOrigin(page, harness.target)
            ) {
                downloads.receive(data)?.let(reply::postMessage)
            } else {
                reply.postMessage("error")
            }
        }
        WebViewCompat.addWebMessageListener(webView, MICROPHONE_BRIDGE, setOf(origin)) { view, message, sourceOrigin, isMainFrame, reply ->
            if (message.type != WebMessageCompat.TYPE_STRING) return@addWebMessageListener
            val data = message.data ?: return@addWebMessageListener
            val token = data.substringAfter(':', "")
            if (!token.matches(Regex("[0-9]{1,12}"))) return@addWebMessageListener
            val page = view.url?.let(Uri::parse)
            if (view !== webView || !isMainFrame || activeHarness() != harness || page == null ||
                !RemoteWebFlow.sameOrigin(sourceOrigin, harness.target) ||
                !RemoteWebFlow.sameOrigin(page, harness.target)) {
                reply.postMessage("denied:$token")
                return@addWebMessageListener
            }
            when (data.substringBefore(':')) {
                "prepare" -> {
                    if (!hasWindowFocus() || requestingMicrophonePermission || pendingMicrophoneRequest != null) {
                        reply.postMessage("denied:$token")
                    } else {
                        preparedMicrophoneToken = token
                        preparedMicrophonePage = view.url
                        preparedMicrophoneUntil = SystemClock.elapsedRealtime() + 10_000L
                        reply.postMessage("allowed:$token")
                    }
                }
                "release" -> if (preparedMicrophoneToken == token) clearMicrophonePreparation()
            }
        }
        microphoneScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, microphoneScript, setOf(origin))
        notificationScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, notificationScript, setOf(origin))
        downloadScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, downloadScript, setOf(origin))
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

    private fun waitForPage(loginMessage: Int? = null) {
        // Redirects can change the message without renewing the login timeout.
        if (loginMessage != null && pendingLoginMessage != null) {
            if (loginMessage != pendingLoginMessage) {
                pendingLoginMessage = loginMessage
                screen.progress(loginMessage) { showSignIn() }
            }
            return
        }
        clearTimeout()
        closePopup()
        webView.settings.setSupportMultipleWindows(false)
        showingConnectionOptions = false
        updateSystemBack()
        pendingLoginMessage = loginMessage
        when {
            loginMessage != null -> screen.progress(loginMessage) { showSignIn() }
            isConnectingHarness() -> showHarnessProgress()
            else -> screen.progress()
        }
        timeout = Runnable {
            if (consumeMainHttpError()) return@Runnable
            if (loginMessage != null) {
                if (!retryLoginOnce()) showSignIn(R.string.login_timeout)
            } else showConnectionFailure()
        }.also { handler.postDelayed(it, PAGE_TIMEOUT_MS) }
    }

    private fun clearTimeout() {
        pendingLoginMessage = null
        timeout?.let(handler::removeCallbacks)
        timeout = null
    }

    private fun stop() {
        closePopup()
        finishFileChooser(null)
        downloads.cancelTransfer()
        webView.settings.setSupportMultipleWindows(false)
        if (destination is Destination.Harness) {
            WebViewCompat.removeWebMessageListener(webView, CONNECTION_BRIDGE)
            WebViewCompat.removeWebMessageListener(webView, CompletionNotifications.BRIDGE)
            notificationScriptHandler?.remove()
            notificationScriptHandler = null
            WebViewCompat.removeWebMessageListener(webView, HarnessDownload.BRIDGE)
            downloadScriptHandler?.remove()
            downloadScriptHandler = null
            WebViewCompat.removeWebMessageListener(webView, MICROPHONE_BRIDGE)
            microphoneScriptHandler?.remove()
            microphoneScriptHandler = null
        }
        clearMicrophonePreparation()
        resetNavigation()
        webView.stopLoading()
    }

    private fun resetNavigation() {
        notificationReloadDialog?.dismiss()
        notificationReloadDialog = null
        pendingNotificationPage = null
        harnessRetry?.let(handler::removeCallbacks)
        harnessRetry = null
        loginRetry?.let(handler::removeCallbacks)
        loginRetry = null
        pendingLanguageSync = null
        completionNotifications.cancelPermissionReply()
        cancelMicrophoneRequest()
        clearTimeout()
        deviceProbe = null
        destination = Destination.Idle
        mainPage = null
        resetMainFrame()
        lastHarnessPage = null
        gatewaySigningIn = false
        harnessOpened = false
        showingConnectionOptions = false
        updateSystemBack()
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
                if (RemoteWebFlow.isLanding(url) || RemoteWebFlow.isLoginCallback(url)) {
                    waitForPage(R.string.finishing_login)
                } else if (RemoteWebFlow.isGo(url) && url.path == "/" && url.query == null) {
                    // A duplicate callback may land on Go's home page instead of Remote.
                    if (!retryLoginOnce()) showSignIn(R.string.login_failed)
                    return false
                } else if (!RemoteWebFlow.isTrustedLoginPage(url)) {
                    handleUnsupportedLogin()
                    return false
                }
            }
            is Destination.Harness -> when {
                RemoteWebFlow.sameOrigin(url, target.target) -> {
                    if (gatewaySigningIn && !harnessOpened && url.query == null) {
                        gatewaySigningIn = false
                        waitForPage()
                    } else if (gatewaySigningIn) waitForPage(R.string.connecting)
                }
                RemoteWebFlow.isGatewayLogin(url, target.target) -> {
                    if (!gatewaySigningIn) {
                        gatewaySigningIn = true
                        waitForPage(R.string.connecting)
                    }
                }
                gatewaySigningIn && RemoteWebFlow.isLoginCallback(url) -> waitForPage(R.string.connecting)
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
        if (mainPage != url) resetMainFrame()
        mainPage = url
        return true
    }

    private fun finishMainNavigation(url: Uri) {
        if (isLogin() && !RemoteWebFlow.isGo(url) && RemoteWebFlow.isTrustedLoginPage(url)) {
            sessionConfirmed = false
            clearTimeout()
            screen.showLogin { showSignIn() }
            return
        }
        when (val target = destination) {
            Destination.Idle -> Unit
            Destination.Devices, Destination.SignIn -> if (RemoteWebFlow.isLanding(url) && deviceProbe == null) {
                destination = Destination.Devices
                waitForPage()
                val probe = UUID.randomUUID().toString()
                deviceProbe = probe
                webView.evaluateJavascript(RemoteWebFlow.devicesScript(probe), null)
            }
            is Destination.Harness -> if (RemoteWebFlow.sameOrigin(url, target.target)) {
                clearTimeout()
                gatewaySigningIn = false
                sessionConfirmed = true
                harnessOpened = true
                resumePage = null
                lastHarnessPage = url
                webView.settings.setSupportMultipleWindows(true)
                updateSystemBack()
                // A new document can finish loading behind the connection options.
                webView.evaluateJavascript(connectionMenuScript, null)
                if (!showingConnectionOptions) {
                    screen.showHarness()
                    updates.present()
                    webView.evaluateJavascript("window.PenguinRemoteRefreshNotifications?.()", null)
                }
                if (selectFilesAgain) {
                    selectFilesAgain = false
                    Toast.makeText(this, R.string.file_selection_interrupted, Toast.LENGTH_LONG).show()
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
                    val account = payload.optString("account").takeIf { it.isNotBlank() && it != "null" }
                    if (pendingPushTap && account == null) { showConnectionFailure(); return }
                    currentAccountId = account
                    if (pendingPushTap && !RemotePush.confirmTap(applicationContext, account)) remotePushTarget = null
                    pendingPushTap = false
                    val selection = RemoteWebFlow.tunnelSelection(payload.getString("body"), remotePushTarget?.first)
                    val tunnel = selection?.url
                    currentDeviceId = selection?.deviceId
                    RemotePush.login(applicationContext, selection?.deviceId, account)
                    if (tunnel != null) remotePushTarget?.let { target ->
                        resumePage = tunnel.buildUpon().path("/chat/" + target.second).build()
                        remotePushTarget = null
                    }
                    rememberSession(true)
                    didRetryHarness = false
                    if (tunnel == null) showUnavailable(R.string.no_tunnel, R.string.no_tunnel_detail)
                    else openHarness(tunnel)
                }
                401 -> {
                    rememberSession(false)
                    RemotePush.authLost(applicationContext)
                    remotePushTarget = null
                    currentAccountId = null
                    pendingPushTap = false
                    showSignIn()
                }
                403 -> {
                    // The devices endpoint checks the session before Remote permissions.
                    rememberSession(true)
                    showUnavailable(R.string.access_denied, R.string.access_denied_detail)
                }
                else -> showConnectionFailure()
            }
        } catch (_: JSONException) {
            showConnectionFailure()
        }
    }

    private fun retryHarnessOnce(tunnel: Uri, failed: Uri): Boolean {
        // Only retry the clean initial page, never a code exchange or a redirect URL.
        val page = resumePage ?: tunnel
        if (didRetryHarness || page.query != null || failed.query != null ||
            !RemoteWebFlow.sameOrigin(page, tunnel) ||
            page.encodedPath.orEmpty().ifEmpty { "/" } != failed.encodedPath.orEmpty().ifEmpty { "/" }) return false
        didRetryHarness = true
        stop()
        harnessRetry = Runnable {
            harnessRetry = null
            open(page.toString(), Destination.Harness(tunnel))
        }.also { handler.postDelayed(it, 1500L) }
        updateSystemBack()
        showHarnessProgress()
        return true
    }

    private fun isConnectingHarness() = harnessRetry != null ||
        (destination is Destination.Harness && !gatewaySigningIn && !harnessOpened)

    private fun showHarnessProgress() =
        screen.progress(headerTitle = R.string.app_name, cancel = ::cancelHarnessConnection)

    private fun cancelHarnessConnection() {
        if (isConnectingHarness()) showUnavailable(R.string.connection_cancelled, null)
    }

    private fun openHarness(tunnel: Uri) {
        resumePage = resumePage?.takeIf { RemoteWebFlow.sameOrigin(it, tunnel) }
        val page = resumePage ?: tunnel
        open(page.toString(), Destination.Harness(tunnel))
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

    private fun showUnavailable(title: Int, detail: Int?) {
        unload()
        screen.unavailable(title, detail, sessionConfirmed, ::connect, ::signOut)
        updates.present()
    }

    private fun rememberSession(present: Boolean) {
        sessionConfirmed = present
        preferences.edit().putBoolean(SESSION_HINT, present).apply()
        CookieManager.getInstance().flush()
    }

    private fun signOut() {
        sessionConfirmed = false
        unload()
        screen.progress()
        RemotePush.logout(applicationContext) { finishLocalSignOut() }
    }

    private fun finishLocalSignOut() {
        remotePushTarget = null
        currentDeviceId = null
        completionNotifications.signOut()
        resumePage = null
        selectFilesAgain = false
        downloads.reset()
        unload()
        screen.progress()
        preferences.edit().remove(SESSION_HINT).apply()
        val cookies = CookieManager.getInstance()
        fun clearCookiesAndRestoreLanguage(languageCookie: String?) {
            cookies.removeAllCookies {
                android.webkit.WebStorage.getInstance().deleteAllData()
                fun finishSignOut() {
                    cookies.flush()
                    if (!isDestroyed) showSignIn()
                }
                if (languageCookie == null) finishSignOut()
                else cookies.setCookie(RemoteWebFlow.AUTH_CENTER_ORIGIN, languageCookie) { finishSignOut() }
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
            clearCookiesAndRestoreLanguage(
                authCenterLanguagePreference(cookies)?.let(RemoteWebFlow::restoreAuthCenterLanguageCookie),
            )
        } else {
            // After dropping session cookies, any remaining language value was saved by Auth Center.
            cookies.removeSessionCookies {
                clearCookiesAndRestoreLanguage(
                    authCenterLanguagePreference(cookies)?.let(RemoteWebFlow::restoreLegacyAuthCenterLanguageCookie),
                )
            }
        }
        webView.clearHistory()
    }

    @Deprecated("Handles back navigation within the active WebView")
    override fun onBackPressed() {
        if (canHandleBack()) handleBack() else super.onBackPressed()
    }

    private fun canHandleBack() = isLogin() || loginRetry != null || isConnectingHarness() ||
        (harnessOpened && !showingConnectionOptions)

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
        if (isConnectingHarness()) {
            cancelHarnessConnection()
            return
        }
        if (isLogin() || loginRetry != null) {
            showSignIn()
            return
        }
        val harness = destination as? Destination.Harness ?: return
        if (canReturnWithinHarness(harness.target)) webView.goBack() else showConnectionOptions()
    }

    private fun showConnectionOptions() {
        showingConnectionOptions = true
        downloads.cancelTransfer()
        updateSystemBack()
        cancelMicrophoneRequest()
        screen.connectionOptions(
            sessionConfirmed = sessionConfirmed,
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
        screen.dismissAbout()
        updates.close()
        downloads.reset()
        stop()
        destroyBrowser(webView)
        super.onDestroy()
    }

    private fun destroyBrowser(view: WebView) {
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        view.destroy()
    }

    private companion object {
        const val CONNECTION_BRIDGE = "PenguinRemoteConnection"
        const val MICROPHONE_BRIDGE = "PenguinRemoteMicrophone"
        const val REQUEST_MICROPHONE = 1000
        const val HTTP_ERROR_GRACE_MS = 1_000L
        const val PAGE_TIMEOUT_MS = 20_000L
        const val POPUP_TIMEOUT_MS = 60_000L
        const val SESSION_HINT = "session_may_exist"
        const val STATE_HARNESS_PAGE = "harness_page"
        const val STATE_SELECT_FILES_AGAIN = "select_files_again"
        const val STATE_NEXT_FILE_REQUEST = "next_file_request"
    }
}
