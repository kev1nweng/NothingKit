# 20 窗口飞行放到独立线程：调研与设计

状态：调研完成；P1（影子线程）已在机上跑过并达标；P0 的启动器侧归因见 §9：这组测试里关闭动画没有主线程掉帧，P2 暂缓。2026-12-07。

## 1. 为什么要做

一次关闭动画（前台是很轻的电话应用，120 Hz）中，启动器主线程每帧平均 6.9 ms，预算 8.33 ms：

| 阶段 | ms |
|---|---|
| 动画回调（Nothing 的弹簧、我们的 director / sink 等） | 2.5 |
| 测量、布局 | 1.1 |
| 绘制、同步 | 0.6 |
| RenderThread 提交 | 1.3 |

同一段时间里启动器线程的调度等待 p95 < 0.1 ms，SF 合成 2.5–3.8 ms（RackDefocus 和原生模糊相差约 0.6 ms，见 ksu-rackdefocus/README）。
所以轻负载下 CPU 没被抢、合成也不慢，问题是只剩约 1.4 ms 余量：前台应用一重，主线程这 6.9 ms 一被拉长就掉帧。
重负载下具体是哪一段被拉长还没测过（§6 P0）。

iOS 的动画在 render server 进程里插值和合成；ColorOS 的窗口在 `launcher.anim` 线程（nice −19）上驱动，每帧只做一点数学和一个事务（[12] §1、§3）。
两者的窗口都不在会被应用或启动器主线程拖住的地方。

## 2. 参照

- **ColorOS**（[12]）：`launcher.anim` HandlerThread，nice −19，`AnimationHandler.setProvider(SfVsyncFrameCallbackProvider)`；窗口和图标层每帧一个事务，`setFrameTimelineVsync(getSfInstance().getVsyncId())` 后直接 `apply()`；主线程对该 leash 的写入在 applier 处丢弃（`mAsyncAnimStarted`）；关闭结尾的"真图标显示 + 图标层隐藏"在主线程合并进启动器下一帧。只有图标能放进独立图层时才走这条路；主屏图标的缩放和透明度仍是主线程上的 View 弹簧，与窗口不同步。
- **system_server `SurfaceAnimationRunner`**：线程 `android.anim.lf`，`THREAD_PRIORITY_DISPLAY`（−4），私有 `AnimationHandler` + SF vsync；每帧在 `CALLBACK_TRAVERSAL` 里 `setAnimationTransaction(); setFrameTimelineVsync(vsyncId); apply()`，并发 `Boost.INTERACTION`。
- **WM Shell**：`wmshell.anim` 线程（−4），用 app vsync（`Choreographer.getInstance()`），每帧 `setFrameTimelineVsync(getVsyncId()); apply()`。
- **AOSP Launcher3**：没有先例。所有 leash 写入都走 `SurfaceTransactionApplier.scheduleApply`（RT 帧回调 → `mergeWithNextTransaction`），和启动器的帧锁在一起。

## 3. 平台事实（AOSP main 源码，行号见调研时拉取的副本）

**vsync**
- `Choreographer.getInstance()` / `getSfInstance()` 是按 Looper 的 ThreadLocal，任何 HandlerThread 都有自己的 vsync 接收器。
- SF 源（appSf）比 app 源更早触发，延迟更低；但只读 flag `deprecate_vsync_sf` 打开时，SF 源会静默退回 app 源。Nothing 的构建上未确认。

**`setFrameTimelineVsync(id)` 不只是记账**
- 预测呈现时间比 SF 当前预期晚半帧以上的事务会被当作"早到"扣住，直到那一帧（100 ms 内）。
- 有效 id 会跳过帧率覆盖的节流。
- 无效或过期的 id 表示"下一次 SF 帧就应用"。
- `setDesiredPresentTime` 不会越过更早的事务。

**顺序（最关键）**
- 每个进程有一个默认 apply token；每个 BLASTBufferQueue 有自己的 token，经 `mergeWithNextTransaction` 合并的事务带的是 BBQ 的 token。
- SF 按 token 分队列，队首没就绪（未 signal 的 fence、背压、屏障、早到）只卡住自己那条队列。
- 所以动画线程用默认 token apply 的事务**不会被启动器的缓冲区事务卡住，但与它也没有先后保证**：同一次 commit 里都就绪的不同 token 事务，按哈希表迭代顺序应用。WM Shell 来自另一个进程，同样无序。
- 同一 token 内按到达顺序。普通 `apply()` 是双向 binder 调用（返回时已进 SF 队列）。

