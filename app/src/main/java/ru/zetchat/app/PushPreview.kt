package ru.zetchat.app

import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object PushPreview {
    private const val alias = "ru.zetchat.app.push-preview.wrap.v1"
    private const val maxChats = 150
    private const val maxAge = 30L * 24 * 60 * 60 * 1000
    private val idPattern = Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
    private val b64Pattern = Regex("^[A-Za-z0-9_-]+$")
    private val supabaseHost = Regex("^[a-z0-9]{20}\\.supabase\\.co$")
    private val io = Executors.newSingleThreadExecutor()

    fun isId(value: String) = idPattern.matches(value)
    private fun prefs(c: Context) = c.getSharedPreferences("zet-push-preview-v1", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun asked(c: Context) = prefs(c).getBoolean("asked", false)
    fun owner(c: Context) = prefs(c).getString("owner", "").orEmpty()
    private fun dir(c: Context) = File(c.cacheDir, "zet-push-avatar-v1")
    private fun avatarFile(c: Context, id: String) = File(dir(c), "$id.png")

    @Synchronized fun setEnabled(c: Context, value: Boolean) {
        prefs(c).edit().putBoolean("asked", true).putBoolean("enabled", value).apply()
        if (!value) {
            eraseChats(c)
            c.getSystemService(NotificationManager::class.java).cancelAll()
        }
    }

    @Synchronized fun setAccount(c: Context, next: String) {
        if (!isId(next)) return
        val old = owner(c)
        if (old == next) return
        if (old.isNotEmpty()) clearAccount(c)
        prefs(c).edit().putString("owner", next).apply()
    }

    @Synchronized fun clearAccount(c: Context, matching: String? = null) {
        if (!matching.isNullOrEmpty() && matching != owner(c)) return
        eraseChats(c)
        prefs(c).edit().remove("owner").remove("asked").remove("enabled").apply()
        c.getSystemService(NotificationManager::class.java).cancelAll()
    }

    private fun eraseChats(c: Context) {
        val p = prefs(c)
        val edit = p.edit()
        p.all.keys.filter { it.startsWith("chat:") || it.startsWith("avatar:") }.forEach { edit.remove(it) }
        edit.apply()
        dir(c).deleteRecursively()
        runCatching { keyStore().deleteEntry(alias) }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun wrappingKey(create: Boolean): SecretKey? {
        val ks = keyStore()
        val key = ks.getKey(alias, null) as? SecretKey
        if (key != null || !create) return key
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private fun decode(s: String, max: Int): ByteArray {
        require(s.length in 1..max && b64Pattern.matches(s))
        val bytes = Base64.decode(s, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        require(encode(bytes) == s)
        return bytes
    }
    private fun encode(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    @Synchronized fun remember(c: Context, ownerId: String, chatId: String, key: String, peerId: String, avatar: String) {
        if (!enabled(c) || !isId(chatId) || !isId(ownerId) || owner(c) != ownerId) return
        runCatching {
            val material = decode(key, 43)
            require(material.size == 32)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(true))
                cipher.updateAAD("$ownerId/$chatId".toByteArray(Charsets.UTF_8))
                val stored = JSONObject()
                    .put("iv", encode(cipher.iv))
                    .put("key", encode(cipher.doFinal(material)))
                    .put("at", System.currentTimeMillis())
                val p = prefs(c)
                val entries = p.all.entries
                    .filter { it.key.startsWith("chat:") && it.key != "chat:$chatId" }
                    .sortedByDescending { runCatching { JSONObject(it.value as String).getLong("at") }.getOrDefault(0) }
                val edit = p.edit().putString("chat:$chatId", stored.toString())
                entries.drop(maxChats - 1).forEach {
                    val old = it.key.removePrefix("chat:")
                    edit.remove(it.key).remove("avatar:$old")
                    if (isId(old)) avatarFile(c, old).delete()
                }
                edit.apply()
            } finally { material.fill(0) }
        }
        val url = avatarUri(avatar, peerId)
        if (url == null) {
            avatarFile(c, chatId).delete()
            prefs(c).edit().remove("avatar:$chatId").apply()
            return
        }
        val cached = prefs(c).getString("avatar:$chatId", null)
        val current = url.toString()
        if (cached == current && avatarFile(c, chatId).isFile &&
            avatarFile(c, chatId).lastModified() > System.currentTimeMillis() - 24 * 60 * 60 * 1000L) return
        io.execute {
            val bmp = ZetNotifications.downloadImage(url) ?: return@execute
            synchronized(this) {
                if (!enabled(c) || owner(c) != ownerId || !prefs(c).contains("chat:$chatId")) return@synchronized
                runCatching {
                    val scale = minOf(1f, 160f / maxOf(bmp.width, bmp.height))
                    val small = if (scale == 1f) bmp else Bitmap.createScaledBitmap(bmp,
                        (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
                    dir(c).mkdirs()
                    val file = avatarFile(c, chatId)
                    val temp = File(dir(c), "$chatId.tmp")
                    temp.outputStream().use { require(small.compress(Bitmap.CompressFormat.PNG, 90, it)) }
                    if (temp.renameTo(file)) prefs(c).edit().putString("avatar:$chatId", current).apply()
                }
            }
        }
    }

    private fun avatarUri(value: String, peerId: String): Uri? {
        if (value.length > 500 || !isId(peerId) || value.any { it == '\\' || it.code < 32 }) return null
        val uri = Uri.parse(value)
        if (Site.trusted(uri) && uri.encodedQuery == null && uri.encodedFragment == null &&
            uri.path?.matches(Regex("^/avatars/$peerId\\.(png|jpe?g|webp|gif)$", RegexOption.IGNORE_CASE)) == true) return uri
        if (uri.scheme != "https" || uri.userInfo != null || uri.port != -1 || uri.encodedQuery != null ||
            uri.encodedFragment != null || !supabaseHost.matches(uri.encodedAuthority.orEmpty())) return null
        return uri.takeIf {
            it.encodedPath?.matches(Regex("^/storage/v1/object/public/avatars/avatars/$peerId\\.(png|jpe?g|webp|gif)$", RegexOption.IGNORE_CASE)) == true
        }
    }

    @Synchronized fun avatar(c: Context, chatId: String): Bitmap? =
        if (enabled(c) && isId(chatId) && owner(c).isNotEmpty()) {
            val f = avatarFile(c, chatId)
            if (f.isFile && f.length() in 1..400_000) BitmapFactory.decodeFile(f.path) else null
        } else null

    @Synchronized fun decrypt(c: Context, chatId: String, messageId: String, wire: String): String? {
        if (!enabled(c) || !isId(chatId) || !isId(messageId) || wire.length > 1000) return null
        return runCatching {
            val ownerId = owner(c)
            require(isId(ownerId))
            val rec = JSONObject(prefs(c).getString("chat:$chatId", null) ?: return null)
            require(rec.getLong("at") >= System.currentTimeMillis() - maxAge)
            val wrapper = Cipher.getInstance("AES/GCM/NoPadding")
            wrapper.init(Cipher.DECRYPT_MODE, wrappingKey(false) ?: return null,
                GCMParameterSpec(128, decode(rec.getString("iv"), 20)))
            wrapper.updateAAD("$ownerId/$chatId".toByteArray(Charsets.UTF_8))
            val key = wrapper.doFinal(decode(rec.getString("key"), 100))
            try {
                val parts = wire.split('.')
                require(parts.size == 3 && parts[0] == "v1")
                val iv = decode(parts[1], 16)
                require(iv.size == 12 && key.size == 32)
                val plain = PreviewCipher.open(key, iv, decode(parts[2], 940), chatId, messageId)
                val value = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plain)).toString()
                    .replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ").replace(Regex("\\s+"), " ").trim()
                plain.fill(0)
                val count = minOf(value.codePointCount(0, value.length), 160)
                value.substring(0, value.offsetByCodePoints(0,count)).takeIf(String::isNotBlank)
            } finally { key.fill(0) }
        }.getOrNull()
    }
}
