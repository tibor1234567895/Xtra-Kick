package com.xtrakick.app.ui.player

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.view.View
import com.xtrakick.app.model.chat.ChatEmoteSpan
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.ui.chat.ChatAdapter
import kotlin.math.min

/** A line keeps its measured width while images arrive, so following messages cannot catch it. */
internal class DanmakuLine(
    private val paint: TextPaint,
    private val emoteSize: Int,
    private val color: Int,
    private val outline: Boolean,
) {
    private class Run(
        val x: Float,
        val text: String,
        val layers: Array<Drawable?>? = null,
        val fallbackScale: Float = 1f,
    )
    private val runs = ArrayList<Run>()
    private var active = true
    var width = 0f
        private set

    fun prepare(
        message: ChatMessage,
        text: String,
        settings: ScrollingChatSettings,
        adapter: ChatAdapter?,
        host: View,
    ) {
        if (adapter == null || !settings.emotes) return addText(text)
        val body = SpannableStringBuilder(message.message.orEmpty().replace('\n', ' ').replace('\r', ' ').replace('\t', ' '))
        val images = adapter.danmakuEmotes(message, body)
        if (images.isEmpty()) return addText(text)
        if (settings.names) addText("${message.userName?.takeIf { it.isNotBlank() } ?: message.userLogin}: ")
        var offset = 0
        for (image in images) {
            if (image.start < offset || image.end > body.length) continue
            val segment = body.substring(offset, image.start)
            addText(if (offset == 0) segment.trimStart() else segment)
            val span = body.getSpans(image.start, image.end, ChatEmoteSpan::class.java).firstOrNull()
            val layers = if (image.overlayEmote == null) {
                listOf(image)
            } else {
                generateSequence(image) { it.overlayEmote }.take(12).toList()
            }
            val drawables = arrayOfNulls<Drawable>(layers.size)
            val fallback = span?.name.orEmpty()
            addEmoteRun(fallback, drawables)
            layers.forEachIndexed { index, layer ->
                adapter.loadDanmakuEmote(layer, emoteSize, host, { active }) { drawable ->
                    drawables[index] = drawable
                }
            }
            offset = image.end
        }
        addText(body.substring(offset))
    }

    internal fun addEmoteRun(fallback: String, drawables: Array<Drawable?>) {
        val scale = min(1f, emoteSize / paint.measureText(fallback).coerceAtLeast(1f))
        runs.add(Run(width, fallback, drawables, scale))
        width += emoteSize
    }

    private fun addText(text: String) {
        if (text.isEmpty()) return
        val stripped = if (text.contains("[emote:")) text.replace(danmakuEmoteTag, "$1") else text
        val normalized = if (stripped.contains("  ")) stripped.replace(consecutiveSpaces, " ") else stripped
        if (normalized.isEmpty()) return
        runs.add(Run(width, normalized))
        width += paint.measureText(normalized)
    }

    private companion object {
        private val consecutiveSpaces = Regex("""\s{2,}""")
    }

    fun release() {
        active = false
        for (run in runs) {
            val layers = run.layers ?: continue
            for (drawable in layers) (drawable as? Animatable)?.stop()
        }
        runs.clear()
    }

    fun draw(canvas: Canvas, left: Float, baseline: Float, center: Float) {
        for (i in runs.indices) {
            val run = runs[i]
            val x = left + run.x
            if (x > canvas.width) break
            val layers = run.layers
            if (layers == null) {
                drawText(canvas, run.text, x, baseline)
            } else if (layers[0] == null) {
                canvas.save()
                canvas.scale(run.fallbackScale, run.fallbackScale, x, center)
                drawText(canvas, run.text, x, baseline)
                canvas.restore()
            } else {
                for (drawable in layers) {
                    if (drawable == null) continue
                    val bounds = drawable.bounds
                    val scale = emoteSize.toFloat() / maxOf(1, bounds.width(), bounds.height())
                    canvas.save()
                    canvas.translate(x + emoteSize / 2f, center)
                    canvas.scale(scale, scale)
                    canvas.translate(-bounds.exactCenterX(), -bounds.exactCenterY())
                    drawable.draw(canvas)
                    canvas.restore()
                }
            }
        }
    }

    private fun drawText(canvas: Canvas, text: String, x: Float, baseline: Float) {
        if (outline) {
            paint.style = Paint.Style.STROKE
            paint.color = Color.BLACK
            canvas.drawText(text, x, baseline, paint)
        }
        paint.style = Paint.Style.FILL
        paint.color = color
        canvas.drawText(text, x, baseline, paint)
    }
}
