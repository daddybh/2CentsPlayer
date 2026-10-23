# iOS 适配与 monorepo

## 架构决策

Android 使用 Compose、Media3 和 Android Service，无法直接编译为 iOS 应用。这次增加独立 SwiftUI 应用，播放交给 AVPlayer、AVAudioSession 和 MediaPlayer。最低 iOS 17，以使用 Observation、NavigationStack 和系统可访问性能力。

根目录使用 Makefile 统一命令，两端分别保留 Gradle / Xcode 原生构建。`packages/PlayerCore` 是 Apple 平台的 Swift Package，不宣称可以被 Kotlin 直接调用。`packages/contracts` 和 `design-system` 是跨平台共享边界。

| 层 | 职责 |
| --- | --- |
| PlayerCore | Track/Queue、URLSession 网络适配、双源搜索和匹配、歌词、推荐规划/召回/评分/编排、长期画像和电台会话 |
| PlayerStore | MainActor 播放状态、取消与请求身份、AVPlayer、锁屏控制、队列和电台生命周期 |
| LibraryStore / KeychainStore | 原子 JSON 持久化、密钥安全存储 |
| SwiftUI Views | 页面导航、展示、可访问性标签、提交用户操作 |

播放器只创建一次，放在 App 的环境中。页面切换不销毁播放器。歌曲解析、歌词和封面加载带有播放代次标识，旧请求即使迟到也不会覆盖新歌曲。搜索同样使用代次隔离。

## 数据与系统行为

- Application Support 中的 `library-v1.json` 保存收藏、最近 100 首、队列与进度，以及电台反馈、长期画像和待播缓存。初版永久屏蔽会迁移为有有效期的强负反馈，收藏和普通队列继续兼容。损坏或更高版本的数据不会被空音乐库覆盖。
- 普通队列和有效电台缓存恢复后暂停；上次处于电台但缓存过期时，重新生成并开始播放，与 Android 一致。播放链接可能过期，持久化时清空并在播放时重新解析。
- 推荐服务配置保存在 UserDefaults；密钥只存 Keychain，使用 `AfterFirstUnlockThisDeviceOnly`。
- 配置推荐服务后，保存并刷新、开启或补充电台时会把收藏种子、长期偏好、正负反馈、避让列表及候选歌曲发往该服务。没有应用自己的分析 SDK 或后台服务器。
- `UIBackgroundModes=audio`，配合 `.playback` / `.longFormAudio` 音频会话。后台播放遵循 [Apple 媒体播放配置](https://developer.apple.com/documentation/avfoundation/configuring-your-app-for-media-playback)，锁屏控制使用 [MPRemoteCommandCenter](https://developer.apple.com/documentation/mediaplayer/mpremotecommandcenter)。
- 网络默认 HTTPS。两个现有酷我协议端点使用精确域名 ATS 例外，部分媒体 CDN 使用 `NSAllowsArbitraryLoadsForMedia`；没有全局关闭 ATS。
- 酷我协议算法移植自仓库 Kotlin 版本，有相同的加密、歌词解码 golden vectors。网易云 EAPI 使用协议要求的 MD5/AES；这些固定协议常量不是用户密钥。

## 当前平台差异

| 能力 | iOS 当前实现 |
| --- | --- |
| 搜索、榜单、收藏、队列、歌词 | 已实现原生流程；榜单读取接口返回的前 100 首以内歌曲 |
| 音源回退 | 与 Android 一致的网易云官方 → Cunyu → Cenguigui → 酷我顺序，过滤试听/异常时长；跨源播放保留原歌曲身份 |
| 探索电台 | 已对齐 Android 实际启用的种子、画像、热榜/搜索候选池、AI 优先与相似歌曲兜底、评分/编排、反馈/撤销、缓存/补歌规则，详见推荐对齐说明 |
| Last.fm / 模型工具调用 | 当前 Android 主流程未启用；iOS 同样不增加这些未启用路径。现有搜索候选由本地代码生成，再让模型单次挑选 |
| 账号同步、离线下载 | 当前工程没有实现 |

Android 原有业务功能没有改动。策略一致不保证不同时间、不同网络下的实时候选和模型输出完全相同。远程音乐服务可能返回版权限制、不可播放链接或临时错误；界面会显示失败并提供重试或下一首。

## 验证入口

```bash
make android-test android
make core-test
make ios-smoke
make ios
make ios-test IOS_DESTINATION='platform=iOS Simulator,name=iPhone 16'
# 可选：访问真实音乐服务，检查搜索、榜单、歌词、解析与媒体 HEAD 请求
RUN_LIVE_MUSIC_TESTS=1 swift test --package-path packages/PlayerCore --filter LiveServiceTests
```

Swift Package 测试不需要模拟器，覆盖共享契约、酷我协议、歌词、队列、单源失败、取消、换源身份与严格歌曲匹配。应用单元测试覆盖持久化、防覆盖、播放请求竞态和搜索竞态。UI 测试用仅 Debug 可用的 `--ui-testing` 参数注入本地测试音频，不依赖外部曲库；正常启动始终使用真实服务。

`make ios-check` 直接用 iOS 真机和模拟器 SDK 检查 App / 测试代码，适合诊断 Xcode 组件问题。它不是完整 App 打包、UI 测试或真机验收的替代品。

`make ios-smoke` 另外编译隔离的测试 App，在模拟器中实际运行 AVPlayer 和生产 PlayerStore；覆盖预解析、缓冲期间切歌/暂停/跳转、实际短音频检测、歌词刷新、设置联动、电台恢复/退出和随机播放。使用本地静音 WAV 和注入的服务，不访问用户音乐库或推荐密钥。它补充运行时验证，不替代页面点击自动化和真机验收。

真机验收还需检查：锁屏切歌与拖动、后台连续播放、蓝牙/有线耳机拔出、电话/Siri 打断、AirPlay、网络断开重试；在小屏 iPhone 和 iPad 上检查布局、VoiceOver、大字体和减少动态效果。

## 本机 Xcode 故障说明

本次环境的 Xcode 26.6 与 `/Library/Developer/PrivateFrameworks` 中的旧系统组件不一致，`xcodebuild` 报 `IDESimulatorFoundation` / `DVTDownloads` 缺少符号，`simctl` 会进入 `-runFirstLaunch`。若遇到同样问题，需要通过 Xcode 的首次启动组件安装修复开发环境，再运行模拟器测试。代码编译检查通过不代表该环境的模拟器可运行。

本次另外使用 Swift 编译器直接链接了调试用模拟器 App，并通过现有 CoreSimulator 的 `simctl` 安装到 iOS 26.2 / iPhone 17 Pro，确认原生首页启动和布局。它不等同于标准 Xcode 打包或 UI 自动化通过。完整证据与限制见 [验证记录](../artifacts/ios/verification.md)。

## 后续维护

- 修改业务契约时一起维护 Kotlin / Swift 实现和共享测试样例。
- 修改 iOS target、资源或文件列表时，以 `project.yml` 为源重新生成 Xcode 工程。
- `docs/superpowers` 保留为历史记录，其中旧 `android/` 路径映射为 `apps/android/`。
- CI 分别构建 Android 和 iOS，执行核心、应用及 UI 测试；不执行签名、上传商店或发布。
