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

## 用户手动复现的两个画面问题（现有实现，de1afa4）

adb 录屏 30 秒（90000 时基，逐帧），用户反复"上滑回家 → 约 500ms 后点同一图标反向重开 → 再上滑"，以及慢速上滑进多任务。对背景区域（左下角 170×560）逐帧量平均亮度和梯度能量（越大越清晰）。

1. **松手瞬间的抽动**。松手那一帧梯度能量 0.77 → 0.85，下一帧回到 0.80，之后平滑下降；亮度同一帧 +1。左下角窄条的亮度在同一帧 153.8 → 166–179 → 158–164（30 秒里 5 次松手都有，幅度不同）。屏幕上方的背景条同一时刻不变。带 `d` 的日志显示景深在松手前后是连续的（0.7006 → 0.7003 → 0.6466），只是松手那一次写入来自另一个调用栈。所以不是景深跳变，候选原因有两个，还没有区分：
   - 松手时 `WallpaperZoomFollow.restForLanding` 把图标缩放临时放回静止值去读落位矩形，这一帧被画了出来（被模糊的 dock 位移一帧）；
   - `LauncherBlurGate` 在景深由升转降时换了一条半径映射。
2. **关闭末尾的模糊突变**。松手后约 0.4s，梯度能量在一帧内 0.63 → 1.19，之后保持。这是离开单层模糊（RackDefocus）换到 `RenderEffect` 高斯模糊的那一帧，两种模糊在同一半径下观感不同。
3. **慢速进多任务时其他卡片是模糊的**。日志：`setEndTarget(RECENTS)` 之后 257ms 才 `oneLayer OFF`。这 257ms 里卡片画在 launcher 窗口里，在单层模糊之下。这是现有实现里明写的取舍（等图标淡出再离开单层）。

对应方案：1 和 2 属于 §5.5 Blur 通道（半径只有一个写入者，方式切换只在不可见时发生）和 §5.3 HomeScale（读落位矩形不再改视图）；3 属于 §5.5 的内容三态和卡片入场门控。上面的逐帧梯度能量和亮度就是 M3 的回归检测：松手帧不允许单帧尖峰，全程不允许一帧内翻倍。

## 实验 10：启动被上滑打断时的时序（50 次，触摸回放）

工具：`tools/touch/run.sh`（直接写触摸屏设备，8ms 一个采样点）。点图标后 50–420ms 开始上滑，50 次全部打断成功。相对 `onGestureStarted`（主线程）：

| 事件 | 线程 | 最早 | 中位 | 最晚 |
|---|---|---|---|---|
| 启动飞行被取消（`putData` → `RectFSpringAnim.end` → `cancel`） | 主 | +10ms | +16ms | +40ms |
| `buildStartTransaction`（带 `TransitionInfo` 的重载） | binder | +14ms | +23ms | +48ms |
| `onRecentsAnimationStart` | 主 | +17ms | +29ms | +59ms |

**顺序是固定的：先取消，再起始事务**，50 次里起始事务比取消晚 3–14ms（中位 5ms）。方案 §2.3 写的是"先后不定，等 2 帧"。按实测改成：

- 取消到达时一定还没有后继标记，所以"取消且没有标记"是常态，不是异常。此时主线程已经处理过 `AppSwipeStart`，记录知道后继要来。
- 等待时间 2 帧（120Hz 下 16.6ms）离实测最大值 14ms 太近，改成 50ms（看门狗用真实时间）。
- 起始事务 hook 读快照时，主线程上的启动飞行已经停了 3–14ms，所以快照必须在取消之后继续按原速度外推，否则新 leash 起步时落后 1–2 帧的位移。

## 实验 11：飞行期间吞掉宿主的写入

`SurfaceTransaction.forSurface` 在飞行期间对任务 leash（名字含 `Task=`）返回宿主自带的 `MockProperties`。三次飞行（打开、上滑关闭、打开）：被吞掉 118 / 152 / 120 次，同期到达这些 leash 的 `Transaction.setMatrix` 为 **0**，启动和关闭都正常结束。launcher 当时是 `speed-profile`。**通过。**

顺带的发现：

- 飞行期间经过 `forSurface` 的图层还有 `Overview Blur`、launcher 自己的 `VRI-…`、壁纸的 leash。过滤必须按图层身份，不能"飞行期间全吞"。
- 打开飞行结束时**不调用** `RectFSpringAnim.end()`（日志里只有关闭有）。打开的结束要靠 `AnimationResult.setAnimation` 登记的结束，和方案 §2.2 一致。
- 探针里对 `RectFSpringAnim.end` 和 `onUpdate` 加的第二个 hook 没有被调用（同一方法上已有 `FluidWindowHook` 和 trace 的 hook）。原因没有查清。适配层按"每个方法只装一个 hook，内部分发"来写，不叠加自己的 hook。

## 实验 12：手指不动时偏移继续衰减

拖动开始时加 300px 的偏移（临界阻尼，response 0.15s），在 `TaskViewSimulator.onBuildTargetParams` 之后把"宿主矩阵 × 偏移"写回同一个属性对象；偏移不为零期间每帧调一次宿主的 `applyScrollAndTransform()`。手指上移 240px 后停 400ms：宿主的 y 停在 136.6 不变，偏移每 8ms 写一次，从 255 平滑衰减到 0.05 以下，没有停顿；之后继续上滑、松手回家正常。**通过。**（只验证了写入路径每帧都走到；没有用图层轨迹核对屏幕上的值。）

## 实验 9：未编译状态的对比（没做成）

`cmd package compile --reset` 之后 launcher 变慢，同一套脚本的时序对不上（打断没被识别成手势），对比不成立，放弃。结论只基于 `speed-profile` 状态：除了接口默认方法（实验 8）和 `setEndTarget` 的 1 参数重载，§2.2 表里跑到的来源都能命中，每帧来源的次数和帧数相符。

**副作用**：`--reset` 会清掉 launcher 的运行时 profile，之后 `compile -m speed-profile` 因为没有 profile 只得到 `verify`。已经用约 1 分钟的脚本操作重新生成 profile（`kill -USR1` 强制保存，31KB）并重新编译回 `speed-profile`，但这份 profile 比原来 bg-dexopt 用的那份小，热路径覆盖可能不全，系统下次空闲维护时会自行补全。以后不要再对 launcher 用 `--reset`。

## 实验 17：推迟

脚本生成的直线滑动不代表真人的手势，慢速上滑还会碰到小窗提示。改到 M1 的影子模式里，用真实使用统计。

## 还没做

4–7、13–16、18、20、21（图标层原型、模糊方式、交接、卡片），19 需要第二段 iOS 录屏。

## 实验 19：iOS 的 dock 图标和远处图标的关闭落位（模拟器）

没有 iOS 真机，改用本机的 iOS 模拟器：Xcode 26.2，运行时 **iOS 27.0**（24A5380i，不是 26），iPhone 17 Pro，3x。模拟器跑的是真的 SpringBoard。`simctl io recordVideo` 录屏，运动时约 60fps；上滑由脚本注入（150ms，从底边到屏幕中部）。录像保存在 `.local-research/ios-ref/ios27-sim-dock-corner-close.mov`。模拟器设备名 `NK iPhone 17 Pro`，以后可以反复用。

**dock 图标（Messages），按颜色逐帧跟踪，单位是 3x 像素：**

| 时刻 | 落位图标中心 y | 落位图标宽 | 相邻 dock 图标（Safari）中心 y / 宽 |
|---|---|---|---|
| 4.250 | 2316.0 | 168 | 2377.5 / 144 |
| 4.303 | 2383.0 | 177 | 2390.0 / 149 |
| 4.348 | 2412.5 | 184 | 2400.0 / 151 |
| 4.382 | 2419.5 | 188 | 2404.5 / 152 |
| 4.430–4.465 | **2422.5** | 189–192 | 2409.5–2411.5 / 152 |
| 4.530 | 2419.0 | 192 | 2414.0 / 154 |
| 4.663 之后 | 2416.5（静止） | 192 | 2416.0 / 154（静止） |

- 中心越过静止槽位 **6px（2pt）**，沿运动方向，约 0.2s 后回到静止位置。x 方向 0.5px。
- 尺寸单调增长到 192，**没有过冲**。
- 落位图标到达并越过静止位置时（4.35–4.47），相邻图标还在缩放途中（位置和尺寸都还没到）。按相邻图标反推的桌面缩放，4.348 时"缩放后的槽位"在 y=2400.5，而落位图标在 2412.5，已经越过它 12px 朝静止槽位去。所以目标是**静止槽位**，不是缩放后的槽位。

**远处图标（Calendar，左侧第三行）**：白色图标和相邻的白色图标连成一片，只能量左边缘：从右侧到达，越过静止位置约 2px 后回来；同一时刻右侧的 News 图标（红色）宽度 109–110/112，还在缩放途中，约 0.25s 后才到位。

