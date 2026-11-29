package com.xtrakick.app.ui.chat

import android.graphics.drawable.Animatable
import android.view.LayoutInflater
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
    emoteQuality: String,
) : ListAdapter<Emote, QuickEmotesAdapter.ViewHolder>(DIFF) {

    var emoteQuality: String = emoteQuality
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Emote>() {
            override fun areItemsTheSame(oldItem: Emote, newItem: Emote): Boolean = oldItem.name == newItem.name
            override fun areContentsTheSame(oldItem: Emote, newItem: Emote): Boolean = oldItem == newItem
        }
    }

    class ViewHolder(binding: ItemQuickEmoteBinding) : RecyclerView.ViewHolder(binding.root) {
        val imageView = binding.root
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        return ViewHolder(ItemQuickEmoteBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val emote = getItem(position)
        holder.imageView.contentDescription = emote.name
        EmoteImageLoader.bind(
            imageView = holder.imageView,
            fragment = fragment,
            item = emote,
            emoteQuality = emoteQuality,
            clickListener = onEmoteClick,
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
