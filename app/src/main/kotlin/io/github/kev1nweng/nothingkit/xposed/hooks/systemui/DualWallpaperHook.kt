package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
import android.view.SurfaceHolder
import io.github.kev1nweng.nothingkit.shared.DualWallpaper
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.nio.ByteBuffer
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.cos

/**
 * Light / dark wallpaper pair drawn by SystemUI's own `ImageWallpaper` engine (home and
 * lockscreen share its window). Stock decodes the system wallpaper, draws it once into a surface
 * the size of the bitmap and frees it; here both pictures (and, while a mode has none, a GPU copy
 * of the system wallpaper) stay decoded as HARDWARE bitmaps, so a theme switch is a few frames
 * of a GPU blit — no decode, no WallpaperManager call, no new wallpaper colors.
 */
object DualWallpaperHook : Hook {
    override val feature = Features.DUAL_WALLPAPER

    private const val ENGINE = "com.android.systemui.wallpapers.ImageWallpaper\$CanvasEngine"
    private const val FADE_MS = 450L

    private lateinit var ctx: HookContext
    private lateinit var surfaceHolderField: Field
    private lateinit var surfaceLockField: Field
    private lateinit var outerField: Field
    private lateinit var drawnField: Field

    private val worker by lazy { Handler(HandlerThread("NothingKitWallpaper").apply { start() }.looper) }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    /** Live engines and the picture each one shows now (all guarded by `this`). */
    private val shown = WeakHashMap<Any, Bitmap>()

    @Volatile private var light: Bitmap? = null
    @Volatile private var dark: Bitmap? = null

    /** GPU copy of the stock bitmap, kept only while a mode has no picture of its own. */
    @Volatile private var system: Bitmap? = null
    @Volatile private var loadedVersion = Long.MIN_VALUE
    @Volatile private var night = false

    private var prefs: SharedPreferences? = null
    private var nightKnown = false

