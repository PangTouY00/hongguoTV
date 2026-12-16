// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/**
 * 形状取自 2026-12-16 本机对真实剧集的响应（ReviewShapeProbe 存下的原始 JSON），
 * 只把剧集号、评论号与文本换成了假值：`score` 是字符串、计数与游标是数字，
 * 每页 9 条、`next_offset` 按 10 递增，这两点都照原样钉住。
 */
class SeriesReviewsTest {
    private fun row(
        id: String,
        series: String,
        status: Int = 1,
        text: String = "剧评 $id",
        likes: Int = 3,
        score: String = "10",
        avatar: String = "https://p3-novel.byteimg.com/img/novel-static/x.heic",
    ) = JSONObject().put("comment_id", id).put("group_id", series).put("status", status).put("text", text)
        .put("digg_count", likes).put("create_timestamp", 1796802534).put("score", score)
        .put("user_info", JSONObject().put("user_name", "用户$id").put("user_avatar", avatar))

    private fun page(series: String, rows: List<JSONObject>, total: Int, hasMore: Boolean, nextOffset: Int) = JSONObject()
        .put("comment", JSONArray(rows))
        .put("comment_cnt", total).put("score_cnt", total + 1)
        .put("has_more", hasMore).put("next_offset", nextOffset)
        .put("book_info", JSONObject().put("score", "8.3"))

    @Test fun readsTheAppEndpointShape() {
        val raw = JSONObject().put("code", 0).put("message", "SUCCESS").put("data", page(
            "123456",
            listOf(row("a1", "123456"), row("a2", "123456", likes = 0, avatar = "javascript:alert(1)")),
            202, true, 10,
        )).toString()
        val parsed = SeriesReviews.parse(raw, "123456")
        val reviews = parsed.getJSONObject("reviews")
        val items = reviews.getJSONArray("items")
        assertEquals(202, reviews.getLong("total"))
        assertEquals(2, items.length())
        val first = items.getJSONObject(0)
        assertEquals("a1", first.getString("id"))
        assertEquals("剧评 a1", first.getString("content"))
        assertEquals("用户a1", first.getString("author"))
        assertEquals(3, first.getLong("likes"))
        assertEquals(1796802534L, first.getLong("created"))
        // 站方把评分写成字符串 "10"，这里要还原成数字
        assertEquals(10.0, first.getDouble("rating"), 0.0)
        assertEquals("", items.getJSONObject(1).getString("avatar"))
        assertEquals(8.3, parsed.getDouble("rating"), 0.0)
        assertEquals(203, parsed.getLong("ratingCount"))
        assertTrue(parsed.getBoolean("hasMore"))
        assertEquals(10, parsed.getInt("nextOffset"))
    }

    @Test fun rejectsAnErrorEnvelope() {
        val raw = JSONObject().put("code", 101003).put("message", "操作失败，请稍后再试").put("data", JSONObject()).toString()
        try {
            SeriesReviews.parse(raw, "123456")
            fail("Accepted an error envelope")
        } catch (problem: IOException) {
            assertTrue(problem.message!!.contains("101003"))
        }
    }

    @Test fun dropsHiddenRowsOtherSeriesBlankTextAndDuplicates() {
        val rows = listOf(
            row("keep", "123456"),
            row("hidden", "123456", status = 0),
            row("other", "999999"),
            row("blank", "123456", text = "   "),
            row("keep", "123456"),
        )
        val items = SeriesReviews.from(page("123456", rows, 5, false, 0), "123456")
            .getJSONObject("reviews").getJSONArray("items")
        assertEquals(1, items.length())
        assertEquals("keep", items.getJSONObject(0).getString("id"))
    }

    @Test fun followsTheCursorUntilTheItemLimit() {
        val asked = mutableListOf<Int>()
        val reviews = SeriesReviews(
            fetchPage = { _, offset ->
                asked += offset
                page("123456", (0 until 30).map { row("id-$offset-$it", "123456") }, 202, true, offset + 10)
            },
            webFallback = { _, _ -> throw IOException("不该走到网页兜底") },
        )
        val result = reviews.read("123456", "234567")
        val reviewsPage = result.getJSONObject("reviews")
        assertEquals(SeriesReviews.MAX_ITEMS, reviewsPage.getJSONArray("items").length())
        assertEquals(listOf(0, 10), asked)
        assertEquals(202, reviewsPage.getLong("total"))
        assertEquals(8.3, result.getDouble("rating"), 0.0)
        assertEquals(203, result.getLong("ratingCount"))
        assertTrue(result.getBoolean("limited"))
    }

    @Test fun stopsWhenTheCursorStopsAdvancing() {
        val asked = mutableListOf<Int>()
        val reviews = SeriesReviews(
            fetchPage = { _, offset ->
                asked += offset
                page("123456", listOf(row("id-$offset", "123456")), 202, true, offset)
            },
            webFallback = { _, _ -> throw IOException("不该走到网页兜底") },
        )
        val items = reviews.read("123456", "234567").getJSONObject("reviews").getJSONArray("items")
        assertEquals(1, items.length())
        assertEquals(listOf(0), asked)
    }

    @Test fun fallsBackToTheWebsiteWhenTheEndpointRefusesThisSeries() {
        val web = JSONObject().put("reviews", JSONObject().put("total", 4).put("items", JSONArray().put(
            JSONObject().put("id", "web-row").put("author", "用户").put("avatar", "").put("content", "网页剧评")
                .put("created", 1700000000).put("likes", 0).put("rating", 0.0),
        )))
        val reviews = SeriesReviews(
            fetchPage = { _, _ -> throw IOException("剧评接口未返回成功数据（code 101003）") },
            webFallback = { series, episode ->
                assertEquals("123456", series)
                assertEquals("234567", episode)
                web
            },
        )
        val items = reviews.read("123456", "234567").getJSONObject("reviews").getJSONArray("items")
        assertEquals(1, items.length())
        assertEquals("web-row", items.getJSONObject(0).getString("id"))
    }

    @Test fun reportsTheInterfaceReasonWhenBothPathsFail() {
        val reviews = SeriesReviews(
            fetchPage = { _, _ -> throw IOException("剧评接口未返回成功数据（code 101003）") },
            webFallback = { _, _ -> throw IOException("公开评论格式已变化") },
        )
        try {
            reviews.read("123456", "234567")
            fail("Accepted an empty result")
        } catch (problem: IOException) {
            assertTrue(problem.message!!.contains("公开评论"))
            assertTrue(problem.suppressed.any { it.message?.contains("101003") == true })
        }
    }
}
