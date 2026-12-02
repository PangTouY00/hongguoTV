package com.hongguotv.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * 取播放信息的请求必须带**真**签名头，而且两族都得发得出。
 *
 * 2026-11-05 实测：同一台设备、同一个接口，不带签名的请求一律 `HTTP 200 + 0 字节`，
 * 带签名的请求回 `code 0` + 完整播放模型；换域名、换 UA、换出口 IP、补参数都不改变这一点。
 *
 * 签名头族不是二选一，站方的放行按时间整段翻转（同一份新注册身份、同一个域名、同一份参数，
 * 只换签名头族的四路对照）：
 *   2026-11-23：`x-khronos` + `x-helios` + `x-medusa` 回 22070 字节完整模型，
 *               `x-argus` + `x-ladon` + `x-gorgon` + `x-khronos` 回 0 字节，不签名回 0 字节。
 *   2026-12-02 晚（tools/probes/PlaybackSignatureProbe.kt）：旧族回 23067 字节完整模型，
 *               v5 三头、不签名、v5 三头再补 argus/ladon 全部 0 字节。
 * 两次都把当时那一次观察当成了固定规律。这里锁的是两族各自的请求形态都成立、都不带第三条路
 * （x-gorgon 与「占位 argus」一律不发），以及先问的那一族回空时另一族确实按它自己的形态发出去。
 */
class PlaybackRequestSignatureTest {
    private val tabPath = "/reading/bookapi/video_tab/multi_video_model/v1/"
    private val legacyPath = "/novel/player/multi_video_model/v1/"
    private val v5Headers = listOf("x-khronos", "x-helios", "x-medusa")
    // 旧族形态照 2026-12-02 实测给数据的那一路：PlayerSigner 真算的 argus/ladon + khronos + 请求票据。
    private val playerHeaders = listOf("x-khronos", "x-argus", "x-ladon", "x-ss-req-ticket")
    // 两族都不带这三条：x-gorgon 是占位签名时代的头，medusa/helios 只属于 v5 那一族。
    private val neverSent = listOf("x-gorgon")

    private fun row(url: String, quality: Int, height: Int) = JSONObject()
        .put("main_url", url)
        .put("video_meta", JSONObject().put("definition", "${quality}p").put("codec_type", "h264")
            .put("vwidth", quality).put("vheight", height))
        .put("encrypt_info", JSONObject().put("encrypt", false))

    private fun tabPayload(id: String) = JSONObject()
        .put("code", 0).put("message", "SUCCESS")
        .put("data", JSONObject().put("video_model_data", JSONObject().put(id,
            JSONObject().put("video_model", JSONObject().put("video_list", JSONArray().put(row("https://example.com/signed", 720, 1280)))))))
        .toString()