**结论**：和报告 13 一致（中心落在静止槽位并有小幅过冲，尺寸不过冲，周围图标此时还在缩放）。方案 §5.1 的落位目标不改。过冲量在这次是 2pt，报告 13 的那段是约 11px，取决于松手速度；M7 拟合时用模拟器按不同速度多录几组。

**附带得到的桌面缩放曲线**（News 图标宽度 / 112）：0.884 → 0.955（+48ms）→ 0.973（+98ms）→ 0.99（+167ms）→ 1.0（约 +400ms）。

## M1 影子模式的第一轮真机结果（2026-12-06）

`setprop debug.nothingkit.trace s` 后重启桌面：`DirectorShadow` 把宿主的事件翻译成核心事件，喂给一个什么都不驱动的 `Director`，逐条写日志。14 组事件来源全部装上。跑过的场景：打开后上滑回家、慢速上滑（进小窗）、启动中上滑、预测性返回、关闭中再点同一图标、桌面上滑、进多任务、点多任务卡片、快速切换、上滑后滑回应用。**全部回到静止，异常计数 0，跳变计数 0，没有看门狗触发。**

**和方案一致的：**

- 启动被上滑打断：`AppSwipeStart` → `FlightCanceled`（记录进入"等后继"）→ `LeashAttached`（进入跟手）。4 次都在等待期内接上。
- 关闭中再点同一图标：宿主走 `reverseToOpen`，同一条记录转成打开。
- 小窗：宿主先给终点 `HOME`，随后在 `getWindowAnimationToHomeInternal` 的最后一个参数为真时才是小窗；适配层在这里补发 `WINDOW_MODE`，不产生关闭飞行。

**新发现，已处理：**

| 发现 | 处理 |
|---|---|
| binder 线程到达的事件投递到主线程要等 **9–35ms**（19 次，中位 21ms），手势开始时主线程正忙。按主线程处理时刻算，取消到后继标记最长 39ms，离 50ms 的等待只差 11ms | 等待到期的判断不能只看主线程已处理的事件：有已到达、未处理的 binder 事件时不做超时判断（影子模式已这样做；正式的适配层按方案 §2.3 在 hook 里当场打标记） |
| 多任务里点**当前应用的卡片**：宿主只调用 `finishController(toHome = false)`，24ms 后状态变 `NORMAL`，再 5ms 后 launcher 才停止。这 5ms 里 HomeDemand 读成 `HOME` | 核心：`RecentsFinishSent(回到应用)` 推出"被盖住"。加了场景测试 |
| 多任务里点**其他卡片**走 `TaskViewUtils.composeRecentsLaunchAnimator`，原来的事件表里没有这个来源 | 加为 `LaunchStarted(不可接管)` 的来源 |
| `reverseToOpen` 之后没有 `LaunchEnded`（没有新的启动动画），记录要靠"到位"结束 | 正式实现里由我们自己的到位判断结束；影子模式用宿主飞行的结束代替 |
| 应用处于小窗时点它的图标：有 `LaunchRequested`，没有启动动画，launcher 直接停止 | 走已有的"无回调启动"合成事件；核心在这时清掉待定意图 |

**实验 17（推导的判定 vs 宿主终点）**：脚本注入 36 次上滑（终点高度 6 档 × 时长 3 档 × 停顿 2 档，先快后慢），加上各场景里的 16 次快速上滑，共 51 次有效，**不一致 0 次**（多任务 18、小窗 17、回家 16）。脚本手势覆盖不到真人的犹豫和斜向滑动，快速切换只测了 1 次；影子模式留着，日常使用时继续统计（`S 17` 行）。

**还没覆盖**：`SwipeCancel`、`ConsumerSwitched`、`LaunchAborted`、返回取消、配置变化、熄屏亮屏、launcher 重建，这些来源装上了但这一轮没有触发过。

## 实验 20：清掉打断数据后宿主的结束事务（由日志得出）

M0 的 50 次打断记录（`x10.log`）里，顺序每次都是：`putData`（主线程）→ `RectFSpringAnim.cancel` → `buildFinishTransaction`（主线程，取消后 0–1ms）→ `buildStartTransaction`（binder，再晚 3–14ms）→ `RemoteTargetGluer.applyTransitionSmoothData` 把数据交给 `TaskViewSimulator` 并 `removeData`。**结束事务总在起始事务之前构建，没有一次例外**；表里的数据在起始事务之后宿主自己就清掉了。所以"在我们写完起始事务之后清数据"碰不到结束事务。

要关掉 Nothing 的线性混合，只需不让 `TaskViewSimulator` 拿到数据（`setTransitionData(null)`）。读这份数据的只有混合本身（`needAnimation`、`onBuildTargetParams` 的分支、几个取值方法）和 `AbsSwipeUpHandler` 决定是否启动 `mOpenSmoothToRecents`。**通过**，§5.1 不改。返回手势打断启动（`onBackAnimationStartIntercept`）走同一个结束事务构建，顺序没有单独测。

## 实验 18：从外部写多任务卡片的两个属性

上滑进多任务（活动卡片是实时窗口，`getEnableDrawingLiveTile` 为真），停稳 0.8s 后依次写属性，每步停 1.5s，数写后 50ms 内活动卡片窗口的写入（`TaskViewSimulator.onBuildTargetParams`）：

| 步骤 | 窗口写入 | 窗口 y |
|---|---|---|
| `TASK_SECONDARY_TRANSLATION` = −150 | **0** | 341 不动 |
| 然后 `RecentsView.invalidate()` | 1 | 341 → 191 |
| 写回 0 | **0** | 不动 |
| 然后 `invalidate()` | 1 | 191 → 341 |
| `RECENTS_SCALE_PROPERTY` × 0.85 | 1 | 341 → 452.6 |
| 写回 | 1 | 452.6 → 341 |

- **平移不会带动窗口**：卡片的视图移动了，实时窗口留在原地，直到下一次 `RecentsView` 重绘（`dispatchDraw` 末尾调用 `redrawLiveTile()`）。截图上是卡片外框和窗口内容错开（实验时用户在手机上直接看到了）。
- **缩放会带动**：同一帧就有窗口写入。
- **结论**：Cards 通道写平移时必须在同一帧显式重绘（调用 `redrawLiveTile()` 或 invalidate `RecentsView`）；缩放不需要。方案 §5.6 原来写的"两个属性都要显式触发重绘"收窄为只有平移需要。

## 实验 5：launcher 停止再回来，子图层还在不在

探针 `E`：首次 resume 后在 launcher 窗口图层下建一个隐藏的 1×1 子图层，并留一份窗口 `SurfaceControl` 的副本；每次 stop / start / resume（以及之后的下一帧）用 `isSameSurface` 比较，并从 adb 列出 SurfaceFlinger 里的图层。路径：点图标打开、上滑回家、进多任务、点卡片回应用、再回家。

- **每次 `onStop`，窗口的 `SurfaceControl` 就被释放**（`isValid` 为假，名字 `<released>`）。`onStart`、`onResume` 时仍然无效，**要到之后第一次遍历才有新的图层**（`onStart` 后约 20–35ms）。
- **每次回来都是新的窗口图层**（SurfaceFlinger 里编号 #57288 → #57327 → #57354 → #57376），`isSameSurface` 对旧副本每次都返回假：替换总能发现，而且**每次都会发生**。
- 挂在旧图层下的子图层随旧图层离开屏幕，只因为我们还拿着句柄才没被销毁。
- **副本会让旧窗口图层一直留在 SurfaceFlinger 里**：这一轮每次回来都多留一个旧 VRI 图层（探针已改为替换时释放副本）。

**结论**：走"不通过时"的做法，而且更明确：图标层等子图层**在 launcher 每次回到前台后的第一帧重建**，挂到新的窗口图层下；停止时立即释放。比较窗口图层用的副本在替换时必须释放。launcher 停止期间没有窗口图层可挂，这段时间要显示的东西（打开飞行的后段）本来就不在 launcher 窗口里画（§2.5 的提交方式规则）。关闭从上滑开始时 launcher 已经 start，但第一帧之前还没有图层：图标层的创建要等这一帧。熄屏路径没测（熄屏会锁屏）。

## 实验 6：模糊放在 launcher 窗口内容之下和之上

探针 `F`：launcher 重启 4s 后，把工作区和 hotseat 透明度设为 0，在 launcher 窗口图层下建一个全屏效果图层，背景模糊半径 60（全局核是 RackDefocus），依次放在内容之下（子图层 z −1，即 `Behind`）和之上（z 最大，即 `Layered`），每步 4s。截图在手机上按探针日志同步截取（从 adb 拉 PNG 太慢，第一次的截图因此错位了一步，作废）。

| 对比（去掉状态栏和导航条区域） | 平均绝对差 |
|---|---|
| `Behind` 对 `Layered` | **0**（逐像素相同，最大差 0） |
| 无模糊对任一模糊 | 14.3/255（模糊确实生效） |

全屏唯一的差异在状态栏的时钟和图标（另一个窗口，时间变了）。两个位置的采样网格和抖动完全一致，**通过**，§5.5 的切换判据不改。

