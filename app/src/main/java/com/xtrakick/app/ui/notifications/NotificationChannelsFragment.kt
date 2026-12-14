package com.xtrakick.app.ui.notifications

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SearchView
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupWithNavController
import com.xtrakick.app.ui.view.SafeLinearLayoutManager
import com.google.android.material.snackbar.Snackbar
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentNotificationChannelsBinding
import com.xtrakick.app.ui.channel.ChannelPagerFragmentDirections
import com.xtrakick.app.ui.notifications.NotificationChannelsViewModel.ChannelUi
import com.xtrakick.app.ui.notifications.NotificationChannelsViewModel.EnableRequest
import com.xtrakick.app.util.getAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class NotificationChannelsFragment : Fragment() {

    private var _binding: FragmentNotificationChannelsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: NotificationChannelsViewModel by viewModels()
    private lateinit var adapter: NotificationChannelsAdapter

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = viewModel.permissionRequest
        viewModel.permissionRequest = null
        if (!granted) {
            showBlocked()
        } else if (request != null) {
            applyEnable(request)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentNotificationChannelsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        adapter = NotificationChannelsAdapter(onOpen = ::openChannel, onToggle = ::onToggleChannel)
        binding.recyclerView.layoutManager = SafeLinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.toolbar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = insets.top
            }
            if (activity?.findViewById<LinearLayout>(R.id.navBarContainer)?.isVisible == false) {
                binding.recyclerView.updatePadding(bottom = insets.bottom)
            }
            WindowInsetsCompat.CONSUMED
        }
        val navController = findNavController()
        binding.toolbar.setupWithNavController(navController, AppBarConfiguration(setOf()))
        setupSearch()
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_undo -> {
                    requestUndo()
                    true
                }
                R.id.action_enable_all -> {
                    confirmEnableAll()
                    true
                }
                R.id.action_disable_all -> {
                    confirmDisableAll()
                    true
                }
                else -> false
            }
        }
        binding.enabledOnlyChip.setOnCheckedChangeListener { _, checked ->
            viewModel.setEnabledOnly(checked)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.channels.collect { full ->
                        // The filter chip is only useful when there is something to filter.
                        binding.filterRow.isVisible = full != null && full.isNotEmpty()
                    }
                }
                launch {
                    viewModel.enabledOnly.collect { onlyEnabled ->
                        if (binding.enabledOnlyChip.isChecked != onlyEnabled) {
                            binding.enabledOnlyChip.isChecked = onlyEnabled
                        }
                    }
                }
                launch {
                    // Snap back to the top when the filter changes (search query or
                    // "Enabled only"), since restoring rows above the current scroll
                    // position otherwise looks like the top channels vanished.
                    // Plain data updates (e.g. toggling a switch) must not scroll.
                    var lastFilter = viewModel.query.value to viewModel.enabledOnly.value
                    viewModel.filteredChannels.collect { channels ->
                        val query = viewModel.query.value
                        val enabledOnly = viewModel.enabledOnly.value
                        val filterChanged = (query to enabledOnly) != lastFilter
                        lastFilter = query to enabledOnly
                        binding.progressBar.isVisible = channels == null
                        if (channels == null) {
                            binding.emptyText.isVisible = false
                            binding.recyclerView.isVisible = false
                        } else if (channels.isEmpty()) {
                            binding.recyclerView.isVisible = false
                            binding.emptyText.isVisible = true
                            binding.emptyText.text = when {
                                query.isNotBlank() ->
                                    getString(R.string.live_notification_channels_empty_search)
                                enabledOnly ->
                                    getString(R.string.live_notification_channels_empty_enabled)
                                else ->
                                    getString(R.string.live_notification_channels_empty)
                            }
                        } else {
                            binding.emptyText.isVisible = false
                            binding.recyclerView.isVisible = true
                            adapter.submitList(channels) {
                                // Must run after the diff is applied: scrolling before
                                // targets the old list, and RecyclerView then keeps the
                                // previously visible row (e.g. 4HEAD) anchored on screen
                                // instead of showing the restored top rows.
                                if (filterChanged) {
                                    _binding?.recyclerView?.scrollToPosition(0)
                                }
                            }
                        }
                    }
                }
                launch {
                    viewModel.canUndo.collect { canUndo ->
                        binding.toolbar.menu.findItem(R.id.action_undo)?.isVisible = canUndo
                    }
                }
                launch {
                    viewModel.feedbackEvent.collect { feedback ->
                        val message = when (feedback) {
                            is NotificationChannelsViewModel.BulkActionFeedback.EnabledAll ->
                                resources.getQuantityString(R.plurals.live_notification_channels_enabled_all_snackbar, feedback.count, feedback.count)
                            is NotificationChannelsViewModel.BulkActionFeedback.DisabledAll ->
                                resources.getQuantityString(R.plurals.live_notification_channels_disabled_all_snackbar, feedback.count, feedback.count)
                            is NotificationChannelsViewModel.BulkActionFeedback.Undone ->
                                getString(R.string.live_notification_channels_restored_snackbar)
                        }
                        val snackbar = Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
                        if (viewModel.canUndo.value) {
                            snackbar.setAction(R.string.undo) { requestUndo() }
                        }
                        snackbar.show()
                    }
                }
                launch {
                    viewModel.reactivatedEvent.collect {
                        Toast.makeText(requireContext(), R.string.alerts_reactivated, Toast.LENGTH_LONG).show()
                    }
                }
                launch {
                    viewModel.updateError.collect { message ->
                        message?.let {
                            Toast.makeText(requireContext(), it, Toast.LENGTH_SHORT).show()
                            viewModel.consumeUpdateError()
                        }
                    }
                }
            }
        }
    }

    private fun setupSearch() {
        val searchItem = binding.toolbar.menu.findItem(R.id.action_search) ?: return
        val searchView = searchItem.actionView as? SearchView ?: return
        searchView.queryHint = getString(R.string.search)
        searchView.maxWidth = Int.MAX_VALUE
        // Restore the query after rotation.
        if (viewModel.query.value.isNotEmpty()) {
            searchItem.expandActionView()
            searchView.setQuery(viewModel.query.value, false)
        }
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String): Boolean {
                viewModel.setQuery(query)
                searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String): Boolean {
                viewModel.setQuery(newText)
                return true
            }
        })
        searchItem.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean = true

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                viewModel.setQuery("")
                return true
            }
        })
    }

    private fun confirmEnableAll() {
        val targets = viewModel.channels.value.orEmpty()
        val count = targets.size
        val message = if (count > 0) {
            getString(R.string.live_notification_channels_enable_all_message, count)
        } else {
            getString(R.string.live_notification_channels_enable_all_message_generic)
        }
        requireActivity().getAlertDialogBuilder()
            .setTitle(getString(R.string.live_notification_channels_enable_all))
            .setMessage(message)
            .setPositiveButton(getString(R.string.live_notification_channels_enable_all)) { _, _ ->
                requestEnable(EnableRequest.All(targets))
            }
            .setNegativeButton(getString(android.R.string.cancel), null)
            .show()
    }

    private fun confirmDisableAll() {
        val count = viewModel.channels.value?.count { it.enabled } ?: 0
        val message = if (count > 0) {
            getString(R.string.live_notification_channels_disable_all_count_message, count)
        } else {
            getString(R.string.live_notification_channels_disable_all_message)
        }
        requireActivity().getAlertDialogBuilder()
            .setTitle(getString(R.string.live_notification_channels_disable_all))
            .setMessage(message)
            .setPositiveButton(getString(R.string.live_notification_channels_disable_all)) { _, _ ->
                viewModel.disableAll()
            }
            .setNegativeButton(getString(android.R.string.cancel), null)
            .show()
    }

    private fun onToggleChannel(entry: ChannelUi, enabled: Boolean) {
        if (enabled) requestEnable(EnableRequest.Single(entry)) else viewModel.setEnabled(entry, false)
    }

    private fun requestUndo() {
        val target = viewModel.undoTarget() ?: return
        if (target.master && target.ids.isNotEmpty()) requestEnable(EnableRequest.Undo(target)) else viewModel.undo(target)
    }

    private fun requestEnable(request: EnableRequest) {
        if (viewModel.permissionRequest != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.permissionRequest = request
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            applyEnable(request)
        }
    }

    private fun isChannelBlocked(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        requireContext().getSystemService(android.app.NotificationManager::class.java)
            ?.getNotificationChannel(getString(R.string.notification_live_channel_id))?.importance == android.app.NotificationManager.IMPORTANCE_NONE

    private fun applyEnable(request: EnableRequest) {
        if (isChannelBlocked() || !NotificationManagerCompat.from(requireContext()).areNotificationsEnabled()) {
            showBlocked()
            return
        }
        when (request) {
            is EnableRequest.Single -> viewModel.setEnabled(request.entry, true)
            is EnableRequest.All -> viewModel.enableAll(request.targets)
            is EnableRequest.Undo -> viewModel.undo(request.target)
        }
    }

    private fun showBlocked() {
        val root = _binding?.root ?: return
        adapter.notifyDataSetChanged()
        Snackbar.make(root, R.string.notifications_blocked, Snackbar.LENGTH_LONG)
            .setAction(R.string.settings) {
                val id = getString(R.string.notification_live_channel_id)
                val pkg = requireContext().packageName
                val intent = if (isChannelBlocked()) {
                    android.content.Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, id)
                } else {
                    android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                }.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, pkg)
                runCatching { startActivity(intent) }.onFailure {
                    val _ = runCatching {
                        startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.fromParts("package", pkg, null),
                            )
                        )
                    }
                }
            }.show()
    }

    private fun openChannel(entry: ChannelUi) {
        findNavController().navigate(
            ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                channelId = entry.id.takeIf { it.all(Char::isDigit) },
                channelLogin = entry.login ?: entry.name,
                channelName = entry.name ?: entry.login,
                channelLogo = entry.logoUrl,
            )
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
