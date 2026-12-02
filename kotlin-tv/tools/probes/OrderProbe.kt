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

// 2026-12-02 顺序实验。装机日志的形状是：一份新身份先撞 video_tab 三条域名（全空），
// 再用同一份身份走 POST player/v1（也空）；而本机单独只发那条 POST 的新身份每次都给五档。
// 这里按 App 的真实顺序复现一遍，判断「POST 也空」是接口本身的问题，还是同一份身份被前一条接口拒过之后连带被拒。
//
//   REPO=/storage/emulated/0/Work/.wt-main/kotlin-tv \
//     CLASS=com.hongguotv.core.OrderProbe \
//     sh "$DSH_WORKSPACE/.toolchain/scripts/run-any-probe.sh" OrderProbe [video_id]
object OrderProbe {
    private const val TAB_HOST = "api5-normal-sinfonlineb.fqnovel.com"
    private const val POST_HOST = "https://api5-normal-sinfonlinea.fqnovel.com"
    private const val POST_PATH = "/novel/player/multi_video_model/player/v1"
    private const val UA = "com.phoenix.read/73932 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()

    private fun verdict(text: String): String {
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
        return "code=$code 档位=${model.optJSONArray("video_list")?.length() ?: 0}"
    }

    private fun register(): Map<String, String> {
        val body = DeviceRegister.payload(VendorConstants.device)
        val request = Request.Builder().url(DeviceRegister.url())
        DeviceRegister.headers(body, VendorConstants.device).forEach { (k, v) -> request.header(k, v) }
        request.post(body.toRequestBody("application/octet-stream;tt-data=a".toMediaType()))
        val registered = http.newCall(request.build()).execute().use { response ->
            DeviceRegister.parse(String(response.body?.bytes() ?: ByteArray(0), Charsets.UTF_8), response.headers("Set-Cookie"))
        } ?: error("注册失败")
        println("  注册新身份 device_id=${registered.deviceId}")
        return mapOf(
            "device_id" to registered.deviceId, "iid" to registered.installId,
            "cdid" to UUID.randomUUID().toString(),
        )
    }

    private fun tabGet(label: String, id: String, device: Map<String, String>, signer: Signer) {
        val query = linkedMapOf(
            "video_id" to id, "video_id_type" to "0", "device_level" to "1",
            "need_all_video_definition" to "1", "need_mp4_align" to "0", "use_os_player" to "0",
            "video_platform" to "1024", "source" to "0", "from_video_id" to "",
        )
        val now = System.currentTimeMillis()
        // App 的 tabLadder 走 playbackRequest：query 是完整设备画像 + 73932 版本覆盖 + 这 9 项，
        // medusa 明文也从这份 query 里取设备字段，所以这里照它构造。
        val profile = VendorConstants.device + mapOf(
            "device_id" to device.getValue("device_id"), "iid" to device.getValue("iid"),
            "cdid" to device.getValue("cdid"),
            "version_code" to "73932", "manifest_version_code" to "73932",
            "update_version_code" to "73932", "pv_player" to "73932", "version_name" to "7.3.9.32",
        )
        val signed = signer.signPlayback("https://$TAB_HOST/reading/bookapi/video_tab/multi_video_model/v1/", profile + query, null, now)
        val builder = Request.Builder().url(signed.url).header("User-Agent", VendorConstants.APP_UA)
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        try {
            http.newCall(builder.build()).execute().use { response ->
                val body = response.body?.bytes() ?: ByteArray(0)
                println("  $label → HTTP ${response.code} body=${body.size} 字节  ${verdict(String(body, Charsets.UTF_8))}")
            }
        } catch (error: Exception) {
            println("  $label 请求失败 ${error.javaClass.simpleName} ${error.message?.take(80)}")
        }
    }

    private fun post(label: String, id: String, device: Map<String, String>, signer: Signer) {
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
        val url = (POST_HOST + POST_PATH).toHttpUrl().newBuilder()
            .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val signed = signer.signPlayback(POST_HOST + POST_PATH, query, bytes, now)
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", UA).header("Accept", "application/json").header("Content-Encoding", "gzip")
            .header("x-ss-stub", MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02X".format(it) })
        signed.headers.forEach { (k, v) -> request.header(k, v) }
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
        println("样本 $id")

        println("== 身份 1：照 App 的顺序，先 video_tab 再 POST ==")
        val first = register()
        val firstSigner = Signer(mobileV5 = true)
        tabGet("1a video_tab GET", id, first, firstSigner)
        post("1b 同一身份 POST player/v1", id, first, firstSigner)

        println("== 身份 2：反过来，先 POST 再 video_tab ==")
        val second = register()
        val secondSigner = Signer(mobileV5 = true)
        post("2a POST player/v1", id, second, secondSigner)
        tabGet("2b 同一身份 video_tab GET", id, second, secondSigner)
    }
}