没覆盖到的：页面指示器（`PageIndicatorDots` 静止时自动隐藏，透明度 1 也不画）、系统 scrim、吸附的卡片。这些元素在 `Layered` 下本来就会被模糊、在 `Behind` 下不会，差异只在它们自身范围内；既然空内容时两者逐位相同，这三项不再单独测。模糊图层常驻和宿主活动卡片覆盖的兼容性留到实验 21。

## 实验 4：图标层原型

探针 `G`：桌面上 (202, 1445) 的图标（相册）画进一块硬件缓冲（`Picture` 交给 GPU 渲染：launcher 的图标位图是硬件位图，软件画布画它会抛异常，第一版因此让桌面崩溃了两次），设到 launcher 窗口下的子图层（在内容之上），真图标隐藏。之后每个状态只设图层的矩阵（等比缩放 + 平移）和补丁过的 SurfaceFlinger genie（`setStretchEffect`，启动图标模式：方块以下的行重复方块最后一行）。每步 4s，在手机上按日志同步截图。

| 检查 | 结果 |
|---|---|
| 图层 1× 放在原位 vs 真图标 | 图标周围最大差 1/255，全屏平均差 0：**像素一致** |
| 形变（底行宽度 0.35） | 图标和延伸部分一起向底部收窄，**形变在缓冲图层上正常工作** |
| 屏幕长宽比的缓冲，genie 矩形高 3.2 × 宽 | 延伸到缓冲底边（宽 × 2.22）就被截断 |
| 正方形缓冲，同一个矩形 | 延伸完全没有，截在方块底边 |
| 放大 2–4×，launcher 自己的图标位图（236px） | 4× 时边缘明显发软 |
| 放大 2–4×，应用的自适应图标按 3× 分辨率绘制 | 4× 时仍然清晰 |

结论：

- **缓冲 + 矩阵 + 形变这条路可行**（§5.2 的主体成立）。
- **缓冲高度必须不小于 genie 矩形可能的最大长宽比**：图层的范围就是缓冲 × 矩阵，超出部分被裁掉，与方案说的一致。打开时窗口的形状不会比屏幕更"瘦高"，所以按屏幕长宽比够用；但这一点要在 M3 加断言（矩形高 / 宽 > 缓冲比例时记录）。
- **清晰度要用高分辨率源**：launcher 的图标位图放大到 4× 不可接受。直接画自适应图标会带出出血区、字形偏大，和 Nothing 的图标不一致；M3 要用 launcher 自己的图标工厂按更大尺寸生成（同样的形状和缩放规则），作为"高清图标到了再换缓冲"的那一次替换。
- 圆形图标的"最后一行"只是圆底的一个点：这是因为这一版用了桌面已经裁成圆的位图，又让缓冲自带了遮罩。现有 Fluid window 的做法本来就是方形源图（`ClipIconView` 的自适应图标背景层和前景层，方形裁剪），下面的第二轮按这个做法重做。

### 第二轮：方形源图，遮罩只在着色器里

源图换成桌面自己拖动和启动时用的全分辨率图标（`launcher.getActivityComponent().getIconLoader().getFullDrawable(info, w, h, false, null)`，这里是 216px 的 `AdaptiveIconDrawable`），背景层和前景层不加遮罩画成整张方形；圆形只由 genie 着色器的圆角给出（矩形为可见正方形、半径取边长一半）。可见部分是图标的 0.92（`ClipIconView.mStartRevealRect`），方块的出血区落在矩形外被裁掉。

- **内缩在手机上自动拟合**：方形的图层画在比图标框大 7.5% 的范围（每边内缩 −0.075）时，切成可见的圆后和桌面的真图标平均误差 **0.19/255**。M3 直接用 `ClipIconView` 的 `mFinalDrawableBounds` 规则得出同样的数，不再拟合。
- **1× 在原位 vs 真图标（屏幕截图）**：圆内平均差 0.37/255；圆边按 72 个方向量到亚像素，半径 108.92 vs 108.79，**平均差 0.13px，最大 1.09px**（抗锯齿的位置不同，肉眼看不出）。从 4× 源图缩回 1× 结果相同。
- **放大 4×（4× 源图）**：清晰。
- **底行延伸**：重复的是可见方块的最后一行，也就是背景层，**整宽延伸**，和 iOS 一致；高 2.1 × 宽的矩形完整延伸到底（屏幕比例的缓冲是 2.22）。
- **收窄形变**：正常。

**结论：通过。** 图标层 = 全分辨率自适应图标的方形渲染（缓冲按屏幕长宽比、按需要的放大倍数渲染）+ 等比矩阵 + genie 着色器负责遮罩和延伸。圆边最大 1px 的差在交接那一帧可能可见，M3 的交接断言按半径平均差 ≤ 0.5px、单点 ≤ 1.5px 来定。没有自适应源图的图标（图标包直接给圆形位图）需要兜底：重复最宽的一行。

## M1 影子模式：第二轮（dexopt、原生、补事件源）

**dexopt**：launcher 的编译状态是 `speed-profile`（`reason=cmdline`），第一轮本来就是在 dexopt 之后跑的，不用重测。

**原生**：新增 trace 标志 `N`（`setprop debug.nothingkit.trace sN`）：launcher 进程里不装任何功能 hook，只装 trace 和影子模式，用户的开关不动。场景用触摸回放跑（打开回家、进多任务、启动中上滑、关闭中再点、停住进小窗、桌面上滑、桌面进多任务、快速切换来回），**507 个事件，异常 0、跳变 0**，各场景都回到静止。

- `adb shell input swipe` 只发很少的采样点：原生 launcher 由此算出的速度不对，快速上滑被判回应用（开着模块时恰好掩盖了）。场景脚本一律用 `tools/touch`。
- **判定规则修正**：小窗提示出现、但手指没有被判"停顿"时松手，宿主按速度判（静止松手回应用，`calculateEndTargetForNonFling`），不进小窗。原生下匀速上滑再停住 4/4 回到应用；先快后慢的轨迹会触发停顿，原生和开着模块一样进小窗（2/2），所以这是轨迹的差别，不是模块的影响。核心的 `Verdict.WINDOW` 改为要求"提示 + 停顿"，加了测试。
- 回到应用（`LAST_TASK`）在实验 17 的统计里仍然一律算一致：向下甩回应用可以发生在任何判定之后，影子模式拿不到松手速度的方向。

**补事件源**：

| 事件 | 结果 |
|---|---|
| `ConsumerSwitched` | 关闭飞行中立即再上滑：触发，随后 `FlightEndRequested`，宿主飞行结束 |
| `BackCancelFinished` | 没触发：相册和 Apple Music 这次都自己注册了返回回调（`TYPE_CALLBACK`），返回不经过 launcher；返回提交时走的是普通关闭（`CloseStarted(按键)`）。要找一个没有回调的应用再测 |
| `SwipeCancel`、`LaunchAborted`、`ConfigChanged`、`LauncherDestroyed`、熄屏亮屏 | 没触发。`LaunchAborted` 的来源（`y8.e`）还没有 DexKit 查询；旋转、主题切换要改系统设置；熄屏会锁屏 |

应用在小窗里时点它的图标：有 `LaunchRequested`、没有启动动画，launcher 停止时合成 `UncalledLaunch`（原生下复现）。

## y8 的 DexKit 查询和 `LaunchAborted`

三个查询（`DexQueries`），在手机上各自唯一命中：

| 查询 | 命中 | 用途 |
|---|---|---|
| `launcher.app_animation` | `y8.e.B()`（字符串 "onStartAppAbort animationState:"） | `LaunchAborted` |
| `launcher.content_anim` | `y8.l.f()` 复位（"resetViews workspace.alpha="）、`y8.l.e()` 隐藏（设透明度、不读状态）、`y8.l.h()` 淡入（建原子动画） | §5.4 的守卫 |
| `launcher.scrim_spring` | `y8.y.b(FF)`（返回自身、读 `SysUiScrim.getSysUIProgress`、刚度常量 300） | 系统 scrim |

`LaunchAborted` 的第二个来源是 `AnimationResult.setAnimation` 收到空动画。

**那条缝在原生下复现到了**（`N`，上滑回家后 400–510ms 点同一个图标，6 次中 1 次）：`RecentsFinishSent(回 launcher)` 后 14ms 点击 → Nothing 记 `start activity abort` → `LaunchAborted` → `RecentsFinishCommitted` → 一个**没有打开目标**的 `LaunchStarted`（任务 id 未知：应用作为 CHANGE 到来，CLAUDE.md 里记过的那个问题）。所以 `LaunchAborted` 不代表"不会有启动动画"，之后还可能来一个空的启动；这种启动按不可接管处理（`Unmanaged(正在打开)`），影子适配层已改。

## M2 第一步：HomeAlpha、提示、卡片入场门控（标志 `m`）

