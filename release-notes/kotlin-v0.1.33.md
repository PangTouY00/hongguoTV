# 红果 TV 0.1.33 更新说明

这一版做两件事：详情页和整剧剧评改走站方 App 自己在用的接口；签名密钥改由仓库保存。

**这一版需要先卸载旧版本再安装**，原因写在第一节。

## 一、安装：这一版要卸载一次

Android 不允许两个签名不同的同名应用互相覆盖安装。这个 App 的签名密钥原本存在 GitHub Actions 缓存里，2026-12-16 那次缓存被清理（构建日志里是 `Cache not found for input keys: hongguotv-signing-key-v2`），构建当场新造了一把签名。旧密钥的私钥只存在缓存里，缓存删掉就永久找不回来——APK 里只有证书（公钥），没有私钥。所以 0.1.30、0.1.32 用的那把签名已经不可恢复，本正式版用的是新的一把。

卸载会清掉登录态、收藏与观看历史、本机缓存记录，装好后需要重新登录一次。这是换密钥的一次性代价：从这一版起，调试包与正式包都用同一把固定签名，以后都能直接覆盖安装。

## 二、详情页为什么是空的

站方把网页详情页换成了反爬挑战页。本机实测：`/detail?series_id=` 与 `/player/<剧>/<集>` 对两部不同的剧、四种 UA、带 Referer、带 ttwid、自造 `__ac_signature`，全部回同一份 72914 字节的 `_$jsvmprt` 挑战页；而首页 `/category`、榜单 `/rank` 仍是服务端渲染。所以症状正是「首页预览能播、点进详情没有片名和分集」——首页用的是推荐里直接带来的分集线索，详情页才需要站方给内容。

改法：片名、海报、简介、标签改读站方 App 的书籍详情接口 `/reading/bookapi/detail/v/`，分集继续走目录接口 `/reading/bookapi/directory/all_items/v/`。两者用的都是搜索、目录那一族签名：匿名、不需要注册设备、不消耗发号配额。旧的网页详情页留在后面兜底。

## 三、整剧剧评

先纠正一处说法：本集评论和弹幕一直走的是 App 接口（`novel/commentapi/comment/list`），它们没有受影响。真正读不到内容的只有「整剧剧评」和评分，那两个原先是从 `/detail`、`/player` 网页页里解析的。

新增 `core/SeriesReviews`，走站方 App 自己在用的 `/reading/ugc/novel_comment/book/v/`：按 `next_offset` 翻页、最多取 50 条，评分与点评人数取 `book_info.score` 与 `score_cnt`。接口路径取自这台手机上已装的红果 App（`com.phoenix.read` 的 `base.apk`）里的接口常量表。接口不认某部剧时回退官网详情页解析；两边都失败时把接口那边的原因挂在异常上，面板不再写「官网节选」。

## 四、签名密钥改由仓库保存

密钥现在放在 `.github/signing/debug.keystore`，指纹记在 `.github/signing/certificate-sha256.txt`，两个构建 workflow 都从仓库取密钥，并逐个 APK 用 apksigner 核对指纹，对不上就停。本正式版的签名是 `85164d70e4ffcee6204af069703e6c26430c7553bc0b109af5ef241bfe1098ae`。

顺带把 App 内更新的失败提示分开：签名不同这种情况直接说明「请先卸载当前版本，再安装这个新版」，不再只报一句「签名不匹配」。

## 五、测试与检查

新增 `SeriesReviewsTest` 7 项：响应形状（站方把评分写成字符串 `"10"`、计数写成数字）、隐藏行与跨剧集行的过滤、游标不推进时停止、回退路径、两边都失败时的异常。本机跑 `SeriesReviewsTest`、`PublicCommentsTest`、`ContentRepositoryTest` 共 52 项通过。GitHub Actions 上 `:core:test`、`:app:testDebugUnitTest`、`:app:assembleDebug`、`:app:lintDebug`、`:app:assembleRelease` 全部通过，并核对包名、versionName、minSdk 与签名指纹后才发布。

接口链上的实测：搜索 → 片名/简介/海报/标签 → 93 条全量分集 → 第一集取到 1080P 播放地址；剧评接口对两部不同的剧分别回 93 集那部的 5 条（8.0 分、6 人点评）与首页那部的 202 条（8.3 分）。

## 六、已知边界

- 整剧剧评最多取 50 条，站方接口按页给，再多就不翻了。
- 接口不认某部剧时回退网页解析，而网页页现在普遍是挑战页，那种剧的剧评可能仍然为空。
- 评分与点评人数来自接口字段，站方不给时这两项留空。
- 详情、目录、剧评三个接口都依赖站方 App 的匿名签名族。站方改签名规则时需要跟着改，对照工具在 `kotlin-tv/tools/probes/`。
