// 单变量对照：v5 取址被拒，是因为「签名器比注册身份旧」，还是因为「进程启动时间旧」？
//
// 装机现象（2026-12-02 18:13–18:14）：v5 三种写法 + video_tab 三域名 + 带账号的 POST 全部
// HTTP 200 + 0 字节；退出 App 重开之后就能播。
// 代码里的不对称：ContentRepository 的 video_tab 走 identity.signer(...)——每份新注册身份新建一个
// 签名器；而 v5 那条走 MobilePlayback.v5Signer——object 单例，deviceToken（medusa 的 f5/f16）与
// processStarted（f25/f26/f27）在进程里只生成一次。取址每一轮都 playbackSession.invalidate() 换身份，
// 签名器却不换：于是实际发出的每一个 v5 请求都是「第 2 份及以后的身份 + 第 1 份进程状态」。
//
// 三组之间只允许被检的那一项不同，身份每现都重新注册一份：
//   A 新身份 + 与该身份同时新建的签名器          —— 基准，本机此前所有成功对照就是这个形态
//   B 新身份 + 更早创建的签名器                  —— App 上 v5 那条的实际形态
//   C 新身份 + 新签名器，但进程启动时间取 1 小时前 —— 把「deviceToken 旧」与「启动时间旧」分开
package com.hongguotv.probe

import com.hongguotv.core.MobilePlayback
import com.hongguotv.core.MobilePlaybackSigner
import com.hongguotv.core.MobileSignedRequest
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.Signer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject

/** 照 MobilePlayback.signer 的写法包装：签名基串去掉 query，值从最终 URL 反解，保证摘要分支与实际请求一致。 */
private fun wrap(signer: Signer): MobilePlaybackSigner = MobilePlaybackSigner { url, body, _ ->
    val parsed = url.toHttpUrl()
    val values = parsed.queryParameterNames.associateWith { parsed.queryParameter(it)!! }
    val now = values.getValue("_rticket").toLong()
    val signed = signer.signPlayback(parsed.newBuilder().query(null).build().toString(), values, body, now)
    MobileSignedRequest(signed.url, signed.headers)
}

private fun describe(model: JSONObject): String {
    val list = model.optJSONObject("video_model")?.optJSONArray("video_list")
    if (list == null) return "code=0 但没有 video_list"
    val sizes = (0 until list.length()).flatMap { i ->
        val item = list.optJSONObject(i) ?: return@flatMap emptyList()
        item.keys().asSequence().mapNotNull { key ->
            val value = item.optString(key, "")
            if (Regex("^\\d{3,4}x\\d{3,4}$").matches(value)) value
            else if (key.contains("height") || key.contains("width") || key.contains("resolution")) "$key=$value"
            else null
        }.toList()
    }
    return "${list.length()} 档 ${sizes.take(8).joinToString(", ")}"
}

private fun runCase(label: String, http: OkHttpClient, id: String,
                    stale: Signer?, startAgeMs: Long = 0) {
    val profile = PlaybackDeviceSession().profile(http)
    val signer = stale
        ?: Signer(clock = { System.currentTimeMillis() - startAgeMs }, device = profile.values, mobileV5 = true)
    println("$label")
    println("    身份 device_id=${profile.values.getValue("device_id")} iid=${profile.values.getValue("iid")}")
    try {
        val model = MobilePlayback.model(id, profile.values, http, wrap(signer), System.currentTimeMillis())
        println("    → 成功：${describe(model)}")
    } catch (error: Exception) {
        println("    → 失败：${error.javaClass.simpleName}: ${error.message?.take(140)}")
    }
}

fun main(args: Array<String>) {
    val http = OkHttpClient()
    val id = args.getOrNull(0) ?: "7707531256791108670"   // 装机日志里失败的那一集
    println("样本 video_id=$id")

    // 先造一份「旧签名器」：它的 deviceToken 与进程启动时间就在此刻生成，之后不再变。
    val early = PlaybackDeviceSession().profile(http)
    val staleSigner = Signer(clock = { System.currentTimeMillis() }, device = early.values, mobileV5 = true)
    Thread.sleep(1500)

    runCase("A 新身份 + 与该身份同时新建的签名器（基准）", http, id, null)
    runCase("B 新身份 + 更早创建的签名器（App 上 v5 那条的实际形态）", http, id, staleSigner)
    runCase("C 新身份 + 新签名器，但进程启动时间取 1 小时前", http, id, null, 3600_000L)
}
