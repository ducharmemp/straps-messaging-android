package straps.message.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

internal object InboxAlerts {
    private const val CHANNEL = "incoming"
    private const val OPEN = "straps.message.android.OPEN_CONVERSATION"

    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val manager = context.getSystemService(NotificationManager::class.java)!!
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun target(intent: Intent): ConversationKey? {
        if (intent.action != OPEN || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        val parts = intent.data?.pathSegments ?: return null
        return if (parts.size == 2) ConversationKey(parts[0], parts[1]) else null
    }

    fun launch(context: Context, key: ConversationKey) = Intent(context, MainActivity::class.java).apply {
        action = OPEN
        data = Uri.Builder().scheme("straps").authority("inbox").appendPath(key.pair).appendPath(key.id).build()
        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }

    fun clearRead(context: Context, history: List<straps.message.ChatEntry>) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val unread = Conversations.group(history, emptyList()).filterValues { chat -> chat.rows.any { it.unread } }.keys
            .map { launch(context, it).dataString }.toSet()
        manager.activeNotifications.filter { it.id == 2 && it.tag !in unread }.forEach { manager.cancel(it.tag, it.id) }
    }

    fun post(context: Context, key: ConversationKey, title: String) {
        if (!allowed(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Messages and requests", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = launch(context, key)
        val tap = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText("Tap to open the conversation").setContentIntent(tap)
            .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true).build()
        manager.notify(intent.dataString, 2, notification)
    }
}
