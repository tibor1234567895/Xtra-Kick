package com.xtrakick.app.repository

sealed class VodPlaybackFailure {
    data class NotCaptured(val retryable: Boolean) : VodPlaybackFailure()
    data object Expired : VodPlaybackFailure()
    data object BackendUnavailable : VodPlaybackFailure()
    data object Offline : VodPlaybackFailure()
    data object Generic : VodPlaybackFailure()

    val canRetry: Boolean
        get() = when (this) {
            is NotCaptured -> retryable
            BackendUnavailable, Offline -> true
            Expired, Generic -> false
        }
}

sealed class VodResolution {
    data class Hit(
        val url: String,
        val source: String,
        val canonicalId: String,
    ) : VodResolution()

    data class Miss(val failure: VodPlaybackFailure) : VodResolution()
}
