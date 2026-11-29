package com.xtrakick.app.ui.chat

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.target
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.xtrakick.app.R
import com.xtrakick.app.model.kick.KickChatIdentityBadge
import com.xtrakick.app.model.kick.KickChatIdentityState
import com.xtrakick.app.util.getAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Locale

class KickChatIdentityUiHelper(
    private val fragment: Fragment,
    private val viewModel: ChatViewModel,
    private val getChannelId: () -> String?,
    private val getChannelLogin: () -> String?,
) {
    private val context: Context get() = fragment.requireContext()
    private val lifecycleScope get() = fragment.viewLifecycleOwner.lifecycleScope
    private var activeDialog: Dialog? = null

    private fun Int.dp(): Int = (this * context.resources.displayMetrics.density).toInt()

    fun dismiss() {
        activeDialog?.dismiss()
        activeDialog = null
    }

    fun showChatIdentityDialog() {
        if (!fragment.isAdded || fragment.view == null) return
        dismiss()
        val targetChannelId = getChannelId()
        val targetChannelLogin = getChannelLogin()
        val metrics = context.resources.displayMetrics
        val isWideViewport = metrics.widthPixels > metrics.heightPixels
        val surfaceColor = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorSurfaceContainerLow,
            Color.parseColor("#18191D"),
        )
        val cardSurface = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            Color.parseColor("#23252B"),
        )
        val primaryColor = MaterialColors.getColor(
            context,
            androidx.appcompat.R.attr.colorPrimary,
            Color.parseColor("#53FC18"),
        )
        val onSurface = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOnSurface,
            Color.WHITE,
        )
        val onSurfaceVariant = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            Color.LTGRAY,
        )

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dp(), if (isWideViewport) 14.dp() else 12.dp(), 18.dp(), 16.dp())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = if (isWideViewport) {
                    val r = 20.dp().toFloat()
                    floatArrayOf(r, r, r, r, r, r, r, r)
                } else {
                    val r = 22.dp().toFloat()
                    floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                }
                setColor(surfaceColor)
            }
        }

        if (!isWideViewport) {
            root.addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 2.dp().toFloat()
                    setColor(ColorUtils.setAlphaComponent(onSurfaceVariant, 95))
                }
                layoutParams = LinearLayout.LayoutParams(36.dp(), 4.dp()).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = 12.dp()
                }
            })
        }

        root.addView(TextView(context).apply {
            text = context.getString(R.string.chat_identity_title)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(onSurface)
            setPadding(0, 0, 0, 12.dp())
        })

        val bodyContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val scrollView = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = if (isWideViewport) {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (metrics.heightPixels * 0.68f).toInt(),
                )
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            addView(bodyContainer)
        }
        root.addView(scrollView)

        val saveButton = MaterialButton(context).apply {
            text = context.getString(R.string.chat_identity_save)
            isVisible = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 12.dp()
            }
        }
        root.addView(saveButton)

        val dialog: Dialog = if (isWideViewport) {
            context.getAlertDialogBuilder()
                .setView(root)
                .show()
                .also { shown ->
                    val width = (metrics.widthPixels * 0.64f).toInt().coerceAtMost(560.dp())
                    shown.window?.setLayout(width, LinearLayout.LayoutParams.WRAP_CONTENT)
                }
        } else {
            BottomSheetDialog(context).apply {
                setContentView(root)
                setOnShowListener {
                    findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
                        sheet.setBackgroundColor(Color.TRANSPARENT)
                        BottomSheetBehavior.from(sheet).apply {
                            state = BottomSheetBehavior.STATE_EXPANDED
                            skipCollapsed = true
                        }
                    }
                }
                show()
            }
        }
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
            }
        }

        fun showLoading() {
            bodyContainer.removeAllViews()
            saveButton.isVisible = false
            bodyContainer.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, 24.dp(), 0, 24.dp())
                addView(ProgressBar(context).apply {
                    layoutParams = LinearLayout.LayoutParams(24.dp(), 24.dp()).apply {
                        marginEnd = 12.dp()
                    }
                })
                addView(TextView(context).apply {
                    text = context.getString(R.string.chat_identity_loading)
                    setTextColor(onSurfaceVariant)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                })
            })
        }

        fun renderEditor(state: KickChatIdentityState) {
            bodyContainer.removeAllViews()
            var selectedColor = state.color
            val selectedBadgeKeys = state.badges
                .filter { it.selected }
                .mapTo(LinkedHashSet()) { badgeKey(it) }

            val previewBadgesRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val previewUsername = TextView(context).apply {
                text = viewModel.getKickDisplayUsername()
                    ?: context.getString(R.string.chat_identity_default_username)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val previewSuffix = TextView(context).apply {
                text = context.getString(
                    R.string.chat_identity_preview_format,
                    context.getString(R.string.chat_identity_preview_sample),
                )
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            fun updatePreview() {
                previewUsername.setTextColor(parseColorSafe(selectedColor, primaryColor))
                previewBadgesRow.removeAllViews()
                state.badges.filter { badgeKey(it) in selectedBadgeKeys }.forEach { badge ->
                    val url = badge.imageUrl ?: return@forEach
                    val icon = ImageView(context).apply {
                        layoutParams = LinearLayout.LayoutParams(18.dp(), 18.dp()).apply {
                            marginEnd = 4.dp()
                        }
                        contentDescription = badge.label
                    }
                    loadBadgeIcon(icon, url)
                    previewBadgesRow.addView(icon)
                }
            }

            val previewCard = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12.dp().toFloat()
                    setColor(cardSurface)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = 16.dp()
                }
                addView(previewBadgesRow)
                addView(previewUsername)
                addView(previewSuffix)
            }
            bodyContainer.addView(previewCard)

            bodyContainer.addView(sectionHeader(context.getString(R.string.chat_identity_color_title), onSurface))

            val palette = buildList {
                addAll(KickChatIdentityState.COLORS)
                if (none { it.equals(selectedColor, ignoreCase = true) }) {
                    add(selectedColor)
                }
            }
            val swatchHolders = mutableListOf<Pair<String, View>>()
            val colorGrid = GridLayout(context).apply {
                columnCount = 8
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = 16.dp()
                }
            }

            fun updateSwatches() {
                swatchHolders.forEach { (hex, view) ->
                    val isSelected = hex.equals(selectedColor, ignoreCase = true)
                    val colorInt = parseColorSafe(hex, Color.WHITE)
                    view.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(colorInt)
                        setStroke(
                            if (isSelected) 3.dp() else 1.dp(),
                            if (isSelected) onSurface else ColorUtils.setAlphaComponent(onSurface, 50),
                        )
                    }
                    view.scaleX = if (isSelected) 1.12f else 1f
                    view.scaleY = if (isSelected) 1.12f else 1f
                }
            }

            palette.forEach { hex ->
                val wrapper = FrameLayout(context).apply {
                    val size = 34.dp()
                    layoutParams = GridLayout.LayoutParams().apply {
                        width = 0
                        height = size + 8.dp()
                        columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    }
                    contentDescription = hex
                    setOnClickListener {
                        selectedColor = hex
                        updateSwatches()
                        updatePreview()
                    }
                }
                val swatch = View(context).apply {
                    layoutParams = FrameLayout.LayoutParams(28.dp(), 28.dp(), Gravity.CENTER)
                }
                swatchHolders += hex to swatch
                wrapper.addView(swatch)
                colorGrid.addView(wrapper)
            }
            updateSwatches()
            bodyContainer.addView(colorGrid)

            bodyContainer.addView(sectionHeader(context.getString(R.string.chat_identity_badges_title), onSurface))
            bodyContainer.addView(TextView(context).apply {
                text = context.getString(
                    R.string.chat_identity_badges_limit_hint,
                    KickChatIdentityState.MAX_BADGES_PER_CATEGORY,
                )
                setTextColor(onSurfaceVariant)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setPadding(0, 0, 0, 8.dp())
            })

            if (state.badges.isEmpty()) {
                bodyContainer.addView(TextView(context).apply {
                    text = context.getString(R.string.chat_identity_no_badges)
                    setTextColor(onSurfaceVariant)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                    setPadding(0, 4.dp(), 0, 8.dp())
                })
            } else {
                val globalBadges = state.badges.filter { it.isGlobal }
                val channelBadges = state.badges.filter { !it.isGlobal }

                fun addBadgeGroup(titleRes: Int, items: List<KickChatIdentityBadge>) {
                    if (items.isEmpty()) return
                    bodyContainer.addView(TextView(context).apply {
                        text = context.getString(titleRes)
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(onSurfaceVariant)
                        setPadding(0, 6.dp(), 0, 6.dp())
                    })
                    items.forEach { badge ->
                        val key = badgeKey(badge)
                        val row = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                bottomMargin = 6.dp()
                            }
                        }
                        val statusView = TextView(context).apply {
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                            setTypeface(typeface, Typeface.BOLD)
                        }

                        fun styleRow() {
                            val isSelected = key in selectedBadgeKeys
                            row.background = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = 10.dp().toFloat()
                                setColor(
                                    if (isSelected) {
                                        ColorUtils.setAlphaComponent(primaryColor, 36)
                                    } else {
                                        cardSurface
                                    },
                                )
                                if (isSelected) {
                                    setStroke(1.dp(), primaryColor)
                                }
                            }
                            statusView.text = when {
                                badge.isLocked -> context.getString(R.string.chat_identity_badge_locked)
                                isSelected -> context.getString(R.string.chat_identity_badge_active)
                                else -> ""
                            }
                            statusView.setTextColor(if (badge.isLocked) onSurfaceVariant else primaryColor)
                        }

                        if (!badge.imageUrl.isNullOrBlank()) {
                            val icon = ImageView(context).apply {
                                layoutParams = LinearLayout.LayoutParams(22.dp(), 22.dp()).apply {
                                    marginEnd = 10.dp()
                                }
                                contentDescription = badge.label
                            }
                            loadBadgeIcon(icon, badge.imageUrl)
                            row.addView(icon)
                        }

                        row.addView(TextView(context).apply {
                            text = badge.label
                            setTextColor(onSurface)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        row.addView(statusView)
                        styleRow()

                        if (!badge.isLocked) {
                            row.setOnClickListener {
                                if (key in selectedBadgeKeys) {
                                    selectedBadgeKeys.remove(key)
                                } else {
                                    val categoryCount = state.badges.count {
                                        it.isGlobal == badge.isGlobal && badgeKey(it) in selectedBadgeKeys
                                    }
                                    if (categoryCount >= KickChatIdentityState.MAX_BADGES_PER_CATEGORY) {
                                        Toast.makeText(
                                            context,
                                            context.getString(
                                                R.string.chat_identity_badges_limit_reached,
                                                KickChatIdentityState.MAX_BADGES_PER_CATEGORY,
                                            ),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        return@setOnClickListener
                                    }
                                    selectedBadgeKeys.add(key)
                                }
                                styleRow()
                                updatePreview()
                            }
                        }
                        bodyContainer.addView(row)
                    }
                }

                addBadgeGroup(R.string.chat_identity_global_badges, globalBadges)
                addBadgeGroup(R.string.chat_identity_channel_badges, channelBadges)
            }

            updatePreview()

            saveButton.isVisible = true
            saveButton.isEnabled = true
            saveButton.text = context.getString(R.string.chat_identity_save)
            saveButton.setOnClickListener {
                saveButton.isEnabled = false
                saveButton.text = context.getString(R.string.chat_identity_saving)
                val selectedBadges = state.badges.filter { badgeKey(it) in selectedBadgeKeys }
                val badgesV1 = selectedBadges.filter { !it.isV2 }.map { it.key }
                val badgesV2 = selectedBadges.filter { it.isV2 }.map { it.key }
                lifecycleScope.launch {
                    runCatching {
                        viewModel.saveKickChatIdentity(
                            resolvedChannelId = state.channelId,
                            resolvedUserId = state.userId,
                            badgesV1 = badgesV1,
                            badgesV2 = badgesV2,
                            color = selectedColor,
                        )
                    }.onSuccess {
                        if (!fragment.isAdded || !dialog.isShowing) return@onSuccess
                        Toast.makeText(context, context.getString(R.string.chat_identity_saved), Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    }.onFailure {
                        if (!fragment.isAdded || !dialog.isShowing) return@onFailure
                        saveButton.isEnabled = true
                        saveButton.text = context.getString(R.string.chat_identity_save)
                        Toast.makeText(context, context.getString(R.string.chat_identity_save_failed), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        fun loadIdentity() {
            showLoading()
            lifecycleScope.launch {
                runCatching {
                    viewModel.loadKickChatIdentity(targetChannelId, targetChannelLogin)
                }.onSuccess { state ->
                    if (!fragment.isAdded || !dialog.isShowing) return@onSuccess
                    renderEditor(state)
                }.onFailure {
                    if (!fragment.isAdded || !dialog.isShowing) return@onFailure
                    bodyContainer.removeAllViews()
                    bodyContainer.addView(TextView(context).apply {
                        text = context.getString(R.string.chat_identity_load_failed)
                        setTextColor(onSurfaceVariant)
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                        setPadding(0, 12.dp(), 0, 12.dp())
                    })
                    bodyContainer.addView(MaterialButton(
                        context,
                        null,
                        com.google.android.material.R.attr.materialButtonTonalStyle,
                    ).apply {
                        text = context.getString(R.string.retry)
                        setOnClickListener { loadIdentity() }
                    })
                }
            }
        }

        loadIdentity()
    }

    private fun sectionHeader(title: String, color: Int): TextView {
        return TextView(context).apply {
            text = title
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color)
            setPadding(0, 0, 0, 8.dp())
        }
    }

    private fun loadBadgeIcon(icon: ImageView, url: String) {
        context.imageLoader.enqueue(
            ImageRequest.Builder(context)
                .data(url)
                .target(icon)
                .build()
        )
    }

    private fun badgeKey(badge: KickChatIdentityBadge): String {
        return "${if (badge.isV2) "v2" else "v1"}:${badge.key.lowercase(Locale.ROOT)}"
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int {
        return runCatching { Color.parseColor(hex) }.getOrDefault(fallback)
    }
}
