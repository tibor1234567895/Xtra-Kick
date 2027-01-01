package com.xtrakick.app.ui.common

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.constraintlayout.helper.widget.Flow
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.widget.TextViewCompat
import androidx.core.content.ContextCompat
import com.xtrakick.app.R
import com.xtrakick.app.model.ui.Tag
import com.google.android.material.color.MaterialColors
import java.util.Locale

interface ActiveTagsAdapter {
    var activeTags: Set<String>
}

object TagFilterHelper {

    private val SEPARATOR_REGEX = Regex("[\\s_\\-]+")

    internal fun cleanTag(str: String): String =
        str.trim().lowercase(Locale.ROOT).replace(SEPARATOR_REGEX, "")

    fun isTagActive(tag: String?, activeTags: Collection<String>?): Boolean {
        if (tag.isNullOrBlank() || activeTags.isNullOrEmpty()) return false
        val clean = cleanTag(tag)
        if (clean.isEmpty()) return false
        return activeTags.any { cleanTag(it) == clean }
    }

    private class TagPoolHolder(
        val flow: Flow,
        val chips: MutableList<TextView> = mutableListOf(),
        val chipStyles: MutableList<Int> = mutableListOf(),
        var lastVisibleCount: Int = -1,
        var lastTags: List<Any?>? = null,
        var lastEventTitle: String? = null,
        var lastActiveTags: Set<String>? = null,
        var lastClickListener: Any? = null,
    ) {
        fun matches(tags: List<*>, activeTags: Set<String>, listener: Any): Boolean =
            lastClickListener === listener && lastTags == tags && lastActiveTags == activeTags
    }

