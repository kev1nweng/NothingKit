# 启动器动画重写方案（iOS 26 观感 + ColorOS 打断）

资料：`01-ios26-spec.md`（iOS 26.1 SpringBoard 反编译常量）、`02-nothing-pipeline-map.md`（Nothing 启动器链路）、`03-spring-engine-math.md`（弹簧数学）、`04-coloros-oxygenos.md`（ColorOS 架构）。

## 结论

1. **之前两次失败的根因不在曲线形状。** 固定时长曲线没有速度状态，被打断只能重启曲线；androidx `SpringAnimation` 逐帧链式积分、参数（stiffness/damping）难调，还带着 Nothing 的三个独立时钟。新方案：**解析解弹簧 + 单一帧时钟 + 原地重定目标**。
2. **iOS 26 的"带形变"有了确切来源**（iOS 26.1 SpringBoard 反编译）：
   - 窗口拆成三组弹簧：layout（边界/长宽比）、position（中心）、scale，参数各不相同，彼此错相就是"形变"；
   - 加上 iOS 26 新增的 **genie 网格变形**：靠近图标的行弹簧快（response ×0.5），远端慢（×1.5），窗口像被"倒进"图标。
3. **ColorOS 的打断之所以好**：
   - 窗口 6 根独立弹簧，被打断时原地改目标（位置和速度都保留）；
   - 每次转场是一条记录，下一次从上一次的活状态接续，并复用同一个图标层；
   - 窗口在独立的高优先级线程上按 vsync 推进，主线程忙不会卡窗口；
   - 有防抖/延迟启动的时间窗。
4. **iOS 的打断其实也是同一套原理**（全部弹簧可重定目标并带速度），只是它的状态机限制多（例如变形开始后 0.25 s 内忽略点击）。所以动画手感取 iOS 的参数，打断逻辑取 ColorOS 的"记录链 + 原地重定目标 + 图标层复用"。

## 引擎（新文件 `xposed/motion/`）

- **`Spring`**：参数 (response, ζ)，绝对单位。
  - 状态 (x₀, v₀, target, t₀)，按 t = 帧时间 − t₀ 用闭式解求值，不累积 dt。
  - `retarget(target, T)`：在 T 求出 (x, v) 再重设起点，速度精确连续。
  - 静止判据用能量幅度 √(x² + (v/ω)²) < ε，不会停在零点上。
  - 解析的 v(t)、a(t) 直接用于形变，不用数值微分。
- **`MotionClock`**：每个启动器进程一个 Choreographer 回调，所有弹簧共用同一帧时间（优先用 `postVsyncCallback` 的预期呈现时间）。弹簧全部静止后注销。
- **`WindowMotion`**：一个窗口的运动状态。
  - position (cx, cy)、scale、layout（裁剪高宽比）、圆角、alpha 各一组弹簧；
  - 再加 genie 近似：上下边各一根 layout 弹簧，response 按 iOS 公式 ×(1 ± 0.5g)，g 由图标相对窗口的竖直位置算出（先把窗口位置按速度外推 0.15 s）。
  - 输出为 matrix + crop + radius + alpha，写进 Nothing 已有的 `SurfaceTransactionApplier`。窗口、浮动图标、模糊在同一事务、同一帧提交。
- **`TransitionRecord`**：每个任务一条记录（活弹簧、图标层）。新转场先查上一条记录：同一任务或同一图标时接管其弹簧（重定目标），并复用 `LaunchIconLift` 的图标层，不 finish 再重建。

## 参数（iOS 26.1 实值，Android stiffness = (2π/response)²）

| 场景 | 弹簧 (ζ / response) |
|---|---|
| 点图标打开 | genie 全屏放大 ζ 1.0，response 中心行 ≈0.30 / 边缘行 ≈0.34（iPhone 值在 26.1 常量表里未解出；这是用 home-gesture 版 1.1 / 0.30–0.34 推的） |
| 上滑回桌面·跟手 | scale = 1 − ty/(0.7H)，窗口底边始终在手指下；scale 低于 0.4 时橡皮筋；跟手平滑 0.577 / 0.145 |
| 上滑回桌面·松手 | layout 1.1 / 0.425（顶行）–0.375（底行）；position 0.8 / 0.45 – 0.86 / 0.55；scale 0.84 / 0.55 |
| 松手速度注入 | position：vx 100%、vy 30%；scale 速度 1.4·vy/H（上限 10）；快甩（vy 3000→5000）时 layout response ×1→0.7 |
| 非手势关闭 / 从多任务打开 / 进出多任务 | 1.0 / 0.336 |
| 桌面（应用内 → 桌面） | 图标和 dock 缩放 0.88↔1（0.88 / 0.70）；不透明度 0.95↔1（1.0 / 0.23）；模糊 1↔0（0.776 / 0.574）；变暗 0.5；**壁纸不缩放** |
| 快速切换 | 0.845 / 0.531 |
| 文件夹 | 临界阻尼 ≈0.34 |
| 圆角 | 打开 0.06 s、关闭 0.12 s 后回到图标圆角 × 缩放的关系 |

## 接入点（不动 Nothing 的状态机）

