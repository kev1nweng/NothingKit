package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.os.SystemClock
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.WeakHashMap

/** Temporary probe: which window decides the status bar appearance, and why one does not. */
object SysBarProbeHook : Hook {
    override val feature = Features.DEBUG_SYSBAR_PROBE

    private val last = WeakHashMap<Any, String>()
    private var lastSent = ""

    private fun call(o: Any?, name: String): Any? {
        if (o == null) return null
        var c: Class<*>? = o.javaClass
        while (c != null) {
            val m = c.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }
            if (m != null) {
                m.isAccessible = true
                return m.invoke(o)
            }
            c = c.superclass
        }
        return "?"
    }

    private fun field(o: Any?, name: String): Any? {
        if (o == null) return null
        var c: Class<*>? = o.javaClass
        while (c != null) {
            val f = c.declaredFields.firstOrNull { it.name == name }
            if (f != null) {
                f.isAccessible = true
                return f.get(o)
            }
            c = c.superclass
        }
        return "?"
    }

    override fun install(ctx: HookContext) {
        val policy = ctx.findClass("com.android.server.wm.DisplayPolicy")
        val apply = policy.declaredMethods.single { it.name == "applyPostLayoutPolicyLw" }
        ctx.module.hook(apply).intercept { chain ->
            val r = chain.proceed()
            runCatching {
                val win = chain.getArg(0) ?: return@runCatching
                val ar = field(win, "mActivityRecord") ?: return@runCatching
                val attrs = chain.getArg(1)
                val s = "affect=${call(win, "canAffectSystemUiFlags")} arVisible=${call(ar, "isVisible")} " +
                    "tf=${call(call(ar, "getTaskFragment"), "canAffectSystemUiFlags")} pip=${field(ar, "mWaitForEnteringPinnedMode")} " +
                    "type=${field(attrs, "type")} full=${call(attrs, "isFullscreen")} apr=${field(field(attrs, "insetsFlags"), "appearance")} " +
                    "frame=${call(win, "getFrame")} top=${field(chain.thisObject, "mTopFullscreenOpaqueWindowState") === win} " +
                    "regions=${field(chain.thisObject, "mStatusBarAppearanceRegionList")}"
                if (last[win] != s) {
                    last[win] = s
                    ctx.log("SYSBAR ${SystemClock.uptimeMillis()} win $win $s")
                }
            }.onFailure { ctx.logError("SYSBAR probe win", it) }
            r
        }
        val update = policy.declaredMethods.single { it.name == "updateSystemBarAttributes" && it.parameterCount == 0 }
        ctx.module.hook(update).intercept { chain ->
            val r = chain.proceed()
            runCatching {
                val p = chain.thisObject
                val s = "regions=${field(p, "mStatusBarAppearanceRegionList")} relaunching=${field(p, "mRelaunchingSystemBarColorApps")} " +
                    "focused=${field(p, "mFocusedWindow")} top=${field(p, "mTopFullscreenOpaqueWindowState")} ctl=${field(p, "mSystemUiControllingWindow")} " +
                    "lastApr=${field(p, "mLastAppearance")}"
                if (s != lastSent) {
                    lastSent = s
                    ctx.log("SYSBAR ${SystemClock.uptimeMillis()} update $s")
                }
            }.onFailure { ctx.logError("SYSBAR probe update", it) }
            r
        }
        ctx.log("SYSBAR probe on")
    }
}