**线程安全**
- `Transaction` 没有锁：一个对象只能一个线程用。
- `SurfaceControl.release()` 无锁地清零 native 指针；setter 先查再用，跨线程 release 可能 use-after-free。
- `applyTransactionOnDraw`、`registerRtFrameCallback` 都不是线程安全的，必须在主线程调用。

**调度**
- init 设了 `setrlimit nice 40 40`，sepolicy 给所有域 `setsched`：应用可以把自己的线程设到 −19。
- SCHED_FIFO 需要 RLIMIT_RTPRIO，应用拿不到（未在机上确认）。
- `sys.use_fifo_ui` 只给 top-app 的主线程和唯一登记的 RenderThread FIFO 1，不能加别的线程；没开时它们是 −10。
- 播放过渡的进程（关闭时是启动器）也在 top-app 组（"running-remote-anim"），和真正的前台应用一起竞争。
- ADPF：`PerformanceHintManager.createHintSession(tids, target)` 接受本进程任意 tid，可以给动画线程单独建会话。

**hidden API**：`SfVsyncFrameCallbackProvider`、`getSfInstance`、`setFrameTimelineVsync`、`getVsyncId` 都是 `@hide`；Nothing 启动器是平台签名，不受 hidden API 限制。

## 4. 我们现在的耦合点

窗口每帧在主线程上的路径：`FluidWindowHook.frame`（Choreographer，main）→ `step` → `followSlot` / `slotFactor`（读 `DirectorDrive.homeScaleNow()` / `iconScaleRef()`）→ `WindowMotion.evaluate` → `writeState` + `dispatch`（调 Nothing `RectFSpringAnim` 的监听器）→ Nothing 建 `SurfaceTransaction` → sink（`forSurface` / `getTransaction` 钩子）→ `writeSink`（矩阵、裁剪、圆角、genie、`IconLayer.place`）→ Nothing 的 applier 合并进启动器下一帧。

拆出去要解决的：

1. **落点依赖主屏缩放的当前值。** M5 的关闭每帧按 `homeScaleNow / s0` 算尺寸因子，`HomeScalePresenter` 的弹簧在主线程 pre-draw 里推进。
2. **结尾交接。** `IconHandover` / `IconLayer.land` 必须和启动器画出真图标的那一帧同时生效。
3. **开头交接。** 松手前窗口由 Nothing 的 `TaskViewSimulator` 在主线程写（合并进 BBQ 事务）；动画线程第一次直接 apply 的写入可能比主线程最后一次先到，窗口会回跳一帧。
4. **binder 线程上的写入方。** 打断衔接（seam）：`buildStartTransaction` / `buildFinishTransaction` 在 binder 线程，shell 自己的起始 / 结束事务来自另一个进程，和动画线程的事务无序。这正是"genie 清除被后来的事务覆盖"那类 bug。
5. **主线程读窗口进度。** `HomeDim.flight`、director 的 Home 帧读窗口宽度进度。
6. **Nothing 的 `RectFSpringAnim`** 仍在主线程按我们的时间推进，它的监听器还驱动别的东西（浮动图标、结束门），这些留在主线程。

## 5. 设计

**范围**：只接管装了 SF genie、有 `IconLayer` 的飞行（sink 路径），和 ColorOS 一样。分屏、无补丁 SF、`LaunchIconLift` 的 SCVH 路径留在主线程。主屏缩放、模糊、卡片、手势拖动都留在主线程。

**线程**：一个 HandlerThread（如 `nk.window`），nice −19；为它单独建 ADPF 会话，目标为一帧的周期。
帧回调用 `Choreographer.getInstance()`（app vsync，和 WM Shell 一样）：它的 vsync id 和启动器自己的帧指向同一次呈现，窗口和主屏不会错开 1–2 帧。SF 源更早，却会让窗口比主屏内容早一帧（调研陷阱 4）。
每帧的运动时间取该帧的预期呈现时间（`FrameData` 的 preferred timeline）；主线程算主屏缩放时也用同一时间，两边是同一函数在同一时刻的值。

**所有权**：每个飞行有一个 `Owner`（代数 + 状态：MAIN → HANDING_IN → THREAD → HANDING_OUT → DONE），状态由动画线程和主线程通过一把锁切换。
- THREAD 期间 sink 收到 Nothing 对该 leash 的写入时直接丢弃（不写），ColorOS 的 `mAsyncAnimStarted` 同理。
- 动画线程持有 leash 和图标层的**自有副本**（`SurfaceControl(SurfaceControl, String)` 拷贝构造，native 引用计数），只在本线程 release：宿主 release 它那一份不影响我们（解决陷阱 1）。seam 已经这样用过副本。
- 每帧在锁内构建并 `apply()`（双向 binder：返回时事务已进 SF 队列）。

