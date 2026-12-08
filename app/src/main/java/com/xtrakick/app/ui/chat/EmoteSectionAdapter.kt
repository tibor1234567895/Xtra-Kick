package com.xtrakick.app.ui.chat

import android.graphics.drawable.Animatable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.databinding.FragmentEmotesListItemBinding
import com.xtrakick.app.databinding.ItemEmoteSectionBinding
import com.xtrakick.app.model.chat.Emote

class EmoteSectionAdapter(
    private val fragment: Fragment,
    private val onToggle: (EmotePickerSection) -> Unit,
    private val onEmoteClick: (Emote) -> Unit,
    private val onEmoteLongClick: ((View, Emote) -> Unit)? = null,
    private val onClearRecent: (() -> Unit)? = null,
    private val emoteQuality: String,
) : ListAdapter<EmotePickerListItem, RecyclerView.ViewHolder>(
    object : DiffUtil.ItemCallback<EmotePickerListItem>() {
        override fun areItemsTheSame(oldItem: EmotePickerListItem, newItem: EmotePickerListItem): Boolean {
            return when {
                oldItem is EmotePickerListItem.SectionHeader && newItem is EmotePickerListItem.SectionHeader ->
                    oldItem.section.key == newItem.section.key
                oldItem is EmotePickerListItem.EmoteEntry && newItem is EmotePickerListItem.EmoteEntry ->
                    oldItem.sectionKey == newItem.sectionKey && oldItem.emote.name == newItem.emote.name
                else -> false
            }
        }

        override fun areContentsTheSame(oldItem: EmotePickerListItem, newItem: EmotePickerListItem): Boolean {
            return oldItem == newItem
        }
    }
) {
    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_EMOTE = 1
    }

    private val sharedRecycledViewPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(VIEW_TYPE_EMOTE, 48)
        setMaxRecycledViews(VIEW_TYPE_HEADER, 16)
    }

    init {
        setHasStableIds(true)
    }

    fun submitSections(sections: List<EmotePickerSection>) {
        submitList(
            buildList {
                sections.forEach { section ->
                    add(EmotePickerListItem.SectionHeader(section))
                    if (section.expanded) {
                        section.emotes.forEachIndexed { index, emote ->
                            add(EmotePickerListItem.EmoteEntry(section.key, emote, index))
                        }
                    }
                }
            }
        )
    }

    fun getSpanSize(position: Int, spanCount: Int): Int {
        return when (checkNotNull(getItem(position))) {
            is EmotePickerListItem.SectionHeader -> spanCount
            is EmotePickerListItem.EmoteEntry -> 1
        }
    }

    override fun getItemId(position: Int): Long {
        return when (val item = checkNotNull(getItem(position))) {
            is EmotePickerListItem.SectionHeader -> item.section.key.hashCode().toLong()
            is EmotePickerListItem.EmoteEntry -> (31L * item.sectionKey.hashCode()) + (item.emote.name?.hashCode()?.toLong() ?: item.indexInSection.toLong())
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when (checkNotNull(getItem(position))) {
            is EmotePickerListItem.SectionHeader -> VIEW_TYPE_HEADER
            is EmotePickerListItem.EmoteEntry -> VIEW_TYPE_EMOTE
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerView.setRecycledViewPool(sharedRecycledViewPool)
    }

    var pinnedEmoteNames: Set<String> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            VIEW_TYPE_HEADER -> SectionHeaderViewHolder(
                ItemEmoteSectionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
            else -> EmoteViewHolder(
                FragmentEmotesListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position) ?: return) {
            is EmotePickerListItem.SectionHeader -> (holder as SectionHeaderViewHolder).bind(item.section)
            is EmotePickerListItem.EmoteEntry -> (holder as EmoteViewHolder).bind(item)
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is EmoteViewHolder && holder.itemView.isShown) {
            (holder.imageView.drawable as? Animatable)?.start()
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        super.onViewDetachedFromWindow(holder)
        if (holder is EmoteViewHolder) {
            (holder.imageView.drawable as? Animatable)?.stop()
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is EmoteViewHolder) {
            EmoteImageLoader.clear(holder.imageView)
        }
        super.onViewRecycled(holder)
    }

    inner class SectionHeaderViewHolder(
        private val binding: ItemEmoteSectionBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: EmotePickerSection) {
            binding.sectionTitle.text = item.title
            binding.sectionChevron.rotation = if (item.expanded) 180f else 0f
            binding.sectionHeader.setOnClickListener { onToggle(item) }
            val clearAction = onClearRecent
            if (item.showClearAction && clearAction != null) {
                binding.sectionAction.visibility = View.VISIBLE
                binding.sectionAction.setOnClickListener { clearAction() }
            } else {
                binding.sectionAction.visibility = View.GONE
                binding.sectionAction.setOnClickListener(null)
            }
        }
    }

    inner class EmoteViewHolder(
        private val binding: FragmentEmotesListItemBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        val imageView = binding.emoteImage

        fun bind(entry: EmotePickerListItem.EmoteEntry) {
            val item = entry.emote
            binding.emoteImage.contentDescription = item.name
            val showPin = entry.sectionKey == "recent" &&
                item.name != null &&
                item.name in pinnedEmoteNames
            binding.pinIndicator.visibility = if (showPin) View.VISIBLE else View.GONE
            EmoteImageLoader.bind(
                imageView = binding.emoteImage,
                fragment = fragment,
                item = item,
                emoteQuality = emoteQuality,
                clickListener = onEmoteClick,
            )
            val longClick = onEmoteLongClick
            binding.emoteImage.setOnLongClickListener(
                if (longClick != null) {
                    View.OnLongClickListener {
                        longClick(binding.root, item)
                        true
                    }
                } else {
                    null
                }
            )
        }
    }
}
