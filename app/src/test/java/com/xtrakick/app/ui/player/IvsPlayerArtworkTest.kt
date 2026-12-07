package com.xtrakick.app.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.os.Build
import coil3.request.allowHardware
import coil3.size.Size
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class IvsPlayerArtworkTest {

    @Test
    fun buildArtworkRequestDisablesHardwareAndBoundsSize() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val request = IvsPlayerService.buildArtworkRequest(context, "https://example.com/avatar.png").build()

        assertFalse(request.allowHardware)
        assertEquals(
            Size(IvsPlayerService.ARTWORK_MAX_SIZE_PX, IvsPlayerService.ARTWORK_MAX_SIZE_PX),
            request.sizeResolver.size(),
        )
    }

    @Test
    fun ensureSoftwareBitmapHandlesNullRecycledAndSoftwareBitmaps() {
        assertNull(IvsPlayerService.ensureSoftwareBitmap(null))

        val recycled = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        recycled.recycle()
        assertNull(IvsPlayerService.ensureSoftwareBitmap(recycled))

        val software = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        assertSame(software, IvsPlayerService.ensureSoftwareBitmap(software))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun ensureSoftwareBitmapConvertsHardwareBitmapToArgb8888() {
        val source = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val hardware = source.copy(Bitmap.Config.HARDWARE, false)
        assertNotNull(hardware)
        assertEquals(Bitmap.Config.HARDWARE, hardware!!.config)

        val converted = IvsPlayerService.ensureSoftwareBitmap(hardware)
        assertNotNull(converted)
        assertEquals(Bitmap.Config.ARGB_8888, converted!!.config)
    }
}
