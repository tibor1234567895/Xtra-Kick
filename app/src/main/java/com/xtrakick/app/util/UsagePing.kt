package com.xtrakick.app.util

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.appcompat.app.AppCompatDelegate
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.ui.player.KickLivePlayback
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Anonymous usage ping. Sends a single random per-install identifier plus the
 * app version, Android API level, locale country, player engine, coarse watch
 * time bucket, crash count, the number of sessions and playback starts (per
 * engine) since the last successful ping to the OAuth backend, at most once per
 * calendar day. Release builds only, and skipped entirely when the user
 * disables anonymous usage stats in settings. Playback identifiers stay in
 * memory and are never sent; failures are silent.
 */
object UsagePing {

    private const val REQUEST_TIMEOUT_MS = 15_000L
    private const val PLAYBACK_ERROR_COOLDOWN_MS = 5_000L
    internal const val PLAYBACK_ERROR_RECOVERY_GRACE_MS = 10_000L
    private const val MAX_RECENT_CRASH_BUILDS = 32
    private val ABI_REGEX = Regex("[A-Za-z0-9._-]{1,16}")
    private val LANG_REGEX = Regex("[a-z]{2,3}")
    private val BATCH_ID_REGEX = Regex("[0-9a-f]{32}")

    private data class PlaybackErrorBatch(
        val date: String,
        val id: String,
        val count: Int,
        val ivs: Int = 0,
        val exo: Int = 0,
    )

    private data class PendingPlaybackError(
        val playbackId: String?,
        val runnable: Runnable,
    )

    private data class PingCountersSnapshot(
        val sessions: Int,
        val crashes: Int,
        val crashBuilds: List<String>,
        val playbackStartsIvs: Int,
        val playbackStartsExo: Int,
        val storedWatchMinutes: Int,
        val activeWatchMinutes: Int,
    )

