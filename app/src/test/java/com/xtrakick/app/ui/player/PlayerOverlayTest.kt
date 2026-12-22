package com.xtrakick.app.ui.player

import android.app.Application
import android.view.View
import android.widget.CompoundButton
import androidx.fragment.app.FragmentActivity
import androidx.preference.Preference
import com.xtrakick.app.R
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.ui.settings.SettingsActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PlayerOverlayTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val message = ChatMessage(userName = "Sam", message = "Hi\n  [emote:42:Wave]")

    @Test
    fun overlayDefaultsOffAndRoundTripsCustomizations() {
        val prefs = context.getSharedPreferences("overlay", 0)
        assertFalse(ScrollingChatSettings.read(prefs).enabled)
        val custom = ScrollingChatSettings(
            enabled = true, showPanel = false, size = 25, opacity = 75, speed = 140, density = 12, top = 45,
            bottom = 10, color = 4, font = 2, weight = 400, outline = false, names = true, random = false,
            emotes = false, interactive = true, rowDensity = 65, emoteSize = 120, filters = "spoiler",
        )
        custom.save(prefs)
        assertEquals(custom, ScrollingChatSettings.read(prefs))
    }

    @Test
    fun overlayIgnoresDeletedMessagesReplyPreviewsPendingSendsAndNotices() {
        assertNull(ChatMessage(userName = "Sam", message = "gone", isDeleted = true).scrollingText(true))
        assertNull(ChatMessage(userName = "Sam", message = "quoted", isReply = true).scrollingText(true))
        assertNull(ChatMessage(userName = "Sam", message = "sending", isPending = true).scrollingText(true))
        assertNull(ChatMessage(systemMsg = "offline").scrollingText(false))
        assertEquals("Sam: Hi Wave", message.scrollingText(true))
        assertEquals("Hi Wave", message.scrollingText(false))
    }

    @Test
    fun dropsBurstsWithoutBacklogAndResetsLanesWhenClearedOrResized() {
        val overlay = ScrollingChatView(context, null)
        fun count() = ReflectionHelpers.getField<List<*>>(overlay, "comments").size
        overlay.layout(0, 0, 1920, 1080)
        overlay.offer(message, 0)
        assertEquals(0, count())
        overlay.configure(ScrollingChatSettings(enabled = true, density = 4, random = false))
        repeat(500) { overlay.offer(message, 0) }
        overlay.offer(message, 249)
        assertEquals(1, count())
        overlay.offer(message, 250)
        assertEquals(2, count())
        // Force one row even with Robolectric's synthetic font metrics.
        overlay.layout(0, 0, 320, 1)
        assertEquals(0, count())
        overlay.offer(message, 251)
        overlay.offer(message, 501)
        assertEquals(1, count())
        overlay.clear()
        overlay.offer(message, 502)
        assertEquals(1, count())
    }

    @Test
    fun keywordFiltersAreLiteralAndPatternsAreCaseInsensitive() {
        val filters = danmakuFilters("  a.b  \n\n/^win[0-9]+$/")
        assertEquals(2, filters.size)
        assertFalse(filters.first().matcher("axb").find())
        assertTrue(filters.first().matcher("try A.B here").find())
        assertTrue(filters.last().matcher("Win42").find())
    }

    @Test(expected = com.google.re2j.PatternSyntaxException::class)
    fun invalidFilterIsRejected() {
        danmakuFilters("/[/")
    }

    @Test
    fun interactiveMessagesDisappearOnDeletionAndBlockedMessagesDoNotOccupyRows() {
        val overlay = ScrollingChatView(context, null)
        overlay.layout(0, 0, 1000, 500)
        val options = ScrollingChatSettings(enabled = true, interactive = true, filters = "secret", random = false)
        overlay.configure(options)
        overlay.offer(ChatMessage(id = "1", userName = "Sam", message = "Secret"), 0)
        val visible = ChatMessage(id = "2", userName = "Sam", message = "Hello")
        overlay.offer(visible, 0)
        fun hit() = (0..499).firstNotNullOfOrNull { y -> overlay.messageAt(501f, y.toFloat(), 2500) }
        assertEquals(visible, hit())
        overlay.removeDeleted(listOf(ChatMessage(id = "2", isDeleted = true)))
        assertNull(hit())
        overlay.configure(options.copy(interactive = false))
        overlay.offer(visible, 0)
        assertNull(hit())
    }

    @Test
    fun configureIgnoresCorruptedRegexPatternsWithoutCrashing() {
        val overlay = ScrollingChatView(context, null)
        overlay.layout(0, 0, 1000, 500)
        overlay.configure(ScrollingChatSettings(enabled = true, filters = "/[/\nsecret", random = false))
        overlay.offer(ChatMessage(id = "1", userName = "Sam", message = "secret"), 0)
        overlay.offer(ChatMessage(id = "2", userName = "Sam", message = "allowed"), 0)
        val comments = ReflectionHelpers.getField<List<*>>(overlay, "comments")
        assertEquals(1, comments.size)
    }

    @Test
    fun readSnapsUnalignedPreferenceValuesToSliderSteps() {
        val prefs = context.getSharedPreferences("overlay_unaligned", 0)
        prefs.edit()
            .putInt("scrolling_chat_opacity", 73)
            .putInt("scrolling_chat_speed", 144)
            .putInt("scrolling_chat_top", 12)
            .putInt("scrolling_chat_bottom", 83)
            .putInt("scrolling_chat_weight", 460)
            .putInt("scrolling_chat_emote_size", 126)
            .putInt("scrolling_chat_rows", 62)
            .commit()
        val settings = ScrollingChatSettings.read(prefs)
        assertEquals(75, settings.opacity)
        assertEquals(140, settings.speed)
        assertEquals(10, settings.top)
        assertEquals(80, settings.bottom)
        assertEquals(500, settings.weight)
        assertEquals(130, settings.emoteSize)
        assertEquals(60, settings.rowDensity)
    }

    @Test
    fun danmakuLineNormalizesUnresolvedEmoteTagsAndExtraSpaces() {
        val paint = android.text.TextPaint().apply { textSize = 18f }
        val line = DanmakuLine(paint, emoteSize = 24, color = android.graphics.Color.WHITE, outline = true)
        val host = android.view.View(context)
        line.prepare(
            message = ChatMessage(userName = "Sam", message = "hi   [emote:42:Wave]"),
            text = "hi   [emote:42:Wave]",
            settings = ScrollingChatSettings(enabled = true, emotes = false),
            adapter = null,
            host = host,
        )
        val runs = ReflectionHelpers.getField<List<Any>>(line, "runs")
        assertEquals(1, runs.size)
        assertEquals("hi Wave", ReflectionHelpers.getField<String>(runs.first(), "text"))
    }

    @Test
    fun danmakuLineDrawsLoadedEmoteLayersAndStopsAnimatablesOnRelease() {
        val paint = android.text.TextPaint().apply { textSize = 18f }
        val line = DanmakuLine(paint, emoteSize = 24, color = android.graphics.Color.WHITE, outline = false)
        var drawn = false
        var stopped = false
        val fakeDrawable = object : android.graphics.drawable.ColorDrawable(android.graphics.Color.RED),
            android.graphics.drawable.Animatable {
            init { setBounds(0, 0, 24, 24) }
            override fun draw(canvas: android.graphics.Canvas) { drawn = true }
            override fun start() { stopped = false }
            override fun stop() { stopped = true }
            override fun isRunning(): Boolean = !stopped
        }
        line.addEmoteRun("Emote", arrayOf(fakeDrawable))

        val bitmap = android.graphics.Bitmap.createBitmap(100, 50, android.graphics.Bitmap.Config.ARGB_8888)
        line.draw(android.graphics.Canvas(bitmap), left = 10f, baseline = 30f, center = 25f)
        assertTrue(drawn)

        line.release()
        assertTrue(stopped)
        assertTrue(ReflectionHelpers.getField<List<*>>(line, "runs").isEmpty())
        bitmap.recycle()
    }

    private fun dialogActivity() = Robolectric.buildActivity(FragmentActivity::class.java).setup().get().apply {
        setTheme(R.style.BaseDarkTheme)
    }

    @Test
    fun rapidDanmakuPreferenceClicksOpenOnlyOneDialog() {
        val activity = dialogActivity()
        val settings = SettingsActivity.ChatSettingsFragment()
        activity.supportFragmentManager.beginTransaction().add(android.R.id.content, settings).commitNow()
        val preference = settings.findPreference<Preference>("scrolling_chat_settings")!!
        val manager = settings.childFragmentManager
        repeat(2) { preference.performClick() }
        manager.executePendingTransactions()
        val dialog = manager.fragments.filterIsInstance<ScrollingChatDialog>().single()
        assertTrue(dialog.requireDialog().isShowing)
        dialog.dismissNow()
        preference.performClick()
        manager.executePendingTransactions()
        assertEquals(1, manager.fragments.count { it is ScrollingChatDialog })
    }

    @Test
    fun playerMenuDoesNotOfferDanmakuSettings() {
        val manager = dialogActivity().supportFragmentManager
        val sheet = PlayerSettingsDialog.newInstance(PlayerFragment.STREAM, null)
        sheet.showNow(manager, "closeOnPip")
        val matches = arrayListOf<View>()
        sheet.requireView().findViewsWithText(matches, sheet.getString(R.string.scrolling_chat), View.FIND_VIEWS_WITH_TEXT)
        assertTrue(matches.isEmpty())
    }

    @Test
    fun chatSettingsSaveDanmakuAndLandscapePanelIndependently() {
        val activity = dialogActivity()
        val settings = SettingsActivity.ChatSettingsFragment()
        activity.supportFragmentManager.beginTransaction().add(android.R.id.content, settings).commitNow()
        settings.findPreference<Preference>("scrolling_chat_settings")!!.performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val fragment = settings.childFragmentManager.fragments.single() as ScrollingChatDialog
        val dialog = fragment.requireDialog() as androidx.appcompat.app.AlertDialog
        val panel = dialog.findViewById<CompoundButton>(R.id.panel)!!
        assertEquals(View.VISIBLE, panel.visibility)
        panel.isChecked = false
        dialog.findViewById<CompoundButton>(R.id.enabled)!!.isChecked = true
        dialog.getButton(android.app.Dialog.BUTTON_POSITIVE).performClick()
        assertTrue(ScrollingChatSettings.isEnabled(activity.prefs()))
        assertFalse(activity.prefs().getBoolean(AppConstants.KEY_CHAT_OPENED, true))
    }

    @Test
    fun scrollingChatDialogValidatesRegexResetsPanelAndClampsMargins() {
        val activity = dialogActivity()
        val dialogFragment = ScrollingChatDialog()
        dialogFragment.show(activity.supportFragmentManager, "scrollingChat")
        activity.supportFragmentManager.executePendingTransactions()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val dialog = dialogFragment.dialog as androidx.appcompat.app.AlertDialog

        val top = dialog.findViewById<com.google.android.material.slider.Slider>(R.id.top)!!
        val bottom = dialog.findViewById<com.google.android.material.slider.Slider>(R.id.bottom)!!
        val panel = dialog.findViewById<CompoundButton>(R.id.panel)!!
        val filters = dialog.findViewById<android.widget.EditText>(R.id.filters)!!
        val filterLayout = dialog.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.filterLayout)!!

        // Mutual margin clamping: top + bottom <= 90
        top.value = 70f
        bottom.value = 50f
        assertEquals(40f, top.value)
        assertEquals(50f, bottom.value)

        panel.isChecked = false
        filters.setText("/[/")
        dialog.getButton(android.app.Dialog.BUTTON_POSITIVE).performClick()
        assertTrue(!filterLayout.error.isNullOrBlank())
        assertTrue(dialog.isShowing)
        assertTrue(activity.prefs().getBoolean(AppConstants.KEY_CHAT_OPENED, true))

        dialog.getButton(android.app.Dialog.BUTTON_NEUTRAL).performClick()
        assertTrue(panel.isChecked)
        assertEquals(5f, top.value)
        assertEquals(30f, bottom.value)
        assertNull(filterLayout.error)
    }
}
