package com.xtrakick.app.qa

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.xtrakick.app.model.ui.ChannelPanel
import com.xtrakick.app.ui.channel.about.ChannelPanelAdapter
import com.xtrakick.app.ui.player.VideoReturnFrame

/** Offline inputs for the production Markdown renderer and live video return path. */
class RenderingActivity : FragmentActivity(), SurfaceHolder.Callback {
    private lateinit var video: SurfaceView
    private lateinit var cover: ImageView
    private lateinit var status: TextView
    private var preview: VideoReturnFrame? = null
    private var restoreDeadline = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fragment = supportFragmentManager.findFragmentByTag("panel") ?: Fragment().also {
            supportFragmentManager.beginTransaction().add(it, "panel").commitNow()
        }
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val holder = ChannelPanelAdapter(fragment).onCreateViewHolder(layout, 0)
        holder.bind(ChannelPanel(description = "#About\n\n> welcome\n\nSee [schedule](https://example.com)"))
        layout.addView(holder.itemView)
        status = TextView(this)
        layout.addView(status)
        video = SurfaceView(this)
        cover = ImageView(this).apply { isVisible = false }
        layout.addView(FrameLayout(this).apply {
            addView(video)
            addView(cover)
        }, -1, 320)
        video.holder.addCallback(this)
        setContentView(layout)
    }

    override fun onPause() {
        preview?.clear()
        preview = VideoReturnFrame(video, cover).also { it.capture() }
        super.onPause()
    }

    override fun onStop() {
        preview?.onStop()
        super.onStop()
        sendBroadcast(Intent("$packageName.RENDERING_STOPPED").setPackage("$packageName.instrumentation"))
    }

    override fun onStart() {
        super.onStart()
        preview?.let {
            // Require a real return before the production 2.5s fallback.
            restoreDeadline = SystemClock.uptimeMillis() + 2_000L
            it.showUntilVideoReturns()
            check(cover.isVisible && cover.drawable != null) { "No captured video frame on return" }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val canvas = holder.lockCanvas() ?: return
        canvas.drawColor(if (preview == null) Color.BLUE else Color.GREEN)
        holder.unlockCanvasAndPost(canvas)
        if (preview == null) {
            status.text = "First buffer"
        } else {
            checkRestored()
        }
    }

    private fun checkRestored() {
        if (SystemClock.uptimeMillis() >= restoreDeadline) return
        if (cover.isVisible) status.postOnAnimation(::checkRestored) else status.text = "Video restored"
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) = Unit

    override fun onDestroy() {
        preview?.clear()
        super.onDestroy()
    }
}
