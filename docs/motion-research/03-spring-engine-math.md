# Spring / deformation engine math (research agent report, 2026-12-05)

## Apple spring model
- m = 1, k = (2π/response)², c = 4π·ζ/response. ζ = 1 − bounce (bounce ≥ 0), 1/(1+bounce) (bounce < 0). Verified with SwiftUI doc: Spring(duration 0.5, bounce 0.3) → k 157.9, c 17.6.
- Presets (response 0.5): smooth ζ 1, snappy ζ 0.85 (bounce 0.15), bouncy ζ 0.7 (bounce 0.3). Legacy .spring(): response 0.55, ζ 0.825.
- WWDC23 10158: duration is perceptual; retarget keeps the velocity it had; avoid bounce > 0.4.
- WWDC18 803: expose only ζ + response; start at ζ 1, add overshoot only when the gesture has momentum (Now Playing open ζ 1, swipe dismiss ζ 0.8); use touch history for velocity; fully redirectable; projection then snap.
- UIKit initialVelocity is normalized (v / distance), 0 at zero distance (drops momentum) → use absolute units.

## Retarget
- Linear ODE → additive animations ≡ re-solve from current (x, v). Exact while ζ, response stay the same.
- Motion (framer) spring.ts: closed form, retarget; duration-based springs drop inherited velocity (L311) = our old hitch.
- Compose SpringSimulation closed form; Animatable carries velocity. dynamicanimation SpringForce chains closed form per frame (float drift, frame-timing dependent). Wave: semi-implicit Euler per frame + fixed settle time (cuts motion). Rebound: RK4 at 1ms.
- Material 3 tokens: standard spatial ζ 0.9 k 1400/700/300; effects ζ 1 k 3800/1600/800. Expressive spatial 0.6/800, 0.8/380, 0.8/200. Response = 2π/√k: standard spatial 0.17/0.24/0.36 s; effects 0.10/0.16/0.22 s.

## Gesture hand-off
- VelocityTracker: LSQ2 default for X/Y, 40ms pause → 0.
- Projection: (v/1000)·rate/(1−rate), rate 0.998 normal / 0.99 fast (per ms).
- Rubber band: x·d·c/(d + c·x), c 0.55.

## Deformation
- No reverse-engineered numbers for iOS 26 launch/close or Liquid Glass elasticity found.
- Kyant0/AndroidLiquidGlass: value spring(1, 1000); velocity spring(0.5, 300) on normalized VelocityTracker; press scaleX/scaleY ζ 0.6/0.7 at k 250 (out of phase wobble); slider: v = vel/10, scaleX /= 1 − clamp(0.75v, ±0.2), scaleY *= 1 − clamp(0.25v, ±0.2).
- liquid_glass_easy (Flutter): deformation from acceleration (stretch on launch, squash on braking).
- Proposed model: strain e = clamp(kv·v/vRef + ka·a/aRef, ±eMax) with analytic v, a (a = −ω²x − 2ζωv); smooth e with a critically damped spring (response 0.12–0.18 s); s∥ = 1+e, s⊥ = 1/(1+e). eMax 0.08–0.15 windows. Alternatively separate springs per property group (center, size, radius) with slightly different ζ/response → lag reads as deformation.

## Engine
- One clock per frame: Choreographer doFrame, better postVsyncCallback expected presentation time. Closed form at t = T − t₀, never accumulate dt. t₀ = frame of release/retarget.
- Spring state (x₀, v₀, target, t₀, ω, ζ); retarget = evaluate at T, reset origin. Removes CarryExpo / LaunchHandoff fits except when taking over motion we didn't drive.
- Starting values: spatial open response 0.40–0.45 ζ 0.85–0.9; close response ~0.45, ζ 0.8 with momentum else 1. Effects (alpha, blur, zoom) ζ 1 response 0.15–0.25, clamp mapped ranges.
- Settle: A = sqrt(x² + (v/ω)²) < ε (monotone non-increasing). ε 0.3px geometry, 1e-3 scale, 2e-3 alpha, 0.25px blur.

```kotlin
// x = displacement from target, w = 2π/response, a = ζw; |ζ−1| < 1e-4 → critical
// ζ < 1
val wd = w*sqrt(1-z*z); val B = (v0 + a*x0)/wd; val e = exp(-a*t)
x = e*(x0*cos(wd*t) + B*sin(wd*t))
v = e*((B*wd - a*x0)*cos(wd*t) - (x0*wd + a*B)*sin(wd*t))
// ζ == 1
val C = v0 + w*x0; val e = exp(-w*t)
x = e*(x0 + C*t);  v = e*(v0 - w*C*t)
// ζ > 1
val s = w*sqrt(z*z-1); val r1 = -a + s; val r2 = -a - s
val c2 = (v0 - r1*x0)/(r2 - r1); val c1 = x0 - c2
x = c1*exp(r1*t) + c2*exp(r2*t);  v = c1*r1*exp(r1*t) + c2*r2*exp(r2*t)
```

Sources: developer.apple.com/documentation/swiftui/spring, WWDC23 10158, WWDC18 803, WWDC25 219, github.com/jtrivedi/Wave, motiondivision/motion spring.ts, facebookarchive/rebound-js, androidx SpringForce, MDC Motion.md, AOSP VelocityTracker.cpp, Kyant0/AndroidLiquidGlass, pub.dev liquid_glass_easy, gist originell/6961057.
