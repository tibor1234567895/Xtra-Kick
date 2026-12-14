package com.xtrakick.app.ui.following

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentMediaBinding
import com.xtrakick.app.ui.common.FragmentHost
import com.xtrakick.app.ui.common.Scrollable
import com.xtrakick.app.ui.following.channels.FollowedChannelsFragment
import com.xtrakick.app.ui.following.games.FollowedGamesFragment
import com.xtrakick.app.ui.following.streams.FollowedStreamsFragment
import com.xtrakick.app.ui.following.videos.FollowedVideosFragment
import com.xtrakick.app.ui.login.LoginActivity
import com.xtrakick.app.ui.main.KickDailyRewardDialog
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.ui.search.SearchPagerFragmentDirections
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.getAlertDialogBuilder
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.xtrakick.app.ui.notifications.NotificationChannelsFragmentDirections
import android.graphics.Color
import androidx.appcompat.content.res.AppCompatResources
import androidx.lifecycle.DefaultLifecycleObserver
import com.google.android.material.color.MaterialColors
import com.xtrakick.app.repository.KickRewardsPolicy
import com.xtrakick.app.repository.KickRewardsRepository
import com.xtrakick.app.ui.common.bindPage
import com.xtrakick.app.util.AuthStateHelper
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@AndroidEntryPoint
class FollowMediaFragment : Fragment(), Scrollable, FragmentHost, KickFollowImportDialog.CallbackListener {
    private companion object {
        const val TAB_TAG_PREFIX = "follow_tab:"
    }

    @Inject
    lateinit var rewardsRepository: KickRewardsRepository


    private var _binding: FragmentMediaBinding? = null
    private val binding get() = _binding!!

    private var previousItem = -1

    override val currentFragment: Fragment?
        get() = childFragmentManager.fragments.firstOrNull {
            it.tag?.startsWith(TAB_TAG_PREFIX) == true && it.isVisible
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previousItem = savedInstanceState?.getInt("previousItem", -1) ?: -1
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMediaBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        with(binding) {
            val activity = requireActivity() as MainActivity
            val navController = findNavController()
            val isLoggedIn = com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(requireContext())
            toolbar.navigationIcon = AppCompatResources.getDrawable(requireContext(), R.drawable.baseline_notifications_none_black_24)
                ?.mutate()
                ?.apply { setTint(MaterialColors.getColor(requireContext(), androidx.appcompat.R.attr.colorControlNormal, Color.WHITE)) }
            toolbar.navigationContentDescription = getString(R.string.live_notification_channels)
            toolbar.setNavigationOnClickListener {
                findNavController().navigate(NotificationChannelsFragmentDirections.actionGlobalNotificationChannelsFragment())
            }

            val isRewardsEnabled = requireContext().prefs().getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true)
            toolbar.menu.findItem(R.id.login).title = if (isLoggedIn) getString(R.string.log_out) else getString(R.string.log_in)
            toolbar.menu.findItem(R.id.importKickFollowed)?.isVisible = isLoggedIn
            updateDailyRewardMenuButton()
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    rewardsRepository.dailyChallengesFlow.collect {
                        updateDailyRewardMenuButton()
                    }
                }
            }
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
                    R.id.importKickFollowed -> {
                        KickFollowImportDialog().show(childFragmentManager, "kick_follow_import")
                        true
                    }
                    R.id.dailyReward -> {
                        KickDailyRewardDialog.show(parentFragmentManager)
                        true
                    }
                    else -> false
                }
            }
            val tabList = requireContext().prefs().getString(AppConstants.UI_FOLLOWING_TABS, null).let { tabPref ->
                val defaultTabs = AppConstants.DEFAULT_FOLLOWING_TABS.split(',')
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
                        "0" -> getString(R.string.games)
                        "1" -> getString(R.string.live)
                        "2" -> getString(R.string.channels)
                        "3" -> getString(R.string.videos)
                        else -> getString(R.string.live)
                    }
                }.toTypedArray().ifEmpty { arrayOf(getString(R.string.live)) })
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
            val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                    if (f.isHidden || f.tag?.startsWith(TAB_TAG_PREFIX) != true) return
                    if (requireContext().prefs().getBoolean(AppConstants.UI_THEME_APPBAR_LIFT, true)) {
                        f.view?.findViewById<RecyclerView>(R.id.recyclerView)?.let {
                            appBar.setLiftOnScrollTargetView(it)
                            it.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                                    super.onScrolled(recyclerView, dx, dy)
                                    appBar.isLifted = recyclerView.canScrollVertically(-1)
                                }
                            })
                            it.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                                appBar.isLifted = it.canScrollVertically(-1)
                            }
                        }
                    } else {
                        appBar.setLiftable(false)
                        appBar.background = null
                    }
                    syncSortBar(f)
                }
            }
            childFragmentManager.registerFragmentLifecycleCallbacks(callbacks, false)
            viewLifecycleOwner.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    childFragmentManager.unregisterFragmentLifecycleCallbacks(callbacks)
                    sortBar.bindPage(null)
                }
            })
            ViewCompat.setOnApplyWindowInsetsListener(view) { _, windowInsets ->
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                toolbar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    topMargin = insets.top
                }
                windowInsets
            }
        }
    }

    private fun onSpinnerItemSelected(tabs: List<String>, position: Int): Fragment {
        return when (tabs.getOrNull(position)) {
            "0" -> FollowedGamesFragment()
            "1" -> FollowedStreamsFragment()
            "2" -> FollowedChannelsFragment()
            "3" -> FollowedVideosFragment()
            else -> FollowedStreamsFragment()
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
            syncSortBar(fragment)
        }
        transaction.commit()
        previousItem = position
    }

    private fun syncSortBar(fragment: Fragment) {
        val sortBar = _binding?.sortBar ?: return
        sortBar.bindPage(fragment)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("previousItem", previousItem)
        super.onSaveInstanceState(outState)
    }

    override fun scrollToTop() {
        binding.appBar.setExpanded(true, true)
        (currentFragment as? Scrollable)?.scrollToTop()
    }

    override fun onKickFollowImportFinished(importedCount: Int) {
        childFragmentManager.fragments.forEach { fragment ->
            (fragment as? com.xtrakick.app.ui.common.BaseNetworkFragment)?.refreshContent()
        }
    }

    override fun onResume() {
        super.onResume()
        _binding?.let { b ->
            updateDailyRewardMenuButton()
            if (AuthStateHelper.isKickLoggedIn(requireContext()) && requireContext().prefs().getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true)) {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    rewardsRepository.refreshDailyChallenges()
                }
            }
        }
    }

    private fun updateDailyRewardMenuButton() {
        val b = _binding ?: return
        val context = context ?: return
        val isLoggedIn = AuthStateHelper.isKickLoggedIn(context)
        val isRewardsEnabled = context.prefs().getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true)
        val menuItem = b.toolbar.menu.findItem(R.id.dailyReward) ?: return
        menuItem.isVisible = isLoggedIn && isRewardsEnabled
        if (!menuItem.isVisible) return

        val isClaimable = KickRewardsPolicy.hasClaimableChallenge(rewardsRepository.dailyChallengesFlow.value)
        if (isClaimable) {
            menuItem.setIcon(R.drawable.baseline_card_giftcard_claimable_24)
            menuItem.iconTintList = null
        } else {
            menuItem.setIcon(R.drawable.baseline_card_giftcard_black_24)
            menuItem.iconTintList = MaterialColors.getColorStateListOrNull(context, androidx.appcompat.R.attr.colorControlNormal)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
