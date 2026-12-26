package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.LockscreenCarrier
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.Collections
import java.util.WeakHashMap

/**
 * The carrier name in the lock screen's top left corner is `KeyguardStatusBarView`'s
 * `keyguard_carrier_text`, a `com.android.keyguard.CarrierText` (the Compose lockscreen hosts the
 * whole status bar view through `StatusBarElementProvider`). Only its `CarrierTextController`
 * writes the text, from `CarrierTextManager`'s callback (`CarrierTextController$1.updateCarrierInfo`):
 * after each write the user's text replaces it. Other carrier labels (the shade header's
 * `ShadeCarrier`, the bouncer's) are left alone. A change of the text applies at once; emptied,
 * the controller's manager is asked for the stock text again.
 */
object LockscreenCarrierTextHook : Hook {
    override val feature = Features.LOCKSCREEN_CARRIER_TEXT

    private lateinit var ctx: HookContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var custom = ""
    private var prefs: SharedPreferences? = null

    /** Lockscreen carrier labels seen, with their controllers (to fetch the stock text again). */
    private val labels = Collections.synchronizedMap(WeakHashMap<TextView, Any>())
    private var refresh: ((Any) -> Unit)? = null
    private var labelId = 0

    // Remote preferences hold listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key != LockscreenCarrier.KEY_TEXT) return@OnSharedPreferenceChangeListener
        custom = read(p)
        main.post(::applyAll)
    }

    private fun read(p: SharedPreferences): String =
        runCatching { p.getString(LockscreenCarrier.KEY_TEXT, "").orEmpty().take(LockscreenCarrier.MAX_LENGTH) }.getOrDefault("")

    override fun install(ctx: HookContext) {
        this.ctx = ctx
        val controllerClass = ctx.findClass("com.android.keyguard.CarrierTextController")
        val callbackClass = ctx.findClass("com.android.keyguard.CarrierTextController\$1")
        val update = callbackClass.declaredMethods.single { it.name == "updateCarrierInfo" && it.parameterCount == 1 }
        val outer = callbackClass.declaredFields.single { it.type == controllerClass }.apply { isAccessible = true }
        val viewField = findField(controllerClass, "mView")
        val managerField = controllerClass.getDeclaredField("mCarrierTextManager").apply { isAccessible = true }
        val updateText = managerField.type.getMethod("updateCarrierText")
        refresh = { controller -> managerField.get(controller)?.let { updateText.invoke(it) } }

        prefs = runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { ctx.logError("Carrier text: no remote preferences", it) }.getOrNull()
        prefs?.let {
            custom = read(it)
            it.registerOnSharedPreferenceChangeListener(prefsListener)
        }

        ctx.module.hook(update).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val controller = outer.get(chain.thisObject) ?: return@runCatching
                val label = viewField.get(controller) as? TextView ?: return@runCatching
                if (!isLockscreenLabel(label)) return@runCatching
                labels[label] = controller
                if (custom.isNotEmpty()) label.text = custom
            }.onFailure { ctx.logError("Carrier text: not replaced", it) }
            result
        }
    }

    private fun isLockscreenLabel(view: TextView): Boolean {
        if (labelId == 0) labelId = view.resources.getIdentifier("keyguard_carrier_text", "id", view.context.packageName)
        return labelId != 0 && view.id == labelId
    }

    private fun applyAll() {
        val text = custom
        synchronized(labels) { labels.toList() }.forEach { (label, controller) ->
            runCatching {
                if (text.isNotEmpty()) label.text = text else refresh?.invoke(controller)
            }.onFailure { ctx.logError("Carrier text: not updated", it) }
        }
    }

    private fun findField(start: Class<*>, name: String): java.lang.reflect.Field {
        var c: Class<*>? = start
        while (c != null) {
            c.declaredFields.firstOrNull { it.name == name }?.let { return it.apply { isAccessible = true } }
            c = c.superclass
        }
        throw NoSuchFieldException(name)
    }
}