核心：`Home` 包住 `Director`。HomeAlpha 在 PEEK / SWITCHER 的事件里同步接管，交还只在帧里做，条件是"到位且宿主的值与我们差 ≤ ε"（静止对账，§6.2），1s 不一致就强制交还并记录。松手去别处（比如从 Peek 直接甩进多任务）时跟随宿主的值淡过去，而不是交还时跳变。内容三态 Icons⇄Empty⇄Cards 按 §5.5，Empty 停留上限 150ms；切换器判定在手指按着时保留 `HomePeek` 原来的 150ms 确认（快速切换、松手、回桌面立即生效），等判定输入有了自己的滞回再去掉。提示飞入 0.45s、飞出 0.2s 临界阻尼（飞出慢会挡住图标回来）。

适配层（`DirectorDrive`）：FrameDriver 在 `CALLBACK_INSETS_ANIMATION`；HomeAlpha 的宿主真值在这里回读（工作区 alpha 不等于上次写的就是宿主写的）；写入仍由 `HomePeek` 的 pre-draw 做（连同它的取消隐藏），提示仍由 `WindowModeTip` 的变换做；旧单层模糊在总控管内容时改读 `holdsOneLayer = 想要 Layered 或图标可见量 > ε`，并在 pre-draw 里跟随，不再看 recents 是否可见。

**实验 21 的一半**：相邻卡片的吸附可以推迟。门控点是 `AbsSwipeUpHandler.maybeUpdateRecentsAttachedState(boolean, boolean, boolean)`（全部调用方都经过它；jadx 反编译失败，hook 正常）：门关且未吸附时跳过并记下最后一次参数，门开的那一帧用原参数重放（手指停住后宿主不会再调它）。

**判定规则改了**：原来"已暂停且不能进小窗 → 多任务"。实测（影子模式，旧 hook 开着，Photos 可进小窗）宿主在每次暂停时立即吸附卡片（`RECENTS_ATTACHED` 比 `PAUSE_CHANGED` 早 3ms，来自 `onMotionPauseDetected`），所以吸附本来就跟着暂停走。门控后吸附要等判定，判定又等吸附，会卡在"桌面"：现在暂停本身就判多任务（有提示时判小窗）。另外，手指停在高处时提示要到松手那一刻才计算出来（停住后没有 `updateDisplacement`），所以高处停顿松手进小窗，拖动中看到的是卡片。

真机（Photos，触摸回放）：

| 场景 | 序列 | 结果 |
|---|---|---|
| 上滑回桌面 | 接管 → Peek 1 → 松手 → 宿主淡入到 0.98 时交还（约 140ms） | 正常 |
| 停顿进多任务 | 暂停 → 160ms 后图标 100ms 淡出 → Empty → 同帧单层模糊关闭 → 放行吸附 → Cards | 卡片入场时清晰，不再被模糊 |
| 停顿后继续上滑回桌面 | Cards → 判定回桌面 → 等卡片撤走和提示飞出 → Icons → 淡入 | 图标在判定翻转约 290ms 后完全回来 |
| 停顿后拉回应用 | Cards → LAST_TASK → 交还（宿主值也是 0） | 正常 |
| 横滑快速切换 | 立即 Cards：图标 100ms 淡出后才放行吸附 | 相邻卡片比原来晚约 115ms 出现（窗口挡着图标，看不出淡出） |

强制切换、强制交还都是 0 次；无异常日志。

**实验 21 的另一半**：活动卡片压到模糊层下（`BlurUtils.setDrawLiveTileBelowRecents(true)`，把模糊的基底换成活动卡片的 leash，会把模糊从单层上拿走）也按同样方式门控：门关时扣下，门开时重放，收到 `false` 时丢弃扣下的调用。宿主只在两处传 `true`：`RecentsView.onGestureAnimationEnd`（目标是多任务时，松手动画结束）和 `onTaskLaunchAnimationEnd(false)`。实测它在松手后约 475ms 才到，那时门早已打开、模糊已离开单层，所以门控在实际路径上从不生效，只是兜底。两个调用方一起去优化。

第二轮真机（同一 APK，再用 `cmd package compile -m speed-profile -f` 编译后重测一次，两处门控都仍生效）：

| 场景 | 序列 | 结果 |
|---|---|---|
| 停顿进多任务 | 同上；`liveTile true` 在松手后约 475ms 到，门开着 | 正常 |
| 上滑一点、停顿、拉回应用（取消） | 暂停 → 判定多任务 → 恢复移动 → 判定回桌面，图标从 0 升到 0.39 → 松手，宿主目标 LAST_TASK → 需求 SWITCHER（RELEASED_TASK），图标再淡出 → 放行吸附 | 与宿主一致：AOSP 的 LAST_TASK 本来就吸附卡片（`recentsAttachedToAppWindow`）。图标先升后降是手势本身的反复，不是抖动 |
| 短促轻扫回桌面 | Peek → 松手 HOME → 约 160ms 后交还 | 正常 |
| 从桌面上滑停顿进多任务 | HOME_SWIPE，PASS_THROUGH，从不接管 | 正常 |
| 慢滑回桌面 | 约 140ms 后交还 | 正常 |
| 停顿时滑得过高（约 990px，屏高 2800 的 35%） | 松手时才算出小窗提示 → 判定小窗 → 应用进了小窗 | 宿主行为（提示在手指停住时不重新计算，见上），不是门控造成的 |

**判定输入的滞回**（方案 §4：放在输入侧，不用时间去抖）：现在的判定规则里，翻转最多的输入是暂停，而宿主的 `MotionPauseDetector` 本身就是输入侧滞回：连续两次速度都低于 `mSpeedVerySlow` 才进入暂停（首次暂停另有"急减速"路径），两个速度都不低于 `mSpeedFast` 才退出，此外还有超时强制暂停。所以"暂停 → 多任务"这一条已经满足 §4，`Home` 里 150ms 的切换器确认是在它之上又加了一层时间去抖。是否去掉它属于手感变化：图标会在暂停当帧开始淡出，而不是 150ms 后。触摸回放的速度曲线太规整，测不出真手的来回翻转，所以要用真手的数据来定：开着 `m` 日常用一段时间，从 `S E PAUSE_CHANGED` 的时间戳统计暂停持续时间，短于 150ms 的翻转少就去掉。提示（22% 高度、非甩动）在宿主那边没有滞回，但它只在"已暂停"时参与判定，而手指停住时宿主根本不重新计算它，所以目前不会造成翻转。

**守卫推迟到 M4**：宿主对 HomeAlpha 的写入分散在几层（工作区和 Hotseat 的 alpha、每页 `ShortcutAndWidgetContainer` 的 alpha、Hotseat 的可见性、上移 112px），而且都在 `setWorkspaceProperty` / `applyChildState` 和 `y8.l` / `y8.w` 里与缩放、位移一起写。缩放要到 M4 才由总控接管，如果现在在这些咽喉点只拦 alpha，就得把一次写入拆开处理。M2 期间继续用 `HomePeek` 在 pre-draw 里覆盖：它在绘制前执行，宿主的值不会出现在任何一帧里；宿主真值靠回读拿到。M4 一并在这些咽喉点装守卫。

**切换器淡出延长到 250ms**（用户反馈：100ms 看着像一下切掉，350ms 太长）。卡片和提示仍等淡出结束、模糊离开单层之后才入场，所以停顿后约 400ms（150ms 确认 + 250ms 淡出）才开始进来。从桌面进多任务（宿主的原子状态切换，`LauncherAnimExpoHook`）的图标淡出（config 第 3、16 路）同样改为 250ms smoothstep，原来跟着 easeOutExpo / iOS 弹簧，约 150ms 就看不见了。

**实验：小窗提示抬到模糊层之上**（标志 `t`，配合 `m`；`TipLift`）。仿照启动图标的做法（`LaunchIconLift`）：一个全窗口透明层（`SurfaceControlViewHost`），挂在 launcher 窗口的 surface 下、相对模糊锚点 +1，按提示自身的矩阵和飞入的 alpha 画它；窗口里那份在这一层画过之后设为 alpha 0（可见性保持 Nothing 的，别处要读）。单层模糊离开时，这一层随 launcher 的下一帧隐藏。核心里 `FrameInput.tipLifts` 为真且仍在单层时，提示在 heading 变成 Cards 的那一帧就开始飞入，不等图标淡完和方式切换。

真机（Photos，慢速上滑过 22% 后停顿，再拉回松手）：判定生效 12ms 后开始抬层飞入，图标淡完时提示已到 0.83，随后单层关闭、交回窗口；拉回时单层恢复，提示在飞出途中再次抬层。录屏 60fps 逐帧：抬层期间文字清晰，交接两处都没有空帧或模糊帧。下一步：相邻卡片能否同样处理（它们和活动卡片的叠放更复杂）。

## M3 第一步：模糊方式由总控决定（标志 `m`）

