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
 * 取址顺序（2026-12-02 晚起）：先问 `GET video_tab`，签名头族先问上一次给结果的那一族
 * （会话内第一次默认旧族），那一族把三条入口撞空后换另一族从最健康的入口再问一遍；两族都不给
 * 结果才轮到 v5 的三条写法。业务码非 0（110001 那类）不换族——那是账号侧的拒绝，不是这一族不被放行。
 *
 * 为什么不再是「v5 永远先」：同一天上午与晚上各跑了一次四路对照（同一台 Android 手机、同一份新注册
 * 匿名身份、同一集号、同一份参数，只换签名头族），两次结果正好相反——
 *   上午：v5 的 `player/v1` 与挂在 reading.snssdk.com 的 `preload/v1` 各回 code=0 五档，
 *         `GET video_tab` 三条入口、新旧版本号、新旧 UA、带不带 Cookie 全部 HTTP 200 + 0 字节；
 *   晚上（tools/probes/PlaybackSignatureProbe.kt 与 CurrentAppProbe.kt）：
 *         `GET video_tab` 旧族回 HTTP 200 + 23067 字节完整模型，v5 三头、不签名、
 *         v5 三头再补旧族头、v5 的三条 POST 写法全部 0 字节。
 * 把任何一族硬编码成「先」，在另一半时间里就是每次取址先付一轮空请求才轮到能用的那条。
 * 顺序因此照上一次实际给结果的那条排（ContentRepository.tabFirst / preferredFamily）。
 *
 * 这里锁的是四件事：先问的那一族给结果时不多花一次请求；先问的那一族回空时同一条入口上紧跟着换
 * 另一族（换的是签名头族，不是域名）；两族都空时才问 v5，并且下一次取址就从给结果的那条开始；
 * 以及匿名全被拒时报「需要登录」。
 */
class PlaybackPathFallbackTest {
    private val primaryPath = "/novel/player/multi_video_model/player/v1"
    private val preloadPath = MobilePlayback.PRELOAD_PATH
    private val fallbackPath = "/novel/player/multi_video_model/v1/"
    private val legacyPath = "/novel/player/multi_video_model/v1/"
    private val tabPath = "/reading/bookapi/video_tab/multi_video_model/v1/"
    private val tabHosts = PlayRetryPlan.hosts

    /** 一条族把三条入口撞完才换另一族（family-major）——两族都撞空时的完整请求序列。 */
    private val expectedTabPass = tabHosts.map { "$tabPath@$it#旧族" } + tabHosts.map { "$tabPath@$it#v5" }

    /** 一条请求带的是哪一族签名头，从请求本身读：v5 那族带 x-medusa，旧族不带。 */
    private fun familyOf(request: okhttp3.Request) = if (request.header("x-medusa") != null) "v5" else "旧族"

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

