package com.xtrakick.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.net.http.HttpEngine
import android.os.Build
import android.view.View
import coil3.ImageLoader
import coil3.asImage
import coil3.memory.MemoryCache
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.chat.MasterEmoteManager
import dagger.Lazy
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.chromium.net.CronetEngine
import org.chromium.net.UrlRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.HttpEngineAvailability
import com.xtrakick.app.util.NetworkUtils
import com.xtrakick.app.util.prefs
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandlerFactory
import java.util.concurrent.Executor
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
class KickAppNetworkEngineTest {

    @Test
    fun isCronetAvailableReturnsFalseWhenUnsetOrNull() {
        val app = KickApp()
        app.cronetEngine = null
        assertFalse(app.isCronetAvailable())

        @Suppress("UNCHECKED_CAST")
        app.cronetEngine = Lazy { null as Any? as CronetEngine }
        assertFalse(app.isCronetAvailable())
    }

    @Test
    fun isCronetAvailableReturnsFalseWhenCronetThrowsUnsatisfiedLinkError() {
        val app = KickApp()
        app.cronetEngine = Lazy {
            throw UnsatisfiedLinkError("Cannot load native Cronet library on x86_64")
        }
        assertFalse(app.isCronetAvailable())
    }

    @Test
    @Suppress("DEPRECATION")
    fun isCronetAvailableReturnsTrueWhenCronetEngineInstantiated() {
        val app = KickApp()
        val dummyCronet = object : CronetEngine() {
            override fun newUrlRequestBuilder(url: String, callback: UrlRequest.Callback, executor: Executor): UrlRequest.Builder = throw UnsupportedOperationException()
            override fun openConnection(url: URL): URLConnection = throw UnsupportedOperationException()
            @Deprecated("Deprecated in Java")
            override fun createURLStreamHandlerFactory(): URLStreamHandlerFactory = throw UnsupportedOperationException()
            override fun shutdown() {}
            override fun getVersionString(): String = "1.0"
            override fun startNetLogToFile(fileName: String, logAll: Boolean) {}
            override fun stopNetLog() {}
            @Deprecated("Deprecated in Java")
            override fun getGlobalMetricsDeltas(): ByteArray = ByteArray(0)
        }
        app.cronetEngine = Lazy { dummyCronet }
        assertTrue(app.isCronetAvailable())
    }

    @Test
    fun isHttpEngineAvailableReturnsFalseWhenUnsetOrNull() {
        val app = KickApp()
        app.httpEngine = null
        assertFalse(app.isHttpEngineAvailable())

        @Suppress("UNCHECKED_CAST")
        app.httpEngine = Lazy { null as Any? as HttpEngine }
        assertFalse(app.isHttpEngineAvailable())
    }

