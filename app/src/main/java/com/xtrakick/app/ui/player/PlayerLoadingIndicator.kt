package com.xtrakick.app.ui.player

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

private val frameHandler = Handler(Looper.getMainLooper())

// SurfaceView releases or reuses its Surface during teardown. Give the worker
// its own reference to this buffer queue before leaving the main thread.
private fun Surface.copyForReadback(): Surface? {
    val parcel = Parcel.obtain()
    return try {
        writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        Surface.CREATOR.createFromParcel(parcel)
    } catch (_: RuntimeException) {
        null
    } finally {
        parcel.recycle()
    }
}

// PixelCopy can wait for the GPU on the calling thread, even with a callback handler.
internal fun SurfaceView.copyVideoFrame(probe: Boolean = false, done: (Int, Bitmap?) -> Unit) {
    val source = holder.surface
    if (source?.isValid != true || width <= 0 || height <= 0) {
        done(PixelCopy.ERROR_SOURCE_NO_DATA, null)
        return
    }
    val scale = minOf(1f, 960f / maxOf(width, height))
    val w = if (probe) 1 else (width * scale).toInt().coerceAtLeast(1)
    val h = if (probe) 1 else (height * scale).toInt().coerceAtLeast(1)
    val snapshot = source.copyForReadback() ?: return done(PixelCopy.ERROR_SOURCE_INVALID, null)
    Dispatchers.IO.asExecutor().execute {
        try {
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            PixelCopy.request(snapshot, bitmap, { result ->
                snapshot.release()
                if (probe && !source.isValid) {
                    done(PixelCopy.ERROR_SOURCE_NO_DATA, null)
                } else {
                    done(result, bitmap.takeIf { result == PixelCopy.SUCCESS })
                }
            }, frameHandler)
        } catch (_: RuntimeException) {
            snapshot.release()
            frameHandler.post { done(PixelCopy.ERROR_SOURCE_INVALID, null) }
        } catch (_: OutOfMemoryError) {
            snapshot.release()
            frameHandler.post { done(PixelCopy.ERROR_DESTINATION_INVALID, null) }
        }
    }
}

internal class PlayerLoadingIndicator(private val show: (Boolean) -> Unit) {
    private var returnHandler: Handler? = null
    private var waitingForFrame = false
    private var visible = false

    var buffering = false
        set(value) {
            if (field == value) return
            field = value
            updateVisibility()
        }

    private fun updateVisibility() {
        val needed = buffering || waitingForFrame
        if (visible == needed) return
        visible = needed
        show(needed)
    }

    // IVS can stay PLAYING throughout a surface change. Wait for a buffer on the new surface.
    fun waitForVideo(video: SurfaceView) {
        stopWaiting()
        val handler = Handler(Looper.getMainLooper())
        returnHandler = handler
        fun probe() {
            video.copyVideoFrame(probe = true) { result, _ ->
                if (returnHandler !== handler) return@copyVideoFrame
                if (result != PixelCopy.ERROR_SOURCE_NO_DATA) return@copyVideoFrame stopWaiting()
                waitingForFrame = true
                updateVisibility()
                handler.postDelayed({ probe() }, 80L)
            }
        }
        handler.postDelayed({ probe() }, 200L)
        handler.postDelayed({ stopWaiting() }, 5_000L)
    }

    fun stopWaiting() {
        val handler = returnHandler ?: return
        handler.removeCallbacksAndMessages(null)
        returnHandler = null
        waitingForFrame = false
        updateVisibility()
    }
}
