package ru.zetchat.app

import android.Manifest
import android.app.NotificationChannel
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

object ZetNotifications {
    fun channel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                context.getString(R.string.push_channel_id),
                "Сообщения и ответы",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Новые сообщения и события ZETchat"
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    fun show(context: Context, data: Map<String, String>, messageId: String?) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        channel(context)
        val title = data["title"]?.trim()?.takeIf(String::isNotBlank)?.take(100) ?: "ZETchat"
        val genericBody = data["body"]?.trim()?.takeIf(String::isNotBlank)?.take(300) ?: "У вас новое уведомление"
        val target = Site.url(data["url"])?.toString() ?: Site.home
        val idKey = data["notificationId"]?.take(160) ?: messageId?.take(160) ?: java.util.UUID.randomUUID().toString()
        val tap = Intent(context, MainActivity::class.java)
            .setData(Uri.Builder().scheme("zetchat-internal").authority("notification").appendPath(idKey).build())
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("zetchat_url", target)
        val pending = PendingIntent.getActivity(context, 0, tap, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val chatId = Site.url(target)?.pathSegments?.takeIf { it.size == 2 && it[0] == "chat" }?.get(1)
            ?.takeIf { data["kind"] == "chat" && PushPreview.isId(it) }
        val isLocked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        val localText = if (!isLocked && chatId != null) data["preview"]?.let {
            PushPreview.decrypt(context, chatId, idKey, it)
        } else null
        val localAvatar = if (!isLocked && chatId != null) PushPreview.avatar(context, chatId) else null
        val visibleTitle = if (isLocked && chatId != null) "Новое сообщение" else title
        val body = if (isLocked && chatId != null) "Откройте ZETchat, чтобы прочитать сообщение." else localText ?: genericBody
        val channelId = context.getString(R.string.push_channel_id)
        val publicVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("ZETchat")
            .setContentText(if (chatId != null) "Новое сообщение" else "Новое уведомление")
            .setContentIntent(pending)
            .build()
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(localAvatar ?: BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            .setColor(0xFF80CBC4.toInt())
            .setContentTitle(visibleTitle).setContentText(body)
            .setPublicVersion(publicVersion)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(if (data["kind"] == "chat") NotificationCompat.CATEGORY_MESSAGE else NotificationCompat.CATEGORY_SOCIAL)
            .setContentIntent(pending).setAutoCancel(true)
        if (chatId != null && !isLocked && (localAvatar != null || localText != null)) {
            val person = Person.Builder().setName(visibleTitle).apply {
                localAvatar?.let { setIcon(IconCompat.createWithBitmap(it)) }
            }.build()
            builder.setStyle(NotificationCompat.MessagingStyle(Person.Builder().setName("Вы").build())
                .setGroupConversation(false)
                .addMessage(body, System.currentTimeMillis(), person))
        } else if (chatId == null) {
            val image = Site.url(data["imageUrl"])?.let(::downloadImage)
            if (image != null) builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(image).setSummaryText(body))
        }
        try { manager.notify(idKey, 1, builder.build()) } catch (_: SecurityException) { }
    }

    internal fun downloadImage(uri: Uri): Bitmap? {
        var connection: HttpsURLConnection? = null
        return try {
            val http = URL(uri.toString()).openConnection() as HttpsURLConnection
            connection = http
            http.instanceFollowRedirects = false
            http.connectTimeout = 1100
            http.readTimeout = 1100
            val start = android.os.SystemClock.elapsedRealtime()
            if (http.responseCode != 200 || http.contentType?.startsWith("image/") != true ||
                http.contentLength > 1_000_000) return null
            val bytes = http.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val block = ByteArray(8192)
                while (true) {
                    if (android.os.SystemClock.elapsedRealtime() - start > 2400) return null
                    val n = input.read(block)
                    if (n < 0) break
                    if (out.size() + n > 1_000_000) return null
                    out.write(block, 0, n)
                }
                out.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 1440)
                    inSampleSize *= 2
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: Exception) { null } finally { connection?.disconnect() }
    }
}

class ZetMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data.isNotEmpty()) ZetNotifications.show(this, message.data, message.messageId)
    }
}
