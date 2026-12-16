// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private val reviewHttp = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build()
private val reviewSigner = Signer()

/** 站方 App 的剧评接口单页请求。与搜索、目录用的是同一族签名，不需要注册设备与账号。 */
internal fun requestSeriesReviewPage(bookId: String, offset: Int): JSONObject {
    val values = VendorConstants.device.toMutableMap().apply {
        put("book_id", bookId)
        put("offset", offset.toString())
    }
    var failure: Exception? = null
    for (host in PlayRetryPlan.hosts) {
        try {
            val signed = reviewSigner.sign("https://$host/reading/ugc/novel_comment/book/v:version/", values)
            val builder = Request.Builder().url(signed.url)
            signed.headers.forEach { (name, value) -> builder.header(name, value) }
            return RequestScope.execute(reviewHttp.newCall(builder.build())) { response ->
                if (!response.isSuccessful) throw IOException("剧评读取失败（HTTP ${response.code}）")
                val bytes = response.body?.byteStream()?.let { readCommentBytes(it, 2 * 1024 * 1024) }
                    ?: throw IOException("剧评为空")
                if (bytes.size > 2 * 1024 * 1024) throw IOException("剧评响应过大")
                val root = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
                    ?: throw IOException("剧评格式已变化")
                if (root.optInt("code", -1) != 0) throw IOException("剧评接口未返回成功数据（code ${root.opt("code")}）")
                root.optJSONObject("data") ?: throw IOException("剧评格式已变化")
            }
        } catch (problem: Exception) {
            if (Thread.currentThread().isInterrupted) throw problem
            failure = problem
        }
    }
    throw failure ?: IOException("剧评接口没有给出结果")
}

/**
 * 整剧剧评走站方 App 自己在用的 `/reading/ugc/novel_comment/book/v:version/?book_id=`。
 *
 * 2026-12-16 本机实测（tools/probes/SeriesReviewProbe.kt、ReviewShapeProbe.kt）：这条接口对首页
 * 现取的一部剧回 `code=0`、`comment_cnt=202`、每页 9 条真实剧评，`next_offset` 按 10 递增，
 * `book_info` 里同时带 `score=8.3` 与 `score_cnt=203`，且与搜索、目录用的是同一族签名
 * （`Signer()` 默认那一族），不需要注册设备、不需要账号，也不消耗发号配额。
 *
 * 换掉它的原因：官网的 `/detail?series_id=` 与 `/player/<剧>/<集>` 两页从 2026-12-16 起对这台设备
 * 回的是同一份 `byted_acrawler` 反爬挑战页（四种 UA、带 Referer、带 ttwid 都一样），
 * 网页解析只剩兜底价值，所以它留在 `webFallback` 那一层，不再是主路径。
 */
class SeriesReviews(
    private val fetchPage: (String, Int) -> JSONObject = ::requestSeriesReviewPage,
    private val webFallback: (String, String) -> JSONObject = { series, episode ->
        PublicComments(
            OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build()
        ).read(series, episode)
    },
) {
    /** 与 [PublicComments.read] 同一份返回形状，调用方不需要知道数据来自哪一边。 */
    fun read(series: String, episode: String): JSONObject {
        require(series.matches(Regex("[0-9]{6,30}")) && episode.matches(Regex("[0-9]{6,30}")))
        val items = JSONArray()
        val seen = mutableSetOf<String>()
        var total = 0L
        var rating = 0.0
        var ratingCount = 0L
        var offset = 0
        var pages = 0
        var failure: Exception? = null
        while (items.length() < MAX_ITEMS && pages < MAX_PAGES) {
            try {
                val data = fetchPage(series, offset)
                total = maxOf(total, number(data.opt("comment_cnt")).toLong())
                ratingCount = maxOf(ratingCount, number(data.opt("score_cnt")).toLong())
                rating = maxOf(rating, number(data.optJSONObject("book_info")?.opt("score")))
                collect(items, seen, data.optJSONArray("comment"), series)
                val next = number(data.opt("next_offset"))
                if (!truthy(data.opt("has_more")) || next <= offset) break
                offset = next.toInt()
                pages += 1
            } catch (problem: Exception) {
                failure = problem
                break
            }
        }
        if (items.length() == 0) {
            try {
                return webFallback(series, episode)
            } catch (problem: Exception) {
                failure?.let { problem.addSuppressed(it) }
                throw problem
            }
        }
        return JSONObject().put("seriesID", series).put("episodeID", episode)
            .put("reviews", JSONObject().put("total", total).put("items", items))
            .put("comments", JSONObject().put("total", 0).put("items", JSONArray()))
            .put("rating", rating)
            .put("ratingCount", ratingCount)
            .put("sourceURL", "https://hongguoduanju.com/detail?series_id=$series")
            .put("limited", true)
    }

    companion object {
        internal const val MAX_ITEMS = 50
        private const val MAX_PAGES = 6

        /** 站方把评分写成字符串（`"10"`、`"8.3"`），计数与游标写成数字，两边都要接住。 */
        private fun number(value: Any?): Double = when (value) {
            is Number -> value.toDouble()
            is String -> value.trim().toDoubleOrNull() ?: 0.0
            else -> 0.0
        }

        private fun truthy(value: Any?): Boolean = when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> value.equals("true", ignoreCase = true) || value.trim() == "1"
            else -> false
        }

        private fun collect(items: JSONArray, seen: MutableSet<String>, rows: JSONArray?, series: String) {
            if (rows == null) return
            for (index in 0 until rows.length()) {
                if (items.length() >= MAX_ITEMS) return
                val row = rows.optJSONObject(index) ?: continue
                if (row.optString("group_id") != series) continue
                if (row.optInt("status", -1) != 1) continue
                val id = row.optString("comment_id").trim()
                val content = row.optString("text").trim().take(20000)
                if (id.isBlank() || id.length > 120 || content.isBlank() || !seen.add(id)) continue
                val user = row.optJSONObject("user_info")
                items.put(JSONObject()
                    .put("id", id)
                    .put("author", user?.optString("user_name").orEmpty().take(200))
                    .put("avatar", user?.optString("user_avatar").orEmpty().take(4096)
                        .takeIf { it.startsWith("https://") }.orEmpty())
                    .put("content", content)
                    .put("created", number(row.opt("create_timestamp")).toLong().coerceAtLeast(0))
                    .put("likes", number(row.opt("digg_count")).toLong().coerceAtLeast(0))
                    .put("rating", number(row.opt("score"))))
            }
        }

        /** 单页响应的解析，测试直接对着它钉形状。 */
        internal fun parse(raw: String, series: String): JSONObject {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: throw IOException("剧评格式已变化")
            if (root.optInt("code", -1) != 0) throw IOException("剧评接口未返回成功数据（code ${root.opt("code")}）")
            return from(root.optJSONObject("data") ?: throw IOException("剧评格式已变化"), series)
        }

        internal fun from(data: JSONObject, series: String): JSONObject {
            val items = JSONArray()
            collect(items, mutableSetOf(), data.optJSONArray("comment"), series)
            return JSONObject()
                .put("reviews", JSONObject().put("total", number(data.opt("comment_cnt")).toLong()).put("items", items))
                .put("rating", number(data.optJSONObject("book_info")?.opt("score")))
                .put("ratingCount", number(data.opt("score_cnt")).toLong())
                .put("hasMore", truthy(data.opt("has_more")))
                .put("nextOffset", number(data.opt("next_offset")).toLong())
        }
    }
}
