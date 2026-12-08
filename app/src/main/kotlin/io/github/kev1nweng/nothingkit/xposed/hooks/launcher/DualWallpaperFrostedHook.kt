package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import io.github.kev1nweng.nothingkit.shared.DualWallpaper
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap

/**
 * Lucent's frosted material blurred from the wallpaper actually shown ([Features.DUAL_WALLPAPER]).
 *
 * Nothing's `FrostedBackdropProvider` box-blurs the system wallpaper once into the bitmap every
 * `FrostedBackdropDrawable` cuts its frost from. With dual wallpapers SystemUI shows the module's
 * light / dark picture instead, so wherever that bitmap is drawn (Nothing's own path: snapshots,
 * the launch / close icon layer, window blur off) the frost was the hidden system picture's: a
 * folder's plate flew as a dark grey disc over a light wallpaper and snapped to the live blur's
 * light frost as it landed. Here the provider's wallpaper source returns the current mode's
 * picture laid out as SystemUI draws it (center-cropped into a bitmap of the stock wallpaper's
 * size, so Nothing's offset math is unchanged), and a mode switch or new pictures rebuild it.
 */
object DualWallpaperFrostedHook : Hook {
    override val feature = Features.DUAL_WALLPAPER
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val PROVIDER = "com.nothing.cardhost.frosted.FrostedBackdropProvider"

    private lateinit var ctx: HookContext
    private lateinit var receiverField: Field
    private lateinit var contextField: Field
    private var prefs: SharedPreferences? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Live providers (normally one). */
    private val providers = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))
    @Volatile private var app: Context? = null
    @Volatile private var night: Boolean? = null

    /** What the last bitmap was built from: a rebuild asked for while one ran is dropped by Nothing. */
    @Volatile private var builtNight: Boolean? = null
    @Volatile private var builtVersion = Long.MIN_VALUE

    // Remote preferences hold listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == DualWallpaper.KEY_VERSION) main.post { rebuild("pictures changed") }
    }

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val n = isNight(newConfig)
            if (n == night) return
            night = n
            rebuild(if (n) "dark mode" else "light mode")
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    override fun install(ctx: HookContext) {
        this.ctx = ctx
        val sources = ctx.dex(DexQueries.FROSTED_SOURCE).executables("sources")
        val provider = ctx.findClass(PROVIDER)
        receiverField = provider.declaredFields.single { BroadcastReceiver::class.java.isAssignableFrom(it.type) }
            .apply { isAccessible = true }
        contextField = provider.declaredFields.first { Context::class.java.isAssignableFrom(it.type) }
            .apply { isAccessible = true }
        prefs = runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { ctx.logError("Dual wallpaper frost: no remote preferences", it) }.getOrNull()
        prefs?.registerOnSharedPreferenceChangeListener(prefsListener)

        provider.declaredConstructors.forEach { c ->
            ctx.module.hook(c).intercept { chain ->
                chain.proceed().also { adopt(chain.thisObject) }
            }
        }
        sources.forEach { m ->
            ctx.module.hook(m as Method).intercept { chain ->
                val stock = chain.proceed() as Drawable?
                runCatching { shown(chain.getArg(0) as Rect, stock) }
                    .onFailure { ctx.logError("Dual wallpaper frost: picture not used", it) }
                    .getOrNull() ?: stock
            }
        }
        ctx.log("Dual wallpaper frost: ${sources.size} wallpaper sources")
    }

    private fun adopt(provider: Any?) {
        provider ?: return
        providers.add(provider)
        if (app != null) return
        val context = (contextField.get(provider) as? Context)?.applicationContext ?: return
        app = context
        night = isNight(context.resources.configuration)
        context.registerComponentCallbacks(configCallbacks)
    }

    /**
     * The current mode's picture in a bitmap of [stock]'s size (what SystemUI's engine fills its
     * surface of that size with), or null to keep [stock] (no picture for this mode). Runs on the
     * provider's worker thread.
     */
    private fun shown(rect: Rect, stock: Drawable?): Drawable? {
        val context = app ?: return null
        val n = night ?: isNight(context.resources.configuration)
        val version = prefs?.getLong(DualWallpaper.KEY_VERSION, 0L) ?: 0L
        val picture = decode(DualWallpaper.file(n)) ?: return null
        val w = stock?.intrinsicWidth?.takeIf { it > 0 } ?: rect.width()
        val h = stock?.intrinsicHeight?.takeIf { it > 0 } ?: rect.height()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(
            picture, DualWallpaper.centerCrop(picture.width, picture.height, w, h), Rect(0, 0, w, h),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG),
        )
        picture.recycle()
        builtNight = n
        builtVersion = version
        ctx.log("Dual wallpaper frost: ${if (n) "dark" else "light"} picture, ${w}x$h")
        // The mode or the pictures changed while this ran: Nothing drops a rebuild asked meanwhile.
        main.post {
            val now = prefs?.getLong(DualWallpaper.KEY_VERSION, 0L) ?: 0L
            if (night != builtNight || now != builtVersion) rebuild("changed while building")
        }
        return BitmapDrawable(context.resources, out)
    }

    /** Nothing's own rebuild, as on a wallpaper change (its broadcast receiver); main thread. */
    private fun rebuild(why: String) {
        val context = app ?: return
        val intent = Intent(Intent.ACTION_WALLPAPER_CHANGED)
        val live = synchronized(providers) { providers.toList() }
        live.forEach { p ->
            runCatching { (receiverField.get(p) as BroadcastReceiver).onReceive(context, intent) }
                .onFailure { ctx.logError("Dual wallpaper frost: rebuild failed", it) }
        }
        if (live.isNotEmpty()) ctx.log("Dual wallpaper frost: rebuild ($why)")
    }

    private fun decode(name: String): Bitmap? = runCatching {
        val bytes = ctx.module.openRemoteFile(name).use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
        }
        if (bytes.isEmpty()) return null
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.onFailure { if (it !is java.io.FileNotFoundException) ctx.logError("Dual wallpaper frost: cannot decode $name", it) }
        .getOrNull()

    private fun isNight(config: Configuration) =
        config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
}
