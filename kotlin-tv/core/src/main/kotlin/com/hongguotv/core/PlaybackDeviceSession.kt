// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class PlaybackDeviceRegistrationException(cause: Throwable? = null):
    IOException("播放设备注册失败，请稍后重试",cause)

/**
 * 播放用的匿名设备身份。
 *
 * 播放信息接口只认注册下发的 device_id / iid：自己随机编的 ID 会被回成 HTTP 200 空响应，
 * 界面上看起来就是整集播不了。这里注册一次并把身份留在进程里，全屏与首页共用同一份。
 */
class PlaybackDeviceSession(
    private val register: (OkHttpClient) -> DeviceRegister.Registered? = { http ->
        val url=DeviceRegister.url()
        val body=DeviceRegister.payload(VendorConstants.device)
        val request=Request.Builder().url(url)
        DeviceRegister.headers(body,VendorConstants.device).forEach { (key,value) -> request.header(key,value) }
        request.post(body.toRequestBody("application/octet-stream".toMediaType()))
        // 注册本身不带账号 Cookie；取消由发起方的 RequestScope 负责。
        val transport=http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
        try {
            val registered=RequestScope.execute(transport.newCall(request.build())) { response ->
                DeviceRegister.parse(cloudResponse(response),response.headers("Set-Cookie"))
            }
            DeviceRegister.markReachable(url)
            registered
        } catch (error: InterruptedIOException) { throw error
        } catch (error: IOException) { DeviceRegister.markUnreachable(url); throw error }
    }
) {
    companion object { val shared=PlaybackDeviceSession() }

    internal data class Profile(val values: Map<String,String>,val cookie: String) {
        /**
         * 同一份注册会话复用同一个签名器：medusa 明文里的「进程 nonce」与「进程启动时间」保持不动，
         * 逐次变化的只有时间戳、正文摘要与签名。签名器必须用**这份身份**构造——medusa 里写死的
         * device_id 和 query 里带的那一对不一致时，服务端按身份核对会直接拒。
         *
         * 用 v5 形态（`mobileV5 = true`）：2026-11-23 实测同一份新注册身份、同一个域名、同一份参数，
         * 只换签名头族——带 `x-medusa` / `x-helios` 的 video_tab GET 回 22070 字节完整模型，
         * 换成 `x-argus` / `x-ladon` / `x-gorgon` 那一族或干脆不签名都回 HTTP 200 + 0 字节。
         */
        private var playbackSigner: Signer?=null

        @Synchronized
        fun signer(clock: () -> Long, values: Map<String,String>): Signer =
            playbackSigner ?: Signer(clock,values,mobileV5 = true).also { playbackSigner=it }

        /**
         * 旧族形态（`x-argus` / `x-ladon` / `x-khronos`，由 [PlayerSigner] 真算）的签名器，
         * 与 [signer] 共用同一份注册身份。
         *
         * 上面那段 2026-11-23 的结论只在那段时间成立。2026-12-02 晚同一份新注册身份、同一个域名、
         * 同一份参数、只换签名头族的四路对照（tools/probes/PlaybackSignatureProbe.kt）结果正好相反：
         * 旧族回 HTTP 200 + 23067 字节完整模型，v5 三头回 0 字节，不签名回 0 字节，
         * v5 三头再补上旧族头仍然 0 字节。站方对这两族的放行按时间翻转，所以两条都得留着，
         * 不是二选一；哪一条先问由 ContentRepository 按上一次实际给结果的那条排。
         */
        private var playerSigner: Signer?=null

        @Synchronized
        fun playerSigner(clock: () -> Long, values: Map<String,String>): Signer =
            playerSigner ?: Signer(clock,values,mobileV5 = false).also { playerSigner=it }
    }

    private val cdid=UUID.randomUUID().toString()
    private var ready: Profile?=null

    /** 服务端不认这份匿名身份时丢掉它：下一次 [profile] 会重新注册一份，新的 cdid 也一起换掉。 */
    @Synchronized internal fun invalidate() { ready=null }

    /** 合并并发注册：第一个成功的身份就是之后所有仓库、所有剧集共用的身份。 */
    @Synchronized internal fun profile(http: OkHttpClient): Profile {
        ready?.let { return it }
        if(Thread.currentThread().isInterrupted) throw InterruptedIOException("播放请求已取消")
        val device=try {
            register(http) ?: throw PlaybackDeviceRegistrationException()
        } catch (error: InterruptedIOException) { throw error
        } catch (error: IOException) { throw PlaybackDeviceRegistrationException(error) }
        // 平台拒注册时会给 0 或空串；这样的身份拿去请求播放同样只会换回空响应。
        val validId=Regex("[1-9][0-9]{0,29}")
        if(!validId.matches(device.deviceId) || !validId.matches(device.installId)) throw PlaybackDeviceRegistrationException()
        if(Thread.currentThread().isInterrupted) throw InterruptedIOException("播放请求已取消")
        return Profile(
            VendorConstants.device + mapOf(
                "device_id" to device.deviceId,
                "iid" to device.installId,
                "cdid" to cdid,
            ),
            // 只回写注册下发的那几个 Cookie；账号 Cookie 不能混进匿名播放身份。
            device.cookies
                .filterKeys { it in setOf("install_id","ttreq","store-region","store-region-src") }
                .entries.joinToString("; ") { (name,value) -> "$name=$value" }
        ).also { ready=it }
    }
}
