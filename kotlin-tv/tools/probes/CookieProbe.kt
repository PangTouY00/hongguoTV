// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

// 2026-12-02 决定性验证。
// 事实：同一条 POST player/v1、同一个上报形态，裸 OkHttpClient 每次给五档；装机日志里同一条回空。
// 唯一差别是 ContentRepository 的默认客户端挂着 cookieJar(MemoryCookies())：
// 设备注册响应的 Set-Cookie 被存下来，之后每条请求（包括 v5Ladder 那条注释写明「不带任何 Cookie」的）都会自动带上。
// 这里同一份身份、同一个正文，只改 Cookie，看站方拒绝的是哪一条 Cookie。
//
//   REPO=/storage/emulated/0/Work/.wt-main/kotlin-tv \
//     CLASS=com.hongguotv.core.CookieProbe \
//     sh "$DSH_WORKSPACE/.toolchain/scripts/run-any-probe.sh" CookieProbe [video_id]
object CookieProbe {
    private const val HOST = "https://api5-normal-sinfonlinea.fqnovel.com"
    private const val PATH = "/novel/player/multi_video_model/player/v1"
    private const val UA = "com.phoenix.read/73932 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()

    private fun verdict(text: String): String {
        if (text.isBlank()) return "空正文"
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return "非 JSON"
        val code = root.optInt("Code", root.optInt("code", -1))
        val data = root.optJSONObject("data") ?: return "code=$code 无 data"
        val entries = data.optJSONObject("1004") ?: data
        val model = entries.keySet().asSequence().mapNotNull { key ->
            val raw = entries.optJSONObject(key)?.opt("video_model")
            when (raw) {
                is JSONObject -> raw
                is String -> runCatching { JSONObject(raw) }.getOrNull()
                else -> null
            }
        }.firstOrNull() ?: return "code=$code 无模型"
        return "code=$code 档位=${model.optJSONArray("video_list")?.length() ?: 0}"
    }

    private fun post(label: String, id: String, device: Map<String, String>, cookie: String) {
        val now = System.currentTimeMillis()
        val query = linkedMapOf(
            "aid" to "8662", "app_name" to "novelread",
            "version_code" to "74332", "version_name" to "7.4.3.32", "manifest_version_code" to "74332",
            "channel" to "vivo_8662_64", "device_platform" to "android",
            "device_type" to "PGT-AN10", "os_version" to "12", "update_version_code" to "74332",
            "iid" to device.getValue("iid"), "cdid" to device.getValue("cdid"),
            "device_id" to device.getValue("device_id"), "_rticket" to now.toString(),
        )
        val payload = JSONObject(
            """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,""" +
                """"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,""" +
                """"use_os_player":false,"use_server_dns":false,"video_platform":1024},""" +
                """"mixed_video_id_map":{"1004":["$id"]},"dr_scene":"player"}"""
        )
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val bytes = output.toByteArray()
        val url = (HOST + PATH).toHttpUrl().newBuilder()
            .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val signed = Signer(mobileV5 = true).signPlayback(HOST + PATH, query, bytes, now)
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", UA).header("Accept", "application/json").header("Content-Encoding", "gzip")
            .header("x-ss-stub", MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02X".format(it) })
        signed.headers.forEach { (k, v) -> request.header(k, v) }
        if (cookie.isNotBlank()) request.header("Cookie", cookie)
        try {
            http.newCall(request.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build())
                .execute().use { response ->
                    val body = response.body?.bytes() ?: ByteArray(0)
                    println("  $label → HTTP ${response.code} body=${body.size} 字节  ${verdict(String(body, Charsets.UTF_8))}")
                }
        } catch (error: Exception) {
            println("  $label 请求失败 ${error.javaClass.simpleName} ${error.message?.take(80)}")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val id = args.getOrNull(0) ?: "7703125517897059352"
        val body = DeviceRegister.payload(VendorConstants.device)
        val register = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(body, VendorConstants.device).forEach { (k, v) -> register.header(k, v) }
        register.post(body.toRequestBody("application/octet-stream;tt-data=a".toMediaType()))
        val registered = http.newCall(register.build()).execute().use { response ->
            DeviceRegister.parse(String(response.body?.bytes() ?: ByteArray(0), Charsets.UTF_8), response.headers("Set-Cookie"))
        } ?: run { println("注册失败"); return }
        val device = mapOf(
            "device_id" to registered.deviceId, "iid" to registered.installId,
            "cdid" to UUID.randomUUID().toString(),
        )
        val all = registered.cookies.entries.joinToString("; ") { (k, v) -> "$k=$v" }
        println("注册成功 device_id=${registered.deviceId}；注册下发 Cookie 名单=${registered.cookies.keys.sorted()}")
        println("样本 $id；$HOST$PATH，正文与签名各路相同，只换 Cookie")
        post("A 不带 Cookie", id, device, "")
        post("B 带注册下发的全部 Cookie", id, device, all)
        registered.cookies.keys.sorted().forEach { name ->
            post("C 只带 $name", id, device, "$name=${registered.cookies.getValue(name)}")
        }
    }
}
