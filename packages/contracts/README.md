# Shared contracts

这里保存跨平台的数据语义，不包含平台运行时依赖。

- `track.schema.json`：规范化后的歌曲结构，ID 为 `source:sourceId`；时长单位为毫秒。
- `fixtures/track-identity.json`：旧 ID 的兼容输入和规范化预期。
- `fixtures/playback-quality.json`：试听与异常时长过滤的边界。
- `fixtures/radio-parity.json`：34 个 Android 参考用例，覆盖反馈阈值、历史/画像、种子、探索状态、候选分数和最终队列。

Android `SharedContractTest` 通过 Gradle test resources 读取这些原文件；Swift `CoreTests` 从仓库相对路径读取同一批文件，没有复制样例。契约发生变化时同时运行 `make android-test core-test`。

收藏状态独立存储；临时播放 URL 不属于歌曲身份。iOS 持久化时清除 `audioUrl`，恢复播放时重新请求。

推荐样例的 `expected` 由真实 Kotlin 实现生成，正常测试只读。只有明确改变 Android 基准策略时才重新生成：

```bash
RADIO_PARITY_UPDATE="$PWD/packages/contracts/fixtures/radio-parity.json" \
  ./scripts/android.sh testDebugUnitTest --tests com.twocents.player.data.RadioParityContractTest --rerun-tasks
make core-test android-test
```

不要通过重生成预期来掩盖 Swift 行为偏差。额外的 Swift 测试验证 400/200 条历史上限、60/80 项画像上限、缓存、取消与网络竞态。
