package com.xtrakick.app.qa

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.xtrakick.app.model.ui.ChannelPanel
import com.xtrakick.app.ui.channel.about.ChannelPanelAdapter
import com.xtrakick.app.ui.player.PlayerLoadingIndicator

/** Offline inputs for the production Markdown renderer and live video return path. */
class RenderingActivity : FragmentActivity(), SurfaceHolder.Callback {
    private lateinit var video: SurfaceView
    private lateinit var spinner: ProgressBar
    private lateinit var status: TextView
    private var returning = false
    private var postedVideo = false
    private var restoreDeadline = 0L
    private val loading = PlayerLoadingIndicator { visible ->
        spinner.isVisible = visible
        if (visible) {
            drawIfReady()
        } else if (postedVideo && SystemClock.uptimeMillis() < restoreDeadline) {
            status.text = "Video restored"
        }
    }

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
        spinner = ProgressBar(this).apply { isVisible = false }
        layout.addView(FrameLayout(this).apply {
            addView(video)
            addView(spinner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }, -1, 320)
        video.holder.addCallback(this)
        setContentView(layout)
    }

    override fun onStop() {
        postedVideo = false
        loading.stopWaiting()
        returning = true
        super.onStop()
        sendBroadcast(Intent("$packageName.RENDERING_STOPPED").setPackage("$packageName.instrumentation"))
    }

    override fun onStart() {
        super.onStart()
        if (returning) {
            status.text = "Waiting for video"
            restoreDeadline = SystemClock.uptimeMillis() + 2_000L
            loading.waitForVideo(video)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) = drawIfReady()

    private fun drawIfReady() {
        // Wait for the spinner before supplying the first frame after a return.
        val holder = video.holder
        if (!holder.surface.isValid || (returning && !spinner.isVisible)) return
        val canvas = holder.lockCanvas() ?: return
        canvas.drawColor(if (returning) Color.GREEN else Color.BLUE)
        holder.unlockCanvasAndPost(canvas)
        if (returning) postedVideo = true else status.text = "First buffer"
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
}