    /**
     * 按 path 给响应。video_tab 按域名给，并且同一域名可以给一串响应——第几次请求取第几个，
     * 取完就重复最后一个：换签名头族之后同一条入口的响应可以不一样，这正是这条接口现在唯一变量。
     */
    private fun repositoryOf(bodies: Map<String, String> = emptyMap(),
                             byHost: Map<String, List<String>> = emptyMap(),
                             seen: MutableList<String>, attempts: MutableList<String> = mutableListOf()): ContentRepository {
        val responses: Map<String, List<String>> = byHost
        val hits = mutableMapOf<String, Int>()
        // 一条族把三条入口撞完才换另一族（family-major），所以同一域名会被问两次：第一次带这一族，
        // 第二次带另一族。byHost 给的那一串按第几次请求取，取完重复最后一个。
        return ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                if (path == tabPath) seen += "$tabPath@${request.url.host}#${familyOf(request)}" else seen += path
                val scripted = responses[request.url.host]
                val body: String = if (path == tabPath && scripted != null) {
                    val index = hits.getOrDefault(request.url.host, 0)
                    hits[request.url.host] = index + 1
                    scripted.getOrElse(index) { scripted.last() }
                } else bodies[path] ?: "{}"
                respond(request, body)
            }.build(),
            System::currentTimeMillis,
            PlaybackDeviceSession { DeviceRegister.Registered("1001", "2001") },
            onPlaybackAttempt = { attempts += it },
        )
    }

    /** 2026-12-02 晚实测的形状：先问的那一族在最健康的入口上直接给五档，v5 一条都不问。 */
    @Test fun preferredFamilyOnTheHealthiestHostIsEnoughAndV5IsNotAsked() {
        val seen = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val repository = repositoryOf(
            byHost = mapOf(tabHosts.first() to listOf(tabPayload("123"))), seen = seen, attempts = attempts,
        )
        val ladder = repository.streamLadder("123")
        assertEquals("https://example.com/tab", ladder.renditions.single().url)
        assertEquals("先问的那一族给结果时不该再多问：$seen", listOf("$tabPath@${tabHosts.first()}#旧族"), seen)
        assertTrue("成功的是哪一族没有写进日志：$attempts",
            attempts.any { it.contains("取址成功") && it.contains("清晰度来自 video_tab") && it.contains("旧族签名头") })
    }

    /** 先问的那一族把三条入口都撞空时，换另一族从最健康的入口再问一遍——换的是签名头族，不是域名。 */
    @Test fun emptyFirstFamilyIsFollowedByTheOtherFamilyFromTheHealthiestHost() {
        val seen = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val repository = repositoryOf(
            byHost = linkedMapOf(
                tabHosts.first() to listOf("", tabPayload("123")),
                tabHosts[1] to listOf(""),
                tabHosts.last() to listOf(""),
            ), seen = seen, attempts = attempts,
        )
        val ladder = repository.streamLadder("123")
        assertEquals("https://example.com/tab", ladder.renditions.single().url)
        assertEquals("第二条族该重新从最健康的入口开始：$seen",
            listOf(
                "$tabPath@${tabHosts.first()}#旧族", "$tabPath@${tabHosts[1]}#旧族", "$tabPath@${tabHosts.last()}#旧族",
                "$tabPath@${tabHosts.first()}#v5",
            ), seen)
        assertTrue("第一条族回空这件事要写清楚带的是哪一族：$attempts",
            attempts.any { it.contains("video_tab ${PlayRetryPlan.tag(tabHosts.first())} 失败") && it.contains("旧族签名头") })
    }

    /** 两族把三条入口都撞完才轮到 v5；v5 给结果之后，下一次取址就从 v5 开始，不再重复撞空的那条路。 */
    @Test fun bothFamiliesEmptyFallsThroughToV5AndTheNextAddressStartsThere() {
        val seen = mutableListOf<String>()
        val repository = repositoryOf(
            bodies = linkedMapOf(primaryPath to model("123")),
            byHost = tabHosts.associateWith { listOf("") },
            seen = seen,
        )
        val expectedFirstPass = expectedTabPass + listOf(primaryPath)
        val first = repository.streamLadder("123")
        assertEquals("https://example.com/720p", first.renditions.maxByOrNull { it.quality }!!.url)
        assertEquals("两族都空之后才该问 v5：$seen", expectedFirstPass, seen)

        // 第二次取址：上一次是 v5 给的结果，该先问它，一次就成。
        val second = repository.streamLadder("123", fresh = true)
        assertEquals("https://example.com/720p", second.renditions.maxByOrNull { it.quality }!!.url)
        assertEquals("记住了上一次给结果的那条路之后不该再撞空：$seen",
            expectedFirstPass + listOf(primaryPath), seen)
    }

    /** v5 内部换写法这件事照旧：当前写法回空时当场换站方 App 自己在用的 preload 那条，并写进日志。 */
    @Test fun v5RoutesSwitchBetweenTheirOwnForms() {
        val seen = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val repository = repositoryOf(
            bodies = linkedMapOf(primaryPath to "", preloadPath to model("123")),
            byHost = tabHosts.associateWith { listOf("") }, seen = seen, attempts = attempts,
        )
        val ladder = repository.streamLadder("123")
        assertEquals("https://example.com/720p", ladder.renditions.maxByOrNull { it.quality }!!.url)
        assertEquals("两条 v5 写法之间只换了写法：$seen",
            expectedTabPass + listOf(primaryPath, preloadPath), seen)
        assertTrue("换写法这件事没有写进日志：$attempts", attempts.any { it.contains("换 $preloadPath") })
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
