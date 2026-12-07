package ru.zetchat.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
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
    private lateinit var start: Button
    private lateinit var end: Button
    private lateinit var worker: Handler
    private var thread: HandlerThread? = null
    private val ui = Handler(Looper.getMainLooper())
    private var requestingPermission = false
    private var processing = false
    private var startedAt = 0L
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
            note.text = String.format(Locale.ROOT, "%02d:%02d / 01:00", elapsed / 60, elapsed % 60)
            end.isEnabled = elapsed >= 1
            ui.postDelayed(this, 200)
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

        val padding = (24 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(0xFF101725.toInt())
        }
        box.addView(TextView(this).apply {
            text = label("Голосовое сообщение", "Voice message")
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, padding)
        })
        note = TextView(this).apply {
            text = label("Начни запись, когда будешь готов.", "Start recording when you are ready.")
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xFFDCE8F5.toInt())
            setPadding(0, 0, 0, padding)
        }
        box.addView(note)
        start = Button(this).apply {
            text = label("Записать", "Record")
            isAllCaps = false
            setOnClickListener {
                if (processing || requestingPermission || startedAt != 0L || aborted) return@setOnClickListener
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
                else {
                    requestingPermission = true
                    try {
                        microphone.launch(Manifest.permission.RECORD_AUDIO)
                    } catch (_: IllegalStateException) {
                        requestingPermission = false
                        failure("error")
                    }
                }
            }
        }
        end = Button(this).apply {
            text = label("Остановить", "Stop recording")
            isAllCaps = false
            isEnabled = false
            setOnClickListener {
                if (startedAt == 0L || processing || aborted) return@setOnClickListener
                processing = true
                end.isEnabled = false
                ui.removeCallbacks(timer)
                note.text = label("Готовим запись…", "Preparing the recording…")
                worker.post { finishRecording() }
            }
        }
        box.addView(start, LinearLayout.LayoutParams(-1, -2))
        box.addView(end, LinearLayout.LayoutParams(-1, -2))
        box.addView(Button(this).apply {
            text = label("Отмена", "Cancel")
            isAllCaps = false
            setOnClickListener { cancel() }
        }, LinearLayout.LayoutParams(-1, -2))
        setContentView(box)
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

    override fun onStop() {
        if (!keep && !requestingPermission && !isFinishing) cancel()
        super.onStop()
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
