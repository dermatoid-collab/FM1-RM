package it.fm1rm

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View

/**
 * The front panel: drawn by the emulator into a bitmap at its own size (1280 x 820 for the FM-1,
 * 1920 x 880 for the SMK-37), shown scaled to fit, centred. Touches go back in panel pixels;
 * every finger on its own.
 */
class PanelView(context: Context) : View(context), Choreographer.FrameCallback {
    private var bitmap: Bitmap? = null
    private val dst = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private var ticking = false
    private var lastDraw = 0L

    /** Take the panel's size again (after a boot: the board may have changed). */
    fun resetPanel() {
        val w = Native.panelWidth()
        val h = Native.panelHeight()
        val b = bitmap
        if (b == null || b.width != w || b.height != h) {
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            layoutDst()
        }
        invalidate()
    }

    /** Where the panel sits on the view: as large as it fits, centred. */
    private fun layoutDst() {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s
        val h = b.height * s
        dst.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    /** The panel's bounds on the view, for laying out what goes around it. */
    fun panelBounds(): RectF = RectF(dst)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        layoutDst()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (bitmap == null) resetPanel()
        ticking = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        ticking = false
        Choreographer.getInstance().removeFrameCallback(this)
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!ticking) return
        // at most ~60 panels a second (the LCD's own rate is lower; a 120 Hz screen gains nothing)
        if (frameTimeNanos - lastDraw >= 15_000_000L) {
            bitmap?.let {
                if (Native.draw(it)) {
                    lastDraw = frameTimeNanos
                    invalidate()
                }
            }
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        bitmap?.let { canvas.drawBitmap(it, null, dst, paint) }
    }

    private fun px(x: Float): Float {
        val b = bitmap ?: return 0f
        return (x - dst.left) * b.width / dst.width()
    }

    private fun py(y: Float): Float {
        val b = bitmap ?: return 0f
        return (y - dst.top) * b.height / dst.height()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (bitmap == null || dst.isEmpty) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                Native.touch(0, e.getPointerId(i), px(e.getX(i)), py(e.getY(i)))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) {
                    Native.touch(1, e.getPointerId(i), px(e.getX(i)), py(e.getY(i)))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                Native.touch(2, e.getPointerId(i), 0f, 0f)
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until e.pointerCount) Native.touch(2, e.getPointerId(i), 0f, 0f)
            }
        }
        return true
    }
}
