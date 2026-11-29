package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.Context
import android.database.ContentObserver
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.shared.UiSounds
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.io.File

/**
 * SystemUI side of [Features.AOSP_UI_SOUNDS] (the switch is [hooks.settings.AospUiSoundsSettingsHook]).
 *
 * `KeyguardViewMediator.setupLocked` loads the lock, unlock and trusted sounds from
 * Settings.Global into its SoundPool once, so this watches those keys and reloads them when the
 * switch repoints them. Nothing's screenshot sound comes from its own file
 * (`ScreenshotControllerEx.getScreenshotSound`); while AOSP sounds are on and the screenshot sound
 * is among the chosen ones ([UiSounds.SELECTION]) it returns the AOSP camera shutter, as stock
 * Android plays. The other sounds (charging, low battery, dock)
 * are read from Settings.Global each time they play and need nothing here.
 *
 * SystemUI is an app process, so KernelSU unmounts module files there by default; the user has to
 * turn off "Umount modules" for SystemUI or the AOSP files are invisible to it.
 */
object AospUiSoundsHook : Hook {
    override val feature = Features.AOSP_UI_SOUNDS
    override val targets = setOf(Packages.SYSTEM_UI)

    private const val MEDIATOR = "com.android.systemui.keyguard.KeyguardViewMediator"

    override fun install(ctx: HookContext) {
        val mediator = ctx.findClass(MEDIATOR)
        fun field(name: String) = mediator.getDeclaredField(name).apply { isAccessible = true }
        val soundsField = field("mLockSounds")
        val idFields = mapOf(
            "lock_sound" to field("mLockSoundId"),
            "unlock_sound" to field("mUnlockSoundId"),
            "trusted_sound" to field("mTrustedSoundId"),
        )
        val contextField = field("mContext")

        fun reload(self: Any, key: String) {
            val context = contextField.get(self) as Context
            val pool = soundsField.get(self) as? SoundPool ?: return
            val path = Settings.Global.getString(context.contentResolver, key) ?: return
            val idField = idFields.getValue(key)
            val id = pool.load(path, 1)
            if (id == 0) {
                ctx.logError("Could not load $key from $path")
                return
            }
            val old = idField.getInt(self)
            idField.setInt(self, id)
            if (old != 0) pool.unload(old)
            ctx.log("Reloaded $key from $path")
        }

        ctx.module.hook(mediator.getDeclaredMethod("setupLocked")).intercept { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            val context = contextField.get(self) as Context
            val handler = Handler(Looper.getMainLooper())
            for (key in UiSounds.LOCK_KEYS) {
                val observer = object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        runCatching { reload(self, key) }.onFailure { ctx.logError("Reloading $key failed", it) }
                    }
                }
                context.contentResolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer)
            }
            result
        }

        val screenshot = ctx.findClassOrNull("com.nothing.systemui.screenshot.ScreenshotControllerEx")
            ?.declaredMethods?.singleOrNull { it.name == "getScreenshotSound" && it.parameterCount == 1 }
        if (screenshot == null) {
            ctx.logError("ScreenshotControllerEx.getScreenshotSound not found; screenshot sound unchanged")
        } else {
            ctx.module.hook(screenshot).intercept { chain ->
                val context = chain.getArg(0) as? Context
                val aosp = File(UiSounds.AOSP_SCREENSHOT)
                if (context != null && Settings.Global.getInt(context.contentResolver, UiSounds.FLAG, 0) == 1 &&
                    UiSounds.SCREENSHOT in UiSounds.parseSelection(
                        Settings.Global.getString(context.contentResolver, UiSounds.SELECTION),
                    ) &&
                    aosp.exists()
                ) {
                    aosp
                } else {
                    chain.proceed()
                }
            }
        }
    }
}
