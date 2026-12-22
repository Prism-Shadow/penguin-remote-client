package ooo.penguin.remote

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

internal object RemotePushProvider {
    fun isAvailable(context: Context) = FirebaseApp.getApps(context).isNotEmpty()
    fun refreshToken(context: Context) {
        if (isAvailable(context)) FirebaseMessaging.getInstance().deleteToken().addOnCompleteListener { start(context) }
    }
    fun start(context: Context) {
        if (!isAvailable(context)) return
        runCatching {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                RemotePush.tokenChanged(context, token)
            }
        }
    }
}

class RemotePushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = RemotePush.tokenChanged(applicationContext, token)
    override fun onMessageReceived(message: RemoteMessage) = RemotePush.display(applicationContext, message.data)
}
