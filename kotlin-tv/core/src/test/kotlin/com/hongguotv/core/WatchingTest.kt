package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchingTest {
    @Test fun `favorite baseline is quiet and multiple checks accumulate unread episodes`() {
        val first=FavoriteUpdate.first(80,100)
        assertEquals(0,first.added)
        val one=first.observe(82,200)
        assertEquals(2,one.added)
        val two=FavoriteUpdate.decode(one.json())!!.observe(85,300)
        assertEquals(5,two.added)
        assertEquals(0,two.observe(85,400,acknowledge=true).added)
        assertEquals(1,two.observe(85,400,true).observe(86,500).added)
    }
    @Test fun `temporary shrink and stale requests do not invent updates or undo acknowledgements`() {
        val first=FavoriteUpdate.first(80,100)
        assertEquals(0,first.observe(75,200).observe(80,300).added)
        val acknowledged=first.observe(85,400,true)
        assertEquals(acknowledged,acknowledged.observe(83,300))
        assertEquals(0,acknowledged.observe(70,500,true).observe(85,600).added)
    }
    @Test fun `corrupt update metadata falls back to a fresh baseline`() {
        assertNull(FavoriteUpdate.decode(null))
        assertNull(FavoriteUpdate.decode(JSONObject("""{"total":0,"seen":1,"checkedAt":1}""")))
        assertNull(FavoriteUpdate.decode(JSONObject("""{"total":10,"seen":-1,"checkedAt":1}""")))
        assertEquals(0,FavoriteUpdate.first(100,20).added)
    }
    @Test fun `resume follows episode identity after reordering and completed episode advances`() {
        val episodes=listOf("new","a","b","c")
        assertEquals(ResumeTarget(2,52000),ResumePlayback.target(episodes,"b",52000,false))
        assertEquals(ResumeTarget(3,0),ResumePlayback.target(episodes,"b",52000,true))
        assertEquals(ResumeTarget(3,0),ResumePlayback.target(episodes,"c",52000,true))
        assertEquals(ResumeTarget(0,0),ResumePlayback.target(episodes,"removed",52000,false))
        assertEquals(ResumeTarget(1,0),ResumePlayback.target(episodes,"a",-100,false))
    }
    @Test fun `automatic recovery waits minutes, not seconds, because the service closes the address by time window`() {
        val budget=RecoveryBudget()
        // 2026-12-02 本机监测：同一份代码每轮换一份新注册身份，连续 9 轮拿到五档清晰度之后连续 3 轮全空。
        // 空窗是分钟级的，秒级重试只会在同一个窗里多打几次同样的空响应。
        assertEquals(1000L,budget.delayMillis); assertTrue(budget.consume())
        assertEquals(15000L,budget.delayMillis); assertTrue(budget.consume())
        assertEquals(60000L,budget.delayMillis); assertTrue(budget.consume())
        assertEquals(180000L,budget.delayMillis); assertTrue(budget.consume())
        assertEquals(300000L,budget.delayMillis); assertTrue(budget.consume())
        repeat(10) { assertFalse(budget.consume()); assertNull(budget.delayMillis) }
        assertEquals(5,budget.attempts); assertEquals(5,budget.limit)
        budget.reset(); assertEquals(1000L,budget.delayMillis); assertTrue(budget.consume())
    }
    @Test fun `legacy global defaults stay valid and invalid values have safe defaults`() {
        assertEquals(720,PlaybackQuality.normalize(720)); assertEquals(1080,PlaybackQuality.normalize(1080))
        assertEquals(1080,PlaybackQuality.normalize(-1)); assertEquals(480,PlaybackQuality.normalize(480))
        assertEquals(1.5f,PlaybackSpeed.normalize(1.5f)); assertEquals(1f,PlaybackSpeed.normalize(Float.NaN))
    }
}