    private fun legacyPayload(id: String) = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put(id, JSONObject().put("video_model",
            JSONObject().put("video_list", JSONArray().put(row("https://example.com/legacy", 480, 854))))))
        .toString()

    private fun repository(respond: (Request) -> String) = ContentRepository(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(respond(request).toResponseBody("application/json; charset=utf-8".toMediaType())).build()
        }.build(),
        System::currentTimeMillis,
        // 播放身份固定成注册结果，测试不真的去打设备注册接口。
        PlaybackDeviceSession { DeviceRegister.Registered("333", "444") }
    )

    /** 先问的那一族（默认旧族）在最健康的入口上直接给结果时，它带的必须是这一族自己的真签名头。 */
    @Test fun tabRequestCarriesSignatureHeadersAndTheRegisteredIdentity() {
        val requests = mutableListOf<Request>()
        val repository = repository { request ->
            requests += request
            if (request.url.encodedPath == tabPath) tabPayload("123") else "{}"
        }
        assertEquals("https://example.com/signed", repository.legacyStreamLadder("123").renditions.single().url)

        val tab = requests.single { it.url.encodedPath == tabPath }
        for (name in playerHeaders) assertNotNull("播放取址缺少签名头 $name", tab.header(name))
        for (name in listOf("x-helios", "x-medusa")) assertNull("旧族形态不该带 v5 的 $name", tab.header(name))
        for (name in neverSent) assertNull("播放取址带了不该发的签名头 $name", tab.header(name))
        // x-khronos 是秒级时间戳，与 URL 的 _rticket 同源（票据与时间戳必须成对，服务端按这一对核对）。
        val khronos = tab.header("x-khronos")!!.toLong()
        assertTrue(khronos > 0)
        assertEquals("x-khronos 与 _rticket 不同源", khronos, tab.url.queryParameter("_rticket")!!.toLong() / 1000)
        assertEquals(tab.header("x-ss-req-ticket"), tab.url.queryParameter("_rticket"))
        // argus 是真签名（内含 device_id、license 与随机字段），不是 base64(时间戳) 那种占位值。
        val argus = tab.header("x-argus")!!
        assertTrue("x-argus 不像真签名", argus.length > 40)
        assertTrue("x-argus 解不开", runCatching { java.util.Base64.getDecoder().decode(argus) }.isSuccess)
        assertEquals("333", tab.url.queryParameter("device_id"))
        assertEquals("444", tab.url.queryParameter("iid"))
        assertEquals("123", tab.url.queryParameter("video_id"))
        assertEquals("1024", tab.url.queryParameter("video_platform"))
        assertEquals("1", tab.url.queryParameter("device_level"))
        // 官方取播放信息的请求不带 ts，只带 _rticket（主仓库的播放签名同此）。
        assertNull(tab.url.queryParameter("ts"))
        assertNotNull(tab.url.queryParameter("_rticket"))
    }

    /** 先问的那一族回空时，另一族必须按它自己的形态发出去——三条 v5 头都在，旧族头一个都不带。 */
    @Test fun theOtherFamilyIsAskedWithItsOwnHeadersWhenTheFirstOneComesBackEmpty() {
        val requests = mutableListOf<Request>()
        val repository = repository { request ->
            requests += request
            when {
                request.url.encodedPath != tabPath -> "{}"
                // 只有带 medusa 的那一族给结果，逼出「换族」这一步。
                request.header("x-medusa") != null -> tabPayload("123")
                else -> ""
            }
        }
        assertEquals("https://example.com/signed", repository.legacyStreamLadder("123").renditions.single().url)

        val switched = requests.filter { it.url.encodedPath == tabPath && it.header("x-medusa") != null }
        assertEquals("换族之后该只有一条 v5 形态的请求：${requests.map { it.url.encodedPath }}", 1, switched.size)
        val tab = switched.single()
        for (name in v5Headers) assertNotNull("换到 v5 形态后缺少签名头 $name", tab.header(name))
        for (name in listOf("x-argus", "x-ladon")) assertNull("v5 形态不该带旧族的 $name", tab.header(name))
        for (name in neverSent) assertNull("播放取址带了不该发的签名头 $name", tab.header(name))
        val medusa = tab.header("x-medusa")!!
        assertTrue("x-medusa 不像真签名", medusa.length > 40)
        assertTrue("x-medusa 解不开", runCatching { java.util.Base64.getDecoder().decode(medusa) }.isSuccess)
        assertEquals("333", tab.url.queryParameter("device_id"))
    }

    @Test fun tabRequestSendsOnlyTheOfficialParameterSet() {
        val requests = mutableListOf<Request>()
        val repository = repository { request ->
            requests += request
            if (request.url.encodedPath == tabPath) tabPayload("123") else "{}"
        }
        repository.legacyStreamLadder("123")
        val tab = requests.single { it.url.encodedPath == tabPath }
        // from_video_id 是官方 GetVideoModelRequest 里的字段，只取一集时留空也要带上；其余参数一律非空。
        assertTrue(tab.url.queryParameterNames.contains("from_video_id"))
        assertTrue(tab.url.queryParameterNames.filter { it != "from_video_id" }.all { tab.url.queryParameter(it)?.isNotEmpty() == true })
    }

    @Test fun legacyPlaybackModelRequestIsSignedWithItsBody() {
        val requests = mutableListOf<Request>()
        val repository = repository { request ->
            requests += request
            if (request.url.encodedPath == tabPath) """{"code":100103,"message":"PARAM_INVALID"}""" else legacyPayload("123")
        }
        assertEquals("https://example.com/legacy", repository.legacyStreamLadder("123").renditions.single().url)

        val legacy = requests.single { it.url.encodedPath == legacyPath }
        for (name in v5Headers) assertNotNull("旧播放接口缺少签名头 $name", legacy.header(name))
        for (name in listOf("x-argus", "x-ladon")) assertNull("旧播放接口带了不该发的签名头 $name", legacy.header(name))
        for (name in neverSent) assertNull("旧播放接口带了不该发的签名头 $name", legacy.header(name))
        // POST 的 body 参与签名：x-ss-stub 是 body 的 MD5。
        assertNotNull(legacy.header("x-ss-stub"))
        // 大写十六进制（设备注册那条用的也是大写）：小写的那一份服务端按没给处理。
        assertTrue(legacy.header("x-ss-stub")!!.all { it.isDigit() || it in 'A'..'F' })
        assertNotNull(legacy.body)
    }

    /** 每一轮取址都要重新签名：同一份签名重放第二次还是会被拒。 */
    @Test fun eachAddressRoundReSignsTheRequest() {
        val tabArgus = mutableListOf<String?>()
        val repository = repository { request ->
            if (request.url.encodedPath == tabPath) {
                tabArgus += request.header("x-argus"); tabPayload("123")
            } else "{}"
        }
        repository.legacyStreamLadder("123", fresh = true)
        repository.legacyStreamLadder("123", fresh = true)
        assertEquals(2, tabArgus.size)
        assertNotEquals("两轮取址用的是同一份签名", tabArgus[0], tabArgus[1])
    }
}
