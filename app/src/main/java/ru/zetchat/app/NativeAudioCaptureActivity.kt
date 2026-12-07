package ru.zetchat.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import java.util.Locale

class NativeAudioCaptureActivity : ComponentActivity() {
    private lateinit var captureId: String
    private lateinit var file: File
    private lateinit var note: TextView
    private lateinit var clockText: TextView
    private lateinit var meter: VoiceMeter
    private lateinit var start: Button
    private lateinit var end: Button
    private lateinit var worker: Handler
    private var thread: HandlerThread? = null
    private val ui = Handler(Looper.getMainLooper())
    private var requestingPermission = false
    private var processing = false
    private var startedAt = 0L
    private var displayedSeconds = -1L
    private var pendingSample = false
    private var keep = false
    @Volatile private var aborted = false
    // Access these only on the capture thread.
    private var recorder: MediaRecorder? = null
    private var running = false
    private var completing = false
    private val timer = object : Runnable {
        override fun run() {
            if (startedAt == 0L || aborted || isFinishing) return
            val elapsed = (SystemClock.elapsedRealtime() - startedAt) / 1000
            if (displayedSeconds != elapsed) {
                displayedSeconds = elapsed
                clockText.text = String.format(Locale.ROOT, "%02d:%02d", elapsed / 60, elapsed % 60)
            }
            end.isEnabled = elapsed >= 1
            if (!pendingSample) {
                pendingSample = true
                worker.post {
                    val peak = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
                    ui.post {
                        pendingSample = false
                        if (!aborted && !isFinishing && !processing) meter.sample(peak)
                    }
                }
            }
            ui.postDelayed(this, 125)
        }
    }

    // Only ComponentActivity owns the registry; no Fragment is involved.
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        requestingPermission = false
        if (!aborted && !isFinishing) {
            if (allowed) begin() else failure("permission")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val requestedId = intent.getStringExtra(NativeCaptureFiles.ID).orEmpty()
        if (!NativeCaptureFiles.validId(requestedId) || savedInstanceState != null) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        captureId = requestedId
        file = NativeCaptureFiles.file(this, captureId, "audio")
        thread = HandlerThread("zet-audio").also { it.start(); worker = Handler(it.looper) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val grabber = View(this).apply {
            background = NativeCaptureSheet.rounded(this@NativeAudioCaptureActivity, 0xFF53647B.toInt(), 3)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        box.addView(grabber, LinearLayout.LayoutParams(dp(34), dp(3)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })
        box.addView(TextView(this).apply {
            text = label("Голосовое сообщение", "Voice message")
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(NativeCaptureSheet.ink)
        })
        note = TextView(this).apply {
            text = label("До 1 минуты • можно прослушать перед отправкой", "Up to 1 minute • preview before sending")
            textSize = 12f
            setTextColor(NativeCaptureSheet.secondary)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(4), 0, 0)
        }
        box.addView(note)

        val readout = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(13), 0, dp(13), 0)
            background = NativeCaptureSheet.rounded(this@NativeAudioCaptureActivity, 0xFF1B273B.toInt(), 14)
        }
        meter = VoiceMeter(this)
        readout.addView(meter, LinearLayout.LayoutParams(0, dp(37), 1f))
        clockText = TextView(this).apply {
            text = "00:00"
            textSize = 17f
            typeface = Typeface.MONOSPACE
            setTextColor(NativeCaptureSheet.ink)
            setPadding(dp(14), 0, 0, 0)
        }
        readout.addView(clockText)
        box.addView(readout, LinearLayout.LayoutParams(-1, dp(47)).apply {
            topMargin = dp(12)
            bottomMargin = dp(10)
        })

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(NativeCaptureSheet.action(this, label("Отмена", "Cancel")).apply {
            setOnClickListener { cancel() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        start = NativeCaptureSheet.action(this, label("Записать", "Record"), "record").apply {
            setOnClickListener {
                if (processing || requestingPermission || startedAt != 0L || aborted) return@setOnClickListener
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
                else {
                    requestingPermission = true
                    isEnabled = false
                    try {
                        microphone.launch(Manifest.permission.RECORD_AUDIO)
                    } catch (_: IllegalStateException) {
                        requestingPermission = false
                        failure("error")
                    }
                }
            }
        }
        end = NativeCaptureSheet.action(this, label("Остановить", "Stop"), "stop").apply {
            isEnabled = false
            visibility = View.GONE
            setOnClickListener {
                if (startedAt == 0L || processing || aborted) return@setOnClickListener
                processing = true
                isEnabled = false
                ui.removeCallbacks(timer)
                note.text = label("Готовим запись…", "Preparing the recording…")
                worker.post { finishRecording() }
            }
        }
        actions.addView(start, LinearLayout.LayoutParams(0, -2, 1.24f).apply { marginStart = dp(8) })
        actions.addView(end, LinearLayout.LayoutParams(0, -2, 1.24f).apply { marginStart = dp(8) })
        box.addView(actions)
        NativeCaptureSheet.install(this, box)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = cancel()
        })
    }

