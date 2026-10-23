# 2Cents Player

原生 Android / iOS 音乐播放器 monorepo。两端沿用 Listening Room 设计：听音室、发现、搜索、音乐库，以及常驻迷你播放器。

| 应用 | 技术栈 | 最低系统 |
| --- | --- | --- |
| Android | Kotlin、Jetpack Compose、Media3 | Android 8 / API 26 |
| iOS / iPadOS | Swift、SwiftUI、AVFoundation、MediaPlayer | iOS / iPadOS 17 |

## 仓库结构

```text
apps/
  android/                    # 原 Android 工程，包名与应用数据保持兼容
  ios/
    TwoCentsPlayer.xcodeproj/  # 可直接用 Xcode 打开，已提交
    project.yml               # XcodeGen 工程源文件
    TwoCentsPlayer/            # SwiftUI 界面、播放会话、持久化
    TwoCentsPlayerTests/       # 播放竞态、搜索竞态、音乐库恢复测试
    TwoCentsPlayerUITests/     # 搜索 → 播放 → 收藏 → 歌词 → 恢复
packages/
  PlayerCore/                 # Apple 平台 Swift Package：模型、音源、歌词、电台
  contracts/                  # Kotlin / Swift 共用的数据规范与测试样例
design-system/                # 两端共同的 Listening Room 设计规范
scripts/                      # 根目录构建入口与工具脚本
docs/                         # 架构、平台差异和历史设计记录
```

Android 原目录 `android/` 已移动到 `apps/android/`。Android Studio 请重新打开新目录；旧的 `docs/superpowers/` 记录中的 `android/` 路径指迁移前位置。

## 开发与构建

Android 需要 JDK 17 或 21、Android SDK 35。iOS 需要 macOS 和 Xcode 16+（部署目标为 iOS 17）。不需要 Node、CocoaPods 或额外服务端。

```bash
make help
make android          # APK: apps/android/app/build/outputs/apk/debug/app-debug.apk
make android-test
make core-test        # macOS 上运行 Swift Package 与共享契约测试
make ios              # 无签名的 Simulator 构建
make ios-smoke        # 独立模拟器 App 内运行离线 AVPlayer 功能测试
make ios-test IOS_DESTINATION='platform=iOS Simulator,name=iPhone 16'
```

`scripts/android.sh` 在 macOS 上可自动使用 Android Studio 自带 JDK 和默认 SDK；也可显式设置 `JAVA_HOME` / `ANDROID_HOME`。

打开 iOS 工程：

```bash
open apps/ios/TwoCentsPlayer.xcodeproj
```

选择 `TwoCentsPlayer` scheme 和模拟器运行。真机运行在 Signing & Capabilities 中选择自己的 Team，必要时修改 Bundle Identifier。仓库没有绑定个人签名证书，也没有配置任何 API Key。

新增、移动 iOS 文件或修改 target 时，编辑 `apps/ios/project.yml` 后运行 `make ios-project`，并一起提交工程变更。此命令需要 [XcodeGen](https://github.com/yonaskolb/XcodeGen)。普通开发直接打开已提交的工程即可。

## iOS 功能

- 网易云与酷我聚合搜索、分页、单源失败降级。
- 在线榜单、分类、刷新、整榜队列播放。
- 原生音频播放、进度拖动、前后切歌、队列、后台播放与锁屏控制、AirPlay。
- 耳机断开暂停、音频中断处理；切歌和搜索请求防止旧结果覆盖新状态。
- 收藏、最近收听、队列与进度本地保存；重启后手动继续播放。
- 时间轴歌词、逐句定位、点击歌词跳转。
- 收藏随机播放；优先准备下一首，并分批预解析后续音源；运行时检测电台异常短音频。
- 缺失封面/专辑/时长补全；歌词跨源查找、20 首缓存、人员信息、独立刷新、播放控制及手动滚动后恢复跟随。
- 探索电台与 Android 使用同一套推荐规则：长期口味画像、热榜与搜索候选、AI 优先、相似歌曲兜底、动态探索、反馈撤销与自动补歌；服务密钥保存在 Keychain。

Swift 核心库由 iOS 应用直接依赖；Android 保持独立 Kotlin 实现。两端共享数据契约、质量规则样例和设计规范。推荐行为通过 Android 原实现生成的共用样例验证，见 [推荐对齐说明](docs/radio-parity.md)；构建与真机验收见 [iOS 适配说明](docs/ios-and-monorepo.md)。

本轮功能补齐范围、模拟器测试方式和保留的行为差异见 [iOS 功能与可用性说明](docs/ios-functional-parity.md)。
