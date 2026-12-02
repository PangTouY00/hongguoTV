// 单变量对照：同一条 HTTP 连接上先吃到一次「HTTP 200 + 0 字节」，之后同一条连接上的正常请求会不会也跟着回空？
//
// 装机现象（2026-12-02 18:13–18:14）：四份新注册身份、v5 三种写法、video_tab 三域名、带账号的 POST
// 全部 HTTP 200 + 0 字节（请求都真实往返 100–900ms 并带回服务端 logid）；退出 App 重开之后就能播。
// ProcessAgeProbe 已经排除了「签名器比身份旧」和「进程启动时间旧」。剩下的共同点只有一个：
// 它们都复用 App 进程里同一个 OkHttpClient 的连接池。探针每次运行都是新的 OkHttpClient，所以从不复现。
//
// 三组之间只允许「连接池里有没有先留下一次空响应」这一项不同：
//   A 正常签名连发两次          —— 基准：复用同一条连接本身没问题
//   B 先用 field21=377 撞一次空，再正常签名请求 —— 若这一步变空，就是同连接上的空响应传染
//   C 在 B 之后 evictAll() 清掉连接池，再正常签名请求 —— 若这一步恢复，修复就是取址失败时丢弃连接
//
// 连接指纹（identityHashCode）打印在每组后面：B1 与 B2 指纹相同才说明它们真的复用了同一条连接。
package com.hongguotv.probe

import com.hongguotv.core.MobilePlayback
import com.hongguotv.core.MobilePlaybackSigner
import com.hongguotv.core.MobileSignedRequest
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.Signer
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.CopyOnWriteArrayList

private val trace = CopyOnWriteArrayList<String>()

private class Tracer : EventListener() {
    override fun connectionAcquired(call: Call, connection: Connection) {
        trace += "    连接指纹=${System.identityHashCode(connection)} 协议=${connection.protocol()}"
    }
}

private fun wrap(signer: Signer): MobilePlaybackSigner = MobilePlaybackSigner { url, body, _ ->
    val parsed = url.toHttpUrl()
    val values = parsed.queryParameterNames.associateWith { parsed.queryParameter(it)!! }
    val now = values.getValue("_rticket").toLong()
    val signed = signer.signPlayback(parsed.newBuilder().query(null).build().toString(), values, body, now)
    MobileSignedRequest(signed.url, signed.headers)
}

private fun attempt(label: String, http: OkHttpClient, id: String, field21: Int) {
    val device = PlaybackDeviceSession().profile(http).values
    val signer = Signer(device = device, mobileV5 = true, field21 = field21)
    trace.clear()
    println("$label  device_id=${device.getValue("device_id")}  field21=$field21")
    try {
        val model = MobilePlayback.model(id, device, http, wrap(signer), System.currentTimeMillis())
        val list = model.optJSONObject("video_model")?.optJSONArray("video_list")
        println("    → 成功：${list?.length() ?: 0} 档")
    } catch (error: Exception) {
        println("    → 失败：${error.javaClass.simpleName}")
    }
    trace.forEach { println(it) }
}

fun main(args: Array<String>) {
    val id = args.getOrNull(0) ?: "7707531256791108670"
    println("样本 video_id=$id  整个实验共用一个 OkHttpClient 与一个连接池")
    val pool = ConnectionPool()
    val http = OkHttpClient.Builder().connectionPool(pool).eventListener(Tracer()).build()

    attempt("A1 基准：正常签名", http, id, 312)
    attempt("A2 基准：同一连接池上再来一次", http, id, 312)
    attempt("B1 污染：同一形态但 field21=377（站方回 200+0 字节）", http, id, 377)
    attempt("B2 污染之后：正常签名（新身份）", http, id, 312)
    println("    —— evictAll() 清掉连接池 ——")
    pool.evictAll()
    attempt("C1 清池之后：正常签名（新身份）", http, id, 312)
}