    private fun resolveBodyMediumResId(context: android.content.Context): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(com.google.android.material.R.attr.textAppearanceBodyMedium, tv, true)) {
            tv.resourceId
        } else {
            0
        }
    }

    private fun getOrCreateTagPool(tagsLayout: ConstraintLayout): TagPoolHolder {
        (tagsLayout.tag as? TagPoolHolder)?.let { return it }
        tagsLayout.removeAllViews()
        val flow = Flow(tagsLayout.context).apply {
            layoutParams = ConstraintLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topToTop = tagsLayout.id
                bottomToBottom = tagsLayout.id
                startToStart = tagsLayout.id
                endToEnd = tagsLayout.id
            }
            setWrapMode(Flow.WRAP_CHAIN)
        }
        tagsLayout.addView(flow)
        return TagPoolHolder(flow).also { tagsLayout.tag = it }
    }

    private fun ensureChipPool(tagsLayout: ConstraintLayout, holder: TagPoolHolder, count: Int) {
        val context = tagsLayout.context
        while (holder.chips.size < count) {
            val chip = TextView(context).apply { id = View.generateViewId() }
            holder.chips.add(chip)
            holder.chipStyles.add(-1)
            tagsLayout.addView(chip)
        }
    }

    private fun finalizeChipPool(holder: TagPoolHolder, count: Int) {
        for (i in count until holder.chips.size) {
            holder.chips[i].visibility = View.GONE
        }
        if (holder.lastVisibleCount != count) {
            holder.flow.referencedIds = IntArray(count) { holder.chips[it].id }
            holder.lastVisibleCount = count
        }
    }

    fun bindTags(
        tagsLayout: ConstraintLayout,
        tags: List<String>?,
        activeTags: Set<String>,
        eventTitle: String? = null,
        selectTag: (String) -> Unit,
    ) {
        if (tags.isNullOrEmpty()) {
            tagsLayout.visibility = View.GONE
            return
        }
        tagsLayout.visibility = View.VISIBLE
        val holder = getOrCreateTagPool(tagsLayout)
        if (holder.matches(tags, activeTags, selectTag) && holder.lastEventTitle == eventTitle) return

        val bodyResId = resolveBodyMediumResId(tagsLayout.context)
        val count = tags.size
        ensureChipPool(tagsLayout, holder, count)
        for (i in 0 until count) {
            val tag = tags[i]
            val chip = holder.chips[i]
            chip.visibility = View.VISIBLE
            if (chip.text != tag) chip.text = tag
            val isHighlighted = isTagActive(tag, activeTags)
            val isEvent = tag == eventTitle
            val styleKey = (if (isHighlighted) 2 else 0) or (if (isEvent) 1 else 0)
            if (holder.chipStyles[i] != styleKey || isEvent) {
                applyTagStyleInternal(chip, tag, isHighlighted, isEvent, bodyResId)
                holder.chipStyles[i] = styleKey
            }
            chip.setOnClickListener { selectTag(tag) }
        }
        finalizeChipPool(holder, count)
        holder.lastTags = tags
        holder.lastEventTitle = eventTitle
        holder.lastActiveTags = activeTags
        holder.lastClickListener = selectTag
    }

    fun bindGameTags(
        tagsLayout: ConstraintLayout,
        tags: List<Tag>?,
        activeTags: Set<String>,
        selectTag: (Tag) -> Unit,
    ) {
        if (tags.isNullOrEmpty()) {
            tagsLayout.visibility = View.GONE
            return
        }
        tagsLayout.visibility = View.VISIBLE
        val holder = getOrCreateTagPool(tagsLayout)
        if (holder.matches(tags, activeTags, selectTag)) return

        val bodyResId = resolveBodyMediumResId(tagsLayout.context)
        val count = tags.size
        ensureChipPool(tagsLayout, holder, count)
        for (i in 0 until count) {
            val tag = tags[i]
            val chip = holder.chips[i]
            chip.visibility = View.VISIBLE
            if (chip.text != tag.name) chip.text = tag.name
            val tagName = tag.name ?: tag.id.orEmpty()
            val isHighlighted = isTagActive(tagName, activeTags)
            val styleKey = if (isHighlighted) 2 else 0
            if (holder.chipStyles[i] != styleKey) {
                applyTagStyleInternal(chip, tagName, isHighlighted, isEvent = false, bodyResId = bodyResId)
                holder.chipStyles[i] = styleKey
            }
            if (tag.id != null) {
                chip.setOnClickListener { selectTag(tag) }
            } else {
                chip.setOnClickListener(null)
                chip.isClickable = false
            }
        }
        finalizeChipPool(holder, count)
        holder.lastTags = tags
        holder.lastActiveTags = activeTags
        holder.lastClickListener = selectTag
    }

    fun applyTagStyle(text: TextView, tag: String, activeTags: Collection<String>?, isEvent: Boolean = false) {
        val isHighlighted = isTagActive(tag, activeTags)
        applyTagStyleInternal(text, tag, isHighlighted, isEvent, resolveBodyMediumResId(text.context))
    }

    private fun applyTagStyleInternal(
        text: TextView,
        tag: String,
        isHighlighted: Boolean,
        isEvent: Boolean,
        bodyResId: Int,
    ) {
        val context = text.context
        val density = context.resources.displayMetrics.density
        text.setCompoundDrawablesRelative(null, null, null, null)
        text.contentDescription = if (isEvent) context.getString(R.string.stream_event_tag, tag) else null
        if (isHighlighted) {
            val hPad = (8 * density).toInt()
            val vPad = (2 * density).toInt()
            val cornerRadius = 12 * density
            val primaryColor = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
            val onPrimaryColor = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setCornerRadius(cornerRadius)
                setColor(primaryColor)
            }
            text.background = bg
            text.setPadding(hPad, vPad, hPad, vPad)
            text.setTextColor(onPrimaryColor)
            text.setTypeface(text.typeface, Typeface.BOLD)
        } else {
            text.background = null
            val padding = (5 * density).toInt()
            text.setPadding(padding, 0, padding, 0)
            if (bodyResId != 0) {
                TextViewCompat.setTextAppearance(text, bodyResId)
            }
            text.setTypeface(null, Typeface.NORMAL)
            if (isEvent) {
                val surface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurface, Color.BLACK)
                text.setTextColor(ContextCompat.getColor(context, if (MaterialColors.isColorLight(surface)) {
                    R.color.eventTagForegroundLight
                } else {
                    R.color.eventTagForegroundDark
                }))
            }
        }
    }

    fun toggleTag(currentTags: Collection<String>, tagToToggle: String): Array<String> {
        val normalized = tagToToggle.trim()
        val key = cleanTag(normalized)
        if (key.isEmpty()) return currentTags.distinct().sorted().toTypedArray()
        val remaining = currentTags.filterNot { cleanTag(it) == key }
        val newTags = if (remaining.size == currentTags.size) currentTags + normalized else remaining
        return newTags.distinct().sorted().toTypedArray()
    }

    fun formatFiltersText(
        resources: android.content.res.Resources,
        tags: Collection<String>,
        languages: Collection<String>,
    ): String? {
        if (tags.isEmpty() && languages.isEmpty()) return null
        return buildString {
            if (tags.isNotEmpty()) {
                append(
                    resources.getQuantityString(
                        R.plurals.tags,
                        tags.size,
                        tags.joinToString()
                    )
                )
            }
            if (languages.isNotEmpty()) {
                if (isNotEmpty()) {
                    append(". ")
                }
                append(
                    resources.getQuantityString(
                        R.plurals.languages,
                        languages.size,
                        languages.joinToString()
                    )
                )
            }
        }
    }
}
