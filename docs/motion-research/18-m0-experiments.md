# 18 · M0 真机实验记录

对应 `docs/launcher-director.md` 附录 B。设备：launcher 5.0.6，dexopt 状态 `speed-profile`（bg-dexopt），所以下面的命中次数都是 dexopt 之后的结果。

工具：`setprop debug.nothingkit.trace <flags>` 后重启 launcher。`e` 事件源表，`c` 每帧来源计数，`f` 帧内顺序，`d` 景深写入，数字是 `M0Probe` 里的主动实验。不设属性时一个 hook 都不装。场景脚本在手机的 `/data/local/tmp/nk_scen.sh`（每步先检查焦点窗口）。

## 已完成

| # | 结果 | 结论 | 对方案的影响 |
|---|---|---|---|
| 1 | Choreographer 和 ViewRootImpl 的两个后台门控，在手势开始、飞行开始、以及全部场景的每一帧里都是 false | 通过 | §2.5 不变 |
| 2 | 模块注册的 `CALLBACK_INSETS_ANIMATION` 每帧都跑，顺序固定为 `0 1 [v] [a] 2 I 3 p D 4`：在框架 animator（v）和 androidx 弹簧（a）之后，在遍历和绘制之前；回调里 invalidate 的根视图同帧绘制 | 通过，但见下面的"launcher 不绘制的帧" | §2.5 的提交规则要改写 |
| 3 | 测试图层每帧设一个递增的位置。只用跟帧提交 90 帧：0 次乱序。只用直接提交 90 帧：0 次乱序。交替 180 帧：10 次乱序 | 混用不通过 | 维持"同一个图层不混用"，并且切换前必须冲刷 |
| 8 | `BaseContainerInterface$AnimationFactory.setRecentsAttachedToAppWindow`（接口默认方法）hook 安装不报错，但全部场景命中 0 次 | 不通过 | §2.2：改 hook 调用方 `DefaultAnimationFactory.onAttachedToWindowStateUpdated`（每个手势命中 4 次左右） |

## 新发现（方案里没有的）

1. **launcher 在打开飞行的大部分时间里不绘制。** 点图标后约 190ms 收到 `onStop`，之后的约 70 帧（580ms）弹簧还在跑，但根视图只有 pre-draw 没有 draw，随后连 pre-draw 也没有（帧模式 `01va2I3p4` → `01a2I34`）。回桌面的手势开始后要等 `onStart`/`onResume` 之后才恢复绘制，中间有 1–2 帧同样不绘制。所以：
   - 跟帧提交在这些帧里不会执行，事务会积压到下一次绘制。打开飞行在 `onStop` 之后必须用按序的直接提交。
   - "launcher 是否在绘制"不能从生命周期猜，要以根视图本帧是否真的 draw 为准（或者以 `ViewRootImpl` 的可见状态为准），并且切换提交方式的那一帧要先冲刷。
   - 画在 launcher 窗口里的东西（包括现在的浮动图标）在这段时间里不会更新。
2. **起始事务的时序**（实验 10 的初步数据，2 次打断）：`onGestureStarted`（主线程）→ 12ms 后启动动画被取消（`putData`、`RectFSpringAnim.end`、`cancel`，主线程）→ 再过 4–5ms `buildStartTransaction` 在 binder 线程执行。也就是说后继标记**晚于**取消 4–5ms，在 2 帧之内。还需要 50 次的统计。
3. **`LauncherAnimationRunner.onAnimationStart` 和 `onAnimationCancelled` 都在 binder 线程到达**，随后才投递到主线程。连点两次图标的实测序列：`onAnimationStart` → 68ms 后 `onAnimationCancelled`（binder）→ 第二次 `onAnimationStart` → 主线程上先 `putData`/`end`/`cancel` 旧飞行，再建新飞行；`startActivitySafely` 和 `getActivityLaunchOptions` 各被调两次。转移表里 `LaunchStarted` 要允许在同一任务的 `Open` 记录还活着时再次到达。
4. `getWindowAnimationToHomeInternal` 在 `SwipeUpAnimationLogic` 里，不在 `AbsSwipeUpHandler`。
5. `GestureState.setEndTarget` 的 1 参数重载从未命中，2 参数的每次手势命中 1 次（方案已经按 2 参数写）。
6. `MotionPauseDetector.updatePaused` 每个触摸样本调用两次，参数多数时候不变；`PauseChanged` 要自己去重。监听对象是 `AbsSwipeUpHandler$2` 这样的编号匿名类，和方案的判断一致。
7. `adb shell input` 每条命令有几百毫秒且不稳定的启动延迟，做不了 50ms 级的时序。需要触摸回放工具（写 `/dev/input/event*`）。

## 每帧来源的命中次数（dexopt 后）

一次"打开 → 上滑回家"里：`SurfaceTransaction.forSurface` 约 300 次，`TransformParams.createSurfaceParams` / `applySurfaceParams` 约 95 次，`TaskViewSimulator.onBuildTargetParams` 12–13 次（等于拖动帧数），`SwipeUpAnimationLogic.updateDisplacement` 14 次，`AbsSwipeUpHandler.applyScrollAndTransform` 约 20 次。这些"小"方法在 dexopt 后都还能命中。是否和未编译时次数相同，还要在 `cmd package compile --reset` 之后对比一次。

## 还没做

4–7、9（未编译对比）、10（50 次统计）、11–18、20、21。19 需要第二段 iOS 录屏。
