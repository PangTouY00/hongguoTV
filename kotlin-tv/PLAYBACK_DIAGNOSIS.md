# 播放不可用时的固定排查顺序

这份文档是给下一次用的。2026-11-17 这一轮「所有集都播不了」最后修好的原因是签名协议落后（见 [PLAYBACK_V5.md](PLAYBACK_V5.md)），但「播不了」本身不是一个原因，而是四类不同故障共用的表象。所以固定的不是「换签名」这个动作，而是**先分流、再按分流走对应路线**这套顺序。

## 第 0 步：先分流，别急着改代码

三个问题按顺序问，答案决定走哪条分支。三个答案都能从这台手机上直接取到，不需要用户抓包。

| 问什么 | 怎么取 | 结论 |
| --- | --- | --- |
| 目录、剧集列表、搜索还正常吗 | 界面上直接看，或 logcat `Home recommendations` / `Home detail` | 正常 → 签名对目录接口仍然有效，问题只在取址，走 A 或 B |
| 取址请求回了什么 | 设置页「诊断日志」复制出来，或 logcat `Playback address attempt`：HTTP 状态、响应字节数、业务码、网关 logid | 决定走 A / B / C |
| 拿到地址之后播放器报什么 | 播放失败面板「查看原因」，或 logcat 里的完整原因链与 `Decoder capabilities` | 有地址但失败 → 走 B，与签名无关 |

界面上「暂时取不到这一集的清晰度，已自动重试 5 次」「这一集的 xP、xP 这几档这台设备都解不了」「播放需要登录红果账号」这三句长得很像，必须先落到日志里的数字再动手。

## A. 取址回 HTTP 200 + 0 字节：签名形态不对，或这份身份这一刻不被放行

2026-11 这一轮全是这一类。特征是：目录、剧集列表、搜索全都正常，只有播放模型被静默丢弃。两条已经实测确认的事实要一起记住：

- **签名头族不对时必然回空——但「哪一族是对的」会翻。** 2026-11-23 的四路里旧 Argus/Ladon/Gorgon 一族与不签名一律 0 字节、v5 三头给完整模型；2026-12-02 晚同一形态再跑一次，结果正好相反（旧族给 23067 字节完整模型，v5 三头、不签名、两族混带全 0 字节）。所以这一条只能当「同一时刻只有一族被放行」读，不能当「某族永远不行」读。
- **带了 v5 三头也不保证给数据。** 同一台手机、同一集号、同一份探针代码，2026-11-23 上午四路里 B 回 22070 字节完整模型，同一天下午再跑四路全空。同一份注册身份一旦被拒会一直回空，换一份新身份或过一段时间才可能放行。
- **当天下午那句「全空时签名也不是变量」已经被推翻，它成立的前提是签名里第 21 字段是 377。** 22:39 用 [`tools/probes/SignatureAcceptProbe.kt`](tools/probes/SignatureAcceptProbe.kt) 在同一份身份上跑「原样发出 / 把 `x-medusa` 改坏最后一位 / 整个去掉 `x-medusa`」三路，响应头逐条一致（`HTTP 200`、`content-length: 0`，带 `x-dsa-origin-status: 200` 与 `server-timing: origin;dur=47~88`），据此当时判断签名不是变量。当晚把 medusa 的第 21 字段从 377 换成 312（上游 N3urda/hongguoTV 的 PR #107，它的逐字段 A/B 与我们的对拍记在 [PLAYBACK_V5.md](PLAYBACK_V5.md) 的「第二次更正」），同一份身份、同一份参数、同一域名立刻从 `0 字节` 变成 `code=0` 与五档 1920×1080 模型。结论要改成：**换头族不是变量，换头里的具体字段是变量**——签名对照要按字段做，不能只按头族做。