    // Remote preferences hold listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == DualWallpaper.KEY_VERSION) worker.post { reload(); transitionAll() }
    }

    override fun install(ctx: HookContext) {
        this.ctx = ctx
        val engine = ctx.findClass(ENGINE)
        surfaceHolderField = engine.getDeclaredField("mSurfaceHolder").apply { isAccessible = true }
        surfaceLockField = engine.getDeclaredField("mSurfaceLock").apply { isAccessible = true }
        outerField = engine.getDeclaredField("this\$0").apply { isAccessible = true }
        drawnField = engine.getDeclaredField("mDrawn").apply { isAccessible = true }
        val drawFrameOnCanvas = engine.getDeclaredMethod("drawFrameOnCanvas", Bitmap::class.java)

        prefs = runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { ctx.logError("Dual wallpaper: no remote preferences", it) }.getOrNull()
        prefs?.registerOnSharedPreferenceChangeListener(prefsListener)

        // A theme switch relayouts the wallpaper window (stock ignores the redraw once drawn); the
        // application's ComponentCallbacks never hear about it in SystemUI.
        ctx.module.hook(engine.getDeclaredMethod("onSurfaceRedrawNeeded", SurfaceHolder::class.java)).intercept { chain ->
            runCatching { onConfiguration((outerField.get(chain.thisObject) as Context).resources.configuration) }
                .onFailure { ctx.logError("Dual wallpaper: theme check failed", it) }
            chain.proceed()
        }

        // Runs on SystemUI's long-running executor holding mLock and mSurfaceLock.
        ctx.module.hook(drawFrameOnCanvas).intercept { chain ->
            val engineObj = chain.thisObject
            val stock = chain.getArg(0) as Bitmap
            try {
                initNight(engineObj)
                ensureLoaded()
                rememberSystem(stock)
                val target = current() ?: run {
                    // Stock recycles its bitmap after drawing: remember the GPU copy.
                    synchronized(this) { system?.let { shown[engineObj] = it } }
                    return@intercept chain.proceed()
                }
                if (draw(engineObj, target, null, 1f)) {
                    synchronized(this) { shown[engineObj] = target }
                    drawnField.setBoolean(engineObj, true)
                    return@intercept null
                }
            } catch (t: Throwable) {
                ctx.logError("Dual wallpaper draw failed, drawing the system wallpaper", t)
            }
            chain.proceed()
        }
    }

    private fun initNight(engine: Any) {
        if (nightKnown) return
        val service = outerField.get(engine) as Context
        night = isNight(service.resources.configuration)
        nightKnown = true
    }

    @Synchronized
    private fun onConfiguration(config: Configuration) {
        if (!nightKnown) return
        val n = isNight(config)
        if (n == night) return
        night = n
        worker.post { transitionAll() }
    }

    private fun isNight(config: Configuration) =
        config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun current(): Bitmap? = if (night) dark else light

    @Synchronized
    private fun ensureLoaded() {
        val version = prefs?.getLong(DualWallpaper.KEY_VERSION, 0L) ?: 0L
        if (version == loadedVersion) return
        loadedVersion = version
        light = decode(DualWallpaper.FILE_LIGHT)
        dark = decode(DualWallpaper.FILE_DARK)
        if (light != null && dark != null) system = null
        ctx.log("Dual wallpaper loaded (version $version): light=${light?.let { "${it.width}x${it.height}" }} dark=${dark?.let { "${it.width}x${it.height}" }}")
    }

    @Synchronized
    private fun reload() {
        loadedVersion = Long.MIN_VALUE
        ensureLoaded()
    }

    private fun decode(name: String): Bitmap? = runCatching {
        val bytes = ctx.module.openRemoteFile(name).use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
        }
        if (bytes.isEmpty()) return null
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
        }
    }.onFailure { if (it !is java.io.FileNotFoundException) ctx.logError("Dual wallpaper: cannot decode $name", it) }
        .getOrNull()

    private fun rememberSystem(stock: Bitmap) {
        if (light != null && dark != null) {
            system = null
            return
        }
        val kept = system
        if (kept != null && kept.width == stock.width && kept.height == stock.height &&
            kept.generationId == stock.generationId
        ) return
        system = if (stock.config == Bitmap.Config.HARDWARE) stock else stock.copy(Bitmap.Config.HARDWARE, false)
    }

    /** Crossfades every live engine to the current mode's picture (worker thread). */
    private fun transitionAll() {
        val target = current() ?: system ?: return
        val fades = synchronized(this) {
            shown.entries.mapNotNull { (engine, from) ->
                if (from === target) null else Triple(engine, from, target)
            }.also { list -> list.forEach { shown[it.first] = target } }
        }
        if (fades.isEmpty()) return
        Trace.beginSection("NothingKit#wallpaperFade")
        val start = SystemClock.uptimeMillis()
        val alive = fades.toMutableList()
        while (alive.isNotEmpty()) {
            val t = ((SystemClock.uptimeMillis() - start).toFloat() / FADE_MS).coerceIn(0f, 1f)
            val eased = ((1 - cos(PI * t)) / 2).toFloat()
            // lockHardwareCanvas/unlockCanvasAndPost block on the buffer queue: frames are paced by it.
            alive.removeAll { (engine, from, to) ->
                !runCatching { draw(engine, to, from.takeUnless { it.isRecycled }, eased) }.getOrDefault(false)
            }
            if (t >= 1f) break
        }
        Trace.endSection()
    }

    /** Draws [top] (over [under] at [alpha]) center-cropped into the engine's surface. */
    private fun draw(engine: Any, top: Bitmap, under: Bitmap?, alpha: Float): Boolean {
        synchronized(surfaceLockField.get(engine)!!) {
            val holder = surfaceHolderField.get(engine) as SurfaceHolder? ?: return false
            val surface = holder.surface
            if (surface == null || !surface.isValid) return false
            val canvas = try {
                surface.lockHardwareCanvas()
            } catch (e: IllegalStateException) {
                return false
            }
            try {
                val dest = holder.surfaceFrame
                if (under != null && alpha < 1f) {
                    paint.alpha = 255
                    canvas.drawBitmap(under, cropFor(under, dest), dest, paint)
                }
                paint.alpha = (alpha * 255).toInt().coerceIn(0, 255)
                canvas.drawBitmap(top, cropFor(top, dest), dest, paint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            return true
        }
    }

    private fun cropFor(bitmap: Bitmap, dest: Rect): Rect {
        val bw = bitmap.width
        val bh = bitmap.height
        if (dest.width() <= 0 || dest.height() <= 0) return Rect(0, 0, bw, bh)
        val destAspect = dest.width().toFloat() / dest.height()
        return if (bw.toFloat() / bh > destAspect) {
            val w = (bh * destAspect).toInt()
            Rect((bw - w) / 2, 0, (bw - w) / 2 + w, bh)
        } else {
            val h = (bw / destAspect).toInt()
            Rect(0, (bh - h) / 2, bw, (bh - h) / 2 + h)
        }
    }
}
