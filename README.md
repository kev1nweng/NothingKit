# NothingKit

一个面向 Nothing OS 的 Xposed 自定义模块，基于现代 Xposed API（[libxposed](https://github.com/libxposed/api) API 101/102），运行在 [Vector](https://github.com/JingMatrix/Vector)（原 LSPosed JingMatrix 分支）或 LSPosed 2 上。

> 早期开发中，目前在 Nothing Phone (3) / Nothing OS 5.0 上测试。

## 功能

每个功能都可以在模块设置里单独开关，每个分类还有总开关；改完后重启对应进程生效（设置页右上角有"重启 SystemUI"）。

**锁屏**
- 锁屏媒体播放器样式优化：把媒体播放器与上方小组件、下方通知之间的间距都加到与小组件行距一致
- 统一锁屏快捷按钮边距：手电筒 / 相机按钮到底部的距离与到两侧的距离一致
- 锁屏隐藏小白条：锁屏时隐藏手势导航条（手势不受影响），底部提示文字移到指纹与屏幕底边正中间。需要作用域同时勾选 SystemUI 和 Nothing Launcher
- 亮屏 / 熄屏动画优化：亮屏时锁屏元素以 500ms easeOutExpo 上浮并淡入，熄屏时以同样曲线淡出而不是瞬间消失。息屏显示关闭、开启但不在定时时段、全天显示三种情况分别适配；AOD 可见时不做淡入淡出
- AOD 小组件交叉渐变：进入或退出息屏显示时，小组件在正常样式和 AOD 描边样式之间以 500ms easeOutExpo 交叉渐变，而不是瞬间切换
- 解锁放大动画：解锁时应用或桌面从屏幕中心 80% 大小以 500ms easeOutExpo 放大到全屏，取代原来的上浮效果；从通知直接进入应用时仍走通知启动动画

**密码界面**
- 放大密码界面提示文字：把“输入数字密码”等提示从 14sp 放大到 20sp
- 密码键盘样式优化：数字键加上圆形背景，行列间距统一为 20dp，键盘不再过宽
- 紧急呼叫与指纹对齐：把紧急呼叫按钮下移到与屏下指纹同一高度
- 密码圆点紧跟提示文字：输入的密码圆点移到“输入数字密码”正下方，不再贴着键盘
- 上滑密码界面跟手：上滑呼出密码界面时内容随手指 1:1 移动，松手后以 500ms easeOutExpo 收尾

**导航**
- 小白条恢复 AOSP 宽度：把底部手势导航条从 Nothing 的 48dp 恢复到原生 Android 的宽度（手机上 108dp）。作用域需要勾选 Nothing Launcher
- 应用动画 easeOutExpo：打开应用、上滑回桌面、多任务（松手归位、从多任务打开应用、划掉卡片后其余卡片补位）统一改为 500ms easeOutExpo；桌面图标在打开应用时缩小到 90%（原为 95%）、回桌面时放大，与窗口动画同为 500ms easeOutExpo；应用抽屉展开也用 easeOutExpo，但时长跟随松手速度（180–450ms），过快的甩动会被限速过滤，抽屉、模糊和桌面的淡入淡出贯穿整个过程。收起保留 Nothing 原本的动画。作用域需要勾选 Nothing Launcher

- 返回手势 AOSP 样式：边缘返回时加上原生 Android 随手势伸缩变形的圆角背景（颜色跟随系统主题色），保留 Nothing 的点阵箭头，并按 Pixel 的比例放大背景、缩小箭头
- 使用 AOSP 快捷设置（实验性）：用 Android 17 原生磁贴网格替换 Nothing 的磁贴布局，窄边距，展开后像 Pixel 一样左右翻页；磁贴使用 Android 17 原生圆角（关闭为胶囊形，开启为圆角矩形）；大/小磁贴和磁贴顺序可在 AOSP 磁贴编辑页里调整，重启 SystemUI 后仍然保留（底栏设置按钮左边的编辑按钮进入）；媒体播放器与磁贴、亮度条使用同样的边距
- 快捷设置展开收起 easeOutExpo：下拉通知栏后在快捷设置（QQS）和完整快捷设置（QS）之间切换时，松手或点击后的动画改为 500ms easeOutExpo
- 毛玻璃通知栏：启用 AOSP 原生的半透明通知栏，背景用系统窗口模糊；快捷设置区约 60% 不透明，通知区 80%，通知卡片恢复 AOSP 的半透明样式。手机过热、省电模式下系统会关闭模糊，此时退回不透明配色。需要重启 SystemUI
- 毛玻璃应用抽屉：应用抽屉背景改为约 60% 不透明并模糊壁纸，与通知栏的快捷设置区同一层级；分类卡片只有图标，用 45% 的浅底，搜索栏 80%；列表在搜索栏上方留出间距并渐隐，滚到底时渐隐消失；Dock 和桌面搜索框随抽屉淡出。作用域需要勾选 Nothing Launcher
- 应用开闭与多任务模糊：打开应用时桌面壁纸和图标随窗口展开逐渐模糊，回到桌面时逐渐变清晰；多任务背景为模糊的壁纸（AOSP 的景深模糊，Nothing 原本关闭了它）。作用域需要勾选 Nothing Launcher

**声音**
- “使用 AOSP 音效”开关：在系统设置“声音与振动 → 系统提示音和振动”顶部加一个开关，把锁屏 / 解锁、充电、低电量、底座和截屏提示音换成原生 Android 音效（按键音由 system_server 加载，不在其中）。需要作用域勾选“设置”和 SystemUI，安装 [`ksu-aosp-sounds`](ksu-aosp-sounds/) 模块，并在 KernelSU 里为 SystemUI 关闭“卸载模块”
- “更纱黑体”系统字体：在系统设置“显示 → 默认字体”里加一个 Sarasa Gothic 选项（Sarasa Gothic SC，带 hinting），选中并重启后作为系统默认字体；Nothing 自己的 Roboto / Geist 两项照常。需要安装 `ksu-sarasa-font` 模块

**调试**
- 注入探针：SystemUI 启动时写日志，确认模块已注入
- 允许截取锁屏密码界面：去掉密码键盘的防截屏标记，方便调试布局（调试完请关闭）

## 要求

- Nothing / CMF 手机，Nothing OS 4.x（Android 16）或 5.0
- Magisk 或 KernelSU，并开启 Zygisk
- Vector / LSPosed 2（需要支持 libxposed API 101 及以上）
- 旧版 LSPosed（只支持 `de.robv` 旧 API）**不**兼容

## 构建

需要 JDK 17+ 和 Android SDK（compileSdk 37.2，缺失时 Gradle 会自动下载）。

```bash
./gradlew :app:assembleDebug
```

APK 在 `app/build/outputs/apk/debug/`。安装后在 Vector 里启用模块，勾选作用域（默认推荐 SystemUI 和 Nothing Launcher），然后重启对应进程：

```bash
adb shell killall com.android.systemui
```

日志在 Vector 管理器的日志页，或用 `adb logcat -s NothingKit`。

debug 包可以在锁屏状态下用 adb 切换功能开关：

```bash
adb shell am broadcast -n io.github.kev1nweng.nothingkit/.debug.DebugPrefsReceiver -a io.github.kev1nweng.nothingkit.SET_FEATURE --es key bouncer_message_size --ez enabled true
```

## 项目结构

```
app/src/main/
├── resources/META-INF/xposed/   # 模块元数据：入口类、API 版本、推荐作用域
├── kotlin/io/github/kev1nweng/nothingkit/
│   ├── shared/                  # 功能定义（Feature）与偏好键，UI 和 Hook 共用
│   ├── xposed/                  # 注入到目标进程的代码
│   │   ├── NothingKitModule.kt  # 入口：按包名分发、读取开关、安装 Hook
│   │   ├── Hook.kt              # Hook 接口与 HookContext 工具方法
│   │   ├── HookRegistry.kt      # 所有 Hook 的注册表
│   │   └── hooks/<目标>/         # 具体 Hook，按目标应用分目录
│   └── ui/                      # 模块自身的设置界面（Compose）
```

设置界面通过 libxposed service 把开关写进框架托管的 remote preferences，Hook 端在目标进程里读取同一组偏好。

## 添加一个功能

1. 在 `shared/Features.kt` 里加一个 `Feature`（key 一旦发布就不要改），并加进 `Features.all`。
2. 在 `xposed/hooks/<目标>/` 下实现 `Hook`。
3. 在 `HookRegistry.hooks` 里注册。
4. 如果目标是新的应用，把包名加进 `META-INF/xposed/scope.list` 和 `Packages`。

## 许可

待定。
