# 红果 TV 0.1.31 更新说明

这一版只做一件事：把播放取址的顺序反过来。覆盖安装即可，账号、收藏、观看进度与本机缓存记录都保留。

## 一、现象

0.1.30 装机反馈「无法播放」，日志形状是固定的：

```
取址第1轮 新注册身份 账号Cookie=带 → video_tab b/hl/lf 失败 EmptyContentException（HTTP 200，0 字节）
取址第1轮 → 当前取址写法没有结果 EmptyPlaybackResponseException → 换 /novel/player/multi_video_model/v1/
取址第1轮 → v5 取址失败 EmptyPlaybackResponseException
取址第2轮 新注册身份 账号Cookie=不带 → 同样的形状，再来一遍
```

`video_tab` 三条入口全空，接着 v5 那两条写法也空，整集播不出来。

## 二、本机对照（2026-12-02，同一台手机、同一网络、同一集号、新注册匿名身份）

| 请求 | 结果 |
| --- | --- |
| `GET video_tab`，三个域名 | 全部 `HTTP 200 + 0 字节` |
| 同一条 video_tab，换成 7.4.5.32 与站方现行 UA | 仍然全空 |
| 同一条 video_tab，带 / 不带注册下发的设备 Cookie | 仍然全空 |
| `POST …/player/v1`（我们的参数形态，v5 签名） | 每次 `code=0`，16043 字节，**五档，最高 1920×1080** |
| `POST …/preload/v1` @ reading.snssdk.com（站方 App 自己在用的写法） | 同样每次五档 |
| 先撞一条 video_tab、再走上面那条 POST | POST 仍然给五档——被拒的 video_tab 不污染这份身份 |
| 把 App 的整条取址链（`ContentRepository.streamLadder`，含换身份四轮）搬到本机跑 | **4 部剧各取第一集，4/4 成功，全部含 1080×1920** |

对照探针随本版收进仓库：`kotlin-tv/tools/probes/OrderProbe.kt`、`CookieProbe.kt`、`VersionGateProbe.kt`、`CurrentAppProbe.kt`、`AppPathProbe.kt`。

签名、Cookie、身份污染、上报参数形态都不是变量——同一条 POST 在同一次对照里每次都给五档，App 的取址代码搬到本机也是 4/4 成功。差别只在**顺序**：站方这几天把 `video_tab` 整段封锁，而它排在我们第一位，于是每次取址都要先付三条空请求、一整轮身份配额，才轮到那条本来每次都给结果的 POST。

装机上那两条 v5 当时也回空、本机同一时刻它们给五档，这一处差别**没有定位到**。站方对播放模型的放行按时间窗波动，上游 12-01/12-02 也在连续处理同一类空响应（PR #168 与 a42f9e7a）。

## 三、改了什么

- `resolveLadder` 先走 `v5Ladder`；它给不出结果才按健康度轮换 `video_tab` 三条入口，再是带账号的 `POST video_model`。`video_tab` 与带账号那条保留在后面——放行按时间窗波动，哪天 v5 不给结果时它们仍然是路。
- `v5Ladder` 自己带三条写法并按顺序当场切换：`player/v1` → `preload/v1`（挂在 `reading.snssdk.com`，正文里的 `dr_scene` 跟着换成 `preload`）→ `multi_video_model/v1/`。三条用同一份设备身份与同一份正文。
- 新增 `PlaybackNoModelException`：响应读得出结构、里面却没有这一集可用的模型。它不算「服务端拒绝了这个身份」，所以未登录时不会被说成「去登录」；空正文与业务码非 0 仍照旧。
- 备用读取也不给结果时，报的是第一条（v5）那个错误——那才是用户实际先撞的一条请求；备用那条自己给出业务码时照旧抛它。

回归测试改写 `PlaybackPathFallbackTest`：v5 成功时不多问任何一条 video_tab；`player/v1` 回空时当场换 `preload/v1` 并把「换到哪一条」写进日志；v5 三条写法都空时三条入口按顺序各试一次；匿名全被拒时仍报「需要登录」。排查与对照表见 `kotlin-tv/PLAYBACK_V5.md` 的 2026-12-02 一节。

## 四、验证到哪一步

core 测试 349 项全部通过；本机探针把 `player/v1` 与 `preload/v1` 各跑到五档含 1920×1080，App 的完整取址链在本机 4/4 取到清晰度；GitHub Actions 的测试、lint、构建全部通过后才发布本包。**真机画面还没装机验收**——这一版修的是「取不到清晰度」，取到之后能不能出画面仍需实测。

## 五、怎么验证

之前播不出来的剧应能出清晰度。仍失败就把设置页「诊断日志」复制出来：这一版里它会写明先问的是哪条写法、换到了哪一条、每条回了什么状态码和字节数。
