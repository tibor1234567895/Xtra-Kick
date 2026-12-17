package com.xtrakick.app.util

import android.content.SharedPreferences
import androidx.core.content.edit
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.model.AppUpdateInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import com.xtrakick.app.util.NetworkUtils.boundedString
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

private val OFFICIAL_REPOSITORY = listOf("tibor1234567895", "Xtra-Kick")
private val OFFICIAL_FEED_PATH = listOf("repos") + OFFICIAL_REPOSITORY + "releases"
private val VALID_UPDATE_CHECK_FREQUENCIES = setOf("0", "1", "7", "30")
private val PRESERVED_UNMIGRATED_FREQUENCIES = setOf("0", "30")
internal const val OFFICIAL_UPDATE_FEED =
    "https://api.github.com/repos/tibor1234567895/Xtra-Kick/releases/tags/latest"

private fun parseTrustedGitHubUrl(url: String, expectedHost: String): HttpUrl? {
    val parsed = url.trim().toHttpUrlOrNull() ?: return null
    val hasValidOrigin = parsed.isHttps && parsed.host == expectedHost && parsed.port == 443
    val hasNoCredentialsOrQuery = parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.query == null
    return parsed.takeIf { hasValidOrigin && hasNoCredentialsOrQuery }
}

private fun officialFeedReleaseSegments(url: String): List<String>? {
    val path = parseTrustedGitHubUrl(url, "api.github.com")?.pathSegments ?: return null
    if (path.take(4) != OFFICIAL_FEED_PATH) return null
    val release = path.drop(4)
    val isValid = release == listOf("latest") ||
        (release.size == 2 && release[0] == "tags" && release[1].isNotBlank())
    return release.takeIf { isValid }
}

internal fun isOfficialUpdateFeed(url: String): Boolean = officialFeedReleaseSegments(url) != null

sealed interface AppUpdateCheckResult {
    data class UpdateAvailable(val info: AppUpdateInfo) : AppUpdateCheckResult
    data object UpToDate : AppUpdateCheckResult
    data object Failed : AppUpdateCheckResult
}

internal fun migrateUpdateCheckFrequencyIfNeeded(prefs: SharedPreferences): String {
    val current = prefs.getString(AppConstants.UPDATE_CHECK_FREQUENCY, null)
    val alreadyMigrated = prefs.getBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, false)
    val allowed = if (alreadyMigrated) VALID_UPDATE_CHECK_FREQUENCIES else PRESERVED_UNMIGRATED_FREQUENCIES
    val resolved = current?.takeIf { it in allowed } ?: AppConstants.DEFAULT_UPDATE_CHECK_FREQUENCY
    if (!alreadyMigrated || resolved != current) {
        prefs.edit {
            putBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, true)
            if (resolved != current) {
                putString(AppConstants.UPDATE_CHECK_FREQUENCY, resolved)
            }
        }
    }
    return resolved
}

internal fun directReleaseVersionUrl(feedUrl: String): String? {
    val release = officialFeedReleaseSegments(feedUrl) ?: return null
    if (release.size != 2 || release[0] != "tags") return null
    val url = HttpUrl.Builder()
        .scheme("https")
        .host("github.com")
        .addPathSegment(OFFICIAL_REPOSITORY[0])
        .addPathSegment(OFFICIAL_REPOSITORY[1])
        .addPathSegment("releases")
        .addPathSegment("download")
        .addPathSegment(release[1])
        .addPathSegment("release-version.json")
        .build()
        .toString()
    return url.takeIf(::isTrustedUpdateUrl)
}

private fun parseJsonObject(json: Json, text: String, label: String): JsonObject? = try {
    json.parseToJsonElement(text) as? JsonObject
} catch (error: Exception) {
    if (error is CancellationException) throw error
    val _ = runCatching { DiagnosticLogger.w("AppUpdate", "Could not parse $label", error) }
    null
}

private suspend fun loadRemoteVersionCode(
    json: Json,
    url: String,
    loadText: suspend (String) -> String?,
): Long? = loadText(url)
    ?.let { parseJsonObject(json, it, "release version") }
    ?.let(::extractReleaseVersionCode)

internal suspend fun fetchAppUpdateResult(
    json: Json,
    configuredFeed: String,
    lastChecked: Long,
    skippedReleaseTime: Long = lastChecked,
    preferVersionCode: Boolean = !BuildConfig.DEBUG,
    loadText: suspend (String) -> String?,
): AppUpdateCheckResult {
    val feed = configuredFeed.trim().takeIf(::isOfficialUpdateFeed) ?: OFFICIAL_UPDATE_FEED
    val directVersionUrl = directReleaseVersionUrl(feed)
    return try {
        val directRemoteCode = directVersionUrl?.let { loadRemoteVersionCode(json, it, loadText) }
        if (directRemoteCode != null && directRemoteCode <= BuildConfig.VERSION_CODE) {
            return AppUpdateCheckResult.UpToDate
        }
        val responseText = loadText(feed) ?: return AppUpdateCheckResult.Failed
        val response = parseJsonObject(json, responseText, "release metadata")
            ?: return AppUpdateCheckResult.Failed
        val candidate = parseAppUpdateInfo(response, if (preferVersionCode) 0L else lastChecked)
            ?: return if (preferVersionCode) AppUpdateCheckResult.Failed else AppUpdateCheckResult.UpToDate
        val releaseVersionUrl = findReleaseVersionUrl(response)
        val remoteCode = when (releaseVersionUrl) {
            null -> directRemoteCode
            directVersionUrl -> directRemoteCode
            else -> loadRemoteVersionCode(json, releaseVersionUrl, loadText)
        }
        if (releaseVersionUrl != null && remoteCode == null && preferVersionCode) {
            return AppUpdateCheckResult.Failed
        }
        val selected = if (remoteCode != null) {
            candidate.takeIf {
                remoteCode > BuildConfig.VERSION_CODE &&
                    it.updatedAt > skippedReleaseTime &&
                    (preferVersionCode || it.updatedAt > lastChecked)
            }
        } else {
            candidate.takeIf { it.updatedAt > maxOf(lastChecked, skippedReleaseTime) }
        }
        if (selected != null) AppUpdateCheckResult.UpdateAvailable(selected) else AppUpdateCheckResult.UpToDate
    } catch (error: IOException) {
        val _ = runCatching {
            DiagnosticLogger.w("AppUpdate", "Update metadata request failed: ${error.message ?: error.javaClass.simpleName}")
        }
        AppUpdateCheckResult.Failed
    }
}

