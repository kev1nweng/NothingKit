package io.github.kev1nweng.nothingkit.xposed.hooks.settings

import android.app.AlertDialog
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
 * Toggling repoints the [UiSounds.KEYS] paths of the chosen [UiSounds.GROUPS] between
 * [UiSounds.STOCK_DIR] and [UiSounds.AOSP_DIR] (Settings runs as system and may write
 * Settings.Global); the others stay stock. Only paths whose AOSP file exists are switched, and
 * turning it on with no AOSP files at all is refused. A second row below it ("选择音效") opens a
 * multi-choice dialog of the groups, stored as [UiSounds.SELECTION]; its clicks arrive through
 * `RemoteVolumeGroupController.handlePreferenceTreeClick`, which the screen calls for every
 * clicked preference (androidx's own click path is obfuscated).
 */
object AospUiSoundsSettingsHook : Hook {
    override val feature = Features.AOSP_UI_SOUNDS
    override val targets = setOf(Packages.SETTINGS)

    private const val CATEGORY = "system_sounds_and_vibrations_category"
    private val TITLE get() = HostText.pick("Use AOSP sounds", "使用 AOSP 音效")
    private val SUMMARY get() = HostText.pick(
        "Stock Android sounds for the system sounds chosen below",
        "下方选中的系统提示音使用原生 Android 音效",
    )
    private val CHOOSER_TITLE get() = HostText.pick("Choose AOSP sounds", "选择 AOSP 音效")
    private const val KEY = "nothingkit_aosp_ui_sounds"
    private const val CHOOSER_KEY = "nothingkit_aosp_ui_sounds_choose"
    private const val ORDER = -1000
    private const val CLICKS = "com.android.settings.notification.RemoteVolumeGroupController"

    override fun install(ctx: HookContext) {
        hookCtx = ctx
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
        val newPreference = preference.getConstructor(Context::class.java)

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

                    val chooser = newPreference.newInstance(context)
                    setKey.invoke(chooser, CHOOSER_KEY)
                    setPersistent.invoke(chooser, false)
                    setTitle.invoke(chooser, CHOOSER_TITLE)
                    setSummary.invoke(chooser, selectionSummary(context))
                    setOrder.invoke(chooser, ORDER + 1)
                    switches.add(chooser)
                    addPreference.invoke(self, chooser)
                }.onFailure { ctx.logError("Could not add the AOSP sounds switch", it) }
            }
            chain.proceed()
        }

        val clicks = ctx.findClassOrNull(CLICKS)?.declaredMethods
            ?.singleOrNull { it.name == "handlePreferenceTreeClick" && it.parameterCount == 1 }
        if (clicks == null) {
            ctx.logError("RemoteVolumeGroupController.handlePreferenceTreeClick not found; no sound chooser")
        } else {
            ctx.module.hook(clicks).intercept { chain ->
                val pref = chain.getArg(0)
                if (pref !in switches || getKey.invoke(pref) != CHOOSER_KEY) return@intercept chain.proceed()
                runCatching {
                    val context = getContext.invoke(pref) as Context
                    choose(context) { setSummary.invoke(pref, selectionSummary(context)) }
                }.onFailure { ctx.logError("Sound chooser failed", it) }
                true
            }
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

    private lateinit var hookCtx: HookContext

    private fun isSelected(context: Context) =
        Settings.Global.getInt(context.contentResolver, UiSounds.FLAG, 0) == 1

    private fun selection(context: Context) =
        UiSounds.parseSelection(Settings.Global.getString(context.contentResolver, UiSounds.SELECTION))

    private fun selectionSummary(context: Context): String {
        val chosen = selection(context)
        val names = UiSounds.GROUPS.filter { it.id in chosen }.map { HostText.pick(it.en, it.zh) }
        return if (names.isEmpty()) HostText.pick("None", "无") else names.joinToString(HostText.pick(", ", "、"))
    }

    /** Multi-choice dialog of [UiSounds.GROUPS]; saves, re-applies if on, then calls [onSaved]. */
    private fun choose(context: Context, onSaved: () -> Unit) {
        val chosen = selection(context)
        val checked = UiSounds.GROUPS.map { it.id in chosen }.toBooleanArray()
        AlertDialog.Builder(context)
            .setTitle(CHOOSER_TITLE)
            .setMultiChoiceItems(UiSounds.GROUPS.map { HostText.pick(it.en, it.zh) }.toTypedArray(), checked) { _, i, on ->
                checked[i] = on
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val ids = UiSounds.GROUPS.filterIndexed { i, _ -> checked[i] }.joinToString(",") { it.id }
                Settings.Global.putString(context.contentResolver, UiSounds.SELECTION, ids)
                if (isSelected(context)) select(hookCtx, context, true)
                onSaved()
            }
            .show()
    }

    /**
     * Points each UI sound at AOSP when [aosp] is on and its group is chosen, else at stock;
     * false if turning on found no AOSP sound files.
     */
    private fun select(ctx: HookContext, context: Context, aosp: Boolean): Boolean {
        val resolver = context.contentResolver
        val chosen = selection(context)
        var toAosp = 0
        var toStock = 0
        for (group in UiSounds.GROUPS) for (key in group.keys) {
            val path = Settings.Global.getString(resolver, key) ?: continue
            val name = when {
                path.startsWith(UiSounds.STOCK_DIR) -> path.removePrefix(UiSounds.STOCK_DIR)
                path.startsWith(UiSounds.AOSP_DIR) -> path.removePrefix(UiSounds.AOSP_DIR)
                else -> continue
            }
            val want = if (aosp && group.id in chosen) UiSounds.AOSP_DIR else UiSounds.STOCK_DIR
            val target = want + name
            if (target == path || !File(target).exists()) continue
            Settings.Global.putString(resolver, key, target)
            if (want == UiSounds.AOSP_DIR) toAosp++ else toStock++
        }
        if (aosp && toAosp == 0 && UiSounds.KEYS.none {
                Settings.Global.getString(resolver, it)?.startsWith(UiSounds.AOSP_DIR) == true
            } && !File(UiSounds.AOSP_SCREENSHOT).exists()
        ) {
            return false
        }
        Settings.Global.putInt(resolver, UiSounds.FLAG, if (aosp) 1 else 0)
        ctx.log("UI sounds: ${if (aosp) "AOSP for $chosen" else "stock"} ($toAosp → AOSP, $toStock → stock)")
        return true
    }
}
