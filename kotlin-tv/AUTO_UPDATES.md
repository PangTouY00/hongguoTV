# 应用内更新与发布

更新源为 GitHub 上本项目的发布仓库：`PangTouY00/hongguoTV`（用户自己的仓库）。

电视先请求 `https://api.github.com/repos/PangTouY00/hongguoTV/releases/latest`，获取最新正式发行版标签，再读取该标签附件中的 `update.json`，比较内部版本号，并按清单的标签和附件名下载 APK。检查更新、读取清单和下载三个环节都优先加公共镜像前缀 `https://gh-proxy.com/`，镜像不可用或下载内容校验不通过时自动回退 GitHub 直连，因此国内网络下载更快，镜像故障也不会让更新通道不可用。清单标签必须与接口返回标签一致。仅允许 HTTPS 与 `gh-proxy.com`、GitHub 官方 API、GitHub 站点及 objects.githubusercontent.com 这些固定域名，清单本身不提供任意下载主机。预发布（调试构建）不会进入这条通道。此流程由 App 实现；最终覆盖安装由安卓系统执行。

## 发布流程

日常优先使用下方统一入口；本节分步骤流程及后面的打包／上传命令保留用于排查和单独操作。

1. 在 `app/build.gradle.kts` 调整 versionName，增加 versionCode。正式发布内部版本号必须超过上一正式版本；调试过程中不递增，使用文件名区分。允许跳过未公开的版本号，无需补发每个中间版本。环境变量可覆盖默认版本，打包后核对 APK 实际元数据。
2. 使用同一包名 `com.hongguotv.nativeapp` 和现有签名构建，检查最低系统、版本和签名。不要换用新 Debug 签名或将签名密钥提交到仓库。构建方法见 [README](README.md)。
3. 执行 `./scripts/build-kotlin.sh`，自动在 `outputs/releases/<tag>/` 生成配套 APK 和 `update.json`。清单从实际 APK 提取版本、包名、最低系统，并计算大小和 SHA256；环境变量覆盖后的版本也会正确读取。直接运行 Gradle 或 IDEA 的普通构建任务仍只生成 APK。
4. 在 GitHub 的 `PangTouY00/hongguoTV` 创建 Release（GitCode 的 `tsukiyo-zero/hongguoTV` 同步发布作为镜像）。Target 选择实际打包所用的提交或分支；APK 若来自尚未合并的功能分支，不能误选 main。
5. 上传配套 APK 和 `update.json`，正式发布并设为 Latest。草稿和 Pre-release 不用于稳定在线更新。
6. 在较旧版本的设备上检查更新，核对下载与覆盖安装。推送代码、合并 main 或生成 Actions Artifact 不等于发布在线更新。

## 自动生成参数

默认从 APK 的三段版本号生成标签，例如 `0.0.8-search-input` 对应 `kotlin-v0.0.8`。发布时 GitCode 标签必须与清单一致。脚本不会自动增加版本号。

可以指定标签及 UTF-8 更新说明文件（写入 `update.json` 的说明最多 1500 字，与 App 内 `take(1500)` 一致；不指定时说明为空）：

```sh
HONGGUOTV_RELEASE_TAG=kotlin-v0.0.8 \
HONGGUOTV_RELEASE_NOTES_FILE=/绝对路径/更新说明.txt \
./scripts/build-kotlin.sh
```

默认读取 Android SDK 的 aapt，也可用 `HONGGUOTV_AAPT` 指定工具路径。已有 APK 可以单独生成清单：

```sh
python3 scripts/prepare-kotlin-release.py \
  --apk /绝对路径/app-release.apk \
  --aapt "$ANDROID_HOME/build-tools/36.0.0/aapt" \
  --output outputs/releases
```

`--notes-file` 是完整更新日志，写进 `release-notes.md` 附件；`--update-notes-file` 是 App 内显示的短摘要，写进 `update.json` 的 `notes`，超过 1500 字会直接失败。只给 `--notes-file` 时两者用同一份文本，因此完整日志超过 1500 字的发布必须同时给短摘要，或用 `scripts/shorten-release-notes.py --notes-file 完整说明 --output 短摘要` 按段落生成。

同一标签再次生成会覆盖该目录的 `update.json`；上传前确认附件名和清单一致。生成清单不代表验证了签名连续性，发布前仍需核对签名和已分发的最高 versionCode。

## 清单格式

以下只展示结构。版本、大小、SHA256 必须来自实际 APK，示例值不得直接发布。