- **时钟**：`RectFSpringAnim`。
  - 原构造照常，弹簧不再启动。
  - `start / end / cancel / reverseToOpen / onTargetPositionChanged` 转给 `WindowMotion`。
  - 每帧写 `mCurrentCenterX / mCurrentY / mCurrentScaleProgress` 并调私有的 `onUpdate()`。
  - 全部静止，且最后一帧已提交之后，再置三个 ended 标志并调 `maybeOnEnd()`。
  - `end()` 必须在同一调用内吸附到终点并结束。
  - 打开、按键关闭、上滑回桌面、反向重开、多应用打开都经过这个类。
- **几何**：`SpringAnimRunner.onUpdate` 和 `SwipeUpAnimationLogic.SpringAnimationRunner.onUpdate`。
  - 保留 `FloatingIconView.update`、`mHomeAnim.setPlayFraction`、`mMatrix / mCropRect` 字段。
  - 矩阵、裁剪、圆角、alpha 换成引擎输出。
- **时长闸门**：缩短或去掉打开时那个 500 ms 的假动画和关闭时 350 ms 的，否则 Shell 的 finish 和 `y8.e` 的禁触都会被它们拖住。
- **速度**：Nothing 的上滑回桌面从静止开始（`new PointF()`），要从 `animateToProgressInternal` 的速度参数里取出来，按 iOS 比例注入。
- **桌面侧**：`y8.l / y8.w / y8.j`（`DexQueries.ZOOM / DEPTH_SPRING`）改由同一时钟驱动。
  - 图标缩放 0.88 加模糊和变暗；壁纸缩放归 0，这样 `WallpaperZoomFollow` 的不同步问题也一起消失。
  - 模糊仍走 `OneLayerBlur`，和窗口同一事务。
- **上滑中打断正在打开的应用**：`TaskViewSimulator.needAnimation` 直接读引擎的活状态（位置加解析速度），不再嗅探 `SurfaceControl.Transaction`。
- **动画器路径**（进出多任务、从多任务启动、文件夹、抽屉）：用预算好的弹簧插值器，时长取静止时间，初始斜率取速度，保留原有的结束回调。
- **保留**：`hookChangedLaunchTarget / hookLaunchAfterHomeFinish`（点按落在空档的问题）、`LauncherBlurGate` 的立即清模糊、`LaunchIconLift` 的提交后再 finish。
- **删除**：`Timed / CarryExpo / LaunchHandoff` 的事务嗅探、`hookAsyncSprings / SPRING_HOLDER`（死代码）。

## 分阶段（每阶段可单独开关、单独验收）

1. **引擎与开关**：`Spring / MotionClock / WindowMotion`；新建 Feature（新 pref key），开启时旧的 `LauncherAnimExpoHook` 窗口部分让位。用 JVM 小脚本验证闭式解、重定目标的连续性、静止判据。
2. **窗口接管**：打开、按键关闭、上滑松手（带速度）、反向重开、多应用打开。iOS 参数，三组弹簧，先不做 genie。
3. **桌面侧**：0.88 缩放、模糊、变暗同一时钟，壁纸不缩放。
4. **打断记录链**：上滑接管正在打开的应用、图标层复用、打断后状态精确接续；复测 `y8.e` 的 1000 / 300 / 400 ms 定时器。
5. **形变**：genie 上下边近似，以及可选的应变（沿速度方向拉伸、面积守恒，经临界阻尼平滑），上真机看非均匀矩阵下的圆角。
6. **跟手**：iOS 的底边跟手公式，以及多任务、快速切换、文件夹、抽屉的弹簧插值器。
7. **可选**：窗口驱动挪到 URGENT_DISPLAY 线程（ColorOS 做法，接管后丢弃主线程对同一 leash 的迟到写入），用于主线程卡顿时窗口不停顿。

## 需要你拍板

1. **genie 怎么做**：
   - A：上下边两根弹簧的近似（便宜、稳）；
   - B：关闭时把任务截图画成网格（`drawBitmapMesh`，真 genie，但窗口内容在飞回时是静态的，风险高）。
   - 建议先 A。
2. **壁纸**：按 iOS 应用内不缩放壁纸、只缩放图标（建议），还是保留 Nothing 的壁纸缩放？
3. **开关**：新功能独立开关、保留旧实现做回退（建议），还是直接替换？
4. **线程**：先主线程加单一时钟，卡顿明显再做第 7 步（建议），还是一开始就上独立线程？

## 风险

- 结束时机：最后一帧提交后才结束，否则图标丢一帧。
- dexopt 内联：`getCornerRadius / isEnded / isReverse` 这类小方法会被内联，接入时要对调用方去优化。
- `y8.e` 的定时器假设的是 Nothing 原来的时长；动画变短后，什么算反向重开、什么算多开、什么算新启动的判定会变，需要复测。
- 非均匀矩阵下，SurfaceFlinger 的裁剪和圆角在缩放前的图层空间里算，圆角可能变椭圆，要上真机验证。
- 模糊开销，以及温控（≥3 时模糊被关闭）。
- 通知启动走 SystemUI，不在这次范围内。
