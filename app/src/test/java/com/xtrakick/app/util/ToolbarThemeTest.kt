package com.xtrakick.app.util

import android.app.Application
import android.util.Xml
import android.view.ContextThemeWrapper
import android.view.MenuItem
import android.view.View
import com.google.android.material.appbar.MaterialToolbar
import com.xtrakick.app.R
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.lang.reflect.Field

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33, 34])
class ToolbarThemeTest {
    @Test
    fun collapseIconLoadsWithoutInheritedHomeIndicator() {
        val resources = RuntimeEnvironment.getApplication().resources
        resources.newTheme().obtainStyledAttributes(
            com.google.android.material.R.style.Widget_Material3_Toolbar,
            intArrayOf(androidx.appcompat.R.attr.collapseIcon),
        ).use { attributes ->
            assertThrows(UnsupportedOperationException::class.java) { attributes.getDrawable(0) }
        }
        for (theme in appThemes()) {
            val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), theme.getInt(null))
            val toolbarStyle = android.util.TypedValue()
            context.theme.resolveAttribute(androidx.appcompat.R.attr.toolbarStyle, toolbarStyle, true)
            val partialTheme = context.resources.newTheme()
            partialTheme.obtainStyledAttributes(toolbarStyle.resourceId, intArrayOf(androidx.appcompat.R.attr.collapseIcon)).use {
                assertNotNull(theme.name, it.getDrawable(0))
            }
        }
    }

    @Test
    fun screenBackIconsLoadWithoutInheritedHomeIndicator() {
        val context = RuntimeEnvironment.getApplication()
        for (layout in listOf(R.layout.fragment_collectibles, R.layout.fragment_drops)) {
            context.resources.getLayout(layout).use { parser ->
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == XmlPullParser.START_TAG && parser.name == MaterialToolbar::class.java.name) {
                        context.resources.newTheme().obtainStyledAttributes(
                            Xml.asAttributeSet(parser), intArrayOf(androidx.appcompat.R.attr.navigationIcon), 0, 0,
                        ).use { assertNotNull("layout=$layout", it.getDrawable(0)) }
                    }
                }
            }
        }
    }

    @Test
    fun collapseIconResolvesAcrossAllAppThemesAndDynamicOverlays() {
        for (theme in appThemes()) {
            val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), theme.getInt(null))
            assertCollapseIcon(theme.name, MaterialToolbar(context))
            if (!theme.name.startsWith("AppCompat")) {
                for (overlay in listOf(R.style.DarkDynamicOverlay, R.style.LightDynamicOverlay, R.style.AmoledDynamicOverlay)) {
                    val dynamic = ContextThemeWrapper(context, 0)
                    dynamic.theme.applyStyle(overlay, true)
                    assertCollapseIcon("${theme.name}, overlay=$overlay", MaterialToolbar(dynamic))
                }
            }
        }
    }

    @Test
    fun toolbarsInflateFromScreenLayoutsAcrossMaterialAndLegacyThemes() {
        val layouts = listOf(
            R.layout.activity_settings, R.layout.fragment_channel, R.layout.fragment_collectibles,
            R.layout.fragment_drops, R.layout.fragment_game, R.layout.fragment_games,
            R.layout.fragment_game_pager, R.layout.fragment_media, R.layout.fragment_media_pager,
            R.layout.fragment_notification_channels, R.layout.fragment_search,
        )
        val themes = listOf(
            R.style.DarkTheme, R.style.LightTheme, R.style.AmoledTheme, R.style.BlueTheme,
            R.style.AppCompatDarkTheme, R.style.AppCompatLightTheme,
            R.style.AppCompatAmoledTheme, R.style.AppCompatBlueTheme,
        )
        for (theme in themes) {
            val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), theme)
            for (layout in layouts) {
                context.resources.getLayout(layout).use { parser ->
                    while (parser.next() != XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType == XmlPullParser.START_TAG && parser.name == MaterialToolbar::class.java.name) {
                            assertCollapseIcon("theme=$theme, layout=$layout", MaterialToolbar(context, Xml.asAttributeSet(parser)))
                        }
                    }
                }
            }
        }
    }

    private fun appThemes(): List<Field> {
        val namePattern = Regex("(?:AppCompat)?(?:Dark|Light|Amoled|Blue)Theme.*")
        return R.style::class.java.fields.filter { namePattern.matches(it.name) }
    }

    private fun assertCollapseIcon(case: String, toolbar: MaterialToolbar) {
        val item = toolbar.menu.add("Search")
        item.actionView = View(toolbar.context)
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS or MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW)
        item.expandActionView()
        assertNotNull(case, toolbar.collapseIcon)
        item.collapseActionView()
    }
}
