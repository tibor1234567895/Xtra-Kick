package com.xtrakick.app.ui.player

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.edit
import com.google.re2j.Pattern
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.ui.chat.ChatAdapter
import com.xtrakick.app.util.AppConstants
import kotlin.random.Random

internal data class ScrollingChatSettings(
    val enabled: Boolean = false,
    val showPanel: Boolean = true,
    val size: Int = 18,
    val opacity: Int = 90,
    val speed: Int = 100,
    val density: Int = 4,
    val top: Int = 5,
    val bottom: Int = 30,
    val color: Int = 0,
    val font: Int = 0,
    val weight: Int = 700,
    val emotes: Boolean = true,
    val emoteSize: Int = 140,
    val rowDensity: Int = 100,
    val interactive: Boolean = false,
    val filters: String = "",
    val outline: Boolean = true,
    val names: Boolean = false,
    val random: Boolean = true,
) {
    fun save(prefs: SharedPreferences) = prefs.edit {
        putBoolean(ENABLED, enabled)
        putBoolean(AppConstants.KEY_CHAT_OPENED, showPanel)
        putInt("scrolling_chat_size", size)
        putInt("scrolling_chat_opacity", opacity)
        putInt("scrolling_chat_speed", speed)
        putInt("scrolling_chat_density", density)
        putInt("scrolling_chat_top", top)
        putInt("scrolling_chat_bottom", bottom)
        putInt("scrolling_chat_color", color)
        putInt("scrolling_chat_font", font)
        putInt("scrolling_chat_weight", weight)
        putBoolean("scrolling_chat_emotes", emotes)
        putInt("scrolling_chat_emote_size", emoteSize)
        putInt("scrolling_chat_rows", rowDensity)
        putBoolean("scrolling_chat_interactive", interactive)
        putString("scrolling_chat_filters", filters)
        putBoolean("scrolling_chat_outline", outline)
        putBoolean("scrolling_chat_names", names)
        putBoolean("scrolling_chat_random", random)
    }

    companion object {
        private const val ENABLED = "scrolling_chat"
        private val defaults = ScrollingChatSettings()

        fun isEnabled(prefs: SharedPreferences) = prefs.getBoolean(ENABLED, defaults.enabled)

        fun read(prefs: SharedPreferences): ScrollingChatSettings {
            val top = prefs.getInt("scrolling_chat_top", defaults.top).snap(0, 90, 5)
            return ScrollingChatSettings(
                enabled = isEnabled(prefs),
                showPanel = prefs.getBoolean(AppConstants.KEY_CHAT_OPENED, defaults.showPanel),
                size = prefs.getInt("scrolling_chat_size", defaults.size).coerceIn(10, 36),
                opacity = prefs.getInt("scrolling_chat_opacity", defaults.opacity).snap(10, 100, 5),
                speed = prefs.getInt("scrolling_chat_speed", defaults.speed).snap(50, 250, 10),
                density = prefs.getInt("scrolling_chat_density", defaults.density).coerceIn(1, 15),
                top = top,
                bottom = prefs.getInt("scrolling_chat_bottom", defaults.bottom).snap(0, 90 - top, 5),
                color = prefs.getInt("scrolling_chat_color", defaults.color).coerceIn(0, 5),
                font = prefs.getInt("scrolling_chat_font", defaults.font).coerceIn(0, 2),
                weight = prefs.getInt("scrolling_chat_weight", defaults.weight).snap(100, 900, 100),
                emotes = prefs.getBoolean("scrolling_chat_emotes", defaults.emotes),
                emoteSize = prefs.getInt("scrolling_chat_emote_size", defaults.emoteSize).snap(80, 250, 10),
                rowDensity = prefs.getInt("scrolling_chat_rows", defaults.rowDensity).snap(10, 100, 5),
                interactive = prefs.getBoolean("scrolling_chat_interactive", defaults.interactive),
                filters = prefs.getString("scrolling_chat_filters", "").orEmpty(),
                outline = prefs.getBoolean("scrolling_chat_outline", defaults.outline),
                names = prefs.getBoolean("scrolling_chat_names", defaults.names),
                random = prefs.getBoolean("scrolling_chat_random", defaults.random),
            )
        }

        private fun Int.snap(min: Int, max: Int, step: Int): Int {
            val clamped = coerceIn(min, max)
            return (((clamped - min + step / 2) / step) * step + min).coerceIn(min, max)
        }
    }
}

private fun compileDanmakuFilter(entry: String): Pattern {
    val pattern = if (entry.length > 2 && entry.startsWith('/') && entry.endsWith('/')) {
        entry.substring(1, entry.lastIndex)
    } else {
        Pattern.quote(entry)
    }
    return Pattern.compile(pattern, Pattern.CASE_INSENSITIVE)
}

private fun nonBlankFilterLines(input: String): Sequence<String> =
    input.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }

internal fun danmakuFilters(input: String): List<Pattern> =
    nonBlankFilterLines(input).map(::compileDanmakuFilter).toList()

internal fun danmakuFiltersSafe(input: String): List<Pattern> =
    nonBlankFilterLines(input)
        .mapNotNull { entry -> runCatching { compileDanmakuFilter(entry) }.getOrNull() }
        .toList()

internal val danmakuEmoteTag = Regex("""\[emote:\d+:([^]]+)]""")
private val spaces = Regex("""\s+""")

