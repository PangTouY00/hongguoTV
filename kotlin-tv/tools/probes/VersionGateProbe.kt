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

// 2026-12-02 决定性对照。装机日志与本机探针都表明：GET video_tab 三种域名全空，
// 而 POST /novel/player/multi_video_model/player/v1 用上游 0.16.27 的上报形态（7.4.5.32 + 25053RT47C）给五档。
// 我们生产这条用的是 7.4.3.32 + PGT-AN10（MobilePlayback.model，2026-11-16 起实测可用）。
// 这里同一份注册身份、同一集、同一域名、同一 path、同一正文、同一 UA，
// 只换「上报版本号」与「设备型号」两组 query 字段，判断站方今天封锁的是哪一组。
//
//   REPO=/storage/emulated/0/Work/.wt-main/kotlin-tv \
//     CLASS=com.hongguotv.core.VersionGateProbe \
//     sh "$DSH_WORKSPACE/.toolchain/scripts/run-any-probe.sh" VersionGateProbe [video_id]
object VersionGateProbe {
    private const val HOST = "https://api5-normal-sinfonlinea.fqnovel.com"
    private const val PATH = "/novel/player/multi_video_model/player/v1"
    /** 我们生产这条接口固定的那条 UA，四路之间不变。 */
    private const val UA = "com.phoenix.read/73932 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()

    private val V74332 = mapOf(
        "version_code" to "74332", "version_name" to "7.4.3.32",
        "manifest_version_code" to "74332", "update_version_code" to "74332",
    )
    private val V74532 = mapOf(
        "version_code" to "74532", "version_name" to "7.4.5.32",
        "manifest_version_code" to "74532", "update_version_code" to "74532",
    )
    private val PGT = mapOf(
        "channel" to "vivo_8662_64", "device_type" to "PGT-AN10", "os_version" to "12",
    )
    private val REDMI = mapOf(
        "channel" to "update_64", "device_type" to "25053RT47C", "device_brand" to "Redmi",
        "os_version" to "16", "os_api" to "36", "os" to "android", "ssmix" to "a",
        "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
    )

    private fun summarize(text: String): String {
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
        val list = model.optJSONArray("video_list")
        val rows = (0 until (list?.length() ?: 0)).mapNotNull { i ->
            val row = list?.optJSONObject(i) ?: return@mapNotNull null
            val meta = row.optJSONObject("video_meta") ?: row
            "${meta.optString("codec_type", "?")} ${meta.optInt("vwidth")}x${meta.optInt("vheight")}"
        }
        return "code=$code 档位=${list?.length() ?: 0} [${rows.joinToString(", ")}]"
    }

    private fun post(label: String, id: String, device: Map<String, String>, version: Map<String, String>, machine: Map<String, String>) {
        val query = linkedMapOf("aid" to "8662", "app_name" to "novelread", "device_platform" to "android")
        query.putAll(version); query.putAll(machine)
        query["iid"] = device.getValue("iid"); query["cdid"] = device.getValue("cdid")
        query["device_id"] = device.getValue("device_id")
        val now = System.currentTimeMillis()
        query["_rticket"] = now.toString()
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
        println("注册成功 device_id=${registered.deviceId}；样本 $id；$HOST$PATH，UA 与正文四路相同")
        post("A 我们生产形态 7.4.3.32 + PGT-AN10", id, device, V74332, PGT)
        post("B 只升版本 7.4.5.32 + PGT-AN10", id, device, V74532, PGT)
        post("C 只换设备 7.4.3.32 + 25053RT47C", id, device, V74332, REDMI)
        post("D 上游形态 7.4.5.32 + 25053RT47C", id, device, V74532, REDMI)
    }
}