- **2026-12-02 晚：这次翻的是头族，不是路径。** 用户退回旧版本后仍然播不了，两集各 15 轮、每 60 秒一轮、每轮换一份新注册身份，30 轮全空；同一时刻同一进程里榜单与首页推荐全部正常（`ok=true items=100 pages=5/5`）。重跑第 1 步的四路对照才看到变量：**旧族给 code=0 与完整模型，v5 三头、不签名、v5 三头再补旧族头全部 0 字节**；同一时刻 `CurrentAppProbe` 把 v5 的三条 path 写法拆开跑，也全 0 字节。对照与判读记在 [PLAYBACK_V5.md](PLAYBACK_V5.md) 的「2026-12-02（当晚再续）」一节。App 侧的处置不是再猜一族，而是两族都留作取址路径、先问上一次实际给结果的那一条（`ContentRepository.SignatureFamily` / `tabLadder` / `resolveLadder`），并且只在「回空」时换族——业务码非 0 是账号侧的拒绝，换族不会变。

所以这一类的顺序是：**先固定签名形态（第 1 步），再换身份、换时段复测**，不要拿一次全空直接判定「签名错了」；反过来，也不要拿一次「某族给结果」把它写成客户端里唯一的形态——同一天的上午与晚上可以给出相反的答案。

固定做法，按顺序：

1. **先做「只换签名头族」的四路对照。** 同一份新注册身份、同一个域名、同一份参数，只有签名头不同：A 当前线上正在发的那一组、B 只带 `x-khronos`/`x-helios`/`x-medusa`、C 不签名、D 在 v5 三头上再额外补 `x-argus`/`x-ladon`。工具在 [`tools/probes/PlaybackSignatureProbe.kt`](tools/probes/PlaybackSignatureProbe.kt)，本机不用 Gradle 就能跑，用法写在文件头上。判读：只有 B 给数据 → 变量就是签名头族，照 B 的形态改请求；四路全空 → 先换一份新注册身份、隔十分钟再跑一遍，两轮都全空才转向别的分支（这一类同时受身份与时段影响，见本节开头第二条）；D 也给数据 → 多带旧头不会被拒，别把「少发一个头」当修复方向。2026-11-23 这一轮的结果是 A 与 C 回 0 字节、B 回 22070 字节完整模型、D 回 22078 字节，改的就是 B 那一组（见 [PLAYBACK_V5.md](PLAYBACK_V5.md) 的「同日更正」一节）。

   四路都带 v5 三头却仍然全空时，别再换头族，改跑 [`tools/probes/Field21Probe.kt`](tools/probes/Field21Probe.kt)：它先离线把我们的签名与上游随 PR #107 给出的固定向量逐字节对拍（312 必须逐字节一致、377 必须不一致，证明移植没错），再在同一份身份、同一固定时间戳与随机量下只换 medusa 的第 21 字段做 A/B。2026-11-23 晚这一轮就是这样收口的：377 三个样本全部 `HTTP 200 + 0 字节`，312 三个样本全部 `code=0`、五档 `main_url` 含 1920×1080。判读前注意同一份身份被拒时它可能先回 `100103` 而不是模型，换一份新身份再判。

   这一轮实测过、下次不必重测的变量：**域名**（`api5-normal-sinfonlinea`、`api5-normal-sinfonlineb`、`reading.snssdk.com` 三条一样）、**上报版本号**（7.4.3.32 / 7.4.5.32 / 7.3.9.32 三档一样）。**账号身份不是能一次性写死的变量**：2026-11-23 上午带账号与不带账号一样全空，同一天下午匿名四路全空、完整 `streamLadder` 报「播放需要登录红果账号」，而同一时刻装了改后包的用户能正常播放（App 走的是带账号 Cookie 那一轮）。两轮都要试，并把各自的结果连时刻一起记下来。

   同一份对照在不同时刻会给出不同结果，所以**一次全空不能当结论**：换一份新注册身份、隔十分钟再跑一遍，两轮都全空才转向别的分支。上游在 11 月反复开关不同请求形态（`tsukiyo-zero/hongguoTV` 的 PR #113 / #116 / #125 在 11-20 到 11-22 之间三次反向切换），写死单一路径或单一形态的客户端每次都要发版。
