package io.github.kev1nweng.nothingkit.xposed.hooks.settings

import android.content.Context
import android.provider.Settings
import android.widget.Toast
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.HostText
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.shared.UiSounds
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

/**
 * Nothing's 声音与振动 screen (catalyst metadata `com.android.settings.notification.v3`) offers no
 * choice of system sounds. This adds a "使用 AOSP 音效" switch at the top of its
 * `system_sounds_and_vibrations_category`, inserted when the category gets its first child
 * (`PreferenceGroup.addPreference`, obfuscated `J1`). It needs a key, because Nothing's click
 * handlers (`RemoteVolumeGroupController.handlePreferenceTreeClick`) call `getKey().startsWith`
 * on every clicked preference, but it is not persisted: its state is [UiSounds.FLAG].
 *
 * Toggling repoints every [UiSounds.KEYS] path between [UiSounds.STOCK_DIR] and
 * [UiSounds.AOSP_DIR] (Settings runs as system and may write Settings.Global). Only paths whose
 * AOSP file exists are switched, and turning it on with no AOSP files at all is refused.
 */
object AospUiSoundsSettingsHook : Hook {
    override val feature = Features.AOSP_UI_SOUNDS
    override val targets = setOf(Packages.SETTINGS)

    private const val CATEGORY = "system_sounds_and_vibrations_category"
    private val TITLE get() = HostText.pick("Use AOSP sounds", "使用 AOSP 音效")
    private val SUMMARY get() = HostText.pick(
        "Stock Android sounds for lock, charging, low battery, dock and screenshots",
        "锁屏、充电、低电量、底座和截屏提示音使用原生 Android 音效",
    )
    private const val KEY = "nothingkit_aosp_ui_sounds"
    private const val ORDER = -1000

    override fun install(ctx: HookContext) {
        val preference = ctx.findClass("androidx.preference.Preference")
        val group = ctx.findClass("androidx.preference.PreferenceGroup")
        val twoState = ctx.findClass("androidx.preference.TwoStatePreference")
        val switchClass = ctx.findClassOrNull("com.android.settingslib.ntuisupport.preference.NtCustSwitchPreferenceCompat")
            ?: ctx.findClass("androidx.preference.SwitchPreferenceCompat")
        // androidx.preference is obfuscated in Nothing Settings (`PreferenceGroup.J1` = addPreference, …).
        val api = ctx.dex(DexQueries.PREFERENCE_API)
        val addPreference = api.method("addPreference")
        val getKey = preference.getMethod("getKey")
        val getContext = api.method("getContext")
        val setTitle = api.method("setTitle")
        val setSummary = api.method("setSummary")
        val setOrder = api.method("setOrder")
        val setKey = api.method("setKey")
        val setPersistent = api.method("setPersistent")
        val setChecked = api.method("setChecked")
        val isChecked = twoState.getMethod("isChecked")
        val newSwitch = switchClass.getConstructor(Context::class.java)

        val groups: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
        val switches: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
        var updating = false

        ctx.module.hook(addPreference).intercept { chain ->
            val self = chain.thisObject
            val child = chain.getArg(0)
            if (child !in switches && getKey.invoke(self) == CATEGORY && groups.add(self)) {
                runCatching {
                    val context = getContext.invoke(self) as Context
                    val switch = newSwitch.newInstance(context)
                    setKey.invoke(switch, KEY)
                    setPersistent.invoke(switch, false)
                    setTitle.invoke(switch, TITLE)
                    setSummary.invoke(switch, SUMMARY)
                    setOrder.invoke(switch, ORDER)
                    switches.add(switch)
                    updating = true
                    try {
                        setChecked.invoke(switch, isSelected(context))
                    } finally {
                        updating = false
                    }
                    // Added before the first catalyst child, so it is first either way the group orders.
                    addPreference.invoke(self, switch)
                }.onFailure { ctx.logError("Could not add the AOSP sounds switch", it) }
            }
            chain.proceed()
        }

        ctx.module.hook(setChecked).intercept { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (updating || self !in switches) return@intercept result
            val context = getContext.invoke(self) as Context
            val on = isChecked.invoke(self) as Boolean
            if (!select(ctx, context, on)) {
                Toast.makeText(context, HostText.pick("AOSP sound files not found: install the ksu-aosp-sounds module first", "未找到 AOSP 音效文件，请先安装 ksu-aosp-sounds 模块"), Toast.LENGTH_LONG).show()
                updating = true
                try {
                    setChecked.invoke(self, !on)
                } finally {
                    updating = false
                }
            }
            result
        }
    }

    private fun isSelected(context: Context) =
        Settings.Global.getInt(context.contentResolver, UiSounds.FLAG, 0) == 1

    /** Repoints the UI sound paths; false if turning on found no AOSP sound files. */
    private fun select(ctx: HookContext, context: Context, aosp: Boolean): Boolean {
        val resolver = context.contentResolver
        val (from, to) = if (aosp) UiSounds.STOCK_DIR to UiSounds.AOSP_DIR else UiSounds.AOSP_DIR to UiSounds.STOCK_DIR
        var switched = 0
        for (key in UiSounds.KEYS) {
            val path = Settings.Global.getString(resolver, key) ?: continue
            if (!path.startsWith(from)) continue
            val target = to + path.removePrefix(from)
            if (!File(target).exists()) continue
            Settings.Global.putString(resolver, key, target)
            switched++
        }
        if (aosp && switched == 0 && UiSounds.KEYS.none {
                Settings.Global.getString(resolver, it)?.startsWith(UiSounds.AOSP_DIR) == true
            }
        ) {
            return false
        }
        Settings.Global.putInt(resolver, UiSounds.FLAG, if (aosp) 1 else 0)
        ctx.log("UI sounds set to ${if (aosp) "AOSP" else "stock"} ($switched paths)")
        return true
    }
}