`Home` 加了方式状态机（`BlurMode`：Native / Layered / Behind；本机上 Native 和 Behind 在抽屉、多任务之外是同一个位置，都是"单层关"）。想要的方式：内容由总控管时按内容（Icons → Layered，Empty / Cards → Behind）；Away、Peek、驻留 → Layered；Switcher → Behind；Overview → Native；Home、PassThrough、熄屏保持 → 半径 ≤ ε 时 Native，否则保持当前。实际方式只在 §5.5 的条件下切换：窗口里没有图标、卡片和窗口内的提示；或半径 ≤ ε；或被盖住 / launcher 已停止；或两个都不含窗口内容的位置之间。单层上已经有卡片时立即切（等待只会让卡片继续被模糊），其余最多等 300ms，超时强制切换并计数。适配层回读宿主的半径（`mCurrentBlur / mMaxBlurRadius`），单层的开关改为直接跟随 `Home.mode`，`LauncherBlurGate` 里"多任务是否可见、Peek 是否持有"的推断在 `m` 下不再使用。宿主状态是否允许单层（抽屉、整理、还没有景深）只在适配层把单层物理上关掉，不改变想要的方式。

真机问题和修正：

| 现象 | 原因 | 修正 |
|---|---|---|
| launcher 重启后第一次上滑强制切换一次 | 初值是 Native；"能否单层"在第一次景深更新前是 false，被当成想要 Native，景深起来后图标和模糊都可见，只能等超时 | 首帧从实际状态读方式；"能否单层"不再影响想要的方式 |
| 轻扫进多任务，卡片在单层下被模糊约 450ms | Overview 写成了"保持当前方式" | Overview 一律 Native；单层上出现卡片立即切 |
| 从多任务点卡片启动时强制切换 | Away 想要 Layered，卡片还在窗口里 | 卡片可见时保持当前方式，应用盖住后再切（被盖住，看不见） |

修正后同一组场景（慢滑回桌面、开关抽屉、从桌面停顿进多任务、点卡片、从应用停顿进多任务、点卡片）强制切换 0 次。半径（第二步）仍是宿主的。

## M3 第二步：模糊半径由总控接管

`Home.blurRadius`（宿主最大半径的比例）：Away、Peek、Switcher、驻留时接管，目标满；回桌面 350ms smoothstep 清到 0（和图标的交叉淡入同步，图标落定时清晰）；启动时 500ms easeOutExpo 升到满（原来跟着窗口补间上的景深）；Overview、PassThrough 跟随宿主的值（临界阻尼 0.25s）后交回。交回同 HomeAlpha：到位且与宿主的值相差 ≤ ε，1s 未一致则强制交回并计数。写入点是 `mapDepthToBlur` 的 hook：接管时返回总控的值，宿主自己的映射结果作为真值记下；总控的值变化而景深没变时，主动调用宿主的 `applyDepthAndBlur()`。接管发生在事件里、第一帧之前，这期间仍返回宿主的值（总控从当时屏幕上的值起步）。

真机 8 个场景（慢滑回桌面、开关抽屉、从桌面停顿进多任务、点卡片、从应用停顿进多任务、点卡片、快速上滑回桌面）：四种强制计数都是 0；松手回桌面时宿主的映射约 100ms 清掉，总控按 350ms 清。手感变化待用户确认。

**M3 对照方案逐行核对**（每个阶段完成后的规矩）：Home（半径总控清到 0、方式保持到无模糊后 Native）、Away（半径满、Layered；透明度仍是宿主的，与旧实现相同）、Peek（满、Layered）、Switcher（满、Behind）、Overview / PassThrough（跟随宿主后交回）、驻留（逻辑上满）。与旧代码不同的地方：关闭途中打开抽屉时，抽屉的半径先以 0.25s 弹簧跟上宿主再交回（旧代码立即切换）；回到应用的契约（`finishController(false)` 当场把半径置 0）仍由旧 hook 做，之后总控不再提交（已到位），launcher 图层在应用之下，不影响应用。宿主 `mapDepthToBlur` 的改写（下降时提前清除、图标隐藏时按交叉淡入清除、整理状态的残余）仍保留，只作为真值；`m` 成为默认后删除。未在真机上覆盖：清空多任务、文件夹、关闭中途开抽屉、温控（需要点击具体位置，留给日常使用观察）。

**M3 回归：关闭动画尾部图标错位、一帧方形**（用户发现）。总控在半径 ≤ ε 时把方式切回 Native，而 350ms 的清除比关闭飞行先结束；单层一关，`LaunchIconLift` 把飞行中的图标交回 launcher 窗口，图标只有在独立层里才是 genie 裁出的样子，于是落地前一帧是没裁的方形、位置也对不上（旧逻辑回桌面期间一直留在单层）。修正：有图标画在独立层里时（`FrameInput.iconsLifted`）保持 Layered，落地后再切。真机慢滑回桌面：切换发生在松手后约 720ms，逐帧无方形帧、无错位。这一条属于方案 §5.5 判据 1 的"窗口内的浮动图标"，第一步漏了。

## M4：HomeScale 由总控接管

`Home.scale`（工作区和快捷栏的缩放，绕屏幕中心）：Away、Peek、驻留时接管，目标 0.88，用 iOS 的离开弹簧（0.70 / 0.88）；Home 用一根过阻尼弹簧（0.48 / 1.12，替换"弹簧 + 指数尾巴"，`HomeScaleClaimTest` 核过差 ≤ 4%）；Switcher 和 Overview 保持当前值；被盖住时的决定直接跳到目标。交回：Home 到位并且宿主状态的缩放也是 1（`MultiScalePropertyFactory` 的聚合值）时交回，否则到期强制交回并计数；宿主拖动自己的状态（从桌面上滑、抽屉、整理）时随事件立即交回，从当前值和通道速度起步，由 `HomeScalePresenter` 的 0.1s 临界阻尼弹簧接到宿主的值。写入：`HomeScalePresenter.drive` 每帧给值、速度和静止值（两帧之间 view 上是静止值，松手时读落点矩形看到的是 1）；每次 pre-draw 都重画总控的值（同一帧有两次遍历，第二次曾走 presenter 自己的弹簧，末段被吸到 0.88）。轴心每次设成屏幕中心（宿主的状态切换和预测性返回会改它）。`WallpaperZoomFollow` 在 `m` 下不再跟随，`followIcon` 的预测改读通道的闭式值（§11 的垫片）。

绕过咽喉点的写入：预测性返回的 `setLauncherScale`（拖动开始 0.9，取消 1）在接管期间跳过；多任务回桌面的 0.92 预设被同一帧的 pre-draw 覆盖。

和方案的出入（都写回 §2.4a / §5.3）：

| 需求 | 方案 | 实现 | 原因 |
|---|---|---|---|
| Overview | 宿主 | 已接管时保持 | 图标在多任务里本来隐藏；保持 0.88，回桌面才能和淡入一起放大（§2.4 的要求，提交 de1afa4 的效果）。未接管时（从桌面进多任务）仍是宿主的 |
| BackDrag（从应用） | PassThrough | 已接管时保持 | 宿主在拖动时直接写 0.9（绕过咽喉点）；保持 0.88 到提交后由关闭回家，取消则回到驻留。和旧实现一致 |
| Switcher | 保持 | 保持 | 旧实现在切换器判定时去 0.95；图标 250ms 内淡完，看不出差别，按方案 |

真机（标志 `mte` 逐帧日志，之后改回 `mt`）：

| 场景 | 结果 |
|---|---|
| 点图标启动 → 上滑回桌面 | 1 → 0.88 平滑；回家 433ms 时 0.9938（目标 95% 为 0.994）；约 690ms 后宿主到 1，交回，无强制 |
| 停顿进多任务 → 上滑回桌面 | 多任务里保持 0.88；回桌面从 0.88 放大，和淡入同时 |
| 预测性返回（相册） | 宿主的 0.9 被挡掉，拖动期间 0.88；提交后放大回 1 |
| 回家途中 200ms 从桌面上滑 | 随事件交回；修正前交回第二帧多跳 0.01（presenter 弹簧在两次驱动之间自己跑），改为从通道的值和速度起步后连续 |
| 回家途中开抽屉 | 交回连续 |
| 连续 5 次快速打断微信启动 | 五种强制计数都是 0；逐帧最大变化 0.0057 |

**M4 对照方案逐行核对**：熄屏（保持）、抽屉 / 整理 / 文件夹（第 2 行，不接管；接管中则随事件交回）、Away（0.88 离开弹簧）、Overview（见上表）、Switcher（保持）、Peek（0.88）、BackDrag（见上表）、HomeSwipe / Hint / 松手去抽屉（交回）、Home（回家弹簧，宿主一致后交回）、驻留（跳到 0.88）、其余 Home（未接管）。和旧实现不同的地方：旧实现在 Overview → Home 时靠景深下降 0.1 判定"回家"（`peakZoom` / `FALL_START`），现在由状态事件直接给出 Home；旧实现在状态拖动开始（`onDragStart`）时结束跟随，现在由 PassThrough 判定交回，场景相同。未覆盖：熄屏中途、launcher 重建（适配层在根 view 脱离窗口时换用新的 view）、清空多任务回桌面（与停顿进多任务后回桌面同一条路径）。