```json
{
  "schema": 1,
  "packageName": "com.hongguotv.nativeapp",
  "versionCode": 23,
  "versionName": "0.0.7-search-input",
  "minSdk": 23,
  "tag": "kotlin-v0.0.7",
  "apk": {
    "name": "hongguotv-kotlin-0.0.7-search-input-android6.apk",
    "size": 12345678,
    "sha256": "填写实际64位小写SHA256"
  },
  "notes": "面向用户的本次更新说明",
  "variants": [
    {
      "minSdk": 19,
      "apk": {"name": "hongguotv-kotlin-0.1.12-android44.apk", "size": 12345678, "sha256": "填写实际64位小写SHA256"}
    },
    {
      "minSdk": 23,
      "apk": {"name": "hongguotv-kotlin-0.1.12-android6.apk", "size": 12345678, "sha256": "填写实际64位小写SHA256"}
    }
  ]
}
```

- versionName、versionCode 必须与 APK 内部版本完全一致，不能只改文件名或清单。
- tag 必须以 `kotlin-v` 开头，且与 Release 标签一致。
- APK 名称必须符合 `hongguotv-kotlin-版本标识-android6.apk`，或 `-android44.apk`（Android 4.4 构建）；仍兼容 `-android8.apk`。后缀表示最低系统，不是两条独立产品线。文件名和标签允许数字、英文字母、点号、加号和短横线。
- `variants` 是可选的：同一版本同时发布多个 minSdk 构建时，每个构建一条；App 会选 minSdk ≤ 当前系统版本里最高的那个。顶层 `apk` 仍然必须是 android6 构建，供不认识 `variants` 的旧客户端使用。单构建发布可以完全不带 `variants`。
- apk.name 与实际附件名一致；size 是字节数，sha256 是实际文件的 SHA256 小写十六进制值。
- 发布时同时提供对应源码或源码链接，保留 GPL 许可和第三方声明。

## 设备行为与边界

- 前台浏览时定期检查，播放时不打扰；默认自动检查下载，设置中可关闭或手动检查。
- 下载后核对大小、SHA256、实际包名、版本及签名，再调用系统安装器。
- 普通电视需要确认安装，并按系统要求允许此应用安装 APK，不能静默安装。
- 相同签名和包名允许覆盖升级并保留数据。签名不匹配时系统会拒绝覆盖安装，App 会直接说明「需要先卸载当前版本」，不再只报一句「签名不匹配」。
- 0.1.33 起签名改用仓库里保存的那一把（见 `.github/signing/SIGNING.md`）：从 0.1.32 及更早版本升级到 0.1.33 要卸载重装一次，本机记录和登录态会清掉；此后调试包与正式包共用这把固定签名，不会再出现需要卸载的情况。
- 仓库和 Release 必须允许电视匿名访问；App 不保存 GitCode 凭据，不支持从私有仓库下载。网络不可达不影响已有播放功能。
- 仍指向上游更新源的旧 APK，或只接受 minSdk 26 的早期 APK，可能需要手动覆盖一次本仓库的 Android 6+ 版本。
- 装着 0.1.12 之前 Android 4.4 构建的设备不认识 `variants`，这一次要手动安装 `android44` 包；装上后即可自动更新。

本仓库不自动发布 Release；发布由维护者明确执行。在线更新仅使用本仓库，不向上游更新仓库同步。

GitHub 可继续作为源码仓库及备用发布页面；同步 Git 代码不会同步 Release 附件。每次须在 GitCode 上传同一套 APK 和 update.json，并标记 Latest。旧版仍访问 GitHub，需通过旧渠道升级或手动覆盖安装一次新版本，之后才能使用 GitCode 更新。

## 统一发布入口

功能 PR 合入 main 并经用户验收后，日常只需一条命令。无需每次手动指定版本号，也无需人工逐一建版本分支、PR、标签或上传附件：

```sh
# 默认：读取两平台版本、标签／草稿及源码版本，只预演，不提交、构建或发布
python3 scripts/release-tv.py

# 用户明确授权正式发布后：自动执行完整流程
python3 scripts/release-tv.py --publish

# 有意指定版本，或提供人工整理的说明（可选）
python3 scripts/release-tv.py --version 0.2.0 --notes-file /绝对路径/更新说明.md --publish

# 中断后继续同一版本；以实际记录的版本替换示例
python3 scripts/release-tv.py --publish --resume 0.1.7
```

默认版本取源码与两平台正式版本中的最高语义版本，再递增补丁位；versionCode 超过源码及已发布清单的最大值。无清单的历史 Release 会读取实际 APK 元数据，包含历史多 APK 变体，不猜测或忽略内部版本。已有标签或草稿发生冲突时停止；两平台 Latest 不一致或存在未完成的本地任务时停止，使用原任务继续或先排查，不悄悄跳过一个版本。

