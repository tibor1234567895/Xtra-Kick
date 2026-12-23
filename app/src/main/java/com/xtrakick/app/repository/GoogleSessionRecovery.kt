package com.xtrakick.app.repository

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class GoogleSessionRecovery(private val currentToken: () -> String?) {
    enum class State { IDLE, VERIFY, PROMPT }

    private val pending = MutableStateFlow(State.IDLE)
    val state = pending.asStateFlow()
    private var token: String? = null
    private var firstFailureAt: Long? = null
    private var dismissed = false

    @Synchronized
    fun record(credential: String, unauthorized: Boolean, identityCheck: Boolean = false) {
        if (credential != currentToken()) return
        if (token != credential) {
            reset()
            token = credential
        }
        if (dismissed) return
        if (!unauthorized) {
            reset()
        } else if (identityCheck) {
            pending.value = State.PROMPT
        } else if (pending.value == State.IDLE) {
            val now = SystemClock.elapsedRealtime()
            val first = firstFailureAt
            if (first != null && now - first <= FAILURE_WINDOW_MS) {
                pending.value = State.VERIFY
            } else {
                firstFailureAt = now
            }
        }
    }

    private companion object {
        private const val FAILURE_WINDOW_MS = 30 * 60_000L
    }

    @Synchronized
    fun current(): Boolean = token != null && token == currentToken()

    @Synchronized
    fun dismiss() {
        dismissed = true
        pending.value = State.IDLE
    }

    @Synchronized
    fun reset() {
        pending.value = State.IDLE
        token = null
        firstFailureAt = null
        dismissed = false
    }

    suspend fun verify(rejected: suspend (String) -> Boolean) {
        val credential = synchronized(this) { token?.takeIf { pending.value == State.VERIFY && current() } } ?: return
        val failed = rejected(credential)
        synchronized(this) {
            if (token != credential || pending.value != State.VERIFY) return
            if (failed && current()) pending.value = State.PROMPT else reset()
        }
    }
}
