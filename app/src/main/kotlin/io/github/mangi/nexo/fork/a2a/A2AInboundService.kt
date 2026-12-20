package io.github.mangi.nexo.fork.a2a

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.NexoUiContract

internal open class A2AInboundService : A2AInboundListenerService() {
    override fun createTaskHandler(): A2AInboundTaskHandler =
        inboundTaskHandler(applicationContext, A2ADatabase.get(applicationContext).dao())

    override fun notification(channel: String, text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            NexoUiContract.launchIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, io.github.mangi.nexo.fork.a2a.A2AInboundService::class.java).setAction(A2AInboundCommands.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Nexo A2A endpoint")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object : A2AInboundCommands(A2AInboundService::class.java)
}