**开头交接（MAIN → THREAD）**：
- 飞行前几帧照旧在主线程跑（今天的路径，合并进启动器帧）。
- 对携带最后一次主线程写入的那个事务注册 `addTransactionCommittedListener`；提交后才切到 THREAD。运动是闭式的，换线程不改变数值，所以不会有跳变。
- 代价：前 1–2 帧仍受主线程影响。松手瞬间本来就有 Nothing 的工作，这一段先接受。

**结尾交接（THREAD → MAIN）**：
- 动画线程判定落定后停钟，最后一帧 `apply()` 后等它提交（committed listener，超时 20 ms），再 post 到主线程。
- 主线程用一个新事务写入窗口和图标层的最终状态，连同 `IconHandover` / `IconLayer.land` 一起 `applyTransactionOnDraw` 并 `invalidate()`（陷阱 2、5）。之后才调 Nothing 的结束逻辑和 `finishController`，shell 的结束事务只会更晚到。

**binder 线程上的打断**：`buildStartTransaction` / `buildFinishTransaction` 的钩子先在锁内把 Owner 设为 HANDING_OUT（动画线程下一帧不再写），再等动画线程最后一个事务提交（最多一帧），然后照今天的逻辑构建 seam。
阻塞的是启动器自己的 binder 线程，测量里这段离主线程处理还有 3–14 ms 的余地（[18]），先实测等待长度。

**主屏缩放（耦合点 1）**：`HomeScalePresenter` 的弹簧在每次改目标时发布一个不可变的段（起点值、速度、目标、ω、起始时刻；加速尾段同理）到 volatile 字段。任何线程都能按时间算出 `s(t)`，主线程 pre-draw 和动画线程用同一段、同一时刻。`iconScaleRef` 同理。
主线程掉帧时，屏幕上的图标停在旧值，窗口继续：只在交接时可能看出来，而交接帧由主线程合成，那一帧两者一致。

**窗口进度（耦合点 5）**：动画线程每帧发布一个快照（窗口矩形、宽度进度、genie 形状）；`HomeDim` 的图层可以一起搬到动画线程的事务里（它是 SurfaceControl），director 的 Home 帧读快照。

**降级**：动画线程里任何异常 → Owner 回到 MAIN，主线程从当前时间继续（闭式运动，没有跳变），并记录到 `LauncherHealth`。用 trace flag 单独开关，验证前默认关。

## 6. 分步计划（每步先验证再提交）

- **P0 测量（需手机）**：
  - 确认 `deprecate_vsync_sf`、`sys.use_fifo_ui`，以及 `setThreadPriority(−19)` 在启动器进程里是否生效。
  - 轻、重两种前台应用各 20 次开 / 关，记录 framestats、atrace（sched + gfx）、simpleperf，把掉帧归到"主线程晚""RenderThread/GPU""SF"。
  - 主线程那类不占大头就停在这里，先做别的（例如削减动画回调的 2.5 ms）。
- **P1 影子线程**：动画线程跑闭式运动，只记录不写，和主线程每帧的矩形比对；测重负载下它的帧回调抖动和 ADPF 效果。
  实现：`WindowThread`（trace flag `v`）。主线程每帧算完后发布一份快照（`WindowMotion.copy()`，只在改道时重新拷贝，`version` 计数），线程 `nk.window`（nice −19、自己的 ADPF 会话）用 app vsync 的 `postVsyncCallback` 逐帧：先在副本上重算主线程那一帧（矩形必须一致），再算自己这一帧。
  跑法：`setprop debug.nothingkit.trace v`，重启启动器，`adb logcat -v monotonic -s NothingKit > log.txt` 同时用 `tools/touch/run.sh` 重复开关应用（轻、重两种前台应用），然后 `tools/windowthread/analyze.py log.txt`：每段飞行里两边各跳过多少个 vsync、线程有帧而主线程没有的帧数、线程回调延迟和工作耗时、副本和主线程矩形的最大差。
  通过标准：副本差 < 0.01 px；重负载下线程跳过的 vsync 明显少于主线程，回调延迟 p95 < 2 ms，工作 < 0.5 ms。
- **P2 关闭**：仅关闭、无打断时接管；开头交接 + 结尾交接。用屏幕捕获逐帧看交接帧，atrace 看重负载下是否不再掉帧。
- **P3 打开**。
- **P4 打断**（seam、反向打开、多开），加上 binder 线程的锁和等待。
- **P5** `HomeDim` 和主屏缩放段发布。

## 7. 风险（按严重度）

