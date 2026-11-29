package com.xtrakick.app.ui.chat

import android.graphics.drawable.Animatable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.databinding.ItemQuickEmoteBinding
import com.xtrakick.app.model.chat.Emote

class QuickEmotesAdapter(
    private val fragment: Fragment,
    private val onEmoteClick: (Emote) -> Unit,
    private val onEmoteLongClick: ((View, Emote) -> Unit)? = null,
    emoteQuality: String,
    emoteSizeDp: Int = DEFAULT_EMOTE_SIZE_DP,
) : ListAdapter<Emote, QuickEmotesAdapter.ViewHolder>(DIFF) {

    var emoteQuality: String = emoteQuality
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    var emoteSizeDp: Int = emoteSizeDp.coerceIn(MIN_EMOTE_SIZE_DP, MAX_EMOTE_SIZE_DP)
        set(value) {
            val clamped = value.coerceIn(MIN_EMOTE_SIZE_DP, MAX_EMOTE_SIZE_DP)
            if (field == clamped) return
            field = clamped
            notifyDataSetChanged()
        }

    var pinnedEmoteNames: Set<String> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    companion object {
        const val MIN_EMOTE_SIZE_DP = 24
        const val MAX_EMOTE_SIZE_DP = 56
        const val DEFAULT_EMOTE_SIZE_DP = 34
        private const val MAX_WIDE_ASPECT_RATIO = 4

        private val DIFF = object : DiffUtil.ItemCallback<Emote>() {
            override fun areItemsTheSame(oldItem: Emote, newItem: Emote): Boolean = oldItem.name == newItem.name
            override fun areContentsTheSame(oldItem: Emote, newItem: Emote): Boolean = oldItem == newItem
        }
    }

    class ViewHolder(binding: ItemQuickEmoteBinding) : RecyclerView.ViewHolder(binding.root) {
        val container = binding.root
        val imageView = binding.emoteImage
        val pinIndicator = binding.pinIndicator
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        return ViewHolder(ItemQuickEmoteBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val emote = getItem(position)
        val sizePx = (emoteSizeDp * holder.container.resources.displayMetrics.density).toInt()
        val lp = holder.container.layoutParams
        if (lp != null && (lp.width != ViewGroup.LayoutParams.WRAP_CONTENT || lp.height != sizePx)) {
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
            lp.height = sizePx
            holder.container.layoutParams = lp
        }
        holder.imageView.minimumWidth = sizePx
        holder.imageView.maxWidth = sizePx * MAX_WIDE_ASPECT_RATIO
        holder.imageView.maxHeight = sizePx
        holder.imageView.contentDescription = emote.name
        holder.pinIndicator.visibility =
            if (emote.name != null && emote.name in pinnedEmoteNames) View.VISIBLE else View.GONE
        EmoteImageLoader.bind(
            imageView = holder.imageView,
            fragment = fragment,
            item = emote,
            emoteQuality = emoteQuality,
            clickListener = onEmoteClick,
        )
        val longClick = onEmoteLongClick
        holder.imageView.setOnLongClickListener(
            if (longClick != null) {
                View.OnLongClickListener {
                    longClick(holder.container, emote)
                    true
                }
            } else {
                null
            }
        )
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        (holder.imageView.drawable as? Animatable)?.start()
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        super.onViewDetachedFromWindow(holder)
        (holder.imageView.drawable as? Animatable)?.stop()
    }

    override fun onViewRecycled(holder: ViewHolder) {
        (holder.imageView.drawable as? Animatable)?.stop()
        super.onViewRecycled(holder)
    }
}
