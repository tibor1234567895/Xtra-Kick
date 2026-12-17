package com.xtrakick.app.di

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ConscryptCloseInterceptorTest {
    private val socket = "com.android.org.conscrypt.ConscryptEngineSocket"

    @Test
    fun failedHandshakeCleanupBecomesAnIoFailure() {
        val failure = conscryptNpe(
            StackTraceElement("$socket\$SSLOutputStream", "-\$\$Nest\$mwriteInternal", "ConscryptEngineSocket.java", -1),
            StackTraceElement(socket, "drainOutgoingQueue", "ConscryptEngineSocket.java", 664),
            StackTraceElement(socket, "close", "ConscryptEngineSocket.java", 571),
        )
        val thrown = assertThrows(IOException::class.java) { executeWith(failure) }
        assertSame(failure, thrown.cause)
    }

    @Test
    fun shiftedConscryptFramesStillConvertToIoFailure() {
        val failure = conscryptNpe(
            StackTraceElement("$socket\$SSLOutputStream", "writeInternal", "ConscryptEngineSocket.java", 701),
            StackTraceElement("$socket\$SSLOutputStream", "-\$\$Nest\$mwriteInternal", "ConscryptEngineSocket.java", -1),
            StackTraceElement(socket, "drainOutgoingQueue", "ConscryptEngineSocket.java", 664),
            StackTraceElement(socket, "closeUnderlyingSocket", "ConscryptEngineSocket.java", 590),
            StackTraceElement(socket, "close", "ConscryptEngineSocket.java", 571),
        )
        val thrown = assertThrows(IOException::class.java) { executeWith(failure) }
        assertSame(failure, thrown.cause)
    }

    @Test
    fun unrelatedFailuresStillPropagate() {
        val failure = NullPointerException()
        assertSame(failure, assertThrows(NullPointerException::class.java) { executeWith(failure) })
    }

    private fun conscryptNpe(vararg frames: StackTraceElement): NullPointerException =
        NullPointerException().apply { stackTrace = arrayOf(*frames) }

    private fun executeWith(failure: NullPointerException) {
        val client = OkHttpClient.Builder()
            .addInterceptor(conscryptCloseInterceptor)
            .addInterceptor { throw failure }
            .build()
        client.newCall(Request.Builder().url("https://example.invalid/").build()).execute().close()
    }
}
