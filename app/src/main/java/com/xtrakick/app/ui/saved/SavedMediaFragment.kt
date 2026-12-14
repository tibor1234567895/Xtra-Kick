package com.xtrakick.app.ui.saved

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupWithNavController
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentMediaBinding
import com.xtrakick.app.ui.common.FragmentHost
import com.xtrakick.app.ui.common.Scrollable
import com.xtrakick.app.ui.login.LoginActivity
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.ui.saved.bookmarks.BookmarksFragment
import com.xtrakick.app.ui.saved.downloads.DownloadsFragment
import com.xtrakick.app.ui.saved.filters.FiltersFragment
import com.xtrakick.app.ui.search.SearchPagerFragmentDirections
import com.xtrakick.app.ui.settings.SettingsViewModel
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.getAlertDialogBuilder
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.xtrakick.app.ui.common.bindPage
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class SavedMediaFragment : Fragment(), Scrollable, FragmentHost {
    private companion object {
        const val TAB_TAG_PREFIX = "saved_tab:"
    }


    private var _binding: FragmentMediaBinding? = null
    private val binding get() = _binding!!
    private var childLifecycleCallbacks: FragmentManager.FragmentLifecycleCallbacks? = null
    private val viewModel: SavedPagerViewModel by viewModels()
    private val settingsViewModel: SettingsViewModel by activityViewModels()
    private val leftoverUi by lazy { LeftoverFilesUi(this, settingsViewModel) }
    private var folderResultLauncher: ActivityResultLauncher<Intent>? = null
    private var fileResultLauncher: ActivityResultLauncher<Intent>? = null

    private var previousItem = -1

    override val currentFragment: Fragment?
        get() = childFragmentManager.fragments.firstOrNull {
            it.tag?.startsWith(TAB_TAG_PREFIX) == true && it.isVisible
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previousItem = savedInstanceState?.getInt("previousItem", -1) ?: -1
        folderResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                result.data?.data?.let {
                    requireContext().contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    viewModel.saveFolders(it.toString())
                }
            }
        }
        fileResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                val list = mutableListOf<String>()
                result.data?.clipData?.let { clipData ->
                    for (i in 0 until clipData.itemCount) {
                        val item = clipData.getItemAt(i)
                        item.uri?.let {
                            requireContext().contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                            list.add(it.toString())
                        }
                    }
                } ?: result.data?.data?.let {
                    requireContext().contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    list.add(it.toString())
                }
                viewModel.saveVideos(list)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMediaBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        with(binding) {
            val activity = requireActivity() as MainActivity
            val isLoggedIn = com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(requireContext())
            val navController = findNavController()
            val appBarConfiguration = AppBarConfiguration(setOf(R.id.rootGamesFragment, R.id.rootTopFragment, R.id.followPagerFragment, R.id.followMediaFragment, R.id.savedPagerFragment, R.id.savedMediaFragment))
            toolbar.setupWithNavController(navController, appBarConfiguration)
            toolbar.menu.findItem(R.id.login).title = if (isLoggedIn) getString(R.string.log_out) else getString(R.string.log_in)
            toolbar.setOnMenuItemClickListener { menuItem ->
                when (menuItem.itemId) {
                    R.id.search -> {
                        findNavController().navigate(SearchPagerFragmentDirections.actionGlobalSearchPagerFragment())
                        true
                    }
                    R.id.settings -> {
                        activity.launchSettings()
                        true
                    }
                    R.id.drops -> {
                        activity.navigateTo(R.id.dropsFragment)
                        true
                    }
                    R.id.collectibles -> {
                        activity.navigateTo(R.id.collectiblesFragment)
                        true
                    }
                    R.id.login -> {
                        if (isLoggedIn) {
                            activity.getAlertDialogBuilder().apply {
                                setTitle(getString(R.string.logout_title))
                                requireContext().tokenPrefs().getString(AppConstants.USERNAME, null)?.let { setMessage(getString(R.string.logout_msg, it)) }
                                setNegativeButton(getString(R.string.no), null)
                                setPositiveButton(getString(R.string.yes)) { _, _ -> activity.logoutResultLauncher?.launch(Intent(activity, LoginActivity::class.java).putExtra(AppConstants.LOGIN_LOGOUT_ONLY, true)) }
                            }.show()
                        } else {
                            activity.loginResultLauncher?.launch(Intent(activity, LoginActivity::class.java))
                        }
                        true
                    }
                    R.id.importFolders -> {
                        folderResultLauncher?.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
                        true
                    }
                    R.id.importFiles -> {
                        fileResultLauncher?.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        })
                        true
                    }
                    R.id.cleanLeftoverFiles -> {
                        leftoverUi.open()
                        true
                    }
                    else -> false
                }
            }
            leftoverUi.attachResultToasts()
            val tabList = requireContext().prefs().getString(AppConstants.UI_SAVED_TABS, null).let { tabPref ->
                val defaultTabs = AppConstants.DEFAULT_SAVED_TABS.split(',')
                if (tabPref != null) {
                    val list = tabPref.split(',').filter { item ->
                        defaultTabs.find { it.first() == item.first() } != null
                    }.toMutableList()
                    defaultTabs.forEachIndexed { index, item ->
                        if (list.find { it.first() == item.first() } == null) {
                            list.add(index, item)
                        }
                    }
                    list
                } else defaultTabs
            }
            val tabs = tabList.mapNotNull {
                val split = it.split(':')
                val key = split[0]
                val enabled = split[2] != "0"
                if (enabled) {
                    key
                } else {
                    null
                }
            }
            if (tabs.size > 1) {
                spinner.visibility = View.VISIBLE
            }
            (spinner.editText as? MaterialAutoCompleteTextView)?.apply {
                setSimpleItems(tabs.map {
                    when (it) {
                        "0" -> getString(R.string.bookmarks)
                        "1" -> getString(R.string.downloads)
                        "2" -> getString(R.string.filters)
                        else -> getString(R.string.bookmarks)
                    }
                }.toTypedArray().ifEmpty { arrayOf(getString(R.string.bookmarks)) })
                setOnItemClickListener { _, _, position, _ ->
                    if (position != previousItem) {
                        showFragment(tabs, position)
                    }
                }
                if (previousItem == -1) {
                    val defaultItem = tabList.find { it.split(':')[1] != "0" }?.split(':')[0] ?: "1"
                    val position = tabs.indexOf(defaultItem).takeIf { it != -1 } ?: tabs.indexOf("1").takeIf { it != -1 } ?: 0
                    showFragment(tabs, position)
                } else {
                    showFragment(tabs, previousItem)
                }
                if (previousItem <= tabs.lastIndex) {
                    setText(adapter.getItem(previousItem).toString(), false)
                }
            }
            childLifecycleCallbacks?.let { childFragmentManager.unregisterFragmentLifecycleCallbacks(it) }
            val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                    if (f.isHidden || f.tag?.startsWith(TAB_TAG_PREFIX) != true) return
                    bindActiveTab(f, attachLiftListeners = true)
                }
            }
            childLifecycleCallbacks = callbacks
            childFragmentManager.registerFragmentLifecycleCallbacks(callbacks, false)
            ViewCompat.setOnApplyWindowInsetsListener(view) { _, windowInsets ->
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                toolbar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    topMargin = insets.top
                }
                windowInsets
            }
        }
    }

    private fun bindActiveTab(fragment: Fragment, attachLiftListeners: Boolean) {
        val b = _binding ?: return
        if (requireContext().prefs().getBoolean(AppConstants.UI_THEME_APPBAR_LIFT, true)) {
            fragment.view?.findViewById<RecyclerView>(R.id.recyclerView)?.let { recycler ->
                b.appBar.setLiftOnScrollTargetView(recycler)
                b.appBar.isLifted = recycler.canScrollVertically(-1)
                if (attachLiftListeners) {
                    recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                            super.onScrolled(recyclerView, dx, dy)
                            if (!fragment.isHidden) {
                                _binding?.appBar?.isLifted = recyclerView.canScrollVertically(-1)
                            }
                        }
                    })
                    recycler.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        if (!fragment.isHidden) {
                            _binding?.appBar?.isLifted = recycler.canScrollVertically(-1)
                        }
                    }
                }
            }
        } else {
            b.appBar.setLiftable(false)
            b.appBar.background = null
        }
        b.sortBar.bindPage(fragment)
        val isDownloads = fragment is DownloadsFragment
        b.toolbar.menu.findItem(R.id.importFolders)?.isVisible = isDownloads
        b.toolbar.menu.findItem(R.id.importFiles)?.isVisible = isDownloads
        b.toolbar.menu.findItem(R.id.cleanLeftoverFiles)?.isVisible = isDownloads
    }

    private fun onSpinnerItemSelected(tabs: List<String>, position: Int): Fragment {
        return when (tabs.getOrNull(position)) {
            "0" -> BookmarksFragment()
            "1" -> DownloadsFragment()
            "2" -> FiltersFragment()
            else -> BookmarksFragment()
        }
    }

    private fun showFragment(tabs: List<String>, position: Int) {
        val tag = TAB_TAG_PREFIX + (tabs.getOrNull(position) ?: position.toString())
        val transaction = childFragmentManager.beginTransaction()
        childFragmentManager.fragments
            .filter { it.tag?.startsWith(TAB_TAG_PREFIX) == true && !it.isHidden }
            .forEach(transaction::hide)
        val fragment = childFragmentManager.findFragmentByTag(tag)
        if (fragment == null) {
            transaction.add(R.id.fragmentContainer, onSpinnerItemSelected(tabs, position), tag)
        } else {
            transaction.show(fragment)
            bindActiveTab(fragment, attachLiftListeners = false)
        }
        transaction.commit()
        previousItem = position
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("previousItem", previousItem)
        super.onSaveInstanceState(outState)
    }

    override fun scrollToTop() {
        binding.appBar.setExpanded(true, true)
        (currentFragment as? Scrollable)?.scrollToTop()
    }

    override fun onDestroyView() {
        childLifecycleCallbacks?.let { childFragmentManager.unregisterFragmentLifecycleCallbacks(it) }
        childLifecycleCallbacks = null
        _binding?.sortBar?.bindPage(null)
        super.onDestroyView()
        _binding = null
    }
}
