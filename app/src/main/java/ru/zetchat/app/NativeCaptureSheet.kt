package ru.zetchat.app

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min
import kotlin.math.roundToInt

internal object NativeCaptureSheet {
    val ink = 0xFFEAF2FF.toInt()
    val secondary = 0xFFA8B9CE.toInt()
    val teal = 0xFF72E9D1.toInt()
    val panelColor = 0xFF111827.toInt()

    @Suppress("DEPRECATION")
    fun launchedFrom(activity: Activity) {
        // With newer Android versions the destination controls its own transitions.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) activity.overridePendingTransition(0, 0)
    }

    @Suppress("DEPRECATION")
    fun transition(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else activity.overridePendingTransition(0, 0)
    }

    @Suppress("DEPRECATION")
    fun install(activity: Activity, panel: View) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setDimAmount(0f)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        transition(activity)

        // 6% backdrop leaves bubbles readable. Consume outside taps so an underlying
        // message can't be sent or deleted accidentally while the recorder has focus.
        val backdrop = FrameLayout(activity).apply {
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setBackgroundColor(0x10000000)
        }
        panel.background = rounded(activity, panelColor, 24, 0xFF304257.toInt())
        panel.setPadding(px(activity, 16), px(activity, 14), px(activity, 16), px(activity, 14))
        panel.elevation = px(activity, 12).toFloat()
        panel.isClickable = true

        val margin = px(activity, 12)
        val maxWidth = px(activity, 480)
        val placement = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        backdrop.addView(panel, placement)
        var safeLeft = 0
        var safeRight = 0

        fun place(width: Int) {
            val available = width - safeLeft - safeRight - margin * 2
            val wanted = if (available > 0) min(available, maxWidth) else FrameLayout.LayoutParams.MATCH_PARENT
            if (placement.width != wanted) {
                placement.width = wanted
                panel.layoutParams = placement
            }
        }
        backdrop.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ -> place(right - left) }
        ViewCompat.setOnApplyWindowInsetsListener(backdrop) { view, incoming ->
            val safe = incoming.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            safeLeft = safe.left
            safeRight = safe.right
            view.setPadding(safe.left + margin, safe.top + margin, safe.right + margin, safe.bottom + margin)
            place(view.width)
            incoming
        }
        activity.setContentView(backdrop)
        ViewCompat.requestApplyInsets(backdrop)
    }

    fun action(context: Context, text: String, kind: String = "secondary"): Button {
        val bg = when (kind) {
            "record" -> teal
            "stop" -> 0xFFFB7185.toInt()
            else -> 0xFF202C40.toInt()
        }
        val foreground = if (kind == "secondary") ink else 0xFF10202B.toInt()
        return Button(context).apply {
            this.text = text
            isAllCaps = false
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(0xFF9AA9BD.toInt(), foreground)
            ))
            textSize = 14f
            minHeight = px(context, 48)
            minimumHeight = px(context, 48)
            minWidth = 0
            minimumWidth = 0
            setPadding(px(context, 12), px(context, 8), px(context, 12), px(context, 8))
            stateListAnimator = null
            background = RippleDrawable(
                ColorStateList.valueOf(0x25FFFFFF),
                rounded(context, bg, 14), rounded(context, Color.WHITE, 14)
            )
        }
    }

    fun px(context: Context, dp: Int): Int = (dp * context.resources.displayMetrics.density).roundToInt()

    fun rounded(context: Context, fill: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = px(context, radiusDp).toFloat()
        if (stroke != null) setStroke(px(context, 1), stroke)
    }
}
