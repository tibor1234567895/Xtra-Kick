package com.xtrakick.app.ui.view

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.text.style.ReplacementSpan
import com.xtrakick.app.model.chat.NamePaint
import kotlin.math.max
import kotlin.math.min

class NamePaintSpan(
    private val name: String,
    private val type: String,
    private val colors: IntArray,
    private val colorPositions: FloatArray,
    private val angle: Int?,
    private val repeat: Boolean?,
    private val shadows: List<NamePaint.Shadow>?,
) : ReplacementSpan() {

    private val matrix = Matrix()
    private val points = FloatArray(4)
    private var cachedShader: Shader? = null
    private var cachedX: Float = Float.NaN
    private var cachedTop: Int = Int.MIN_VALUE
    private var cachedBottom: Int = Int.MIN_VALUE
    private var cachedWidth: Float = Float.NaN

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) {
            val paintFm = paint.fontMetrics
            fm.ascent = paintFm.ascent.toInt()
            fm.bottom = paintFm.bottom.toInt()
            fm.descent = paintFm.descent.toInt()
            fm.leading = paintFm.leading.toInt()
            fm.top = paintFm.top.toInt()
        }
        return paint.measureText(name).toInt()
    }

    private fun matchesCachedShader(x: Float, top: Int, bottom: Int, width: Float): Boolean {
        if (cachedShader == null) return false
        return cachedX == x && cachedTop == top && cachedBottom == bottom && cachedWidth == width
    }

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val yOffset = y.toFloat()
        shadows?.forEach {
            paint.setShadowLayer(it.radius, it.xOffset, it.yOffset, it.color)
            canvas.drawText(name, x, yOffset, paint)
        }
        paint.clearShadowLayer()
        val width = paint.measureText(name)
        val shader = if (matchesCachedShader(x, top, bottom, width)) {
            cachedShader
        } else {
            val tileMode = if (repeat == true) Shader.TileMode.REPEAT else Shader.TileMode.CLAMP
            val created = when (type) {
                "LINEAR_GRADIENT" -> {
                    val height = (bottom - top).toFloat()
                    val topFloat = top.toFloat()
                    points[0] = x
                    points[1] = topFloat
                    points[2] = x + width
                    points[3] = topFloat
                    matrix.setRotate(((angle ?: 0) - 90).toFloat(), x + (width / 2), top + (height / 2))
                    matrix.mapPoints(points)
                    LinearGradient(
                        points[0],
                        min(points[1], bottom.toFloat()),
                        points[2],
                        max(points[3], topFloat),
                        colors,
                        colorPositions,
                        tileMode
                    )
                }
                "RADIAL_GRADIENT" -> {
                    val halfWidth = width / 2f
                    val height = (bottom - top).toFloat()
                    if (halfWidth > 0f) {
                        RadialGradient(
                            x + halfWidth,
                            top + (height / 2),
                            halfWidth,
                            colors,
                            colorPositions,
                            tileMode
                        )
                    } else null
                }
                else -> null
            }
            cachedShader = created
            cachedX = x
            cachedTop = top
            cachedBottom = bottom
            cachedWidth = width
            created
        }
        val previousShader = paint.shader
        if (shader != null) {
            paint.shader = shader
        }
        canvas.drawText(name, x, yOffset, paint)
        paint.shader = previousShader
    }
}