默认从上一发布标签至当前提交的 TV app/core 路径下 `feat:`、`fix:` 提交标题生成去重说明。没有此类 TV 改动时停止，避免仅因工具或文档改动就发布 APK；确需发布维护版本时可显式提供已审阅的说明文件。发布说明长度仍受 1500 字限制。

`--publish` 要求从干净的 main 开始，先快进同步最新 main。脚本不会 stash、重置或删除用户修改。它自动建 `feature-release-<版本>`，提交中文版本说明并创建／合并发布准备 PR；构建及检查一次运行 `:core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:assembleRelease`，不安装、不操作模拟器。API 23/26 由现有单元测试配置覆盖。与线上最高 versionCode 的正式 APK 核对签名，并检查新包 v1、包名、版本及 minSdk 23；验证后的树必须与合并源码完全相同，main 在检查期间变化会停止，不发布未检查的新改动。

新版本标签在 GitHub 和 GitCode 指向同一份源码，GitCode main 仅允许快进推送。上传、附件摘要校验和设为 Latest 复用 `publish-tv-release.py`；发布后匿名读取两平台清单并与本地比较。只操作 TV 版本标签，不触碰 Mac `mac-stable`。不会强制推送、重写旧标签、删除或覆盖旧草稿和附件。

### 当前实际执行方式（GitHub Actions）

开发用的这台设备没有 JDK 与 Android SDK，正式包不在本机跑 Gradle。当前按下面的顺序发布：

1. 功能与修复先走 PR 合入 `main`，用户在 CI 自动产生的调试包上实机验收。
2. 在合并完成的 `main` 上把 `versionName`／`versionCode` 递增到新版本，提交版本与更新说明，再在该提交上打 `kotlin-v<版本>` 标签并推送。
3. `.github/workflows/release-tv.yml` 自动跑完 `:core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`，用与调试包同一把的 Actions 缓存签名密钥构建 `:app:assembleRelease`，核对包名、版本与 minSdk，再用 `prepare-kotlin-release.py` 生成 `update.json` 与中文更新说明，最后发布为正式 Release（Latest，进入 App 内的自动更新通道）。完整更新日志写在仓库的 `release-notes/<标签>.md`（工作流优先使用它，没有该文件时才按 `git log` 汇总），它只作为 Release 正文和 `release-notes.md` 附件；App 内更新弹窗读取的是 `update.json` 里不超过 1500 字的短摘要，优先取 `release-notes/<标签>.update.md`，没有该文件时由 `scripts/shorten-release-notes.py` 按段落截断并附上指向完整说明的提示。
4. 需要镜像同步时，用 `scripts/publish-tv-release.py` 把同一标签与包上传到 GitCode；`scripts/release-tv.py` 保留用于版本规划与两平台同步的预演，不再作为本机构建入口。

任务记录和构建日志保存在 `outputs/release-jobs/<版本>/`，发布文件仍在 `outputs/releases/<标签>/`，均不提交。`--resume` 使用记录中的相同版本、源码及文件摘要；已完成且未改变的构建包复用，不重复构建。改变缓存文件、签名不一致或合并树发生变化均停止。版本文件写入阶段若出现不属于脚本预期内容的修改，会保留并停止，需要先检查。网络上传可沿用下层脚本的同内容跳过机制；双平台发布仍不是原子操作。

### 一次配置的本机环境

沿用已有 `~/.config/hongguotv/publish.json` 或 `GITHUB_TOKEN` / `GITCODE_TOKEN`，不要重复运行 `--configure`。统一入口预演也需读取认证列表，以识别 GitHub 草稿；不会将 Token 发给公共下载地址。

工具与签名可继续使用环境变量／工程私密 `keystore.properties`。也支持 `~/.config/hongguotv/release.json`，权限必须为 `0600`，用于一次保存本机路径及原签名引用；环境变量优先。允许键为 `JAVA_HOME`、`ANDROID_HOME`、`GRADLE_USER_HOME`、`HONGGUOTV_GRADLE`（Gradle 可执行路径）和现有四个签名变量 `HONGGUOTV_KEYSTORE`、`HONGGUOTV_KEY_ALIAS`、`HONGGUOTV_STORE_PASSWORD`、`HONGGUOTV_KEY_PASSWORD`。无需全部填写；SDK 还可读取 `kotlin-tv/local.properties` 的 sdk.dir，未指定 Gradle 时使用工程 wrapper。该私密配置不进入仓库或日志；不得生成新签名密钥代替原密钥。

### 验证范围

`python3 scripts/test-release-tv.py` 和 `python3 scripts/test-publish-tv-release.py` 为离线回归，不访问平台或上传。统一入口已完成真实只读版本预演；创建版本提交的流程在临时 Git 仓库验证，其余写入边界及续传通过隔离测试覆盖。下层上传器已有双平台真实发布记录，统一入口首次完整正式发布仍需在下一次用户授权发布时验证，本轮不为测试工具而发布新 APK。

