# 签名密钥

这个目录里的 `debug.keystore` 是全项目唯一一把签名密钥：调试包和正式包都用它。
`certificate-sha256.txt` 记着它对应的证书指纹，两个构建 workflow 每次都会逐个 APK 核对。

## 为什么密钥要放在仓库里

之前它存在 GitHub Actions 缓存里（`~/.android` + 固定 cache key）。缓存是可清理的：
2026-12-16 那次缓存被清掉，构建日志里是 `Cache not found for input keys: hongguotv-signing-key-v2`，
于是构建当场新造了一把签名。后果是：

- 那之后生成的两个调试包签名互不相同，也和正式包不同；
- 已装机的版本换不了新包，Android 直接拒绝覆盖安装，只能先卸载。

更糟的是旧密钥的私钥只存在缓存里，缓存删掉就找不回来了——APK 里只有证书（公钥），
没有私钥。所以 0.1.30、0.1.32 用的那把签名（`39b76485…`）已经永久丢失。

密钥随仓库走之后，任何一次构建、任何一台机器（包括在这台手机上手工构建）签出来的都是同一把。

## 各版本实际用的签名（2026-12-17 逐版查证）

下面两行不是推测：指纹取自各次构建日志里 `apksigner verify --print-certs` 打印的值，
正式包共 20 个版本逐个取过。

| 版本 | versionCode | 证书 SHA-256 | 这把密钥从哪来 |
| --- | --- | --- | --- |
| 0.1.8 – 0.1.32 | 49 – 73 | `39b7648560ff075474739d0a79defb63d795626298c6abbeee8c894d2c26d679` | 2026-10-25 在 GitHub Actions runner 上 `keytool -genkeypair` 现场生成的 JKS，只存在 `~/.android` 缓存（cache key `hongguotv-signing-key-v2`） |
| 0.1.33 起 | 74 – | `85164d70e4ffcee6204af069703e6c26430c7553bc0b109af5ef241bfe1098ae` | 本目录的 `debug.keystore`，随仓库走 |

0.1.7 及更早的正式包由本地构建产生，签名与上面两把都不同，那把密钥同样没有留存。

旧那把为什么找不回来，四条证据：

- GitHub 的 Actions 缓存 7 天不访问就回收。最后一次命中是 2026-12-02 构建 0.1.32；
  2026-12-16 构建 0.1.33 时日志是 `Cache not found for input keys: hongguotv-signing-key-v2`。
- 现在仓库的缓存列表里只剩 12-16 当天新建的 3 条 `hongguotv-signing-key-v2`（各 2.7 KB），
  旧的那条已经不在。
- 已发布的 APK 里只有证书（公钥），没有私钥。
- 这台手机上所有 `.keystore` / `.jks` 文件逐个查过格式与时间，没有任何 JKS 格式的旧密钥，
  与本项目相关的三个都是 12-16 生成的同一把 PKCS12（就是本目录这把）。

所以 `39b76485…` 签不出第二个包：还停在 0.1.32 及更早版本的设备，升级到 0.1.33 必须先卸载一次。
这是换密钥的一次性代价，从 0.1.33 起所有版本都能直接覆盖安装。

## 换密钥时

1. 手动删掉 `debug.keystore`；
2. 运行 “Prepare the shared signing key” workflow，下载它生成的 `repository-signing-key` 产物；
3. 把密钥放回这个目录，并按 workflow 日志里打印的指纹更新 `certificate-sha256.txt`；
4. 记住：换密钥的那一版必须提醒用户先卸载旧版本。

## 这把密钥公开放在仓库里，可以接受吗

这个 App 不上应用商店、不做账号体系、只通过 GitHub Releases 分发，签名只用来让 Android
允许覆盖安装。密钥公开后，理论上别人也能用同一把签名发布同包名的包；对这个项目来说
这个风险远小于「签名随机漂移导致用户每次都要卸载重装」。
