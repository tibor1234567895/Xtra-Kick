package com.xtrakick.app.ui.main

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xtrakick.app.R
import com.xtrakick.app.repository.GoogleSessionRecovery
import com.xtrakick.app.util.getAlertDialogBuilder
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal fun FragmentActivity.observeGoogleSessionRecovery(
    recovery: GoogleSessionRecovery,
    verify: suspend () -> Unit,
    login: () -> Unit,
) {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.RESUMED) {
            recovery.state.collectLatest { state ->
                when (state) {
                    GoogleSessionRecovery.State.IDLE -> Unit
                    GoogleSessionRecovery.State.VERIFY -> verify()
                    GoogleSessionRecovery.State.PROMPT -> showSessionRecovery(recovery, login)
                }
            }
        }
    }
}

private suspend fun FragmentActivity.showSessionRecovery(recovery: GoogleSessionRecovery, login: () -> Unit) {
    if (!recovery.current() || isFinishing || isDestroyed) return
    val dialog = getAlertDialogBuilder()
        .setTitle(R.string.sign_in_again)
        .setMessage(R.string.kick_session_recovery)
        .setPositiveButton(R.string.log_in) { _, _ ->
            if (recovery.current()) {
                recovery.dismiss()
                login()
            } else {
                recovery.reset()
            }
        }
        .setNegativeButton(R.string.cancel) { _, _ -> recovery.dismiss() }
        .setOnCancelListener { recovery.dismiss() }
        .show()
    try {
        awaitCancellation()
    } finally {
        dialog.dismiss()
    }
}
