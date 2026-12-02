// 时间窗监测：同一条正常取址请求，每隔一段时间发一次，看站方什么时候放行。
//
// 触发这次监测的事实：ProcessAgeProbe 在 2026-12-02 某一刻三组全部成功（5 档），
// 几分钟后 ConnectionCarryProbe 连基准 A1 都是 HTTP 200 + 0 字节。同一台机器、同一份代码、
// 同一个连接池，中间只过了几分钟。所以「全空」不是设备、不是签名参数，是服务端按时间放行。
//
// 每一轮都换一份新注册身份（同一份身份被拒会一直回空，那是另一条已知规律），
// 只观察一件事：这一轮拿不拿得到清晰度。
package com.hongguotv.probe

import com.hongguotv.core.MobilePlayback
import com.hongguotv.core.MobilePlaybackSigner
import com.hongguotv.core.MobileSignedRequest
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.Signer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.time.LocalDateTime

private fun wrap(signer: Signer): MobilePlaybackSigner = MobilePlaybackSigner { url, body, _ ->
    val parsed = url.toHttpUrl()
    val values = parsed.queryParameterNames.associateWith { parsed.queryParameter(it)!! }
    val now = values.getValue("_rticket").toLong()
    val signed = signer.signPlayback(parsed.newBuilder().query(null).build().toString(), values, body, now)
    MobileSignedRequest(signed.url, signed.headers)
}

fun main(args: Array<String>) {
    val id = args.getOrNull(0) ?: "7707531256791108670"
    val rounds = (args.getOrNull(1) ?: "12").toInt()
    val gapMs = (args.getOrNull(2) ?: "30000").toLong()
    val http = OkHttpClient()
    println("样本 video_id=$id  每 ${gapMs / 1000}s 一轮，共 $rounds 轮，每轮一份新注册身份")
    var granted = 0
    for (round in 1..rounds) {
        val started = System.currentTimeMillis()
        val device = try { PlaybackDeviceSession().profile(http).values }
        catch (error: Exception) {
            println("${LocalDateTime.now()} 第 $round 轮 注册失败 ${error.javaClass.simpleName}")
            Thread.sleep(gapMs); continue
        }
        val signer = Signer(device = device, mobileV5 = true)
        val outcome = try {
            val model = MobilePlayback.model(id, device, http, wrap(signer), started)
            val list = model.optJSONObject("video_model")?.optJSONArray("video_list")
            granted += 1
            "放行：${list?.length() ?: 0} 档"
        } catch (error: Exception) {
            "空：${error.javaClass.simpleName}"
        }
        println("${LocalDateTime.now()} 第 $round 轮 耗时=${System.currentTimeMillis() - started}ms  $outcome")
        if (round < rounds) Thread.sleep(gapMs)
    }
    println("合计：$rounds 轮中 $granted 轮拿到清晰度")
}
