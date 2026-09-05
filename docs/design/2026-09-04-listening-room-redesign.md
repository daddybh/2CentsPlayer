# 2Cents Player · Listening Room 重设计

日期：2026-09-04
状态：第一阶段已落地（首页壳、常驻迷你播放器、独立 Now Playing、视觉令牌）

## 1. 目标

这次不是给旧播放器换皮，而是把产品从“所有功能堆在一张播放页”改造成一条稳定的听歌旅程：

> 找到音乐 → 开始播放 → 随时控制 → 理解当前推荐 → 收藏沉淀 → 继续探索

核心成功标准：

- 冷启动即使没有歌曲，也有明确的下一步，不显示一个空播放器。
- 用户离开搜索、榜单或收藏后，播放控制仍然可达。
- “正在播放”只承载当前歌曲和强相关动作，不再混放排行榜、设置和长队列。
- 搜索、发现、音乐库各自成为稳定的一级目的地。
- AI 电台用“探索电台”表达用户价值，技术配置退居设置。

## 2. Figma 参考与取舍

| 参考 | 采用 | 不采用 |
|---|---|---|
| [Musium – Music App UI](https://www.figma.com/community/file/1143115506742537849) | Home / Explore / Library 信息架构、继续收听与内容分区 | 登录、订阅等当前产品没有的链路 |
| [Music Player UI KIT](https://www.figma.com/community/file/896690537117411701/music-player-ui-kit) | 常驻 mini-player、完整 Now Playing、暗色组件状态 | 过小的次级文字和图标 |
| [Smart Animate – Music App Exploration](https://www.figma.com/community/file/1090219373382843405) | mini-player 展开为全屏播放器、下滑/返回折叠的持续播放心智 | 依赖手势才能发现的唯一入口 |
| [Music Mobile App UI](https://www.figma.com/community/file/1180142936953078905/music-mobile-app-ui) | 紫黑背景、封面驱动氛围、发现页内容密度 | 仅靠渐变表达状态 |
| [Cloud Player](https://www.figma.com/community/file/1046766791669628034/Music-player-(community)) | 克制的暗色舞台、留白、聚焦播放控制 | 原稿的具体布局、素材和文案 |

采用“组合借鉴”而不是复制单个社区稿。实现时只使用项目自身组件和 Material Icons，不带入参考稿素材。若未来直接复用社区文件中的组件或图像，发布前要再次核对该文件当时的许可并保留署名。

## 3. 信息架构

### 一级导航

1. **首页**：搜索入口、探索电台、榜单捷径、喜欢的音乐、接下来播放。
2. **发现**：榜单目录、分类与榜单详情。
3. **搜索**：聚合网易云与酷我结果。
4. **音乐库**：收藏歌曲，后续可扩展歌单、最近播放和下载。

### 全局持续层

- 只要存在当前歌曲，mini-player 始终位于一级导航之上。
- mini-player 提供当前歌曲、进度、播放/暂停、下一首。
- 点按 mini-player 进入 Now Playing；播放状态不随页面切换重建。

### 二级页面

- Now Playing
- 歌词
- 榜单详情
- 推荐设置

二级页面统一支持系统返回。手势只能作为快捷方式，不能是唯一关闭方式。

## 4. 核心交互链路

### 首次使用

`首页空状态 → 搜索 → 搜索结果 → 点歌播放 → mini-player 出现 → 收藏 → 探索电台可用`

首页主卡在没有收藏时明确说明“收藏是推荐线索”，点击后进入搜索，避免先弹出错误或设置。

### 日常播放

`首页 / 榜单 / 音乐库 → 点歌 → mini-player → Now Playing → 进度 / 上一首 / 暂停 / 下一首`

拖动进度时只更新本地预览，松手后再提交 seek，避免连续播放命令洪泛。

### 探索电台

`首页探索卡 → 生成队列 → 自动开始 → Now Playing 展示推荐依据 → 减少类似 / 收藏 → 后续推荐调整`

加载、降级、重试、正在播放和停止必须有文本状态，不只依赖颜色。

### 歌词

`Now Playing → 查看歌词 → 自动跟随当前行 → 点按歌词 seek → 返回 Now Playing`

## 5. UI 语言

命名为 **Listening Room**：像进入一间只属于自己的暗色听音室。

- 背景：近黑紫 `#0B0912`，避免纯黑造成层级丢失。
- 主动作：薄荷绿 `#70E5B5`，只用于播放、选中和进度。
- 上下文：淡紫 `#B7A3FF`，用于发现与推荐依据。
- 情绪信号：珊瑚色 `#FF8A7A`，用于收藏与暖色氛围。
- 标题：编辑感衬线；操作和正文：系统无衬线。
- 卡片依靠色调、细边框和少量阴影建立层级，玻璃效果不牺牲对比度。
- 专辑封面是页面内唯一允许高饱和、高细节的区域。

完整令牌与组件规范见 `design-system/2cents-player/MASTER.md`。

## 6. 目标应用架构

当前播放业务可继续复用，但状态和职责应逐步拆开：

```text
app/
  MainActivity
  AppContainer                 # 依赖装配
  AppNavHost                   # 唯一导航栈

core/model/
  Track
  TrackId
  QueueItem
  PlaybackSnapshot
  StreamLease

core/designsystem/
  PlayerTheme
  PlayerColors
  PlayerType
  PlayerSpacing
  PlayerShapes
  PlayerMotion
  Artwork / TrackRow / MiniPlayer / TransportControls

core/playback/
  PlaybackController           # UI 面向的稳定接口
  Media3PlaybackConnection     # Application 级连接
  PlayerCoordinator            # 队列与错误恢复唯一协调者
  StreamResolver               # 多音源 URL 解析

domain/
  SearchTracks
  ToggleFavorite
  ResolveStream
  StartRadio
  ReplenishRadio

data/
  local/                       # DataStore / 加密设置
  netease/
  kuwo/
  lastfm/

feature/
  home/
  discover/
  search/
  library/
  nowplaying/
  lyrics/
  settings/
```

### 状态边界

`PlaybackService / PlayerCoordinator` 是播放队列、当前歌曲和播放状态的唯一真相。UI 只订阅不可变快照：

```kotlin
data class PlaybackSnapshot(
    val current: QueueItem?,
    val queue: List<QueueItem>,
    val currentIndex: Int,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val durationMs: Long,
    val error: PlaybackError?,
)
```

播放位置应作为独立高频流，只让进度组件重组。低频元数据、收藏和导航不应每 500ms 随位置一起刷新。

每个 feature 使用：

```text
UiState (可恢复、不可变) ← reducer ← UiAction
                                   ↘ UiEffect (导航 / Snackbar)
```

导航 effect 使用 buffered `Channel`；不要继续用多个可重放 Boolean 表示页面栈。

### 模型拆分

- `Track`：稳定目录信息。
- `FavoriteIds`：用户关系，不再复制到每个 Track 实例。
- `QueueItem`：歌曲 + 来源上下文 + 推荐理由。
- `StreamLease`：可过期的 URI、header、provider、expiresAt。

这样收藏变化不再扫描重写搜索、榜单、队列和电台中的所有 Track 副本。

## 7. 迁移顺序

### Phase 1 · 已完成

- 新首页与明确的内容入口。
- 常驻 mini-player。
- 独立 Now Playing。
- 统一暗色 Listening Room 令牌。
- 进度拖动完成后再 seek。
- 设计与目标架构文档。

### Phase 2 · 导航与组件

- 引入 Navigation Compose，迁移搜索、榜单、音乐库、歌词与设置。
- 把通用 Artwork、TrackRow、MiniPlayer、TransportControls 移到 design system 包。
- 为 compact / medium / expanded 建立 Adaptive Scaffold。

### Phase 3 · 播放单一真相

- 将 MediaController 连接从 Composable 移到 Application scope。
- 使用串行 command actor，保证 SetQueue → Play → Seek 的顺序。
- 队列预取使用 Media3 差量更新，避免每次解析完成都重建时间线。
- 把电台续队与切源恢复移动到 service/coordinator scope。

### Phase 4 · 数据与安全

- SharedPreferences 迁移到 DataStore。
- Access Key 使用 Android Keystore，并排除备份。
- 共享 OkHttpClient 与统一错误模型。
- 收敛 cleartext 与外部 MediaController 权限。

## 8. 验收矩阵

- 320×568、360×800、600×960、840×900，竖屏与横屏。
- font scale 1.0 / 1.3 / 2.0。
- TalkBack 顺序、选中态、进度描述、加载/错误播报。
- 冷启动空状态、搜索失败、音源解析中、播放错误、空收藏、空队列。
- Activity 重建、退到后台、锁屏控制、耳机拔出、断网恢复。
- 30 分钟电台连续播放，不因补队重建时间线或跳回开头。
