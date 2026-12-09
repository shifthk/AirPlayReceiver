package com.airplayreceiver.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.airplayreceiver.R
import com.airplayreceiver.airplay.VideoSurfaces
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A movable, resizable window over other apps that shows the mirrored iPhone screen.
 *
 * Drag to move, pinch or drag the corner handle to resize, tap for the full-screen and close
 * buttons, double-tap to go full screen. Position and size are remembered.
 */
class FloatingMirrorWindow(
    context: Context,
    private val onFullscreen: () -> Unit,
    private val onClose: () -> Unit,
) {
    private val TAG = "FloatingMirrorWindow"

    // Overlay windows should be created from a window context on Android 11+.
    private val ctx: Context = if (Build.VERSION.SDK_INT >= 30) {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        context.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    } else {
        context
    }
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences("airplay", Context.MODE_PRIVATE)
    private val density = ctx.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val hideControls = Runnable { setControlsVisible(false) }

    private var root: FrameLayout? = null
    private var controls: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var surface: Surface? = null

    /** Video width / height. iPhones mirror in portrait until rotated. */
    private var aspect = 9f / 19.5f

    /** Length of the window's longer side, in pixels. */
    private var longEdge = 0

    val isShowing: Boolean get() = root != null

    fun show() {
        if (root != null) return
        val screen = screenSize()
        longEdge = clampLong(prefs.getInt(KEY_LONG, (min(screen.x, screen.y) * 0.6f).roundToInt()), screen)
        val (w, h) = windowSize()
        val p = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_X, screen.x - w - dp(24))
            y = prefs.getInt(KEY_Y, (screen.y - h) / 2)
            title = "AirPlay mirror"
        }
        clampPosition(p, screen)

        val view = buildView()
        try {
            wm.addView(view, p)
        } catch (e: RuntimeException) {
            // Permission revoked, or the system refused the overlay.
            Log.e(TAG, "Could not show floating window", e)
            return
        }
        root = view
        params = p
    }

    fun hide() {
        val view = root ?: return
        handler.removeCallbacks(hideControls)
        saveGeometry()
        releaseSurface()
        try {
            wm.removeViewImmediate(view)
        } catch (e: RuntimeException) {
            Log.w(TAG, "removeView failed", e)
        }
        root = null
        controls = null
        params = null
    }

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val newAspect = width.toFloat() / height
        if (abs(newAspect - aspect) < 0.01f) return
        aspect = newAspect
        if (root != null) resize(longEdge, keepCenter = true)
    }

    /** The screen rotated or changed size: keep the window inside it. */
    fun onScreenChanged() {
        if (root == null) return
        resize(longEdge, keepCenter = true)
    }

    // --- views ---

    @SuppressLint("ClickableViewAccessibility")
    private fun buildView(): FrameLayout {
        val frame = FrameLayout(ctx).apply {
            setBackgroundColor(Color.BLACK)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                }
            }
            clipToOutline = true
        }

        val texture = TextureView(ctx).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    val s = Surface(st)
                    surface = s
                    VideoSurfaces.attach(this@FloatingMirrorWindow, s)
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    releaseSurface()
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        frame.addView(texture, FrameLayout.LayoutParams(MATCH, MATCH))

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
            addView(button(R.drawable.ic_float_fullscreen, "Full screen") { onFullscreen() })
            addView(button(R.drawable.ic_float_close, "Stop mirroring") { onClose() })
        }
        frame.addView(bar, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END))
        controls = bar

        val handle = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_float_resize)
            alpha = 0.6f
            setPadding(dp(6), dp(6), dp(4), dp(4))
            contentDescription = "Resize"
            setOnTouchListener(ResizeHandleTouch())
        }
        frame.addView(handle, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.BOTTOM or Gravity.END))

        frame.setOnTouchListener(WindowTouch())
        return frame
    }

    private fun button(icon: Int, description: String, action: () -> Unit) = ImageView(ctx).apply {
        setImageResource(icon)
        setBackgroundResource(R.drawable.bg_float_button)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        contentDescription = description
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(8) }
        setOnClickListener { action() }
    }

    private fun setControlsVisible(visible: Boolean) {
        controls?.visibility = if (visible) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideControls)
        if (visible) handler.postDelayed(hideControls, 3000)
    }

    private fun releaseSurface() {
        VideoSurfaces.detach(this)
        surface?.release()
        surface = null
    }

    // --- touch ---

    /** Drag to move, pinch to resize, tap for controls, double-tap for full screen. */
    private inner class WindowTouch : View.OnTouchListener {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private var multiTouch = false

        private val scale = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                resize((longEdge * detector.scaleFactor).roundToInt(), keepCenter = true)
                return true
            }
        })

        private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                setControlsVisible(controls?.visibility != View.VISIBLE)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                onFullscreen()
                return true
            }
        })

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = params ?: return false
            scale.onTouchEvent(e)
            taps.onTouchEvent(e)  // cancels its own taps once the finger moves or a second finger lands
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = p.x
                    startY = p.y
                    dragging = false
                    multiTouch = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
                MotionEvent.ACTION_MOVE -> if (!multiTouch) {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) dragging = true
                    if (dragging) {
                        p.x = startX + dx.roundToInt()
                        p.y = startY + dy.roundToInt()
                        clampPosition(p, screenSize())
                        updateLayout()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging || multiTouch) saveGeometry()
                    dragging = false
                    multiTouch = false
                }
            }
            return true
        }
    }

    /** Dragging the bottom-right handle resizes with the top-left corner fixed. */
    private inner class ResizeHandleTouch : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startW = 0
        private var startH = 0
        private var startLong = 0

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = params ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startW = p.width
                    startH = p.height
                    startLong = longEdge
                }
                MotionEvent.ACTION_MOVE -> {
                    val factor = max((startW + e.rawX - downX) / startW, (startH + e.rawY - downY) / startH)
                    resize((startLong * factor).roundToInt(), keepCenter = false)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> saveGeometry()
            }
            return true
        }
    }

    // --- geometry ---

    private fun resize(newLong: Int, keepCenter: Boolean) {
        val p = params ?: return
        val screen = screenSize()
        longEdge = clampLong(newLong, screen)
        val (w, h) = windowSize()
        if (keepCenter) {
            p.x += (p.width - w) / 2
            p.y += (p.height - h) / 2
        }
        p.width = w
        p.height = h
        clampPosition(p, screen)
        updateLayout()
    }

    private fun windowSize(): Pair<Int, Int> =
        if (aspect < 1f) (longEdge * aspect).roundToInt() to longEdge
        else longEdge to (longEdge / aspect).roundToInt()

    private fun clampLong(value: Int, screen: Point): Int {
        val maxLong = if (aspect < 1f) min(screen.y.toFloat(), screen.x / aspect) else min(screen.x.toFloat(), screen.y * aspect)
        val minLong = dp(160).toFloat()
        return value.toFloat().coerceIn(minLong, max(minLong, maxLong)).roundToInt()
    }

    private fun clampPosition(p: WindowManager.LayoutParams, screen: Point) {
        p.x = p.x.coerceIn(0, max(0, screen.x - p.width))
        p.y = p.y.coerceIn(0, max(0, screen.y - p.height))
    }

    private fun updateLayout() {
        val view = root ?: return
        try {
            wm.updateViewLayout(view, params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "updateViewLayout failed", e)
        }
    }

    private fun saveGeometry() {
        val p = params ?: return
        prefs.edit().putInt(KEY_X, p.x).putInt(KEY_Y, p.y).putInt(KEY_LONG, longEdge).apply()
    }

    private fun screenSize(): Point =
        if (Build.VERSION.SDK_INT >= 30) {
            wm.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
        } else {
            Point().also {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealSize(it)
            }
        }

    private fun dp(value: Int) = (value * density).roundToInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        const val KEY_X = "float_x"
        const val KEY_Y = "float_y"
        const val KEY_LONG = "float_long"
    }
}
