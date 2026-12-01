package com.xtrakick.app.ui.common

import android.app.Application
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.xtrakick.app.R
import com.xtrakick.app.model.VideoPosition
import com.xtrakick.app.model.ui.Video
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class VideosAdapterTest {
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java).apply {
        get().setTheme(R.style.BaseDarkTheme)
    }.setup()
    private val activity = controller.get()
    private val fragment = Fragment().also {
        activity.supportFragmentManager.beginTransaction().add(it, "videos").commitNow()
    }
    private val adapter = VideosAdapter(fragment, {}, {})
    private val holder = adapter.onCreateViewHolder(FrameLayout(activity), 0)

    @After fun close() { controller.pause().stop().destroy() }

    @Test fun liveRecordingsShowLiveAndHideDurationEvenWhenKickProvidesAPartialLength() {
        holder.bind(Video(id = "123", type = "ARCHIVE", duration = "0", isLive = true))
        assertEquals(activity.getString(R.string.live), holder.itemView.findViewById<TextView>(R.id.type).text)
        assertEquals(View.GONE, holder.itemView.findViewById<View>(R.id.duration).visibility)
        holder.bind(Video(id = "123", type = "ARCHIVE", duration = "120", isLive = true))
        assertEquals(View.GONE, holder.itemView.findViewById<View>(R.id.duration).visibility)
    }

    @Test fun finishedRecordingsRestoreDurationAndPastBroadcastLabelWhenTheViewIsReused() {
        holder.bind(Video(id = "123", type = "ARCHIVE", duration = "0", isLive = true))
        holder.bind(Video(id = "123", type = "ARCHIVE", duration = "120"))
        assertEquals(activity.getString(R.string.video_type_archive), holder.itemView.findViewById<TextView>(R.id.type).text)
        assertEquals(View.VISIBLE, holder.itemView.findViewById<View>(R.id.duration).visibility)
        assertEquals("02:00", holder.itemView.findViewById<TextView>(R.id.duration).text)
    }

    @Test fun zeroLengthAloneDoesNotMarkARecordingLive() {
        holder.bind(Video(id = "123", type = "ARCHIVE", duration = "0"))
        assertEquals(activity.getString(R.string.video_type_archive), holder.itemView.findViewById<TextView>(R.id.type).text)
        assertEquals(View.GONE, holder.itemView.findViewById<View>(R.id.duration).visibility)
    }

    @Test fun liveRecordingsShowSavedProgressWithoutAPublishedDuration() {
        val startedAt = java.time.Instant.ofEpochMilli(System.currentTimeMillis() - 120_000L).toString()
        adapter.setVideoPositions(listOf(VideoPosition("123", 60_000L)))
        holder.bind(Video(id = "123", duration = "0", isLive = true, startedAt = startedAt))
        val progress = holder.itemView.findViewById<ProgressBar>(R.id.progressBar)
        assertEquals(View.VISIBLE, progress.visibility)
        assertEquals(50, progress.progress)
        assertEquals(View.GONE, holder.itemView.findViewById<View>(R.id.duration).visibility)

        holder.bind(Video(id = "123", duration = "0", isLive = true, startedAt = "invalid"))
        assertEquals(View.GONE, progress.visibility)
        holder.bind(Video(id = "456", duration = "0", isLive = true, startedAt = startedAt))
        assertEquals(View.GONE, progress.visibility)
    }
}
