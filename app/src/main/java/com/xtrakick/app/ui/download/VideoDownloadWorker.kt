package com.xtrakick.app.ui.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.http.HttpEngine
import android.os.Build
import android.os.SystemClock
import android.os.ext.SdkExtensions
import android.provider.DocumentsContract
import android.util.Base64
import android.util.Log
import android.util.JsonWriter
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.xtrakick.app.R
import com.xtrakick.app.model.chat.ChatBadge
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.kick.KickMessage
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.hasPersistedUriPermission
import com.xtrakick.app.util.m3u8.PlaylistUtils
import com.xtrakick.app.util.m3u8.Segment
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.DownloadStorage
import com.xtrakick.app.util.SafStorageUtils
import dagger.Lazy
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull
import com.xtrakick.app.KickApp
import com.xtrakick.app.util.NetworkUtils
import com.xtrakick.app.util.NetworkUtils.boundedBytes
import com.xtrakick.app.util.NetworkUtils.useCancellable
import okhttp3.OkHttpClient
import okhttp3.Request
import org.chromium.net.CronetEngine
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import javax.inject.Inject

private const val STAGING_FILE_PREFIX = "vodseg_"
private const val STAGING_FILE_SUFFIX = ".part"
private const val STALE_STAGING_FILE_AGE_MS = 60L * 60L * 1000L
private val stagingSessionStartedAt = System.currentTimeMillis()

internal fun clearStaleDownloadSegments(cacheDir: File, now: Long = System.currentTimeMillis()) {
    // Files created by this process can still be active after the age cutoff.
    val cutoff = minOf(now - STALE_STAGING_FILE_AGE_MS, stagingSessionStartedAt)
    val _ = runCatching {
        cacheDir.listFiles { _, name -> name.startsWith(STAGING_FILE_PREFIX) && name.endsWith(STAGING_FILE_SUFFIX) }
            ?.filter { it.isFile && it.lastModified() in 1 until cutoff }
            ?.forEach { it.delete() }
    }
}

internal suspend fun <T> downloadSegments(
    segments: List<T>,
    concurrency: Int,
    download: suspend (Int, T) -> Unit,
): List<Job> = coroutineScope {
    val next = AtomicInteger()
    List(minOf(concurrency.coerceAtLeast(1), segments.size)) {
        launch {
            while (isActive) {
                val index = next.getAndIncrement()
                if (index >= segments.size) break
                download(index, segments[index])
            }
        }
    }
}

