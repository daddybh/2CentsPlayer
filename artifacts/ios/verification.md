# iOS / monorepo 验证记录

日期：2026-10-23

| 检查 | 结果 |
| --- | --- |
| Android `testDebugUnitTest` | 119 项测试通过，含 2 项共享契约测试 |
| Android `assembleDebug` | 通过，APK 位于 `apps/android/app/build/outputs/apk/debug/` |
| Swift Package | 15 项离线测试通过 |
| 可选真实服务集成测试 | 1 项通过：双源搜索、榜单、歌词、网易云/酷我解析链、音频 URL HEAD 请求 |
| iOS 17 真机 / 模拟器 SDK 编译检查 | App 与应用/UI 测试源码通过 |
| XcodeGen 工程再生成 | 连续生成结果一致 |
| 原生模拟器启动 | 直接用 Swift 编译器链接的调试 App 在 iOS 26.2 / iPhone 17 Pro 成功启动 |
| 标准 `xcodebuild` 打包、应用单元测试、UI 自动化 | 未完成：本机 Xcode 插件与系统组件不匹配，在构建前失败 |
| 真机后台音频 / 锁屏 / AirPlay / 中断 | 已实现，未做真机验收 |

首页截图：[listening-room-iphone17pro.png](listening-room-iphone17pro.png)。截图来自 Debug 离线 UI 测试模式，首页不展示虚构推荐内容；正常启动使用真实服务。

Android 迁移逐文件对比：除 `app/build.gradle.kts` 新增共享测试资源目录外，原有已跟踪文件内容未改变。

以上为首次适配时的记录。后续已完成 Android 推荐主流程对齐并补上额外音源回退，新的验证结果见 [推荐对齐验证记录](radio-parity-verification.md)。