    @SuppressLint("MissingPermission")
    private fun begin() {
        if (processing || aborted || isFinishing) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            failure("permission")
            return
        }
        processing = true
        start.isEnabled = false
        note.text = label("Включаем микрофон…", "Starting microphone…")
        worker.post {
            try {
                if (aborted) return@post
                check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
                @Suppress("DEPRECATION")
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
                recorder = device
                device.setAudioSource(MediaRecorder.AudioSource.MIC)
                device.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                device.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                device.setAudioChannels(1)
                device.setAudioSamplingRate(44_100)
                device.setAudioEncodingBitRate(96_000)
                device.setMaxDuration((NativeCaptureFiles.AUDIO_MS - 500L).toInt())
                device.setMaxFileSize(NativeCaptureFiles.MAX_BYTES.toLong() - 32_768)
                device.setOutputFile(file.absolutePath)
                device.setOnErrorListener { _, _, _ ->
                    if (!completing) {
                        closeRecorder()
                        ui.post { failure("error") }
                    }
                }
                device.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                        what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) finishRecording(fromLimit = true)
                }
                device.prepare()
                if (aborted) {
                    closeRecorder()
                    return@post
                }
                device.start()
                running = true
                ui.post {
                    if (aborted || isFinishing) return@post
                    startedAt = SystemClock.elapsedRealtime()
                    processing = false
                    note.text = label("Идёт запись • до 1 минуты", "Recording • up to 1 minute")
                    start.visibility = View.GONE
                    end.visibility = View.VISIBLE
                    meter.recording()
                    ui.post(timer)
                }
            } catch (_: SecurityException) {
                closeRecorder()
                ui.post { failure("permission") }
            } catch (_: Exception) {
                closeRecorder()
                ui.post { failure("error") }
            }
        }
    }

    private fun finishRecording(fromLimit: Boolean = false) {
        if (aborted || completing || !running) return
        completing = true
        // The framework may already have stopped after notifying us of a limit.
        var valid = runCatching { recorder!!.stop() }.isSuccess || fromLimit
        closeRecorder()
        val duration = if (valid) runCatching {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(file.absolutePath)
                reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally { reader.release() }
        }.getOrDefault(0L) else 0L
        valid = valid && duration in 350..NativeCaptureFiles.AUDIO_MS &&
            file.length() in 1..NativeCaptureFiles.MAX_BYTES.toLong()
        ui.post {
            if (aborted || isFinishing) return@post
            if (!valid) {
                failure("error")
                return@post
            }
            keep = true
            setResult(Activity.RESULT_OK, Intent().putExtra(NativeCaptureFiles.DURATION, duration))
            finish()
        }
    }

    private fun closeRecorder() {
        running = false
        val current = recorder
        recorder = null
        if (current != null) {
            runCatching { current.reset() }
            runCatching { current.release() }
        }
    }

    private fun failure(status: String) {
        if (aborted || isFinishing) return
        aborted = true
        setResult(Activity.RESULT_FIRST_USER, Intent().putExtra(NativeCaptureFiles.ERROR, status))
        finish()
    }

    private fun cancel() {
        if (aborted || isFinishing) return
        aborted = true
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    override fun onPause() {
        if (!keep && !requestingPermission && (startedAt > 0 || processing) && !isFinishing) cancel()
        super.onPause()
    }

    override fun finish() {
        super.finish()
        NativeCaptureSheet.launchedFrom(this)
    }

    override fun onStop() {
        if (!keep && !requestingPermission && !isFinishing) cancel()
        super.onStop()
    }

    private fun dp(value: Int) = NativeCaptureSheet.px(this, value)

    private class VoiceMeter(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val levels = FloatArray(25)
        private var live = false

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun recording() {
            live = true
            invalidate()
        }

        fun sample(level: Int) {
            System.arraycopy(levels, 1, levels, 0, levels.size - 1)
            // Read the actual mic peak; compress the scale for quiet speech.
            levels[levels.lastIndex] = kotlin.math.sqrt(level.coerceIn(0, 32_767) / 32_767f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val step = width / levels.size.toFloat()
            val middle = height / 2f
            paint.strokeWidth = minOf(step * .43f, NativeCaptureSheet.px(context, 3).toFloat())
            levels.forEachIndexed { index, level ->
                val heightPercent = if (live) .12f + level * .78f else .11f + (index % 5) * .037f
                val half = middle * heightPercent
                val x = step * (index + .5f)
                paint.color = if (live) NativeCaptureSheet.teal else 0xFF607893.toInt()
                canvas.drawLine(x, middle - half, x, middle + half, paint)
            }
        }
    }

    private fun label(ru: String, en: String) = if (resources.configuration.locales[0].language == "ru") ru else en

    override fun onDestroy() {
        aborted = true
        ui.removeCallbacksAndMessages(null)
        val erase = !keep
        thread?.let { activeThread ->
            worker.post {
                closeRecorder()
                if (erase) file.delete()
            }
            activeThread.quitSafely()
        }
        super.onDestroy()
    }
}