**回桌面的模糊清除改为 easeOut**（用户反馈：smoothstep 前 100ms 几乎不动，显得慢）。`BLUR_OUT` 改为 350ms easeOutCubic（约 70ms 清掉一半）。真机：松手后约 135ms 半径 0.21，略快于宿主自己的映射（0.28）；单层仍保持到飞行图标落地，强制计数为 0。

**启动时的模糊升起改为 smoothstep**（用户反馈：模糊来得太早）。`BLUR_IN` 原来是 500ms easeOutExpo（沿用窗口补间上的景深），100ms 时已到 75%，窗口还没离开图标。改为 500ms smoothstep：100ms 时 10%，250ms 时一半。真机启动 + 回桌面一轮，强制计数为 0。
smoothstep 又太晚（用户反馈），折中为 450ms easeOutQuad：100ms 时约 40%，250ms 时 80%。

## M5：Window 和 IconLayer（标志 `w`，配合 `m`）

开发期间旧路径仍是默认，新路径按下面的顺序在 `w` 后面逐项完成，全部场景通过后一次切换（§11）：

1. **关闭飞行的写入点**：飞行期间 `forSurface(leash)` 给宿主 `MockProperties`，事务被取去提交时（`SurfaceTransaction.getTransaction`）由我们写 leash。
2. **关闭的目标和结束**：中心 → 槽位按 `S_ref`（HomeScale 的目标），尺寸 × HomeScale 本帧值；契约结束 = 应用画面透明度为 0；删掉 `followIcon` 的提前量、`LEAD_FADE`、`ON_ICON_PX`。
3. **反向重开**：同一条记录，目标改回全屏，genie 用差值形式。
4. **打开飞行**：同一个写入点。
5. **IconLayer**：按槽位的预渲染图层、交接时的派生反向位移、标签隐藏和淡入，替换 `LaunchIconLift` / `LaunchWindowFade`。
6. **那条缝**：拖动时在宿主矩阵上叠加衰减偏移，替换 `LaunchHandoff`。
7. 切换，删除旧路径。

**第 1 步**：leash 来自监听器（`SpringAnimRunner.appTargets` 里与它的 mode 相同的那个；上滑回家是 `SpringAnimationRunner.mLocalTransformParams` 的目标集里 mode 为关闭的那个；不止一个时（分屏）不接管）。写入的值：矩阵按 genie 矩形覆盖（和旧路径的 `setMatrix` 覆盖相同），裁剪为整窗，genie 在图层自身坐标里，圆角和透明度先用宿主写进空壳的值（`cornerRadius` × 宿主矩阵的缩放 = 屏幕像素），所以画面应与旧路径一致。真机：上滑回家、Home 键关闭各一次，日志 `W sink takes a close`，逐帧与旧路径对照一致。

**第 3、4 步（写入点部分）**：打开飞行和反向重开走同一个写入点（打开的 leash 是 `SpringAnimRunner` 里 mode 为打开的目标）。宿主的矩阵是单位缩放、或打开的最后一帧时，按宿主写进空壳的值原样写（和旧路径相同：那几帧没有 genie）；其余帧是覆盖矩阵 + genie。矩阵仍经 `Transaction.setMatrix` 写入，期间把空壳里的宿主矩阵设为 `undeformed`，`LaunchHandoff` 照常记录打开窗口的轨迹。真机录屏：打开、上滑回家、关闭途中点同一图标反向重开、启动中被上滑打断，逐帧连续，与旧路径一致。反向和打开的目标、genie 的差值形式随第 5 步（目标改为 `S_ref`、图标层交接）一起改：旧代码的提前量和 `onIcon` 是为了让窗口落在图标此刻画出的位置，删掉它们的前提是交接时的派生反向位移。

**第 5a 步（IconLayer）**：写入点的飞行里，`FloatingIconView.update` 第一次调用时（还没画）就为它建一个预渲染图层（`IconLoader.getFullDrawable` 的全分辨率图标，3× 图标尺寸，自适应图标的前景 / 背景按 −0.075 外扩画成无遮罩方块，缓冲区为屏幕比例 ×1.1，`Picture` → HARDWARE 位图 → `setBuffer`），挂在启动器窗口下（单层模糊在时相对锚点之上，否则最顶层）。每帧在窗口的同一个事务里只写矩阵（均匀缩放 + 平移：可见方块从 genie 矩形顶部按宽度铺开）、透明度（浮动图标视图的 alpha）和图层自身坐标里的 genie（`clamp` 重复方块最后一行）。浮动图标视图照常走 Nothing 的流程但谁也不画它（`dispatchDraw` 跳过，`LaunchIconLift.follow` 不再抬它），落地沿用旧的方式：`finish` 时图层随启动器下一帧隐藏，提交后（或 100ms）再真正 `finish`。导演的 `iconsLifted` 包括它。真机录屏：打开、上滑回家、启动中上滑、关闭途中点同一图标反向重开，图标清晰、落地连续，与旧路径一致；结束后 SurfaceFlinger 里没有残留图层。每次飞行建图层约 4ms（主线程，第一帧前）。

**第 5b 步（目标和交接）**：`w` 下关闭不再追图标此刻画出的位置（`followIcon` 的提前量、`LEAD_FADE`、`onIcon` 只留给旧路径，第 7 步删）。`followSlot`：槽位先按 Nothing 读目标时桌面带的缩放还原成静止槽位（Home 键从应用关闭时桌面带着 0.88），中心 → 静止槽位按 `S_ref` 映射（`DirectorDrive.iconScaleRef`：HOME 需求时为 1，否则 HomeScale 的目标），`S_ref` 变了才重定目标；尺寸目标 = 槽位 × 起飞时的缩放 s₀，画出的尺寸再乘派生系数 1 + (s/s₀ − 1) × 接近度（`WindowMotion.sizeFactor`，按窗口中心缩放整个形状；接近度按宽度从起飞到图标，0 → 1，反向重开时回到 0），所以弹簧不追移动目标，落地时正好是"槽位 × HomeScale 本帧的值"。飞行在弹簧到位（1px）时结束，不再等窗口落在图标此刻的位置上。交接（`IconHandover`）：`FloatingIconView.finish` 时图层随启动器下一帧隐藏，同一帧真图标经 `MultiTranslateDelegate` 的第 7 路（桌面上空闲；0、1、3、6、8 是宿主的）加 δ = (r − P)(S_ref − s)/s，每个预绘制重算，s 到 `S_ref` 时清零；标签（浮动文字透明度那一路）在关闭飞行认领图标时隐藏，交接后 250ms smoothstep 淡入；反向重开只淡入标签。另一个应用开始打开时残余位移直接清零（`endAll`），上限 1.5s。真机：上滑关闭、Home 键关闭（从 0.88 读的目标）、飞回、启动中上滑，交接时 s ≈ 0.992–0.997，δ ≤ 4px，录屏连续。

顺带修了第 1 步写入点的一个问题：`MockProperties.setMatrix / setWindowCrop` 只存调用方的对象，而 Nothing 在同一帧里拿同一个 `Matrix` 去设下一个目标（Home 键关闭时打开方向的桌面目标设平移），我们提交时读到的宿主矩阵已经是单位阵，写入点走了"原样写"分支，窗口停在全屏原地淡出、图标层不显示。现在给我们的空壳存一份拷贝（真事务本来就是当场拷值）。

与计划的出入：契约结束仍是弹簧到位，没有提前到应用画面透明度为 0；反向位移的释放表只做了"另一次启动"、view 脱离和时间上限，翻页 / 拖图标 / 单手模式 / 进入整理等还没接（交接时 s 已经 ≈ 0.99，残余几 px、持续不到 100ms），留到第 7 步切换前补。

**第 6 步（那条缝）**：先量现状。启动后 80–160ms 上滑打断，旧路径和 `w` 一样：窗口先消失 1–2 帧，再在大得多的位置以不透明出现。原因：Nothing 在启动动画结束时（每次都会，被打断也一样，`configAsyncLaunchSpringAnim$3.onAnimationEnd`）`putData` 存的是它按 genie 外接矩形算的矩阵（例：缩放 0.73），屏幕上实际是"覆盖矩阵 + genie 遮罩 + 正在淡入的窗口 + 图标层"，看起来只有图标大小；新 leash 的起始事务（`buildStartTransaction`）照这个矩阵摆、透明度设 1、没有 genie，同时浮动图标结束、图标层隐藏。

