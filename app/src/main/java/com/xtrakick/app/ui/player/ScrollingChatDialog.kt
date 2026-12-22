package com.xtrakick.app.ui.player

import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.annotation.StringRes
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.xtrakick.app.R
import com.xtrakick.app.databinding.DialogScrollingChatBinding
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.util.prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ScrollingChatDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val prefs = requireContext().prefs()
        val binding = DialogScrollingChatBinding.inflate(layoutInflater)
        binding.bind(ScrollingChatSettings.read(prefs))
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.scrolling_chat)
            .setView(binding.root)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.scrolling_reset, null)
            .setPositiveButton(R.string.apply, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(Dialog.BUTTON_POSITIVE).setOnClickListener {
                val options = binding.options()
                try {
                    danmakuFilters(options.filters)
                } catch (_: com.google.re2j.PatternSyntaxException) {
                    binding.filterLayout.error = getString(R.string.scrolling_filter_error)
                    binding.filters.requestFocus()
                    return@setOnClickListener
                }
                options.save(prefs)
                dismiss()
            }
            dialog.getButton(Dialog.BUTTON_NEUTRAL).setOnClickListener {
                binding.populate(ScrollingChatSettings())
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val samples = listOf(
                    ChatMessage(userName = "Mia", message = getString(R.string.scrolling_hello), color = "#7FFFC2"),
                    ChatMessage(userName = "Sam", message = getString(R.string.scrolling_play), color = "#FFE266"),
                    ChatMessage(userName = "Kai", message = getString(R.string.scrolling_go), color = "#E8ACFF"),
                )
                var index = 0
                while (true) {
                    binding.preview.offer(samples[index])
                    index = (index + 1) % samples.size
                    delay(450L)
                }
            }
        }
        return dialog
    }

    private fun DialogScrollingChatBinding.options(forPreview: Boolean = false) = ScrollingChatSettings(
        enabled = forPreview || enabled.isChecked,
        showPanel = panel.isChecked,
        size = size.value.toInt(),
        speed = speed.value.toInt(),
        opacity = opacity.value.toInt(),
        density = density.value.toInt(),
        top = top.value.toInt(),
        bottom = bottom.value.toInt(),
        color = color.selectedItemPosition,
        font = font.selectedItemPosition,
        random = random.isChecked,
        names = names.isChecked,
        emotes = emotes.isChecked,
        interactive = interactive.isChecked,
        rowDensity = rows.value.toInt(),
        emoteSize = emoteSize.value.toInt(),
        weight = weight.value.toInt(),
        filters = if (forPreview) "" else filters.text?.toString().orEmpty(),
        outline = outline.isChecked,
    )

    private fun DialogScrollingChatBinding.populate(value: ScrollingChatSettings) {
        enabled.isChecked = value.enabled
        panel.isChecked = value.showPanel
        size.value = value.size.toFloat()
        speed.value = value.speed.toFloat()
        opacity.value = value.opacity.toFloat()
        density.value = value.density.toFloat()
        top.value = value.top.toFloat()
        bottom.value = value.bottom.toFloat()
        color.setSelection(value.color)
        font.setSelection(value.font)
        random.isChecked = value.random
        names.isChecked = value.names
        emotes.isChecked = value.emotes
        interactive.isChecked = value.interactive
        emoteSize.value = value.emoteSize.toFloat()
        weight.value = value.weight.toFloat()
        rows.value = value.rowDensity.toFloat()
        filters.setText(value.filters)
        filterLayout.error = null
        outline.isChecked = value.outline
        updatePreview()
    }

    private fun DialogScrollingChatBinding.updatePreview() {
        val value = options(forPreview = true)
        fun label(@StringRes title: Int, amount: Int, unit: String = "%") =
            getString(R.string.scrolling_value, getString(title), amount, unit)

        sizeLabel.text = label(R.string.text_size, value.size, "sp")
        speedLabel.text = label(R.string.scrolling_speed, value.speed)
        opacityLabel.text = label(R.string.scrolling_opacity, value.opacity)
        densityLabel.text = label(R.string.scrolling_density, value.density, "")
        topLabel.text = label(R.string.scrolling_top, value.top)
        bottomLabel.text = label(R.string.scrolling_bottom, value.bottom)
        rowsLabel.text = label(R.string.scrolling_rows, value.rowDensity)
        emoteSizeLabel.text = label(R.string.chat_emote_size, value.emoteSize)
        weightLabel.text = label(R.string.scrolling_weight, value.weight, "")
        emoteSize.isEnabled = value.emotes
        preview.configure(value)
    }

    private fun DialogScrollingChatBinding.bind(initial: ScrollingChatSettings) {
        fun Spinner.choices(vararg labels: Int) {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels.map { getString(it) })
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>) = Unit
                override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) = updatePreview()
            }
        }
        color.choices(R.string.scrolling_white, R.string.scrolling_sender, R.string.scrolling_yellow,
            R.string.scrolling_cyan, R.string.scrolling_green, R.string.scrolling_pink)
        font.choices(R.string.scrolling_sans, R.string.scrolling_serif, R.string.scrolling_mono)
        populate(initial)
        listOf(size, speed, opacity, density, top, bottom, rows, emoteSize, weight).forEach { control ->
            control.addOnChangeListener(Slider.OnChangeListener { slider, _, _ ->
                if (top.value + bottom.value > 90) {
                    if (slider === top) bottom.value = 90 - top.value else top.value = 90 - bottom.value
                }
                updatePreview()
            })
        }
        listOf(random, names, emotes, outline).forEach { control ->
            control.setOnCheckedChangeListener { _, _ -> updatePreview() }
        }
    }
}
