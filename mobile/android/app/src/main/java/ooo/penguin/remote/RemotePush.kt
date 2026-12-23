package ooo.penguin.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal object RemotePush {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val generation = AtomicLong()
    private var activityResumed = false
    private var windowFocused = false
    @Volatile private var authenticated = false
    @Volatile private var enabled = false
    @Volatile private var providerReady = false
    @Volatile private var capabilityReadyUntil = 0L
    @Volatile private var providerReadyUntil = 0L
    private var nextRenewal = 0L
    private var retryAt = 0L
    private var retryDelay = 20_000L
    private var syncScheduled = false
    private var syncAgain = false
    @Volatile private var currentDevice: String? = null
    val ready: Boolean get() = authenticated && enabled && providerReady && System.currentTimeMillis() < minOf(capabilityReadyUntil, providerReadyUntil)
    private var started = false
    private var pendingTapAccount: String? = null
    private var pendingTapBinding: String? = null

    private fun preferences(context: Context) = context.getSharedPreferences("remote_push", Context.MODE_PRIVATE)

    @Synchronized fun start(context: Context) {
        if (!started) {
            started = true
            executor.scheduleWithFixedDelay({
                runCatching {
                    retryRevocations(context)
                    if (authenticated) {
                        refreshBinding(context)
                        refreshCapability(context)
                    }
                }
            }, 0, 20, TimeUnit.SECONDS)
        }
        RemotePushProvider.start(context)
    }

    @Synchronized fun tokenChanged(context: Context, token: String) {
        val prefs = preferences(context)
        if (prefs.getString("token", null) != token) {
            clearProvider()
            clearReceiveAuthorization(context)
            nextRenewal = 0
            retryAt = 0
            prefs.edit().remove("invalidToken").remove("invalidTokenRefreshAt").apply()
            generation.incrementAndGet()
        }
        prefs.edit().putString("token", token).apply()
        if (prefs.getBoolean("authenticated", false)) {
            authenticated = true
            enabled = prefs.getBoolean("enabled", false)
        }
        synchronize(context)
    }

    @Synchronized fun beginProbe(context: Context) {
        generation.incrementAndGet()
        invalidateChangedSession(context)
        clearProvider()
        capabilityReadyUntil = 0
        retryAt = 0
    }

    private fun clearProvider() {
        providerReady = false
        providerReadyUntil = 0
    }

    private fun clearReceiveAuthorization(context: Context) {
        clearProvider()
        pendingTapAccount = null
        pendingTapBinding = null
        preferences(context).edit().remove("receiveAuthorized").remove("leaseExpiresAt").remove("sessionFingerprint").remove("tapToken").apply()
        cancelDisplayed(context)
    }

    // The local WebView cookie may change before the next account probe or
    // registration. Compare only its hashed session identity. Failure to read
    // the cookie store is inconclusive and does not revoke a confirmed binding.
    private fun invalidateChangedSession(context: Context): Boolean {
        val prefs = preferences(context)
        val previous = prefs.getString("sessionFingerprint", null) ?: return false
        val current = runCatching { CookieManager.getInstance().getCookie(RemoteWebFlow.GO_ORIGIN) }
        if (current.isFailure || RemotePushPolicy.sessionFingerprint(current.getOrNull()) == previous) return false
        clearReceiveAuthorization(context)
        clearProvider()
        return true
    }

    @Synchronized fun activityResumed(resumed: Boolean, focused: Boolean) {
        activityResumed = resumed
        windowFocused = focused
    }

    @Synchronized fun windowFocusChanged(focused: Boolean) {
        windowFocused = focused
    }

    @Synchronized fun displayLocalCompletion(show: () -> Unit) {
        if (authenticated && RemotePushPolicy.shouldDisplayLocalNotification(activityResumed, windowFocused, ready)) show()
    }

    @Synchronized fun login(context: Context, device: String?, account: String?) {
        beginProbe(context)
        if (account != null && preferences(context).getString("account", null)?.let { it != account } == true) retireBinding(context)
        if (currentDevice != device) capabilityReadyUntil = 0
        currentDevice = device
        authenticated = true
        preferences(context).edit().putBoolean("authenticated", true).apply()
        enabled = preferences(context).getBoolean("enabled", false)
        synchronize(context)
    }

    @Synchronized fun settings(context: Context, value: Boolean) {
        if (enabled == value) return
        enabled = value
        generation.incrementAndGet()
        retryAt = 0
        clearProvider()
        preferences(context).edit().putBoolean("enabled", value).apply()
        synchronize(context)
    }

    private data class Reply(val status: Int, val body: JSONObject?)

    private fun session(cookie: String): Reply? = runCatching {
        val result = request("/api/session", cookie, null, null)
        if (result.first != 200) return Reply(result.first, null)
        val account = JSONObject(result.second)
        // Only a conclusive account rejection invalidates push reception.
        if (account.has("user") && account.isNull("user")) return Reply(401, null)
        if (account.optJSONObject("user")?.optString("id").isNullOrBlank() ||
            account.optString("csrfToken").isBlank()) return null
        Reply(200, account)
    }.getOrNull()

    @Synchronized fun synchronize(context: Context) {
        if (!authenticated || !RemotePushProvider.isAvailable(context)) return
        if (syncScheduled) { syncAgain = true; return }
        syncScheduled = true
        val expected = generation.get()
        executor.execute {
            try {
                register(context, expected)
            } finally {
                synchronized(this) {
                    syncScheduled = false
                    if (syncAgain) {
                        syncAgain = false
                        synchronize(context)
                    }
                }
            }
        }
    }

    private fun current(expected: Long, cookie: String): Boolean =
        authenticated && generation.get() == expected && CookieManager.getInstance().getCookie(RemoteWebFlow.GO_ORIGIN) == cookie

    private fun notificationsAllowed(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel("harness-completion")?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun requested(context: Context): Boolean = enabled && notificationsAllowed(context)

    private fun failed(expected: Long) = synchronized(this) {
        if (generation.get() == expected) {
            clearProvider()
            retryAt = System.currentTimeMillis() + retryDelay
            retryDelay = (retryDelay * 2).coerceAtMost(300_000)
        }
    }

    private fun scheduleRecovery(context: Context) = synchronized(this) {
        if (System.currentTimeMillis() >= retryAt && !syncScheduled) {
            retryAt = System.currentTimeMillis() + retryDelay
            synchronize(context)
        }
    }

    private fun applyProvider(context: Context, response: JSONObject, requested: Boolean, token: String, cookie: String) {
        val prefs = preferences(context)
        val invalid = response.optBoolean("tokenInvalid")
        val now = System.currentTimeMillis()
        val leaseExpiresAt = response.optLong("leaseExpiresAt", 0L)
        val fingerprint = RemotePushPolicy.sessionFingerprint(cookie)
        val confirmed = fingerprint != null && RemotePushPolicy.confirmedBinding(response.optBoolean("enabled"), invalid, leaseExpiresAt, now)
        providerReady = requested && confirmed && response.optBoolean("providerConfigured")
        providerReadyUntil = if (providerReady) minOf(now + 60_000, leaseExpiresAt) else 0
        if (leaseExpiresAt > 0) nextRenewal = leaseExpiresAt - 86_400_000
        else if (nextRenewal == 0L) nextRenewal = now + 3_600_000
        prefs.edit().putBoolean("receiveAuthorized", confirmed).putLong("leaseExpiresAt", leaseExpiresAt)
            .putString("sessionFingerprint", fingerprint).apply()
        if (invalid && (prefs.getString("invalidToken", null) != token || now >= prefs.getLong("invalidTokenRefreshAt", 0))) {
            prefs.edit().putString("invalidToken", token).putLong("invalidTokenRefreshAt", now + 300_000).apply()
            RemotePushProvider.refreshToken(context)
        }
    }

    private fun register(context: Context, expected: Long) {
        val prefs = preferences(context)
        val token = prefs.getString("token", null) ?: return failed(expected)
        val cookie = CookieManager.getInstance().getCookie(RemoteWebFlow.GO_ORIGIN)
        if (cookie == null) {
            synchronized(this) { if (authenticated && generation.get() == expected) authLost(context) }
            return
        }
        synchronized(this) {
            if (!current(expected, cookie)) return
            invalidateChangedSession(context)
        }
        val session = session(cookie)
        if (session?.status == 401) {
            synchronized(this) { if (current(expected, cookie)) authLost(context) }
            return
        }
        val account = session?.body?.optJSONObject("user")?.optString("id").orEmpty()
        if (account.isBlank()) return failed(expected)
        var wanted: Boolean
        var id: String
        var revision: String?
        synchronized(this) {
            if (!current(expected, cookie)) return
            if (prefs.getString("account", null)?.let { it != account } == true) retireBinding(context)
            prefs.edit().putString("account", account).apply()
            wanted = requested(context)
            id = installationId(context)
            revision = prefs.getString("revision", null)
        }
        fun registration(): JSONObject = JSONObject().put("installationId", id).put("token", token)
            .put("enabled", wanted).put("platform", "android").put("environment", "production").also { body ->
                revision?.let { body.put("previousRevision", it) }
            }
        var reply = write("register", registration(), cookie, account)
        if (reply?.status == 409) {
            val status = write("status", JSONObject().put("installationId", id), cookie, account)
            synchronized(this) {
                if (!current(expected, cookie)) return
                if (status?.status == 401) { authLost(context); return }
                if (status?.status == 200 && status.body?.has("revision") == true) {
                    if (status.body.optString("bindingId") != prefs.getString("bindingId", null)) clearReceiveAuthorization(context)
                    revision = status.body.getString("revision")
                } else if (status?.status == 404) {
                    retireBinding(context)
                    id = installationId(context)
                    revision = null
                    prefs.edit().putString("account", account).apply()
                } else return failed(expected)
            }
            reply = write("register", registration(), cookie, account)
        }
        val response = reply?.body
        val binding = response?.optString("bindingId").orEmpty()
        synchronized(this) {
            if (!current(expected, cookie)) {
                if (binding.isNotBlank() && (!authenticated || prefs.getString("installation", null) != id)) {
                    queueRevocation(context, id, binding)
                }
                return
            }
            if (reply?.status == 401) { authLost(context); return }
            if (reply == null || reply.status !in 200..299 || response?.has("revision") != true || binding.isBlank()) {
                return failed(expected)
            }
            if (prefs.getString("bindingId", null)?.let { it != binding } == true) clearReceiveAuthorization(context)
            prefs.edit().putString("revision", response.getString("revision")).putString("bindingId", binding).putString("registeredToken", token).apply()
            applyProvider(context, response, wanted, token, cookie)
            if (response.optLong("leaseExpiresAt", 0L) <= 0) nextRenewal = System.currentTimeMillis() + 3_600_000
            retryDelay = 20_000
            retryAt = 0
        }
        refreshCapability(context)
    }

    private fun refreshBinding(context: Context) {
        if (!RemotePushProvider.isAvailable(context)) return
        val expected = generation.get()
        val prefs = preferences(context)
        val id = prefs.getString("installation", null)
        val binding = prefs.getString("bindingId", null)
        val account = prefs.getString("account", null)
        val token = prefs.getString("token", null)
        val cookie = CookieManager.getInstance().getCookie(RemoteWebFlow.GO_ORIGIN)
        if (cookie == null) {
            synchronized(this) { if (authenticated && generation.get() == expected) authLost(context) }
            return
        }
        if (id == null || binding == null || account == null || token == null || prefs.getString("registeredToken", null) != token) {
            synchronized(this) { if (generation.get() == expected) clearProvider() }
            scheduleRecovery(context)
            return
        }
        synchronized(this) {
            if (!current(expected, cookie)) return
            invalidateChangedSession(context)
            if (prefs.getString("sessionFingerprint", null) != RemotePushPolicy.sessionFingerprint(cookie) || RemotePushPolicy.sessionFingerprint(cookie) == null) {
                clearProvider()
                scheduleRecovery(context)
                return
            }
        }
        val reply = write("status", JSONObject().put("installationId", id), cookie, account)
        synchronized(this) {
            if (!authenticated || generation.get() != expected || prefs.getString("bindingId", null) != binding) return
            if (!current(expected, cookie)) {
                clearReceiveAuthorization(context)
                clearProvider()
                scheduleRecovery(context)
                return
            }
            val response = reply?.body
            when (RemotePushPolicy.bindingStatus(reply?.status ?: 0, binding, response?.optString("bindingId"))) {
                RemotePushPolicy.BindingStatus.ACCOUNT_LOST -> {
                    authLost(context)
                    return
                }
                RemotePushPolicy.BindingStatus.BINDING_LOST -> {
                    clearReceiveAuthorization(context)
                    clearProvider()
                    scheduleRecovery(context)
                    return
                }
                RemotePushPolicy.BindingStatus.UNAVAILABLE -> {
                    clearProvider()
                    scheduleRecovery(context)
                    return
                }
                RemotePushPolicy.BindingStatus.CURRENT -> Unit
            }
            if (response == null) return
            val wanted = requested(context)
            applyProvider(context, response, wanted, token, cookie)
            if (response.optBoolean("enabled") != wanted || System.currentTimeMillis() >= nextRenewal) {
                scheduleRecovery(context)
            }
        }
    }

    private fun installationId(context: Context): String = preferences(context).getString("installation", null)
        ?: UUID.randomUUID().toString().also { preferences(context).edit().putString("installation", it).apply() }

    @Synchronized private fun queueRevocation(context: Context, id: String, binding: String) {
        val prefs = preferences(context)
        val queue = prefs.getStringSet("revocations", emptySet()).orEmpty().toMutableSet()
        queue.add("$id:$binding")
        prefs.edit().putStringSet("revocations", queue).apply()
    }

    @Synchronized private fun retireBinding(context: Context) {
        val prefs = preferences(context)
        val id = prefs.getString("installation", null)
        val binding = prefs.getString("bindingId", null)
        if (id != null && binding != null) queueRevocation(context, id, binding)
        prefs.edit().remove("installation").remove("revision").remove("bindingId").remove("registeredToken").remove("account").remove("tapToken").remove("receiveAuthorized").remove("leaseExpiresAt").remove("sessionFingerprint").apply()
        clearProvider()
        capabilityReadyUntil = 0
        nextRenewal = 0
        pendingTapAccount = null
        pendingTapBinding = null
        cancelDisplayed(context)
    }

    private fun retryRevocations(context: Context) {
        val prefs = preferences(context)
        val queue = prefs.getStringSet("revocations", emptySet()).orEmpty().toList()
        for (item in queue) {
            val parts = item.split(":", limit = 2)
            if (parts.size != 2) continue
            val body = JSONObject().put("installationId", parts[0]).put("bindingId", parts[1])
            val result = runCatching { request("/api/remote/push/devices/revoke", "", body, null) }.getOrNull()
            if (result != null && result.first in 200..299) removeRevocation(context, item)
        }
    }

    @Synchronized private fun removeRevocation(context: Context, item: String) {
        val prefs = preferences(context)
        val remaining = prefs.getStringSet("revocations", emptySet()).orEmpty().toMutableSet()
        remaining.remove(item)
        prefs.edit().putStringSet("revocations", remaining).apply()
    }

    @Synchronized fun authLost(context: Context) {
        authenticated = false
        generation.incrementAndGet()
        providerReady = false
        capabilityReadyUntil = 0
        currentDevice = null
        enabled = false
        preferences(context).edit().remove("authenticated").remove("enabled").remove("tapToken").apply()
        retireBinding(context)
        executor.execute { retryRevocations(context) }
    }

    fun logout(context: Context, complete: () -> Unit) {
        val cookie = CookieManager.getInstance().getCookie(RemoteWebFlow.GO_ORIGIN)
        authLost(context)
        if (!cookie.isNullOrBlank()) executor.execute {
            runCatching { request("/api/auth/logout", cookie, JSONObject(), null) }
        }
        // Clear local account state immediately. Revocation is persisted/retried independently of the cookie.
        complete()
    }

    private fun cancelDisplayed(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.id == 9432 }.forEach { manager.cancel(it.tag, it.id) }
        CompletionNotifications.clearForAccount(context)
    }

    private fun refreshCapability(context: Context) {
        val device = currentDevice ?: return
        val cookie = CookieManager.getInstance().getCookie(RemoteWebFlow.GO_ORIGIN) ?: return
        val expected = generation.get()
        val response = runCatching { request("/api/remote/devices", cookie, null, null) }.getOrNull()
        synchronized(this) {
            if (!current(expected, cookie) || currentDevice != device) return
            if (response?.first == 401) {
                authLost(context)
                return
            }
            val ready = response?.first == 200 && RemoteWebFlow.completionPushReady(response.second, device)
            capabilityReadyUntil = if (ready) System.currentTimeMillis() + 30_000 else 0
        }
    }
    private fun write(action: String, body: JSONObject, cookie: String, accountId: String): Reply? = runCatching {
        repeat(2) {
            val session = session(cookie) ?: return null
            if (session.status != 200) return session
            val account = session.body ?: return null
            if (account.optJSONObject("user")?.optString("id") != accountId) return Reply(401, null)
            val result = request("/api/remote/push/devices/$action", cookie, body, account.optString("csrfToken"))
            if (result.first != 403) return Reply(result.first, runCatching { JSONObject(result.second) }.getOrNull())
        }
        null
    }.getOrNull()

    private fun request(path: String, cookie: String, body: JSONObject?, csrf: String?): Pair<Int, String> {
        val connection = URL(RemoteWebFlow.GO_ORIGIN + path).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            if (cookie.isNotBlank()) connection.setRequestProperty("Cookie", cookie)
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Origin", RemoteWebFlow.GO_ORIGIN)
                if (csrf != null) connection.setRequestProperty("x-csrf-token", csrf)
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } finally { connection.disconnect() }
    }

    @Synchronized fun takeTarget(context: Context, intent: Intent): Pair<String, String>? {
        val token = preferences(context).getString("tapToken", null) ?: return null
        if (intent.getStringExtra("remotePushTapToken") != token) return null
        val binding = intent.getStringExtra("remotePushBindingId") ?: return null
        val account = preferences(context).getString("account", null) ?: return null
        if (binding != preferences(context).getString("bindingId", null)) return null
        pendingTapAccount = account
        pendingTapBinding = binding
        val device = intent.getStringExtra("remoteDeviceId") ?: return null
        val session = intent.getStringExtra("sessionId") ?: return null
        if (device.isBlank() || !Regex("[A-Za-z0-9_-]{1,160}").matches(session)) return null
        intent.removeExtra("remotePushTapToken")
        intent.removeExtra("remoteDeviceId")
        intent.removeExtra("sessionId")
        return device to session
    }

    @Synchronized fun confirmTap(context: Context, account: String?): Boolean {
        val binding = pendingTapBinding
        val matches = account != null && account == pendingTapAccount && binding != null && binding == preferences(context).getString("bindingId", null)
        pendingTapBinding = null
        pendingTapAccount = null
        return matches
    }

    @Synchronized fun display(context: Context, data: Map<String, String>) {
        if (data["type"] != "remote.task.completed") return
        val prefs = preferences(context)
        val binding = data["bindingId"] ?: return
        if (prefs.getBoolean("receiveAuthorized", false) && invalidateChangedSession(context)) return
        if (!RemotePushPolicy.canReceive(
                prefs.getBoolean("authenticated", false), prefs.getBoolean("enabled", false),
                prefs.getBoolean("receiveAuthorized", false), notificationsAllowed(context),
                prefs.getString("account", null), prefs.getString("bindingId", null), binding,
                prefs.getString("token", null), prefs.getString("registeredToken", null),
                prefs.getLong("leaseExpiresAt", 0L), System.currentTimeMillis()
            )) return
        val event = data["eventId"] ?: return
        val device = data["remoteDeviceId"] ?: return
        val session = data["sessionId"] ?: return
        if (!Regex("[A-Za-z0-9_-]{1,160}").matches(session)) return
        val key = "$device:$event"
        val seen = prefs.getString("lastEvents", "").orEmpty().split("\n").filter { it.isNotEmpty() }
        if (key in seen) return
        prefs.edit().putString("lastEvents", (seen + key).takeLast(128).joinToString("\n")).apply()
        if (!RemotePushPolicy.shouldDisplaySystemNotification(activityResumed, windowFocused)) return
        val title = data["sessionTitle"].orEmpty().take(160).ifBlank { "会话" }
        val text = "「$title」已完成，点击查看"
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "harness-completion"
        manager.createNotificationChannel(NotificationChannel(channel, context.getString(R.string.notifications_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val tapToken = prefs.getString("tapToken", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("tapToken", it).apply()
        }
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setData(Uri.Builder().scheme("penguin-push").authority("completion").appendPath(device).appendPath(session).build())
            .putExtra("remoteDeviceId", device).putExtra("sessionId", session).putExtra("remotePushTapToken", tapToken).putExtra("remotePushBindingId", binding)
        val tap = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_penguin_remote_notification)
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(tap).setAutoCancel(true).build()
        runCatching { manager.notify(key, 9432, notice) }
    }
}
