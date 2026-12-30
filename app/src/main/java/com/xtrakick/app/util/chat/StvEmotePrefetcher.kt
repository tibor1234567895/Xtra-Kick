package com.xtrakick.app.util.chat

import android.content.Context
import android.net.ConnectivityManager
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.network.HttpException
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.model.chat.Emote
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun Emote.stvPrefetchUrl(): String? = when (source) {
    Emote.GLOBAL_STV, Emote.PERSONAL_STV -> url2x ?: url1x
    Emote.CHANNEL_STV -> url1x ?: url2x
    else -> null
}

/** Warms the Coil disk cache with smaller 7TV variants on unmetered connections. */
object StvEmotePrefetcher {
    internal enum class FetchOutcome {
        SUCCEEDED,
        RETRYABLE_FAILURE,
        PERMANENT_FAILURE,
    }

    private const val WORKERS = 1
    private const val INITIAL_START_DELAY_MS = 4_000L
    private const val INTER_REQUEST_GAP_MS = 350L
    private const val FIRST_REPASS_DELAY_MS = 60_000L
    private const val REPASS_DELAY_MS = 120_000L
    internal const val MAX_REPASSES = 3
    private val RETRYABLE_CLIENT_ERROR_CODES = setOf(408, 429)

    private val claimed = ConcurrentHashMap.newKeySet<String>()
    fun prefetch(context: Context, scope: CoroutineScope, emotes: Collection<Emote>): Job {
        val appContext = context.applicationContext
        return scope.launch(Dispatchers.IO) {
            val loader = appContext.imageLoader
            val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            prefetchUrls(
                urls = emotes.mapNotNull(Emote::stvPrefetchUrl),
                isMetered = { connectivityManager?.isActiveNetworkMetered == true },
                isCachedFn = { isCached(loader, it) },
                fetchOneFn = { fetchOne(appContext, loader, it) },
            )
        }
    }

    internal suspend fun prefetchUrls(
        urls: Collection<String>,
        isMetered: () -> Boolean,
        isCachedFn: (String) -> Boolean,
        fetchOneFn: suspend (String) -> FetchOutcome,
        initialStartDelayMs: Long = INITIAL_START_DELAY_MS,
        interRequestGapMs: Long = INTER_REQUEST_GAP_MS,
        firstRepassDelayMs: Long = FIRST_REPASS_DELAY_MS,
        repassDelayMs: Long = REPASS_DELAY_MS,
        maxRepasses: Int = MAX_REPASSES,
    ) {
        // Metered networks opt out entirely: a full channel set costs tens of MB and the
        // picker's per-cell loading still works. Re-entering the channel re-evaluates.
        if (isMetered()) return
        val claimedUrls = urls.filter(claimed::add)
        try {
            if (initialStartDelayMs > 0L) delay(initialStartDelayMs)
            if (isMetered()) return
            var pending = claimedUrls.filterNot(isCachedFn)
            var repasses = 0
            while (currentCoroutineContext().isActive && pending.isNotEmpty() && !isMetered()) {
                val attempted = pending.size
                pending = runPass(pending, isMetered, fetchOneFn, interRequestGapMs)
                if (pending.isEmpty() || isMetered() || repasses >= maxRepasses) break
                repasses++
                delay(if (attempted > pending.size) firstRepassDelayMs else repassDelayMs)
            }
        } finally {
            claimedUrls.forEach(claimed::remove)
        }
    }

    private suspend fun runPass(
        urls: List<String>,
        isMetered: () -> Boolean,
        fetchOneFn: suspend (String) -> FetchOutcome,
        interRequestGapMs: Long,
    ): List<String> {
        val retryableFailed = Collections.synchronizedList(mutableListOf<String>())
        val iteratorMutex = Mutex()
        val queue = urls.iterator()
        coroutineScope {
            repeat(WORKERS) {
                launch {
                    while (isActive && !isMetered()) {
                        val url = iteratorMutex.withLock { if (queue.hasNext()) queue.next() else return@launch }
                        if (isMetered()) return@launch
                        if (fetchOneFn(url) == FetchOutcome.RETRYABLE_FAILURE) {
                            retryableFailed.add(url)
                        }
                        if (interRequestGapMs > 0L) delay(interRequestGapMs)
                    }
                }
            }
        }
        return retryableFailed
    }

    @OptIn(ExperimentalCoilApi::class)
    internal fun buildPrefetchRequest(appContext: Context, url: String): ImageRequest =
        ImageRequest.Builder(appContext).apply {
            data(url)
            memoryCachePolicy(CachePolicy.DISABLED)
            decoderFactory(BlackholeDecoder.Factory())
            httpHeaders(
                NetworkHeaders.Builder()
                    .add("User-Agent", "Xtra/" + BuildConfig.VERSION_NAME)
                    .build()
            )
        }.build()

    internal fun classifyResult(result: coil3.request.ImageResult): FetchOutcome = when (result) {
        is SuccessResult -> FetchOutcome.SUCCEEDED
        is ErrorResult -> {
            val code = (result.throwable as? HttpException)?.response?.code
            if (code != null && code in 400..499 && code !in RETRYABLE_CLIENT_ERROR_CODES) {
                FetchOutcome.PERMANENT_FAILURE
            } else {
                FetchOutcome.RETRYABLE_FAILURE
            }
        }
    }

    private suspend fun fetchOne(appContext: Context, loader: coil3.ImageLoader, url: String): FetchOutcome {
        return classifyResult(loader.execute(buildPrefetchRequest(appContext, url)))
    }

    private fun isCached(loader: coil3.ImageLoader, url: String): Boolean {
        if (loader.memoryCache?.get(MemoryCache.Key(url)) != null) return true
        val snapshot = loader.diskCache?.openSnapshot(url)
        if (snapshot != null) {
            snapshot.close()
            return true
        }
        return false
    }
}
