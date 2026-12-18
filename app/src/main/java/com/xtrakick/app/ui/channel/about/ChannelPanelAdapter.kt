package com.xtrakick.app.ui.channel.about

import android.content.ActivityNotFoundException
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentChannelPanelListItemBinding
import com.xtrakick.app.model.ui.ChannelPanel
import com.xtrakick.app.util.HeadingFixPlugin
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.noties.markwon.Markwon
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.linkify.LinkifyPlugin

class ChannelPanelAdapter(
    private val fragment: Fragment,
) : ListAdapter<ChannelPanel, ChannelPanelAdapter.ViewHolder>(
    object : DiffUtil.ItemCallback<ChannelPanel>() {
        override fun areItemsTheSame(oldItem: ChannelPanel, newItem: ChannelPanel): Boolean {
            return oldItem.title == newItem.title &&
                    oldItem.imageUrl == newItem.imageUrl &&
                    oldItem.description == newItem.description &&
                    oldItem.linkUrl == newItem.linkUrl
        }

        override fun areContentsTheSame(oldItem: ChannelPanel, newItem: ChannelPanel): Boolean {
            return true
        }
    }) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = FragmentChannelPanelListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private val markwon = Markwon.builder(fragment.requireContext())
        .usePlugin(SoftBreakAddsNewLinePlugin.create())
        .usePlugin(LinkifyPlugin.create())
        .usePlugin(HeadingFixPlugin())
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                builder.linkResolver { _, link -> openWebLink(link) }
            }
        })
        .build()

    private fun openWebLink(link: String?) {
        val url = link?.toHttpUrlOrNull() ?: return
        try {
            fragment.startActivity(Intent(Intent.ACTION_VIEW, url.toString().toUri()).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            })
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(fragment.requireContext(), R.string.no_browser_found, Toast.LENGTH_LONG).show()
        }
    }

    inner class ViewHolder(
        private val binding: FragmentChannelPanelListItemBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: ChannelPanel?) {
            with(binding) {
                if (item != null) {
                    val context = fragment.requireContext()
                    imageView.setOnClickListener(null)
                    title.setOnClickListener(null)
                    if (item.linkUrl != null) title.setOnClickListener { openWebLink(item.linkUrl) }
                    if (item.title != null) {
                        title.visibility = View.VISIBLE
                        title.text = item.title
                    } else {
                        title.visibility = View.GONE
                    }
                    context.imageLoader.enqueue(
                        ImageRequest.Builder(context).apply {
                            data(item.imageUrl)
                            crossfade(true)
                            target(imageView)
                        }.build()
                    )
                    if (item.imageUrl != null) {
                        imageLayout.visibility = View.VISIBLE
                        if (item.linkUrl != null) {
                            imageView.setOnClickListener { openWebLink(item.linkUrl) }
                        }
                    } else {
                        imageLayout.visibility = View.GONE
                    }
                    if (item.description != null) {
                        description.visibility = View.VISIBLE
                        try {
                            markwon.setMarkdown(description, item.description)
                        } catch (_: ClassCastException) {
                            description.text = item.description
                        }
                    } else {
                        description.visibility = View.GONE
                    }
                }
            }
        }
    }
}
