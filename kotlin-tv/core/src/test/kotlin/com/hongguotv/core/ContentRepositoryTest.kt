package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ContentRepositoryTest {
    @Test fun inlinePlaybackModelUsesItsOwnMetadataAndKeyWithoutFallbackRequest() {
        val requests=mutableListOf<Request>()
        // Synthetic obfuscation fixture for 000102030405060708090a0b0c0d0e0f.
        val spade="08AThlTBE4hbwRyKVMYciFXFEopa2hKjW9oToVrdE6NZ3yRftNQ5Xkc="
        val meta=JSONObject().put("definition","720p").put("codec_type","h264").put("vwidth",720).put("vheight",1280)
        val row=JSONObject().put("main_url","https://example.com/inline").put("video_meta",meta)
            .put("encrypt_info",JSONObject().put("encrypt",true).put("spade_a",spade))
        val repo=repository { request ->
            requests+=request
            check(request.url.host!="example.com")
            JSONObject().put("data",JSONObject().put("123",JSONObject().put("video_model",
                JSONObject().put("video_list",JSONArray().put(row)).put("fallback_api","https://example.com/fallback")))).toString()
        }
        val tier=repo.legacyStreamLadder("123").renditions.single()
        assertEquals(1,requests.count { it.url.encodedPath=="/novel/player/multi_video_model/v1/" })
        assertEquals("https://example.com/inline",tier.url)
        assertEquals(720,tier.quality);assertEquals(1280,tier.height)
        assertArrayEquals(ByteArray(16) { it.toByte() },tier.key)
    }
    @Test fun unusableInlineEncryptedOrUnsupportedEntriesKeepLegacyFallback() {
        for(encryption in listOf(JSONObject().put("encrypt",true),JSONObject().put("encrypt",true).put("spade_a","broken"))) {
            var calls=0
            val repo=repository { request ->
                calls++
                if(request.url.host=="example.com") """{"video_info":{"data":{"video_list":{"v":{"quality_desc":"480p","codec_type":"h264","main_url":"https://example.com/valid"}}}}}"""
                else JSONObject().put("data",JSONObject().put("123",JSONObject().put("video_model",JSONObject()
                    .put("video_list",JSONArray().put(JSONObject().put("main_url","https://example.com/encrypted")
                        .put("video_meta",JSONObject().put("definition","720p").put("codec_type","h264").put("vwidth",720).put("vheight",1280)).put("encrypt_info",encryption)))
                    .put("fallback_api","https://example.com/fallback")))).toString()
            }
            assertEquals("https://example.com/valid",repo.legacyStreamLadder("123").renditions.single().url)
            // 新接口那次由上面的拦截器直接挡掉、不计入 respond；这里是旧接口一次 + 降级地址一次
            assertEquals(2,calls)
        }
    }
    @Test fun allSearchUsesPublicJsonEndpointAndKeepsBothContentTypes() {
        var calls=0
        val repo=repository { request ->
            calls++
            assertEquals("hongguoduanju.com",request.url.host)
            assertEquals("/api/search/result",request.url.encodedPath)
            assertEquals("大佬",request.url.queryParameter("query"))
            assertEquals("2",request.url.queryParameter("page"))
            assertNull(request.url.queryParameter("tab_type"))
            assertNull(request.header("x-gorgon"))
            """{"pageNum":2,"hasMore":true,"searchList":[{"video_data":{"series_id":"123","series_title":"真人短剧","episode_cnt":80}},{"video_data":{"series_id":"456","series_title":"动画漫剧","episode_cnt":100}}]}"""
        }
        val page=repo.searchAll("大佬",2)
        assertEquals(listOf("123","456"),page.items.map { it.id })
        assertEquals(1,calls)
        assertTrue(page.hasMore)
    }

    @Test fun jsonSearchHandlesLastPageEmptyResultsAndChangedResponses() {
        assertFalse(repository { """{"pageNum":2,"totalPages":2,"searchList":[{"video_data":{"series_id":"1","series_title":"最后一页"}}]}""" }.searchAll("测试",2).hasMore)
        val empty=repository { """{"pageNum":1,"totalPages":0,"hasMore":false,"searchList":[]}""" }.searchAll("无结果")
        assertTrue(empty.items.isEmpty());assertFalse(empty.hasMore)
        assertThrows(IOException::class.java) { repository { "<html>client rendered page</html>" }.searchAll("测试") }
        assertThrows(IOException::class.java) { repository { """{"pageNum":1,"searchList":[]}""" }.searchAll("测试",2) }
        assertThrows(IOException::class.java) { repository { """{"code":"search_verification_required"}""" }.searchAll("测试") }
    }

    @Test fun allSearchDoesNotTurnNetworkFailureIntoEmptyResults() {
        val repo=repository { throw IOException("offline") }
        assertThrows(IOException::class.java) { repo.searchAll("大佬") }
    }

    @Test fun playbackUsesRegisteredIdentifiersAndKeepsThemAcrossEpisodes() {
        val requests=mutableListOf<Request>()
        val repo=repository { request ->
            requests+=request
            """{"Code":110001}"""
        }
        repeat(2) {
            val error=assertThrows(IOException::class.java) { repo.legacyStreamLadder("123") }
            assertTrue(error.message.orEmpty().contains("110001"))
        }
        for(request in requests) {
            // 播放取址要的是 v5 那一族真签名（四路对照见 PlaybackRequestSignatureTest 的类注释）。
            for(header in listOf("x-khronos","x-helios","x-medusa")) assertNotNull(request.header(header))
            // 旧族 argus/ladon/gorgon 一律不发：实测带它们的那一路回 HTTP 200 + 0 字节。
            for(header in listOf("x-argus","x-ladon","x-gorgon")) assertNull(request.header(header))
            // GET video_tab 用 App 的 UA，POST 那条用播放器 UA——两条各自实测给数据的那一路。
            val expectedUa=if(request.url.encodedPath.contains("video_tab")) VendorConstants.APP_UA else VendorConstants.PLAYER_UA
            assertEquals(expectedUa,request.header("User-Agent"))
            for(key in listOf("iid","device_id")) {
                val value=request.url.queryParameter(key)!!
                // 播放只认注册下发的身份，不再自己编 19 位随机数字。
                assertEquals(if(key=="iid") "444" else "333",value)
                assertNotEquals(VendorConstants.device[key],value)
                assertEquals(requests.first().url.queryParameter(key),value)
            }
            assertEquals(requests.first().url.queryParameter("cdid"),request.url.queryParameter("cdid"))
        }
        // 只有旧接口那条带正文（video_tab 是 GET）；正文里必须是这一集的号。
        assertTrue("取址该在兜底时走一次旧接口：${requests.map { it.method }}", requests.any { it.method == "POST" })
        requests.filter { it.method == "POST" }.forEach { request ->
            val body=okio.Buffer()
            request.body!!.writeTo(body)
            assertEquals("123",JSONObject(body.readUtf8()).getJSONObject("mixed_video_id_map").getJSONArray("1004").getString(0))
        }
    }

    @Test fun emptyPlaybackResponseReportsActionableError() {
        // 真实形态：未登录时三条入口一律回 0 字节正文（2026-11-23 三条域名各试一次，全部 HTTP 200 + 0 字节）。
        // 这时可操作的那句话是「去登录」，不是「稍后重试」。共用的 repository() 辅助把 video_tab 固定成
        // 100103，那是「这条接口拒绝」的形态、不是这里的形态，所以单独搭一个三条入口全空的。
        val empty=ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("".toResponseBody()).build()
            }.build(),
            System::currentTimeMillis,
            PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
        )
        assertThrows(PlaybackLoginRequiredException::class.java) { empty.stream("123") }
        // 正文非空、也读得出结构，但里面没有这一集的模型时，说的是「没有给出可用的播放模型」，
        // 不冒充登录问题——那是空正文／业务码那一类才说的话。
        // 这条也要单独搭：共用的 repository() 辅助把 video_tab 固定成 100103，那是「这条接口拒绝」
        // 的形态。取址第一条路现在是 video_tab，用它搭出来的最终说法会是那句拒绝，不是这里的形态。
        val noModel=ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"code":0,"data":{}}""".toResponseBody()).build()
            }.build(),
            System::currentTimeMillis,
            PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
        )
        val garbled=assertThrows(IOException::class.java) { noModel.stream("123") }
        assertTrue(garbled.message.orEmpty().contains("播放模型"))
    }

    private fun streamRepository(vararg variants: Triple<Int,String,String>) = repository { request ->
        if(request.url.host=="example.com") {
            val rows=JSONObject()
            variants.forEachIndexed { index,(height,codec,url) -> rows.put("video_$index",JSONObject().put("vheight",height).put("codec_type",codec).put("main_url",url)) }
            JSONObject().put("video_info",JSONObject().put("data",JSONObject().put("video_list",rows))).toString()
        } else """{"data":{"123":{"video_model":{"fallback_api":"https://example.com/stream"}}}}"""
    }

    @Test fun incompatibleByteVc2DoesNotBecomeAudioOnlyPlayback() {
        val repo=streamRepository(Triple(720,"bytevc2","https://example.com/unsupported"),Triple(1080,"bytevc1","https://example.com/hevc"))
        val result=repo.stream("123",720)
        assertEquals("https://example.com/hevc",result.url)
        assertEquals("1080P（兼容资源）",result.quality)
    }

    @Test fun compatibleLowerQualityWinsBeforeHigherResolutionFallback() {
        val repo=streamRepository(Triple(720,"bytevc2","https://example.com/unsupported"),Triple(480,"h264","https://example.com/avc"),Triple(1080,"bytevc1","https://example.com/hevc"))
        assertEquals("480P",repo.stream("123",720).quality)
    }

    @Test fun entirelyIncompatibleSourceFailsBeforeStartingAudio() {
        val repo=streamRepository(Triple(720,"ByteVC2","https://example.com/unsupported"),Triple(480,"bvc2","https://example.com/unsupported2"))
        assertThrows(IOException::class.java) { repo.stream("123",720) }
    }

    @Test fun legacyMissingCodecLabelKeepsQualityLimit() {
        val repo=streamRepository(Triple(720,"","https://example.com/legacy"),Triple(1080,"bytevc1","https://example.com/hevc"))
        assertEquals("720P",repo.stream("123",720).quality)
    }

    @Test fun capabilityPredicateReordersButNeverDropsTiers() {
        val repo=streamRepository(Triple(1080,"bytevc1","https://example.com/hevc"),Triple(480,"h264","https://example.com/avc"))
        // 只有 h264 那一档真解败过：先试没败过的，但谁都不被预先排除。
        val info=repo.stream("123",1080) { it.codec=="h264" }
        assertEquals("1080P",info.quality); assertEquals("https://example.com/hevc",info.url)
    }

    @Test fun everyTierHavingFailedStillGivesTheBestOne() {
        val repo=streamRepository(Triple(1080,"bytevc1","https://example.com/hevc"),Triple(480,"h264","https://example.com/avc"))
        val info=repo.stream("123",1080) { true }
        assertEquals("1080P",info.quality); assertEquals("https://example.com/hevc",info.url)
    }

    @Test fun streamLadderCarriesCodedDimensionsAndCodecs() {
        val repo=repository { request ->
            if(request.url.host=="example.com") {
                val rows=JSONObject()
                    .put("video_0",JSONObject().put("quality_desc","1080p").put("codec_type","h264").put("vwidth",1080).put("vheight",1920).put("main_url","https://example.com/portrait"))
                    .put("video_1",JSONObject().put("quality_desc","540p").put("codec_type","h264").put("vwidth",540).put("vheight",960).put("main_url","https://example.com/small"))
                JSONObject().put("video_info",JSONObject().put("data",JSONObject().put("video_list",rows))).toString()
            } else """{"data":{"123":{"video_model":{"fallback_api":"https://example.com/stream"}}}}"""
        }
        val ladder=repo.legacyStreamLadder("123")
        val portrait=ladder.renditions.first { it.url.endsWith("/portrait") }
        assertEquals("h264",portrait.codec); assertEquals(1080,portrait.width); assertEquals(1920,portrait.height)
        // 竖屏 1080×1920 不再被静态判定排除：没有失败记录时它照旧是首选那一档。
        assertEquals(1080,ladder.select(1080)!!.quality)
        // 反过来把小档标成解败过，也只是排到后面，最高档不会被丢掉。
        assertEquals(1080,ladder.select(1080) { !(it.width==1080 && it.height==1920) }!!.quality)
    }

    /**
     * 2026-11-27 起站方官网详情页的 `vid_list` 只剩几条 `v1_` 混淆串，同一页的 `episode_cnt` 仍是 300。
     * 分集要退回站方 App 的目录接口，元信息仍来自官网详情页，不能让整部剧直接报「分集数据异常」。
     */
    @Test fun detailFallsBackToAppDirectoryWhenWebVidListIsObfuscated() {
        val requested=mutableListOf<Pair<String,String>>()
        val repo=repository { request ->
            requested+=request.url.host to request.url.encodedPath
            when(request.url.encodedPath) {
                // 详情页那份数据在真实页面里是嵌在 `_ROUTER_DATA` 里的，解析按这个标记取。
                "/detail" -> "window._ROUTER_DATA=" + JSONObject().put("loaderData",JSONObject().put("detail_page",JSONObject().put("seriesDetail",
                    JSONObject().put("series_id","7701226234214108185").put("series_name","聚宝仙盆之杂灵根才是真BOSS第十五季")
                        .put("series_cover","https:\\u002F\\u002Fexample.com/c.jpg").put("series_intro","简介").put("episode_cnt",300)
                        .put("vid_list",JSONArray().put("v1_QMelE5ysHOf0nDNPVKvRGd5V1fk").put("v1_2kYKQ8wRy8iAqZ1H7nGmQ4bZ0Jc")
                            .put("v1_7mPQ2nVbK0hGxT9sLdRfW3yUeCv"))))).toString()
                "/reading/bookapi/directory/all_items/v/" -> JSONObject().put("code",0).put("message","SUCCESS")
                    .put("data",JSONObject().put("item_data_list",JSONArray()
                        .put(JSONObject().put("item_id","7701227778389068824")).put(JSONObject().put("item_id","7701227781400579096")))).toString()
                else -> error("未预期的请求 ${request.url.encodedPath}")
            }
        }
        val detail=repo.detail("7701226234214108185")
        assertEquals(listOf("7701227778389068824","7701227781400579096"),detail.episodes)
        // 剧名、封面这些还是从官网详情页读出来的，回退不换成另一套元信息。
        assertEquals("聚宝仙盆之杂灵根才是真BOSS第十五季",detail.series.title)
        assertTrue(requested.any { it.first.endsWith("fqnovel.com") && it.second=="/reading/bookapi/directory/all_items/v/" })
    }

    /** 目录接口也给出非纯数字 id 时不硬接，照旧报「分集数据异常」，不要把混淆串当成可播的集。 */
    @Test fun detailKeepsRefusingEpisodesWhenNeitherSourceGivesNumericIds() {
        val repo=repository { request ->
            if(request.url.encodedPath=="/detail") "window._ROUTER_DATA=" + JSONObject().put("loaderData",JSONObject().put("detail_page",
                JSONObject().put("seriesDetail",JSONObject().put("series_id","123").put("series_name","测试剧")
                    .put("vid_list",JSONArray().put("v1_abc"))))).toString()
            else JSONObject().put("code",0).put("data",JSONObject().put("item_data_list",
                JSONArray().put(JSONObject().put("item_id","v1_abc")))).toString()
        }
        assertEquals("分集数据异常",assertThrows(IOException::class.java){ repo.detail("123") }.message)
    }

    /**
     * 2026-12-16 起站方详情页与播放器页都换成了客户端渲染：未登录抓取只回一份 72KB 的 `_$jsvmprt` 反爬挑战页，
     * 没有 `_ROUTER_DATA`。这时候片名、简介、标签、海报要走站方 App 自己在用的书籍详情接口，
     * 分集继续走目录接口，界面上才不会再出现「暂时无法加载」加「页面没有内容数据」。
     */
    @Test fun detailUsesAppEndpointsWhenTheWebPageIsAnAntiBotChallenge() {
        val requested=mutableListOf<String>()
        val repo=repository { request ->
            requested+=request.url.encodedPath
            when(request.url.encodedPath) {
                // 真机上这一页现在回的就是这种没有内容数据的挑战页。
                "/detail" -> "<html><head></head><body><script>var glb;(glb=\"undefined\"==typeof window?global:window)._\$jsvmprt=function(b,e,f){}</script></body></html>"
                "/reading/bookapi/detail/v/" -> JSONObject().put("code",0).put("message","SUCCESS").put("data",JSONObject()
                    .put("book_id","7704577081954274328").put("book_name","蜜梨传3").put("abstract","黛蜜梨被未婚夫退婚。")
                    .put("tags","剧情,古风").put("thumb_url","https:\\u002F\\u002Fexample.com\\u002Fposter.jpg").put("final_chapter_number",300)).toString()
                "/reading/bookapi/directory/all_items/v/" -> JSONObject().put("code",0).put("message","SUCCESS")
                    .put("data",JSONObject().put("item_data_list",JSONArray()
                        .put(JSONObject().put("item_id","7701227778389068824")).put(JSONObject().put("item_id","7701227781400579096")))).toString()
                else -> error("未预期的请求 ${request.url.encodedPath}")
            }
        }
        val detail=repo.detail("7704577081954274328")
        assertEquals(listOf("7701227778389068824","7701227781400579096"),detail.episodes)
        assertEquals("蜜梨传3",detail.series.title)
        assertEquals("黛蜜梨被未婚夫退婚。",detail.series.description)
        assertEquals("剧情 · 古风",detail.series.tags)
        assertEquals("https://example.com/poster.jpg",detail.series.cover)
        // 集数按目录接口真实给出的条数写，不照书籍详情接口自称的那个数字报。
        assertEquals("全 2 集",detail.series.badge)
        // 被挡住的那一页排在后面：先取能用的那两个接口，不为一页注定失败的 HTML 先等一次。
        assertFalse(requested.contains("/detail"))
    }

    /** 书籍详情接口哪天不再给这部剧供数时，旧的网页详情页仍然照旧能用，不要把回退路径一起关掉。 */
    @Test fun detailFallsBackToTheWebPageWhenTheAppBookEndpointRejectsTheTitle() {
        val repo=repository { request ->
            when(request.url.encodedPath) {
                "/reading/bookapi/detail/v/" -> JSONObject().put("code",101104).put("message","BOOK_NOT_EXIST_ERROR").toString()
                "/detail" -> "window._ROUTER_DATA=" + JSONObject().put("loaderData",JSONObject().put("detail_page",JSONObject().put("seriesDetail",
                    JSONObject().put("series_id","7701226234214108185").put("series_name","聚宝仙盆之杂灵根才是真BOSS第十五季")
                        .put("series_cover","https:\\u002F\\u002Fexample.com/c.jpg").put("series_intro","简介").put("episode_cnt",300)
                        .put("vid_list",JSONArray().put("7701227778389068824").put("7701227781400579096"))))).toString()
                else -> error("未预期的请求 ${request.url.encodedPath}")
            }
        }
        val detail=repo.detail("7701226234214108185")
        assertEquals("聚宝仙盆之杂灵根才是真BOSS第十五季",detail.series.title)
        assertEquals(listOf("7701227778389068824","7701227781400579096"),detail.episodes)
    }

    /** 未单独准备的测试一律把新接口当成不可用，让它们继续走旧接口的回退链路。 */
    private fun repository(clock: () -> Long = System::currentTimeMillis, respond: (Request) -> String) = ContentRepository(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request=chain.request()
            val body=if(request.url.encodedPath.startsWith("/reading/bookapi/video_tab/")) """{"code":100103,"message":"PARAM_INVALID"}"""
                else respond(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build(),clock,
        // 播放身份固定成注册结果，测试不真的去打设备注册接口。
        PlaybackDeviceSession { DeviceRegister.Registered("333","444") }
    )

    private fun rankPayload(page: Int = 1, totalPages: Int = 2) = JSONObject()
        .put("isSuccess",true)
        .put("rankList",JSONArray().put(JSONObject().put("seriesId","123").put("title","测试漫剧")
            .put("cover","https:\\u002F\\u002Fexample.com\\u002Fcover.jpg")
            .put("episodeCount",12).put("tags",JSONArray().put("玄幻"))))
        .put("pagination",JSONObject().put("pageNum",page).put("totalPages",totalPages))

    private fun script(name: String, args: JSONArray) =
        "<script data-fn-name=\"$name\" data-fn-args=\"${args.toString().replace("&","&amp;").replace("\"","&quot;")}\"></script>"

    private fun currentRank(payload: JSONObject) = script("mergeLoaderData",JSONArray()
        .put("rank_hot-comic-drama/page").put(JSONArray().put(JSONObject().put("key","content")
            .put("routerDataFnName","p").put("routerDataFnArgs",JSONArray().put(payload.toString())))))

    @Test fun comicRankingPreservesSourceRankHeatAndUpdateRatherThanRenumbering() {
        val payload=rankPayload(2,5)
        payload.getJSONArray("rankList").getJSONObject(0).put("rank",23).put("heatText","5746万热度")
        val repo=repository { request ->
            assertEquals("/rank/hot-comic-drama",request.url.encodedPath)
            assertEquals("2",request.url.queryParameter("page"))
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":2,"updatedText":"9月22日已更新"}}};</script>"""+currentRank(payload)
        }
        val result=repo.comicRanking(2)
        assertNotNull(result.ranking)
        assertEquals(RankPosition(23,"5746万热度"),result.ranking!!.positions["123"])
        assertEquals(5,result.ranking.totalPages)
        assertEquals("9月22日已更新",result.ranking.updatedText)
        assertTrue(result.hasMore)
        assertFalse(result.items.single().toJson().has("rank"))
    }

    @Test fun missingRankIsNotInventedAndLastPageStops() {
        val result=repository { currentRank(rankPayload(5,5)) }.comicRanking(5)
        assertNotNull(result.ranking)
        assertEquals(RankPosition(null,""),result.ranking!!.positions["123"])
        assertFalse(result.hasMore)
    }

    @Test fun renderedRankingPreservesPageTwoRankAndHeat() {
        val repo=repository {
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":2,"updatedText":"今日已更新"}}};</script>
                <article aria-labelledby="rank-title-123"><span class="pc-badge-number-example">21</span>
                <h2 id="rank-title-123">漫剧</h2><p class="pc-metrics-example"><span>5746万热度</span></p></article>
                <nav aria-label="榜单分页"><a href="/rank/hot-comic-drama">1</a><span aria-current="page">2</span><a href="/rank/hot-comic-drama?page=5">5</a></nav>"""
        }
        val result=repo.comicRanking(2)
        assertNotNull(result.ranking)
        assertEquals(RankPosition(21,"5746万热度"),result.ranking!!.positions["123"])
        assertEquals(5,result.ranking.totalPages)
        assertEquals("今日已更新",result.ranking.updatedText)
    }

    @Test fun rankingRejectsUnexpectedPageInsteadOfShowingWrongRanks() {
        val repo=repository { currentRank(rankPayload(1,5)) }
        assertThrows(IOException::class.java) { repo.comicRanking(2) }
        assertThrows(IllegalArgumentException::class.java) { repo.comicRanking(0) }
    }

    @Test
    fun rankPageRetriesTransientFailureInsteadOfFailingTheBoard() {
        // CDN 软拦截表现为超时或空响应：同页一次有界重试应恢复读取。
        var calls = 0
        val repo = repository {
            _ ->
            calls += 1
            if (calls == 1) throw java.net.SocketTimeoutException("stalled stream")
            else currentRank(rankPayload(1, 2))
        }
        val result = repo.rankPage(RankBoard.COMIC)
        assertEquals(2, calls)
        assertEquals(listOf("123"), result.items.map { it.id })
    }

    @Test
    fun rankPageSurfacesPersistentFailureAfterOneRetry() {
        var calls = 0
        val repo = repository {
            _ ->
            calls += 1
            throw java.net.SocketTimeoutException("still stalled")
        }
        assertThrows(IOException::class.java) { repo.rankPage(RankBoard.ALL) }
        assertEquals(2, calls)
    }

    @Test
    fun playerApiEmptyBodyIsRetriedBeforeReportingABrokenEpisode() {
        // 播放接口偶发 HTTP 200 空响应：同一查询有界重试即可恢复，不该把整集报成播放失败。
        val meta=JSONObject().put("definition","720p").put("codec_type","h264").put("vwidth",720).put("vheight",1280)
        val row=JSONObject().put("main_url","https://example.com/inline").put("video_meta",meta)
            .put("encrypt_info",JSONObject().put("encrypt",false))
        var calls=0
        val repo=repository { _ ->
            calls+=1
            if(calls<=2) "" else JSONObject().put("data",JSONObject().put("123",JSONObject().put("video_model",
                JSONObject().put("video_list",JSONArray().put(row))))).toString()
        }
        val ladder=repo.legacyStreamLadder("123")
        assertEquals(3,calls)
        assertEquals("https://example.com/inline",ladder.renditions.single().url)
    }

    @Test
    fun playerApiStaysEmptyAfterBoundedRetriesInsteadOfRetryingForever() {
        var calls=0
        val repo=repository { _ -> calls+=1; "" }
        assertThrows(IOException::class.java) { repo.legacyStreamLadder("123") }
        assertEquals(3,calls)
    }

    @Test
    fun renderedLastPageCountsCurrentPageWithoutAnAnchor() {
        val repo = repository {
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":5}}};</script>
                <article aria-labelledby="rank-title-123"><span class="pc-badge-number-example">81</span><h2 id="rank-title-123">漫剧</h2></article>
                <nav aria-label="榜单分页"><a href="/rank/hot-comic-drama?page=4">4</a><span aria-current="page">5</span></nav>"""
        }
        val result=repo.comicRanking(5)
        assertEquals(5,result.ranking!!.totalPages)
        assertFalse(result.hasMore)
    }

    @Test fun comicHomeUsesDedicatedRankAndRealPagination() {
        val repo=repository { request ->
            assertEquals("/rank/hot-comic-drama",request.url.encodedPath)
            assertEquals("2",request.url.queryParameter("page"))
            currentRank(rankPayload(2,2))
        }
        val page=repo.home(2,ContentType.COMIC)
        assertEquals("测试漫剧",page.items.single().title)
        assertEquals("https://example.com/cover.jpg",page.items.single().cover)
        assertEquals("全 12 集",page.items.single().badge)
        assertFalse(page.hasMore)
    }

    @Test fun legacyRankIsStillSupported() {
        val repo=repository { script("r",JSONArray().put("rank_hot-comic-drama/page").put("content").put(rankPayload())) }
        assertTrue(repo.home(1,ContentType.COMIC).hasMore)
    }

    @Test fun comicHomeDoesNotUseUnrelatedRankData() {
        val repo=repository { script("r",JSONArray().put("rank_hot-real-drama/page").put("content").put(rankPayload())) }
        assertThrows(IOException::class.java) { repo.home(1,ContentType.COMIC) }
    }

    @Test fun rejectedComicRankRemainsAnError() {
        val repo=repository { currentRank(rankPayload().put("isSuccess",false)) }
        assertThrows(IOException::class.java) { repo.home(1,ContentType.COMIC) }
    }

    @Test fun renderedComicRankWorksWhenStreamedPayloadIsMissing() {
        val repo=repository {
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":2}}};</script>
                <article aria-labelledby="rank-title-123"><a href="/detail?series_id=123"><img src="https://example.com/a.jpg"></a>
                <h2 id="rank-title-123">测试 &amp; 漫剧</h2><p class="pc-description-example">简介</p><p class="pc-metrics-example">123万热度</p></article>
                <nav aria-label="榜单分页"><a href="/rank/hot-comic-drama?page=1">1</a><span aria-current="page">2</span><a href="/rank/hot-comic-drama?page=3">3</a></nav>"""
        }
        val page=repo.home(2,ContentType.COMIC)
        assertEquals("测试 & 漫剧",page.items.single().title)
        assertEquals("https://example.com/a.jpg",page.items.single().cover)
        assertTrue(page.hasMore)
    }

    @Test fun comicSearchCarriesCursorAndKeepsTypesAndQueriesSeparate() {
        val requests=mutableListOf<Request>()
        val repo=repository { request ->
            requests+=request
            JSONObject().put("code",0).put("search_tabs",JSONArray().put(searchTab(19,"999")
                .put("search_id","comic-session").put("passback","comic-cursor").put("next_offset",25))).toString()
        }
        repo.search("修仙",1,ContentType.COMIC)
        repo.search("修仙",2,ContentType.COMIC)
        assertEquals("comic-session",requests[1].url.queryParameter("search_id"))
        assertEquals("comic-cursor",requests[1].url.queryParameter("passback"))
        assertEquals("25",requests[1].url.queryParameter("offset"))
        assertThrows(SearchSessionExpiredException::class.java) { repo.search("重生",2,ContentType.COMIC) }
        assertEquals(2,requests.size)
    }

    @Test fun expiredCursorRequestsFreshSearchInsteadOfDuplicateOffsetPage() {
        var now=0L
        var requests=0
        val repo=repository(clock={ now }) {
            requests++
            JSONObject().put("code",0).put("search_tabs",JSONArray().put(searchTab(19,"999")
                .put("search_id","session").put("passback","cursor"))).toString()
        }
        repo.search("修仙",1,ContentType.COMIC)
        now=300001L
        assertThrows(SearchSessionExpiredException::class.java) { repo.search("修仙",2,ContentType.COMIC) }
        assertEquals(1,requests)
        repo.search("修仙",1,ContentType.COMIC)
        repo.search("修仙",2,ContentType.COMIC)
        assertEquals(3,requests)
    }

    @Test fun shortHomeStillUsesCategoryAndStopsOnLastPage() {
        val repo=repository { request ->
            assertEquals("1",request.url.queryParameter("tab"))
            """<script>_ROUTER_DATA={"loaderData":{"category_$":{"recommendList":[{"series_id":"456","series_name":"测试短剧"}],"pagination":{"totalPages":1}}}};</script>"""
        }
        val result=repo.home(1,ContentType.SHORT)
        assertEquals("456",result.items.single().id)
        assertFalse(result.hasMore)
    }

    private fun searchTab(type: Int,id: String) = JSONObject().put("tab_type",type).put("has_more",true)
        .put("data",JSONArray().put(JSONObject().put("video_data",JSONArray().put(JSONObject()
            .put("series_id",id).put("title","测试剧集").put("episode_cnt",8)))))

    @Test fun comicSearchRequestsAndSelectsOnlyComicTab() {
        var requests=0
        val repo=repository { request ->
            requests++
            assertNotNull(request.header("x-gorgon"))
            // 搜索和播放一样用注册下发的身份，不再是 VendorConstants.device 里那对写死的旧 id。
            // 数值来自本测试类 repository() 里注入的 DeviceRegister.Registered("333","444")。
            assertEquals("333",request.url.queryParameter("device_id"))
            assertEquals("444",request.url.queryParameter("iid"))
            assertEquals("19",request.url.queryParameter("tab_type"))
            assertEquals(if(requests==1) "0" else "20",request.url.queryParameter("offset"))
            assertEquals("修仙",request.url.queryParameter("query"))
            JSONObject().put("code",0).put("search_tabs",JSONArray()
                .put(searchTab(11,"111")).put(searchTab(19,"999"))).toString()
        }
        repo.search("修仙",1,ContentType.COMIC)
        assertEquals(listOf("999"),repo.search("修仙",2,ContentType.COMIC).items.map { it.id })
    }

    @Test fun emptyComicSearchDoesNotFallBackToShortResults() {
        var requests=0
        val repo=repository { requests++; """{"code":0,"search_tabs":[{"tab_type":19,"data":[],"has_more":false}]}""" }
        assertTrue(repo.search("无结果",1,ContentType.COMIC).items.isEmpty())
        assertEquals(1,requests)
    }

    @Test fun missingComicTabDoesNotFallBackToShortResults() {
        var requests=0
        val repo=repository { requests++; """{"code":0,"search_tabs":[{"tab_type":11,"data":[]}]}""" }
        assertThrows(IOException::class.java) { repo.search("修仙",1,ContentType.COMIC) }
        assertEquals(1,requests)
    }

    @Test fun shortSearchKeepsTheAppEndpointOnly() {
        val paths=mutableListOf<String>()
        val repo=repository { request ->
            paths+=request.url.encodedPath
            JSONObject().put("code",0).put("search_tabs",JSONArray().put(searchTab(11,"456"))).toString()
        }
        assertEquals("456",repo.search("短剧",1,ContentType.SHORT).items.single().id)
        // 网页搜索接口已被风控关闭（503），短剧搜索也不许再回退到它。
        assertEquals(listOf("/reading/bookapi/search/tab/v"),paths)
    }

    @Test fun shortSearchFailureIsReportedInsteadOfRetryingTheDisabledWebsiteEndpoint() {
        val paths=mutableListOf<String>()
        val repo=repository { request ->
            paths+=request.url.encodedPath
            throw IOException("offline")
        }
        assertThrows(IOException::class.java) { repo.search("短剧",1,ContentType.SHORT) }
        assertEquals(listOf("/reading/bookapi/search/tab/v"),paths)
    }

    @Test fun searchReportsMissingDeviceRegistrationInsteadOfAnHttpError() {
        val repo=ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body("".toResponseBody()).build()
            }.build(), { 0L },
            PlaybackDeviceSession { throw IOException("register refused") },
        )
        assertThrows(SearchIdentityException::class.java) { repo.search("短剧",1,ContentType.SHORT) }
    }

    @Test fun videoTabModelIsPreferredOverTheLegacyPlayerEndpoint() {
        val requests=mutableListOf<Request>()
        // 新接口把 video_model 作为 JSON 字符串放在 video_model_data[<集 id>] 里。
        val model=JSONObject().put("video_list",JSONArray().put(JSONObject()
            .put("main_url","https://example.com/tab")
            .put("video_meta",JSONObject().put("definition","1080p").put("codec_type","h264").put("vwidth",1080).put("vheight",1920))
            .put("encrypt_info",JSONObject().put("encrypt",false)))).toString()
        val repo=ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                val request=chain.request();requests+=request
                check(request.url.encodedPath.startsWith("/reading/bookapi/video_tab/")) { "旧接口不该被调用" }
                val body=JSONObject().put("code",0).put("data",JSONObject().put("video_model_data",
                    JSONObject().put("123",JSONObject().put("video_model",model)))).toString()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body.toResponseBody()).build()
            }.build(),
            System::currentTimeMillis,
            PlaybackDeviceSession { DeviceRegister.Registered("333","444") }
        )
        val rendition=repo.legacyStreamLadder("123").renditions.single()
        assertEquals("https://example.com/tab",rendition.url)
        assertEquals(1080,rendition.quality)
        val tab=requests.single()
        assertEquals("GET",tab.method)
        // 缺任何一项服务端都回 100103，参数名和取值都不能改。
        assertEquals("123",tab.url.queryParameter("video_id"))
        assertEquals("0",tab.url.queryParameter("video_id_type"))
        assertEquals("1",tab.url.queryParameter("device_level"))
        assertEquals("1024",tab.url.queryParameter("video_platform"))
    }
}
