// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

// 内容数据访问入口：封装搜索、详情与播放信息请求；界面层通过此处获取内容数据。

import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray

/** 站点 CDN 在重定向时下发 ttwid 并拦截无 Cookie 的后续请求，内存 Cookie 罐使其自动流转。 */
internal class MemoryCookies : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    // RFC 语义：同名 + 同域 + 同路径的新 Cookie 替换旧值，而不是叠加。
    private fun List<Cookie>.replacedBy(cookies: List<Cookie>) =
        filter { kept -> cookies.none { it.name == kept.name && it.domain == kept.domain && it.path == kept.path } }
            .toMutableList()
            .also { it += cookies }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        store.compute(url.host) { _, kept -> kept.orEmpty().replacedBy(cookies) }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return store[url.host].orEmpty().filter { it.expiresAt > now }
    }

    /** 空响应重试前丢掉半失效的 ttwid 会话，让 CDN 重新下发一份，而不是反复拿空页。 */
    fun clear() = store.clear()
}

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()
internal fun cleanUrl(s: String) = s.replace("\\/","/").replace("\\u002F","/",ignoreCase=true).replace("\\u0026","&").replace("&amp;","&")
data class Series(val id: String, val title: String, val cover: String = "", val description: String = "", val badge: String = "", val tags: String = "") {
    fun toJson() = JSONObject().put("id",id).put("title",title).put("cover",cover).put("description",description).put("badge",badge).put("tags",tags)
    companion object { fun fromJson(o: JSONObject) = Series(o.str("id"),o.str("title"),o.str("cover"),o.str("description"),o.str("badge"),o.str("tags")) }
}
/** episodeNumbers 只出现在离线详情里：断网时剧集列表由本地缓存拼出来，集号来自缓存元数据，
 *  而不是列表里的位置——缓存了第 145 集，列表第一项仍然是「第 145 集」，不是「第 1 集」。 */
data class Detail(val series: Series, val episodes: List<String>, val episodeNumbers: List<Int>? = null)
data class RankPosition(val rank: Int?, val heat: String, val metrics: String = "")
data class ComicRanking(val positions: Map<String,RankPosition>, val totalPages: Int, val updatedText: String)
data class TrialHint(val episodeId: String,val episodeCount: Int)
data class CatalogPage(val items: List<Series>, val hasMore: Boolean, val ranking: ComicRanking? = null, val discovery: DiscoveryInfo? = null,val trialHints: Map<String,TrialHint> = emptyMap())
data class StreamInfo(val url: String, val key: ByteArray?, val quality: String)
/** One playable rendition; width/height are the coded dimensions when the API reports them. */
data class Rendition(val quality: Int, val codec: String, val width: Int?, val height: Int?, val url: String, val key: ByteArray?) {
    fun toStreamInfo() = StreamInfo(url, key, if(quality > 0) "${quality}P" else "自动")
}
/**
 * 一集的全部可播放清晰度。选档不预判设备能力。
 *
 * 主仓库那条路（server/vendor/hongguo.cjs 的 resolveStream）从不问设备解不解得了：按清晰度排好序，
 * 直接给最高的一档，解不成再退。这部剧有二十来集源里只给 1924x1080 一档，主仓库在电视上播得开，
 * 而照厂商报的 1920 上限做静态判定会连试都不试就判它失败。所以这里照主仓库的办法：
 * 按设置取最高的一档，失败沿阶梯往下走，谁都不被预先排除。
 *
 * 唯一影响顺序的是「这台设备真解过、确实失败过」的档——那是实测到的事实，不是猜测，
 * 所以它排在后面，但仍然会试：解码器偶尔在另一次数里就接住了。
 */
class StreamLadder(val renditions: List<Rendition>) {
    // Ascending order: a greater element is the better tier (higher quality, h264 over others).
    // maxWithOrNull picks the best tier; minWithOrNull yields the closest-below fallback.
    private val better = compareBy<Rendition> { it.quality }.thenBy { if(it.codec in AVC_LABELS) 1 else 0 }
    private val avcFirst = compareBy<Rendition> { if(it.codec in AVC_LABELS) 0 else 1 }
    private fun bestOf(list: List<Rendition>) = list.maxWithOrNull(better)
    /** [failed] only reorders. A rendition that really failed on this device is tried later, never dropped. */
    fun select(maxQuality: Int, failed: (Rendition) -> Boolean = { false }): Rendition? {
        val within = renditions.filter { it.quality in 1..maxQuality }
        return bestOf(within.filterNot(failed)) ?: bestOf(within)
            ?: bestOf(renditions.filter { it.quality <= 0 })
            ?: renditions.minWithOrNull(better)
    }
    /** select() first, then every lower or equal tier best-first. Nothing is filtered out. */
    fun playbackOrder(maxQuality: Int, failed: (Rendition) -> Boolean = { false }): List<Rendition> {
        val pick = select(maxQuality, failed) ?: return emptyList()
        val alternates = renditions.filter { it !== pick && it.quality <= pick.quality }
            .sortedWith(compareBy({ failed(it) }, { r: Rendition -> -r.quality }).thenComparing(avcFirst))
        return listOf(pick) + alternates
    }
    companion object { private val AVC_LABELS = setOf("h264", "avc", "avc1", "avc3") }
}
class ContentHttpException(val statusCode: Int): IOException("内容请求失败（HTTP $statusCode）")
/**
 * HTTP 200 with no body: the website renderer failed transiently; safe to retry.
 *
 * 状态码、字节数与服务端 logid 都带上：同一个「播不了」背后可能是 CDN 软拦、身份不被认、
 * 或这一集本身没有资源，只有这三行数字能把它们分开。logid 是字节系网关给每次请求的编号，
 * 拿着它才能确认服务端真的收到并处理了这个请求。
 */
internal class EmptyContentException(
    val statusCode: Int = 0,
    val bytes: Int = -1,
    val serverLogId: String = "",
): IOException(
    "内容响应为空" + (if (statusCode > 0)
        "（HTTP $statusCode，响应 $bytes 字节" +
            (if (serverLogId.isNotBlank()) "，服务端 logid $serverLogId" else "") + "）"
    else "")
)
class SearchSessionExpiredException: IOException("搜索结果已过期，请从第 1 页重新搜索")
/** 搜索和播放一样只认注册下发的身份；注册失败时单独报，别显示成「网络失败」或 HTTP 5xx。 */
class SearchIdentityException(cause: Throwable? = null): IOException("搜索需要先完成设备注册，请稍后重试", cause)
/** 播放接口偶发 HTTP 200 空响应：换新签名重读，仍空才报成这个独立类别。 */
class EmptyPlaybackResponseException: IOException("播放接口暂时返回空响应，请稍后重试")
/**
 * 参数与签名都对，服务端仍拒绝下发清晰度（实测 code=110001）。
 * 2026-11-09 实测：这个接口对**匿名请求**每一集都回 110001——同一台手机上 3 部剧各前 3 集
 * 加上之前那集全部被拒，换注册身份、换 Cookie 形态都不变；登录带上账号身份后同一集立刻能取到。
 * 所以它只在已登录时按可重试处理，未登录时直接报成 [PlaybackLoginRequiredException]。
 */
class PlaybackRejectedException(val code: Int): IOException("播放接口暂不可用（错误码 $code）")
/**
 * 响应不是空的、参数与签名也都对，但里面读不出这一集的播放模型。
 * 它不算 [addressRefusal] 那种「服务端拒绝了这个身份」：那种形态在未登录时报的是「去登录」，
 * 这种是响应形状不对，报出来的就是它自己。
 */
class PlaybackNoModelException: IOException("播放接口没有给出可用的播放模型")
/** 取址接口不接受匿名请求：未登录时每一集都被回 110001，登录后同一集立刻取到清晰度。 */
class PlaybackLoginRequiredException: IOException("播放需要登录红果账号")
/** A board page never recovered; [partial] holds the rows that did load, labelled by pagesRead. */
class IncompleteRankSnapshotException(message: String,val partial: RankSnapshot): IOException(message)

