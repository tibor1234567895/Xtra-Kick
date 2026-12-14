package com.xtrakick.app.ui.common

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import com.xtrakick.app.util.bundleOf
import androidx.core.view.isVisible
import com.xtrakick.app.R
import com.xtrakick.app.databinding.DialogStreamsSortBinding
import com.xtrakick.app.ui.game.streams.GameStreamsFragment
import com.xtrakick.app.ui.top.TopStreamsFragment
import com.xtrakick.app.util.AppConstants
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip

class StreamsSortDialog : BottomSheetDialogFragment(), SelectLanguagesDialog.OnSelectedLanguagesChanged, AddTagDialog.OnTagSelectedListener {

    interface OnFilter {
        fun onChange(sort: String, sortText: CharSequence, tags: Array<String>, languages: Array<String>, changed: Boolean, saveFilters: Boolean, saveSort: Boolean, saveDefault: Boolean)
        fun deleteSavedSort()
    }

    companion object {
        const val SORT_VIEWERS = "VIEWER_COUNT"
        const val SORT_VIEWERS_ASC = "VIEWER_COUNT_ASC"
        const val RECENT = "RECENT"

        private const val SORT = "sort"
        private const val TAGS = "tags"
        private const val LANGUAGES = "languages"
        private const val SAVED = "saved"

        fun newInstance(sort: String?, tags: Array<String>?, languages: Array<String>?, saved: Boolean = false): StreamsSortDialog {
            return StreamsSortDialog().apply {
                arguments = bundleOf(SORT to sort, TAGS to tags, LANGUAGES to languages, SAVED to saved)
            }
        }
    }

    private var _binding: DialogStreamsSortBinding? = null
    private val binding get() = _binding!!
    private lateinit var listener: OnFilter

    private var selectedLanguages: Array<String> = emptyArray()
    private var selectedTags = mutableListOf<String>()

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = parentFragment as OnFilter
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = DialogStreamsSortBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val behavior = BottomSheetBehavior.from(view.parent as View)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        with(binding) {
            val args = requireArguments()
            when (parentFragment) {
                is GameStreamsFragment -> {
                    saveSortLayout.isVisible = parentFragment?.arguments?.getString(AppConstants.GAME_ID).isNullOrBlank() == false
                }
                is TopStreamsFragment -> {
                    saveSortLayout.visibility = View.GONE
                }
            }
            val originalSortId = when (args.getString(SORT)) {
                SORT_VIEWERS -> R.id.viewers_high
                SORT_VIEWERS_ASC -> R.id.viewers_low
                RECENT -> R.id.recent
                else -> R.id.viewers_high
            }
            val originalTags = args.getStringArray(TAGS) ?: emptyArray()
            val originalLanguages = args.getStringArray(LANGUAGES) ?: emptyArray()
            if (!args.getBoolean(SAVED)) {
                deleteSavedSort.visibility = View.GONE
            }
            sort.check(originalSortId)
            selectedLanguages = originalLanguages
            selectedTags = originalTags.toMutableList()
            updateTagGroup()
            updateResetFiltersVisibility()
            selectTags.isVisible = true
            selectTags.setOnClickListener {
                AddTagDialog.newInstance().show(childFragmentManager, "addTag")
            }
            selectLanguages.setOnClickListener {
                SelectLanguagesDialog.newInstance(selectedLanguages).show(childFragmentManager, "closeOnPip")
            }
            resetFilters.setOnClickListener {
                selectedTags.clear()
                selectedLanguages = emptyArray()
                applyFilters(originalSortId, originalTags, originalLanguages, saveFilters = false, saveSort = false, saveDefault = false)
                dismiss()
            }
            saveFilters.setOnClickListener {
                applyFilters(originalSortId, originalTags, originalLanguages, saveFilters = true, saveSort = false, saveDefault = false)
                dismiss()
            }
            saveSort.setOnClickListener {
                applyFilters(originalSortId, originalTags, originalLanguages, saveFilters = false, saveSort = true, saveDefault = false)
                dismiss()
            }
            deleteSavedSort.setOnClickListener {
                listener.deleteSavedSort()
                deleteSavedSort.visibility = View.GONE
            }
            saveDefault.setOnClickListener {
                applyFilters(originalSortId, originalTags, originalLanguages, saveFilters = false, saveSort = false, saveDefault = true)
                dismiss()
            }
            apply.setOnClickListener {
                applyFilters(originalSortId, originalTags, originalLanguages, saveFilters = false, saveSort = false, saveDefault = false)
                dismiss()
            }
        }
    }

    private fun updateTagGroup() {
        with(binding) {
            tagGroup.removeAllViews()
            tagGroup.isVisible = selectedTags.isNotEmpty()
            selectedTags.forEach { tag ->
                val chip = Chip(requireContext()).apply {
                    text = tag
                    isCloseIconVisible = true
                    setOnCloseIconClickListener {
                        selectedTags.remove(tag)
                        updateTagGroup()
                    }
                }
                tagGroup.addView(chip)
            }
            updateResetFiltersVisibility()
        }
    }

    private fun updateResetFiltersVisibility() {
        val hasFilters = selectedTags.isNotEmpty() || selectedLanguages.isNotEmpty()
        binding.resetFilters.isVisible = hasFilters
        binding.saveFilters.isEnabled = hasFilters
    }

    override fun onTagSelected(tag: String) {
        val normalized = tag.trim()
        if (TagFilterHelper.cleanTag(normalized).isNotEmpty() && !TagFilterHelper.isTagActive(normalized, selectedTags)) {
            selectedTags.add(normalized)
            updateTagGroup()
        }
    }

    private fun applyFilters(originalSortId: Int, originalTags: Array<String>, originalLanguages: Array<String>, saveFilters: Boolean, saveSort: Boolean, saveDefault: Boolean) {
        with(binding) {
            val checkedSortId = sort.checkedRadioButtonId
            val tags = selectedTags.sorted().toTypedArray()
            val sortBtn = requireView().findViewById<RadioButton>(checkedSortId)
            listener.onChange(
                when (checkedSortId) {
                    R.id.viewers_high -> SORT_VIEWERS
                    R.id.viewers_low -> SORT_VIEWERS_ASC
                    R.id.recent -> RECENT
                    else -> SORT_VIEWERS
                },
                sortBtn.text,
                tags,
                selectedLanguages,
                checkedSortId != originalSortId || !tags.contentEquals(originalTags) || !selectedLanguages.contentEquals(originalLanguages),
                saveFilters,
                saveSort,
                saveDefault
            )
        }
    }

    override fun onChange(languages: Array<String>) {
        selectedLanguages = languages
        updateResetFiltersVisibility()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
