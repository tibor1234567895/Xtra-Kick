package com.xtrakick.app.ui.download

import com.xtrakick.app.util.m3u8.Segment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadSegmentReuseTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun longDownloadsUseBoundedWorkersAndPreserveWriteOrder() = runBlocking {
        val segments = List(10_000) { Segment("$it.ts", 2f, null, null) }
        val turn = MutableStateFlow(0)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val written = mutableListOf<Int>()
        val jobs = withTimeout(10_000) {
            downloadSegments(segments, 4) { index, _ ->
                val count = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, count) }
                if (index == 0) delay(20)
                turn.first { it == index }
                written += index
                active.decrementAndGet()
                turn.update { it + 1 }
            }
        }
        assertEquals(4, jobs.size)
        assertEquals(4, peak.get())
        assertEquals((0 until 10_000).toList(), written)
    }

    @Test fun cancelledDownloadsStopQueuedSegments() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val processed = AtomicInteger()
        val work = async {
            downloadSegments(List(10_000) { Segment("$it.ts", 2f, null, null) }, 3) { _, _ ->
                processed.incrementAndGet()
                started.complete(Unit)
                delay(Long.MAX_VALUE)
            }
        }
        started.await()
        work.cancelAndJoin()
        assertTrue(processed.get() in 1..3)
        assertTrue(downloadSegments(emptyList<Segment>(), 3) { _, _ -> error("empty") }.isEmpty())
    }

    @Test fun recordingStagesLargeSegmentsWithBoundedConcurrencyAndOrderedProgress() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val output = object : java.io.OutputStream() {
            var written = 0L
            override fun write(value: Int) { written++ }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                val expected = (written / SEGMENT_SIZE + 1).toByte()
                assertTrue((offset until offset + length).all { bytes[it] == expected })
                written += length
            }
        }
        val appended = mutableListOf<Pair<String, Long>>()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        withTimeout(10_000) {
            appendRecordingSegments(listOf("1", "2", "3"), 2, directory, output,
                download = { url, target ->
                    peak.updateAndGet { maxOf(it, active.incrementAndGet()) }
                    if (url == "1") delay(30)
                    val chunk = ByteArray(32 * 1024) { url.toByte() }
                    repeat((SEGMENT_SIZE / chunk.size).toInt()) { target.write(chunk) }
                    active.decrementAndGet()
                },
                onAppended = { url, bytes -> appended += url to bytes })
        }
        assertEquals(2, peak.get())
        assertEquals(listOf("1" to SEGMENT_SIZE, "2" to SEGMENT_SIZE, "3" to SEGMENT_SIZE), appended)
        assertEquals(3 * SEGMENT_SIZE, output.written)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun recordingDiscardsFailedPartialSegmentsAndCleansStagingFiles() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val output = ByteArrayOutputStream()
        val result = runCatching {
            appendRecordingSegments(listOf("bad"), 1, directory, output,
                download = { _, target -> target.write(1); throw IOException("connection lost") },
                onAppended = { _, _ -> error("failed segment must not advance progress") })
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(0, output.size())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun recordingCancellationCleansDownloadingAndWaitingSegments() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val secondDownloaded = CompletableDeferred<Unit>()
        val output = ByteArrayOutputStream()
        val work = async {
            appendRecordingSegments(listOf("1", "2", "3"), 2, directory, output,
                download = { url, target ->
                    target.write(url.toByte().toInt())
                    if (url == "1") delay(Long.MAX_VALUE) else secondDownloaded.complete(Unit)
                },
                onAppended = { _, _ -> error("first segment has not finished") })
        }
        withTimeout(10_000) { secondDownloaded.await() }
        work.cancelAndJoin()
        assertEquals(0, output.size())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun recordingOutputFailureDoesNotAdvanceProgressAndCleansStaging() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val output = object : java.io.OutputStream() {
            override fun write(value: Int): Unit = throw IOException("disk full")
        }
        val result = runCatching {
            appendRecordingSegments(listOf("1"), 1, directory, output,
                download = { _, target -> target.write(1) },
                onAppended = { _, _ -> error("failed append must not advance progress") })
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun recordingRejectsMissingStagingBeforeAppending() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val secondDownloaded = CompletableDeferred<Unit>()
        val output = ByteArrayOutputStream()
        val appended = mutableListOf<String>()
        val result = runCatching {
            appendRecordingSegments(listOf("1", "2"), 2, directory, output,
                download = { url, target ->
                    target.write(url.toByte().toInt())
                    if (url == "1") secondDownloaded.await() else secondDownloaded.complete(Unit)
                },
                onAppended = { url, _ ->
                    appended += url
                    directory.listFiles()!!.forEach { it.delete() }
                })
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(listOf("1"), appended)
        assertEquals(1, output.size())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun staleCleanupPreservesRecentAndCurrentSessionFilesAndOtherCacheData() {
        val directory = temporaryFolder.newFolder()
        clearStaleDownloadSegments(directory)
        val now = System.currentTimeMillis() + 10
        fun file(name: String, modified: Long): File = File(directory, name).apply {
            writeText("partial")
            assertTrue(setLastModified(modified))
        }
        val staleVod = file("vodseg_previous.part", now - 7_200_000)
        val staleRecording = file("vodseg_recording_previous.part", now - 7_200_000)
        val recentPrevious = file("vodseg_recent.part", now - 1_800_000)
        val current = file("vodseg_active.part", now)
        val unknownDate = file("vodseg_unknown.part", 0)
        val unrelated = file("other.part", now - 7_200_000)
        val unrelatedSuffix = file("vodseg_data.txt", now - 7_200_000)
        val folder = File(directory, "vodseg_folder.part").apply { mkdir(); setLastModified(now - 7_200_000) }
        clearStaleDownloadSegments(directory, now)
        assertTrue(!staleVod.exists() && !staleRecording.exists())
        assertTrue(recentPrevious.exists())
        // A current-session transfer remains protected even after several hours.
        clearStaleDownloadSegments(directory, now + 10_800_000)
        assertTrue(current.exists())
        assertTrue(unknownDate.exists())
        assertTrue(unrelated.exists())
        assertTrue(unrelatedSuffix.exists())
        assertTrue(folder.exists())
    }

    companion object {
        private const val SEGMENT_SIZE = 17L * 1024 * 1024
    }
}