## 双平台附件上传脚本（独立使用）

脚本只发布 TV 的版本标签，不修改 Mac `mac-stable`，不自动升版本、建标签或合并 PR。先按上述流程构建、检查签名，推送对应标签到两平台并核对源码提交一致。GitCode 已关闭自动镜像同步，当前可直接推送 main 和新增版本标签；不要强制推送或改写旧标签。使用 Python 3.9+，无需安装 gh 或第三方 Python 包。

首次在自己的终端执行（不要将 Token 发到聊天或写进命令行）：

```sh
python3 scripts/publish-tv-release.py --configure
```

脚本依次隐藏输入 GitHub 与 GitCode Token，保存到 `~/.config/hongguotv/publish.json`，权限为 `0600`，不在仓库内。此文件为本机明文私密配置，不是加密钥匙串；不应同步或分享。也可通过 `GITHUB_TOKEN` / `GITCODE_TOKEN` 环境变量提供，环境变量优先。GitHub 使用仅授权本仓库、具有 Contents 读写权限的 Token；GitCode 使用具有本仓库发行版及附件读写权限的个人 Token。Token 需要由维护者自行在平台创建，脚本不会申请或扩大权限。

生成文件时指定更新说明，prepare 脚本会自动保存 APK、update.json 和release-notes.md 三个文件：

```sh
python3 scripts/prepare-kotlin-release.py \
  --apk kotlin-tv/app/build/outputs/apk/release/app-release.apk \
  --aapt "$ANDROID_HOME/build-tools/36.0.0/aapt" \
  --output outputs/releases \
  --tag kotlin-v0.1.4 \
  --notes-file kotlin-tv/RELEASE_NOTES.md
```

本地检查（默认模式，不读取凭据、不发起网络请求）：

```sh
python3 scripts/publish-tv-release.py --directory outputs/releases/kotlin-v0.1.4
```

明确发布到两个平台：

```sh
python3 scripts/publish-tv-release.py --directory outputs/releases/kotlin-v0.1.4 --publish
```

脚本校验清单与 APK 的大小、SHA256、包名、minSdk 和说明一致性，然后在 GitHub 建草稿、GitCode 建预发布，上传 APK、说明、最后上传清单。通过服务端 SHA256 或匿名下载重新计算摘要校验附件后，再将两边设为正式 Latest，并检查 Latest 标签。GitCode 没有此脚本使用的草稿 API，上传期间可见预发布；稳定更新不会选取预发布。

两平台发布不是原子操作，任一步失败时终端会非零退出，已上传文件会保留；可重跑同一命令继续。同名相同内容会跳过，不同内容会报错，脚本不删除或替换已有附件。若本标签已经正式上线，补附件也是可见操作；请勿把不同构建复用为同一个正式标签。签名连续性与 APK 内部版本检查仍按前述发布流程执行，单纯 SHA256 校验不代替这些检查。

接口依据：[GitHub Release API](https://docs.github.com/en/rest/releases/releases)、[GitHub 附件 API](https://docs.github.com/en/rest/releases/assets)、[GitCode 创建发行版](https://docs.gitcode.com/docs/apis/post-api-v-5-repos-owner-repo-releases/)、[GitCode 附件上传地址](https://docs.gitcode.com/docs/apis/get-api-v-5-repos-owner-repo-releases-tag-upload-url/)、[GitCode 更新发行版](https://docs.gitcode.com/docs/apis/patch-api-v-5-repos-owner-repo-releases-tag/)。真实写入需配置凭据后由维护者执行；离线测试不会触碰正式 Release。

发布附件使用英文文件名 `release-notes.md`，正文仍为中文，避免平台将全中文附件名归一化为 `default.md`。GitHub 草稿按标签查询可能不可见，脚本会从认证后的发行版列表按精确标签查找，支持中断续传。

### 已完成的实测

TV 0.1.4（versionCode 45）已完成两平台真实发布：草稿／预发布创建、三个附件上传与校验、转正式 Latest，以及中断后继续上传。GitHub 草稿读取和中文附件名问题已在此次实测中修正。当时 GitCode 镜像仓库不接受直接 Git 推送，需手动同步 GitHub 标签。自 0.1.6 发布准备起，维护者已关闭自动同步，实测可直接快进推送 main 及新增标签；两平台标签必须指向同一份已验证源码。脚本不会修改镜像设置。

这次平台 API 流程实测通过，不代替每次新版本的构建、签名与附件校验，也不代表电视端检查更新和覆盖安装已实测；电视安装仍由用户完成。
