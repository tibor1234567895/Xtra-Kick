package com.xtrakick.app.ui.chat

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.text.Spannable
import android.text.style.ImageSpan
import android.widget.EditText
import androidx.fragment.app.Fragment
import coil3.asDrawable
import coil3.imageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import coil3.size.Dimension
import coil3.size.Size
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.ui.view.CenteredImageSpan
import com.xtrakick.app.util.chat.ChatAdapterUtils

/**
 * Renders known emote names inside the chat message input as inline images.
 *
 * The underlying text always stays the plain emote name — only spans are added or
 * removed — so sending, autocomplete, cursor movement and backspace editing keep
 * behaving exactly like plain text. Deleting a character of a spanned name simply
 * makes the token stop matching and the span disappears.
 *
 * The emote lookup is cached and refreshed via [refresh] (called whenever the
 * fragment observes emote data changes), never rebuilt per keystroke.
 */
class InputEmoteRenderer(
    private val fragment: Fragment,
    private val editText: EditText,
    emoteQuality: String,
    private val lookup: () -> Map<String, Emote>,
) {

    var emoteQuality: String = emoteQuality
        set(value) {
            if (field == value) return
            field = value
            refresh()
        }

    private var cachedLookup: Map<String, Emote> = emptyMap()
    private var generation = 0L
    private var enabled = false
    private var animationsFrozen = false
    private var sizePx = (editText.textSize * EMOTE_SCALE).toInt().coerceAtLeast(1)

    private val textWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(editable: Editable) {
            applySpans(editable)
        }
    }

    /**
     * Bounded cache so repeated typing does not re-enqueue loads for the same emote URL.
     * Eviction is safe without stopping the evicted wrapper: entries are only evicted
     * while a span (or a load started by a scan) is live, and any token removal goes
     * through applySpans, which stops its spans before the next insert can evict.
     */
    private val drawableCache = object : LinkedHashMap<String, Drawable>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Drawable>?): Boolean {
            return size > DRAWABLE_CACHE_MAX
        }
    }

    // The input never contains other ImageSpans (autocomplete styling is not ImageSpan-based),
    // so removal by ImageSpan type is safe and needs no marker subclass.

    /** Animated drawable whose frames invalidate the EditText through the shared throttled scheduler. */
    private class ThrottledInputDrawable(
        private val delegate: Drawable,
        private val view: EditText,
    ) : Drawable(), Animatable, Drawable.Callback {

        private val animation = delegate as Animatable

        init {
            delegate.callback = this
        }

        override fun draw(canvas: Canvas) = delegate.draw(canvas)

        override fun onBoundsChange(bounds: Rect) {
            delegate.bounds = bounds
        }

        override fun setAlpha(alpha: Int) {
            delegate.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            delegate.colorFilter = colorFilter
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = delegate.opacity

        override fun getIntrinsicWidth(): Int = delegate.intrinsicWidth

        override fun getIntrinsicHeight(): Int = delegate.intrinsicHeight

        override fun start() = animation.start()

        override fun stop() = animation.stop()

        override fun isRunning(): Boolean = animation.isRunning

        override fun invalidateDrawable(who: Drawable) {
            ChatAdapterUtils.requestInvalidate(view)
        }

        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
            view.postDelayed(what, (`when` - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }

        override fun unscheduleDrawable(who: Drawable, what: Runnable) {
            view.removeCallbacks(what)
        }
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        generation++
        if (!value) removeAllSpans(editText.editableText) else refresh()
    }

    fun setAnimationsFrozen(value: Boolean) {
        animationsFrozen = value
        if (value) {
            ChatAdapterUtils.stopSpanAnimations(editText.text)
        } else if (editText.isShown) {
            ChatAdapterUtils.startSpanAnimations(editText.text)
        }
    }

    fun attach() {
        editText.addTextChangedListener(textWatcher)
    }

    fun refresh() {
        cachedLookup = lookup()
        if (!enabled || !fragment.isAdded) return
        applySpans(editText.editableText)
    }

    fun detach() {
        generation++
        editText.removeTextChangedListener(textWatcher)
        // Stop decode loops and drop drawable references so a destroyed view is not
        // retained by in-flight spans or cached drawables.
        removeAllSpans(editText.editableText)
        drawableCache.clear()
    }

    private fun applySpans(editable: Editable) {
        if (!enabled || !fragment.isAdded) return
        val gen = ++generation
        removeAllSpans(editable)
        if (cachedLookup.isEmpty()) return
        val text = editable.toString()
        val length = text.length
        var index = 0
        while (index < length) {
            while (index < length && text[index].isWhitespace()) index++
            val start = index
            while (index < length && !text[index].isWhitespace()) index++
            if (index > start) {
                cachedLookup[text.substring(start, index)]?.let { emote ->
                    bindSpan(gen, editable, start, index, emote)
                }
            }
        }
    }

    private fun removeAllSpans(editable: Editable?) {
        if (editable.isNullOrEmpty()) return
        editable.getSpans(0, editable.length, ImageSpan::class.java).forEach { span ->
            (span.drawable as? Animatable)?.stop()
            editable.removeSpan(span)
        }
    }

    private fun bindSpan(gen: Long, editable: Editable, start: Int, end: Int, emote: Emote) {
        val name = emote.name ?: return
        val urls = EmoteImageLoader.pickerUrls(emote, emoteQuality)
        val primary = urls.firstOrNull() ?: return
        val cached = drawableCache[primary]
        if (cached != null) {
            // Cache holds the already-wrapped drawable, so the shared drawable's
            // invalidation callback is registered exactly once per URL.
            if (gen == generation) addSpan(editable, start, end, cached)
            return
        }
        val context = fragment.context ?: return
        enqueueLoad(context, gen, editable, start, end, name, primary, urls.getOrNull(1))
    }

    private fun enqueueLoad(
        context: Context,
        gen: Long,
        editable: Editable,
        start: Int,
        end: Int,
        name: String,
        url: String,
        fallbackUrl: String?,
    ) {
        val builder = ImageRequest.Builder(context)
            .data(url)
            .size(Size(Dimension.Undefined, Dimension(sizePx)))
            .crossfade(false)
            .httpHeaders(NetworkHeaders.Builder().apply { add("User-Agent", "Xtra/" + BuildConfig.VERSION_NAME) }.build())
            .target(
                onSuccess = { image ->
                    if (gen != generation) return@target
                    // Cache the wrapped drawable: one ThrottledInputDrawable per URL,
                    // so repeated tokens share it and its callback stays stable.
                    val drawable = wrapAnimated(image.asDrawable(fragment.resources))
                    drawableCache[url] = drawable
                    locateRange(editable, start, end, name)?.let { range ->
                        addSpan(editable, range.first, range.second, drawable)
                    }
                },
            )
        if (fallbackUrl != null) {
            builder.listener(
                onError = { _, _ ->
                    if (gen != generation) return@listener
                    enqueueLoad(context, gen, editable, start, end, name, fallbackUrl, null)
                },
            )
        }
        context.imageLoader.enqueue(builder.build())
    }

    /**
     * Re-locates the emote token in the current editable instead of trusting the
     * offsets captured when the load started: the text may have changed meanwhile.
     * The original position wins (stable for repeated tokens); otherwise the first
     * whole-word match in the text is used. Returns null when the token is gone.
     */
    private fun locateRange(editable: Editable, oldStart: Int, oldEnd: Int, name: String): Pair<Int, Int>? {
        val length = editable.length
        val stillWholeWord = oldStart >= 0 && oldEnd <= length && oldStart <= oldEnd &&
            (oldStart == 0 || editable[oldStart - 1].isWhitespace()) &&
            (oldEnd == length || editable[oldEnd].isWhitespace()) &&
            editable.regionMatches(oldStart, name, 0, name.length)
        if (stillWholeWord) {
            return oldStart to oldEnd
        }
        val text = editable.toString()
        var index = 0
        while (index < length) {
            while (index < length && text[index].isWhitespace()) index++
            val start = index
            while (index < length && !text[index].isWhitespace()) index++
            if (index > start && index - start == name.length && text.regionMatches(start, name, 0, index - start)) {
                return start to index
            }
        }
        return null
    }

    private fun addSpan(editable: Editable, start: Int, end: Int, drawable: Drawable) {
        // Two in-flight loads for the same repeated token can both land here before
        // the next full re-scan; never stack a second span over an already-spanned range.
        if (editable.getSpans(start, end, ImageSpan::class.java).isNotEmpty()) return
        val intrinsicWidth = drawable.intrinsicWidth
        val intrinsicHeight = drawable.intrinsicHeight
        val widthPx = if (intrinsicWidth > 0 && intrinsicHeight > 0) {
            ((sizePx.toFloat() * intrinsicWidth) / intrinsicHeight).toInt()
                .coerceIn((sizePx / 2).coerceAtLeast(1), sizePx * MAX_WIDE_ASPECT_RATIO)
        } else {
            sizePx
        }
        drawable.bounds = Rect(0, 0, widthPx, sizePx)
        editable.setSpan(CenteredImageSpan(drawable), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        (drawable as? Animatable)?.let { animation ->
            if (animationsFrozen || !editText.isShown) animation.stop() else animation.start()
        }
    }

    private fun wrapAnimated(drawable: Drawable): Drawable {
        return if (drawable is Animatable) {
            ThrottledInputDrawable(drawable, editText).apply { bounds = drawable.bounds }
        } else {
            drawable
        }
    }

    companion object {
        /** Emote image height relative to the input text size. */
        private const val EMOTE_SCALE = 1.25f
        private const val MAX_WIDE_ASPECT_RATIO = 4

        private const val DRAWABLE_CACHE_MAX = 48
    }
}
