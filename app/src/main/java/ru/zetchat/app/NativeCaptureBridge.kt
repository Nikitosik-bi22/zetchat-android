package ru.zetchat.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.webkit.JavaScriptReplyProxy
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

internal object NativeCaptureFiles {
    const val ID = "captureId"
    const val DURATION = "captureDurationMs"
    const val ERROR = "captureError"
    const val MAX_BYTES = 5 * 1024 * 1024
    const val CHUNK_BYTES = 48 * 1024
    const val AUDIO_MS = 60_000L
    const val VIDEO_MS = 20_000L
    const val CACHE_MS = 2 * 60_000L
    private const val UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val canonicalId = Regex(UUID_PATTERN)
    private val outputName = Regex(UUID_PATTERN + "\\.(mp4|m4a|part)(\\.part)?")

    // All filesystem work is serialized off the UI thread, including cleanup and bounded reads.
    val io = Executors.newSingleThreadExecutor()

    fun validId(id: String) = canonicalId.matches(id)

    fun chunkSize(size: Int, next: Int, offset: Int): Int? =
        if (size in 1..MAX_BYTES && offset == next && offset in 0 until size) minOf(CHUNK_BYTES, size - offset) else null
    fun directory(context: Context) = File(context.cacheDir, "zet-native-recordings")
    fun file(context: Context, id: String, kind: String): File {
        require(validId(id) && kind in setOf("audio", "video"))
        return File(directory(context), id + if (kind == "audio") ".m4a" else ".mp4")
    }

    fun isPlainFile(file: File): Boolean = file.isFile &&
        file.canonicalFile == File(file.parentFile!!.canonicalFile, file.name)

    fun cleanup(context: Context, id: String) {
        if (!validId(id)) return
        io.execute {
            directory(context).listFiles()?.filter { it.name.startsWith("$id.") }?.forEach { it.delete() }
        }
    }

    fun cleanupExpired(context: Context) {
        io.execute {
            val cutoff = System.currentTimeMillis() - CACHE_MS
            directory(context).listFiles()?.filter { outputName.matches(it.name) && it.lastModified() < cutoff }
                ?.forEach { it.delete() }
        }
    }
}