2. **同一条接口有两种 path 写法，先分清用的是哪一种。** `POST /novel/player/multi_video_model/player/v1` 与 `POST /novel/player/multi_video_model/v1/`（不带 `player` 那一段、结尾带斜杠）共用同一份 gzip 正文与同一套 v5 签名，服务端对它们的反应不同：2026-11-17 的对照里前者在三个域名上一律 HTTP 200 + 0 字节，后者一律回 code=0 与五档模型。App 里当前写法没有结果时会当场换另一条（`ContentRepository.v5Ladder`，测试见 [PlaybackPathFallbackTest.kt](core/src/test/kotlin/com/hongguotv/core/PlaybackPathFallbackTest.kt)），所以诊断日志里出现「当前取址写法没有结果 → 换 …」紧接着取到，是预期行为。反过来，做签名对照时必须固定在同一条写法上，别把两条写法的差异读成签名的差异。
3. **查上游有没有已经修好的版本。** 这条链上有两个活跃仓库，签名代码与本仓库同源（同一份 drpys `22261ad` 的移植），所以它们的 diff 能直接落进来：
   - `N3urda/hongguoTV`（GPL-3.0-only，签名协议的原始出处，v5 出自它的 `18c37c2`）
   - `tsukiyo-zero/hongguoTV`（本仓库的 fork 源，v5 出自它的 `d3389947` / PR #109）

   先看提交标题里有没有 signing / protocol / playback 字样，再看它新增的 `SIGNING_*.md` 一类文档：

   ```sh
   curl -s "https://api.github.com/repos/N3urda/hongguoTV/commits?per_page=40" \
     | python3 -c "import sys,json;[print(d['sha'][:7],d['commit']['author']['date'][:16],d['commit']['message'].split(chr(10))[0]) for d in json.load(sys.stdin)]"
   ```

   协议常量、分支要求、license 号都写在那份文档里，照抄即可。**别自己猜新常量。**
4. **移植完先对拍，再联网。** 上游随代码一起给出合成向量（`core/src/test/resources/signing-v5-carrier.json`、`signing-v5-f13.json`），先跑 [SignerV5Test.kt](core/src/test/kotlin/com/hongguotv/core/SignerV5Test.kt) 与 [MobilePlaybackTest.kt](core/src/test/kotlin/com/hongguotv/core/MobilePlaybackTest.kt)。逐字节对得上才说明移植没错；对不上先修移植，不要开始试网络。
5. **上游也没有时，去找 oracle，不要硬猜。** 官方 App 能播说明协议本身可用，缺的是观察手段。可用的观察手段按成本排：
   - 这台手机上读红果 `base.apk` 的 dex 字符串（`pm path com.phoenix.read` 取路径，python 解可打印字符串），能拿到接口 path、参数名、版本号；
   - 读 logcat 里红果自己打的 tag；
   - 官方 SDK 的摘要可以用 VM 类研究工具观察（v5 就是这么找到的：`it00021hot/hongguo-desktop` 的 VM 工具当 oracle，把 VM 里的分支归约成普通旋转/加法/XOR/查表写回 `Signer.hashF13`，那份实现是 PolyForm 许可，不复制进仓库）。

   这台手机上不用 Gradle 也能跑真实取址：探针放 `$DSH_WORKSPACE/.toolchain/probe/<Name>.kt`，用 `scripts/run-any-probe.sh <Name>` 编译并运行，`REPO=` 指向要测的仓库。

## B. 取到模型，但没有能解码的档

特征是：`video_list` 有内容、`main_url` 与 `spade_a` 都在，播放器仍然失败。这时签名是对的，别再动签名。

