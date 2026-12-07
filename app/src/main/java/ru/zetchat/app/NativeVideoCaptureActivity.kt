package ru.zetchat.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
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

        NativeCaptureSheet.install(this, buildPanel())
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

    private fun buildPanel(): LinearLayout {
        val configuration = resources.configuration
        // Landscape uses two columns so the underlying chat still has room above
        // the sheet. Compact portrait and split-window layouts shrink the viewfinder.
        val wide = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
            configuration.screenWidthDp >= 340
        val previewDp = if (wide) {
            minOf(216, configuration.screenWidthDp / 3, (configuration.screenHeightDp - 112).coerceAtLeast(72))
        } else {
            minOf(216, (configuration.screenHeightDp - 190).coerceAtLeast(72))
        }
        val panel = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val title = TextView(this).apply {
            text = string("Видеосообщение", "Video message")
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val square = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val edge = minOf(MeasureSpec.getSize(widthMeasureSpec), px(previewDp))
                val size = MeasureSpec.makeMeasureSpec(edge, MeasureSpec.EXACTLY)
                super.onMeasure(size, size)
            }
        }.apply {
            background = rounded(0xFF0A1320.toInt(), 22, 0xFF30445B.toInt())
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
        hint = TextView(this).apply {
            text = string("Открываем камеру…", "Opening camera…")
            setTextColor(0xFFCDD7E4.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        recordButton = control(string("Записать", "Record")) {
            if (recording == null) startRecording() else stopRecording()
        }.apply { isEnabled = false }
        setActionRecording(false)
        val cancel = control(string("Отмена", "Cancel")) { completeCancelled() }.apply {
            background = RippleDrawable(
                ColorStateList.valueOf(0x24FFFFFF),
                rounded(Color.TRANSPARENT, 14, 0xFF33435A.toInt()),
                rounded(Color.WHITE, 14),
            )
            setTextColor(0xFFCDD7E4.toInt())
        }
        actions.addView(cancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(recordButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginStart = px(10) })
        fun LinearLayout.addWide(child: View, topMarginDp: Int = 0) {
            addView(child, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = px(topMarginDp) })
        }
        if (wide) {
            panel.addView(square, LinearLayout.LayoutParams(px(previewDp), px(previewDp)))
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addWide(title)
                addWide(hint, 7)
                addWide(actions, 12)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = px(14)
            })
        } else {
            panel.addWide(title)
            panel.addWide(square, 8)
            panel.addWide(hint, 7)
            panel.addWide(actions, 9)
        }
        return panel
    }

    private fun control(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        letterSpacing = 0f
        minimumHeight = px(48)
        minimumWidth = 0
        minWidth = 0
        setPadding(px(8), px(6), px(8), px(6))
        backgroundTintList = null
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = px(radiusDp).toFloat()
            if (stroke != null) setStroke(px(1), stroke)
        }

    private fun setActionRecording(active: Boolean) {
        val ink = 0xFF10202B.toInt()
        val fill = if (active) 0xFFFB7185.toInt() else NativeCaptureSheet.teal
        val pressed = RippleDrawable(
            ColorStateList.valueOf(0x22000000),
            rounded(fill, 14),
            rounded(Color.WHITE, 14),
        )
        recordButton.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), rounded(0xFF26384B.toInt(), 14))
            addState(intArrayOf(), pressed)
        }
        recordButton.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0xFFB5C4D3.toInt(), ink),
        ))
        recordButton.text = if (active) string("Стоп", "Stop") else string("Записать", "Record")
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
                            hint.setTextColor(0xFFFFB4BC.toInt())
                            setActionRecording(true)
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