    @Test
    fun isHttpEngineAvailableReturnsFalseWhenThrowsException() {
        val app = KickApp()
        app.httpEngine = Lazy {
            throw IllegalStateException("HttpEngine failed to initialize")
        }
        assertFalse(app.isHttpEngineAvailable())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun isHttpEngineAvailableReturnsFalseOnAndroidR() {
        HttpEngineAvailability.resetForTests()
        val app = KickApp()
        assertFalse(app.isHttpEngineAvailable())
    }

    @Test
    fun isHttpEngineAvailableReturnsFalseWhenHttpEngineThrowsNoClassDefFoundError() {
        val app = KickApp()
        app.httpEngine = Lazy {
            throw NoClassDefFoundError("android.net.http.HttpEngine")
        }
        assertFalse(app.isHttpEngineAvailable())
    }

    private fun createTestKickApp(context: Context): KickApp {
        val app = KickApp()
        val method = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
        method.isAccessible = true
        method.invoke(app, context)
        app.okHttpClient = okhttp3.OkHttpClient()
        return app
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun newImageLoaderConstructsCleanlyOnAndroidREvenWhenHttpEngineSelected() {
        HttpEngineAvailability.resetForTests()
        val context = RuntimeEnvironment.getApplication()
        context.prefs().edit().putString(AppConstants.NETWORK_LIBRARY, "HttpEngine").commit()
        val app = createTestKickApp(context)
        val imageLoader = app.newImageLoader(context)
        assertNotNull(imageLoader)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun newImageLoaderDoesNotThrowWhenHttpEngineClassIsMissing() {
        HttpEngineAvailability.resetForTests()
        val context = RuntimeEnvironment.getApplication()
        context.prefs().edit().putString(AppConstants.NETWORK_LIBRARY, "HttpEngine").commit()
        val app = createTestKickApp(context).apply {
            httpEngine = Lazy {
                throw NoClassDefFoundError("android.net.http.HttpEngine")
            }
        }
        val imageLoader = app.newImageLoader(context)
        assertNotNull(imageLoader)
    }

    @Test
    @Config(sdk = [30, 32, 33], application = Application::class, shadows = [OldExtensionLevel::class])
    fun oldAndroidCompletesAnAsyncRequestWithHttpEngineSelected() = runBlocking {
        HttpEngineAvailability.resetForTests()
        val executor = Executors.newSingleThreadExecutor()
        val caller = Thread.currentThread()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertFalse(Thread.currentThread() == caller)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("legacy engine fallback".toResponseBody())
                .build()
        }.build()
        var triedHttpEngine = false
        try {
            val (status, body) = NetworkUtils.fetchBytesRaw(
                httpEngine = Lazy {
                    triedHttpEngine = true
                    throw NoClassDefFoundError("android.net.http.HttpEngine")
                },
                cronetEngine = null,
                executor = executor,
                okHttp = client,
                networkLibrary = "HttpEngine",
                url = "https://example.test/fixture",
            )

            assertEquals(200, status)
            assertEquals("legacy engine fallback", body.decodeToString())
            assertFalse(triedHttpEngine)

            // Issue #151: a typed return lets coroutine continuations cast a spilled null to
            // HttpEngine on resume, which failed on ART without that class.
            val resolver = NetworkUtils::class.java.getDeclaredMethod("resolveHttpEngine", String::class.java, Lazy::class.java)
            assertEquals(Any::class.java, resolver.returnType)
        } finally {
            executor.shutdownNow()
            HttpEngineAvailability.resetForTests()
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun resolveTrimActionClearsOnApi34BackgroundAndCriticalLevels() {
        assertEquals(KickApp.TrimAction.CLEAR, KickApp.resolveTrimAction(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertEquals(KickApp.TrimAction.CLEAR, KickApp.resolveTrimAction(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
        assertEquals(
            KickApp.TrimAction.CLEAR,
            KickApp.resolveTrimAction(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL),
        )
        assertEquals(KickApp.TrimAction.TRIM, KickApp.resolveTrimAction(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertEquals(KickApp.TrimAction.TRIM, KickApp.resolveTrimAction(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertEquals(KickApp.TrimAction.NONE, KickApp.resolveTrimAction(0))
    }

    @Suppress("DEPRECATION")
    @Test
    fun onTrimMemoryAndOnLowMemoryEvictCachesAndPreserveActiveMastersWithoutLazyInit() {
        val app = KickApp()
        // Calling onTrimMemory before Coil is created must remain a safe no-op without initializing ImageLoader.
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(null, app.createdImageLoader)

        val context = RuntimeEnvironment.getApplication()
        val loader = ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(100_000)
                    .build()
            }
            .build()
        val cache = loader.memoryCache!!
        val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        cache[MemoryCache.Key("k1")] = MemoryCache.Value(bmp.asImage())
        cache[MemoryCache.Key("k2")] = MemoryCache.Value(bmp.asImage())
        val sizeBeforeTrim = cache.size
        assertTrue(sizeBeforeTrim > cache.maxSize / 2)
        app.createdImageLoader = loader

        fun fakeAnimatableDrawable(): Drawable = object : Drawable(), Animatable {
            var running = false
            override fun start() { running = true }
            override fun stop() { running = false }
            override fun isRunning(): Boolean = running
            override fun draw(canvas: Canvas) = Unit
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: ColorFilter?) = Unit
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

        MasterEmoteManager.clear()
        val idleKey = ChatAdapterUtils.ChatImageKey("https://example.com/idle.webp", 32, isEmote = true, isAnimated = true)
        val activeKey = ChatAdapterUtils.ChatImageKey("https://example.com/active.webp", 32, isEmote = true, isAnimated = true)
        MasterEmoteManager.getOrCreateMaster(idleKey, fakeAnimatableDrawable(), 32, 15)
        val activeMaster = MasterEmoteManager.getOrCreateMaster(activeKey, fakeAnimatableDrawable(), 32, 15)
        activeMaster.subscribe(View(context))

        try {
            app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertTrue(cache.size <= cache.maxSize / 2)
            assertTrue(cache.size < sizeBeforeTrim)
            assertEquals(1, MasterEmoteManager.activeMasterCount)
            assertTrue(activeMaster.isRunning)

            app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            assertEquals(0L, cache.size)

            cache[MemoryCache.Key("k3")] = MemoryCache.Value(bmp.asImage())
            assertTrue(cache.size > 0L)
            app.onLowMemory()
            assertEquals(0L, cache.size)
        } finally {
            MasterEmoteManager.clear()
        }
    }

    @Implements(className = "android.os.ext.SdkExtensions", minSdk = 30)
    class OldExtensionLevel private constructor() {
        companion object {
            @JvmStatic
            @Implementation
            fun getExtensionVersion(extension: Int): Int = if (extension == Build.VERSION_CODES.S) 6 else 0
        }
    }
}
