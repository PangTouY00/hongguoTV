// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import com.hongguotv.core.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[23,26])
class FeedStartupCacheTest {
    private val page=CatalogPage(listOf(Series("101","缓存作品")),true)
    @Test fun sourcesAreSeparateAndAccountChangeOrExpiryCannotReuseOldStarter() {
        val controller=Robolectric.buildActivity(Activity::class.java).setup();var now=1000L
        val cache=FeedStartupCache(controller.get()) { now }
        try {
            cache.save("test-account-a","recommend",page)
            assertNotNull(cache.load("test-account-a","recommend"))
            assertNull(cache.load("test-account-a",DramaCategory.COMIC.route))
            now+=600001;assertNull(cache.load("test-account-a","recommend"))
            cache.save("test-account-a","recommend",page)
            assertNull(cache.load("test-account-b","recommend"))
            assertNull(cache.load("test-account-a","recommend"))
            cache.save("test-account-a","recommend",page)
            controller.get().getSharedPreferences("native-feed-startup-v1",android.content.Context.MODE_PRIVATE).edit().putInt("recommend",42).apply()
            assertNull(cache.load("test-account-a","recommend"))
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun verifiedFirstEpisodeSurvivesBackendRecreationWithoutFeedOrDetailRequest() {
        val controller=Robolectric.buildActivity(Activity::class.java).setup()
        val cache=FeedStartupCache(controller.get()) { 1000L }
        cache.save("guest","recommend",page)
        val paths=java.util.concurrent.CopyOnWriteArrayList<String>()
        val ranges=java.util.concurrent.CopyOnWriteArrayList<String>()
        val file=ByteArray(1024*1024)
        java.nio.ByteBuffer.wrap(file).putInt(8).put("ftyp".toByteArray()).putInt(8).put("moov".toByteArray())
        fun transport()=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request();paths+=req.url.encodedPath
            val builder=Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("test")
            if(req.header("Range")!=null) {
                val header=req.header("Range")!!;ranges+=header
                val limits=header.removePrefix("bytes=").split('-').map(String::toInt)
                builder.code(206).header("Content-Range","bytes ${limits[0]}-${limits[1]}/${file.size}")
                    .body(file.copyOfRange(limits[0],limits[1]+1).toResponseBody()).build()
            } else {
                val json=when(req.url.encodedPath) {
                    "/detail" -> """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"101","series_title":"缓存作品","vid_list":["10101","10102"]}}}};</script>"""
                    // 2026-12-02 晚起先问 video_tab。这里照「这一族这一刻被拒」的形态：video_tab 回
                    // 100103（业务码，不是空正文），App 因此不换签名族、接着走 v5；v5 前两条写法回空，
                    // 播放地址由第三条备用写法给出。
                    "/reading/bookapi/video_tab/multi_video_model/v1/" -> """{"code":100103,"message":"PARAM_INVALID"}"""
                    "/novel/player/multi_video_model/player/v1" -> ""
                    "/novel/player/multi_video_model/preload/v1" -> ""
                    "/novel/player/multi_video_model/v1/" -> """{"data":{"10101":{"video_model":{"video_list":[{"main_url":"https://example.test/video","video_meta":{"definition":"720p","codec_type":"h264","vwidth":720,"vheight":1280},"encrypt_info":{"encrypt":false}}]}}}}"""
                    else -> error("Unexpected request")
                }
                builder.code(200).body(json.toResponseBody()).build()
            }
        }.build()
        try {
            repeat(2) {
                val backend=PublicFeedBackend(720,http=transport(),startupCache=cache,playbackSession=testPlaybackDeviceSession())
                try {
                    val result=backend.recommendations(1,DramaFeedState().recommendationCursor)
                    backend.trial(result.items.single()).use { clip ->
                        assertEquals("10101",clip.episodeId);assertEquals(2,clip.episodeCount)
                        assertEquals(32*1024,clip.video.cachedBytes(0))
                    }
                } finally { backend.close() }
            }
            assertEquals(1,paths.count { it=="/detail" })
            // 先问 video_tab：一轮里三条入口各一次；它回业务码 100103 时不换签名族（换族同样被拒），
            // 接着走 v5 的三条写法，成功的是最后那条备用写法。
            assertEquals("video_tab 该被先问、每条入口各一次：$paths", 2 * PlayRetryPlan.hosts.size,
                paths.count { it=="/reading/bookapi/video_tab/multi_video_model/v1/" })
            val primary=paths.count { it=="/novel/player/multi_video_model/player/v1" }
            assertTrue("video_tab 被拒之后 v5 该被问到：$paths", primary > 0)
            assertEquals("三条 v5 写法该各试同样次数：$paths", primary,
                paths.count { it=="/novel/player/multi_video_model/preload/v1" })
            assertEquals("两条备用写法也该同样次数：$paths", primary,
                paths.count { it=="/novel/player/multi_video_model/v1/" })
            assertEquals(listOf("bytes=0-262143","bytes=0-262143"),ranges)
            // 两轮取址 = video_tab 三条入口 + 三条 v5 写法，另加一次详情与两次视频分段，不该再多花请求。
            assertTrue("取址请求数量：$paths", paths.size <= 2 * (PlayRetryPlan.hosts.size + 3) + 1 + 2)
        } finally { controller.pause().stop().destroy() }
    }
}