class ContentRepository(
    val http: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .cookieJar(MemoryCookies())
            .build(),
    private val clock: () -> Long = System::currentTimeMillis,
    // 播放身份必须来自设备注册，并由调用方在首页与全屏之间共享同一份。
    private val playbackSession: PlaybackDeviceSession = PlaybackDeviceSession(),
    /**
     * 已登录时给出账号 Cookie（`sessionid` 等），取址会带上它。
     * 实测对照：同一台设备、同一集，官方 App（带账号身份）一次就取到清晰度，
     * 我们这种纯匿名请求约十次里只有三四次回 `code=0`，其余是 HTTP 200 空正文。
     */
    private val accountCookie: () -> String = { "" },
    /** 每次取址尝试的形态（换没换身份、带没带账号 Cookie、结果如何）交给调用方记录。 */
    private val onPlaybackAttempt: (String) -> Unit = {},
    /**
     * 这台设备真播通过过的私有编码。给了它就不必为同一编码反复要兼容模型。
     * 默认只在进程内；app 层传入持久实现后，冷启动第一次取址也不会再付这笔钱。
     */
    private val codecMemory: CodecMemory = CodecMemory.inProcess(),
) {
    private val signer = Signer()
    // 取址结果的缓存，照主仓库的 streamCache：5 分钟、最多 100 集。签名地址在这之内还有效，
    // 失败重试会带 fresh 绕开它，所以缓存不会让重试变成拿同一个过期地址再试一次。
    private val ladderCache = LinkedHashMap<String, Pair<Long, StreamLadder>>()
    private val ladderTtlMs = 5 * 60 * 1000L
    private val ladderCacheMax = 100

    // 榜单页偶发被 CDN 软拦截（空响应或挂起到超时）：收紧超时并单次重试，
    // 让整榜失败在最坏约 15 秒内暴露，而不是分钟级的全局超时。
    private val rankHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val site = "https://hongguoduanju.com"
    private val PLAYER_HOST = "https://api5-normal-sinfonlineb.fqnovel.com"
    /**
     * 取址域名的健康度，语义照主仓库的 `PlaybackRoutes`：候选是 [PlayRetryPlan.hosts] 那三条入口，
     * 回空正文的那条冷却 30 秒、其它失败冷却 5 秒，取址按冷却最短的先试。
     * 主仓库那份还区分 GET 路由与 POST 路由，本仓库这条接口只用 GET，所以只留域名这一层。
     */
    private val playbackHostBlocked = ConcurrentHashMap<String, Long>()
    private fun playbackHosts(now: Long) = PlayRetryPlan.hosts.sortedBy { playbackHostBlocked.getOrDefault(it, 0L) }
    private fun playbackHostFailed(host: String, now: Long, empty: Boolean) {
        playbackHostBlocked[host] = now + if (empty) 30_000L else 5_000L
    }
    private fun playbackHostSucceeded(host: String) { playbackHostBlocked.remove(host) }
    /**
     * 要靠厂商自带解码库才解得出视频轨的私有编码。官方 App 包里带着这两个解码器
     * （libByteVC1_dec.so、libbyteVC2dec.so）配它自己的播放器，系统播放器没有。
     */
    private val vendorOnlyCodecs = setOf("bytevc1","bvc1","bytevc2","bvc2")
    /**
     * 兼容请求失败后的冷却。旧接口对全档私有编码的集实测一律回 HTTP 200 + 0 字节，
     * 一次 1 秒上下；同一进程里每一集都问一遍，就是把同一笔钱付十遍。
     * 失败一次就先不再问，冷却期过后（或换到一种没试过的编码时）再问。
     */
    private var compatibleRetryBlockedUntil = 0L
    private val compatibleRetryCooldownMs = 10 * 60 * 1000L
    private val suggestionWebId = UUID.randomUUID().toString()
    private data class SearchCursor(val searchId: String, val passback: String, val offset: Int?, val updatedAt: Long)
    private val searchCursors=linkedMapOf<Triple<ContentType,String,Int>,SearchCursor>()
    private fun text(url: String, signed: Signer.Request? = null, retryTransient: Boolean = false, retries: Int = 1, client: OkHttpClient = http,
        headers: Map<String,String> = emptyMap()): String {
        // 同名头只留一份：OkHttp 的 header() 是追加，先合并成一张表再写。
        val merged = linkedMapOf("User-Agent" to VendorConstants.VIDEO_UA,"Accept-Language" to "zh-CN,zh;q=0.9")
        merged.putAll(headers)
        signed?.headers?.let { merged.putAll(it) }
        val request = Request.Builder().url(url)
        merged.forEach { (k,v) -> request.header(k,v) }
        signed?.body?.let { request.post(it.toRequestBody("application/json; charset=utf-8".toMediaType())) }
        // 榜单用收紧超时的专用客户端，其余请求沿用默认客户端。
        fun fetch() = RequestScope.execute(client.newCall(request.build())) { response ->
            if (!response.isSuccessful) throw ContentHttpException(response.code)
            val body = response.body ?: throw EmptyContentException(response.code)
            if (body.contentLength() > 16*1024*1024) throw IOException("内容响应过大")
            val input=body.byteStream(); val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(8192)
            while(out.size()<=16*1024*1024) { val n=input.read(buffer); if(n<0) break; out.write(buffer,0,n) }; val bytes=out.toByteArray()
            if(bytes.size > 16*1024*1024) throw IOException("内容响应过大")
            // Ranking pages intermittently answer HTTP 200 with an empty body while the
            // server renderer restarts; retry it instead of reporting broken content.
            if(bytes.isEmpty()) throw EmptyContentException(
                response.code, bytes.size, response.header("x-tt-logid").orEmpty())
            String(bytes,Charsets.UTF_8)
        }
        var attempt=0
        while(true) {
            try { return fetch() } catch (e: IOException) {
                val temporary=e is java.net.SocketTimeoutException || e is java.net.SocketException ||
                    e is java.net.UnknownHostException || e is EmptyContentException ||
                    (e is ContentHttpException && e.statusCode in setOf(500,502,503,504))
                if(!retryTransient || !temporary || attempt>=retries || Thread.currentThread().isInterrupted) throw e
                // Bounded retries of the same read-only page; navigation still cancels its scope.
                attempt++
                // 200 空响应多半是 CDN 拿着半失效的 ttwid 会话软拦截：先丢掉会话再重读，
                // 让服务端重新下发 Cookie，而不是原样重放同一个被拦的请求。
                if(e is EmptyContentException) (http.cookieJar as? MemoryCookies)?.clear()
                try { Thread.sleep(700L*attempt) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt();throw java.io.InterruptedIOException("请求已取消")
                }
            }
        }
    }
    private fun router(url: String) = extractRouter(text(url)).getJSONObject("loaderData")
    private fun card(item: JSONObject): Series {
        val o=item.optJSONObject("video_data") ?: item
        val count=o.optInt("episode_cnt",o.optJSONObject("series_episode_info")?.optInt("episode_cnt",0) ?: 0)
        val tags=o.optJSONArray("tags") ?: o.optJSONArray("category_list") ?: JSONArray()
        return Series(o.str("series_id"),o.str("series_name").ifEmpty { o.str("series_title").ifEmpty { item.str("name") } },cleanUrl(o.str("series_cover")),o.str("series_intro"),o.str("episode_right_text").ifEmpty { if(count>0) "全 ${count} 集" else "" },(0 until minOf(tags.length(),5)).joinToString(" · ") { tags.optJSONObject(it)?.str("name") ?: tags.optString(it) })
    }
    private fun valid(rows: List<Series>) = rows.filter { it.id.matches(Regex("[0-9]{1,30}")) && it.title.isNotBlank() }.distinctBy { it.id }
    fun comicRanking(page: Int = 1): CatalogPage {
        require(page in 1..100)
        return ComicRank.parse(text("$site/rank/hot-comic-drama?page=$page",retryTransient=true,retries=2),page)
    }
    fun rankPage(board: RankBoard,page: Int=1): CatalogPage {
        require(page in 1..100)
        // 榜单页偶发被 CDN 软拦截（空响应或挂起）：走收紧超时的专用客户端并有限重试，
        // ttwid 会话 Cookie 由内存 Cookie 罐随重定向自动携带。
        return ComicRank.parse(text("$site/rank/${board.route}?page=$page",retryTransient=true,retries=1,client=rankHttp),page,board)
    }
    fun rankSnapshot(board: RankBoard): RankSnapshot {
        val first=rankPage(board)
        val meta=first.ranking ?: throw IOException("榜单信息缺失")
        // Public boards currently expose 100 entries across five pages. Never claim
        // a complete board if the upstream size changes beyond this bounded request.
        if(meta.totalPages>5) throw IOException("榜单页数已变化，请稍后重试")
        val rows=first.items.toMutableList()
        val positions=meta.positions.toMutableMap()
        var read=1
        val failed=mutableListOf<Int>()
        for(page in 2..meta.totalPages) {
            if(Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("请求已取消")
            // One flaky page must not discard every other page of the same board.
            val next=try { rankPage(board,page) } catch(_: IOException) { failed+=page; continue }
            if(next.ranking?.totalPages!=meta.totalPages) { failed+=page; continue }
            rows+=next.items; positions.putAll(next.ranking.positions); read++
        }
        val snapshot=RankSnapshot(board,rows.distinctBy { it.id },meta.copy(positions=positions),read,meta.totalPages)
        // A partly read board is still reported as a failure, but it carries the rows that did
        // arrive so the UI can show them clearly labelled as partial instead of an empty board.
        if(failed.isNotEmpty()) throw IncompleteRankSnapshotException("第 ${failed.joinToString("、")} 页读取失败",snapshot)
        return snapshot
    }
    fun home(page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(page in 1..100)
        if(type==ContentType.COMIC) return comicRanking(page)
        val data=router("$site/category?tab=1&sort_type=1"+if(page>1) "&page=$page" else "")
        val section=data.optJSONObject("category_page") ?: data.optJSONObject("category_$") ?: throw IOException("首页数据结构已变化")
        val rows=section.optJSONArray("recommendList") ?: section.optJSONObject("categoryData")?.optJSONArray("recommendList") ?: throw IOException("首页数据暂不可用")
        val items=valid(rows.objects().map(::card))
        val lastPage=section.optJSONObject("pagination")?.optInt("totalPages",100) ?: 100
        return CatalogPage(items,items.isNotEmpty() && page<minOf(lastPage,100))
    }
    fun filteredDiscovery(selection: DiscoverySelection,cursor: DiscoveryCursor?=null): FilteredDiscoveryPage {
        val values=VendorConstants.device.toMutableMap()
        for(key in listOf("version_code","manifest_version_code","update_version_code","pv_player")) values[key]="73532"
        values["version_name"]="7.3.5.32"
        val signed=signer.sign("https://api5-normal-sinfonlineb.fqnovel.com/reading/distribution/category/landpage/v/",
            values,selection.request(cursor).toString().toByteArray(Charsets.UTF_8))
        return FilteredDiscoveryParser.parse(text(signed.url,signed,retryTransient=true),cursor)
    }
    fun discover(category: DramaCategory,topic: String="",page: Int=1): CatalogPage {
        require(page in 1..100 && (topic.isEmpty() || topic.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*"))))
        val path="/category/${category.route}"+if(topic.isBlank()) "" else "/$topic"
        val data=router("$site$path?page=$page")
        val section=data.optJSONObject("category_$") ?: data.optJSONObject("category_page") ?: throw IOException("分类找剧数据已变化")
        val info=DiscoveryParser.info(section,category,topic,page)
        val rows=section.optJSONArray("recommendList") ?: throw IOException("分类剧集列表缺失")
        val items=valid(rows.objects().map(::card))
        if(rows.length()>0 && items.isEmpty()) throw IOException("分类剧集格式已变化")
        return CatalogPage(items,items.isNotEmpty() && page<info.totalPages,discovery=info)
    }
    fun search(keyword: String, page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..100)
        // 网页搜索 JSON 接口（/api/search/result）2026-10-30 起被风控关闭：不带签名的请求一律回
        // HTTP 503 {"code":"signature_configuration_unavailable","message":"Search risk control ..."}，
        // 界面上就是「内容请求失败（HTTP 503）」。App 接口按注册身份放行（实测注册后同关键词
        // 200 + 完整结果），所以搜索只走 App 接口，不再回退到那个已经不可用的网页接口。
        return appSearch(keyword,page,type)
    }
    /** Anonymous first-party website suggestions; pinyin matching is provided by the server. */
    fun searchSuggestions(keyword: String): List<String> {
        val clean=keyword.trim()
        if(clean.isEmpty()) return emptyList()
        require(clean.length<=80)
        val raw=text("$site/incent_resource/suggestion?app_id=8662&web_id=$suggestionWebId&query=${Signer.encode(clean)}&count=8")
        val rows=JSONObject(raw).optJSONArray("suggest_list") ?: throw IOException("搜索联想暂不可用")
        return rows.objects().map {
            it.str("name").ifBlank { it.optJSONArray("display_words")?.optString(0).orEmpty().trim() }
        }.filter { it.isNotBlank() && it.length<=80 }.distinct().take(8)
    }
    /**
     * 旧版网页搜索 JSON 接口。**2026-10-30 起服务端风控关闭**：不带签名的请求一律
     * HTTP 503 `signature_configuration_unavailable`，[search] 已经不再回退到它。
     * 保留这个入口只给诊断工具与回归测试用，App 的正常搜索不要再调用它。
     */
    fun searchAll(keyword: String, page: Int = 1): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..100)
        val raw=text("$site/api/search/result?query=${Signer.encode(keyword)}&page=$page",retryTransient=true)
        val section=try { JSONObject(raw) } catch (_: Exception) { throw IOException("搜索响应格式已变化，请稍后重试") }
        if(section.has("pageNum") && section.optInt("pageNum")!=page) throw IOException("搜索页码不匹配，请重新搜索")
        val rows=section.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
        val items=valid(rows.objects().map(::card))
        val more=when {
            section.has("hasMore") -> section.optBoolean("hasMore")
            section.optInt("totalPages")>0 -> page<section.optInt("totalPages")
            else -> page<100
        }
        return CatalogPage(items,items.isNotEmpty() && page<100 && more)
    }
    /**
     * 搜索身份：和播放共用 [PlaybackDeviceSession] 注册下来的那一套 `device_id` / `iid` / `cdid`。
     * 用 [VendorConstants.device] 里那对写死的旧身份，接口只回 HTTP 200 + 0 字节（见 [DeviceRegister]）。
     */
    private fun searchIdentity(): Map<String,String> = try {
        playbackSession.profile(http).values
    } catch (e: PlaybackDeviceRegistrationException) {
        throw SearchIdentityException(e)
    }
    private fun appSearch(keyword: String, page: Int, type: ContentType): CatalogPage {
        val values=searchIdentity().toMutableMap()
        for(k in listOf("version_code","manifest_version_code","update_version_code","pv_player")) values[k]="72232"
        values["version_name"]="7.2.2.32"
        values.putAll(linkedMapOf("query" to keyword,"count" to "20","offset" to ((page-1)*20).toString(),"tab_type" to type.searchTab.toString(),"bookshelf_search_plan" to "4","use_correct" to "true","user_is_login" to "0"))
        val cursor=synchronized(searchCursors) {
            val now=clock()
            searchCursors.entries.removeAll { now-it.value.updatedAt>300000 || (page==1 && it.key.first==type && it.key.second==keyword) }
            searchCursors[Triple(type,keyword,page-1)]
        }
        if(type==ContentType.COMIC && page>1 && cursor==null) throw SearchSessionExpiredException()
        cursor?.let {
            if(it.searchId.isNotBlank()) values["search_id"]=it.searchId
            if(it.passback.isNotBlank()) values["passback"]=it.passback
            it.offset?.takeIf { offset -> offset>=0 }?.let { offset -> values["offset"]=offset.toString() }
        }
        val signed=signer.sign("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",values)
        // 身份被服务端收回时会退化成 HTTP 200 + 0 字节；单独报清楚，别显示成「搜索格式异常」。
        val raw=try { text(signed.url,signed) } catch (e: EmptyContentException) { throw IOException("搜索接口返回空响应，请稍后重试") }
        val data=JSONObject(raw)
        if(data.optInt("code",-1)!=0) throw IOException("搜索接口暂不可用")
        val tabs=data.optJSONArray("search_tabs") ?: data.optJSONObject("data")?.optJSONArray("search_tabs") ?: throw IOException("搜索格式异常")
        val tab=tabs.objects().firstOrNull { it.optInt("tab_type")==type.searchTab } ?: throw IOException("${type.label}搜索暂不可用")
        val list=mutableListOf<Series>()
        for(cell in (tab.optJSONArray("data") ?: JSONArray()).objects()) {
            val cells=mutableListOf(cell)
            runCatching { JSONObject(cell.str("lynx_data")).optJSONArray("cell_data")?.objects() }.getOrNull()?.let { cells.addAll(it) }
            for(row in cells) {
                val video=row.optJSONArray("video_data")?.objects()?.firstOrNull() ?: continue
                val id=video.str("series_id").ifEmpty { row.str("book_id").ifEmpty { row.str("search_result_id") } }
                val title=row.optJSONObject("search_high_light")?.optJSONObject("title")?.str("text").orEmpty().ifEmpty { video.str("title").ifEmpty { row.str("cell_name") } }
                val count=video.optInt("episode_cnt")
                list+=Series(id,title,cleanUrl(video.str("cover").ifEmpty { video.str("cover_url") }),video.str("video_desc"),if(count>0) "全 $count 集" else video.str("rec_text"),video.str("sub_title"))
            }
        }
        synchronized(searchCursors) {
            searchCursors[Triple(type,keyword,page)]=SearchCursor(tab.str("search_id"),tab.str("passback"),tab.str("next_offset").toIntOrNull(),clock())
            while(searchCursors.size>100) searchCursors.remove(searchCursors.keys.first())
        }
        return CatalogPage(valid(list),tab.optBoolean("has_more",false) && page<100)
    }
    private val relatedCache=linkedMapOf<String,List<RelatedWork>>()
    fun related(id: String,force: Boolean=false): List<RelatedWork> {
        require(id.matches(Regex("[0-9]{1,30}")))
        if(!force) synchronized(relatedCache) { relatedCache[id]?.let { return it } }
        var failure: Exception?=null
        val values=VendorConstants.device.toMutableMap().apply {
            for(key in listOf("version_code","manifest_version_code","update_version_code","pv_player")) put(key,"72232")
            put("version_name","7.2.2.32")
            putAll(mapOf("scene" to "10","from" to "detail_page_more_related","book_id" to id,
                "new_search_middle_page" to "false","bookstore_tab_type" to "0","query_history_removed" to "false",
                "user_is_login" to "0","bookstore_tab" to "0","search_middle_page_version" to "0",
                "pad_column_detail" to "0","hot_word_exchange" to "false","device_level" to "3",
                "limit" to "0","offset" to "0","is_horizontal_screen" to "false","reader_single_col_from_ip_strategy" to "false"))
        }
        for(host in listOf("api5-normal-sinfonlinec.fqnovel.com","api5-normal-hl.fqnovel.com","api5-normal-lf.fqnovel.com")) {
            try {
                val request=signer.sign("https://$host/reading/bookapi/plan/v:version/",values)
                val raw=text(request.url,request)
                if(raw.isBlank()) { failure=IOException("相关作品接口暂无响应"); continue }
                val rows=RelatedWorks.parse(raw,id)
                synchronized(relatedCache) {
                    if(relatedCache.size>=8) relatedCache.remove(relatedCache.keys.first())
                    relatedCache[id]=rows
                }
                return rows
            } catch(problem: Exception) {
                if(Thread.currentThread().isInterrupted) throw problem
                failure=problem
            }
        }
        throw IOException("相关作品暂时无法加载，请重试",failure)
    }
    /**
     * 剧集详情：元信息与全集分集。
     *
     * 2026-12-16 起站方把官网详情页 `/detail?series_id=` 连同播放器页 `/player/<series>/<episode>` 一起换成了客户端渲染。
     * 未登录、没执行过页面里那份 `byted_acrawler` 反爬脚本（`_$jsvmprt` 字节码算出 `__ac_signature` 再 `location.reload()`）
     * 的抓取只能拿到一份 72KB 的挑战页，里面没有 `_ROUTER_DATA`，界面上就是「暂时无法加载，请检查网络后重试。」
     * 下面一行「页面没有内容数据」。同一时刻首页 `/category` 与榜单 `/rank` 仍是服务端渲染，
     * 换 UA、带 Referer、带上 ttwid、或自己往 Cookie 里塞一个 `__ac_signature` 都不放行这两页（本机逐个试过）。
     *
     * 于是元信息改走站方 App 自己在用的书籍详情接口（[bookMeta]，与目录接口同一族签名、同一个浏览身份，
     * 不需要登录也不需要注册播放设备），分集继续走 [directoryEpisodes]。网页详情页 [webDetail] 留在后面兜底：
     * 站方哪天恢复服务端渲染它照旧能用，旧那条路径的测试也照旧成立。
     */
    fun detail(id: String): Detail {
        require(id.matches(Regex("[0-9]{1,30}")))
        appDetail(id)?.let { return it }
        return webDetail(id)
    }
    /** 站方 App 的书籍详情接口 `/reading/bookapi/detail/v/?book_id=`，见 [detail] 的说明。 */
    private fun appDetail(id: String): Detail? {
        val meta=bookMeta(id) ?: return null
        val episodes=directoryEpisodes(id) ?: return null
        return Detail(meta.copy(id=id,badge="全 ${episodes.size} 集"),episodes)
    }
    /**
     * 元信息来自书籍详情接口的 `data`：`book_name` 是片名，`abstract` 是简介，`tags`/`category` 是标签，
     * `thumb_url` 是竖版海报，`final_chapter_number` 是集数。2026-12-16 本机对真人剧与漫剧各取样本，
     * 三条域名都有 `code=0`，集数与目录接口给出的分集条数一致。
     * 缺片名以外的字段不应当放弃这条路径：封面或简介缺失时界面本来就允许留空。
     */
    private fun bookMeta(bookId: String): Series? {
        val values=VendorConstants.device.plus(mapOf("book_id" to bookId))
        for(host in PlayRetryPlan.hosts) {
            try {
                val request=signer.sign("https://$host/reading/bookapi/detail/v/",values)
                parseBookDetail(text(request.url,request))?.let { return it }
            } catch(problem: Exception) {
                if(Thread.currentThread().isInterrupted) throw problem
            }
        }
        return null
    }
    private fun parseBookDetail(raw: String): Series? {
        val root=runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if(root.optInt("code",-1)!=0) return null
        val book=root.optJSONObject("data") ?: return null
        val title=book.str("book_name").ifEmpty { book.str("original_book_name") }
        if(title.isBlank()) return null
        val cover=listOf("thumb_url","expand_thumb_url","detail_page_thumb_url").map { book.str(it) }
            .firstOrNull { it.startsWith("http") }.orEmpty()
        val count=listOf("final_chapter_number","drama_chapter_number","chapter_number").firstNotNullOfOrNull { key ->
            val value=book.opt(key)
            (value as? Number)?.toInt() ?: value?.toString()?.toIntOrNull()
        }?.takeIf { it>0 } ?: 0
        val tags=book.str("tags").ifEmpty { book.str("pure_category_tags") }.ifEmpty { book.str("category") }
            .split(',', '，').map { it.trim() }.filter { it.isNotBlank() }.distinct().take(5).joinToString(" · ")
        return Series(book.str("book_id"),title,cleanUrl(cover),
            book.str("abstract").ifEmpty { book.str("book_abstract_v2") },
            if(count>0) "全 $count 集" else "",tags)
    }
    /** 旧的网页详情页路径，2026-12-16 起在真机上会被反爬挑战页挡住，见 [detail]。 */
    private fun webDetail(id: String): Detail {
        require(id.matches(Regex("[0-9]{1,30}")))
        val o=router("$site/detail?series_id=$id").optJSONObject("detail_page")?.optJSONObject("seriesDetail") ?: throw IOException("剧集详情暂不可用")
        val raw=o.optJSONArray("vid_list")
        val numeric=Regex("[0-9]{1,30}")
        val webEpisodes=raw?.let { rows -> (0 until rows.length()).map { rows.optString(it) } }.orEmpty()
        val episodes=if(webEpisodes.isNotEmpty() && webEpisodes.all { it.matches(numeric) } && webEpisodes.distinct().size==webEpisodes.size) {
            webEpisodes
        } else {
            // 2026-11-27 起站方官网详情页的 `vid_list` 换成了只有几条的 `v1_` 混淆串，不再下发全集纯数字 id
            // （本机与上游实测都是 3 条，而同一页的 `episode_cnt` 仍写着 300）。
            // 剧集元信息继续用官网详情页，分集改走站方 App 自己在用的目录接口。
            directoryEpisodes(id) ?: throw IOException("分集数据异常")
        }
        return Detail(card(o).copy(id=id),episodes)
    }
    /**
     * 站方 App 目录接口 `/reading/bookapi/directory/all_items/v/?book_id=&need_version=true`。
     *
     * 只要 v4 那一族签名，不需要注册设备、不需要账号，也不消耗发号配额。
     * 实测对首页现取的 12 部真实剧集全部给出全量纯数字分集（88 到 1000 集），
     * 与详情页自称的 `episode_cnt` 一致。
     */
    private fun directoryEpisodes(bookId: String): List<String>? {
        val values=VendorConstants.device.toMutableMap().apply { put("book_id",bookId); put("need_version","true") }
        for(host in PlayRetryPlan.hosts) {
            try {
                val request=signer.sign("https://$host/reading/bookapi/directory/all_items/v/",values)
                parseDirectoryEpisodes(text(request.url,request))?.let { return it }
            } catch(problem: Exception) {
                if(Thread.currentThread().isInterrupted) throw problem
            }
        }
        return null
    }
    /** 这条接口有两种响应形态：带 `code=0` 的，和没有 `code` 字段但 `message=SUCCESS` 的。 */
    private fun parseDirectoryEpisodes(raw: String): List<String>? {
        if(raw.isBlank()) return null
        val root=runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if(root.has("code") && root.optInt("code",-1)!=0) return null
        if(!root.has("code") && !root.optString("message").equals("SUCCESS",ignoreCase=true)) return null
        val items=root.optJSONObject("data")?.optJSONArray("item_data_list") ?: return null
        if(items.length()==0) return null
        val numeric=Regex("[0-9]{1,30}")
        val ids=linkedSetOf<String>()
        for(index in 0 until items.length()) {
            val itemId=items.optJSONObject(index)?.optString("item_id")?.trim().orEmpty()
            if(!itemId.matches(numeric)) return null
            ids+=itemId
        }
        return if(ids.isEmpty()) null else ids.toList()
    }
    fun stream(id: String, maxQuality: Int = 1080, failed: (Rendition) -> Boolean = { false }): StreamInfo {
        val selected=streamLadder(id).select(maxQuality,failed) ?: throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        val info=selected.toStreamInfo()
        return if(selected.quality>maxQuality) info.copy(quality=info.quality+"（兼容资源）") else info
    }
    /**
     * 取址请求带的签名头族。
     *
     * 站方对这两族的放行会按时间整段翻转，两条都是路，不是二选一：
     * - 2026-11-23 的四路对照：v5 三头回 22070 字节完整模型，旧族与不签名回 0 字节
     *   （kotlin-tv/PLAYBACK_V5.md 的 2026-11-23 一节）。
     * - 2026-12-02 晚同一形态的四路对照：旧族回 23067 字节完整模型，v5 三头、不签名、
     *   v5 三头再补旧族头全部回 0 字节（tools/probes/PlaybackSignatureProbe.kt）。
     *
     * 所以两条都留着，先问哪一条由 [preferredFamilies] 按上一次实际给结果的那条排。
     */
    internal enum class SignatureFamily {
        /** `x-khronos` / `x-helios` / `x-medusa`，正文摘要按空内容算。 */
        V5,

        /** `x-argus` / `x-ladon` / `x-khronos` + `x-ss-req-ticket`，由 [PlayerSigner] 真算，不带 medusa/helios/gorgon。 */
        PLAYER,
        ;

        /** 日志里要写的就是这件事本身：这一条请求带的是哪一族。 */
        val label: String get() = if (this == V5) "v5 签名头" else "旧族签名头"
    }
    /**
     * 取址请求的公共形态：签名器由**这份注册身份**构造并在同一会话里复用，
     * 于是 query 里的 `device_id` / `iid` 和 medusa 明文里的那一对始终一致（服务端按身份核对两者）。
     * 版本参数与 UA 换成播放器那一套（主仓库 2026-11-06 起同样如此），query 不再带 `ts`。
     *
     * 2026-11-11 起服务端进一步校验**真签名**：`Signer` 那套 `x-argus` 只是 `base64(时间戳)`，
     * 当时和占位的 `x-gorgon` 一起出现时请求被判不可信，直接回 HTTP 200 + 0 字节
     * （详情、注册都正常，只有播放模型被静默丢弃）。旧族形态因此用的是 [PlayerSigner] 真算的那一套，
     * 不是 Signer 里那组占位头。
     *
     * 2026-11-23 起取址只带 v5 那一族：`x-khronos` / `x-helios` / `x-medusa`，正文摘要按空内容算，
     * 不带 `x-argus` / `x-ladon` / `x-gorgon`。依据是同一份新注册身份、同一个域名、同一份参数下
     * 只换签名头族的四路对照（见 kotlin-tv/PLAYBACK_V5.md 的 2026-11-23 一节）：
     * v5 三头回 22070 字节完整模型；`argus`+`ladon`+`gorgon`+`khronos` 回 0 字节；不签名回 0 字节；
     * v5 三头再额外补上 `argus`/`ladon` 仍然给数据——所以决定因素是**有没有 medusa/helios**，
     * 不是「多带一个头就被判伪造」。
     *
     * 2026-12-02 晚这条「只带 v5」被同一形态的对照推翻（见 [SignatureFamily]）：那天上午 v5 给结果、
     * 旧族全空，晚上正好反过来，同一份身份、同一个域名、同一份参数，只有签名头族不同。
     * 「只带 v5」和「只带旧族」都是把一条时间窗当成了固定规律。现在按 [family] 两条都发得出。
     *
     * 这里更正两条此前的记录：本函数曾按主仓库 tsukiyo-zero/hongguoTV 的说法把 medusa/helios
     * 称作「伪造痕迹」并停发（PR #51），也在更早的版本引用过 charlie901208/HGTV 的相反结论。
     * 两次都只在一部分请求形态上成立；2026-11-23 那次四路对照下，停发 medusa/helios 正是取址全空的原因。
     */
    private fun playbackRequest(
        base: String,
        identity: PlaybackDeviceSession.Profile,
        extra: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        family: SignatureFamily = SignatureFamily.V5,
    ): Signer.Request {
        val profile = identity.values + mapOf(
            "version_code" to "73932", "manifest_version_code" to "73932",
            "update_version_code" to "73932", "pv_player" to "73932",
            "version_name" to "7.3.9.32",
        )
        val signed = when (family) {
            SignatureFamily.V5 -> identity.signer(clock, profile).signPlayback(base, profile + extra, body, now = clock())
            SignatureFamily.PLAYER -> identity.playerSigner(clock, profile).signPlayback(base, profile + extra, body, now = clock())
        }
        // v5 形态下 Signer 已经把签名头收窄成 x-khronos / x-helios / x-medusa。这里再把旧族和
        // 播放器会话的杂头清掉。
        //
        // 旧注释说「旧族与新族同时出现这条接口回 0 字节」，那条归因在 2026-11-24 的对照实验里被推翻：
        // 同一份身份与正文下，只 v5 三头、以及 v5 三头再同时带 x-ladon/x-argus/x-gorgon（官方形态），
        // 两路都给 code=0 与完整清晰度；回 0 字节的原因是 query 缺 manifest_version_code，与签名族无关
        // （见 tmp/hongguo-net/红果播放链路抓包分析.md 第 12–13 节）。
        // 保留这段过滤只是为了不把 A 的签名头和 B 的会话头混在一请求里，不是正确性条件。
        val dropped = setOf(
            "x-argus", "x-ladon", "x-gorgon", "x-medias", "x-tt-dt",
            "x-ss-req-ticket", "x-xs-from-web", "sdk-version",
        )
        val kept = when (family) {
            SignatureFamily.V5 -> signed.headers.filterKeys { it.lowercase() !in dropped }
            // 旧族形态照 2026-12-02 实测给数据的那一路：Signer 生成的头里去掉 x-gorgon 与
            // medusa/helios（那一路没有这三条），再把 PlayerSigner 真算的 x-argus/x-ladon/x-khronos/
            // x-ss-req-ticket 覆盖上去；sdk-version 与 x-xs-from-web 照原样留着，实测给数据的那一路带它们。
            //
            // UA 与 Accept 也在这一步改掉：text() 里签名头最后写入，调用方传的 App UA 会被签名器默认的
            // 播放器 UA 覆盖掉，而 2026-12-02 实测给数据的那一路带的就是 App UA 与这条 Accept。
            // 照给结果的那一路写，不拿「UA 不该是决定项」这种推断去换一次没测过的组合。
            SignatureFamily.PLAYER -> {
                val query = signed.url.substringAfter('?', "")
                val ticket = queryParam(query, "_rticket")?.toLongOrNull() ?: clock()
                val playerDropped = setOf("x-gorgon", "x-helios", "x-medusa", "x-medias", "x-tt-dt")
                signed.headers.filterKeys { it.lowercase() !in playerDropped } +
                    PlayerSigner.headers(query, body, ts = ticket / 1000, ticket = ticket) +
                    mapOf(
                        "User-Agent" to VendorConstants.APP_UA,
                        "Accept" to "application/json; charset=utf-8",
                    )
            }
        }
        return signed.copy(headers = kept)
    }
    /**
     * 读取一集的播放信息。
     *
     * 只认注册下发的匿名设备身份：随机编的 device_id 换回的就是 HTTP 200 空响应。
     * 这个接口和搜索、推荐一样要求官方那套签名头（`x-gorgon` / `x-argus` / `x-khronos`…），
     * 裸 query 的请求自 2026-11-05 起一律回 HTTP 200 + 0 字节，连错误码都不给。
     * 空响应时换新的请求票据重读（同一签名重读通常还是空），最多三次，
     * 与榜单、搜索的有限重试保持同一量级；被导航取消的请求不重试。
     */
    private fun playbackModel(payload: ByteArray): String {
        val identity=playbackSession.profile(http)
        var last: IOException?=null
        for(attempt in 0 until 3) {
            val signed=playbackRequest("$PLAYER_HOST/novel/player/multi_video_model/v1/",identity,body=payload)
            // v5 形态的签名器只交三个签名头，UA 要由调用方给：这条 POST 用的是播放器 UA。
            val headers=linkedMapOf<String,String>("User-Agent" to VendorConstants.PLAYER_UA)
            val cookie=playbackCookie(identity.cookie,accountCookie())
            if(cookie.isNotBlank()) headers["Cookie"]=cookie
            try {
                val body=text(signed.url,signed,headers=headers)
                if(body.isNotBlank()) return body
                last=EmptyPlaybackResponseException()
            } catch (error: IOException) {
                val temporary=error is java.net.SocketTimeoutException || error is java.net.SocketException ||
                    error is java.net.UnknownHostException || error is EmptyContentException ||
                    (error is ContentHttpException && error.statusCode in setOf(500,502,503,504))
                if(!temporary) throw error
                last=error
            }
            if(Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("请求已取消")
            if(attempt==2) break
            try { Thread.sleep(700L*(attempt+1)) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); throw java.io.InterruptedIOException("请求已取消")
            }
        }
        throw last ?: EmptyPlaybackResponseException()
    }
    /**
     * 一集的可播放清晰度。先走 v5（见 [MobilePlayback]），它给不出结果才退回旧的两条路径。
     *
     * 取到的阶梯缓存 5 分钟、最多 100 集：同一集重播、换清晰度、自动重试都不必再走一遍取址。
     * 主仓库的 streamCache 同样是 5 分钟加条数上限。失败重试传 `fresh=true` 作废这一集的缓存——
     * 重试的意义就是重新取一次地址、拿一份新签名，照旧缓存再试第二次没有意义。
     */
    @JvmOverloads fun streamLadder(id: String, fresh: Boolean = false): StreamLadder =
        cachedLadder(id, fresh) { fetchLadder(it) }

    /** 跳过 v5 那条后备，只走 video_tab GET 与 POST video_model；留给离线回归与既有测试。 */
    @JvmOverloads internal fun legacyStreamLadder(id: String, fresh: Boolean = false): StreamLadder =
        cachedLadder(id, fresh) { fetchLadder(it, allowV5 = false) }

    private fun cachedLadder(id: String, fresh: Boolean, fetch: (String) -> StreamLadder): StreamLadder {
        require(id.matches(Regex("[0-9]{1,30}")))
        if (!fresh) synchronized(ladderCache) {
            ladderCache[id]?.let { (readAt, cached) -> if (clock() - readAt < ladderTtlMs) return cached }
        }
        val ladder = fetch(id)
        synchronized(ladderCache) {
            ladderCache[id] = clock() to ladder
            while (ladderCache.size > ladderCacheMax) ladderCache.remove(ladderCache.keys.first())
        }
        return ladder
    }
    private fun fetchLadder(id: String, allowV5: Boolean = true): StreamLadder {
        var tabError: IOException? = null
        var anonymousRejected=false
        val account=accountCookie()
        // 请求的是哪一集、手上有没有账号凭据、这台机器的时钟读数：这三件事不写下来，后面每一行失败都只能写成「取不到」。
        // 签名里的时间戳用的就是这个 clock，它和日志行首的时间对不上时，问题在时钟而不在接口。
        onPlaybackAttempt("取址目标 video_id=$id 账号凭据=${if(account.isBlank()) "无" else "有"} 本机epochSec=${clock() / 1000}")
        // 服务端对**每份注册身份**只放行有限几次取址：同一份身份一旦被拒就一直回空，
        // 换一份新注册的身份则立刻放行（实测：同一身份连试 8 次全空，换新身份第 1~2 次就成）。
        // 所以每一轮都先作废手上这份，再取一份新的——首页试播、下一集预热和用户点播
        // 共用同一份身份时，先跑掉的那几个请求会把后面那个的配额用光。
        for(round in 0 until 4) {
            playbackSession.invalidate()
            // 已登录时第一轮就带账号 Cookie：实测只有带账号身份才下发清晰度。
            // 带账号那轮失败再退回匿名，账号凭据失效时不至于整条路都走不通。
            val withAccount=account.isNotBlank() && round==0
            try {
                // 顺序见 [resolveLadder]：2026-12-02 起先走 v5 那条（含它自己的三条写法），
                // 它给不出结果才试 video_tab GET，再是带账号的 POST video_model。
                val (resolved, firstError)=resolveLadder(id,withAccount,allowV5)
                if(resolved!=null) {
                    val compatible=compatibleLadder(id,withAccount,resolved.ladder)
                    if(compatible!=null) {
                        reportPlaybackAttempt(round,true,"全档私有编码 → 兼容请求改档成功")
                        return compatible
                    }
                    // 这一行必须写**实际成功的那条请求**带没带账号 Cookie。v5 那条强制不带，
                    // 照轮次写「带」会让人以为问题出在 Cookie 上，而它其实与 Cookie 无关。
                    reportPlaybackAttempt(round,resolved.withAccountCookie,"取址成功：${resolved.origin}")
                    return resolved.ladder
                }
                // 三条接口都不给结果时留下第一条（v5）那个错误：后面读缓存失败时报的是它，
                // 不是最后那条兜底请求的错误。
                if(firstError!=null) tabError=firstError
                reportPlaybackAttempt(round,withAccount,"没有清晰度")
                // 未登录且三条接口都是「被拒」（空正文、110001）：这就是「去登录」，不是「暂时取不到」，
                // 退避重读四轮只是让人对着屏幕等。网络类失败不算被拒，照旧换一份新身份重试。
                if(account.isBlank() && firstError!=null && addressRefusal(firstError)) { anonymousRejected=true; break }
                if(account.isBlank()) break
                // 带账号那一轮没结果：账号凭据可能已经失效，照旧退回匿名再试一轮。
                if(round==3) break
                try { Thread.sleep(700L*(round+1)) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); throw java.io.InterruptedIOException("请求已取消")
                }
            } catch (error: IOException) {
                tabError=error
                reportPlaybackAttempt(round,withAccount,describeError(error))
                // 未登录时这个接口对每一集都回 110001（实测 3 部剧各前 3 集全部被拒），
                // 再退避三轮只是让人对着屏幕等；网络类失败照旧重试。
                if(account.isBlank() && addressRefusal(error)) { anonymousRejected=true; break }
                if(!playbackRetryable(error) || round==3) break
                try { Thread.sleep(700L*(round+1)) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); throw java.io.InterruptedIOException("请求已取消")
                }
            }
        }
        try { return readLadder(id) } catch (error: IOException) {
            // 两个取址接口都不接受匿名请求（实测新接口回 110001、旧接口回空 body）：
            // 这时该说的是「去登录」，不是「暂时取不到」。
            if(anonymousRejected && addressRefusal(error)) throw PlaybackLoginRequiredException()
            // 备用接口也没给结果时，报的是第一条（v5）那个错误——那才是用户实际先撞的一条请求。
            // 备用接口自己给出更具体的拒绝（业务码那一类）时照旧抛它，不拿它换掉更有信息量的错误。
            if(tabError!=null && (error is EmptyContentException || !addressRefusal(error))) {
                // 换掉抛出的异常可以，把备用接口那条丢掉就分不清「两条都空」和「只有备用那条空」了。
                onPlaybackAttempt("备用接口同样失败 → ${describeError(error)}")
                throw tabError
            }
            throw error
        }
    }
    /** 取到的清晰度来自哪条请求、那条请求实际带没带账号 Cookie。日志要写的是这两件事本身。 */
    private class ResolvedLadder(val ladder: StreamLadder, val origin: String, val withAccountCookie: Boolean)
    /** video_tab 这一条给结果时用的是哪一族签名头。两族都留着，日志要分得清是哪一条给的结果。 */
    private class ResolvedTab(val ladder: StreamLadder, val family: SignatureFamily)
    /**
     * 先问哪一条取址路。
     *
     * 站方对 v5 与旧族的放行按时间整段翻转（见 [SignatureFamily]）：2026-12-02 上午 v5 给结果、
     * video_tab 三条入口全空，当晚同一台机器、同一份代码、同一份参数下正好反过来。
     * 把任何一条硬编码成「先」，在另一半时间里就是每次取址先付一轮空请求才轮到能用的那条——
     * 上午按「v5 先」改过一次，当晚那条就不成立了。
     *
     * 所以这里不猜：照上一次实际给结果的那条排。会话内第一次取址用实测默认
     * （2026-12-02 晚：video_tab 旧族给五档、v5 三条写法全空），之后哪条给得出结果就先问哪条。
     * 不跨进程持久化——重启后多付一轮，换回的是不用把一条时间窗写进代码。
     */
    @Volatile private var tabFirst: Boolean = true
    @Volatile private var preferredFamily: SignatureFamily = SignatureFamily.PLAYER
    private fun preferredFamilies(): List<SignatureFamily> =
        listOf(preferredFamily) + SignatureFamily.values().filter { it != preferredFamily }
    private fun resolveLadder(id: String, withAccount: Boolean, allowV5: Boolean): Pair<ResolvedLadder?, IOException?> {
        var firstError: IOException? = null
        fun tryTab(): Pair<ResolvedLadder?, IOException?> {
            val (tab, tabError) = tabLadder(id, withAccount)
            tab?.let {
                tabFirst = true
                return ResolvedLadder(
                    it.ladder,
                    "清晰度来自 video_tab（${if (withAccount) "带" else "不带"}账号 Cookie，${it.family.label}）",
                    withAccount,
                ) to null
            }
            return null to tabError
        }
        fun tryV5(): Pair<ResolvedLadder?, IOException?> {
            val (ladder, error) = v5Ladder(id)
            ladder?.let {
                tabFirst = false
                return ResolvedLadder(ladder, "清晰度来自 v5 那条（这条请求不带任何 Cookie）", false) to null
            }
            return null to error
        }
        val stages = mutableListOf({ tryTab() })
        if (allowV5) {
            if (tabFirst) stages.add({ tryV5() }) else stages.add(0, { tryV5() })
        }
        for (stage in stages) {
            val (resolved, error) = stage()
            resolved?.let { return it to null }
            // 三条接口都不给结果时留下第一条那个错误：后面读缓存失败时报的是它，
            // 不是最后那条兜底请求的错误。
            if (firstError == null) firstError = error
        }
        val post = if (withAccount) postVideoModel(id, withAccount) else null
        post?.let { return ResolvedLadder(it, "清晰度来自 POST video_model（带账号 Cookie）", true) to firstError }
        return null to firstError
    }
    /** 取址被服务端拒（网络失败不算）：未登录时这就是「需要登录」的信号。 */
    private fun addressRefusal(error: IOException) =
        error is PlaybackRejectedException || error is EmptyPlaybackResponseException || error is EmptyContentException
    private fun reportPlaybackAttempt(round: Int, withAccount: Boolean, outcome: String) =
        onPlaybackAttempt("取址第${round+1}轮 新注册身份 账号Cookie=${if(withAccount) "带" else "不带"} → $outcome")
    /** 只报类名不够：同一个类名背后可能是 CDN 软拦、身份不被认，或这一集本身没有资源。 */
    private fun describeError(error: IOException) =
        "${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
    /** 注册下发的设备 Cookie 与账号 Cookie 并成一条；同名时以账号那份为准。 */
    private fun playbackCookie(device: String, account: String): String {
        if(account.isBlank()) return device
        val merged=LinkedHashMap<String,String>()
        fun parse(source: String) = source.split(';').mapNotNull { entry ->
            val pair=entry.trim()
            if(!pair.contains('=')) return@mapNotNull null
            val name=pair.substringBefore('=').trim(); val value=pair.substringAfter('=').trim()
            if(name.isEmpty() || value.isEmpty()) return@mapNotNull null
            name to value
        }
        merged.putAll(parse(device)); merged.putAll(parse(account))
        return merged.entries.joinToString("; ") { (name,value) -> "$name=$value" }
    }

    /**
     * 2026-11-16 起生效的取址路径：`POST /novel/player/multi_video_model/player/v1`，正文 gzip，
     * 签名用 Android v04.10.03 的 Medusa/Helios/Khronos（摘要分支要求原始值 12）。
     *
     * 换这条的理由只有一条实测对照：同一接口、同一份新注册匿名身份、同一集号、同一 gzip 正文，
     * 旧签名回 HTTP 200 + 0 字节，这套签名回完整模型。它不需要账号 Cookie，所以匿名也能取到。
     * 请求里的设备身份仍来自我们自己的注册会话，只有版本号与机型是协议常量。
     *
     * 2026-12-02 起它是取址的第一条（见 [resolveLadder]）：站方这几天把 `GET video_tab` 整段封锁，
     * 这条与它挂着的 [MobilePlayback.PRELOAD_PATH] 那条在同一次对照里每次都回五档。
     * 一条写法挂掉时（空正文、5xx、连接失败）当场换下一条写法再要一次，三条写法用的是同一份
     * 设备身份与同一份正文，只有 path、域名和正文里的场景段不同；业务码非 0 与响应结构不对不算
     * 「挂了」，换写法不会改变结果，不为此多花一次请求。
     */
    private fun v5Ladder(id: String): Pair<StreamLadder?, IOException?> {
        val identity = playbackSession.profile(http)
        val routes = listOf(
            Triple(MobilePlayback.HOST, MobilePlayback.PRIMARY_PATH, "player"),
            Triple(MobilePlayback.PRELOAD_HOST, MobilePlayback.PRELOAD_PATH, "preload"),
            Triple(MobilePlayback.HOST, MobilePlayback.FALLBACK_PATH, "player"),
        )
        for ((index, route) in routes.withIndex()) {
            val entry = try {
                MobilePlayback.model(id, identity.values, http, MobilePlayback.signer, clock(),
                    route.second, route.first, route.third)
            } catch (error: IOException) {
                if (!playbackPathSwitchable(error) || index == routes.lastIndex) {
                    reportPlaybackAttempt(0, false, "v5 取址失败 ${describeError(error)}")
                    return null to error
                }
                // 这一行要写的是「换到哪一条写法」，不是刚失败的那一条。
                reportPlaybackAttempt(0, false, "当前取址写法没有结果 ${describeError(error)} → 换 ${routes[index + 1].second}")
                continue
            }
            val model = modelOf(entry.opt("video_model")) ?: return null to PlaybackNoModelException()
            ladderFromModel(model)?.let {
                // 当前写法成功时不再单独报一行「成功」：调用方那一条会写清最终用的是哪条请求、
                // 那条请求带没带账号 Cookie。换到备用写法这件事要留着——它不是故障，
                // 但没人写下来就会被当成新的故障（见 kotlin-tv/PLAYBACK_V5.md）。
                if (index != 0) reportPlaybackAttempt(0, false, "v5 取址成功（备用写法）")
                return it to null
            }
            // 模型没带内联清晰度时照旧走 fallback_api，不把 v5 成功取到模型当成没有结果。
            val fallback = fallbackUrl(model) ?: return null to PlaybackNoModelException()
            val ladder = try { ladderFromFallbackApi(fallback) } catch (error: IOException) {
                reportPlaybackAttempt(0, false, "v5 只给出备用地址，读取失败 ${describeError(error)}")
                return null to error
            }
            reportPlaybackAttempt(0, false, "v5 取址成功（备用地址）")
            return ladder to null
        }
        return null to PlaybackNoModelException()
    }
    /**
     * 「这条写法挂了」的判定：服务端没给出结果，或请求根本没到服务端——换一条写法才有意义的情况。
     *
     * 404 也算：写法本身不存在时换写法正是对症。业务码非 0（[PlaybackRejectedException] 那类）是
     * 账号侧的拒绝，两条写法都会同样被拒，不在这里多花一次请求。
     */
    private fun playbackPathSwitchable(error: IOException) =
        error is EmptyPlaybackResponseException || error is EmptyContentException ||
            error is java.net.SocketTimeoutException || error is java.net.SocketException ||
            error is java.net.UnknownHostException ||
            (error is ContentHttpException && error.statusCode in setOf(404, 408, 500, 502, 503, 504))

    /**
     * 官方 App 现行的取播放信息接口。参数缺任意一项服务端回 100103；`video_platform`
     * 只接受 1024，`device_level` 用 1 最稳（3 会把部分集下发成 bytevc2）。
     * `from_video_id` 是官方 `GetVideoModelRequest` 里的字段，只取一集时留空也要带上。
     *
     * `compatible=true` 就是官方播放器对厂商私有编码的那条兼容请求（`codec_type=0` +
     * `force_codec=h264`）。参数不保证一定回 h264，取到之后仍按实际下发的 codec 选档。
     *
     * 签名头族按 [preferredFamily] 先问上一次给结果的那一族；那一族把三条入口撞完仍回空时，
     * 换另一族从最健康的入口再问一遍。站方对两族的放行按时间整段翻转（见 [SignatureFamily]），
     * 只带其中一族时另一半时间每次都撞空。两条族用的是同一份域名快照，冷却不让第二条族跳过某条
     * 入口——回空可能是这一族不被放行，不一定是这条入口不通。
     */
    private fun tabLadder(id: String, withAccount: Boolean, compatible: Boolean = false): Pair<ResolvedTab?, IOException?> {
        // 兼容请求是额外的一次补充尝试（它自己带冷却），不值得为它把三条入口各问一遍，
        // 所以只问当前最健康的那一条。
        val hosts = if (compatible) playbackHosts(clock()).take(1) else playbackHosts(clock())
        var last: IOException? = null
        for (family in preferredFamilies()) {
            val (ladder, error) = tabLadder(id, withAccount, compatible, family, hosts)
            if (ladder != null) {
                preferredFamily = family
                return ResolvedTab(ladder, family) to null
            }
            last = error ?: last
            // 只有「回空」才换族。业务码非 0（110001、100103）是账号侧的拒绝，换一族同样被拒，
            // 未登录时不该为它多付三条入口。
            if (error != null && !playbackPathSwitchable(error)) break
        }
        return null to last
    }
    private fun tabLadder(
        id: String,
        withAccount: Boolean,
        compatible: Boolean,
        family: SignatureFamily,
        hosts: List<String>,
    ): Pair<StreamLadder?, IOException?> {
        val identity=playbackSession.profile(http)
        val params=linkedMapOf(
            "video_id" to id,"video_id_type" to "0","device_level" to "1",
            "need_all_video_definition" to "1","need_mp4_align" to "0","use_os_player" to "0",
            "video_platform" to "1024","source" to "0","from_video_id" to "",
        )
        if(compatible) { params["codec_type"]="0"; params["force_codec"]="h264" }
        // 这个接口和搜索、推荐一样要签名头。不带签名的请求自 2026-11-05 起一律回 HTTP 200 + 0 字节。
        // 候选域名按健康度轮换（[playbackHosts]），一条回空就冷却它、换下一条，不再对同一条域名
        // 反复撞空响应；这一族撞完三条入口时把最后那个错误照原样带出去，上层还要靠它区分
        // 「需要登录」与「网络不通」。
        var last: IOException? = null
        for (host in hosts) {
            val tag = PlayRetryPlan.tag(host)
            val signed = playbackRequest(
                "https://$host/reading/bookapi/video_tab/multi_video_model/v1/", identity, params, family = family,
            )
            // 实测给数据的那一路用的是 App 的 UA（不是播放器 UA），这里把它固定下来，
            // 不让它落到 text() 的默认值上。
            val headers = linkedMapOf<String, String>("User-Agent" to VendorConstants.APP_UA)
            val cookie = playbackCookie(identity.cookie, if (withAccount) accountCookie() else "")
            if (cookie.isNotBlank()) headers["Cookie"] = cookie
            try {
                // 不在这里重试：换域名就是这条接口的重试路径，同一条入口再撞一次只是多付一秒。
                val body = text(signed.url, signed, headers = headers)
                val json = runCatching { JSONObject(body) }.getOrNull() ?: throw IOException("播放接口返回了无法解析的数据")
                val code = json.optInt("code", -1)
                if (code != 0) throw playbackCodeError(code)
                // 正文读得出结构、里面却没有这一集的模型：说的是「没有给出可用的播放模型」
                // （[PlaybackNoModelException]），不冒充空正文／登录问题——三条取址路对这种情况的说法必须一致。
                val models = json.optJSONObject("data")?.optJSONObject("video_model_data") ?: throw PlaybackNoModelException()
                val entry = models.optJSONObject(id)
                    ?: models.keys().asSequence().mapNotNull { models.optJSONObject(it) }.firstOrNull()
                    ?: throw PlaybackNoModelException()
                val raw = entry.opt("video_model") ?: throw PlaybackNoModelException()
                val model = if (raw is JSONObject) raw else runCatching { JSONObject(raw.toString()) }.getOrNull()
                    ?: throw IOException("播放信息格式已变化")
                val ladder = ladderFromModel(model)
                if (ladder == null) {
                    playbackHostFailed(host, clock(), empty = true)
                    reportPlaybackAttempt(0, withAccount, "video_tab $tag 没有给出清晰度（这条带的是${family.label}）")
                    last = IOException("播放信息没有可用资源")
                    continue
                }
                playbackHostSucceeded(host)
                return ladder to null
            } catch (error: IOException) {
                val empty = error is EmptyPlaybackResponseException || error is EmptyContentException
                playbackHostFailed(host, clock(), empty = empty)
                reportPlaybackAttempt(0, withAccount, "video_tab $tag 失败 ${describeError(error)}（这条带的是${family.label}）")
                last = error
            }
        }
        // 这一族把三条入口都撞完也不抛：调用方还要换另一族、再试后面的接口。最后那个错误照原样
        // 带出去，上层靠它区分「需要登录」与「网络不通」。
        return null to (last ?: IOException("播放信息为空"))
    }
    /**
     * 官方播放器的另一条取址路径：`POST /novel/player/video_model/v1/`。
     *
     * 同类项目 HGTV 记录 2026-10 起带场景段的 `multi_video_model/:dr_scene/v1/` 一律回空正文，
     * 现在能用的是这条，而且请求体形态不同：要 `video_id` 单值，给 `mixed_video_id_map` /
     * `vid` / `video_ids` 都回 100001。它同样不接受匿名请求（匿名一律 HTTP 200 + 0 字节），
     * 所以只在带账号的那轮试。
     *
     * 模型的位置有两种：新路由在 `data.video_model`，带场景段与旧路径在 `data[<vid>].video_model`；
     * 值可能是对象也可能是字符串化的 JSON，两种都要接住。
     */
    private fun postVideoModel(id: String, withAccount: Boolean): StreamLadder? {
        val identity=playbackSession.profile(http)
        val payload=("""{"video_id":"$id","biz_param":{"detail_page_version":0,"device_level":3,""" +
            """"disable_digg_stat":false,"need_all_video_definition":true,"need_mp4_align":false,""" +
            """"use_os_player":false,"use_server_dns":false,"video_platform":1024}}""").toByteArray()
        val signed=playbackRequest("$PLAYER_HOST/novel/player/video_model/v1/",identity,body=payload)
        val headers=linkedMapOf<String,String>()
        val cookie=playbackCookie(identity.cookie,if(withAccount) accountCookie() else "")
        if(cookie.isNotBlank()) headers["Cookie"]=cookie
        val ladder=try {
            val body=text(signed.url,signed,headers=headers,retryTransient=true)
            val json=runCatching { JSONObject(body) }.getOrNull() ?: throw IOException("播放接口返回了无法解析的数据")
            val code=json.optInt("Code",json.optInt("code",-1))
            if(code!=0) throw playbackCodeError(code)
            val model=videoModelOf(json) ?: throw IOException("播放信息为空")
            ladderFromModel(model) ?: fallbackUrl(model)?.let { ladderFromFallbackApi(it) }
        } catch (error: IOException) {
            reportPlaybackAttempt(0,withAccount,"POST video_model 失败 ${describeError(error)}")
            return null
        }
        if(ladder==null) reportPlaybackAttempt(0,withAccount,"POST video_model 没有给出清晰度")
        else reportPlaybackAttempt(0,withAccount,"POST video_model 成功")
        return ladder
    }
    /** 新路由把模型放在 `data.video_model`，带场景段与旧路径放在 `data[<vid>].video_model`。 */
    private fun videoModelOf(root: JSONObject): JSONObject? {
        val data=root.optJSONObject("data") ?: return null
        modelOf(data.opt("video_model"))?.let { return it }
        val entry=data.keys().asSequence().mapNotNull { data.optJSONObject(it) }.firstOrNull() ?: return null
        return modelOf(entry.opt("video_model"))
    }
    private fun modelOf(value: Any?): JSONObject? = when(value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }
    private fun fallbackUrl(model: JSONObject): String? {
        val raw=model.opt("fallback_api")
        val fallback=when(raw) { is JSONObject -> raw.str("fallback_api"); is JSONArray -> raw.optString(0); else -> runCatching { JSONObject(raw.toString()).str("fallback_api") }.getOrDefault(raw.toString()) }
        return fallback.takeIf { it.startsWith("https://") }
    }
    /**
     * 这一集每一档都是厂商私有编码时，照官方播放器那样再要一次兼容模型。
     *
     * 这里不预判设备能力：只有**每一档**都解不出时才多要一次。兼容请求给不出可解码的档，
     * 就退回原来那份阶梯，选档流程照旧往下走——多要一次不会让情况变得更坏。
     *
     * 但同一个问题只问一次。两种情况下不再重复问：
     * 这些私有编码里已经有一种在这台设备上真渲染出过首帧（[notePlayableCodec] 记下的事实），
     * 或者这条兼容请求刚刚失败过（旧接口对这类集实测一律回空正文，再问一遍结果一样）。
     */
    private fun compatibleLadder(id: String, withAccount: Boolean, ladder: StreamLadder): StreamLadder? {
        if(ladder.renditions.isEmpty() || ladder.renditions.any { !vendorOnlyCodecs.contains(it.codec) }) return null
        if(ladder.renditions.any { codecMemory.isPlayable(it.codec) }) {
            reportPlaybackAttempt(0,withAccount,"全档私有编码 → 本机已实测这种编码能播，不再要兼容档")
            return null
        }
        if(clock() < compatibleRetryBlockedUntil) {
            reportPlaybackAttempt(0,withAccount,"全档私有编码 → 兼容请求刚失败过，这一轮不再问")
            return null
        }
        val (resolved, alternativeError) = tabLadder(id, withAccount, compatible = true)
        val alternative = resolved?.ladder
        if (alternativeError != null) {
            compatibleRetryBlockedUntil=clock()+compatibleRetryCooldownMs
            reportPlaybackAttempt(0,withAccount,"全档私有编码，兼容请求失败 ${describeError(alternativeError)}")
            return null
        }
        if(alternative==null || alternative.renditions.isEmpty() ||
            alternative.renditions.all { vendorOnlyCodecs.contains(it.codec) }) {
            compatibleRetryBlockedUntil=clock()+compatibleRetryCooldownMs
            reportPlaybackAttempt(0,withAccount,"全档私有编码，兼容请求没有给出可解码档")
            return null
        }
        return alternative
    }
    /**
     * 首帧真的画出来了：记下这一集实际用的编码。之后遇到同样的编码就不再付那次兼容请求的 1 秒。
     *
     * 记的是**实际播通的那一档**，不是接口下发的某一档，也不是设备报出来的能力表——
     * 本仓库选档一贯不预判设备能力，这里也只是把已经发生过的结果记下来。
     */
    fun notePlayableCodec(codec: String) { if(codec.isNotBlank()) codecMemory.notePlayable(codec) }
    /** 只有这几类才值得换一轮新签名重读；参数/结构错误重读也没用。 */
    private fun playbackRetryable(error: IOException) =
        error is EmptyContentException || error is EmptyPlaybackResponseException ||
            error is PlaybackRejectedException || error is PlaybackDeviceRegistrationException ||
            error is java.net.SocketTimeoutException || error is java.net.SocketException ||
            error is java.net.UnknownHostException ||
            (error is ContentHttpException && error.statusCode in setOf(500,502,503,504))
    /**
     * 取址接口回非 0 码时的分类。110001 实测与参数组合、设备身份、Cookie 都无关，
     * 同一份请求隔一会儿重读就会回 code=0，所以两个接口都把它当成可重试的暂时拒绝。
     */
    private fun playbackCodeError(code: Int): IOException =
        if(code==110001) PlaybackRejectedException(code) else IOException("播放接口暂不可用（错误码 $code）")
    /** 新老接口的 video_model 形状一致：能直接组出清晰度就返回，否则交给旧接口的降级地址。 */
    private fun ladderFromModel(model: JSONObject): StreamLadder? {
        val inline=model.optJSONArray("video_list")?.objects().orEmpty().mapNotNull { row -> runCatching {
            val meta=row.optJSONObject("video_meta") ?: return@runCatching null
            val encryption=row.optJSONObject("encrypt_info") ?: return@runCatching null
            val codec=meta.str("codec_type").lowercase()
            val url=cleanUrl(row.str("main_url"))
            if(codec.isBlank() || codec in setOf("bytevc2","bvc2") || (!url.startsWith("https://") && !url.startsWith("http://"))) return@runCatching null
            val width=dimension(meta,"vwidth","width") ?: return@runCatching null
            val height=dimension(meta,"vheight","height") ?: return@runCatching null
            val key=encryption.str("spade_a").takeIf(String::isNotBlank)?.let(MediaCrypto::deriveKey)
            if(key==null && !isUnencrypted(encryption)) return@runCatching null
            Rendition(qualityNumber(meta.str("definition")),codec,width,height,url,key)
        }.getOrNull() }
        return if(inline.isEmpty()) null else StreamLadder(inline)
    }
    private fun readLadder(id: String): StreamLadder {
        val payload="""{"biz_param":{"detail_page_version":0,"device_level":3,"disable_digg_stat":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["$id"]}}""".toByteArray()
        val response=playbackModel(payload)
        val data=JSONObject(response)
        val code=data.optInt("Code",data.optInt("code",0))
        if(code!=0) throw playbackCodeError(code)
        val map=data.optJSONObject("data") ?: throw IOException("播放信息为空")
        val entry=map.optJSONObject(id) ?: map.keys().asSequence().mapNotNull { map.optJSONObject(it) }.firstOrNull() ?: throw IOException("播放信息为空")
        val model=entry.optJSONObject("video_model") ?: JSONObject(entry.str("video_model"))
        // The current model already carries plain media URLs, dimensions and CENC keys.
        // Only use the legacy fallback endpoint when this shape has no usable rendition.
        ladderFromModel(model)?.let { return it }
        return ladderFromFallbackApi(fallbackUrl(model) ?: throw IOException("播放地址格式异常"))
    }
    /** 模型没带内联清晰度时，照官方播放器那样再取一次 `fallback_api` 指向的媒体清单。 */
    private fun ladderFromFallbackApi(fallback: String): StreamLadder {
        var info=JSONObject(text(fallback,retryTransient=true)).optJSONObject("video_info")?.optJSONObject("data") ?: throw IOException("没有播放资源")
        var videoList=info.optJSONObject("video_list") ?: throw IOException("没有可用清晰度")
        // 有些集服务端只发厂商私有编码（Android 的 MP4 解不出视频轨）。官方播放器对这种内容还有一条
        // 兼容请求：codec_type=0&force_codec=h264。参数不保证一定回 h264，取到之后仍按实际 codec 选档。
        val offered=videoList.keys().asSequence().mapNotNull { videoList.optJSONObject(it) }.toList()
        if(offered.isNotEmpty() && offered.all {
                it.str("main_url").isNotBlank() && it.str("codec_type").lowercase() in vendorOnlyCodecs }) {
            val compatible=fallback.toHttpUrl().newBuilder()
                .setQueryParameter("codec_type","0").setQueryParameter("force_codec","h264").build().toString()
            // 整份 data 都要换成兼容请求那一份：解密 main_url 用的 key_seed 跟着响应走，混用必然解不开。
            info=JSONObject(text(compatible,retryTransient=true)).optJSONObject("video_info")?.optJSONObject("data") ?: throw IOException("没有播放资源")
            videoList=info.optJSONObject("video_list") ?: throw IOException("没有可用清晰度")
        }
        // ByteVC2 resources can expose playable audio but no video track in Android's MP4 extractor.
        // Keep missing legacy codec labels usable, but never select a known incompatible variant.
        val rows=videoList.keys().asSequence().mapNotNull { k -> videoList.optJSONObject(k)?.let { k to it } }.filter {
            it.second.str("main_url").isNotEmpty() && it.second.str("codec_type").lowercase() !in setOf("bytevc2","bvc2")
        }.map { (k,o) -> Triple(qualityNumber(o.str("quality_desc").ifEmpty { o.str("height").ifEmpty { o.str("vheight").ifEmpty { o.str("quality").ifEmpty { k } } } }),k,o) }.sortedByDescending { it.first }.toList()
        val seed=info.str("key_seed")
        // A broken rendition entry must not take down otherwise playable siblings.
        val renditions=rows.mapNotNull { (quality,_,o) -> runCatching {
            var url=cleanUrl(o.str("main_url"))
            if(seed.isNotEmpty()) url=MediaCrypto.decryptUrl(url,decode64(seed))
            if(!url.startsWith("https://") && !url.startsWith("http://")) return@runCatching null
            Rendition(quality,o.str("codec_type").lowercase(),dimension(o,"vwidth","width"),dimension(o,"vheight","height"),url,
                o.str("spade_a").takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey))
        }.getOrNull() }
        if(renditions.isEmpty()) throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        return StreamLadder(renditions)
    }
    /** 未加密的行没有 spade_a 密钥，encrypt 标记会是 false/0/"0"/"false" 之一。 */
    private fun isUnencrypted(encryption: JSONObject): Boolean {
        val flag=encryption.opt("encrypt")
        return flag==false || flag==0 || flag=="0" || flag=="false"
    }
    private fun dimension(o: JSONObject,vararg keys: String): Int? {
        for(key in keys) { val value=o.optInt(key,0); if(value>0) return value }
        return null
    }
    companion object {
        fun extractRouter(html: String): JSONObject {
            val marker=html.indexOf("_ROUTER_DATA"); if(marker<0) throw IOException("页面没有内容数据")
            val first=html.indexOf('{',marker); if(first<0) throw IOException("页面数据格式错误")
            var depth=0; var quoted=false; var escaped=false
            for(i in first until html.length) {
                val ch=html[i]
                if(quoted) { if(escaped) escaped=false else if(ch=='\\') escaped=true else if(ch=='"') quoted=false; continue }
                when(ch) { '"' -> quoted=true; '{','[' -> depth++; '}',']' -> { depth--; if(depth==0) return JSONObject(html.substring(first,i+1)) } }
            }
            throw IOException("页面数据不完整")
        }
        fun qualityNumber(value: String): Int = Regex("2160|1440|1080|720|576|540|480|360").find(value)?.value?.toInt() ?: mapOf("1920" to 1080,"1280" to 720,"1024" to 576,"854" to 480,"640" to 360)[value] ?: value.toIntOrNull() ?: 0
    }
}