做法（`FluidWindowHook` 的 Seam，只在启动飞行未到位就结束时建立）：
- 机制 1：`putData` 的参数换成屏幕上真实的覆盖矩阵和整屏裁剪（`seamSwap`）；`LaunchHandoff` 的速度拟合改为记录覆盖矩阵（写入点不再把宿主矩阵作为 `undeformed`），两者一致。
- 机制 4：新 leash 的起始事务（binder 线程，用自己的形状参数，不碰主线程的共享状态）和混合期间（写入点按 leash 认领手势的写入）由我们叠加：透明度从启动的值混到宿主的值，genie 遮罩从启动的矩形混到宿主的裁剪、行宽混到整宽、圆角混到宿主的，进度是 `LaunchHandoff` 的混合进度（释放弹簧）。
- 图标层不在打断时隐藏，交给接缝（`IconLayer.orphan`），按 1 − 进度淡出。
- 机制 5：混合没走完就松手，回桌面的关闭飞行接手窗口；接缝的残余（透明度系数、行宽偏差、图标）按同一根弹簧按时间继续衰减到 0，叠在飞行的帧上（不这样做，透明度从 ≈0.83 跳到 1，闪一帧）。
真机（录屏裁掉顶部通知区）：80 / 120 / 160ms 打断，没有空帧，窗口带着启动时的样子过渡到手势下，再飞回桌面；普通的打开 / 关闭 / 飞回不建立接缝；结束后没有残留图层。

与计划的出入：Nothing 的混合（机制 2）没有关掉，仍由 `LaunchHandoff` 改成释放弹簧 + 启动速度的衰减延续；机制 3（每帧调 `applyScrollAndTransform`）不需要：混合由 Nothing 自己的动画器驱动，手指不动也有帧。没测：打断后按住不动再松手去多任务 / 回应用。

**第 7 步（切换）**：
- δ 的释放表补齐：翻页（`PagedView.onPageBeginTransition`）、拖图标（`DragController.callOnDragStart`）、进入桌面以外的任何状态（`StateManager.onStateTransitionStart`，`LauncherState.ordinal != 0`）、单手模式聚拢前（`ThumbReachHook.gather`），都立即放回槽位；另一次启动、view 脱离、1.5s 上限照旧。
- 默认开：`LauncherDirector.byDefault` 在 `NothingKitModule` 安装 launcher 钩子前按同一份偏好判断（`LAUNCHER_ANIM_EXPO`、`LAUNCHER_FLUID_WINDOW`、`APP_TRANSITION_BLUR` 都开，trace 没有 `o`）；导演（原 `m`）随 `LauncherTrace.install` 安装，写入点（原 `w`）另需 SF genie 用图层坐标（`sf_genie` 2）。trace 行只在属性设置时写（任一标志，如 `x`），默认安静。真机：属性清空后日志有 `Launcher director on` / `window sink and icon layer on`；用 `x` 看，每次飞行都走写入点。
- 没有删旧路径（与计划不同）：M5 的实现建在 `FluidWindowHook` 的飞行上（窗口弹簧、`WindowVelocity` 的松手速度、`LaunchHandoff` 的混合都还在用），计划里要删的这几样有一半仍是新路径的一部分；另一半（`followIcon` 的提前量、`LaunchIconLift`、`LaunchWindowFade`）是没有写入点时的退路：分屏（两个 leash 不接管）和没装 RackDefocus 补丁的手机（模块是公开发布的）。
- 补测：启动中打断后按住进多任务、再 Home 回桌面；抽屉开关；应用内返回手势；均无错误。多任务那条路径每次计一次模糊模式的强制切换（卡片已在模糊层下的 urgent），旧路径（`mo`）同样 3/3，是 M3 起就有的，不是 M5 带来的，留待以后。

### M5 对照计划逐行回顾

| 计划条目（§5.1 / §5.2 / M5 行） | 现状 |
|---|---|
| 关闭、反向、打开走同一写入点 | 做到（第 1、3、4 步） |
| 关闭目标：中心 → 槽位按 `S_ref`，`S_ref` 变了重定目标，尺寸 = 槽位 × HomeScale 本帧值 | 做到（5b；尺寸用派生系数而非弹簧追目标） |
| genie 打开 / 关闭统一用差值形式，反向不换公式 | **没做**：沿用 `WindowMotion` 原有的两种形式（关闭差值、打开按剩余比例），反向时 `setGenie` 换行。宿主回退：现有行为，录屏连续 |
| 透明度、圆角是通道自己的值，只给 Nothing 单调进度记账 | **没做**：仍是 Nothing 按进度算的值（写入点原样转写）。宿主回退 = 旧代码同样行为 |
| 契约结束：关闭 = 应用透明度为 0；打开 = 弹簧到位 | 部分：两者都在弹簧到位（1px）时结束 |
| IconLayer：预渲染、每帧只设矩阵 / 透明度 / 遮罩、和模糊解耦、浮动图标挂着不画 | 做到（5a） |
| 高清图标异步到达后换缓冲 | **没做**：同步取 `getFullDrawable`（约 4ms） |
| launcher 停止后子图层成孤儿、回前台重建 | 部分：view 脱离时释放；没有重建（每次飞行新建，所以不需要） |
| 起始状态复制（透明度、按压缩放、是否在模糊层下），层级建立时定下 | 部分：透明度每帧取浮动图标的；层级随模糊锚点重挂 |
| 非图标来源（文件夹、小组件）不做方形处理 | **没做**：只要有 `ItemInfo` 就建层；文件夹 / 小组件启动未测 |
| 交接：δ、经空闲位移通道、标签隐藏后淡入、`S_ref` 锁定、目标变了放回网格 | 做到（5b；目标变了直接清零，没折成衰减偏移） |
| 反向位移的账本：释放表 | 做到（第 7 步）；"第二次飞行指向同一槽位引用计数"没做（新飞行的图层各自建，交接时 `IconHandover.begin` 先结束旧的） |
| 那条缝：起始事务带真实状态、关掉 Nothing 的线性混合、每帧驱动、偏移只带矩阵、松手后残余衰减 | 1、4、5 做到；2 保留 `LaunchHandoff` 的弹簧混合（计划允许的垫片）；3 不需要（Nothing 的动画器有帧） |
| 全部场景通过后一次切换 | 做到（第 7 步，默认开，`o` 关） |
| 切换后删除 `FluidWindowHook` 飞行管理、`LaunchIconLift`、`LaunchWindowFade`、`WindowVelocity`、`LaunchHandoff` | **没做**，原因见第 7 步：一半仍在新路径里用，另一半是没有写入点时的退路 |

待办（按影响排序）：文件夹 / 小组件启动的图标层；契约提前结束；透明度 / 圆角改为通道值；genie 统一差值形式；多任务路径的模糊模式强制切换（M3 起就有）。

## M6 第一步：卡片上浮（Cards 通道）

**先测原生**（探针 `H`：每次写 `RECENTS_SCALE_PROPERTY` / `TASK_SECONDARY_TRANSLATION` 记值和时间；配 `N` 跑原生 launcher）：

| 路径 | 原生上浮（峰值） |
|---|---|
| P2 多任务键（应用在前台，位移从 0 起，Overshoot 1.2 / 350ms） | 上移 9.0px，缩放 0.976，松手后 222ms |
| P1 上滑停顿，0.76 处松手 | 上移 2.1px，缩放 0.994，约 190ms 一个起落 |
| P1 拉过 1（1.78）再松手 | 没有上浮：卡片从阻力位置（−133px、0.72）落回 |
| P3a 桌面按多任务键、P4 桌面上滑停顿 | 没有 |

所以"偶尔不播"就是幅度 ∝（1 − 松手位移），从桌面根本没有。

**做法**：核心 `Home.rise`（1 = P2 的峰值）。进入多任务（`END_TARGET RECENTS`，或从多任务族以外 `STATE_TRANSITION OVERVIEW`；模态 / 分屏选择回来的不算；离开多任务族才重新上膛）后，等卡片到位（宿主自己的缩放 ≤ 1.015 且相邻卡片偏移 ≤ 0.15，最多等 400ms），smoothstep 120ms 升到 1，再用临界阻尼弹簧（0.33s）从静止回落；起、转、落都是零速度。先试过"进入后固定 110ms 给一个冲量"：起步速度突变（首帧走峰值的 1/4），而且多任务键那条路径峰值时卡片还大 3.4%，上浮几乎被到达动作吞掉。

适配层 `CardsRise`：两张属性的 setter 上记宿主值（账本）、叠加上浮写入（缩放 × (1 − 0.0242 r)，平移 + 3dp × r × 方向系数，竖屏向上）；上浮不为零时经属性读回宿主值，避免被宿主读进去再写回。帧驱动在上浮变化时用账本值重写一次并 `redrawLiveTile()`（只写平移时活动卡片的窗口不跟，M0 #18）。宿主在同一帧的写入、结尾的非动画 `goToState(OVERVIEW)` 都经过同一个 setter，自然叠加。

**真机**（默认路径）：四条路径都播，峰值组合缩放 0.976–0.978、上移 9px，约 0.5s 内回到 1/0；录屏逐帧看活动卡片窗口始终在卡片框内。原生的 P1 只有 2px，现在每条路径都按 P2 的幅度，留到 M7 由你调。

## M6 第二步：重排不再拦 androidx 的逐帧

