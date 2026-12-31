# NothingKit

[English](README.md) | **简体中文**

对 Nothing OS 5.x 的 UI/UX 改进。这是一个 Xposed 模块，基于现代
[libxposed](https://github.com/libxposed/api) API（101 / 102），运行在
[Vector](https://github.com/JingMatrix/Vector)（原 LSPosed JingMatrix 分支）或 LSPosed 2 上。

> 在 Nothing Phone (3) / Nothing OS 5.0（Android 17）上开发和测试。其他 Nothing / CMF 机型或版本可能只有部分功能可用。

- [截图](#截图)
- [功能](#功能)
- [要求](#要求)
- [安装](#安装)
- [配套 KernelSU 模块](#配套-kernelsu-模块)
- [构建](#构建)
- [开发](#开发)

## 截图

<p align="center">
  <img src="docs/screenshots/06-lockscreen.jpg" height="400" alt="lockscreen">
  <img src="docs/screenshots/04-home-lucent.jpg" height="400" alt="home-lucent">
  <img src="docs/screenshots/03-qqs-brightness.jpg" height="400" alt="qqs-brightness">
  <img src="docs/screenshots/05-aosp-quick-settings.jpg" height="400" alt="aosp-quick-settings">
</p>
<p align="center">
  <img src="docs/screenshots/07-bouncer.jpg" height="400" alt="bouncer">
  <img src="docs/screenshots/08-app-drawer.jpg" height="400" alt="app-drawer">
  <img src="docs/screenshots/09-recents.jpg" height="400" alt="recents">
  <img src="docs/screenshots/10-volume-dialog.jpg" height="400" alt="volume-dialog">
</p>
<p align="center">
  <img src="docs/screenshots/01-settings.jpg" height="400" alt="settings">
  <img src="docs/screenshots/02-category.jpg" height="400" alt="category">
  <img src="docs/screenshots/12-aosp-sounds.jpg" height="400" alt="aosp-sounds">
  <img src="docs/screenshots/11-sarasa-font.jpg" height="400" alt="sarasa-font">
</p>
<p align="center">
  <img src="docs/screenshots/13-thumb-reach.jpg" height="400" alt="thumb-reach">
  <img src="docs/screenshots/14-pinyin-search.jpg" height="400" alt="pinyin-search">
  <img src="docs/screenshots/15-hide-keyboard.jpg" height="400" alt="hide-keyboard">
  <img src="docs/screenshots/16-dual-wallpaper.jpg" height="400" alt="dual-wallpaper">
</p>
<p align="center">
  <img src="docs/screenshots/17-landscape-qs.jpg" height="400" alt="landscape-qs">
</p>

## 功能

每个功能都有独立开关，每个分类还有总开关；改完后重启对应进程生效（设置页右上角有“重启作用域”，会重启 SystemUI、桌面和设置；系统框架里的功能需重启手机）。表中“作用域 / 依赖”一列列出除 SystemUI 之外需要在 Vector 里勾选的作用域和其他前提。

### 锁屏

| 功能 | 说明 | 作用域 / 依赖 |
| --- | --- | --- |
| 锁屏媒体播放器样式优化 | 媒体播放器与上方小组件、下方通知的间距与小组件网格行距一致 | |
| 统一锁屏快捷按钮边距 | 手电筒和相机按钮到底部的距离与到两侧的距离相同；解锁时与锁屏其他内容一起消失 | |
| 锁屏隐藏小白条 | 锁屏时隐藏手势导航条（手势不受影响），提示文字移到指纹与底边正中间 | Nothing Launcher |
| 亮屏 / 熄屏动画优化 | 亮屏时锁屏元素以 500ms easeOutExpo 上浮淡入，熄屏时淡出而不是瞬间消失；AOD 关闭、定时未到和常亮三种模式分别适配 | |
| AOD 小组件交叉渐变 | 进出息屏显示时，小组件在正常样式和 AOD 样式之间交叉渐变，而不是瞬间切换 | |
| 解锁放大动画 | 解锁时应用或桌面从 80% 大小以弹簧动画放大到全屏，取代原来的上浮；熄屏下直接指纹解锁时同样生效 | |
| 解锁不闪黑 | 桌面在解锁瞬间被重建时（主题或系统组件更新后）保留锁屏后面的壁纸 | 系统框架，需重启 |

### 密码界面

| 功能 | 说明 |
| --- | --- |
| 放大密码界面提示文字 | “输入数字密码”等提示从 14sp 放大到 20sp |
| 密码键盘样式优化 | 数字键加圆形背景，行列间距统一，键盘不再过宽 |
| 密码圆点紧跟提示文字 | 密码圆点移到提示文字正下方，而不是贴着键盘 |
| 紧急呼叫与指纹对齐 | 紧急呼叫按钮下移到与屏下指纹同一高度 |
| 上滑密码界面跟手 | 上滑时内容随手指 1:1 移动，松手后以带着手指速度的弹簧收尾 |

### 通知与快捷设置

| 功能 | 说明 | 依赖 |
| --- | --- | --- |
| 毛玻璃通知栏 | 启用 AOSP 原生的半透明通知栏和快捷设置，背景用窗口模糊 | 重启 SystemUI |
| 通知卡片背景模糊 | 通知横幅和锁屏通知变为半透明并模糊后方内容 | 毛玻璃通知栏 |
| 通知横幅飞入 | 横幅从屏幕上方飞入并以弹簧落定，收起时飞回（easeInExpo），去掉裁切展开 | |
| 通知拉成小窗更连贯 | 下拉通知打开小窗时沿一条路径直接变成小窗大小，松手后以带着拖动速度的弹簧完成（或退回），不再缩小、放大过头再缩回；半透明卡片沿途变为不透明 | |
| 使用 AOSP 快捷设置 *（实验性）* | 用 Android 17 原生面板替换 Nothing 的磁贴布局：左右翻页，大小磁贴和顺序可在 AOSP 编辑页调整 | |
| 下拉栏显示亮度条 | 首次下拉时在第一排磁贴下显示亮度条，继续展开时移入完整快捷设置 | AOSP 快捷设置 |
| 快捷设置展开收起动画 | QQS ↔ QS 切换以平滑的弹簧收尾，滑动松手时带上手指的速度 | |

手机过热或开启省电模式时系统会关闭窗口模糊，此时模糊类功能退回不透明配色。

### 桌面与多任务

以下功能都需要在作用域里勾选 Nothing Launcher。

| 功能 | 说明 | 依赖 |
| --- | --- | --- |
| 流体应用窗口（iOS 26） | 打开和关闭应用时窗口由可打断的弹簧驱动，参数取自 iOS 26：上滑回桌面带上手指的速度，飞回途中再点图标会顺势折返而不停顿 | genie 效果需要 [`ksu-rackdefocus`](ksu-rackdefocus/) |
| 应用动画优化 | 打开应用、上滑回桌面、多任务（含划掉卡片后的补位）和应用抽屉改用跟随松手速度的 easeOutExpo，开启流体窗口时改用其弹簧；从应用上滑时桌面在后方保持可见，小窗提示飞入飞出 | |
| 应用开闭与多任务模糊 | 打开、关闭应用和进入多任务时壁纸和图标逐渐模糊（AOSP 的景深模糊） | |
| 精简桌面主线程开销 | 去掉桌面主线程在每次手势开始、桌面每帧淡入淡出时重复做的工作 | |
| 毛玻璃应用抽屉 | 应用抽屉半透明并模糊壁纸，分类卡片和搜索结果略微半透明 | |
| 应用抽屉返回手势 | 去掉预测性返回的缩小，上滑回桌面的回拉更轻，松手后以 easeOutExpo 快速收起 | |
| 单手触达 | 在桌面右边缘上滑，图标收拢到右下角，滑到图标上松手即可打开 | |
| 小窗一次拉到全屏 | 按住迷你小窗下方的手柄或边角一直拉到接近屏幕大小，松手直接进入全屏；原厂只会停在中号小窗，需要再拉一次 | 系统框架，需重启 |

流体窗口、应用动画和应用开闭模糊同时开启时，桌面的各种过渡由同一套逻辑统一驱动：图标画在单独的图层上，应用后方的桌面像 iOS 一样压暗，从多任务键或桌面进入多任务时卡片会轻微上浮。

### 导航

| 功能 | 说明 | 作用域 / 依赖 |
| --- | --- | --- |
| 小白条恢复 AOSP 宽度 | 手势导航条从 Nothing 的 48dp 恢复到原生 Android 的 108dp | Nothing Launcher |
| 小白条跟手 | 导航手势时小白条按主屏幕自身的阻力曲线跟着手指移动，松手后弹簧回位 | Nothing Launcher |
| 返回手势 AOSP 样式 | 边缘返回时加上原生 Android 随手势伸缩、跟随主题色的圆角背景，保留 Nothing 的点阵箭头，按 Pixel 的比例调整 | |
| 键盘下方显示收起键盘 | 把键盘下方的 Essential Voice 按钮换成 AOSP 的收起键盘按钮，按钮颜色跟随系统深色模式 | 所用输入法（强行停止后生效） |

### 主题与壁纸

| 功能 | 说明 | 作用域 / 依赖 |
| --- | --- | --- |
| 浅色 / 深色壁纸 | 在模块的壁纸页分别为浅色和深色模式选一张图片。SystemUI 的壁纸渲染器把两张图都常驻在 GPU 上，切换深浅色时直接重绘，不经过系统的设置壁纸接口（动态取色仍跟随系统壁纸）。没选图片的模式显示系统壁纸；Lucent 毛玻璃卡片跟随当前显示的图片 | Nothing Launcher |
| Lucent 实时模糊 | Lucent 主题下，锁屏和主屏幕的小组件、文件夹、搜索框实时模糊后方内容，而不是用 Nothing 预先模糊（可能错位）的壁纸图片 | Nothing Launcher |
| Lucent 磨砂图标 | 使用 Nothing 图标主题时，主屏幕图标的不透明圆底换成与文件夹、小组件相同的半透明磨砂底板，文件夹和应用抽屉里的图标也变为半透明 | Nothing 图标主题；实时模糊需开启 Lucent 实时模糊 |
| 主题图标图形恢复正常大小 | 使用 Nothing 图标主题时，图标里的图形与该应用普通图标中的图形一样大，而 Nothing 把它们统一画得较小 | Nothing 图标主题 |
| 玻璃边框 | 给模糊卡片加 iOS 27 玻璃风格的锐化边缘（外圈暗线、内圈在边角高光的亮线）：通知卡片和通知面板、QS 磁贴和亮度条、音量条面板、应用抽屉卡片和 Essential Search 面板、Lucent 小组件 / 文件夹 / 搜索框 | 对应元素的模糊功能 |

### 显示

| 功能 | 说明 | 作用域 / 依赖 |
| --- | --- | --- |
| 更快降回低刷新率 | 画面静止后更快从 120Hz 降回 60Hz：原厂在最后一帧后等 1050ms，模块的显示页可设 100–1000ms（默认 300，立即生效）。锁 120Hz 的游戏不受影响；60Hz 是这块屏幕真正的最低刷新率 | 系统框架，需重启 |

### 声音与触感

| 功能 | 说明 | 作用域 / 依赖 |
| --- | --- | --- |
| 音量条背景模糊 | 音量条面板半透明并模糊后方内容 | |
| 音量条动画 | 以平滑的弹簧滑入、easeInExpo 滑出 | |
| “使用 AOSP 音效”开关 | 在“声音与振动 → 系统提示音和振动”里加开关，把锁屏、充电、低电量、底座和截屏提示音换成原生 Android 音效，可选替换哪几项 | 设置、[`ksu-aosp-sounds`](ksu-aosp-sounds/)、为 SystemUI 关闭“卸载模块” |
| 快速连按不丢震动 | 去掉 Nothing 对按键震动的 65ms 节流，快速打字时每次按键都震动 | 系统框架，需重启 |

### 字体

| 功能 | 说明 | 作用域 / 依赖 |
| --- | --- | --- |
| 自定义系统字体 | 在“显示 → 默认字体”里加两个选项：更纱黑体（Sarasa Gothic SC）和素笺（Geist Serif + 思源宋体） | 设置、[`ksu-sarasa-font`](ksu-sarasa-font/)，需重启 |

### 调试

默认关闭。

| 功能 | 说明 |
| --- | --- |
| 注入探针 | SystemUI 启动时写一条日志，确认模块已注入 |
| 允许截取锁屏密码界面 | 去掉密码界面的防截屏标记，方便调试布局；调试完请关闭 |
| SurfaceFlinger 帧率浮窗 | 浮窗显示 SurfaceFlinger 近期的帧率和帧时间（系统框架，需重启） |

## 要求

- 运行 Nothing OS 5.x 的 Nothing 手机（见开头说明）
- Root 并开启 Zygisk：KernelSU（配套模块需要）或 Magisk
- Vector 或 LSPosed 2，支持 libxposed API 101 及以上。只支持旧版 `de.robv` API 的 LSPosed **不**兼容

## 安装

1. 从 [Releases](https://github.com/kev1nweng/NothingKit/releases) 下载并安装 APK。
   GitHub 下载慢的话，可以用[备用下载](https://dl.kev1nweng.space/nothingkit/NothingKit-latest.apk)（始终是最新版 APK）。
2. 在 Vector 里启用模块，勾选推荐作用域：SystemUI、Nothing Launcher、设置和系统框架。
3. 重启手机，然后在 NothingKit 里打开需要的功能。

## 配套 KernelSU 模块

可选，各自配合一个功能使用。KernelSU 3.x 需要元模块（如
[Hybrid Mount](https://github.com/Hybrid-Mount/meta-hybrid_mount)）才能挂载模块文件。

| 模块 | 配合 | 说明 |
| --- | --- | --- |
| [`ksu-aosp-sounds`](ksu-aosp-sounds/) | “使用 AOSP 音效” | 同时加入 AOSP 的铃声、通知音和闹钟 |
| [`ksu-sarasa-font`](ksu-sarasa-font/) | 自定义系统字体 | 选中字体后需重启 |
| [`ksu-rackdefocus`](ksu-rackdefocus/) | 所有模糊效果、流体窗口的 genie | 通过修补手机自己的 SurfaceFlinger，把系统窗口模糊换成镜头散焦风格，并加入绘制应用窗口 genie 变形的着色器。预构建的 zip 只适用于构建时的固件，其他固件请用 `build.sh` 自行构建 |

## 构建

需要 JDK 17+ 和 Android SDK（compileSdk 37.2，缺失时 Gradle 会自动下载）。

```bash
./gradlew :app:assembleDebug
```

APK 在 `app/build/outputs/apk/debug/`。Release 包从 `local.properties` 的
`release.storeFile` / `release.storePassword` / `release.keyAlias` 读取签名密钥，没有时用 debug 密钥。

## 开发

日志在 Vector 管理器的日志页，或者：

```bash
adb logcat -s NothingKit
```

安装新版本后重启 SystemUI：

```bash
adb shell su -c 'killall com.android.systemui'
```

debug 包可以在锁屏状态下用 adb 切换功能开关：

```bash
adb shell am broadcast -n io.github.kev1nweng.nothingkit/.debug.DebugPrefsReceiver -a io.github.kev1nweng.nothingkit.SET_FEATURE --es key bouncer_message_size --ez enabled true
```

### 项目结构

```
app/src/main/
├── resources/META-INF/xposed/   # 模块元数据：入口类、API 版本、推荐作用域
└── kotlin/io/github/kev1nweng/nothingkit/
    ├── shared/                  # 功能定义与偏好键，UI 和 Hook 共用
    ├── xposed/                  # 注入到目标进程的代码
    │   ├── NothingKitModule.kt  # 入口：按包名分发、读取开关、安装 Hook
    │   ├── Hook.kt              # Hook 接口与 HookContext 工具方法
    │   ├── HookRegistry.kt      # 所有 Hook 的注册表
    │   ├── dex/                 # 查找 Nothing 混淆代码的 DexKit 查询
    │   └── hooks/<目标>/         # 具体 Hook，按目标应用分目录
    └── ui/                      # 模块自身的设置界面（Compose）
```

设置界面通过 libxposed service 把开关写进框架托管的 remote preferences，Hook 在目标进程里读取同一组偏好。

### 添加一个功能

1. 在 `shared/Features.kt` 里加一个 `Feature`（key 一旦发布就不要改），并加进 `Features.all`；标题和说明同时写进 `res/values` 和 `res/values-zh`。
2. 在 `xposed/hooks/<目标>/` 下实现 `Hook`；目标代码被混淆时在 `xposed/dex/DexQueries` 里加查询。
3. 在 `HookRegistry.hooks` 里注册。
4. 如果目标是新的应用，把包名加进 `META-INF/xposed/scope.list` 和 `Packages`。

## 许可

NothingKit 以 [GNU 通用公共许可证第 3 版（GPL-3.0）](LICENSE) 发布。
