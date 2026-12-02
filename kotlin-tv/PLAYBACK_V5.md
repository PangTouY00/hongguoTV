# 播放协议 v5 修复与验证

## 本次原因

2026-11-16 当前旧播放接口返回 HTTP 200 空正文，全新注册匿名身份也未恢复。在同一新接口、同一匿名身份、同一集号和 gzip 请求格式下，仅切换签名的真实对照：旧签名正文 0 字节，v5 签名正文 24345 字节、业务码 0、包含 5 档模型。该结果证明本次样本存在签名协议兼容问题，不代表服务端所有空响应均由同一原因引起。

## 实现及来源

签名、协议常量、请求结构和合成测试向量参考 [N3urda/hongguoTV](https://github.com/N3urda/hongguoTV/tree/6672b55d5308ea1ec26d2fe0bc0b2401ef4aa0c3)，固定提交 `6672b55d5308ea1ec26d2fe0bc0b2401ef4aa0c3`，许可证 GPL-3.0-only，保留原有 drpys 来源声明。不引入参考仓库提及的第三方 VM、研究工具、原生 SDK 或远程签名服务。协议常量不是用户账户凭据，合成向量不含真实会话。

播放改用 `/novel/player/multi_video_model/player/v1`、gzip JSON，以及 Android `v04.10.03` Medusa/Helios/Khronos 签名。签名绑定实际压缩字节、最终请求票据与当前匿名身份；目录、搜索等仍使用原有签名，不受切换影响。

响应必须精确匹配请求集号，支持平铺或 `data.1004` 结构及字符串模型。沿用现有资源解析、编码过滤、密钥派生和媒体解密，不把 HTTP 200 或模型存在当成电视播放成功。单次只读取目标集，下一集仍由既有后台准备流程单独获取，不再依赖旧接口批量携带后续模型。

## 失败边界

本仓库接入的是签名与请求结构，取址轮次与身份更换策略沿用既有实现：每一轮先作废再重新注册一份匿名身份，最多四轮，带账号凭据时第一轮带账号 Cookie；v5 的两条写法都不给清晰度才接着试 `video_tab` GET 与旧 POST。旧传输保留为 `legacyStreamLadder`，只供离线回归与既有测试使用，正式播放不走它。取消、业务拒绝、格式异常与超大响应仍明确失败。

## 同一条接口的两种写法与当场切换（2026-11-17）

同一个 host、同一份 gzip 正文、同一套 v5 签名，path 有两种写法，服务端对它们的反应不一样：

| 写法 | 实测结果（三个域名各试一次，每次用新注册身份） |
|---|---|
| `/novel/player/multi_video_model/player/v1` | 一律 HTTP 200 + 0 字节 |
| `/novel/player/multi_video_model/v1/` | 一律 code=0，五档 `main_url` + `spade_a` |

对照脚本与完整数据在 `tmp/hongguo-net/`（`probe_matrix.py`、`v5.py`、`Python取址复现结论.md`）；上游 `N3urda/hongguoTV` 的 `PlayerSource.PHOENIX_URL` 保留的也是后一种写法。

因此 `ContentRepository.v5Ladder` 在第一条写法没有结果时当场换第二条再要一次：

- 换写法用的是**同一份设备身份、同一份正文、同一套签名**，只有 path 不同，一轮里各发一次请求；
- 触发条件是「这条写法没给出结果」：HTTP 200 空正文、404、5xx、连接失败；
- 业务码非 0（`110001` 那类账号侧拒绝）与响应结构不对**不触发**换写法——换写法不会改变结果，不为此多花一次请求；
- 两条都不给结果才接着试 `video_tab` GET 与旧 POST，顺序与原来一致。

代价要说清楚：当前写法真的挂了以后，每次取址会多花一次失败请求（实测一次约 0.3～1 秒）。诊断日志里会先出现「当前取址写法没有结果 … → 换 …」，紧接着「v5 取址成功（备用写法）」，这两行是预期行为，不是新的故障。

## 本仓库的实测（2026-11-17，同一台 Android 16 手机）

签名移植与上游随代码给出的合成向量逐字节一致：4 条 AES v5 carrier、32 条 `hashF13`、32 个连续时间戳的 `signPlayback` 全部对拍通过，`x-medusa` 长度稳定。真实网络：同一份新注册匿名身份、同一集号，v5 请求 1.1 秒回完整模型，五档 360p/480p/540p/720p/1080p 都带 `main_url` 与 `spade_a`；旧签名在同一条接口上仍是 0 字节。

**画面已真机验收。** 用户 2026-11-17 装本分支的调试包后可以正常播放，包括上面那三集只有 `bytevc1` 的。这条接口给的编码 `force_codec=h264`、`codec_type=0`、`use_os_player=true`、`need_mp4_align=true` 四种写法都不改变，而私有编码在这台设备上解得出来——此前「系统播放器解不出厂商私有编码」的判断不成立，具体走的是哪条解码路径没有查。取址与播放两条都通了。

## 2026-11-23：这条改作后备，首选换回 video_tab

同一条 v5 请求在 2026-11-17 回完整模型，到 2026-11-23 在同一台手机上对匿名请求回 `HTTP 200 + 0 字节`：同一份新注册身份、同一集号，`/novel/player/multi_video_model/player/v1` 与它的备用写法各试一次，全部空正文；`GET /reading/bookapi/video_tab/multi_video_model/v1/` 在 `api5-normal-sinfonlineb`、`api5-normal-hl`、`api5-normal-lf` 三条入口上各试一次，同样全部空正文。同一时刻用户已登录的 fork 版本能正常播放同一集。所以这条接口给不出结果的原因不在签名协议上，v5 的移植与对拍结论仍然成立，只是它不再能取到匿名身份下的清晰度。

照主仓库 `tsukiyo-zero/hongguoTV` 现行实现把取址顺序换了过来：首选 video_tab GET、三条入口按健康度轮换、停发 `x-medusa`/`x-helios`/`x-gorgon`（主仓库把它们称作伪造痕迹，与 `PlayerSigner` 真头同时出现时整条请求被拒；本机带这几个头的两种写法在三条入口上全部回空）。这条 v5 保留作后备，排在带账号的 `POST /novel/player/video_model/v1/` 之后。域名表与「回空冷却 30 秒」的语义移植自 `PlayRetryPlan`，在 `PlayRetry.kt`。

**这一段的「停发 medusa/helios」在同日被推翻，它本身就是取址全空的原因，见下一节。**

## 2026-11-23 同日更正：全空的原因是签名头族

同一台手机、同一份新注册身份、同一个域名、同一份参数，只换签名头族做四路对照：

| 签名头 | 结果 |
| --- | --- |
| `x-argus` + `x-ladon` + `x-gorgon` + `x-khronos`（当时线上形态） | HTTP 200，0 字节 |
| `x-khronos` + `x-helios` + `x-medusa` | HTTP 200，**22070 字节**，`code:0` 与完整 `video_model_data` |
| 不签名 | HTTP 200，0 字节 |
| v5 三头再额外补 `x-argus` / `x-ladon` | HTTP 200，22078 字节 |

决定因素是**有没有 `x-medusa` / `x-helios`**。多带旧头不会让请求被拒，所以「与真头同时出现必然被拒」这条说法在 video_tab 上不成立。

同日另外排除掉的变量（同一份新注册身份，注册返回 `new_user=true`）：

- v5 那条的两写法 × 三个域名（`api5-normal-sinfonlinea`、`api5-normal-sinfonlineb`、`reading.snssdk.com`）× 三个上报版本号（7.4.3.32、7.4.5.32、7.3.9.32）共 18 个组合，全部 `HTTP 200 + 0 字节`。**版本号不是变量。**
- 真机上带账号 Cookie 与不带账号 Cookie 的取址结果逐轮一致：`账号凭据=有` 那一轮同样三条入口全空。**账号不是变量。** 上一节里「同一时刻已登录的 fork 版本能正常播放」那次对照没有控制签名头族，结论不成立。

改法：`PlaybackDeviceSession.Profile.signer` 改用 v5 形态的签名器；`playbackRequest` 只保留 `x-khronos` / `x-helios` / `x-medusa`（POST 带正文时仍带 `x-ss-stub` 与 `Content-Type`，GET 不带）；video_tab 那条 GET 固定用 App 的 UA。改完在本机走完整的 `streamLadder` 取到 `1080P bytevc1` 与真实 `main_url`。

外部同期记录指向同一条结论：beilunyang/openhongguo#16、jackotom/hongguo-drama v7.7、aston314/hongguo-tv#76 三个互不相关的项目都写明 video_tab GET 要带 v5 签名族、正文摘要按空内容计算、不发 `x-ss-stub` 与旧 Argus/Ladon。

## 2026-11-23 第二次更正：Medusa 第 21 字段从 377 改成 312

上一节改完头族后，当天上午确实取到了 22070 字节完整模型；当天下午同一台手机、同一份代码再跑就全空了。当时据此写下「全空时签名也不是变量」（见 [PLAYBACK_DIAGNOSIS.md](PLAYBACK_DIAGNOSIS.md) A 节），**这条现在被推翻**：它成立的前提是我们当时发的 medusa 里第 21 字段是 377。把这一个字段换成 312，同一份身份、同一份参数立刻恢复取址。

来源是上游 [N3urda/hongguoTV 的 PR #107](https://github.com/N3urda/hongguoTV/pull/107)（2026-11-23 合并，随 0.16.14 发布）。它的排查方法值得照抄：先固定 URL、gzip 正文、匿名身份、时间戳与传输，只替换签名头，把失败范围收敛到 Medusa；再独立解包 Medusa、只替换指定字段重新封装，逐字段做 A/B——原生签名换成我们的 F13、F10、F15、F23、F24 都仍然成功，只有换成我们的 F21 时回空；反过来把我们的 F21 换成原生的那个值就恢复。官方 App 7.4.5.32 与独立 SDK 在这两个样本上给出的原始 protobuf 数值都是 624，即 zigzag 有符号值 **312**；当时两边的 Kotlin 写的都是 **377**。这个字段在 SDK 内部代表什么仍未查明，它不随设备或会话变化，所以按协议常量固定，不叫它版本号也不叫校验值。

改法：`V5Constants.field21 = 312`，`Signer.medusaV5` 用它（`Signer` 多一个带默认值的 `field21` 参数，只为了让对照探针能把同一个签名器按两个值各发一次，生产调用不传）。

验证分两步，顺序不能颠倒：

1. **离线逐字节对拍。** 上游随 PR 一起给出 `core/src/test/resources/signing-v5-playback-312.json`：合成身份、固定时钟与进程 nonce、完整的 `x-medusa` / `x-helios` / `x-khronos` / `x-ss-stub` / `Content-Type` 与最终 URL。我们的签名器在 312 下与它逐字节一致，在 377 下 `x-medusa` 不一致——这同时证明移植没有连带改动别的字段或封装，也证明这个字段确实进入签名。测试是 `SignerV5Test.matchesVerifiedPlaybackWireContractWithSyntheticIdentity`。
2. **联网 A/B（[`tools/probes/Field21Probe.kt`](tools/probes/Field21Probe.kt)）。** 同一份新注册身份、同一固定时间戳、同一固定随机量与进程 nonce，只有第 21 字段不同，三个上游 issue #102 样本各跑一遍：

| 第 21 字段 | 三个样本的结果 |
| --- | --- |
| 377（改前的线上写法） | 三条全部 `HTTP 200 + 0 字节` |
| 312 | 三条全部 `code=0`，22752 / 14833 / 21127 字节，**各 5 档 `main_url`，最高 1920×1080**（前两档为 `bytevc1`，中间那集给的是 `bytevc2`，响应带 `fallback_api`） |

同一轮里带与不带注册下发的设备 Cookie 结果一致，与上一节的结论相同。

两点保留：

- 第一轮跑这个对照时，312 那一路回的是 `code=100103`（参数无效）而不是模型，换一份新注册身份后同样的请求就给出五档。所以「同一份身份一旦被拒会一直回空」这条仍然成立，判读前要先换身份。
- 我们的两条 `POST /novel/player/multi_video_model/...` 写法在 312 下仍然全空（探针第 4、5、6 路）。上游成功的那条用的是 App 的完整公共参数与 `preload/v1`，本探针只照我们的参数形态构造，不构成对上游形态的复现。当前取址首选是 video_tab GET，它已经恢复，所以不动 POST 那条。

真机播放尚未验收：本机只验证到「取到五档与真实 `main_url`」。

## 2026-12-02：取址顺序反过来，v5 那条改成第一条

装机日志（0.1.30，2026-12-02 15:42，同一集反复播不出）的形状是固定的：

```
取址第1轮 新注册身份 账号Cookie=带 → video_tab b/hl/lf 失败 EmptyContentException（HTTP 200，0 字节）
取址第1轮 → 当前取址写法没有结果 EmptyPlaybackResponseException → 换 /novel/player/multi_video_model/v1/
取址第1轮 → v5 取址失败 EmptyPlaybackResponseException
取址第2轮 新注册身份 账号Cookie=不带 → 同样的形状，再来一遍
```

本机当天用只依赖标准库与 core 源码的探针逐项对照（同一台手机、同一网络、同一集号、新注册匿名身份）：

| 请求 | 结果 |
| --- | --- |
| `GET video_tab`，三个域名 | 全部 `HTTP 200 + 0 字节` |
| 同一条 video_tab，换成 7.4.5.32 与站方现行 UA | 仍然全空 |
| 同一条 video_tab，带 / 不带注册下发的设备 Cookie | 仍然全空 |
| `POST …/player/v1`（我们的参数形态，v5 签名） | 每次 `code=0`，16043 字节，**五档，最高 1920×1080** |
| `POST …/preload/v1` @ reading.snssdk.com（站方 App 自己在用的写法） | 同样每次五档 |
| 先撞一条 video_tab、再走上面那条 POST | POST 仍然给五档——被拒的 video_tab 不污染这份身份 |
| 把 App 的整条取址链（`ContentRepository.streamLadder`，含换身份四轮）搬到本机跑 | **4 部剧各取第一集，4/4 成功，全部含 1080×1920** |

探针随这次改动一起收进仓库：[`tools/probes/OrderProbe.kt`](tools/probes/OrderProbe.kt)（顺序实验）、[`tools/probes/CookieProbe.kt`](tools/probes/CookieProbe.kt)（只换 Cookie 的单变量对照）、[`tools/probes/VersionGateProbe.kt`](tools/probes/VersionGateProbe.kt) 与 [`tools/probes/CurrentAppProbe.kt`](tools/probes/CurrentAppProbe.kt)（上报形态对照）、[`tools/probes/AppPathProbe.kt`](tools/probes/AppPathProbe.kt)（把 App 的整条取址链搬到本机跑）。

判读：签名、Cookie、身份污染、参数形态都不是变量——同一条 POST 在同一次对照里每次都给五档，App 的取址代码搬到本机也是 4/4 成功。差别只在**顺序**：`video_tab` 排在我们第一位，站方这几天把它整段封锁，于是每次取址都要先付三条空请求、一整轮身份配额，才轮到那条本来每次都给结果的 POST。装机上那两条 v5 当时也回空、本机同一时刻它们给五档，这一处差别没有定位到（站方对播放模型的放行按时间窗波动，上游 12-01/12-02 也在连续处理同一类空响应：PR #168 与 a42f9e7a）。

改法（`fix-playback-address-order`）：

- `resolveLadder` 先走 `v5Ladder`，它给不出结果才按健康度轮换 `video_tab` 三条入口，再是带账号的 `POST video_model`。`video_tab` 与带账号那条保留在后面——放行按时间窗波动，哪天 v5 不给结果时它们仍然是路。
- `v5Ladder` 自己带三条写法并按顺序当场切换：`player/v1` → `preload/v1`（挂在 `reading.snssdk.com`，正文里的 `dr_scene` 跟着换成 `preload`）→ `multi_video_model/v1/`。三条用同一份设备身份与同一份正文。
- 新增 `PlaybackNoModelException`：响应读得出结构、里面却没有这一集可用的模型。它不算 `addressRefusal` 那种「服务端拒绝了这个身份」，所以未登录时不会被说成「去登录」；空正文与业务码非 0 仍然照旧。
- 备用读取也不给结果时，抛的是第一条（v5）那个错误——那才是用户实际先撞的一条请求；备用那条自己给出业务码时照旧抛它。

回归测试是 `PlaybackPathFallbackTest`：v5 成功时不多问任何一条 video_tab；`player/v1` 回空时当场换 `preload/v1` 并把「换到哪一条」写进日志；v5 三条写法都空时三条入口按顺序各试一次；匿名全被拒时仍报「需要登录」。

真机播放仍未验收：本机只验证到「取到五档与真实 `main_url`」。

## 2026-12-02（同日续）：站方按时间窗放行播放模型

0.1.31 装机日志（2026-12-02 18:13–18:14，第 153 集）里四条路径同时全空，形状与上一节一样，但这次连 v5 三条写法也是空的：

```
取址第1轮 → 当前取址写法没有结果 EmptyPlaybackResponseException → 换 preload/v1 → 换 multi_video_model/v1/ → v5 取址失败
取址第1轮 账号Cookie=带 → video_tab b/hl/lf 失败 EmptyContentException（HTTP 200，0 字节，带服务端 logid）
取址第1轮 账号Cookie=带 → POST video_model 失败 EmptyContentException
取址第2/3/4轮 新注册身份 → 同样的形状，四份新身份全空
```

每个请求都真实往返 100–900ms 并带回服务端 logid，所以不是握手失败、不是取消。本机在同一台手机上做单变量对照：

| 对照 | 探针 | 结果 |
| --- | --- | --- |
| 签名器比注册身份旧；进程启动时间取一小时前 | `ProcessAgeProbe` | 三组全部成功，各 5 档 |
| 同一条 HTTP 连接上先吃一次空响应，再发正常请求 | `ConnectionCarryProbe` | 基准也空、`evictAll()` 清池后仍空——不是连接池 |
| 设备时钟 | 日志里的 `本机epochSec=1796206407` | 换算 2026-12-02 18:13:27 CST，与服务端 logid 逐秒一致 |
| HTTP 客户端与加密实现 | 依赖比对 | 探针与 App 同为 okhttp 4.12.0；SM3 是 core 内的纯 Kotlin 实现，MD5/AES 是标准算法 |

决定性的是时间窗监测（`AddressWindowProbe`：同一台机器、同一份代码、每一轮换一份新注册身份、每 30 秒一轮）：

```
10:32:52 → 10:36:56   连续 9 轮全部放行，各 5 档清晰度
10:37:27 → 10:38:28   连续 3 轮全空（HTTP 200 + 0 字节）
```

窗口切换是突然的，而且空的时候响应反而更快（350–377ms，服务端不生成模型直接回空）。同一份代码在几分钟内从「连续 9 次成功」翻到「连续 3 次空」，中间客户端侧没有任何改动。

判读：装机上那段全空是正落在一个空窗里。用户说的「退出 App 重开之后才能播」，那笔时间只是让窗口过去了。上一节留的那句「站方对播放模型的放行按时间窗波动」到这里被直接测到了。此前记的「同一份身份被拒会一直回空、换新身份立刻放行」仍然成立，但它解释不了这件事——同一个窗里换多少份新注册身份都一样空。

改法（`fix-playback-address-window`）：只改自动恢复的时间尺度与说法，不动取址轮次——换身份那条规律是实测出来的，由 `StreamLadderIdentityRotationTest` 锁着。

- `RecoveryBudget` 的间隔从 1s/2.5s/5s 三次改成 1s/15s/60s/180s/300s 五次：第一次接住瞬时抖动，后面四次跨过分钟级的空窗。
- 界面把「已自动重试 3 次，仍无法播放」换成「暂时取不到这一集的清晰度 · 3 分钟后重试 4/5 · …」，让人知道等就行，不必退出重开。

三个探针收在 [`tools/probes/`](tools/probes/)：`ProcessAgeProbe.kt`、`ConnectionCarryProbe.kt`、`AddressWindowProbe.kt`。

真机侧仍未验收这次改动：需要装机看空窗里是否自动恢复成功。

## 2026-12-02（当晚再续）：翻回来的不是时间窗，是签名头族

上一节发完调试包后，用户退回 0.1.31（它的取址顺序是 video_tab 在前），几分钟后又播不了。0.1.32 调试包与 0.1.31 走的是同一条取址代码，所以两边形状一样（logcat `HongguoTV`，21:57 与 21:58，第 160 集）：

```
取址第1轮 新注册身份 → v5 三条写法（当前写法 / preload/v1 / v1/）全部 EmptyPlaybackResponseException
取址第1轮 账号Cookie=带 → video_tab b/hl/lf 失败 EmptyContentException（HTTP 200，0 字节，带服务端 logid）
取址第1轮 账号Cookie=带 → POST video_model 失败 同上
```

同一时刻同一进程里的其它接口全正常，这是把「网络/设备/账号/时钟」一次排除掉的对照：

```
21:58:26  Home recommendations elapsedMs=1223            ← 读到
21:58:32  Rank prefetch board=真人剧 ok=true items=100 pages=5/5
21:58:33  Rank prefetch board=综合/漫剧/AI 剧 ok=true items=100 pages=5/5
```

接着把时间窗监测跑满：`AddressWindowProbe` 对两集各 15 轮、每 60 秒一轮、每轮换一份新注册身份（22:05–22:20）：

```
7707534162911104062（第 160 集）：15 轮中 0 轮拿到清晰度，单轮 270–532ms
7707531256791108670（上午成功过的那一集）：15 轮中 0 轮拿到清晰度，单轮 284–587ms
```

两集同时全空，所以不是「这一集没资源」。空的时候单轮反而更快（270–590ms），与上一节一样：服务端不生成播放模型直接回空。

### 决定性的一步：把签名头族再当一次变量

上一节没有做这件事——它把「全空」当成了窗口，没有重跑四路对照。这次跑了（`PlaybackSignatureProbe`，同一份新注册身份、同一个域名 `api5-normal-sinfonlineb`、同一份参数，只有签名头不同）：

| 写法 | 签名头 | 结果 |
| --- | --- | --- |
| A 旧族 | `x-argus` `x-ladon` `x-khronos` `x-ss-req-ticket`（PlayerSigner 真算）+ `sdk-version` `x-xs-from-web`，App UA | **HTTP 200，23067 字节，code=0 完整模型** |
| B v5 族 | `x-khronos` `x-helios` `x-medusa` | HTTP 200，0 字节 |
| C 无签名 | — | HTTP 200，0 字节 |
| D v5 族 + `x-argus`/`x-ladon` | 两族混带 | HTTP 200，0 字节 |

同一时刻 `CurrentAppProbe` 把 v5 的三条写法也拆开跑了一遍：`preload/v1 @reading.snssdk.com`（上游形态、`device_level=4`、系统 UA）、同一条但 App UA、同一条但 `device_level=1`、`player/v1 @api5-normal-sinfonlinea`——四条全部 HTTP 200 + 0 字节。

对照 2026-11-23 那一次四路（B 回 22070 字节完整模型，A 与 C 回 0 字节），**两次结果正好相反**。同一天上午与晚上各一次：上午 v5 给结果、`GET video_tab` 整段封锁；晚上 `GET video_tab` 旧族给结果、v5 三条写法与两族混带全空。

判读：「站方按时间窗放行播放模型」这句话本身没错，但窗不是按请求路径开的，是**按签名头族**开的。把任何一族写成「永远先问」或「只带这一族」，都是把一次观察当成了固定规律——2026-11-23 那次「只带 v5」和 2026-12-02 上午那次「v5 排第一」各成立了一段时间，然后各自被当晚的对照推翻。

### 改法

两族都留在取址里，顺序不硬编码：

- `ContentRepository.SignatureFamily` 把两种请求形态显式分开；`playbackRequest(..., family)` 两条都发得出。旧族那条照 A 的形态逐字对齐（去掉 `x-gorgon` 与 medusa/helios，覆盖 PlayerSigner 真算的四条头，带 `sdk-version`/`x-xs-from-web`，UA 用 App UA）。
- `tabLadder` 先问上一次给结果的那一族，那一族把三条入口撞空后换另一族从最健康的入口再问一遍；两族用同一份域名快照，冷却不让第二条族跳过某条入口。
- 只有「回空」才换族。业务码非 0（110001、100103）是账号侧的拒绝，换一族同样被拒，未登录时不为此多付三条入口。
- `resolveLadder` 的 video_tab / v5 两条路同样按上一次给结果的那条排（`tabFirst`）。会话内第一次取址用实测默认（当晚：video_tab 旧族先），之后哪条给得出结果就先问哪条；不跨进程持久化——重启后多付一轮，换回的是不用猜。
- 日志写清每一条请求带的是哪一族：`video_tab b 失败 …（这条带的是旧族签名头）`、成功时 `取址成功：清晰度来自 video_tab（不带账号 Cookie，旧族签名头）`。

锁这套行为的测试：`PlaybackPathFallbackTest`（先问的族成功时不多花请求；撞空后换族；两族都空才问 v5，且下一次取址从 v5 开始）、`PlaybackRequestSignatureTest`（两族各自的头集合，以及换族后确实按另一族的形态发出去）。

真机侧仍未验收：需要装机看「这一刻 v5 空、旧族给结果」时是否一次就播出来。

## 下一次

「播不了」不止这一类。取址空正文、选不出可解码的档、业务码非 0、目录也空，是四类不同故障，分流与各自的路线写在 [PLAYBACK_DIAGNOSIS.md](PLAYBACK_DIAGNOSIS.md)。
