package com.duoopen.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.duoopen.MainActivity
import com.duoopen.R

/** One-tap reminder after a reboot: Android lets only an app on screen reopen the system log. */
object ResumeNotice {
    private const val CHANNEL = "smooth"
    private const val ID = 1

    fun show(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Plynulý režim", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle("Fold Duo: zapnúť plynulý režim")
            .setContentText("Ťukni a povoľ prístup k záznamom")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // Without the notification permission this is silently dropped; the app still works.
        runCatching { nm.notify(ID, n) }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }
}
