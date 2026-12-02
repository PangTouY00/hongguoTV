// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

// 2026-12-02：video_tab GET 在三种域名、两种第 21 字段、新旧版本号、新旧 UA 下全部 HTTP 200 + 0 字节。
// 同期上游 N3urda/hongguoTV 0.16.27/0.16.28 把取址主路径换成了它所谓「当前 App 协议」那一条：
//   POST https://reading.snssdk.com/novel/player/multi_video_model/preload/v1
//   query 上报 7.4.5.32/74532；正文 biz_param.device_level=4、dr_scene=preload；UA 用系统默认 UA。
// 这里把这条形态按变量拆开验证：它是否给数据，以及 UA 与 device_level 是不是决定项。
//
//   REPO=/storage/emulated/0/Work/.wt-main/kotlin-tv \
//     CLASS=com.hongguotv.core.CurrentAppProbe \
//     sh "$DSH_WORKSPACE/.toolchain/scripts/run-any-probe.sh" CurrentAppProbe [video_id]
object CurrentAppProbe {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()

    private fun summarize(text: String): String {
        if (text.isBlank()) return "空正文"
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return "非 JSON"
        val code = root.optInt("Code", root.optInt("code", -1))
        val data = root.optJSONObject("data") ?: return "code=$code 无 data"
        val entries = data.optJSONObject("1004") ?: data.optJSONObject("video_model_data") ?: data
        val model = entries.keySet().asSequence().mapNotNull { key ->
            val raw = entries.optJSONObject(key)?.opt("video_model")
            when (raw) {
                is JSONObject -> raw
                is String -> runCatching { JSONObject(raw) }.getOrNull()
                else -> null
            }
        }.firstOrNull() ?: return "code=$code 无模型"
        val list = model.optJSONArray("video_list")
        val rows = (0 until (list?.length() ?: 0)).mapNotNull { i ->
            val row = list?.optJSONObject(i) ?: return@mapNotNull null
            val meta = row.optJSONObject("video_meta") ?: row
            "${meta.optString("codec_type", "?")} ${meta.optInt("vwidth")}x${meta.optInt("vheight")}" +
                (if (row.optString("main_url").isNotBlank()) " 有地址" else " 无地址")
        }
        val fallback = if (model.has("fallback_api")) " 带 fallback_api" else ""
        return "code=$code 档位=${list?.length() ?: 0} [${rows.joinToString(", ")}]$fallback"
    }

    private fun post(
        label: String, id: String, host: String, path: String, device: Map<String, String>,
        level: Int, scene: String, ua: String,
    ) {
        val query = linkedMapOf(
            "aid" to "8662", "app_name" to "novelread",
            "version_code" to "74532", "version_name" to "7.4.5.32", "update_version_code" to "74532",
            "manifest_version_code" to "74532", "os" to "android", "ssmix" to "a",
            "channel" to "update_64", "device_platform" to "android", "device_type" to "25053RT47C",
            "device_brand" to "Redmi", "os_version" to "16", "os_api" to "36",
            "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
            "iid" to device.getValue("iid"), "cdid" to device.getValue("cdid"),
            "device_id" to device.getValue("device_id"),
        )
        val payload = JSONObject(
            """{"biz_param":{"detail_page_version":0,"device_level":$level,"disable_digg_stat":false,""" +
                """"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,""" +
                """"use_os_player":false,"use_server_dns":false,"video_platform":1024},""" +
                """"mixed_video_id_map":{"1004":["$id"]},"dr_scene":"$scene"}"""
        )
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val bytes = output.toByteArray()
        val now = System.currentTimeMillis()
        val signed = Signer(mobileV5 = true).signPlayback("https://$host$path", query, bytes, now)
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", ua)
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .header("x-ss-stub", MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02X".format(it) })
        signed.headers.forEach { (k, v) -> request.header(k, v) }
        try {
            http.newCall(request.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build())
                .execute().use { response ->
                    val body = response.body?.bytes() ?: ByteArray(0)
                    println("  $label → HTTP ${response.code} body=${body.size} 字节  ${summarize(String(body, Charsets.UTF_8))}")
                }
        } catch (error: Exception) {
            println("  $label 请求失败 ${error.javaClass.simpleName} ${error.message?.take(90)}")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val id = args.getOrNull(0) ?: "7703125517897059352"
        val registerBody = DeviceRegister.payload(VendorConstants.device)
        val register = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(registerBody, VendorConstants.device).forEach { (k, v) -> register.header(k, v) }
        register.post(registerBody.toRequestBody("application/octet-stream;tt-data=a".toMediaType()))
        val registered = http.newCall(register.build()).execute().use { response ->
            DeviceRegister.parse(String(response.body?.bytes() ?: ByteArray(0), Charsets.UTF_8), response.headers("Set-Cookie"))
        } ?: run { println("注册失败"); return }
        val device = mapOf(
            "device_id" to registered.deviceId, "iid" to registered.installId,
            "cdid" to UUID.randomUUID().toString(),
        )
        println("注册成功 device_id=${registered.deviceId}；样本 $id")
        val systemUa = System.getProperty("http.agent", "okhttp/4.12.0")
        post("A 上游形态 preload/v1 @reading.snssdk.com level4 系统UA($systemUa)", id,
            "reading.snssdk.com", "/novel/player/multi_video_model/preload/v1", device, 4, "preload", systemUa)
        post("B 同上但 UA 用 APP_UA", id,
            "reading.snssdk.com", "/novel/player/multi_video_model/preload/v1", device, 4, "preload", VendorConstants.APP_UA)
        post("C 同上但 device_level=1", id,
            "reading.snssdk.com", "/novel/player/multi_video_model/preload/v1", device, 1, "preload", systemUa)
        post("D 旧形态 player/v1 @api5-normal-sinfonlinea level1", id,
            "api5-normal-sinfonlinea.fqnovel.com", "/novel/player/multi_video_model/player/v1", device, 1, "player", systemUa)
    }
}