@HiltWorker
class VideoDownloadWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    @Inject
    @JvmField
    var httpEngine: Lazy<HttpEngine>? = null

    @Inject
    @JvmField
    var cronetEngine: Lazy<CronetEngine>? = null

    @Inject
    lateinit var cronetExecutor: ExecutorService

    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var json: Json

    @Inject
    lateinit var playerRepository: PlayerRepository

    @Inject
    lateinit var kickRepository: KickRepository

    @Inject
    lateinit var offlineRepository: OfflineRepository

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private lateinit var offlineVideo: OfflineVideo
    private val notificationMutex = Mutex()
    private var lastNotificationAt = 0L
    private val collectedBadgeImageUrls = ConcurrentHashMap<Pair<String, String>, String>()

    /**
     * Range sub-request for playlists where segments are byte slices of a
     * shared container (#EXT-X-BYTERANGE). Null for plain per-file segments,
     * which download whole as before.
     */
    private fun segmentRangeHeader(segment: Segment): String? {
        val start = segment.byteRangeStart
        val length = segment.byteRangeLength
        if (start == null || length == null || length <= 0L) return null
        return "bytes=$start-${start + length - 1}"
    }

    private fun copySegmentStream(input: InputStream, output: OutputStream, httpStatus: Int, segment: Segment) {
        PlaylistUtils.copySegment(input, output, if (httpStatus == 206 && segment.byteRangeLength != null)
            segment.copy(byteRangeStart = 0) else segment)
    }

    override suspend fun doWork(): Result {
        val video = offlineRepository.getVideoById(inputData.getInt(KEY_VIDEO_ID, 0)) ?: return Result.failure()
        return offlineRepository.withVideoFiles(video, wait = true) { runDownload() } ?: Result.failure()
    }

    private fun ensureDownloadRunning() {
        if (isStopped) throw CancellationException("download stopped")
    }

    private suspend fun setForegroundOrNotify(foregroundInfo: ForegroundInfo) {
        try {
            setForeground(foregroundInfo)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            notificationManager.notify(offlineVideo.id, foregroundInfo.notification)
        }
    }

    private suspend fun runDownload(): Result {
        offlineVideo = offlineRepository.getVideoById(inputData.getInt(KEY_VIDEO_ID, 0)) ?: return Result.failure()
        val forceChatRedownload = inputData.getBoolean(KEY_FORCE_CHAT_REDOWNLOAD, false)
        // Pre-run status: the classification below must know whether the row was
        // finalized outside the download (converted/moved/imported) before this run
        // flips it to STATUS_DOWNLOADING.
        val preRunStatus = offlineVideo.status
        var ownedChatScope: CoroutineScope? = null
        var videoPhaseSkipped = false
        var videoOutputTouched = false
        try {
            offlineRepository.updateStatus(offlineVideo.apply { status = OfflineVideo.STATUS_DOWNLOADING })
            setForegroundOrNotify(createForegroundInfo())
        val networkLibrary = context.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        val http = NetworkUtils.resolveHttpEngine(networkLibrary, httpEngine)
        val cronet = NetworkUtils.resolveCronetEngine(networkLibrary, cronetEngine)
        val sourceUrl = offlineVideo.sourceUrl!!
        ensureDownloadRunning()
        val downloadPath = offlineVideo.downloadPath
        if (downloadPath != null && downloadPath.toUri().scheme == ContentResolver.SCHEME_CONTENT &&
            !context.hasPersistedUriPermission(downloadPath, read = true, write = true)) {
            DiagnosticLogger.e("VideoDownloadWorker", "Shared directory permission missing or revoked for $downloadPath")
            offlineRepository.updateStatus(offlineVideo.apply { status = OfflineVideo.STATUS_FAILED })
            return Result.failure()
        }
        if (forceChatRedownload) {
            if (!DownloadStorage.isOutputIntact(context, offlineVideo.url)) {
                DiagnosticLogger.e("VideoDownloadWorker", "Redownload chat refused: saved video file is missing")
                offlineRepository.updateStatus(offlineVideo.apply { status = OfflineVideo.STATUS_FAILED })
                return Result.failure()
            }
            videoPhaseSkipped = true
        }
        val isHls = PlaylistUtils.isHlsUrl(sourceUrl)
        val chatRangeKnown = !offlineVideo.clipId.isNullOrBlank() ||
            (offlineVideo.sourceStartPosition != null && offlineVideo.duration != null)
        if (videoPhaseSkipped && (chatRangeKnown || !isHls)) {
            startChatJobSafely(offlineVideo.downloadPath!!, forceChatRedownload)
        } else if (isHls) {
            val path = offlineVideo.downloadPath!!
            val from = offlineVideo.fromTime ?: 0L
            val to = offlineVideo.toTime
            val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { ownedChatScope = it }
            val isShared = path.toUri().scheme == ContentResolver.SCHEME_CONTENT
            var playlistUrl = sourceUrl
            var playlist = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7 &&
                    http is HttpEngine -> {
                    val response = NetworkUtils.downloadHttpEngine(http, sourceUrl, cronetExecutor)
                    response.second.inputStream().use {
                        PlaylistUtils.parseMediaPlaylist(it)
                    }
                }
                cronet != null -> {
                    val response = NetworkUtils.downloadCronet(cronet, sourceUrl, cronetExecutor).second
                    response.inputStream().use {
                        PlaylistUtils.parseMediaPlaylist(it)
                    }
                }
                else -> {
                    okHttpClient.newCall(Request.Builder().url(sourceUrl).build()).execute().use { response ->
                        response.body.byteStream().use {
                            PlaylistUtils.parseMediaPlaylist(it)
                        }
                    }
                }
            }
            if (playlist.segments.isEmpty()) {
                playlistUrl = checkNotNull(getFirstVariantPlaylistUrl(networkLibrary, sourceUrl)) { "No downloadable playlist variant" }
                val playlistText = checkNotNull(playerRepository.loadTextFromUrl(networkLibrary, playlistUrl)) { "Cannot load playlist variant" }
                playlist = playlistText.byteInputStream().use { PlaylistUtils.parseMediaPlaylist(it) }
                check(playlist.segments.isNotEmpty()) { "Playlist has no media segments" }
            }
            check(!playlist.encrypted) { "Encrypted HLS downloads are unsupported" }
            val targetDuration = playlist.targetDuration * 1000L
            var totalDuration = 0L
            val size = playlist.segments.size
            val relativeStartTimes = ArrayList<Long>(size)
            val durations = ArrayList<Long>(size)
            var relativeTime = 0L
            playlist.segments.forEach {
                val duration = (it.duration * 1000f).toLong()
                durations.add(duration)
                totalDuration += duration
                relativeStartTimes.add(relativeTime)
                relativeTime += duration
            }
            val fromIndex = if (from == 0L) {
                0
            } else {
                val min = from - targetDuration
                relativeStartTimes.binarySearch(comparison = { time ->
                    when {
                        time > from -> 1
                        time < min -> -1
                        else -> 0
                    }
                }).let { if (it < 0) -it - 1 else it }.coerceIn(0, size - 1)
            }
            val toIndex = if (to == null || to in relativeStartTimes.last()..totalDuration) {
                size - 1
            } else {
                val max = to + targetDuration
                relativeStartTimes.binarySearch(comparison = { time ->
                    when {
                        time > max -> 1
                        time < to -> -1
                        else -> 0
                    }
                }).let { if (it < 0) -it - 1 else it }.coerceIn(fromIndex, size - 1)
            }
            if (!chatRangeKnown) {
                val chatStartPosition = relativeStartTimes[fromIndex]
                offlineRepository.updateSourceRange(offlineVideo.apply {
                    sourceStartPosition = chatStartPosition
                    duration = relativeStartTimes[toIndex] + durations[toIndex] - chatStartPosition - 1000L
                })
            }
            val resolvedCount = toIndex - fromIndex + 1
            var resetSingleFile = false
            // Single-file resumes use byte offsets. Playlist resumes verify the
            // saved segment files below before trusting any progress.
            val resumeUrl = offlineVideo.url.takeUnless { videoPhaseSkipped }
            if (!resumeUrl.isNullOrBlank() && !DownloadStorage.isPlaylist(context, resumeUrl)) {
                if (offlineVideo.playlistToFile) {
                    // Finalized rows (completed download, conversion, move, or import)
                    // carry counters that no longer describe the file, so the output
                    // itself decides whether the video phase can be skipped.
                    val outputIntact = DownloadStorage.isOutputIntact(context, resumeUrl)
                    when {
                        preRunStatus == OfflineVideo.STATUS_DOWNLOADED -> {
                            if (outputIntact) {
                                videoPhaseSkipped = true
                            } else {
                                resetSingleFile = true
                            }
                        }
                        offlineVideo.progress > offlineVideo.maxProgress -> {
                            // Legacy inflated counter on an interrupted row (issue #150):
                            // the offset no longer maps to any playlist, so rebuild.
                            resetSingleFile = true
                        }
                        else -> {
                            // Interrupted download: resume only when the stored counters
                            // and the local file match the freshly resolved playlist.
                            val fileLength = runCatching {
                                if (isShared) {
                                    context.contentResolver.openFileDescriptor(resumeUrl.toUri(), "r")?.use { it.statSize } ?: -1L
                                } else {
                                    File(resumeUrl).length()
                                }
                            }.getOrDefault(-1L)
                            if (offlineVideo.maxProgress != resolvedCount ||
                                offlineVideo.progress < 0 ||
                                (offlineVideo.progress > 0 && offlineVideo.bytes <= 0L) ||
                                (playlist.initSegmentUri != null && offlineVideo.bytes <= 0L) ||
                                fileLength < 0L ||
                                fileLength < offlineVideo.bytes
                            ) {
                                resetSingleFile = true
                            }
                        }
                    }
                    if (resetSingleFile) {
                        // Zero the counters before remainingSegments derives the resume
                        // offset from them and before the file is truncated. Both must be
                        // persisted atomically — updateVideoPlaylist does not write the
                        // progress column, and a crash mid-reset must leave a state the
                        // next run classifies as reset again, not as a consistent resume.
                        offlineVideo.progress = 0
                        offlineVideo.bytes = 0L
                        offlineRepository.updateVideoProgress(offlineVideo)
                    }
                } else {
                    if (!DownloadStorage.isOutputIntact(context, resumeUrl)) {
                        DiagnosticLogger.e("VideoDownloadWorker", "Resume refused: converted video file is missing")
                        offlineRepository.updateStatus(offlineVideo.apply { status = OfflineVideo.STATUS_FAILED })
                        return Result.failure()
                    }
                    videoPhaseSkipped = true
                }
            }
            val urlPath = playlistUrl
            val selectedSegments = playlist.segments.subList(fromIndex, toIndex + 1)
                .map { it.copy(uri = it.uri.replace("-unmuted", "-muted")) }
            val concurrency = context.prefs().getInt(AppConstants.DOWNLOAD_CONCURRENT_LIMIT, 10).coerceIn(1, 32)
            val count = MutableStateFlow(0)
            videoOutputTouched = !videoPhaseSkipped
            val savedCount = offlineVideo.progress.coerceIn(0, selectedSegments.size)
            // Start history alongside the first segment, after playlist and resume checks.
            // join() also starts a lazy job when only chat remains.
            val chatJob = chatScope.launch(start = CoroutineStart.LAZY) {
                startChatJobSafely(path, forceChatRedownload)
            }
            if (!videoPhaseSkipped && offlineVideo.playlistToFile) {
                val remainingSegments = selectedSegments.subList(savedCount, selectedSegments.size)
                val videoFileUri = if (!offlineVideo.url.isNullOrBlank()) {
                    var fileUri = offlineVideo.url!!
                    if (resetSingleFile) {
                        // Rebuild from scratch: the stored counters or file could not be
                        // matched against the freshly resolved playlist, so resuming from
                        // them would append a mismatched tail onto a mismatched prefix.
                        if (isShared) {
                            // A reset discards the old content, so never reuse the stored
                            // URI: MediaProvider can answer open("rw") on a deleted
                            // document with an invisible resurrected file, leaving the
                            // rebuild complete but unreadable. Find-or-create a fresh
                            // document and truncate the returned one instead.
                            val ext = remainingSegments.first().uri.substringAfterLast(".").substringBefore("?").takeIf { it.isNotBlank() } ?: "mp4"
                            val fileName = DownloadStorage.singleFileNameFor(offlineVideo, ext)
                            val dirDoc = DownloadStorage.containerDoc(context, path.toUri(), offlineVideo)
                            fileUri = SafStorageUtils.getOrCreateFileInDir(dirDoc, fileName, singleFileMime(ext)).toString()
                            openDownloadOutput(fileUri, isShared).close()
                        } else {
                            FileOutputStream(fileUri, true).use { output ->
                                output.channel.truncate(0L)
                            }
                        }
                        val resetInitBytes = playlist.initSegmentUri?.let {
                            downloadInitSegment(networkLibrary, urlPath, it, fileUri, isShared)
                        } ?: 0L
                        offlineVideo.bytes = resetInitBytes
                        offlineRepository.updateVideoPlaylist(offlineVideo.apply {
                            url = fileUri
                            duration = (relativeStartTimes[toIndex] + durations[toIndex] - relativeStartTimes[fromIndex]) - 1000L
                            sourceStartPosition = relativeStartTimes[fromIndex]
                            maxProgress = resolvedCount
                        })
                    } else if (isShared) {
                        context.contentResolver.openFileDescriptor(fileUri.toUri(), "rw")!!.use {
                            FileOutputStream(it.fileDescriptor).use { output ->
                                output.channel.truncate(offlineVideo.bytes)
                            }
                        }
                    } else {
                        FileOutputStream(fileUri, true).use { output ->
                            output.channel.truncate(offlineVideo.bytes)
                        }
                    }
                    fileUri
                } else {
                    val ext = remainingSegments.first().uri.substringAfterLast(".").substringBefore("?").takeIf { it.isNotBlank() } ?: "mp4"
                    val fileName = DownloadStorage.singleFileNameFor(offlineVideo, ext)
                    val fileUri = if (isShared) {
                        val dirDoc = DownloadStorage.containerDoc(context, path.toUri(), offlineVideo)
                        SafStorageUtils.getOrCreateFileInDir(dirDoc, fileName, singleFileMime(ext)).toString()
                    } else {
                        val dir = DownloadStorage.containerFile(path, offlineVideo)
                        "$dir${File.separator}$fileName"
                    }
                    val startPosition = relativeStartTimes[fromIndex]
                    val initSegmentBytes = playlist.initSegmentUri?.let {
                        downloadInitSegment(networkLibrary, urlPath, it, fileUri, isShared)
                    }
                    offlineRepository.updateVideoPlaylist(offlineVideo.apply {
                        url = fileUri
                        duration = (relativeStartTimes[toIndex] + durations[toIndex] - startPosition) - 1000L
                        sourceStartPosition = startPosition
                        maxProgress = toIndex - fromIndex + 1
                        initSegmentBytes?.let { bytes += it }
                    })
                    fileUri
                }
                coroutineScope {
                    clearStaleDownloadSegments(context.cacheDir)
                    val stagingRunToken = System.nanoTime()
                    downloadSegments(remainingSegments, concurrency) { id, segment ->
                        if (id == 0) chatJob.start()
                        // Download to a staging file first, then append in write
                        // order. Waiting for the write turn while holding the open
                        // network response buffers every in-flight stream in memory
                        // and OOMs the process on long VODs; staging keeps the
                        // configured thread count fully parallel with disk, not
                        // RAM, absorbing out-of-order completions.
                        val stagingName = "$STAGING_FILE_PREFIX${stagingRunToken}_$id$STAGING_FILE_SUFFIX"
                        val stagingFile = File(context.cacheDir, stagingName)
                        try {
                            val segmentTargetUrl = resolveSegmentUrl(urlPath, segment.uri)
                            val status = stagingFile.outputStream().use { output ->
                                downloadAsset(networkLibrary, segmentTargetUrl, output,
                                    range = segmentRangeHeader(segment), cancelCallOnCancellation = true).first
                            }
                            val rangeLength = segment.byteRangeLength
                            val rangeStart = if (status == 206) 0L else segment.byteRangeStart ?: 0L
                            if (rangeLength != null) {
                                require(rangeLength > 0 && rangeStart >= 0 && rangeStart <= stagingFile.length() &&
                                    rangeLength <= stagingFile.length() - rangeStart) { "Incomplete HLS byte range" }
                            }
                            val stagedBytes = rangeLength ?: stagingFile.length()
                            count.first { turn -> turn == id }
                            // A vanished staging file means the cache was trimmed or a
                            // sibling run reclaimed it; fail loudly instead of silently
                            // writing a download with a hole in the byte stream.
                            check(stagingFile.exists()) {
                                "Staging file for segment $id disappeared before it could be appended"
                            }
                            // An empty 2xx body is a broken response, not a zero-length
                            // segment: appending nothing while counting progress would
                            // finalize a file with holes in the byte stream.
                            check(stagingFile.length() > 0L) {
                                "Empty response for segment ${segment.uri}"
                            }
                            val outputStream = if (isShared) {
                                context.contentResolver.openOutputStream(videoFileUri.toUri(), "wa")!!
                            } else {
                                FileOutputStream(videoFileUri, true)
                            }
                            outputStream.use { stream ->
                                stagingFile.inputStream().use { input -> copySegmentStream(input, stream, status, segment) }
                            }
                            offlineRepository.updateVideoProgress(offlineVideo.apply {
                                bytes += stagedBytes
                                progress += 1
                            })
                        } finally {
                            stagingFile.delete()
                        }
                        count.update { it + 1 }
                        updateDownloadNotification()
                    }
                }
            } else if (!videoPhaseSkipped) {
                val assetNames = (selectedSegments.map { it.uri } + listOfNotNull(playlist.initSegmentUri))
                    .distinct().associateWith(PlaylistUtils::assetFileName)
                val dirDoc = if (isShared) DownloadStorage.containerDoc(context, path.toUri(), offlineVideo) else null
                val directory = if (!isShared) DownloadStorage.containerFile(path, offlineVideo).apply { mkdirs() } else null
                val existingDocuments = dirDoc?.listFiles()?.associateBy { it.name }.orEmpty()
                val assetTargets = assetNames.mapValues { (_, name) ->
                    if (dirDoc != null) {
                        val mimeType = if (name.endsWith(".mp4") || name.endsWith(".m4s")) "video/mp4" else "video/mp2t"
                        (existingDocuments[name] ?: dirDoc.createFile(mimeType, name)
                            ?: throw IOException("Cannot create download asset $name")).uri.toString()
                    } else File(directory!!, name).path
                }
                val savedPlaylist = offlineVideo.url
                val playlistFileUri = if (savedPlaylist != null &&
                    (dirDoc == null || existingDocuments.values.any { it.uri.toString() == savedPlaylist })) {
                    savedPlaylist
                } else if (dirDoc != null) {
                    SafStorageUtils.getOrCreateFileInDir(dirDoc, "${offlineVideo.downloadDate}.m3u8", "application/x-mpegURL").toString()
                } else File(directory!!, "${offlineVideo.downloadDate}.m3u8").path
                fun localReference(uri: String): String = if (isShared) assetTargets.getValue(uri) else assetNames.getValue(uri)
                val localPlaylist = playlist.copy(
                    initSegmentUri = playlist.initSegmentUri?.let(::localReference),
                    segments = selectedSegments.map { it.copy(uri = localReference(it.uri)) },
                )
                openDownloadOutput(playlistFileUri, isShared).use { PlaylistUtils.writeMediaPlaylist(localPlaylist, it) }
                val savedSegments = selectedSegments.subList(0, savedCount)
                val requiredSizes = PlaylistUtils.requiredAssetSizes(selectedSegments)
                val childSizes = if (dirDoc != null && savedSegments.isNotEmpty()) {
                    DownloadStorage.childDocumentSizes(context, dirDoc.uri)
                } else emptyMap()
                val verifiedAssets = savedSegments.asSequence().map { it.uri }.distinct().filterIndexed { index, uri ->
                    val sizes = if (index == 0) emptyMap() else childSizes
                    DownloadStorage.isAssetReadable(context, assetTargets.getValue(uri), requiredSizes[uri] ?: 1L, sizes)
                }.toSet()
                val resumeProgress = savedSegments.asSequence().takeWhile { it.uri in verifiedAssets }.count()
                if (offlineVideo.progress != resumeProgress) {
                    offlineRepository.updateProgress(offlineVideo.apply { progress = resumeProgress })
                }
                val startPosition = relativeStartTimes[fromIndex]
                offlineRepository.updateVideoRange(offlineVideo.apply {
                    url = playlistFileUri
                    duration = relativeStartTimes[toIndex] + durations[toIndex] - startPosition - 1000L
                    sourceStartPosition = startPosition
                    maxProgress = toIndex - fromIndex + 1
                })
                val downloadedAssets = ConcurrentHashMap.newKeySet<String>().apply { addAll(verifiedAssets) }
                playlist.initSegmentUri?.let { uri ->
                    openDownloadOutput(assetTargets.getValue(uri), isShared).use { output ->
                        downloadAsset(networkLibrary, resolveSegmentUrl(urlPath, uri), output)
                    }
                    downloadedAssets.add(uri)
                }
                val assetLocks = assetNames.keys.associateWith { Mutex() }
                downloadSegments(selectedSegments.subList(resumeProgress, selectedSegments.size), concurrency) { id, segment ->
                    if (id == 0) chatJob.start()
                    assetLocks.getValue(segment.uri).withLock {
                        if (segment.uri !in downloadedAssets) {
                            val target = assetTargets.getValue(segment.uri)
                            openDownloadOutput(target, isShared).use { output ->
                                downloadAsset(networkLibrary, resolveSegmentUrl(urlPath, segment.uri), output)
                            }
                            downloadedAssets.add(segment.uri)
                        }
                    }
                    count.first { it == id }
                    offlineRepository.updateProgress(offlineVideo.apply { progress += 1 })
                    count.update { it + 1 }
                    updateDownloadNotification()
                }
            }
            chatJob.join()

        } else {
            val path = offlineVideo.downloadPath!!
            val isShared = path.toUri().scheme == ContentResolver.SCHEME_CONTENT
            val chatPrerequisitesReady = !offlineVideo.clipId.isNullOrBlank() ||
                (offlineVideo.sourceStartPosition != null && offlineVideo.duration != null)
            val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { ownedChatScope = it }
            val earlyChatJob = if (chatPrerequisitesReady) {
                chatScope.launch {
                    startChatJobSafely(path, forceChatRedownload)
                }
            } else null
            val existingUrl = offlineVideo.url
            val outputIntact = DownloadStorage.isOutputIntact(context, existingUrl)
            val videoFileUri = if (!existingUrl.isNullOrBlank() && (!isShared || outputIntact)) {
                existingUrl
            } else {
                videoOutputTouched = true
                val fileName = DownloadStorage.singleFileNameFor(
                    offlineVideo,
                    if (!offlineVideo.clipId.isNullOrBlank()) "mp4" else "mp4"
                ).let {
                    // Preserve clip naming uniqueness while using sanitized titles.
                    if (!offlineVideo.clipId.isNullOrBlank() && !it.contains(offlineVideo.clipId!!)) {
                        "${DownloadStorage.sanitizeSegment(offlineVideo.clipId, "clip")}_${it}"
                    } else it
                }
                val fileUri = if (isShared) {
                    val dirDoc = DownloadStorage.containerDoc(context, path.toUri(), offlineVideo)
                    SafStorageUtils.getOrCreateFileInDir(dirDoc, fileName, "video/mp4").toString()
                } else {
                    val dir = DownloadStorage.containerFile(path, offlineVideo)
                    "$dir${File.separator}$fileName"
                }
                offlineRepository.updateUrl(offlineVideo.apply {
                    url = fileUri
                })
                fileUri
            }
            if (offlineVideo.progress != offlineVideo.maxProgress || !outputIntact) {
                videoOutputTouched = true
                offlineRepository.updateVideoProgress(offlineVideo.apply {
                    progress = 0
                    bytes = 0L
                })
                openDownloadOutput(videoFileUri, isShared).use { output ->
                    downloadAsset(networkLibrary, sourceUrl, output, reportProgress = true)
                }
                offlineRepository.updateProgress(offlineVideo.apply { progress = offlineVideo.maxProgress })
                setForegroundOrNotify(createForegroundInfo())
            }
            earlyChatJob?.join() ?: startChatJobSafely(path, forceChatRedownload)

        }
        // Both the video jobs and the chat job have joined above, so neither can
        // progress anymore: a completed video is final even if the chat walk ended
        // early (the force-chat-redownload flow can repair chat). Basing the status
        // on chat progress here would stick the item at "DOWNLOADING: 100%" forever.
        // A skipped video phase is a finalized row (converted/imported/complete) whose
        // counters may not match the freshly resolved playlist — still complete.
        // Verify the saved output after the chat phase too, since a file or
        // segment could disappear while chat was being downloaded.
        val outputReady = DownloadStorage.isOutputIntact(context, offlineVideo.url)
        if ((offlineVideo.progress == offlineVideo.maxProgress || videoPhaseSkipped) && outputReady) {
            offlineRepository.updateStatus(offlineVideo.apply { status = OfflineVideo.STATUS_DOWNLOADED })
            val _ = runCatching {
                val infoJson = DownloadStorage.buildInfoJson(offlineVideo, context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown")
                val urlStr = offlineVideo.url
                if (!urlStr.isNullOrBlank()) {
                    if (DownloadStorage.isContentUri(urlStr)) {
                        // Write next to the video, never into a freshly ensured container:
                        // legacy flat rows must not sprout orphan subfolders.
                        val container = DownloadStorage.containerOfUrl(urlStr, offlineVideo.downloadPath)
                        val parentUri = runCatching { (container ?: offlineVideo.downloadPath)?.toUri() }.getOrNull()
                        if (parentUri != null && parentUri.scheme == ContentResolver.SCHEME_CONTENT) {
                            val _ = runCatching {
                                val treeUri = offlineVideo.downloadPath!!.toUri()
                                val target = DownloadStorage.findFileInDir(
                                    context, treeUri, parentUri, DownloadStorage.INFO_FILE_NAME
                                ) ?: android.provider.DocumentsContract.createDocument(
                                    context.contentResolver, parentUri, "application/json", DownloadStorage.INFO_FILE_NAME
                                )
                                target?.let { uri ->
                                    context.contentResolver.openOutputStream(uri, "wt")?.use {
                                        it.write(infoJson.toByteArray())
                                    }
                                }
                            }
                        }
                    } else {
                        val parent = runCatching { File(urlStr).parentFile }.getOrNull()
                        if (parent != null) {
                            DownloadStorage.writeInfoJsonToDir(parent, infoJson)
                            DownloadStorage.scanFileIfPublic(context, urlStr)
                        }
                    }
                }
            }
            val notification = NotificationCompat.Builder(context, context.getString(R.string.notification_downloads_channel_id)).apply {
                setGroup(GROUP_KEY)
                setContentTitle(ContextCompat.getString(context, R.string.downloaded))
                setContentText(offlineVideo.name)
                setSmallIcon(android.R.drawable.stat_sys_download_done)
                setAutoCancel(true)
                setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        -offlineVideo.id,
                        Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            action = MainActivity.INTENT_OPEN_DOWNLOADED_VIDEO
                            putExtra(MainActivity.KEY_OFFLINE_VIDEO_ID, offlineVideo.id)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }.build()
            notificationManager.notify(-offlineVideo.id, notification)
        } else {
            // The counter ended off the freshly resolved range: surface a repairable
            // state instead of declaring a broken download complete.
            offlineRepository.updateStatus(offlineVideo.apply { status = OfflineVideo.STATUS_FAILED })
            return Result.failure()
        }
        return Result.success()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    val completedIntact = !videoOutputTouched &&
                        (preRunStatus == OfflineVideo.STATUS_DOWNLOADED || forceChatRedownload ||
                            (offlineVideo.maxProgress > 0 && offlineVideo.progress == offlineVideo.maxProgress)) &&
                        DownloadStorage.isOutputIntact(context, offlineVideo.url)
                    offlineRepository.updateStatus(offlineVideo.apply {
                        status = when {
                            completedIntact -> OfflineVideo.STATUS_DOWNLOADED
                            isStopped && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                stopReason != WorkInfo.STOP_REASON_CANCELLED_BY_APP -> OfflineVideo.STATUS_QUEUED
                            else -> OfflineVideo.STATUS_PAUSED
                        }
                    })
                }
            }
            throw e
        } catch (e: Throwable) {
            Log.e("VideoDownloadWorker", "Video download failed: ${e.message}", e)
            DiagnosticLogger.e("VideoDownloadWorker", "Video download failed: ${e.message}", e)
            val _ = runCatching {
                // A run that failed before the video phase touched anything (e.g. an
                // expired source playlist during a chat repair) must not downgrade a
                // completed row: with all segments counted and the output intact,
                // the download is still exactly what the user saved.
                val completedIntact = !videoOutputTouched &&
                    (preRunStatus == OfflineVideo.STATUS_DOWNLOADED || forceChatRedownload ||
                        (offlineVideo.maxProgress > 0 && offlineVideo.progress == offlineVideo.maxProgress)) &&
                    DownloadStorage.isOutputIntact(context, offlineVideo.url)
                offlineRepository.updateStatus(offlineVideo.apply {
                    status = if (completedIntact) OfflineVideo.STATUS_DOWNLOADED else OfflineVideo.STATUS_FAILED
                })
            }
            return Result.failure()
        } finally {
            withContext(NonCancellable) {
                val job = ownedChatScope?.coroutineContext?.get(Job)
                if (job?.children?.any { it.isActive } == true) delay(2_000L)
                job?.cancel()
                job?.join()
            }
        }
    }

    // Per-chain collection for the parallel chat history walk; merged after join.
    private class ChatWalkResult {
        val comments = mutableListOf<JsonObject>()
        val badgePairs = linkedSetOf<Pair<String, String>>()
        val emoteIds = linkedSetOf<String>()
        var pages = 0
    }

    // Chat failures must neither fail the video download nor leave it stuck in
    // STATUS_DOWNLOADING; the force-chat-redownload flow can repair chat later.
    private suspend fun startChatJobSafely(path: String, forceChatRedownload: Boolean) {
        var staged: String? = null
        try {
            startChatJob(path, forceChatRedownload) { staged = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChatUnavailable) {
            recordChatFailure(e, OfflineVideo.CHAT_UNAVAILABLE)
        } catch (e: Exception) {
            recordChatFailure(e, OfflineVideo.CHAT_FAILED)
        } finally {
            staged?.takeIf { it != offlineVideo.chatUrl }?.let(::removeChatOutput)
        }
    }

    private suspend fun recordChatFailure(error: Exception, status: Int) {
        if (!currentCoroutineContext().isActive || isStopped) {
            throw CancellationException("chat job cancelled", error)
        }
        Log.e("VideoDownloadWorker", "chat download failed", error)
        if (status == OfflineVideo.CHAT_UNAVAILABLE) {
            ChatPageCheckpoint.directory(context.noBackupFilesDir, offlineVideo.id).deleteRecursively()
        }
        offlineRepository.updateChatProgress(offlineVideo.apply { chatProgress = status })
    }

    private class ChatUnavailable : IOException()

    private fun <T : Any> T?.requireChatData(): T = this ?: throw ChatUnavailable()

    private suspend fun startChatJob(path: String, forceChatRedownload: Boolean, onCreated: (String) -> Unit) {
        if (forceChatRedownload || (offlineVideo.downloadChat && offlineVideo.chatProgress < offlineVideo.maxChatProgress)) {
            val isClip = !offlineVideo.clipId.isNullOrBlank()
            // Clips resolve their real-time start from the playlist (same as live
            // playback); VODs use the stored source position.
            val clipStartMs: Long? = if (isClip) {
                runCatching {
                    offlineVideo.sourceUrl?.takeIf { PlaylistUtils.isHlsUrl(it) }
                        ?.let { kickRepository.getClipPlaylistStartTimeMs(it) }
                        ?: kickRepository.getClip(offlineVideo.clipId ?: offlineVideo.videoId ?: return@runCatching null)?.let { clip ->
                            clip.clipUrl?.let { kickRepository.getClipPlaylistStartTimeMs(it) }
                                ?: clip.replayStartTime?.let { KickApiHelper.parseIso8601DateUTC(it) }
                        }
                }.getOrNull()
            } else null
            val videoId: String = (if (isClip) {
                (offlineVideo.clipId ?: offlineVideo.videoId).takeIf { !it.isNullOrBlank() && clipStartMs != null }
            } else {
                offlineVideo.videoId.takeIf { !it.isNullOrBlank() }
            }).requireChatData()
            val startPosition: Long = if (isClip) 0L else offlineVideo.sourceStartPosition.requireChatData()
            val duration: Long = if (isClip) {
                offlineVideo.duration?.takeIf { it > 0 } ?: 300_000L
            } else {
                offlineVideo.duration.requireChatData()
            }
            videoId.let {
                val isShared = path.toUri().scheme == ContentResolver.SCHEME_CONTENT
                val startTimeSeconds = (startPosition / 1000).toInt()
                val historyStartSeconds = if (isClip) startTimeSeconds - 60 else startTimeSeconds
                val requestedDurationSeconds = offlineVideo.fromTime?.let { from ->
                    offlineVideo.toTime?.let { to -> ((to - from).coerceAtLeast(0L) / 1000L).toInt() }
                } ?: 0
                val durationSeconds = maxOf((duration / 1000).toInt(), requestedDurationSeconds, 2)
                val requestedEndTimeSeconds = offlineVideo.toTime?.let { (it / 1000L).toInt() } ?: 0
                val endTimeSeconds = maxOf(startTimeSeconds + durationSeconds, requestedEndTimeSeconds + 120)
                val stem = DownloadStorage.sanitizeSegment(videoId, "video") +
                    DownloadStorage.sanitizeSegment(offlineVideo.quality.orEmpty(), "") + offlineVideo.downloadDate
                val fileName = stem + "_" + UUID.randomUUID() + "_chat.json"
                val savedChatEmotes = hashSetOf<String>()
                val savedBadges = hashSetOf<Pair<String, String>>()
                val existingChatFileUri = offlineVideo.chatUrl
                val container = offlineVideo.url?.let { DownloadStorage.containerOfUrl(it, path) }
                val fileUri = if (isShared) {
                    val parent = container?.takeIf { it != path }?.toUri()
                        ?: DownloadStorage.containerDoc(context, path.toUri(), offlineVideo).uri
                    checkNotNull(android.provider.DocumentsContract.createDocument(context.contentResolver, parent, "application/json", fileName)) {
                        "Could not create chat file"
                    }.toString()
                } else {
                    val parent = container?.let(::File) ?: DownloadStorage.containerFile(path, offlineVideo)
                    parent.mkdirs()
                    File(parent, fileName).also { check(it.createNewFile()) }.absolutePath
                }
                check(fileUri != existingChatFileUri)
                onCreated(fileUri)
                offlineVideo.maxChatProgress = durationSeconds
                offlineRepository.updateChatTotal(offlineVideo)
                val downloadEmotes = offlineVideo.downloadChatEmotes
                val networkLibrary = context.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
                val http = NetworkUtils.resolveHttpEngine(networkLibrary, httpEngine)
                val cronet = NetworkUtils.resolveCronetEngine(networkLibrary, cronetEngine)
                val kickWebHeaders = KickApiHelper.getKickWebHeaders(context, true)
                val kickPublicApiHeaders = KickApiHelper.getKickWebHeaders(context)
                val emoteQuality = context.prefs().getString(AppConstants.CHAT_IMAGE_QUALITY, "4") ?: "4"
                val useWebp = context.prefs().getBoolean(AppConstants.CHAT_USE_WEBP, true)
                val channelId = offlineVideo.channelId
                val channelLogin = offlineVideo.channelLogin
                val checkpoints = ChatPageCheckpoint.directory(context.noBackupFilesDir, offlineVideo.id)
                val destination = if (isShared) {
                    checkNotNull(context.contentResolver.openOutputStream(fileUri.toUri(), "w")) { "Cannot write chat" }
                } else {
                    FileOutputStream(fileUri, false)
                }
                // Count the actual UTF-8 bytes, including JSON escaping and downloaded images.
                val output = object : FilterOutputStream(destination) {
                    var written = 0L

                    override fun write(value: Int) {
                        out.write(value)
                        written++
                    }

                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        out.write(bytes, offset, length)
                        written += length
                    }
                }
                output.bufferedWriter().use { fileWriter ->
                    JsonWriter(fileWriter).use { writer ->
                        writer.beginObject()
                        writer.name("video")
                        writer.beginObject()
                        writer.name("id").value(videoId)
                        offlineVideo.name?.let { value -> writer.name("title").value(value) }
                        offlineVideo.uploadDate?.let { value -> writer.name("uploadDate").value(value) }
                        offlineVideo.channelId?.let { value -> writer.name("channelId").value(value) }
                        offlineVideo.channelLogin?.let { value -> writer.name("channelLogin").value(value) }
                        offlineVideo.channelName?.let { value -> writer.name("channelName").value(value) }
                        offlineVideo.gameId?.let { value -> writer.name("gameId").value(value) }
                        offlineVideo.gameSlug?.let { value -> writer.name("gameSlug").value(value) }
                        offlineVideo.gameName?.let { value -> writer.name("gameName").value(value) }
                        writer.endObject()
                        writer.name("startTime").value(startTimeSeconds)
                        val downloadedComments = mutableListOf<JsonObject>()
                        // Prefetch channel metadata and badge catalog so subscriber, founder,
                        // and channel-specific badges resolve their image URLs properly.
                        channelLogin?.takeIf { it.isNotBlank() }?.let { login ->
                            val _ = runCatching {
                                val channel = kickRepository.getChannel(login, prefetchBadgeCatalog = false)
                                kickRepository.cacheKickBadgeUrls(channel)
                                kickRepository.prefetchKickBadgeCatalog(channel)
                            }
                        }

                        // web.kick.com/api/v1/chat/{id}/history uses the chatroom's `channel_id`
                        // field — NOT the chatroom's own `id` nor the user/channel ID stored
                        // on the video. getChatHistoryId fetches this specifically.
                        val chatSourceId = channelLogin
                            ?.takeIf { it.isNotBlank() }
                            ?.let { kickRepository.getChatHistoryId(it) }
                            ?: channelId?.takeIf { it.isNotBlank() }
                            ?: throw ChatUnavailable()
                        val actualStartTimeMs = (if (isClip) clipStartMs else offlineVideo.uploadDate) ?: 0L
                        val writtenMessageIds = mutableSetOf<String>()
                        // Parallel backward cursor walks: the history API caps pages at 25
                        // messages and each cursor depends on the previous response, so the
                        // range is split into slices walked backward concurrently. Chains
                        // only collect data; DB progress runs on a poller and the catalogs
                        // plus file writing happen after the chains join.
                        val walkChains = 4
                        val sliceDurationSeconds = ((endTimeSeconds - historyStartSeconds) + walkChains - 1) / walkChains
                        val sliceStartsSec = IntArray(walkChains) { historyStartSeconds + it * sliceDurationSeconds }
                        val sliceEndsSec = IntArray(walkChains) { minOf(sliceStartsSec[it] + sliceDurationSeconds, endTimeSeconds) }
                        // Per-chain oldest offset reached; progress sums per-slice coverage
                        // (a global minimum would credit unsliced ranges as done instantly).
                        val chainOldest = AtomicIntegerArray(walkChains).apply {
                            (0 until walkChains).forEach { set(it, sliceEndsSec[it]) }
                        }
                        val chatBadgesList = mutableListOf<ChatBadge>()
                        val chatEmotesList = mutableListOf<ChatEmote>()

                        checkpoints.mkdirs()
                        suspend fun walkChain(chain: Int, checkpoint: ChatPageCheckpoint): ChatWalkResult {
                            val sliceStartSec = sliceStartsSec[chain]
                            val sliceEndSec = sliceEndsSec[chain]
                            val result = ChatWalkResult()
                            var cursor: String? = ((actualStartTimeMs + sliceEndSec * 1000L) * 1000L).toString()
                            val seenCursors = mutableSetOf<String>()
                            val seenPageMessageIds = mutableSetOf<String>()
                            val commentIds = mutableSetOf<String>()
                            var previousOldest = Long.MAX_VALUE
                            var lastPageSize = 0
                            while (true) {
                                ensureDownloadRunning()
                                val requestCursor = cursor
                                if (requestCursor == null) break
                                if (!seenCursors.add(requestCursor)) {
                                    if (lastPageSize < 25) break
                                    throw IOException("Repeated chat cursor")
                                }
                                currentCoroutineContext().ensureActive()
                                val response = checkpoint.next {
                                    kickRepository.getChatHistory(chatSourceId, requestCursor, requestCursor, requireCompletePage = true)
                                }
                                val messages = response.messages
                                lastPageSize = messages.size
                                result.pages += 1
                                if (messages.isEmpty()) break
                                var sawAnyNewMessage = false
                                for (message in messages) {
                                    val msgKey = message.id ?: "kick:${message.hashCode()}"
                                    if (seenPageMessageIds.add(msgKey)) sawAnyNewMessage = true
                                }
                                val messageObjects = messages.mapNotNull { message ->
                                    val offsetSeconds = getKickChatOffsetSeconds(message, actualStartTimeMs)
                                        ?: return@mapNotNull null
                                    if (offsetSeconds !in historyStartSeconds..endTimeSeconds) {
                                        return@mapNotNull null
                                    }
                                    if (!commentIds.add(message.id ?: "kick:${message.hashCode()}")) {
                                        return@mapNotNull null
                                    }
                                    createKickChatCommentJson(message, actualStartTimeMs, result, downloadEmotes)
                                }
                                result.comments.addAll(messageObjects)
                                // Multiple pages can fall in one second in a busy chat; measure progress
                                // across all messages on the page, not only those inside the target slice.
                                val oldest = checkNotNull(messages.mapNotNull { it.createdAt?.let(KickApiHelper::parseIso8601DateUTC) }.minOrNull()) {
                                    "History page without timestamps"
                                }
                                if (oldest > previousOldest || (oldest == previousOldest && !sawAnyNewMessage)) {
                                    throw IOException("History stopped advancing")
                                }
                                previousOldest = oldest
                                val pageOldestOffset = Math.floorDiv(oldest - actualStartTimeMs, 1000L).toInt()
                                chainOldest.updateAndGet(chain) { current -> if (pageOldestOffset < current) pageOldestOffset else current }
                                if (pageOldestOffset < sliceStartSec) {
                                    // Walked past this slice's start; the slice is covered.
                                    break
                                }
                                cursor = response.cursor?.takeIf { it.isNotBlank() }
                            }
                            return result
                        }
                        val chainResults = coroutineScope {
                            val progressJob = launch {
                                while (isActive) {
                                    val seconds = (0 until walkChains).sumOf { i ->
                                        (sliceEndsSec[i] - chainOldest[i]).coerceIn(0, sliceEndsSec[i] - sliceStartsSec[i])
                                    }
                                    val covered = (seconds.toLong() * (durationSeconds - 2) / (endTimeSeconds - historyStartSeconds)).toInt()
                                    if (covered > offlineVideo.chatProgress) {
                                        offlineRepository.updateChatProgress(offlineVideo.apply { chatProgress = covered })
                                    }
                                    delay(400)
                                }
                            }
                            val results = (0 until walkChains).map { chain ->
                                async {
                                    val key = "${offlineVideo.downloadDate}_${actualStartTimeMs}_${sliceStartsSec[chain]}_${sliceEndsSec[chain]}"
                                    ChatPageCheckpoint(File(checkpoints, key)).use { walkChain(chain, it) }
                                }
                            }
                            val done = results.awaitAll()
                            progressJob.cancelAndJoin()
                            done
                        }
                        // Reserve the last step for badges, emotes and the final JSON write.
                        offlineRepository.updateChatProgress(offlineVideo.apply { chatProgress = durationSeconds - 1 })
                        val reachedRangeStart = chainOldest[0] <= sliceStartsSec[0]
                        val pages = chainResults.sumOf { it.pages }
                        // Merge chain results in slice order; boundary overlaps dedupe here.
                        chainResults.forEach { result ->
                            result.comments.forEach { comment ->
                                val id = (comment["id"] as? JsonPrimitive)?.content
                                if (id == null || writtenMessageIds.add(id)) {
                                    downloadedComments.add(comment)
                                }
                            }
                            result.badgePairs.forEach { pair ->
                                if (savedBadges.add(pair)) {
                                    val url = collectedBadgeImageUrls[pair]?.takeIf { url -> url.isNotBlank() }
                                        ?: kickRepository.resolveKickBadgeUrl(pair.first.removePrefix("kick:"), pair.second, chatSourceId)
                                        ?: kickRepository.resolveKickInlineBadgeUrl(pair.first.removePrefix("kick:"), pair.second)
                                    if (!url.isNullOrBlank()) {
                                        chatBadgesList.add(ChatBadge(setId = pair.first, version = pair.second, url1x = url, url2x = url, url3x = url, url4x = url))
                                    }
                                }
                            }
                            result.emoteIds.forEach { emoteId ->
                                if (savedChatEmotes.add(emoteId)) {
                                    chatEmotesList.add(ChatEmote(
                                        id = emoteId,
                                        url1x = "https://files.kick.com/emotes/$emoteId/fullsize",
                                        url2x = "https://files.kick.com/emotes/$emoteId/fullsize",
                                        url3x = "https://files.kick.com/emotes/$emoteId/fullsize",
                                        url4x = "https://files.kick.com/emotes/$emoteId/fullsize"
                                    ))
                                }
                            }
                        }

                        // Emote/badge images are fetched after the walk in parallel chunks —
                        // fetching them inline stalled every page on large images.
                        suspend fun fetchImageBytes(url: String): ByteArray? = try {
                            if (url.startsWith("data:", ignoreCase = true)) {
                                decodeDataUriToByteArray(url)
                            } else when {
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                    SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7 &&
                                    http is HttpEngine -> {
                                    val response = NetworkUtils.downloadHttpEngine(http, url, cronetExecutor)
                                    if (response.first.httpStatusCode in 200..299) response.second else null
                                }
                                cronet != null -> {
                                    val response = NetworkUtils.downloadCronet(cronet, url, cronetExecutor)
                                    if (response.first.httpStatusCode in 200..299) response.second else null
                                }
                                else -> {
                                    okHttpClient.newCall(Request.Builder().url(url).build()).useCancellable { response ->
                                        if (response.isSuccessful) {
                                            response.body.boundedBytes(KickApp.IMAGE_MAX_IN_MEMORY_BYTES)
                                        } else {
                                            null
                                        }
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }

                        suspend fun <T> writeImageArray(name: String, items: List<T>, urlOf: (T) -> String?, writeItem: (T, ByteArray) -> Unit) {
                            val resolvable = items.mapNotNull { item ->
                                urlOf(item)?.takeIf { url -> url.isNotBlank() }?.let { url -> item to url }
                            }
                            if (resolvable.isEmpty()) return
                            writer.name(name)
                            writer.beginArray()
                            resolvable.chunked(6).forEach { chunk ->
                                val responses = coroutineScope {
                                    chunk.map { (_, url) -> async { fetchImageBytes(url) } }.awaitAll()
                                }
                                chunk.forEachIndexed { index, (item, _) ->
                                    val response = responses[index] ?: return@forEachIndexed
                                    writeItem(item, response)
                                }
                            }
                            writer.endArray()
                        }
                        if (downloadEmotes && chatEmotesList.isNotEmpty()) {
                            writeImageArray("chatEmotes", chatEmotesList, { emote ->
                                when (emoteQuality) {
                                    "4" -> emote.url4x ?: emote.url3x ?: emote.url2x ?: emote.url1x
                                    "3" -> emote.url3x ?: emote.url2x ?: emote.url1x
                                    "2" -> emote.url2x ?: emote.url1x
                                    else -> emote.url1x
                                }
                            }) { emote, response ->
                                writer.beginObject()
                                writer.name("data").value(Base64.encodeToString(response, Base64.NO_WRAP or Base64.NO_PADDING))
                                writer.name("id").value(emote.id)
                                writer.endObject()
                            }
                        }
                        if (chatBadgesList.isNotEmpty()) {
                            writeImageArray("ChatBadges", chatBadgesList, { badge ->
                                when (emoteQuality) {
                                    "4" -> badge.url4x ?: badge.url3x ?: badge.url2x ?: badge.url1x
                                    "3" -> badge.url3x ?: badge.url2x ?: badge.url1x
                                    "2" -> badge.url2x ?: badge.url1x
                                    else -> badge.url1x
                                }
                            }) { badge, response ->
                                writer.beginObject()
                                writer.name("data").value(Base64.encodeToString(response, Base64.NO_WRAP or Base64.NO_PADDING))
                                writer.name("setId").value(badge.setId)
                                writer.name("version").value(badge.version)
                                writer.endObject()
                            }
                        }
                        // Badges save whenever chat downloads, not just with the emote toggle.
                        if (!reachedRangeStart) {
                            Log.w(
                                "OfflineChatDownload",
                                "chat walk ended before range start videoId=$videoId chatId=$chatSourceId " +
                                    "start=$startTimeSeconds end=$endTimeSeconds oldest=${chainOldest[0]} " +
                                    "pages=$pages written=${writtenMessageIds.size} progress=${offlineVideo.chatProgress}/${offlineVideo.maxChatProgress}"
                            )
                        }
                        if (downloadedComments.isEmpty()) throw ChatUnavailable()
                        // Backward pages arrive newest-first; restore chronological order.
                        downloadedComments.sortBy { json ->
                            (json["contentOffsetSeconds"] as? JsonPrimitive)?.intOrNull ?: Int.MAX_VALUE
                        }
                        writer.name("comments")
                        writer.beginArray()
                        downloadedComments.forEach { writeJsonElement(null, it, writer) }
                        writer.endArray()
                        writer.endObject()
                    }
                }
                currentCoroutineContext().ensureActive()
                ensureDownloadRunning()
                val completedChatBytes = output.written
                check(completedChatBytes > 0L && DownloadStorage.isAssetReadable(context, fileUri, completedChatBytes)) {
                    "Incomplete chat output"
                }
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    offlineRepository.commitChat(offlineVideo, fileUri, completedChatBytes, durationSeconds)
                    checkpoints.deleteRecursively()
                    // Retire only a generated file alongside this video, never an arbitrary imported chat.
                    if (existingChatFileUri != null && existingChatFileUri != fileUri &&
                        DownloadStorage.containerOfUrl(existingChatFileUri, path) == DownloadStorage.containerOfUrl(fileUri, path)
                    ) {
                        val previousName = if (DownloadStorage.isContentUri(existingChatFileUri)) {
                            existingChatFileUri.toUri().lastPathSegment
                                ?.substringAfterLast('/')
                                ?.substringAfterLast(':')
                        } else {
                            File(existingChatFileUri).name
                        }
                        if (previousName == stem + "_chat.json" ||
                            previousName?.matches(Regex(Regex.escape(stem) + "_[0-9a-f-]{36}_chat[.]json")) == true
                        ) removeChatOutput(existingChatFileUri)
                    }
                }
            }
        }
    }

    private fun writeJsonElement(key: String?, value: JsonElement, writer: JsonWriter) {
        if (key == "__typename" || value is JsonNull) return
        if (key != null) writer.name(key)
        when (value) {
            is JsonObject -> {
                writer.beginObject()
                value.forEach { (name, child) -> writeJsonElement(name, child, writer) }
                writer.endObject()
            }
            is JsonArray -> {
                writer.beginArray()
                value.forEach { writeJsonElement(null, it, writer) }
                writer.endArray()
            }
            is JsonPrimitive -> when {
                value.isString -> writer.value(value.content)
                value.booleanOrNull != null -> writer.value(value.booleanOrNull!!)
                value.longOrNull != null -> writer.value(value.longOrNull!!)
                value.doubleOrNull != null -> writer.value(value.doubleOrNull!!)
                else -> writer.value(value.content)
            }
        }
    }

    private fun formatIso8601Utc(timestampMs: Long): String {
        // Kick's history API requires milliseconds in the timestamp (e.g. 2026-04-30T17:06:00.000Z).
        // Instant.toString() omits fractional seconds when they are zero, so we force the format.
        val instant = Instant.ofEpochMilli(timestampMs)
        val seconds = instant.epochSecond
        val millis = instant.nano / 1_000_000
        val base = Instant.ofEpochSecond(seconds).toString() // e.g. 2026-04-30T17:06:00Z
        return if (base.endsWith("Z")) {
            base.dropLast(1) + "." + millis.toString().padStart(3, '0') + "Z"
        } else {
            base
        }
    }

    internal fun getKickChatOffsetSeconds(message: KickMessage, startTimeMs: Long): Int? {
        val createdAtMs = message.createdAt?.let(KickApiHelper::parseIso8601DateUTC) ?: return null
        return Math.floorDiv(createdAtMs - startTimeMs, 1000L).toInt()
    }

    private fun createKickChatCommentJson(
        message: KickMessage,
        startTimeMs: Long,
        walkResult: ChatWalkResult? = null,
        downloadEmotes: Boolean = false
    ): JsonObject? {
        val offsetSeconds = getKickChatOffsetSeconds(message, startTimeMs) ?: return null
        val chatMessage = kickRepository.toChatMessage(
            message,
            chatScopeId = offlineVideo.channelLogin?.let { "login:$it" } ?: offlineVideo.channelId?.let { "channel:$it" },
        )
        val content = chatMessage.message
            ?: chatMessage.systemMsg
            ?: chatMessage.fullMsg
            ?: message.content
            ?: message.message
            ?: message.text
            ?: message.body
            ?: return null
        val badges = chatMessage.badges.orEmpty()
        badges.forEach { badge ->
            val url = badge.url4x ?: badge.url3x ?: badge.url2x ?: badge.url1x
            if (!url.isNullOrBlank()) {
                collectedBadgeImageUrls.putIfAbsent(Pair(badge.setId, badge.version), url)
            }
            walkResult?.badgePairs?.add(Pair(badge.setId, badge.version))
        }
        if (downloadEmotes && walkResult != null) {
            chatMessage.emotes?.mapNotNullTo(walkResult.emoteIds) { it.id }
        }
        return buildJsonObject {
            put("id", JsonPrimitive(message.id ?: "kick:${message.hashCode()}"))
            put("commenter", buildJsonObject {
                chatMessage.userId?.let { put("id", JsonPrimitive(it)) }
                chatMessage.userLogin?.let { put("login", JsonPrimitive(it)) }
                chatMessage.userName?.let { put("displayName", JsonPrimitive(it)) }
            })
            put("contentOffsetSeconds", JsonPrimitive(offsetSeconds))
            put("message", buildJsonObject {
                put("fragments", buildJsonArray {
                    val emotes = chatMessage.emotes.orEmpty().sortedBy { it.begin }
                    if (emotes.isEmpty()) {
                        add(buildJsonObject {
                            put("text", JsonPrimitive(content))
                        })
                    } else {
                        var lastIndexCp = 0
                        emotes.forEach { emote ->
                            if (emote.begin > lastIndexCp) {
                                val charStart = content.offsetByCodePoints(0, lastIndexCp)
                                val charEnd = content.offsetByCodePoints(0, emote.begin)
                                val textPart = content.substring(charStart, charEnd)
                                if (textPart.isNotEmpty()) {
                                    add(buildJsonObject {
                                        put("text", JsonPrimitive(textPart))
                                    })
                                }
                            }
                            add(buildJsonObject {
                                put("text", JsonPrimitive(emote.name ?: ""))
                                put("emote", buildJsonObject {
                                    put("emoteID", JsonPrimitive(emote.id ?: ""))
                                })
                            })
                            lastIndexCp = emote.end + 1
                        }
                        val totalCp = content.codePointCount(0, content.length)
                        if (lastIndexCp < totalCp) {
                            val charStart = content.offsetByCodePoints(0, lastIndexCp)
                            add(buildJsonObject {
                                put("text", JsonPrimitive(content.substring(charStart)))
                            })
                        }
                    }
                })
                if (badges.isNotEmpty()) {
                    put("userBadges", buildJsonArray {
                        badges.forEach { badge ->
                            add(buildJsonObject {
                                put("setID", JsonPrimitive(badge.setId))
                                put("version", JsonPrimitive(badge.version))
                            })
                        }
                    })
                }
                chatMessage.color?.let { put("userColor", JsonPrimitive(it)) }
            })
        }
    }

    private fun decodeDataUriToByteArray(dataUri: String): ByteArray {
        val commaIndex = dataUri.indexOf(',')
        if (commaIndex == -1) return ByteArray(0)
        val meta = dataUri.substring(0, commaIndex)
        val data = dataUri.substring(commaIndex + 1)
        return if (meta.contains(";base64", ignoreCase = true)) {
            Base64.decode(data, Base64.DEFAULT)
        } else {
            data.toByteArray(Charsets.UTF_8)
        }
    }

    private fun removeChatOutput(url: String) {
        runCatching {
            if (DownloadStorage.isContentUri(url)) {
                android.provider.DocumentsContract.deleteDocument(context.contentResolver, url.toUri())
            } else {
                File(url).delete()
            }
        }.onFailure { Log.w("OfflineChatDownload", "Could not remove chat output", it) }
    }
    private suspend fun updateDownloadNotification(force: Boolean = false) = notificationMutex.withLock {
        val now = SystemClock.elapsedRealtime()
        if (force || now - lastNotificationAt >= 1_000L) {
            lastNotificationAt = now
            notificationManager.notify(offlineVideo.id, createForegroundInfo().notification)
        }
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val channelId = context.getString(R.string.notification_downloads_channel_id)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (notificationManager.getNotificationChannel(channelId) == null) {
                NotificationChannel(channelId, ContextCompat.getString(context, R.string.notification_downloads_channel_title), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    notificationManager.createNotificationChannel(this)
                }
            }
        }
        val notification = NotificationCompat.Builder(context, channelId).apply {
            setGroup(GROUP_KEY)
            setContentTitle(ContextCompat.getString(context, R.string.downloading))
            setContentText(offlineVideo.name)
            setSmallIcon(android.R.drawable.stat_sys_download)
            setProgress(offlineVideo.maxProgress, offlineVideo.progress, false)
            setOngoing(true)
            setContentIntent(
                PendingIntent.getActivity(
                    context,
                    offlineVideo.id,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        action = MainActivity.INTENT_OPEN_DOWNLOADS_TAB
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            addAction(android.R.drawable.ic_delete, ContextCompat.getString(context, R.string.stop), WorkManager.getInstance(context).createCancelPendingIntent(id))
        }.build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(offlineVideo.id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(offlineVideo.id, notification)
        }
    }

    private suspend fun getFirstVariantPlaylistUrl(networkLibrary: String?, masterUrl: String): String? {
        val masterPlaylist = playerRepository.loadTextFromUrl(networkLibrary, masterUrl)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return masterPlaylist
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("#") && it.substringBefore('?').endsWith(".m3u8") }
            ?.let { resolvePlaylistUrl(masterUrl, it) }
    }

    private fun resolvePlaylistUrl(baseUrl: String, url: String): String {
        return runCatching { URI(baseUrl).resolve(url).toString() }.getOrElse { url }
    }

    private fun resolveSegmentUrl(playlistUrl: String, uri: String?): String {
        require(!uri.isNullOrBlank()) { "Missing HLS asset URI" }
        return PlaylistUtils.resolveUri(playlistUrl, uri)
    }

    private fun openDownloadOutput(target: String, shared: Boolean): OutputStream =
        if (shared) context.contentResolver.openOutputStream(target.toUri(), "wt")
            ?: throw IOException("Cannot open download output")
        else FileOutputStream(target)

    private fun singleFileMime(ext: String): String =
        if (ext.equals("ts", ignoreCase = true)) "video/mp2t" else "video/mp4"

    /**
     * Downloads the HLS init segment into [fileUri] with truncating output: init is
     * always the first content in the container, so a leftover partial file from a
     * failed prior attempt must never receive appended init bytes. Returns the byte
     * count actually written — content-length is unreliable for chunked responses.
     */
    private suspend fun downloadInitSegment(networkLibrary: String?, playlistUrl: String, initUri: String, fileUri: String, shared: Boolean): Long {
        val initUrl = resolveSegmentUrl(playlistUrl, initUri)
        return openDownloadOutput(fileUri, shared).use { output ->
            downloadAsset(networkLibrary, initUrl, output)
        }.second
    }

    private suspend fun downloadAsset(
        networkLibrary: String?,
        url: String,
        output: OutputStream,
        reportProgress: Boolean = false,
        range: String? = null,
        cancelCallOnCancellation: Boolean = false,
    ) = coroutineScope {
        val http = NetworkUtils.resolveHttpEngine(networkLibrary, httpEngine)
        val cronet = NetworkUtils.resolveCronetEngine(networkLibrary, cronetEngine)
        val bytesWritten = AtomicLong()
        val contentLength = AtomicLong(-1L)
        val countedOutput = object : FilterOutputStream(output) {
            override fun write(value: Int) {
                out.write(value)
                bytesWritten.incrementAndGet()
            }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                out.write(buffer, offset, length)
                bytesWritten.addAndGet(length.toLong())
            }
        }
        val progressJob = if (reportProgress) launch {
            while (isActive) {
                val total = contentLength.get()
                transferProgress(bytesWritten.get(), total, offlineVideo.maxProgress)?.let { progress ->
                    if (progress != offlineVideo.progress) {
                        offlineRepository.updateProgress(offlineVideo.apply { this.progress = progress })
                        updateDownloadNotification()
                    }
                }
                delay(250L)
            }
        } else null
        try {
            val status = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7 &&
                    http is HttpEngine -> {
                    val response = NetworkUtils.downloadHttpEngine(http, url, cronetExecutor, range = range, output = countedOutput, onContentLength = contentLength::set)
                    response.first.httpStatusCode
                }
                cronet != null -> {
                    val response = NetworkUtils.downloadCronet(cronet, url, cronetExecutor, range = range, output = countedOutput, onContentLength = contentLength::set)
                    response.first.httpStatusCode
                }
                else -> okHttpClient.newCall(Request.Builder().url(url).apply {
                    if (range != null) header("Range", range)
                }.build()).useCancellable(cancelCallOnCancellation) { response ->
                    contentLength.set(response.body.contentLength())
                    if (response.isSuccessful) response.body.byteStream().use { it.copyTo(countedOutput) }
                    response.code
                }
            }
            check(status in 200..299 && bytesWritten.get() > 0) { "Download failed: HTTP $status, ${bytesWritten.get()} bytes" }
            status to bytesWritten.get()
        } finally {
            progressJob?.cancel()
            progressJob?.join()
        }
    }

    companion object {
        internal fun transferProgress(bytesRead: Long, totalBytes: Long, maximum: Int): Int? =
            if (totalBytes <= 0 || maximum <= 0) null
            else ((bytesRead.toDouble() / totalBytes) * maximum).toInt().coerceIn(0, maximum - 1)

        const val GROUP_KEY = "com.xtrakick.app.DOWNLOADS"

        const val KEY_VIDEO_ID = "KEY_VIDEO_ID"
        const val KEY_FORCE_CHAT_REDOWNLOAD = "forceChatRedownload"

        // Per-video work chains: downloads run in parallel, not in one shared queue.
        fun workName(videoId: Int) = "download-$videoId"
    }
}
