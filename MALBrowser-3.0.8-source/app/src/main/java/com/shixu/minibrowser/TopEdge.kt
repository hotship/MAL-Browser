package com.shixu.minibrowser

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable

/** Paint only the reserved top strip; sample colors stay in memory. */
internal class TopEdge : Drawable() {
    private val paint = Paint()
    private var solid = Color.WHITE
    private var band = 0
    private var colors: IntArray? = null
    private var left = 0
    private var right = 0

    fun update(base: Int, stops: IntArray?, height: Int, x0: Int, x1: Int) {
        if (base == solid && stops === colors && band == height && x0 == left && x1 == right) return
        solid = base
        colors = stops
        band = height
        left = x0
        right = x1
        paint.shader = if (stops != null && right > left)
            LinearGradient(left.toFloat(), 0f, right.toFloat(), 0f, stops, null, Shader.TileMode.CLAMP)
        else null
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        canvas.drawColor(solid)
        if (band > 0 && paint.shader != null)
            canvas.drawRect(0f, 0f, bounds.right.toFloat(), band.toFloat(), paint)
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.OPAQUE

    companion object {
        const val STOPS = 31
        fun colors(bitmap: Bitmap): IntArray {
            val reds = IntArray(9)
            val greens = IntArray(9)
            val blues = IntArray(9)
            return IntArray(STOPS) { i ->
                for (n in 0..8) {
                    val c = bitmap.getPixel(i * 3 + n % 3, n / 3)
                    reds[n] = Color.red(c)
                    greens[n] = Color.green(c)
                    blues[n] = Color.blue(c)
                }
                reds.sort()
                greens.sort()
                blues.sort()
                Color.rgb(reds[4], greens[4], blues[4])
            }
        }
    }
}
