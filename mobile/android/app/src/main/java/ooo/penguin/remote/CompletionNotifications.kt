package ooo.penguin.remote

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

internal class CompletionNotifications(private val activity: Activity) {
    private val manager = activity.getSystemService(NotificationManager::class.java)
    private val preferences = activity.getSharedPreferences("completion_notifications", Activity.MODE_PRIVATE)
    var requestingPermission = false
        private set
    private var permissionReply: ((String) -> Unit)? = null

    fun requestOnFirstLaunch() {
        if (Build.VERSION.SDK_INT < 33 || requestingPermission || permission() != "default" ||
            preferences.getBoolean(ASKED, false) || preferences.getBoolean(STARTUP_PROMPT, false)
        ) return

        preferences.edit().putBoolean(STARTUP_PROMPT, true).apply()
        requestPermission()
    }

    fun receive(message: String, target: Uri, active: Boolean, reply: (String) -> Unit) {
        if (message.toByteArray(Charsets.UTF_8).size > 2048) return
        val data = try { JSONObject(message) } catch (_: JSONException) { return }
        val action = data.optString("action")
        when (action) {
            "settings" -> if (data.has("enabled")) RemotePush.settings(activity.applicationContext, data.optBoolean("enabled"))
            "status", "permission" -> {
                val id = data.optInt("id")
                if (id <= 0) return
                val respond: (String) -> Unit = {
                    reply(JSONObject().put("id", id).put("permission", it).toString())
                }
                if (action == "permission" && active && activity.hasWindowFocus()) {
                    requestPermission(respond)
                } else {
                    respond(permission())
                }
            }
            "notify" -> if (active && permission() == "granted") {
                val tag = data.optString("tag")
                if (tag == ENABLED_TAG) {
                    show(tag, R.string.notifications_enabled, R.string.notifications_enabled_detail, null)
                } else if (tag.startsWith(TASK_TAG)) {
                    val id = tag.removePrefix(TASK_TAG)
                    if (sessionId.matches(id)) {
                        val page = Uri.Builder().scheme("https").authority(target.host)
                            .appendPath("chat").appendPath(id).build()
                        RemotePush.displayLocalCompletion {
                            show(tag, null, R.string.task_completed_detail, page, data.opt("body") as? String ?: "")
                        }
                    }
                }
            }
        }
    }

    private fun permission(): String {
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return if (preferences.getBoolean(ASKED, false) &&
                !activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) "denied" else "default"
        }
        val channel = manager.getNotificationChannel(CHANNEL)
        return if (manager.areNotificationsEnabled() && channel?.importance != NotificationManager.IMPORTANCE_NONE)
            "granted" else "denied"
    }

    private fun requestPermission(reply: ((String) -> Unit)? = null) {
        val current = permission()
        if (Build.VERSION.SDK_INT < 33 || current != "default" || requestingPermission) {
            reply?.invoke(current)
            return
        }
        requestingPermission = true
        permissionReply = reply
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_PERMISSION)
    }

    fun onPermissionResult(grantResults: IntArray) {
        requestingPermission = false
        if (grantResults.isNotEmpty()) preferences.edit().putBoolean(ASKED, true).apply()
        val reply = permissionReply
        permissionReply = null
        reply?.invoke(permission())
        RemotePush.synchronize(activity.applicationContext)
    }

    fun cancelPermissionReply() {
        permissionReply = null
    }

    private fun show(tag: String, title: Int?, detail: Int, page: Uri?, body: String = "") {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, activity.getString(R.string.notifications_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val intent = Intent(activity, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (page != null) {
            val token = preferences.getString(TAP_TOKEN, null) ?: UUID.randomUUID().toString().also {
                preferences.edit().putString(TAP_TOKEN, it).apply()
            }
            intent.action = OPEN_CONVERSATION
            intent.data = page
            intent.putExtra(TAP_TOKEN, token)
        }
        val tap = PendingIntent.getActivity(activity, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val text = body.trim().ifBlank { activity.getString(detail) }
        val notice = Notification.Builder(activity, CHANNEL)
            .setSmallIcon(R.drawable.ic_penguin_remote_notification)
            // The system already displays the app name above a task completion.
            .apply { title?.let { setContentTitle(activity.getString(it)) } }
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        manager.notify(tag, NOTIFICATION_ID, notice)
    }

    fun takePage(intent: Intent): Uri? {
        if (intent.action != OPEN_CONVERSATION) return null
        val token = preferences.getString(TAP_TOKEN, null) ?: return null
        if (intent.getStringExtra(TAP_TOKEN) != token) return null
        val page = intent.data ?: return null
        val parts = page.pathSegments
        if (parts.size != 2 || parts[0] != "chat" || !sessionId.matches(parts[1]) ||
            !RemoteWebFlow.sameOrigin(page, page) || page.query != null || page.fragment != null
        ) return null
        intent.removeExtra(TAP_TOKEN)
        return page
    }

    fun signOut() = clearForAccount(activity)


    companion object {
        fun clearForAccount(context: Context) {
            context.getSharedPreferences("completion_notifications", Context.MODE_PRIVATE).edit().remove(TAP_TOKEN).apply()
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.activeNotifications.filter { it.id == NOTIFICATION_ID && it.notification.channelId == CHANNEL }
                .forEach { manager.cancel(it.tag, it.id) }
        }


        const val BRIDGE = "PenguinRemoteCompletion"
        const val REQUEST_PERMISSION = 1100
        private const val NOTIFICATION_ID = 9431
        private const val CHANNEL = "harness-completion"
        private const val ASKED = "asked"
        private const val STARTUP_PROMPT = "startup_permission_prompt"
        private const val TAP_TOKEN = "completion_tap_token"
        private const val OPEN_CONVERSATION = "ooo.penguin.remote.OPEN_COMPLETED_CONVERSATION"
        private const val TASK_TAG = "penguin-task-"
        private const val ENABLED_TAG = "penguin-notifications-enabled"
        private val sessionId = Regex("[A-Za-z0-9_-]{1,160}")
    }
}
