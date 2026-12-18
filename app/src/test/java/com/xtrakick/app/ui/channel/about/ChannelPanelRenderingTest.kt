package com.xtrakick.app.ui.channel.about

import android.app.Application
import android.widget.FrameLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.xtrakick.app.R
import com.xtrakick.app.model.ui.ChannelPanel
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(application = Application::class, sdk = [33])
@RunWith(RobolectricTestRunner::class)
class ChannelPanelRenderingTest {
    @Test
    fun aboutPanelRendersMixedMarkdownWithoutFallingBackToRawSource() {
        Robolectric.buildActivity(FragmentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val fragment = Fragment()
            activity.supportFragmentManager.beginTransaction().add(fragment, "about").commitNow()
            val adapter = ChannelPanelAdapter(fragment)
            val holder = adapter.onCreateViewHolder(FrameLayout(activity), 0)
            holder.bind(ChannelPanel(description = "#About\n\n> welcome\n\nSee [schedule](https://example.com)"))
            val text = holder.itemView.findViewById<TextView>(R.id.description).text.toString()
            assertTrue(text, text.trim() == "About\n\nwelcome\n\nSee schedule")
        }
    }
}