- 先看诊断日志里那几档的编码与尺寸。厂商私有编码（`bytevc1` / `bytevc2`）与 `h264` / `h265` 要分开看。
- 本仓库对全档私有编码的集额外发一条 `codec_type=0&force_codec=h264` 兼容请求（PR #38 起）。注意它的 `key_seed` 必须换成兼容响应那一份，旧 seed 解新 `main_url` 只会得到解不开的东西。
- **这一问只问一次**（2026-11-18 起）。同一天五集连播的日志里，这条兼容请求对每一集都回 HTTP 200 + 0 字节，一次 0.9～1.8 秒，五次全失败，而最终播通的恰恰是 v5 给的那份 1080P `bytevc1`——首页试播四次取址里它占 32%～47%，正式播放那一次占取址总耗时的 68%。所以现在两种情况下不再重复问：这一集给的私有编码里有一种在这台设备上真渲染出过首帧（记在 `native-decoder-lessons-v1` 的 `playable` 里，跨重启保留），或者这条兼容请求刚刚失败过（10 分钟冷却）。日志相应地写「本机已实测这种编码能播，不再要兼容档」或「兼容请求刚失败过，这一轮不再问」，不会静默少一次请求。判断依据仍然全是实测到的事实，不查设备能力表。
- 选流本身不预判设备能不能解，失败沿清晰度阶梯往下退，真失败过的按「编码+尺寸」记入设备能力记录（`重置设备能力记录` 可清除）。
- **2026-11-17 的实测修正了此前一条判断。** 此前写在 README 与 PLAYBACK_V5.md 里的「系统播放器解不出厂商私有编码」，在这台 Android 16 手机上不成立：v5 只下发 `bytevc1` 的集，用户装机后能正常播放。也就是说私有编码不是必然失败项，具体走的是哪条解码路径没有查。下次遇到私有编码不要先判死，先让它试。

## C. 业务码非 0

- `100103 PARAM_INVALID`：参数形态不对。`video_tab/multi_video_model/v1/` 缺任意一项都回这个码，参数清单写在 README。同一批请求里 `multi_video_detail`、`multi_video_data/get` 也回 100103，说明是接口自己的答复，不是网关在业务处理前截断。
- `100001`：`POST /novel/player/video_model/v1/` 只认 `video_id` 单值，给 `mixed_video_id_map` / `vid` / `video_ids` 都是这个码。
- `110001`：这一档在 2026-11-09 前后表示需要账号；2026-11-11 起同一个请求改回 HTTP 200 + 0 字节，所以它不再是「登录就行」的信号。

## D. 目录与剧集列表也空

不是签名问题。按这个顺序看：设备注册是否成功（`PlaybackDeviceRegistrationException`；`log5-applog-lf.fqnovel.com` 的 A 记录 2026-11-11 起变成 `0.0.0.0`）、注册下发的设备 Cookie 有没有真的随请求发出（注册域与播放域是不同子域，交给 CookieJar 按域匹配发不出去）、本机时钟是否偏离（`x-khronos` 与 `_rticket` 同源，时钟错签名必然对不上）、是否被 CDN 软拦（与榜单页同一类现象）。

**2026-11-27 起多了一种新情况：详情页写着 300 集，分集列表只有 3 条。** 官网详情页的 `seriesDetail.vid_list` 从全集纯数字 id 换成了 `v1_` 混淆串（本机与上游拿到的都是 3 条），同一页的 `episode_cnt` 仍然写着 300。这时首页、榜单、详情卡片全部正常，只有点进某一集被拦成「分集数据异常」。判法不用猜：取那一页，看 `vid_list` 里是不是纯数字——不是，就与签名无关，是分集的来源换了。0.1.30 起分集退回站方 App 自己在用的 `/reading/bookapi/directory/all_items/v/`（只要 v4 那一族签名，不需要设备注册、不需要账号）。这条接口有两种响应形态：带 `code=0` 的，和没有 `code` 字段但 `message=SUCCESS` 的——只认前者会把后者误判成失败。

## E. 详情页与播放器页回反爬挑战页（2026-12-16）

