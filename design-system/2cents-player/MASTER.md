# 2Cents Player · Listening Room Design System

This file is the product-facing source of truth for the redesigned Android UI. Page-specific exceptions belong in `pages/<page-name>.md`; otherwise these rules apply everywhere.

## Product character

2Cents should feel like entering a private listening room: dark, quiet, tactile and editorial. Album art is the only high-entropy visual. Controls remain familiar, while mint and lilac light indicate action and context.

The visual reference is the free **Cloud Player** Figma Community kit by Nik Sorochinskii. We borrow its restrained dark stage, generous negative space and focused playback hierarchy—not its exact screens, content or assets.

## Semantic color tokens

| Token | Hex | Compose name | Use |
|---|---:|---|---|
| Canvas | `#0B0912` | `MidnightBackground` | App background |
| Canvas raised | `#14101F` | `DeepOceanBackground` | Ambient gradient and page transitions |
| Surface | `#181522` | `SurfacePrimary` | Standard cards and bars |
| Surface interactive | `#242034` | `SurfaceSecondary` | Search, rows and secondary controls |
| Surface focal | `#302A44` | `SurfaceElevated` | Player and feature cards |
| Action | `#70E5B5` | `AccentMint` | Primary action, selected state, progress |
| Context | `#B7A3FF` | `AccentSky` | Discovery and recommendation context |
| Warm signal | `#F3C96B` | `AccentGold` | Charts and warnings |
| Emotional signal | `#FF8A7A` | `AccentCoral` | Favorites and ambient warmth |
| Text primary | `#F8F5FF` | `TextPrimary` | Titles and key values |
| Text secondary | `#D0C9DD` | `TextSecondary` | Body copy |
| Text tertiary | `#A9A1B8` | `TextTertiary` | Metadata |
| Text disabled | `#928AA3` | `TextMuted` | Disabled labels only |

Normal text must meet 4.5:1 contrast. Do not reduce tertiary or disabled text opacity on solid surfaces unless the resulting contrast is checked.

## Typography

- Display: platform serif, 32–40sp, semi-bold. Use only for the home question, section statements and the current track.
- Interface: platform sans-serif, 14–22sp, medium or semi-bold.
- Body: platform sans-serif, 14–16sp, regular.
- Micro label: 11–12sp, medium, 0.6–1.1sp tracking.
- Chinese UI copy is primary. English is reserved for the `2CENTS` wordmark and external provider names.
- Limit titles to two lines and metadata to one line with ellipsis.

## Layout tokens

- Base grid: 4dp.
- Inline gap: 8–12dp.
- Card gap: 12–16dp.
- Section gap: 24dp.
- Screen gutter: 20–22dp compact; content max width 720dp expanded.
- Touch target: 48dp minimum.
- Radii: 14dp small, 18–20dp controls, 24dp cards, 32–34dp focal surfaces.
- Persistent navigation: 72dp minimum plus system navigation inset.
- Mini player: lives immediately above the navigation bar; content reserves both layers.

## Elevation and material

- Prefer tonal separation and a 1dp white border at 7–11% opacity.
- Use shadow only for persistent or focal layers: 14–18dp for the mini player and navigation, up to 32dp for album art.
- Glass is never fully transparent; primary copy always sits on a stable dark surface.
- Gradients may use at most three semantic colors and must not reduce text contrast.

## Navigation model

Primary destinations are `首页 / 发现 / 搜索 / 音乐库`. The current song is global state, not a destination: it remains reachable through the persistent mini player.

Secondary destinations are `正在播放 / 歌词 / 榜单详情 / 设置`. They open above the primary shell and use the system back action predictably.

Canonical task paths:

1. Find: Home search or Search tab → results → select a song → mini player appears.
2. Control: mini player → Now Playing → seek / previous / pause / next.
3. Understand: Now Playing → Lyrics → tap a lyric line to seek.
4. Keep: any track row or Now Playing → favorite → Library.
5. Explore: Home radio or Discover → generated station/chart → persistent queue.

## Component behavior

- Search entry looks tappable but is not a fake editable field; it opens the dedicated search page.
- Track rows use the entire row for play. Favorite remains an explicit independent action.
- Selecting a song may start playback; replacing the whole queue must be disclosed in supporting copy until queue actions are separated at the domain layer.
- Primary play uses a filled mint circle. Previous and next remain quiet icon buttons.
- Progress sliders update visually while dragging and commit seek on release.
- Favorite controls expose selected state and a spoken label.
- Loading, empty, degraded and retry states each have distinct copy and cannot rely on color alone.

## Motion

- Screen reveal: 220–360ms, emphasized ease-out.
- Dismissal: 180–300ms, ease-in.
- Animate only the focal transition and direct control feedback.
- When system animators are disabled, remove page transitions and any infinite movement.

## Responsive behavior

- Compact `<600dp`: bottom navigation, full-screen Now Playing, single content column.
- Medium `600–839dp`: centered 720dp content; avoid stretched cards.
- Expanded `≥840dp` target architecture: navigation rail and a persistent Now Playing side panel.
- No fixed content height for copy-bearing cards; use a minimum height and allow text growth.

## Accessibility checklist

- Every interactive element has a 48dp target and role or content description.
- Headings expose heading semantics.
- Selected navigation items expose selected tab semantics.
- Progress announces current and total time.
- Status and error changes use a polite live region where the existing feature surface supports it.
- Verify at font scales 1.0, 1.3 and 2.0; verify 320dp width and TalkBack traversal.

## Do not use

- Emoji as interface icons.
- More than one dominant call to action in a card.
- Decorative album-art animation when reduced motion is enabled.
- Nested full-page scroll containers.
- A cold-start empty player as the home screen.
- Separate booleans as the long-term navigation model.
