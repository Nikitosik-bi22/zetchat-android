package ru.zetchat.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import java.io.File

/**
 * This activity is only launched by the trusted site bridge in MainActivity.
 * It hands the MP4 back through private cache; it never uploads it itself.
 */
class NativeVideoCaptureActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var hint: TextView
    private lateinit var recordButton: Button
    private var provider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var preview: Preview? = null
    private var recording: Recording? = null
    private var file: File? = null
    private var waitingForPermissions = false
    private var finalizing = false
    private var completed = false
    private var keepFile = false
    private var backTried = false
    private var lastDisplayedSecond = -1L
    private val cameraTimeout = Handler(Looper.getMainLooper())
    private val onCameraTimeout = Runnable {
        if (!completed && recording == null && !finalizing) {
            if (provider != null && !backTried) bindCamera(front = false) else completeError("error")
        }
    }
    private val onRecorderTimeout = Runnable { completeError("error") }

    private val permissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        waitingForPermissions = false
        if (!completed) {
            if (hasPermissions()) openCamera() else completeError("permission")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("captureId")
        if (id == null || !CAPTURE_ID.matches(id)) {
            completeError("error")
            return
        }
        // A recreated activity must never resume a recording started by an old page.
        val temp = File(File(cacheDir, "zet-native-recordings"), "$id.mp4")
        file = temp
        if (savedInstanceState != null) {
            completeCancelled()
            return
        }
        if (temp.exists() || (temp.parentFile?.let { it.isDirectory || it.mkdirs() } != true)) {
            file = null
            completeError("error")
            return
        }

        window.statusBarColor = Color.rgb(9, 15, 25)
        window.navigationBarColor = Color.rgb(9, 15, 25)
        setContentView(buildUi())
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = completeCancelled()
        })
        previewView.previewStreamState.observe(this) { state ->
            if (!completed && recording == null && !finalizing && videoCapture != null &&
                state == PreviewView.StreamState.STREAMING
            ) {
                cameraTimeout.removeCallbacks(onCameraTimeout)
                hint.text = string("Готово к записи · до 20 секунд", "Ready to record · up to 20 seconds")
                recordButton.isEnabled = true
            }
        }
        if (hasPermissions()) openCamera() else {
            waitingForPermissions = true
            try {
                askPermissions.launch(permissions)
            } catch (_: IllegalStateException) {
                waitingForPermissions = false
                completeError("permission")
            }
        }
    }

    private fun buildUi(): View {
        val container = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(9, 15, 25))
        }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val stack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(px(20), px(20), px(20), px(20))
        }
        container.addView(stack, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        stack.addView(TextView(this).apply {
            text = string("Видеосообщение", "Video message")
            setTextColor(Color.WHITE)
            textSize = 23f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, px(16))
            ViewCompat.setAccessibilityHeading(this, true)
        })
        val square = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val edge = minOf(MeasureSpec.getSize(widthMeasureSpec), px(420))
                val size = MeasureSpec.makeMeasureSpec(edge, MeasureSpec.EXACTLY)
                super.onMeasure(size, size)
            }
        }.apply {
            background = GradientDrawable().apply {
                setColor(Color.rgb(17, 26, 42))
                cornerRadius = px(28).toFloat()
                setStroke(px(1), Color.rgb(48, 65, 87))
            }
            clipToOutline = true
        }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            keepScreenOn = true
        }
        square.addView(previewView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        stack.addView(square, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        hint = TextView(this).apply {
            text = string("Открываем камеру…", "Opening camera…")
            setTextColor(Color.rgb(188, 203, 220))
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, px(14), 0, px(10))
        }
        stack.addView(hint)
        recordButton = Button(this).apply {
            text = string("Начать запись", "Start recording")
            isEnabled = false
            minimumHeight = px(48)
            setOnClickListener {
                if (recording == null) startRecording() else stopRecording()
            }
        }
        stack.addView(recordButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        stack.addView(Button(this).apply {
            text = string("Отмена", "Cancel")
            minimumHeight = px(48)
            setOnClickListener { completeCancelled() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return container
    }

    private fun openCamera() {
        cameraTimeout.removeCallbacks(onCameraTimeout)
        // The PreviewView must already have square dimensions to supply a ViewPort.
        previewView.doOnLayout {
            if (completed) return@doOnLayout
            val future = ProcessCameraProvider.getInstance(this)
            cameraTimeout.postDelayed(onCameraTimeout, 8_000)
            future.addListener({
                if (!completed) {
                    try {
                        provider = future.get()
                        bindCamera(front = true)
                    } catch (_: Exception) {
                        completeError("error")
                    }
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    private fun bindCamera(front: Boolean) {
        if (completed) return
        val currentProvider = provider ?: return
        if (!front) backTried = true
        cameraTimeout.removeCallbacks(onCameraTimeout)
        recordButton.isEnabled = false
        hint.text = string("Открываем камеру…", "Opening camera…")
        unbindCamera()
        val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            val viewport = requireNotNull(previewView.viewPort)
            if (!currentProvider.hasCamera(selector)) {
                if (front) bindCamera(front = false) else completeError("error")
                return
            }
            val rotation = previewView.display.rotation
            val output = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.SD, FallbackStrategy.higherQualityOrLowerThan(Quality.SD)))
                .setTargetVideoEncodingBitRate(1_500_000)
                .build()
            val capture = VideoCapture.Builder(output)
                .setTargetRotation(rotation)
                .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                .build()
            val cameraPreview = Preview.Builder().setTargetRotation(rotation).build()
            preview = cameraPreview
            videoCapture = capture
            cameraPreview.surfaceProvider = previewView.surfaceProvider
            val useCases = UseCaseGroup.Builder()
                .setViewPort(viewport)
                .addUseCase(cameraPreview)
                .addUseCase(capture)
                .build()
            currentProvider.bindToLifecycle(this, selector, useCases)
            cameraTimeout.postDelayed(onCameraTimeout, 8_000)
        } catch (_: Exception) {
            if (front) bindCamera(front = false) else completeError("error")
        }
    }

    private fun unbindCamera() {
        val oldPreview = preview
        val oldCapture = videoCapture
        preview = null
        videoCapture = null
        if (oldPreview != null && oldCapture != null) provider?.unbind(oldPreview, oldCapture)
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (completed || recording != null || finalizing || !recordButton.isEnabled) return
        if (!hasPermissions()) {
            completeError("permission")
            return
        }
        val target = file ?: return
        val video = videoCapture ?: return
        recordButton.isEnabled = false
        hint.text = string("Начинаем запись…", "Starting recording…")
        val opts = FileOutputOptions.Builder(target)
            .setFileSizeLimit(MAX_BYTES - 64 * 1024)
            .setDurationLimitMillis(MAX_DURATION_MS - 200)
            .build()
        try {
            cameraTimeout.postDelayed(onRecorderTimeout, 8_000)
            recording = video.output.prepareRecording(this, opts).withAudioEnabled()
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    if (completed) {
                        if (event is VideoRecordEvent.Finalize && !keepFile) target.delete()
                    } else when (event) {
                        is VideoRecordEvent.Start -> {
                            cameraTimeout.removeCallbacks(onRecorderTimeout)
                            hint.text = string("Запись · 0:00", "Recording · 0:00")
                            recordButton.text = string("Остановить", "Stop recording")
                            recordButton.isEnabled = true
                        }
                        is VideoRecordEvent.Status -> if (!finalizing) {
                            val seconds = event.recordingStats.recordedDurationNanos / 1_000_000_000
                            if (seconds != lastDisplayedSecond) {
                                lastDisplayedSecond = seconds
                                val timer = "0:" + seconds.toString().padStart(2, '0')
                                hint.text = string("Запись · $timer", "Recording · $timer")
                            }
                        }
                        is VideoRecordEvent.Finalize -> {
                            cameraTimeout.removeCallbacks(onRecorderTimeout)
                            recording = null
                            val duration = event.recordingStats.recordedDurationNanos / 1_000_000
                            val saved = event.error in setOf(
                                VideoRecordEvent.Finalize.ERROR_NONE,
                                VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                                VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
                            )
                            if (saved && duration in 1..MAX_DURATION_MS && target.length() in 1..MAX_BYTES) {
                                keepFile = true
                                complete(Activity.RESULT_OK, Intent().putExtra("captureDurationMs", duration))
                            } else completeError("error")
                        }
                        else -> Unit
                    }
                }
        } catch (_: SecurityException) {
            completeError("permission")
        } catch (_: Exception) {
            completeError("error")
        }
    }

    private fun stopRecording() {
        if (completed || finalizing) return
        val active = recording ?: return
        finalizing = true
        recordButton.isEnabled = false
        hint.text = string("Сохраняем запись…", "Saving recording…")
        try {
            cameraTimeout.postDelayed(onRecorderTimeout, 8_000)
            active.stop()
        } catch (_: Exception) {
            completeError("error")
        }
    }

    private fun hasPermissions() = permissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun completeError(reason: String) =
        complete(Activity.RESULT_FIRST_USER, Intent().putExtra("captureError", reason))

    private fun completeCancelled() = complete(Activity.RESULT_CANCELED)

    private fun complete(result: Int, data: Intent? = null) {
        if (completed) return
        completed = true
        closeCapture()
        setResult(result, data)
        finish()
    }

    private fun closeCapture() {
        cameraTimeout.removeCallbacks(onCameraTimeout)
        cameraTimeout.removeCallbacks(onRecorderTimeout)
        val active = recording
        recording = null
        runCatching { active?.close() }
        runCatching { unbindCamera() }
        provider = null
        if (!keepFile) file?.delete()
    }

    override fun onPause() {
        super.onPause()
        if (!completed && (recording != null || finalizing)) completeCancelled()
    }

    override fun onStop() {
        super.onStop()
        if (!completed && !waitingForPermissions) completeCancelled()
    }

    override fun onDestroy() {
        completed = true
        closeCapture()
        super.onDestroy()
    }

    private fun px(dp: Int) = (dp * resources.displayMetrics.density + .5f).toInt()
    private fun string(ru: String, en: String) = if (resources.configuration.locales[0].language == "ru") ru else en

    companion object {
        private val CAPTURE_ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private const val MAX_BYTES = 5L * 1024 * 1024
        private const val MAX_DURATION_MS = 20_000L
    }
}
