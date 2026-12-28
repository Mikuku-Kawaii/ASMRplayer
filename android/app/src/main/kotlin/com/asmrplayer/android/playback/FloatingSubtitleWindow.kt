package com.asmrplayer.android.playback

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.TypedValue
import android.view.*
import android.view.WindowManager.LayoutParams
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.asmrplayer.android.subtitles.FloatingPreferences
import com.asmrplayer.android.subtitles.FloatingSubtitleSettings
import com.asmrplayer.android.subtitles.largestFittingSize
import kotlin.math.abs
import kotlin.math.roundToInt

/** A small, non-focusable window. Only its visible text panel handles touches. */
internal class FloatingSubtitleWindow(context: Context, private val settings: FloatingSubtitleSettings) {
    @Suppress("DEPRECATION")
    private val type = if (Build.VERSION.SDK_INT >= 26) LayoutParams.TYPE_APPLICATION_OVERLAY else LayoutParams.TYPE_PHONE
    private val visualContext by lazy {
        if (Build.VERSION.SDK_INT >= 30) {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            context.createDisplayContext(display).createWindowContext(type, null)
        } else context
    }
    private val manager by lazy { visualContext.getSystemService(WindowManager::class.java) }
    // Dragging and saved positions use physical screen coordinates, also in RTL.
    @SuppressLint("RtlHardcoded")
    private val params = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, type,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_SECURE,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        title = "ASMR Player 悬浮字幕"
    }
    private var panel: Caption? = null
    private fun dp(value: Int) = (value * visualContext.resources.displayMetrics.density).roundToInt()

    private fun availableSpace(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.currentWindowMetrics
            val inset = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return (metrics.bounds.width() - inset.left - inset.right) to (metrics.bounds.height() - inset.top - inset.bottom)
        }
        val metrics = visualContext.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    fun show(line: String) {
        val current = panel
        val style = settings.options.value
        if (current != null && current.text.toString() == line && current.style == style) return
        val view = current ?: Caption(visualContext)
        if (view.style != style) view.applyStyle(style)
        view.text = line
        view.layoutPanel()
        if (current == null) {
            manager.addView(view, params)
            panel = view
        } else {
            manager.updateViewLayout(view, params)
        }
    }

    fun hide() {
        val view = panel ?: return
        panel = null
        try { manager.removeViewImmediate(view) }
        catch (_: IllegalArgumentException) { /* Already detached by the system. */ }
    }

    // A service window does not inherit the Activity theme.
    private inner class Caption(context: Context) :
        AppCompatTextView(ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat)) {
        private var maxX = 0
        private var maxY = 0
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private val slop = ViewConfiguration.get(context).scaledTouchSlop

        var style: FloatingPreferences? = null
            private set

        fun applyStyle(value: FloatingPreferences) {
            style = value
            background = if (value.background) GradientDrawable().apply {
                setColor(0xD4151925.toInt())
                cornerRadius = dp(16).toFloat()
            } else null
            if (value.background) setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            else setShadowLayer(dp(4).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
        }

        init {
            setTextColor(0xFFFCFAFF.toInt())
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnLongClickListener { settings.setEnabled(false); true }
            ViewCompat.replaceAccessibilityAction(this, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                "关闭悬浮字幕") { view, _ -> view.performLongClick() }
        }

        fun layoutPanel() {
            val (width, height) = availableSpace()
            val widthSpec = MeasureSpec.makeMeasureSpec((width - dp(24)).coerceIn(1, dp(600)), MeasureSpec.AT_MOST)
            val freeHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            // Measure the entire paragraph before sizing the window. A capped
            // height would silently clip its last lines even without ellipsize.
            val heightLimit = (height * 3 / 4).coerceAtLeast(dp(48))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.options.value.sizeSp.toFloat())
            measure(widthSpec, freeHeight)
            if (measuredHeight > heightLimit) {
                val size = largestFittingSize(textSize.toInt()) { px ->
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, px.toFloat())
                    measure(widthSpec, freeHeight)
                    measuredHeight <= heightLimit
                }
                setTextSize(TypedValue.COMPLEX_UNIT_PX, size.toFloat())
                measure(widthSpec, freeHeight)
            }
            params.width = measuredWidth
            params.height = measuredHeight
            maxX = (width - measuredWidth).coerceAtLeast(0)
            maxY = (height - measuredHeight).coerceAtLeast(0)
            if (!dragging) {
                params.x = (settings.x * maxX).roundToInt().coerceIn(0, maxX)
                params.y = (settings.y * maxY).roundToInt().coerceIn(0, maxY)
            }
        }

        override fun onConfigurationChanged(configuration: android.content.res.Configuration) {
            super.onConfigurationChanged(configuration)
            if (panel === this) {
                dragging = false
                layoutPanel()
                updatePanel()
            }
        }

        private fun updatePanel() {
            try { manager.updateViewLayout(this, params) }
            catch (_: RuntimeException) { settings.setEnabled(false, "悬浮窗已关闭，请检查权限后重试。") }
        }

        // Only intercept drags. There is no single-tap action. TextView handles
        // long press, including the labelled accessibility action above.
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (dragging || abs(dx) > slop || abs(dy) > slop) {
                        dragging = true
                        cancelLongPress()
                        params.x = (startX + dx).roundToInt().coerceIn(0, maxX)
                        params.y = (startY + dy).roundToInt().coerceIn(0, maxY)
                        updatePanel()
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                    dragging = false
                    isPressed = false
                    settings.savePosition(if (maxX == 0) .5f else params.x.toFloat() / maxX,
                        if (maxY == 0) .78f else params.y.toFloat() / maxY)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