原来的重排补丁：链上每根弹簧登记进 `driven`，由全局的 `updateValueAndVelocity` 钩子按 `Timed` 驱动到链的终点；终点到了以后，领头者还在动，每帧对它 `animateToFinalPosition`，于是又加了全局的 `animateToFinalPosition` 钩子丢掉这些调用（`settledReflow`，否则 `SpringSet` 数到两次结束、提前重新布局，卡片错一格）。

现在：`createExpressiveGridReflowSpringForce` 返回的力直接改成系统弹簧（临界阻尼，刚度 546，= `IOS_SYSTEM`）；建链期间（`buildDismissReflowSpringAnimationChain` 里）`addUpdateListener` 收到的"跟随者追领头者"监听（只捕获一个 `SpringAnimation` 且不是被加的那根）换成一次性的：领头者第一帧时让跟随者奔向终点，之后不再碰它。弹簧仍是 Nothing 自己的，`SpringSet` 每根只数一次结束。删掉了 `settledReflow`、`animateToFinalPosition` 和 `setSpring` 两个钩子、`speedUpSpringsToEnd` 的钩子和去优化、`Slot.fixedTarget` 和 `Timed` 的重排分支。不开 Fluid 时重排原来是 500ms easeOutExpo，现在也是系统弹簧。

真机（只消除自己开的测试应用：设置、Files、录音机）：单张消除、280ms 内连续消除两张，消掉的都是该消的，之后排布正确（uiautomator 看 bounds），点中间卡片打开的就是它；trace 里三根弹簧的刚度都是 546，两张跟随卡片各启动一次。链上的卡片在同一帧启动（AnimationHandler 本帧就处理新加入的动画），原来写的"晚领头者一帧"差 8ms，看不出。

补测进入多任务的路径：P4b（桌面停顿后继续上推，宿主阻力在上浮回落时接上，叠加正常）、P3c（抽屉里按多任务键）、P7（快速切换后停顿）都上浮一次，无错误。

补测：P9（点"地图"后 100ms 上滑停顿，打断启动进多任务）、P5（桌面横滑快速切换后停顿）都上浮一次，P5 里第二次进入 OVERVIEW 没有重复触发。

### M6 对照计划逐行回顾

| 计划条目（§5.6 / §7.2 / M6 行 / 审查 14 §9 / 审计 11 §2.3） | 现状 |
|---|---|
| 入场门控（§5.5） | M2 已做，没动 |
| 上浮：进入多任务就播，不看路径，写在原生的两个属性上 | 做到。核心 `Home.rise` + 适配 `CardsRise`；真机 P1、P2、P3a、P3c、P4、P4b、P5、P7、P9 各一次；P8（模态 / 分屏选择回来）按规则不播（单测） |
| 幅度先复现原生观感 | 按原生最大的一条（P2：9px、0.976）在每条路径上播；原生 P1 只有 ∝(1 − 松手位移)，从桌面没有。**M7 由你调** |
| 三处守卫：属性 setter、状态控制器结尾的覆盖、P4c 的回位；显式重绘 | setter 守卫一处就覆盖了另外两处（它们都经属性 setter 写，日志里结尾那次写入被叠加了）；`redrawLiveTile()` 每次重写后调 |
| 宿主读回不能把上浮读进去 | 上浮不为零时属性 getter 返回账本值。直接调 `getScaleX()` 的读者不经过它（没发现这期间有） |
| 去掉原生自己的过冲来源 | 松手位移的 Overshoot、home → overview 的 6/8 路早在 Expo 里换成不过冲的曲线；P4c 是线性回位，不用动 |
| P4b 跟手阻力：叠加还是去掉 | 叠加（真机：上浮回落时阻力接上，组合正常） |
| 原子路径不能依赖 `StateAnimationConfig.duration` | 不再依赖：上浮由核心计时，起点看卡片是否到位 |
| 重排由 Cards 接管，删除 `settledReflow` | 做到（第二步），改成"弹簧力换成系统弹簧 + 一次性启动"，弹簧仍是 Nothing 的 |
| 删除 `Timed` 和两个 androidx 全局钩子（§7.2） | **没做**：前提不成立。`updateValueAndVelocity` / `doAnimationFrame` 还在驱动桌面的启动淡化（`y8.w`，iOS 的 0.95 和弹簧、提前一帧）和景深弹簧（`y8.j`）；导演只在 Away / Peek / Switcher 等需求下接管透明度和半径，其余直通给宿主。宿主回退：不删就是现在的行为。等 HomeAlpha / Blur 接管启动淡化（或把这两根弹簧也改成"只换力"）时一起删；"提前一帧"在写入点上的方向要先量（审计 11 认为现在可能反了） |
| 卡片消除验证 | 单张、280ms 内连续两张、消除后点卡片，都对 |

待办（按影响排序）：`y8.w` / `y8.j` 改为只换力、删全局钩子（先量提前一帧）；上浮幅度和节奏（M7）；M5 留下的几项。

## M6 修正：上滑进多任务卡片缩小两次

用户反馈。原因：上浮等卡片基本到位（宿主缩放 ≤ 1.015）才开始，那时宿主的到达已经慢到 −0.28/s，上浮从零速度起步又把缩小加速到 −0.38/s，再减速回弹：速度先降、再升、再降，看起来是两次缩小（按多任务键那条最明显）。

改法：上浮和到达是一个动作，像原生的过冲。离线用宿主的到达曲线（临界阻尼 ω≈23.4；从全屏静止、快速和慢速松手三种）搜起点和升起时长，判据是从宿主最快那一刻起合成速度只减不增，直到回弹。进入后 60–80ms 开始、200–360ms smoothstep 升起都满足；取 80ms 和 240ms（松手时 launcher 常卡 40–60ms，相当于起点相对提前，80ms 留出余量），转折约 320ms，最深 0.976–0.978。不再需要"卡片到位"的输入。单测 `CardsRiseTest.oneShrink` 用同样三种宿主曲线检查；把参数改回 200ms + 120ms 时它报"又加速"。

真机重测：按多任务键那条合成速度 −1.60 → −0.04 /s 单调减小后回弹；上滑那条同样，中间有一次 launcher 整体卡 44ms（宿主和我们都没写），值按时间连贯。

## M6 修正二：手势进入不再自动上浮

用户反馈：还是两次上浮，从桌面进入最明显，像是手势结束后才发生、不跟手。探针（`H`）录桌面上滑 → 停顿 → 继续上推 → 松手：判定进入多任务后 80ms 起我们的上浮自己播，峰值在约 730ms（手指还按着）；之后手指继续上推，宿主的阻力（P4b）让卡片跟手缩小、上移（0.948、−20px），松手后落回。两次分别是我们的和宿主跟手的，我们这次和手无关。

改法：只有没有手指的进入（多任务键：应用前台时宿主合成的一次"上滑 → 松手"手指不动；桌面 / 抽屉里直接切状态）自己上浮。手指的进入（上滑松手到多任务、桌面上滑停顿、快速切换）交给手指：宿主的阻力本来就跟手。适配层在 `onGestureStarted` 清零、`updateDisplacement` 位移超过 1px 记"手指动过"，放进 `END_TARGET` 的 flag；从多任务族以外进入 OVERVIEW 时看事件前后是否有手势。

真机：桌面上滑停顿再上推、应用上滑停顿松手：0 帧上浮；桌面按多任务键、应用前台按多任务键：各一次，峰值 1。

没动的：上滑松手到多任务（没推过位移 1）现在没有任何上浮，卡片只是到位；手指推过 1 时宿主的阻力跟手，松手后落回用的是宿主自己的曲线（P4c 线性 ≥80ms、位移的松手弹簧），不带手指速度。

## M6 修正三：桌面停顿后上推、松手的回落带手指速度

宿主（`NoButtonNavbarToOverviewTouchController.goToOverviewOrHomeOnDragEnd`）松手后用 `createAtomicAnimation(OVERVIEW, OVERVIEW)` 收回阻力（缩放、二级平移），用 `RecentsView.animate()` 收回侧向 / 向下的位移，时长 max(80ms, 距离 dp / 0.8)、固定插值器，不带速度。`OverviewResistRelease`：拖动中在 `onDrag` 之后记卡片的二级平移和 RecentsView 位移，松手时取三者中最远的那个，最近 50ms 最小二乘求速度，两边动画都换成 `SpringCurve(SYSTEM, 速度 / 剩余距离)`（时长在 `createAtomicAnimation` 里改，插值器在 `prepareForAtomicAnimation` 之后填满）。手指还在推时速率为负：卡片顺势再走一点再落回。动画器第一帧画进度 0，松手那帧原地停住；曲线提前一帧（第一帧就是 8ms 后的位置）。

真机：上推中松手 −45.4 → −46.6 → −46.0 → −44.2 px，转向连续，没有停帧；停住后松手从静止起步，第一帧就动；侧向拖动松手（92px、596 px/s 背离）走同一条曲线。从应用上滑推过位移 1 再松手本来就带手指速度（`hookSwipeRelease` 的位移曲线），没改。
