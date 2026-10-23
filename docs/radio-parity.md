# iOS 推荐策略对齐 Android

基准：Android 当前生产装配 `PlayerViewModel.radioEngine`（AI 优先），对应仓库 Android 基线 `5d15481`。本次修改 iOS，Android 仅新增跨端契约测试。

## 实现对应关系

| Android 逻辑 | Swift 对应 | 对齐行为 |
| --- | --- | --- |
| RadioPlaybackFeedback / RadioModels | RadioModels.swift | 30 秒或 25% 早跳过；120 秒或 ≥90 秒歌曲的 70% 有效完成；强信号权重 2，普通信号 1 |
| RadioHistoryStore | RadioHistory.swift | 电台短期历史与普通播放长期画像隔离；事件 30 天/400 条、轻负反馈 7 天、曝光 14 天/200 条；画像 60 位歌手/80 首歌曲，分数上限 999 |
| RadioSeedSelector | RadioRules.seeds | 最多 3 首不同歌手收藏；收藏顺序、正反馈、会话收藏、长期偏好加权，近期种子 35+5×顺位惩罚；尽可能保留一个网易云种子 |
| RadioRecommendationPlanner | RadioRules.plan | 近 5 次反馈与近 3 次强负反馈判定；平衡 4/2/1、扩圈 3/3/1、恢复 5/1/0；最近 15 首与 3 位歌手避让 |
| NeteaseHotSongsRepository | RadioHotPool | 最多 10 个热榜，每榜请求 50 首，最多 4 路并发；模型热榜候选上限 60 首，缓存 30 分钟 |
| AiRecommendationRepository | RadioAICandidates / RadioPrompts | 最多 2 个偏好歌手搜索词，每词取聚合结果前 8 首；与热榜并行准备；只选真实 candidateId，空池才直接提名；画像/反馈/候选提示词、分块回复解析、DeepSeek 关闭思考模式 |
| NeteaseSimiRepository | RadioSimilarCandidates | 最多 3 个网易种子并发查询；交错合并与种子归因；24 项缓存，正常结果 30 分钟、空结果 30 秒；酷我种子不冒充网易种子 |
| RadioCandidateScorer | RadioRules.score | 种子 40/30/20，多种子 +15，额外来源 +10，正向歌手 +12，负向歌手 −25，近期歌手 −20，长期口味裁剪后 ×2，完整元数据 +5 |
| RadioQueueComposer | RadioRules.compose | ID/歌名歌手去重；最近两位歌手错开；尽量前三首不放 surprise；种子覆盖差距不超过 25 分；常规最多 6 首，恢复最多 4 首 |
| RadioReplenishmentEngine | RadioService | 最多 3 轮，AI 最多 1 次，之后走相似源；首播候选上限 4、目标 1/1/0、最少 1 首；常规最少补 4 首，上限 6 首；音频解析延迟到播放时 |
| PlayerViewModel 电台状态 | RadioController + PlayerStore | 剩余 ≤3 首预取；低产出 15 秒重试；会话代次隔离；回包合并期间发生的跳过/收藏/不可播状态；停止后旧结果不能恢复电台；暂停不被补歌反向覆盖 |
| RadioSessionStore | RadioPersistence | 只缓存未播/未跳过/非不可播歌曲和推荐理由，6 小时有效；恢复后暂停，重新解析音源 |

探索桶位仍与 Android 一样属于模型目标和队列偏好，不额外增加硬配额。当前 Android 主流程没有启用 Last.fm，也没有第二次 LLM 搜索工具调用，iOS 不添加额外分支。

## 播放反馈与兼容

普通播放的收藏、跳过、有效完成和播放次数累计到长期画像，不加入电台短期避让集合。电台内的“不喜欢”可撤销，不会自动取消收藏。系统锁屏下一首与界面下一首走相同反馈入口；自然播完不会被误记为跳过。音源故障只记录不可播状态，不惩罚用户口味。

初版 iOS 的 `library-v1.json` 可继续读取。新增可选 `radio` 字段；旧永久屏蔽在首次迁移时转换为强负反馈，从迁移时间起按同样的短期窗口处理。收藏、最近收听和普通队列保留。

音源补齐 Android 的官方网易云 EAPI、Cunyu、Cenguigui 回退顺序，再尝试其他音乐来源。iOS 跨源音频匹配继续要求同名且歌手匹配，避免把不相关版本播放给用户；这比 Android 的模糊音源匹配更保守。该区别影响可播放率，不改变上述推荐评分和队列策略。

## 验证

共享的 `radio-parity.json` 含 12 个反馈边界、15 个排序/队列场景、7 个历史/画像场景。Kotlin `RadioParityContractTest` 与 Swift `RadioParityTests` 读取同一文件；`expected` 来自运行 Android 原实现，覆盖过滤后种子顺序、跨源身份、双人歌手、长期画像、近期惩罚、探索档位和排队顺序。

另外用注入的音乐服务和推荐服务测试真实候选 ID 校验、热榜/相似源缓存、并发上限、AI 请求结构、AI 次数限制、取消、停止时的迟到响应、补歌期间的反馈合并、15 秒重试、6 小时缓存、旧库迁移和第三方音源时长过滤。测试不需要用户 API Key。

```bash
make core-test android-test ios-check
RUN_LIVE_MUSIC_TESTS=1 swift test --package-path packages/PlayerCore --filter LiveServiceTests
```

这里验证的是相同输入下的规则行为。实时曲库、版权可用性和模型随机输出不由客户端控制，两端不会承诺逐首一致。完整 Xcode 测试和真机音频验收仍依赖可用的本机开发环境，不能由纯 Swift 单元测试替代。