界面上的样子：首页预览里试播能播，选进来以后那一屏停在「正在加载剧集…」，下面「暂时无法加载，请检查网络后重试。」，再下面一行小字「页面没有内容数据」加一个「重试」。那句小字不是通用文案，是异常原文——`ContentRepository.extractRouter` 在 HTML 里找不到 `_ROUTER_DATA` 时抛的就是它。

判法（本机一次跑完，不用猜）：

1. 取首页 `/category?tab=1&sort_type=1` 与榜单 `/rank/hot-comic-drama`：仍然服务端渲染（响应头 `x-modernjs-render: server`），`_ROUTER_DATA` 都在，245KB 与 232KB。
2. 取 `/detail?series_id=<任意一部>` 与 `/player/<series>/<episode>`：两部不同的剧、四种 UA（App UA、WebView UA、桌面 Chrome、`Mozilla/5.0`）、带 Referer、带 ttwid、自己往 Cookie 里塞一个 `__ac_signature`，回的全是同一份 72914 字节的页面——里面只有 `_$jsvmprt` 那段字节码和 `window.byted_acrawler.init(...)`：读 cookie `__ac_nonce`，算出 `__ac_signature` 写回 cookie，再 `location.reload()`。换个 id 有时回一份 6KB 的「验证码中间页」。
3. 同一时刻用同一个浏览身份取 `/reading/bookapi/detail/v/?book_id=<同一部>`：`code=0`，`book_name`、`abstract`、`tags`、`category`、`thumb_url`、`final_chapter_number` 都在；真人剧与漫剧各取样本，三条域名都给出数据。

结论：与签名无关，也与具体这部剧无关——站方把这两页换成了客户端渲染，不在客户端里跑那段私有字节码就拿不到页面数据。自己塞 `__ac_signature` 不通，因为它是那段字节码按 `__ac_nonce` 算出来的。

处理：剧集元信息改走站方 App 自己在用的 `/reading/bookapi/detail/v/?book_id=`（与目录接口同一族签名、同一个浏览身份，不需要账号也不需要注册播放设备），分集继续走 `/reading/bookapi/directory/all_items/v/`；网页详情页 `webDetail` 留在后面兜底，站方哪天恢复服务端渲染它照旧能用。`core/src/test` 的 `detailUsesAppEndpointsWhenTheWebPageIsAnAntiBotChallenge` 用一份挑战页把这条路径钉住，`detailFallsBackToTheWebPageWhenTheAppBookEndpointRejectsTheTitle` 钉住兜底那条。复现整条链：`tools/probes/DetailChainProbe.kt`，从搜索这部剧开始，到详情给出的片名与全量分集，再到第一集取址。

还受影响的一条：公开评论与剧评读的是 `/player/<series>/<episode>` 与 `/detail?series_id=` 那两页里的 `_ROUTER_DATA`（`PublicComments`），这两页同样回挑战页，所以现在点开评论会失败。这一条没有换数据源，仍未处理。

## 每次都要跑完的验证顺序

1. 本机探针取址：证明能拿到 `video_list` 与几档清晰度。这一步失败就不要往下走。
2. `:core:test`：签名对拍、请求构造、响应解析、取消与身份轮次。
3. CI 的 `:app:testDebugUnitTest`。**取址轮次一变，首屏缓存那批测试 mock 的请求表就要跟着改** —— 2026-11-17 就是挂在这里（`FeedStartupCacheTest` 的计数按旧轮次写），修在 `8ac1a1e`。
4. 出调试包给用户装机。真机验收由用户完成，Agent 不自己装机截图。

## 这条流程本身从哪来

不是我推出来的。v5 的完整发现过程记在 N3urda/hongguoTV 的 `kotlin-tv/SIGNING_V5.md` 与 `ISSUE59_LIVE_VERIFICATION.md`（起点是它的 issue #59「无法播放」），本仓库通过 fork 源 `tsukiyo-zero` 的 PR #109 接到它。上面 A 分支的四步就是照那次修复的实际顺序写的。它适用于「服务端换了签名协议、第三方客户端没跟上」这一类；B、C、D 三类不适用，硬套会把时间花在错的地方。
