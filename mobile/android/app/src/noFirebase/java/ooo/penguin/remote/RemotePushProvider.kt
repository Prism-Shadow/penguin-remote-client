package ooo.penguin.remote

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

internal object RemotePushProvider {
    fun isAvailable(context: Context) = false
    fun refreshToken(context: Context) = Unit
    fun start(context: Context) = Unit
}

class RemotePushService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