1. 动画线程的晚到事务落在交接或 shell 结束之后（覆盖真图标、留下 stretch）：靠停钟 + 等提交 + 交接事务里写最终状态。
2. leash release 和动画线程写入竞争导致崩溃：自有副本 + 本线程 release。
3. 两个写入方：THREAD 期间 sink 必须丢掉所有宿主写入，`WindowVelocity` 等只读钩子不受影响。
4. 窗口和主屏错帧：用 app vsync 和同一呈现时间。
5. 主线程 API 跨线程调用：交接一律 post 到主线程，事务对象不共享。
6. 拿不到 FIFO：前台应用的 FIFO 主线程和 RenderThread 仍会抢先；靠 −19 + ADPF，P1 实测是否足够。
7. SF 源 vsync 可能不存在：设计已改用 app vsync，不依赖它。
8. 早唤醒需要 `WAKEUP_SURFACE_FLINGER`：启动器是否有未知，没有就静默失效；不依赖它。

## 8. 机上待确认

- `getprop` 里的 `deprecate_vsync_sf` 状态（或日志里 vsync 源）、`sys.use_fifo_ui`。
- 启动器线程设 −19 后 `/proc/<pid>/task/<tid>/stat` 的 nice。
- 启动器是否有 `WAKEUP_SURFACE_FLINGER`。
- androidx `SpringAnimation` 的 AnimationHandler 是否按线程（我们不用它驱动窗口，只是确认 Nothing 的 `RectFSpringAnim` 不会被带到别的线程）。

## 9. 机上结果（2026-12-07）

测法：每组 12 次开 / 关，用 `tools/touch` 从主屏点图标，等 1.3 s 后上划回家。轻前台用「电话」，重前台用 bilibili。
面板用最低亮度点亮：面板关着时显示状态是 OFF，触摸控制器休眠，SF 退到 60 Hz 软件 vsync，计时测试只能亮屏做（`tools/panel/run.sh pause`）。
logcat 要流式写进文件：256 KiB 的环形缓冲只留得下最后 3 轮。

- 平台：`deprecate_vsync_sf` 和 `sys.use_fifo_ui` 都没设。`nk.window` 的 nice 是 −19（主线程和 RenderThread 是 −10）。
- **P1（影子线程）**，每组约 2300 帧：
  - 副本和主线程的矩形最大差 0 px。
  - 线程回调延迟：轻负载 p50 0.54 / p95 1.32 / p99 2.19 ms，重负载 0.75 / 1.56 / 2.26 ms，最大约 5 ms。
  - 工作耗时 p95 ≈ 0.1 ms，p99 ≈ 0.35 ms。
  - 两边都没有跳过 vsync：主线程在所有飞行里每个 vsync 都出了帧，所以"重负载下线程比主线程少跳帧"这一条没法验证。
  - 线程有帧、主线程没有的帧每组 9–12 个，都在飞行的首尾。
- **P0（启动器窗口的 framestats）**，每组 10 次开 / 关，每次动画后各 dump 一次。轻、重两种前台的结果相同，和前台负载无关：
  - 打开：
    - 飞行开始时（点击后约 25–50 ms，启动开始那一帧）一个主线程 10–13 ms 的帧。
    - 飞行结束（约 590 ms）偶尔有一帧：issue draw 6–10 ms。
  - 关闭：
    - 开头 framestats 显示 RenderThread 13–20 ms，"GPU" 约 13 ms。
    - 但这不是 GPU 工作。用 kgsl 的 `adreno_cmdbatch_submitted/retired` 看，这几帧每帧 GPU 只有 0.3 ms。
    - 真实情况：上划开始时启动器窗口拿到一个新 surface（`setSurface`，`VRI[SearchLauncher]#N frame=1`）。它的第一帧进了 shell 转场的同步事务，之后的帧在 SF 里排在屏障后面，直到 shell 应用那个事务、开始转场。
    - 这期间启动器继续画，4 帧堆积（每帧分配一块新 buffer，一块都没释放）。
    - 结果：前 5 帧上屏晚了约 41 ms（平稳时 32 ms，打开时 24 ms）。之后主线程被挡一个 vsync，内容时间跳两帧，延迟回到 32 ms。
    - 上屏间隔没有空洞（每个 vsync 都有一帧）。可见效果最多是开头约 40 ms 处一次两帧的内容跳动。这是 AOSP 转场同步的行为。
- **结论**：这组测试里，主线程不是动画掉帧的来源，把窗口搬到独立线程（P2）救不了这些帧。
  "随前台应用变卡"要先找到能复现的场景（哪个应用、在做什么），并用 atrace 看 SF 合成和应用自己的帧。
  framestats 的 GpuCompleted 在新 surface 的头几帧里包含排队时间，不能当 GPU 耗时读；要看 GPU 用 kgsl 事件（`atrace --async_start` 后打开 `events/kgsl/adreno_cmdbatch_*`）。

