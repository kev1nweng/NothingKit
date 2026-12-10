package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The unlock sound is played by `KeyguardViewMediator.onKeyguardExitFinished`, which stock reaches
 * twice in one unlock when the fingerprint unlocks within about a second of locking: the exit
 * finishes at once (wake and unlock), then the still sleeping device shows AOD, WM merges that
 * "keyguard appearing" transition into the going-away one and cancels it, and
 * `handleCancelKeyguardExitAnimation` finishes the exit again (60–200ms later, so two sounds at a
 * varying gap). The sound plays once per unlock: again only after the keyguard was shown or the
 * lock sound played.
 *
 * And some unlocks never reach it: a fingerprint as the keyguard is still being shown ("showing
 * in the middle of hiding") hides it with no exit animation at all. [FALLBACK_MS] after an unlock
 * (`handleHide`) with no sound and the keyguard still gone, it is played here.
 */
object UnlockSoundOnceHook : Hook {
    override val feature = Features.UNLOCK_SOUND_ONCE

    /** Stock's own sound comes 60–520ms after `handleHide`. */
    private const val FALLBACK_MS = 700L

    @Volatile private var played = false
    @Volatile private var hideSeq = 0

    override fun install(ctx: HookContext) {
        val mediator = ctx.findClass("com.android.systemui.keyguard.KeyguardViewMediator")
        val playSounds = mediator.getDeclaredMethod("playSounds", Boolean::class.javaPrimitiveType)
        val exitFinished = mediator.getDeclaredMethod("onKeyguardExitFinished", String::class.java)
        val handleShow = mediator.declaredMethods.single { it.name == "handleShow" && it.parameterCount == 1 }
        // A small private method: keep its callers from inlining it.
        mediator.declaredMethods.filter { it.name == "onStartedGoingToSleep" }.forEach { ctx.deoptimize(it) }
        ctx.deoptimize(exitFinished)

        val handleHide = mediator.declaredMethods.single { it.name == "handleHide" && it.parameterCount == 0 }
        val phoneState = mediator.getDeclaredField("mPhoneState").apply { isAccessible = true }
        playSounds.isAccessible = true
        val main = android.os.Handler(android.os.Looper.getMainLooper())

        ctx.module.hook(handleShow).intercept { chain ->
            played = false
            hideSeq++
            chain.proceed()
        }
        ctx.module.hook(handleHide).intercept { chain ->
            val self = chain.thisObject
            val seq = ++hideSeq
            main.postDelayed({
                if (seq == hideSeq && !played && phoneState.get(self) == android.telephony.TelephonyManager.EXTRA_STATE_IDLE) {
                    ctx.log("Unlock sound: stock played none for this unlock")
                    runCatching { playSounds.invoke(self, false) }
                }
            }, FALLBACK_MS)
            chain.proceed()
        }
        ctx.module.hook(playSounds).intercept { chain ->
            if (chain.getArg(0) as Boolean) {
                played = false
                return@intercept chain.proceed()
            }
            if (played) {
                ctx.log("Unlock sound: second one in this unlock skipped")
                return@intercept null
            }
            played = true
            chain.proceed()
        }
    }
}
