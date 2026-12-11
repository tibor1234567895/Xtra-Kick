package com.xtrakick.app.ui.common

import android.app.Application
import android.graphics.Bitmap
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StreamImageLifecycleTest {
    @Test
    @Suppress("UNCHECKED_CAST")
    fun everyStreamRowLayoutReleasesImagesBeforeEnteringTheRecycledPool() {
        val parent = FrameLayout(ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.BaseDarkTheme))
        val fragment = Fragment()
        val adapters = listOf(
            StreamsAdapter(fragment, {}),
            StreamsCompactAdapter(fragment, {}),
            StreamsListAdapter(fragment, {}),
            StreamsCompactListAdapter(fragment, {}),
        )
        for (untypedAdapter in adapters) {
            val adapter = untypedAdapter as RecyclerView.Adapter<RecyclerView.ViewHolder>
            val holder = adapter.onCreateViewHolder(parent, 0)
            val images = listOf(
                holder.itemView.findViewById<ImageView>(R.id.thumbnail),
                holder.itemView.findViewById<ImageView>(R.id.userImage),
            )
            images.forEach {
                it.setImageBitmap(Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888))
                assertNotNull(it.drawable)
            }

            adapter.onViewRecycled(holder)

            images.forEach { assertNull(it.drawable) }
        }
    }
}