    private val dayFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)
    private val stateLock = Any()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val inFlight = AtomicBoolean(false)
    private val hasUserInteracted = AtomicBoolean(false)
    private val random = SecureRandom()
    private val lastPlaybackIds = mutableMapOf<String, String>()
    private val lastPlaybackErrorElapsedByEngine = mutableMapOf<String, Long>()
    private val pendingPlaybackErrors = mutableMapOf<String, PendingPlaybackError>()
    @Volatile
    private var watchStartElapsedRealtime: Long? = null
    @Volatile
    private var retryAfterElapsedRealtime = 0L
    private val isEmulatorDevice: Boolean by lazy { isLikelyEmulator() }

    fun noteUserInteraction(context: Context) {
        if (!hasUserInteracted.compareAndSet(false, true)) return
        maybeSend(context.applicationContext, delayMillis = 1_500L)
    }

    internal fun resetInteractionForTests() {
        hasUserInteracted.set(false)
        retryAfterElapsedRealtime = 0L
        synchronized(stateLock) {
            pendingPlaybackErrors.values.forEach { mainHandler.removeCallbacks(it.runnable) }
            pendingPlaybackErrors.clear()
            lastPlaybackErrorElapsedByEngine.clear()
        }
    }

    internal fun isLikelyEmulator(
        product: String = Build.PRODUCT,
        fingerprint: String = Build.FINGERPRINT,
        hardware: String = Build.HARDWARE,
        model: String = Build.MODEL,
    ): Boolean {
        val p = product.lowercase(java.util.Locale.ROOT)
        val f = fingerprint.lowercase(java.util.Locale.ROOT)
        val h = hardware.lowercase(java.util.Locale.ROOT)
        val m = model.lowercase(java.util.Locale.ROOT)
        return p.contains("sdk_gphone") ||
            p.contains("emulator") ||
            p.contains("simulator") ||
            p.contains("vbox86p") ||
            p.contains("vsoc_x86") ||
            p.contains("cf_x86") ||
            p == "sdk" ||
            p == "google_sdk" ||
            p == "sdk_x86" ||
            h.contains("goldfish") ||
            h.contains("ranchu") ||
            h.contains("cutf_cvm") ||
            h.contains("vbox86") ||
            f.startsWith("generic") ||
            f.startsWith("unknown") ||
            f.contains("emulator") ||
            m.contains("google_sdk") ||
            m.contains("emulator") ||
            m.contains("cuttlefish") ||
            m.contains("android sdk built for")
    }

    internal fun shouldSendPing(
        context: Context,
        today: String = dayFormat.format(Instant.ofEpochMilli(System.currentTimeMillis())),
        isDebug: Boolean = BuildConfig.DEBUG,
        emulatorCheck: () -> Boolean = { isEmulatorDevice },
    ): Boolean {
        if (isDebug || emulatorCheck() || SystemClock.elapsedRealtime() < retryAfterElapsedRealtime) return false
        val prefs = context.applicationContext.prefs()
        if (!prefs.getBoolean(AppConstants.USAGE_STATS_ENABLED, true)) return false
        if (prefs.getString(AppConstants.USAGE_PING_LAST_DAY, null) == today) return false
        val hasExistingSeed = !prefs.getString(AppConstants.USAGE_PING_SEED, null).isNullOrBlank()
        // Defer brand-new install pings until a real user interaction so headless
        // APK scanners / cloud sandboxes that cold-boot the app without touching it
        // never mint a seed or inflate install counts. Returning installs still ping
        // normally on foreground start so quick DAU visits remain accurate.
        return hasExistingSeed || hasUserInteracted.get()
    }

    fun maybeSend(context: Context, delayMillis: Long = 0L) {
        val appContext = context.applicationContext
        if (!shouldSendPing(appContext)) return
        Thread(
            {
                if (delayMillis > 0L) {
                    try {
                        Thread.sleep(delayMillis)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
                sendOnce(appContext, dayFormat.format(Instant.ofEpochMilli(System.currentTimeMillis())))
            },
            "UsagePing",
        ).apply { isDaemon = true; start() }
    }

    internal fun sendOnce(
        context: Context,
        today: String,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ) {
        if (!inFlight.compareAndSet(false, true)) return
        try {
            val prefs = context.prefs()
            if (SystemClock.elapsedRealtime() < retryAfterElapsedRealtime) return
            if (!prefs.getBoolean(AppConstants.USAGE_STATS_ENABLED, true)) return
            if (prefs.getString(AppConstants.USAGE_PING_LAST_DAY, null) == today) return
            val baseUrl = BuildConfig.KICK_OAUTH_BACKEND_BASE_URL.trim().trimEnd('/')
            if (baseUrl.isEmpty() || !baseUrl.startsWith("https://")) return
            val seed = prefs.getString(AppConstants.USAGE_PING_SEED, null)?.takeIf { it.isNotBlank() } ?: run {
                val generated = randomHex(16)
                val _ = runCatching { prefs.edit().putString(AppConstants.USAGE_PING_SEED, generated).apply() }
                generated
            }
            val (sessions, crashes, crashBuilds, playbackStartsIvs, playbackStartsExo, storedWatchMinutes, activeWatchMinutes) =
                synchronized(stateLock) {
                    val start = watchStartElapsedRealtime
                    val active = if (start != null) {
                        ((SystemClock.elapsedRealtime() - start) / 60_000L).toInt().coerceAtLeast(0)
                    } else {
                        0
                    }
                    PingCountersSnapshot(
                        sessions = prefs.getInt(AppConstants.USAGE_SESSIONS_UNREPORTED, 0).coerceIn(0, 100_000),
                        crashes = prefs.getInt(AppConstants.USAGE_UNREPORTED_CRASHES, 0).coerceIn(0, 10_000),
                        crashBuilds = recentCrashBuilds(prefs.getStringSet(AppConstants.USAGE_RECENT_CRASH_BUILDS, null), today),
                        playbackStartsIvs = prefs.getInt(AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_IVS, 0).coerceIn(0, 100_000),
                        playbackStartsExo = prefs.getInt(AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_EXO, 0).coerceIn(0, 100_000),
                        storedWatchMinutes = prefs.getInt(AppConstants.USAGE_WATCH_TIME_UNREPORTED_MINUTES, 0).coerceIn(0, 100_000),
                        activeWatchMinutes = active,
                    )
                }
            val playbackErrorBatch = pendingPlaybackErrorBatch(prefs, today)
            val totalWatchMinutes = (storedWatchMinutes + activeWatchMinutes).coerceIn(0, 100_000)
            val watchTimeBucket = when {
                totalWatchMinutes < 15 -> "0"
                totalWatchMinutes < 60 -> "1"
                totalWatchMinutes < 180 -> "2"
                else -> "3"
            }
            val enginePref = prefs.getString(AppConstants.PLAYER_KICK_LIVE_ENGINE, KickLivePlayback.ENGINE_IVS)
            val playerEngine = if (enginePref == KickLivePlayback.ENGINE_EXO_ONLY) "exo" else "ivs"

            val pid = sha256Hex(seed)
            val country = runCatching { java.util.Locale.getDefault().country }.getOrNull().orEmpty()
            val abi = resolvePrimaryAbi()
            val lang = resolveActiveLanguage()
            val isOAuthSignedIn = runCatching {
                AuthStateHelper.isKickLoggedIn(context) && !AuthStateHelper.isKickGoogleSession(context)
            }.getOrDefault(false)
            val body = buildString {
                append("{\"pid\":\"").append(pid).append("\",\"v\":\"").append(escapeJson(BuildConfig.VERSION_NAME)).append("\"")
                append(",\"b\":").append(BuildConfig.VERSION_CODE)
                append(",\"os\":\"").append(Build.VERSION.SDK_INT).append('"')
                if (country.length == 2) append(",\"cc\":\"").append(country).append('"')
                if (abi.isNotEmpty()) append(",\"abi\":\"").append(escapeJson(abi)).append('"')
                if (lang.isNotEmpty()) append(",\"lang\":\"").append(escapeJson(lang)).append('"')
                if (sessions > 0) append(",\"s\":").append(sessions)
                append(",\"pe\":\"").append(playerEngine).append('"')
                if (playbackStartsIvs > 0) append(",\"si\":").append(playbackStartsIvs)
                if (playbackStartsExo > 0) append(",\"se\":").append(playbackStartsExo)
                if (playbackErrorBatch != null) {
                    append(",\"pb\":{\"id\":\"").append(playbackErrorBatch.id)
                    append("\",\"date\":\"").append(playbackErrorBatch.date)
                    append("\",\"count\":").append(playbackErrorBatch.count)
                    if (playbackErrorBatch.ivs > 0 || playbackErrorBatch.exo > 0) {
                        append(",\"ivs\":").append(playbackErrorBatch.ivs)
                        append(",\"exo\":").append(playbackErrorBatch.exo)
                    }
                    append('}')
                }
                if (crashes > 0) append(",\"c\":").append(crashes)
                crashBuilds.joinTo(this, separator = ",", prefix = ",\"cb\":[", postfix = "]") { "\"${escapeJson(it)}\"" }
                append(",\"wt\":\"").append(watchTimeBucket).append('"')
                if (isOAuthSignedIn) append(",\"li\":true")
                append("}")
            }
            val url = "$baseUrl/v1/metrics/ping"
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val headers = BackendRequestSigner.sign(
                secret = BuildConfig.KICK_OAUTH_BACKEND_HMAC_SECRET,
                method = "POST",
                url = url,
                body = bodyBytes,
            )
            val connection = openConnection(URL(url))
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = REQUEST_TIMEOUT_MS.toInt()
                connection.readTimeout = REQUEST_TIMEOUT_MS.toInt()
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                connection.outputStream.use { it.write(bodyBytes) }
                val code = connection.responseCode
                if (code == 429) {
                    connection.getHeaderField("Retry-After")?.toLongOrNull()?.takeIf { it in 1..3600 }?.let { seconds ->
                        val delay = seconds * 1000L
                        retryAfterElapsedRealtime = SystemClock.elapsedRealtime() + delay
                        mainHandler.postDelayed({ maybeSend(context) }, delay)
                    }
                    return
                }
                if (code in 200..299) {
                    val startsAccepted = connection.getHeaderField("X-Playback-Starts-Accepted") == "1"
                    val errorsAccepted = playbackErrorBatch != null &&
                        connection.getHeaderField("X-Playback-Errors-Accepted") == playbackErrorBatch.id
                    synchronized(stateLock) {
                        // Keep sessions/crashes/watch time accumulated while the ping was in flight;
                        // only subtract what was actually reported.
                        val reportedSessions = (prefs.getInt(AppConstants.USAGE_SESSIONS_UNREPORTED, 0) - sessions).coerceAtLeast(0)
                        val reportedCrashes = (prefs.getInt(AppConstants.USAGE_UNREPORTED_CRASHES, 0) - crashes).coerceAtLeast(0)
                        val reportedMinutes = (prefs.getInt(AppConstants.USAGE_WATCH_TIME_UNREPORTED_MINUTES, 0) - storedWatchMinutes).coerceAtLeast(0)
                        val editor = prefs.edit()
                            .putString(AppConstants.USAGE_PING_LAST_DAY, today)
                            .putInt(AppConstants.USAGE_SESSIONS_UNREPORTED, reportedSessions)
                            .putInt(AppConstants.USAGE_UNREPORTED_CRASHES, reportedCrashes)
                            .putInt(AppConstants.USAGE_WATCH_TIME_UNREPORTED_MINUTES, reportedMinutes)
                        if (startsAccepted) {
                            val remainingIvs = (prefs.getInt(AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_IVS, 0) - playbackStartsIvs).coerceAtLeast(0)
                            val remainingExo = (prefs.getInt(AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_EXO, 0) - playbackStartsExo).coerceAtLeast(0)
                            editor
                                .putInt(AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_IVS, remainingIvs)
                                .putInt(AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_EXO, remainingExo)
                        }
                        if (errorsAccepted) {
                            val remaining = (prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, 0) - playbackErrorBatch.count).coerceAtLeast(0)
                            val remainingIvs = (prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_IVS, 0) - playbackErrorBatch.ivs).coerceIn(0, remaining)
                            val remainingExo = (prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_EXO, 0) - playbackErrorBatch.exo)
                                .coerceIn(0, (remaining - remainingIvs).coerceAtLeast(0))
                            editor
                                .putInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, remaining)
                                .putInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_IVS, remainingIvs)
                                .putInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_EXO, remainingExo)
                                .remove(AppConstants.USAGE_PLAYBACK_ERROR_BATCH)
                        }
                        editor.apply()
                        // Advance active watch start anchor if playback was ongoing during ping
                        if (watchStartElapsedRealtime != null) {
                            watchStartElapsedRealtime = SystemClock.elapsedRealtime()
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Throwable) {
            // Intentionally silent: counters are best-effort.
        } finally {
            inFlight.set(false)
        }
    }

    fun noteSessionStarted(context: Context) {
        val _ = runCatching {
            val prefs = context.applicationContext.prefs()
            synchronized(stateLock) {
                prefs.edit()
                    .putInt(AppConstants.USAGE_SESSIONS_UNREPORTED, (prefs.getInt(AppConstants.USAGE_SESSIONS_UNREPORTED, 0) + 1).coerceAtMost(100_000))
                    .apply()
            }
        }
    }

    fun notePlaybackStarted(context: Context, engine: String, playbackId: String?) {
        if (playbackId.isNullOrBlank()) return
        var commitStaleFailed = false
        synchronized(stateLock) {
            val pending = pendingPlaybackErrors[engine]
            if (pending != null) {
                clearPendingPlaybackErrorLocked(engine)
                if (pending.playbackId != null && pending.playbackId != playbackId) {
                    commitStaleFailed = true
                }
            }
        }
        if (commitStaleFailed) {
            notePlaybackErrorInternal(context, engine, clearPending = false)
        }
        noteUserInteraction(context)
        val _ = runCatching {
            val prefs = context.applicationContext.prefs()
            synchronized(stateLock) {
                if (lastPlaybackIds[engine] == playbackId) return
                lastPlaybackIds[engine] = playbackId
                if (!prefs.getBoolean(AppConstants.USAGE_STATS_ENABLED, true)) return
                val key = when (engine) {
                    KickLivePlayback.ENGINE_EXO_ONLY -> AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_EXO
                    KickLivePlayback.ENGINE_IVS -> AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_IVS
                    else -> return
                }
                prefs.edit()
                    .putInt(key, (prefs.getInt(key, 0) + 1).coerceAtMost(100_000))
                    .apply()
            }
        }
    }

    fun notePlaybackEnded(engine: String) {
        synchronized(stateLock) { lastPlaybackIds.remove(engine) }
    }

    fun isNetworkAvailable(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    private fun clearPendingPlaybackErrorLocked(engine: String) {
        pendingPlaybackErrors.remove(engine)?.let { pending ->
            mainHandler.removeCallbacks(pending.runnable)
        }
    }

    fun clearPendingPlaybackError(engine: String) {
        synchronized(stateLock) {
            clearPendingPlaybackErrorLocked(engine)
        }
    }

    fun notePendingPlaybackError(
        context: Context,
        engine: String,
        playbackId: String? = null,
        graceMs: Long = PLAYBACK_ERROR_RECOVERY_GRACE_MS,
    ) {
        val _ = runCatching {
            val appContext = context.applicationContext
            val normalizedId = playbackId?.takeIf { it.isNotBlank() }
            var commitPrevious = false
            synchronized(stateLock) {
                val existing = pendingPlaybackErrors[engine]
                if (existing != null) {
                    if (existing.playbackId != null && normalizedId != null && existing.playbackId != normalizedId) {
                        clearPendingPlaybackErrorLocked(engine)
                        commitPrevious = true
                    } else {
                        return
                    }
                }
                if (!appContext.prefs().getBoolean(AppConstants.USAGE_STATS_ENABLED, true)) return
                lateinit var task: Runnable
                task = Runnable {
                    val shouldCommit = synchronized(stateLock) {
                        if (pendingPlaybackErrors[engine]?.runnable === task) {
                            pendingPlaybackErrors.remove(engine)
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldCommit) {
                        notePlaybackError(appContext, engine)
                    }
                }
                pendingPlaybackErrors[engine] = PendingPlaybackError(normalizedId, task)
                mainHandler.postDelayed(task, graceMs)
            }
            if (commitPrevious) {
                notePlaybackErrorInternal(appContext, engine, clearPending = false)
            }
        }
    }

    private fun pendingPlaybackErrorBatch(prefs: SharedPreferences, today: String): PlaybackErrorBatch? {
        val batch = synchronized(stateLock) {
            val count = prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, 0).coerceIn(0, 100_000)
            if (count == 0) return null
            val ivsCount = prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_IVS, 0).coerceIn(0, count)
            val exoCount = prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_EXO, 0)
                .coerceIn(0, (count - ivsCount).coerceAtLeast(0))
            val saved = prefs.getString(AppConstants.USAGE_PLAYBACK_ERROR_BATCH, null)?.split('|')
            val restored = saved?.takeIf { it.size == 3 || it.size == 5 }?.let { parts ->
                val (date, id, value) = parts
                val savedCount = value.toIntOrNull() ?: return@let null
                if (savedCount !in 1..count || !BATCH_ID_REGEX.matches(id)) return@let null
                if (runCatching { LocalDate.parse(date).toString() }.getOrNull() != date) return@let null
                if (parts.size == 5) {
                    val savedIvs = parts[3].toIntOrNull() ?: return@let null
                    val savedExo = parts[4].toIntOrNull() ?: return@let null
                    if (savedIvs !in 0..ivsCount || savedExo !in 0..exoCount || savedIvs + savedExo > savedCount) {
                        return@let null
                    }
                    PlaybackErrorBatch(date, id, savedCount, savedIvs, savedExo)
                } else {
                    PlaybackErrorBatch(date, id, savedCount)
                }
            }
            restored ?: PlaybackErrorBatch(today, randomHex(16), count, ivsCount, exoCount)
        }
        // Persist outside stateLock so disk commit never stalls main-thread playback callbacks.
        // sendOnce() is already serialized by inFlight.
        val durable = prefs.edit()
            .putString(
                AppConstants.USAGE_PLAYBACK_ERROR_BATCH,
                "${batch.date}|${batch.id}|${batch.count}|${batch.ivs}|${batch.exo}",
            )
            .commit()
        return batch.takeIf { durable }
    }

    fun notePlaybackError(context: Context, engine: String? = null) {
        notePlaybackErrorInternal(context, engine, clearPending = true)
    }

    private fun notePlaybackErrorInternal(context: Context, engine: String?, clearPending: Boolean) {
        val _ = runCatching {
            val now = SystemClock.elapsedRealtime()
            val cooldownKey = engine ?: "_any"
            synchronized(stateLock) {
                if (clearPending && engine != null) {
                    clearPendingPlaybackErrorLocked(engine)
                }
                val last = lastPlaybackErrorElapsedByEngine[cooldownKey]
                if (last != null && now - last < PLAYBACK_ERROR_COOLDOWN_MS) {
                    return
                }
                val prefs = context.applicationContext.prefs()
                if (!prefs.getBoolean(AppConstants.USAGE_STATS_ENABLED, true)) return
                lastPlaybackErrorElapsedByEngine[cooldownKey] = now
                val currentTotal = prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, 0).coerceIn(0, 100_000)
                if (currentTotal >= 100_000) return
                val editor = prefs.edit()
                    .putInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, currentTotal + 1)
                val engineKey = when (engine) {
                    KickLivePlayback.ENGINE_IVS -> AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_IVS
                    KickLivePlayback.ENGINE_EXO_ONLY -> AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_EXO
                    else -> null
                }
                if (engineKey != null) {
                    val currentEngine = prefs.getInt(engineKey, 0).coerceIn(0, currentTotal)
                    editor.putInt(engineKey, currentEngine + 1)
                }
                editor.apply()
            }
        }
    }

    private fun resolvePrimaryAbi(): String =
        runCatching { Build.SUPPORTED_ABIS?.firstOrNull()?.trim().orEmpty() }
            .getOrDefault("")
            .takeIf { ABI_REGEX.matches(it) }
            .orEmpty()

    private fun resolveActiveLanguage(): String =
        runCatching {
            val appLang = AppCompatDelegate.getApplicationLocales().get(0)?.language.orEmpty()
            val raw = appLang.ifBlank { java.util.Locale.getDefault().language.orEmpty() }
            raw.trim().lowercase(java.util.Locale.ROOT)
        }.getOrDefault("")
            .takeIf { LANG_REGEX.matches(it) }
            .orEmpty()

    internal fun noteCrash(context: Context, now: Instant = Instant.now()) {
        val _ = runCatching {
            val prefs = context.applicationContext.prefs()
            synchronized(stateLock) {
                val current = prefs.getInt(AppConstants.USAGE_UNREPORTED_CRASHES, 0)
                val edit = prefs.edit()
                    .putInt(AppConstants.USAGE_UNREPORTED_CRASHES, (current + 1).coerceAtMost(10_000))
                if (prefs.getBoolean(AppConstants.USAGE_STATS_ENABLED, true)) {
                    val today = dayFormat.format(now)
                    val event = "$today|${BuildConfig.VERSION_NAME}|${BuildConfig.VERSION_CODE}"
                    val stored = prefs.getStringSet(AppConstants.USAGE_RECENT_CRASH_BUILDS, null).orEmpty()
                    edit.putStringSet(AppConstants.USAGE_RECENT_CRASH_BUILDS, recentCrashBuilds(stored + event, today).toSet())
                }
                edit.commit() // Must flush synchronously before unhandled exception terminates process
            }
        }
    }

    private fun recentCrashBuilds(events: Set<String>?, today: String): List<String> {
        if (events.isNullOrEmpty()) return emptyList()
        val oldest = LocalDate.parse(today).minusDays(30).toString()
        return events.filter { it.substringBefore('|') >= oldest && it.substringBefore('|') <= today }
            .sortedDescending()
            .take(MAX_RECENT_CRASH_BUILDS)
    }

    fun noteWatchStarted() {
        synchronized(stateLock) {
            if (watchStartElapsedRealtime == null) {
                watchStartElapsedRealtime = SystemClock.elapsedRealtime()
            }
        }
    }

    fun noteWatchStopped(context: Context) {
        val appContext = context.applicationContext
        val _ = runCatching {
            synchronized(stateLock) {
                val start = watchStartElapsedRealtime ?: return
                watchStartElapsedRealtime = null
                val durationMs = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
                if (durationMs >= 30_000L) { // Only track meaningful viewing (at least 30 seconds)
                    val prefs = appContext.prefs()
                    val currentMinutes = prefs.getInt(AppConstants.USAGE_WATCH_TIME_UNREPORTED_MINUTES, 0)
                    val addedMinutes = (durationMs / 60_000L).toInt().coerceAtLeast(1)
                    prefs.edit()
                        .putInt(AppConstants.USAGE_WATCH_TIME_UNREPORTED_MINUTES, (currentMinutes + addedMinutes).coerceAtMost(100_000))
                        .apply()
                }
            }
        }
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    }

    private fun escapeJson(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")
}
