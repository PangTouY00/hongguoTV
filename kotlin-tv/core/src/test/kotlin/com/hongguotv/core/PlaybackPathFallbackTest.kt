// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 取址顺序（2026-12-02 起）：先 v5 那三条写法（`player/v1` → `preload/v1` → `multi_video_model/v1/`），
 * 它给不出结果才按健康度轮换 video_tab 三条入口、回空的那条冷却 30 秒。
 *
 * 线上对照（2026-12-02，同一台 Android 手机、同一份新注册匿名身份、同一集号）：
 * `GET video_tab` 三条入口、新旧版本号、新旧 UA、带不带 Cookie 全部 `HTTP 200 + 0 字节`；
 * 同一次对照里 v5 的 `player/v1` 与挂在 reading.snssdk.com 的 `preload/v1` 每次都回 code=0 与五档。
 * 顺序反过来（video_tab 在前）时，每次取址要先付三条空请求和一整轮身份配额——装机日志
 * 2026-12-02 15:42 那一段就是这个形状：三条入口全空、接着 v5 也空，整集播不出来。
 *
 * 这里锁的是：v5 先问、它成功时不多花一次 video_tab 请求；v5 三条写法都空时三条入口各试一次、
 * 不重复撞同一条；以及匿名全被拒时报「需要登录」。
 */
class PlaybackPathFallbackTest {
    private val primaryPath = "/novel/player/multi_video_model/player/v1"
    private val preloadPath = MobilePlayback.PRELOAD_PATH
    private val fallbackPath = "/novel/player/multi_video_model/v1/"
    private val legacyPath = "/novel/player/multi_video_model/v1/"
    private val tabPath = "/reading/bookapi/video_tab/multi_video_model/v1/"
    private val tabHosts = PlayRetryPlan.hosts

    /** v5 那条接口的响应形状：data 的键直接就是 video_id，模型带内联五档。 */
    private fun model(id: String, codec: String = "h264"): String {
        val rows = JSONArray()
        for (definition in listOf("360p", "480p", "720p")) {
            rows.put(JSONObject()
                .put("main_url", "https://example.com/$definition")
                .put("video_meta", JSONObject().put("definition", definition).put("codec_type", codec)
                    .put("vwidth", 720).put("vheight", 1280))
                .put("encrypt_info", JSONObject().put("encrypt", false)))
        }
        return JSONObject().put("code", 0)
            .put("data", JSONObject().put(id, JSONObject().put("video_model", JSONObject().put("video_list", rows))))
            .toString()
    }

    private fun tabPayload(id: String): String = JSONObject().put("code", 0)
        .put("data", JSONObject().put("video_model_data", JSONObject().put(id, JSONObject().put("video_model",
            JSONObject().put("video_list", JSONArray().put(JSONObject()
                .put("main_url", "https://example.com/tab")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "h264")
                    .put("vwidth", 720).put("vheight", 1280))
                .put("encrypt_info", JSONObject().put("encrypt", false))))))))
        .toString()

    private fun respond(request: okhttp3.Request, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType())).build()

    /** 按 path 给响应；tabPath 的响应再按域名区分，用来观察轮换顺序。 */
    private fun repositoryOf(bodies: Map<String, String> = emptyMap(), byHost: Map<String, String> = emptyMap(),
                            seen: MutableList<String>, attempts: MutableList<String> = mutableListOf()): ContentRepository =
        ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                seen += if (path == tabPath) "$tabPath@${request.url.host}" else path
                val body = if (path == tabPath && request.url.host in byHost) byHost.getValue(request.url.host)
                    else bodies[path] ?: "{}"
                respond(request, body)
            }.build(),
            System::currentTimeMillis,
            PlaybackDeviceSession { DeviceRegister.Registered("1001", "2001") },
            onPlaybackAttempt = { attempts += it },
        )

    /** v5 第一条写法给得出清晰度时，不该再多问任何一条 video_tab。 */
    @Test fun v5PrimaryIsAskedFirstAndTabHostsAreNotAskedAtAll() {
        val seen = mutableListOf<String>()
        val repository = repositoryOf(mapOf(primaryPath to model("123")), seen = seen)
        val ladder = repository.streamLadder("123")
        assertEquals("https://example.com/720p", ladder.renditions.maxByOrNull { it.quality }!!.url)
        assertEquals("v5 成功时不该再问 video_tab：$seen", listOf(primaryPath), seen)
    }

    /** 当前写法回空时当场换 preload 那条（站方 App 自己在用的写法），换到哪一条要写进日志。 */
    @Test fun v5PrimaryEmptySwitchesToThePreloadRoute() {
        val seen = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val repository = repositoryOf(
            mapOf(primaryPath to "", preloadPath to model("123")), seen = seen, attempts = attempts,
        )
        val ladder = repository.streamLadder("123")
        assertEquals("https://example.com/720p", ladder.renditions.maxByOrNull { it.quality }!!.url)
        assertEquals("两条 v5 写法之间只换了写法：$seen", listOf(primaryPath, preloadPath), seen)
        assertTrue("换写法这件事没有写进日志：$attempts", attempts.any { it.contains("换 $preloadPath") })
    }

    /** v5 三条写法都不给结果，才轮到 video_tab 三条入口按顺序各试一次，不重复撞同一条。 */
    @Test fun allV5RoutesEmptyThenTabHostsRotateOnceEach() {
        val seen = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val repository = repositoryOf(
            bodies = linkedMapOf(primaryPath to "", preloadPath to "", fallbackPath to ""),
            byHost = mapOf(tabHosts.first() to "", tabHosts[1] to "", tabHosts.last() to tabPayload("123")),
            seen = seen, attempts = attempts,
        )
        val ladder = repository.streamLadder("123")
        assertEquals("https://example.com/tab", ladder.renditions.single().url)
        assertEquals("v5 三条写法之后，三条入口该按顺序各试一次：$seen",
            listOf(primaryPath, preloadPath, fallbackPath) + tabHosts.map { "$tabPath@$it" }, seen)
        assertTrue("换域名这件事没有写进日志：$attempts",
            attempts.any { it.contains("video_tab ${PlayRetryPlan.tag(tabHosts.first())} 失败") })
    }

    /** 未登录时所有接口一律回空：该报「需要登录」，不是「暂时取不到」。 */
    @Test fun anonymousRejectionReportsLoginRequired() {
        val seen = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val repository = repositoryOf(linkedMapOf(
            tabPath to "", primaryPath to "", preloadPath to "", fallbackPath to "", legacyPath to "",
        ), seen = seen, attempts = attempts)
        val problem = runCatching { repository.streamLadder("123") }.exceptionOrNull()
        assertTrue("匿名全被拒时应该报需要登录：$problem / $attempts",
            generateSequence(problem) { it.cause }.any { it is PlaybackLoginRequiredException })
    }
}
