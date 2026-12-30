package com.xtrakick.app.ui.multipov

import android.app.Application
import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import com.amazonaws.ivs.player.Player
import com.amazonaws.ivs.player.Quality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MultiPovIvsPlaybackControllerTest {

    private class FakeIvsPlayer(
        var currentState: Player.State = Player.State.IDLE,
        val qualities: Set<Quality> = emptySet(),
        var currentQuality: Quality? = qualities.firstOrNull(),
    ) {
        val surfaceHistory = mutableListOf<Surface?>()
        val qualityCaps = mutableListOf<Quality?>()
        val manualQualities = mutableListOf<Quality>()
        var playCalls = 0
        var pauseCalls = 0

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getState" -> currentState
                "getQualities" -> qualities
                "getQuality" -> currentQuality
                "setAutoMaxQuality" -> {
                    qualityCaps += args?.getOrNull(0) as Quality?
                    null
                }
                "setQuality" -> {
                    manualQualities += args!![0] as Quality
                    null
                }
                "setSurface" -> {
                    surfaceHistory += args?.getOrNull(0) as? Surface
                    null
                }
                "play" -> {
                    playCalls++
                    null
                }
                "pause" -> {
                    pauseCalls++
                    null
                }
                else -> null
            }
        } as Player
    }

    private fun createController(
        onPlaybackStateChanged: () -> Unit = {},
        onLoadState: (String, MultiPovLoadState) -> Unit = { _, _ -> },
    ): MultiPovIvsPlaybackController {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("multipov_controller_test", Context.MODE_PRIVATE)
        return MultiPovIvsPlaybackController(
            context = context,
            prefs = prefs,
            onLoadState = onLoadState,
            onPlaybackStateChanged = onPlaybackStateChanged,
        )
    }

    @Test
    fun detachSecondarySurfacesDetachesOnlyNonFocusedAndReattachRestoresOnce() {
        val controller = createController()
        val focusedFake = FakeIvsPlayer(Player.State.PLAYING)
        val secondaryFake = FakeIvsPlayer(Player.State.PLAYING)
        val focusedSt = SurfaceTexture(0)
        val secondarySt = SurfaceTexture(1)
        val focusedSurface = Surface(focusedSt)
        val secondarySurface = Surface(secondarySt)

        try {
            val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
            val ivsSurfaces = ReflectionHelpers.getField<MutableMap<String, Surface>>(controller, "ivsSurfaces")
            val surfaceNulled = ReflectionHelpers.getField<MutableSet<String>>(controller, "surfaceNulled")
            ReflectionHelpers.setField(controller, "focusedKey", "focused")
            players["focused"] = focusedFake.proxy
            players["secondary"] = secondaryFake.proxy
            ivsSurfaces["focused"] = focusedSurface
            ivsSurfaces["secondary"] = secondarySurface

            controller.detachSecondarySurfaces()

            assertTrue(focusedFake.surfaceHistory.isEmpty())
            assertEquals(listOf<Surface?>(null), secondaryFake.surfaceHistory)
            assertTrue("secondary" in surfaceNulled)
            assertFalse("focused" in surfaceNulled)

            controller.reattachNulledSurface("secondary", secondaryFake.proxy)

            assertEquals(2, secondaryFake.surfaceHistory.size)
            assertSame(secondarySurface, secondaryFake.surfaceHistory.last())
            assertFalse("secondary" in surfaceNulled)

            // Second call is a no-op once surfaceNulled has been cleared
            controller.reattachNulledSurface("secondary", secondaryFake.proxy)
            assertEquals(2, secondaryFake.surfaceHistory.size)
        } finally {
            focusedSurface.release()
            secondarySurface.release()
            focusedSt.release()
            secondarySt.release()
        }
    }

    @Test
    fun attachTextureSurfaceReattachesNulledSurfaceWhenRetainedTextureIsSwapped() {
        val controller = createController()
        val secondaryFake = FakeIvsPlayer(Player.State.PLAYING)
        val retainedSt = SurfaceTexture(0)
        val freshSt = SurfaceTexture(1)
        val secondarySurface = Surface(retainedSt)

        try {
            val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
            val ivsSurfaces = ReflectionHelpers.getField<MutableMap<String, Surface>>(controller, "ivsSurfaces")
            val surfaceTextures = ReflectionHelpers.getField<MutableMap<String, SurfaceTexture>>(controller, "surfaceTextures")
            val surfaceNulled = ReflectionHelpers.getField<MutableSet<String>>(controller, "surfaceNulled")

            players["secondary"] = secondaryFake.proxy
            ivsSurfaces["secondary"] = secondarySurface
            surfaceTextures["secondary"] = retainedSt
            surfaceNulled += "secondary"

            val textureView = object : TextureView(RuntimeEnvironment.getApplication()) {
                private var current: SurfaceTexture? = freshSt
                override fun getSurfaceTexture(): SurfaceTexture? = current
                override fun setSurfaceTexture(surfaceTexture: SurfaceTexture) {
                    current = surfaceTexture
                }
            }

            ReflectionHelpers.callInstanceMethod<Unit>(
                controller,
                "attachTextureSurface",
                ReflectionHelpers.ClassParameter.from(String::class.java, "secondary"),
                ReflectionHelpers.ClassParameter.from(TextureView::class.java, textureView),
            )

            assertSame(retainedSt, textureView.surfaceTexture)
            assertFalse("secondary" in surfaceNulled)
            assertEquals(listOf<Surface?>(secondarySurface), secondaryFake.surfaceHistory)
        } finally {
            secondarySurface.release()
            retainedSt.release()
            freshSt.release()
        }
    }

    @Test
    fun detachSurfaceReleasesRetainedTextureOwnedByController() {
        val controller = createController()
        val fake = FakeIvsPlayer(Player.State.PLAYING)
        var releaseCount = 0
        val retainedSt = object : SurfaceTexture(0) {
            override fun release() {
                releaseCount++
                super.release()
            }
        }
        val surface = Surface(retainedSt)
        try {
            ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")["slot"] = fake.proxy
            ReflectionHelpers.getField<MutableMap<String, Surface>>(controller, "ivsSurfaces")["slot"] = surface
            ReflectionHelpers.getField<MutableMap<String, SurfaceTexture>>(controller, "surfaceTextures")["slot"] = retainedSt
            val textureView = object : TextureView(RuntimeEnvironment.getApplication()) {
                override fun isAvailable(): Boolean = true
                override fun getSurfaceTexture(): SurfaceTexture = retainedSt
                override fun isAttachedToWindow(): Boolean = true
            }
            controller.attachSurface("slot", textureView)
            assertFalse(textureView.surfaceTextureListener!!.onSurfaceTextureDestroyed(retainedSt))
            controller.detachSurface("slot")
            assertEquals(1, releaseCount)
        } finally {
            surface.release()
            if (releaseCount == 0) retainedSt.release()
        }
    }

    @Test
    fun hasActivePlaybackAcceptsPlayingAndRequestedBufferingOrReady() {
        val controller = createController()
        val fake = FakeIvsPlayer(Player.State.IDLE)
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        val playRequested = ReflectionHelpers.getField<MutableSet<String>>(controller, "playRequested")
        val userPaused = ReflectionHelpers.getField<MutableSet<String>>(controller, "userPaused")
        val errored = ReflectionHelpers.getField<MutableSet<String>>(controller, "errored")
        players["slot"] = fake.proxy
        playRequested += "slot"

        assertFalse(controller.hasActivePlayback())

        fake.currentState = Player.State.READY
        assertTrue(controller.hasActivePlayback())

        playRequested.remove("slot")
        assertFalse(controller.hasActivePlayback())

        playRequested += "slot"
        fake.currentState = Player.State.ENDED
        assertFalse(controller.hasActivePlayback())

        fake.currentState = Player.State.BUFFERING
        assertTrue(controller.hasActivePlayback())

        playRequested.remove("slot")
        assertFalse(controller.hasActivePlayback())

        playRequested += "slot"
        fake.currentState = Player.State.PLAYING
        assertTrue(controller.hasActivePlayback())

        userPaused += "slot"
        assertFalse(controller.hasActivePlayback())
        userPaused.remove("slot")

        errored += "slot"
        assertFalse(controller.hasActivePlayback())
    }

    @Test
    fun idleStateDoesNotStripPlayRequestedOrBreakFirstPauseTap() {
        val states = mutableListOf<Pair<String, MultiPovLoadState>>()
        val controller = createController { key, state -> states += key to state }
        val fake = FakeIvsPlayer(Player.State.IDLE)
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        val playRequested = ReflectionHelpers.getField<MutableSet<String>>(controller, "playRequested")
        players["slot"] = fake.proxy
        playRequested += "slot"

        val listener = controller.createPlayerListener("slot", fake.proxy, "https://example.com/live.m3u8")
        listener.onStateChanged(Player.State.IDLE)

        assertTrue("slot" in playRequested)
        assertFalse(controller.isPlaying("slot"))
        assertEquals(MultiPovLoadState.Loading, states.last().second)

        fake.currentState = Player.State.BUFFERING
        assertTrue(controller.isPlaying("slot"))

        fake.currentState = Player.State.PLAYING
        assertTrue(controller.isPlaying("slot"))

        // First pause tap must pause immediately, not re-call play()
        val nowPlaying = controller.togglePlayPause("slot")
        assertFalse(nowPlaying)
        assertEquals(1, fake.pauseCalls)
        assertEquals(0, fake.playCalls)
    }

    @Test
    fun onErrorFollowedByIdlePreservesErrorLoadState() {
        val states = mutableListOf<Pair<String, MultiPovLoadState>>()
        var syncCalls = 0
        val controller = createController(
            onLoadState = { key, state -> states += key to state },
            onPlaybackStateChanged = { syncCalls++ },
        )
        val fake = FakeIvsPlayer(Player.State.BUFFERING)
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        val playRequested = ReflectionHelpers.getField<MutableSet<String>>(controller, "playRequested")
        players["slot"] = fake.proxy
        playRequested += "slot"

        val listener = controller.createPlayerListener("slot", fake.proxy, "https://example.com/live.m3u8")
        val exception = com.amazonaws.ivs.player.PlayerException::class.java
            .getDeclaredConstructor(com.amazonaws.ivs.player.ErrorType::class.java, String::class.java)
            .apply { isAccessible = true }
            .newInstance(com.amazonaws.ivs.player.ErrorType.ERROR, "boom")
        listener.onError(exception)
        assertTrue(states.last().second is MultiPovLoadState.Error)

        fake.currentState = Player.State.IDLE
        listener.onStateChanged(Player.State.IDLE)

        assertTrue(states.last().second is MultiPovLoadState.Error)
        assertTrue(syncCalls >= 2)
    }

    @Test
    fun userPauseSurvivesRenderAndLifecycleResumeUntilExplicitPlay() {
        val controller = createController()
        val focused = FakeIvsPlayer(Player.State.PLAYING)
        val secondary = FakeIvsPlayer(Player.State.PLAYING)
        val individuallyPaused = FakeIvsPlayer(Player.State.READY)
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        val currentUrls = ReflectionHelpers.getField<MutableMap<String, String>>(controller, "currentUrls")
        val userPaused = ReflectionHelpers.getField<MutableSet<String>>(controller, "userPaused")
        players["focused"] = focused.proxy
        players["secondary"] = secondary.proxy
        players["paused"] = individuallyPaused.proxy
        currentUrls["focused"] = "https://example.com/focused.m3u8"
        currentUrls["secondary"] = "https://example.com/secondary.m3u8"
        userPaused += "paused"

        controller.pauseAll(userInitiated = true)
        assertFalse(controller.hasActivePlayback())
        focused.currentState = Player.State.READY
        secondary.currentState = Player.State.READY

        controller.ensurePlaying("focused", currentUrls.getValue("focused"), focused = true)
        controller.ensurePlaying("secondary", currentUrls.getValue("secondary"), focused = false)
        controller.resumeAll()
        controller.resumeSecondaries()
        controller.pauseAll()
        controller.resumeAll()

        assertEquals(0, focused.playCalls)
        assertEquals(0, secondary.playCalls)
        assertEquals(0, individuallyPaused.playCalls)
        assertFalse(controller.hasActivePlayback())

        controller.setPaused("focused", false)

        assertEquals(1, focused.playCalls)
        assertEquals(1, secondary.playCalls)
        assertEquals(0, individuallyPaused.playCalls)
        assertTrue(controller.hasActivePlayback())
        assertTrue("paused" in userPaused)
    }

    @Test
    fun playToggleResumesUserPausedSessionAndPreservesOtherSlotPauses() {
        val controller = createController()
        val focused = FakeIvsPlayer(Player.State.READY)
        val secondary = FakeIvsPlayer(Player.State.READY)
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        val userPaused = ReflectionHelpers.getField<MutableSet<String>>(controller, "userPaused")
        players["focused"] = focused.proxy
        players["secondary"] = secondary.proxy
        userPaused += "secondary"
        controller.pauseAll(userInitiated = true)

        assertTrue(controller.togglePlayPause("focused"))
        assertEquals(1, focused.playCalls)
        assertEquals(0, secondary.playCalls)
        assertTrue(controller.isPlaying("focused"))

        assertFalse(controller.togglePlayPause("focused"))
        controller.resumeAll()
        assertEquals(1, focused.playCalls)
        assertFalse(controller.isPlaying("focused"))
    }

    @Test
    fun resumeAllResumesAutoPausedSlotsAndKeepsUserPausedSlotsPaused() {
        val controller = createController()
        val autoFake = FakeIvsPlayer(Player.State.READY)
        val userFake = FakeIvsPlayer(Player.State.READY)
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        val playRequested = ReflectionHelpers.getField<MutableSet<String>>(controller, "playRequested")
        val userPaused = ReflectionHelpers.getField<MutableSet<String>>(controller, "userPaused")
        players["auto"] = autoFake.proxy
        players["user"] = userFake.proxy
        playRequested += setOf("auto", "user")
        userPaused += "user"

        controller.resumeAll()

        assertEquals(1, autoFake.playCalls)
        assertEquals(0, userFake.playCalls)
        assertTrue("auto" !in userPaused)
        assertTrue("user" in userPaused)
    }

    @Test
    fun focusOnlyUpdatesChangedCapsWithoutForcingAnImmediateRenditionSwitch() {
        val high = quality(1080, 8_000_000)
        val low = quality(480, 1_000_000)
        val controller = createController()
        controller.setStreamQuality(MultiPovQuality.P1080)
        controller.setBandwidthSaving(true)
        val fakes = List(8) { FakeIvsPlayer(Player.State.PLAYING, setOf(high, low), low) }
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        fakes.forEachIndexed { index, fake -> players[index.toString()] = fake.proxy }
        controller.setFocus("0", crossfade = false)
        ReflectionHelpers.callInstanceMethod<Unit>(controller, "reapplyAllQualityCaps")
        fakes.forEach {
            it.qualityCaps.clear()
            it.manualQualities.clear()
        }

        controller.setFocus("1", crossfade = false)

        assertEquals(listOf(low), fakes[0].qualityCaps)
        assertEquals(listOf(high), fakes[1].qualityCaps)
        assertTrue(fakes.drop(2).all { it.qualityCaps.isEmpty() })
        assertTrue(fakes.all { it.manualQualities.isEmpty() })

        controller.bumpFocusedToCeiling()
        assertEquals(listOf(high), fakes[1].manualQualities)
        controller.setFocus("2", crossfade = false)
        assertEquals(low, fakes[1].qualityCaps.last())
        assertTrue(ReflectionHelpers.getField<Map<String, Quality>>(controller, "pendingNudges").isEmpty())

        fakes.forEach { it.currentQuality = high }
        controller.setBandwidthSaving(false)
        fakes.forEach { it.qualityCaps.clear() }
        controller.setFocus("3", crossfade = false)
        assertTrue(fakes.all { it.qualityCaps.isEmpty() })
    }

    @Test
    fun savingAndAdaptiveCapsNeverExceedTheSelectedQualityAndAlsoApplyToSource() {
        val high = quality(1080, 8_000_000)
        val medium = quality(720, 3_000_000)
        val low = quality(480, 1_000_000)
        val lowest = quality(360, 600_000)
        val ladder = setOf(high, medium, low, lowest)
        val controller = createController()
        controller.setStreamQuality(MultiPovQuality.P360)
        controller.setBandwidthSaving(true)
        val focused = FakeIvsPlayer(Player.State.PLAYING, ladder, high)
        val secondary = FakeIvsPlayer(Player.State.PLAYING, ladder, high)
        val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
        players["focused"] = focused.proxy
        players["secondary"] = secondary.proxy
        controller.setFocus("focused", crossfade = false)
        ReflectionHelpers.callInstanceMethod<Unit>(controller, "reapplyAllQualityCaps")
        assertEquals(lowest, focused.qualityCaps.last())
        assertEquals(lowest, secondary.qualityCaps.last())

        controller.setStreamQuality(MultiPovQuality.SOURCE)
        assertNull(focused.qualityCaps.last())
        assertEquals(low, secondary.qualityCaps.last())
        controller.setAdaptiveMaxHeight(720)
        assertEquals(medium, focused.qualityCaps.last())
        assertEquals(low, secondary.qualityCaps.last())
        controller.setBandwidthSaving(false)
        assertEquals(medium, secondary.qualityCaps.last())
        controller.setAdaptiveMaxHeight(null)
        assertNull(focused.qualityCaps.last())
        assertNull(secondary.qualityCaps.last())
    }

    @Test
    fun nonRetainedSurfaceTextureDestructionClearsTrackedTextureAndSurface() {
        val controller = createController()
        val fake = FakeIvsPlayer(Player.State.PLAYING)
        val oldSt = SurfaceTexture(0)
        val oldSurface = Surface(oldSt)
        try {
            val players = ReflectionHelpers.getField<MutableMap<String, Player>>(controller, "players")
            val surfaceTextures = ReflectionHelpers.getField<MutableMap<String, SurfaceTexture>>(controller, "surfaceTextures")
            val ivsSurfaces = ReflectionHelpers.getField<MutableMap<String, Surface>>(controller, "ivsSurfaces")
            players["slot"] = fake.proxy
            surfaceTextures["slot"] = oldSt
            ivsSurfaces["slot"] = oldSurface

            val oldView = TextureView(RuntimeEnvironment.getApplication())
            val newView = TextureView(RuntimeEnvironment.getApplication())
            controller.attachSurface("slot", oldView)
            val oldListener = oldView.surfaceTextureListener!!
            controller.attachSurface("slot", newView)

            val frameworkShouldRelease = oldListener.onSurfaceTextureDestroyed(oldSt)
            assertTrue(frameworkShouldRelease)
            assertNull(surfaceTextures["slot"])
            assertNull(ivsSurfaces["slot"])
        } finally {
            oldSurface.release()
            oldSt.release()
        }
    }

    private fun quality(height: Int, bitrate: Int): Quality =
        Quality::class.java.declaredConstructors.single().apply { isAccessible = true }
            .newInstance("${height}p", "", "", "", "", emptyArray<String>(), bitrate, height * 16 / 9, height, 30f, false) as Quality
}
