package com.xtrakick.app.ui.saved.filters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentFiltersListItemBinding
import com.xtrakick.app.model.ui.SavedFilter
import com.xtrakick.app.ui.game.GameMediaFragmentDirections
import com.xtrakick.app.ui.game.GamePagerFragmentDirections
import com.xtrakick.app.ui.top.TopStreamsFragmentDirections
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.prefs

class FiltersAdapter(
    private val fragment: Fragment,
    private val deleteFilter: (SavedFilter) -> Unit,
) : PagingDataAdapter<SavedFilter, FiltersAdapter.PagingViewHolder>(
    object : DiffUtil.ItemCallback<SavedFilter>() {
        override fun areItemsTheSame(oldItem: SavedFilter, newItem: SavedFilter): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: SavedFilter, newItem: SavedFilter): Boolean =
            oldItem.gameId == newItem.gameId &&
                    oldItem.gameSlug == newItem.gameSlug &&
                    oldItem.gameName == newItem.gameName &&
                    oldItem.tags == newItem.tags &&
                    oldItem.languages == newItem.languages
    }) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PagingViewHolder {
        val binding = FragmentFiltersListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PagingViewHolder(binding, fragment)
    }

    override fun onBindViewHolder(holder: PagingViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class PagingViewHolder(
        private val binding: FragmentFiltersListItemBinding,
        private val fragment: Fragment,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: SavedFilter?) {
            with(binding) {
                if (item != null) {
                    val context = fragment.requireContext()
                    val tagsList = item.tags?.takeIf { it.isNotBlank() }?.split(',').orEmpty()
                    val languagesList = item.languages?.takeIf { it.isNotBlank() }?.split(',').orEmpty()
                    root.setOnClickListener {
                        if (item.gameId != null || item.gameSlug != null || item.gameName != null) {
                            val resolvedSlug = KickApiHelper.resolveEffectiveCategorySlug(item.gameSlug, item.gameName)
                            val resolvedId = KickApiHelper.sanitizeGameId(item.gameId, resolvedSlug)
                            fragment.findNavController().navigate(
                                if (context.prefs().getBoolean(AppConstants.UI_GAMEPAGER, true)) {
                                    GamePagerFragmentDirections.actionGlobalGamePagerFragment(
                                        gameId = resolvedId,
                                        gameSlug = resolvedSlug,
                                        gameName = item.gameName,
                                        tags = tagsList.toTypedArray(),
                                        languages = languagesList.toTypedArray()
                                    )
                                } else {
                                    GameMediaFragmentDirections.actionGlobalGameMediaFragment(
                                        gameId = resolvedId,
                                        gameSlug = resolvedSlug,
                                        gameName = item.gameName,
                                        tags = tagsList.toTypedArray(),
                                        languages = languagesList.toTypedArray()
                                    )
                                }
                            )
                        } else {
                            fragment.findNavController().navigate(
                                TopStreamsFragmentDirections.actionGlobalTopFragment(
                                    tags = tagsList.toTypedArray(),
                                    languages = languagesList.toTypedArray()
                                )
                            )
                        }
                    }
                    root.setOnLongClickListener { deleteFilter(item); true }
                    val effectiveGameName = item.gameName ?: item.gameSlug
                    if (effectiveGameName != null) {
                        gameName.visibility = View.VISIBLE
                        gameName.text = effectiveGameName
                    } else {
                        gameName.visibility = View.GONE
                    }
                    if (tagsList.isNotEmpty()) {
                        tags.visibility = View.VISIBLE
                        tags.text = context.resources.getQuantityString(R.plurals.tags, tagsList.size, tagsList.joinToString())
                    } else {
                        tags.visibility = View.GONE
                    }
                    if (languagesList.isNotEmpty()) {
                        languages.visibility = View.VISIBLE
                        languages.text = context.resources.getQuantityString(R.plurals.languages, languagesList.size, languagesList.joinToString())
                    } else {
                        languages.visibility = View.GONE
                    }
                    options.setOnClickListener { it ->
                        PopupMenu(context, it).apply {
                            inflate(R.menu.bookmark_item)
                            setOnMenuItemClickListener {
                                when (it.itemId) {
                                    R.id.delete -> deleteFilter(item)
                                    else -> menu.close()
                                }
                                true
                            }
                            show()
                        }
                    }
                }
            }
        }
    }
}