internal fun ChatMessage.scrollingText(showName: Boolean): String? {
    if (isDeleted || isReply || isPending) return null
    val name = userName?.takeIf { it.isNotBlank() } ?: userLogin?.takeIf { it.isNotBlank() } ?: return null
    val body = message?.replace(danmakuEmoteTag, "$1")?.replace(spaces, " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (showName) "$name: $body" else body
}

class ScrollingChatView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private class Comment(val message: ChatMessage, val line: DanmakuLine, val start: Long, val center: Float)
    private var filters = emptyList<Pattern>()
    private var emoteSize = 0
    private var baselineOffset = 0f

    private val comments = ArrayList<Comment>()
    private val paint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val dp = resources.displayMetrics.density
    private var settings = ScrollingChatSettings()
    private var freeAt = LongArray(0)
    private var velocity = 0f
    private var lineHeight = 0f
    private var firstCenter = 0f
    private var nextAt = 0L

    internal fun configure(value: ScrollingChatSettings) {
        settings = value
        filters = if (value.filters.isBlank()) emptyList() else danmakuFiltersSafe(value.filters)
        alpha = value.opacity / 100f
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value.size.toFloat(), resources.displayMetrics)
        val family = when (value.font) {
            1 -> Typeface.SERIF
            2 -> Typeface.MONOSPACE
            else -> Typeface.SANS_SERIF
        }
        paint.typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(family, value.weight, false)
        } else {
            Typeface.create(family, if (value.weight >= 600) Typeface.BOLD else Typeface.NORMAL)
        }
        emoteSize = if (value.emotes) (paint.textSize * value.emoteSize / 100).toInt().coerceAtLeast(1) else 0
        paint.strokeWidth = paint.textSize * 0.13f
        paint.strokeJoin = Paint.Join.ROUND
        resetLanes()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = resetLanes()

    private fun resetLanes() {
        clear()
        val metrics = paint.fontMetrics
        baselineOffset = -(metrics.top + metrics.bottom) / 2
        val rowHeight = maxOf(metrics.bottom - metrics.top + paint.strokeWidth, emoteSize.toFloat()) + 2 * dp
        lineHeight = rowHeight * 100 / settings.rowDensity
        val available = height * (100 - settings.top - settings.bottom) / 100f
        val rows = (1 + ((available - rowHeight) / lineHeight).toInt()).coerceIn(1, 32)
        freeAt = LongArray(rows)
        firstCenter = (height * settings.top / 100f).coerceAtMost((height - rowHeight).coerceAtLeast(0f)) + rowHeight / 2
        // Every comment travels at the same speed so a short message cannot catch a longer one.
        velocity = width * settings.speed / 500_000f
    }

    internal fun offer(message: ChatMessage, now: Long = SystemClock.uptimeMillis(), adapter: ChatAdapter? = null) {
        if (!settings.enabled || velocity <= 0f) return
        if (now < nextAt || comments.size >= 80) return
        val start = if (settings.random) Random.nextInt(freeAt.size) else 0
        for (offset in freeAt.indices) {
            val lane = (start + offset) % freeAt.size
            if (freeAt[lane] > now) continue
            val body = message.scrollingText(settings.names) ?: return
            if (filters.any { it.matcher(body).find() }) return
            val color = when (settings.color) {
                1 -> message.color?.let { runCatching { Color.parseColor(it) }.getOrNull() } ?: Color.WHITE
                2 -> Color.YELLOW
                3 -> Color.CYAN
                4 -> 0xFF72FF93.toInt()
                5 -> 0xFFFF9BCB.toInt()
                else -> Color.WHITE
            }
            val line = DanmakuLine(paint, emoteSize, color, settings.outline)
            line.prepare(message, body, settings, adapter, this)
            comments.add(Comment(message, line, now, firstCenter + lane * lineHeight))
            freeAt[lane] = now + ((line.width + 20 * dp) / velocity).toLong()
            nextAt = now + (1000L + settings.density - 1) / settings.density
            if (comments.size == 1) postInvalidateOnAnimation()
            return
        }
    }

    internal fun messageAt(x: Float, y: Float, time: Long): ChatMessage? {
        if (!settings.interactive) return null
        return comments.firstOrNull { item ->
            val left = width - (time - item.start) * velocity
            time >= item.start && kotlin.math.abs(y - item.center) <= lineHeight * settings.rowDensity / 200 &&
                x in left..(left + item.line.width)
        }?.message
    }

    internal fun removeDeleted(messages: List<ChatMessage>) {
        if (comments.isEmpty()) return
        val deleted = messages.mapNotNullTo(mutableSetOf()) { if (it.isDeleted) it.id else null }
        if (deleted.isEmpty()) return
        for (i in comments.lastIndex downTo 0) {
            if (comments[i].message.id in deleted) comments.removeAt(i).line.release()
        }
        invalidate()
    }

    internal fun clear() {
        freeAt.fill(0)
        nextAt = 0
        if (comments.isNotEmpty()) {
            comments.forEach { it.line.release() }
            comments.clear()
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        for (i in comments.lastIndex downTo 0) {
            val item = comments[i]
            val x = width - (now - item.start) * velocity
            if (x + item.line.width < 0) {
                comments.removeAt(i).line.release()
            } else {
                item.line.draw(canvas, x, item.center + baselineOffset, item.center)
            }
        }
        if (comments.isNotEmpty()) postInvalidateOnAnimation()
    }
}