internal class NativeCaptureBridge(
    private val activity: Activity,
    private val canStart: () -> Boolean,
    private val canReply: () -> Boolean,
    private val launch: (Intent) -> Unit,
    restoredId: String? = null,
) : Application.ActivityLifecycleCallbacks {
    private data class Session(
        val id: String,
        val kind: String,
        val reply: JavaScriptReplyProxy,
        var size: Int = 0,
        var next: Int = 0,
        var reading: Boolean = false,
    )

    private val app = activity.application
    private val clock = Handler(Looper.getMainLooper())
    private var active: Session? = null
    // A canceled launch has a tombstone until its own ActivityResult is consumed.
    private var inFlightId: String? = restoredId?.takeIf(NativeCaptureFiles::validId)
    val outstandingId: String? get() = inFlightId
    private var screen: WeakReference<Activity>? = null
    private var expiry: Runnable? = null

    val busy: Boolean get() = inFlightId != null || active != null

    init {
        app.registerActivityLifecycleCallbacks(this)
        NativeCaptureFiles.cleanupExpired(app)
    }

    fun handle(raw: String, reply: JavaScriptReplyProxy) {
        if (raw.length !in 1..400 || !canReply()) return
        val message = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = message.opt("id") as? String ?: return
        if (!NativeCaptureFiles.validId(id)) return
        when (message.opt("type")) {
            "record" -> record(id, message.opt("kind") as? String, reply)
            "read" -> {
                val offset = when (val value = message.opt("offset")) {
                    is Int -> value
                    is Long -> value.takeIf { it in 0..NativeCaptureFiles.MAX_BYTES.toLong() }?.toInt()
                    else -> null
                }
                if (offset == null) error(id, reply) else read(id, offset, reply)
            }
            "discard", "cancel" -> if (active?.id == id) reset(notify = true)
        }
    }

    private fun record(id: String, kind: String?, reply: JavaScriptReplyProxy) {
        if (kind !in setOf("audio", "video") || busy || !canStart()) {
            result(id, reply, "error")
            return
        }
        val mode = kind ?: return
        val state = Session(id, mode, reply)
        active = state
        inFlightId = id
        NativeCaptureFiles.cleanupExpired(app)
        val clazz = if (mode == "audio") NativeAudioCaptureActivity::class.java else NativeVideoCaptureActivity::class.java
        try {
            launch(Intent(activity, clazz).putExtra(NativeCaptureFiles.ID, id))
        } catch (_: RuntimeException) {
            inFlightId = null
            reset(notify = false)
            result(id, reply, "error")
        }
    }

    fun complete(resultCode: Int, data: Intent?) {
        val id = inFlightId ?: return
        inFlightId = null
        screen = null
        val state = active
        if (state == null || state.id != id || !canReply()) {
            reset(notify = false)
            NativeCaptureFiles.cleanup(app, id)
            return
        }

        if (resultCode != Activity.RESULT_OK) {
            val value = when {
                resultCode == Activity.RESULT_CANCELED -> "cancelled"
                data?.getStringExtra(NativeCaptureFiles.ERROR) == "permission" -> "permission"
                else -> "error"
            }
            reset(notify = false)
            result(id, state.reply, value)
            return
        }

        val limit = if (state.kind == "audio") NativeCaptureFiles.AUDIO_MS else NativeCaptureFiles.VIDEO_MS
        val duration = data?.getLongExtra(NativeCaptureFiles.DURATION, -1) ?: -1
        val file = NativeCaptureFiles.file(app, id, state.kind)
        NativeCaptureFiles.io.execute {
            val length = runCatching {
                if (NativeCaptureFiles.isPlainFile(file)) file.length() else 0L
            }.getOrDefault(0)
            clock.post {
                if (active !== state) return@post
                if (!canReply() || length !in 1..NativeCaptureFiles.MAX_BYTES.toLong() || duration !in 350..limit) {
                    reset(notify = false)
                    result(id, state.reply, "error")
                } else {
                    state.size = length.toInt()
                    expiry = Runnable { if (active === state) reset(notify = false) }.also {
                        clock.postDelayed(it, NativeCaptureFiles.CACHE_MS)
                    }
                    val mime = if (state.kind == "audio") "audio/mp4" else "video/mp4"
                    send(state.reply, JSONObject().put("type", "result").put("id", id).put("status", "ok")
                        .put("durationMs", duration).put("bytes", state.size).put("mime", mime))
                }
            }
        }
    }

    private fun read(id: String, offset: Int, reply: JavaScriptReplyProxy) {
        val state = active
        val expected = state?.let { NativeCaptureFiles.chunkSize(it.size, it.next, offset) }
        if (state == null || state.id != id || state.reading || expected == null) {
            error(id, reply)
            return
        }
        state.reading = true
        val file = NativeCaptureFiles.file(app, id, state.kind)
        NativeCaptureFiles.io.execute {
            val encoded = runCatching {
                if (!NativeCaptureFiles.isPlainFile(file) ||
                    file.length() != state.size.toLong()) error("Recording expired")
                val bytes = ByteArray(expected)
                RandomAccessFile(file, "r").use { it.seek(offset.toLong()); it.readFully(bytes) }
                Base64.encodeToString(bytes, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
            }.getOrNull()
            clock.post {
                if (active !== state || !canReply()) return@post
                state.reading = false
                if (encoded == null) {
                    reset(notify = false)
                    error(id, reply)
                    return@post
                }
                state.next += expected
                send(reply, JSONObject().put("type", "chunk").put("id", id).put("offset", offset).put("data", encoded))
                if (state.next == state.size) reset(notify = false)
            }
        }
    }

    fun reset(notify: Boolean = false) {
        val previous = active
        active = null
        expiry?.let(clock::removeCallbacks)
        expiry = null
        if (previous != null) {
            // If recording is open, it owns the temporary file until its result arrives.
            if (inFlightId == previous.id) screen?.get()?.finish() else NativeCaptureFiles.cleanup(app, previous.id)
            if (notify && previous.size == 0) result(previous.id, previous.reply, "cancelled")
        }
    }

    fun activityStopped() {
        // A stopped WebView while its native recorder owns the screen is expected.
        if (inFlightId == null) reset()
    }

    fun destroy() {
        reset()
        // The native capture may be finalizing while the WebView owner is destroyed.
        // Leave it time to close and then erase any orphan that can no longer be delivered.
        inFlightId?.let { id ->
            val owner = app
            clock.postDelayed({ NativeCaptureFiles.cleanup(owner, id) }, 12_000)
        }
        app.unregisterActivityLifecycleCallbacks(this)
    }

    private fun result(id: String, reply: JavaScriptReplyProxy, status: String) =
        send(reply, JSONObject().put("type", "result").put("id", id).put("status", status))

    private fun error(id: String, reply: JavaScriptReplyProxy) =
        send(reply, JSONObject().put("type", "error").put("id", id))

    private fun send(reply: JavaScriptReplyProxy, value: JSONObject) {
        if (canReply()) runCatching { reply.postMessage(value.toString()) }
    }

    override fun onActivityCreated(child: Activity, savedInstanceState: Bundle?) {
        val id = inFlightId ?: return
        if (child is NativeAudioCaptureActivity || child is NativeVideoCaptureActivity) {
            if (child.intent.getStringExtra(NativeCaptureFiles.ID) == id) {
                if (active?.id != id) child.finish() else screen = WeakReference(child)
            }
        }
    }

    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
