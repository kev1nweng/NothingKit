package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.app.BroadcastOptions
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.NavHandleContract
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Tells the launcher when the light reveal scrim starts to cover the screen ([NavHandleContract]).
 * It starts 0.2–0.5 s after the power key, later over an app than over the home screen, so the
 * launcher can't time it from the lock state. Only going to sleep takes the amount down from 1.
 *
 * The lockscreen scene also hides the navigation bar as soon as the phone dozes
 * (`SceneContainerViewModel.updateNavigationBarVisibility`), which takes the handle's whole
 * window away in the frame the dimming starts: that is held until the screen is dark.
 */
object SleepDimSignalHook : Hook {
    override val feature = Features.LOCKSCREEN_HIDE_NAV_HANDLE
    override val targets = setOf(Packages.SYSTEM_UI)

    /** The amount below which the scrim counts as dimming. */
    private const val DIMMING = 0.995f

    /** From the start of the dimming until the screen is dark, and without a dimming at all. */
    private const val DARK_MS = 250L
    private const val HOLD_MAX_MS = 900L

    // Main thread.
    private val handler = Handler(Looper.getMainLooper())
    private var revealed = true
    private var dimAt = 0L

    /** The insets controller whose hide is held, and the hide. */
    private var heldBy: Any? = null
    private var held: Runnable? = null
    private var releasing = false

    override fun install(ctx: HookContext) {
        val set = ctx.findClass("com.android.systemui.statusbar.LightRevealScrim")
            .getDeclaredMethod("setRevealAmount", Float::class.javaPrimitiveType)
        ctx.module.hook(set).intercept { chain ->
            val amount = chain.getArg(0) as Float
            if (revealed && amount < DIMMING) {
                revealed = false
                dimAt = SystemClock.uptimeMillis()
                held?.let {
                    handler.removeCallbacks(it)
                    handler.postDelayed(it, DARK_MS)
                }
                runCatching { send(chain.thisObject as View) }.onFailure { ctx.logError("Sleep dim not sent", it) }
            } else if (amount >= DIMMING) {
                revealed = true
            }
            chain.proceed()
        }
        installHold(ctx)
    }

    private fun installHold(ctx: HookContext) = runCatching {
        val int = Int::class.javaPrimitiveType!!
        val insets = ctx.findClass("android.view.InsetsController")
        val hide = insets.getDeclaredMethod("hide", int)
        val navigation = WindowInsets.Type.navigationBars()
        ctx.module.hook(hide).intercept { chain ->
            val sinceDim = SystemClock.uptimeMillis() - dimAt
            if (releasing || chain.getArg(0) != navigation || Looper.myLooper() != Looper.getMainLooper() ||
                !revealed && sinceDim >= DARK_MS
            ) return@intercept chain.proceed()
            drop()
            val controller = chain.thisObject
            val run = Runnable {
                drop()
                releasing = true
                try {
                    hide.invoke(controller, navigation)
                } catch (e: ReflectiveOperationException) {
                    ctx.logError("Navigation bar not hidden", e)
                } finally {
                    releasing = false
                }
            }
            heldBy = controller
            held = run
            handler.postDelayed(run, if (revealed) HOLD_MAX_MS else DARK_MS - sinceDim)
            null
        }
        ctx.module.hook(insets.getDeclaredMethod("show", int)).intercept { chain ->
            if (heldBy === chain.thisObject && chain.getArg(0) as Int and navigation != 0) drop()
            chain.proceed()
        }
    }.onFailure { ctx.logError("Navigation bar's hide not held while the screen dims", it) }

    private fun drop() {
        held?.let(handler::removeCallbacks)
        held = null
        heldBy = null
    }

    private fun send(scrim: View) {
        val intent = Intent(NavHandleContract.ACTION_DIM).setPackage(Packages.NOTHING_LAUNCHER)
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
        scrim.context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle())
    }
}
