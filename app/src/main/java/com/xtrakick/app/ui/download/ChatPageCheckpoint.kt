package com.xtrakick.app.ui.download

import com.xtrakick.app.model.kick.KickMessagesData
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

// Each history slice follows one cursor chain. Replay its saved prefix in order,
// then append new pages. A torn last record only costs one network request.
internal class ChatPageCheckpoint(file: File) : Closeable {
    private val data = RandomAccessFile(file, "rw")

    suspend fun next(fetch: suspend () -> KickMessagesData): KickMessagesData {
        val start = data.filePointer
        if (data.length() - start >= 8) {
            val size = data.readInt()
            val expectedChecksum = data.readInt()
            if (size in 1..MAX_PAGE_BYTES && size <= data.length() - data.filePointer) {
                val bytes = ByteArray(size)
                data.readFully(bytes)
                if (checksum(bytes) == expectedChecksum) {
                    try {
                        return checkpointJson.decodeFromString(
                            KickMessagesData.serializer(),
                            bytes.decodeToString(throwOnInvalidSequence = true),
                        )
                    } catch (_: SerializationException) {
                        // The stored model may have changed across an app update.
                    } catch (_: IllegalArgumentException) {
                        // Guard model invariant failures during decoding.
                    } catch (_: CharacterCodingException) {
                        // Corrupt UTF-8 payload.
                    }
                }
            }
        }
        if (data.length() != start) data.setLength(start)
        data.seek(start)
        val page = fetch()
        val bytes = checkpointJson.encodeToString(KickMessagesData.serializer(), page).encodeToByteArray()
        data.writeInt(bytes.size)
        data.writeInt(checksum(bytes))
        data.write(bytes)
        return page
    }

    private fun checksum(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    override fun close() = data.close()

    companion object {
        private const val MAX_PAGE_BYTES = 16 * 1024 * 1024
        private val checkpointJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun directory(root: File, id: Int) = File(root, "chat-pages/$id")
    }
}