internal suspend fun fetchAppUpdate(
    json: Json,
    configuredFeed: String,
    lastChecked: Long,
    skippedReleaseTime: Long = lastChecked,
    preferVersionCode: Boolean = !BuildConfig.DEBUG,
    loadText: suspend (String) -> String?,
): AppUpdateInfo? = (fetchAppUpdateResult(
    json = json,
    configuredFeed = configuredFeed,
    lastChecked = lastChecked,
    skippedReleaseTime = skippedReleaseTime,
    preferVersionCode = preferVersionCode,
    loadText = loadText,
) as? AppUpdateCheckResult.UpdateAvailable)?.info

/**
 * Self-contained plain OkHttp transport for update metadata/downloads so network-engine or
 * SDK-specific changes elsewhere in the app cannot break self-updates.
 */
internal suspend fun <T> executeUpdateCall(
    okHttpClient: OkHttpClient,
    url: String,
    block: suspend (Response) -> T,
): T = coroutineScope {
    val request = Request.Builder()
        .url(url)
        .cacheControl(CacheControl.FORCE_NETWORK)
        .header("User-Agent", "Xtra-Kick/${BuildConfig.VERSION_NAME}")
        .apply {
            if (url.startsWith("https://api.github.com/")) {
                header("Accept", "application/vnd.github+json")
            }
        }
        .build()
    val call = okHttpClient.newCall(request)
    val cancellationWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) {
            call.execute().use { block(it) }
        }
    } catch (error: Exception) {
        ensureActive()
        throw error
    } finally {
        cancellationWatcher.cancel()
    }
}

internal suspend fun fetchAppUpdateText(okHttpClient: OkHttpClient, url: String): String? =
    executeUpdateCall(okHttpClient, url) { response ->
        if (response.isSuccessful) {
            response.body.boundedString(256 * 1024)
        } else {
            val _ = runCatching {
                DiagnosticLogger.w("AppUpdate", "Update metadata request failed: HTTP ${response.code} (${response.request.url.host})")
            }
            null
        }
    }

internal fun isTrustedUpdateUrl(url: String): Boolean {
    val path = parseTrustedGitHubUrl(url, "github.com")?.pathSegments ?: return false
    val isDownloadPath = path.size == 6 && path.take(2) == OFFICIAL_REPOSITORY &&
        path[2] == "releases" && path[3] == "download"
    return isDownloadPath && path.drop(4).all { it.isNotBlank() && '/' !in it && '\\' !in it }
}

/**
 * The CI workflow uploads release-version.json ({"versionCode": N}) next to the
 * APK. Returns its trusted download URL so the update check can compare
 * version codes instead of asset timestamps.
 */
internal fun findReleaseVersionUrl(response: JsonObject): String? {
    val assets = response["assets"] as? JsonArray ?: return null
    for (element in assets) {
        val asset = element as? JsonObject ?: continue
        if (asset.text("name") != "release-version.json") continue
        val url = asset.text("browser_download_url")?.takeIf(String::isNotBlank) ?: continue
        if (isTrustedUpdateUrl(url)) return url
    }
    return null
}

internal fun extractReleaseVersionCode(response: JsonObject): Long? =
    (response["versionCode"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }

internal fun parseAppUpdateInfo(response: JsonObject?, lastChecked: Long): AppUpdateInfo? {
    response ?: return null
    val assets = response["assets"] as? JsonArray ?: return null
    var newest: AppUpdateInfo? = null
    for (element in assets) {
        val asset = element as? JsonObject ?: continue
        if (asset.text("content_type") != "application/vnd.android.package-archive" &&
            asset.text("name")?.endsWith(".apk") != true
        ) continue
        val url = asset.text("browser_download_url")?.takeIf(String::isNotBlank) ?: continue
        if (!isTrustedUpdateUrl(url)) continue
        val updatedAt = asset.text("updated_at")?.let(KickApiHelper::parseIso8601DateUTC)
            ?: response.text("published_at")?.let(KickApiHelper::parseIso8601DateUTC)
            ?: response.text("created_at")?.let(KickApiHelper::parseIso8601DateUTC)
            ?: continue
        val canonical = asset.text("name") == "app-release.apk"
        val candidate = AppUpdateInfo(
            downloadUrl = url,
            size = (asset["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 },
            updatedAt = updatedAt,
            releaseTitle = response.text("name") ?: response.text("tag_name"),
            releaseNotes = response.text("body"),
        )
        if (canonical) return candidate.takeIf { updatedAt > lastChecked }
        if (updatedAt > (newest?.updatedAt ?: lastChecked)) newest = candidate
    }
    return newest
}

internal fun shouldForceAppUpdateCheck(hasPendingCrash: Boolean, lastForcedCheck: Long, now: Long): Boolean =
    hasPendingCrash && (lastForcedCheck == 0L || now - lastForcedCheck >= 86_400_000L)

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
