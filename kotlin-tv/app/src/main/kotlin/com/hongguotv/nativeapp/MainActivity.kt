// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.widget.*
import android.text.TextUtils
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.io.File
import java.util.concurrent.Executors

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity: Activity() {
    private val bg=TvStyle.background; private val surface=TvStyle.surface
    private val accent=TvStyle.accent; private val white=TvStyle.text; private val muted=TvStyle.muted
    private val main=Handler(Looper.getMainLooper())
    private val io=Executors.newFixedThreadPool(3)
    // 取址已登录时带上账号 Cookie，并把每次尝试的形态写进日志：线上「有些集能播有些不能」
    // 只有把「换没换身份、带没带账号 Cookie、结果是什么」写出来才查得清。
    private val repository=ContentRepository(
        playbackSession=PlaybackDeviceSession.shared,
        accountCookie={ if(::cloudAccount.isInitialized) cloudAccount.accountCookie() else "" },
        // 这台设备真播通过过的私有编码记在这里，跨重启保留：同一编码不必每集都再问一次兼容档。
        codecMemory=CodecCapabilities.memory(),
        onPlaybackAttempt={ message ->
            DiagLog.info("Playback address: $message")
            // 「账号Cookie=带」只说明本地存着凭据，不说明服务端还认它。取址一开始就把账号侧的事实写出来：
            // 凭据在不在、账号资料能不能刷新出来，是判断「登录已经失效」的唯一依据。
            if(message.startsWith("取址目标")) DiagLog.info("Playback account: ${if(::cloudAccount.isInitialized) cloudAccount.playbackDiagnostic else "账号控制器尚未初始化"}")
        },
    )
    // 缓存落在应用自己的外部私有目录：不需要任何存储权限，电视上也不会弹权限框。
    // 代价是卸载即清，这一点在缓存管理里写明了。外部目录建不出来或写不进去时退回应用内部目录：
    // 两处都是应用私有、都不需要权限，只是内部目录在文件管理器里看不到。
    private val cacheDirectory: java.io.File by lazy {
        val external = getExternalFilesDir(null)?.let { java.io.File(it, "episodes-v1") }
        if (external != null && EpisodeCache.isUsable(external)) external else java.io.File(filesDir, "episodes-v1")
    }
    private val episodeCache by lazy { EpisodeCache(cacheDirectory) }
    private var cacheQueue: CacheManager?=null
    private var detailCacheButton: TextView?=null
    /** 详情页选集网格下面那行缓存摘要：格子上写「失败」的地方，就该在同一屏说明为什么失败。 */
    private var detailCacheSummary: TextView?=null
    // 榜单专用并行加载通道：最多四榜各自在途、互不取消，与全局单飞 work() 隔离。
    private val rankWorker=Executors.newFixedThreadPool(3)
    private val networkCleanup=Executors.newSingleThreadExecutor()
    private val prefetchWorker=Executors.newSingleThreadExecutor()
    private var prefetchHttp: okhttp3.OkHttpClient?=null
    private var playbackHttp: okhttp3.OkHttpClient?=null
    private val preparedNext=PreparedSlot<RemoteVideo>({ android.os.SystemClock.elapsedRealtime() })
    private var prefetchJob: java.util.concurrent.Future<*>?=null
    private var prefetchScope: RequestScope?=null
    private var queuedNext: RemoteVideo?=null
    private var queuedHttp: okhttp3.OkHttpClient?=null
    private var queuedEpisode=-1
    private var episodeDuration=0L
    private var prefetchedFor=""
    private var readySince=0L
    private lateinit var artwork: ArtworkLoader
    private data class DeferredUi(val apply: ()->Unit,val discard: ()->Unit={})
    private var deferredWork: DeferredUi?=null
    private var initialCatalogPending=true
    private var restoreStoppedPage=false
    private var pendingDetail: Series?=null
    private var detailAutoplay=true
    private var libraryLoadError: Throwable?=null
    private var workScope: RequestScope?=null
    private var workJob: java.util.concurrent.Future<*>?=null
    private var playerListener: Player.Listener?=null
    private lateinit var playbackTitle: TextView
    private var directPlayback=false
    private var collection: String?=null
    private var collectionReturn: CatalogState?=null
    private var collectionFocus=""
    private var collectionBack: View?=null
    private val pageSize=20
    private var continuousCatalog: ContinuousCatalogView?=null
    private val continuousPositions=linkedMapOf<String,ContinuousCatalogView.Position>()
    private var continuousKey=""
    private var catalogScroll: ScrollView?=null
    private var catalogBody: LinearLayout?=null
    /** Rows above the catalog list that browsing downward folds away; empty on the home and settings pages. */
    private var browseHeaderRows: List<View> = emptyList()
    private var homePosition: HomeScreen.Position?=null
    private var catalogPageKey=""
    private val scrollPositions=mutableMapOf<String,Int>()
    private val catalogCards=linkedMapOf<String,View>()
    private val cardImages=linkedMapOf<String,Pair<ImageView,String>>()
    private var prefetchAttemptAt=0L
    private var prefetchAttempts=0
    private val homeFeedState=DramaFeedState()
    private var homeFeed: HomeFeedScreen?=null
    private var homeFeedIdentity=""
    private var homeScreen: HomeScreen?=null
    private var selectionPreview: SeriesPreview?=null
    private var homeFromCache=false
    private var homeUpdateCount=0
    private var launchStarted=android.os.SystemClock.elapsedRealtime()
    private val activityStarted=launchStarted
    private var homeContentLogged=false
    private lateinit var library: Library
    private var searchDraft: String?=null
    private var searchSuggestions: SearchSuggestionsView?=null
    private val discoveryBrowser=DiscoveryBrowserState()
    private var discoveryScreen: DiscoveryScreen?=null
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater
    private data class DetailVisit(val detail: Detail,val episode: Int,val group: Int)
    private val detailTrail=java.util.ArrayDeque<DetailVisit>()
    private var relatedSection: RelatedWorksView?=null
    /** 本剧播完时算出来的「下一季 / 相似作品」，换一部剧就作废。 */
    private var nextWorkOffer: NextWorkPlan?=null
    private var accountFavoriteButton: TextView?=null
    private var reservationOnline=true
    private val reservationFilters=mutableListOf<View>()
    private var accountHistoryScope=0
    private lateinit var cloudAccount: AccountController
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer=SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped=false
    private var playerView: PlayerView?=null
    private val social by lazy { TvSocial(this,{ player },{ if(screen=="player" || screen=="detail") detail?.let { data -> data.episodes.getOrNull(episodeIndex)?.let { data.series.id to it } } else null }) }
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges=mutableMapOf<String,TextView>()
    /** 本机下载页每张卡片的进度文字，以及这一页当前对应的那些剧：队列一变只改文字，不重排整页。 */
    private val downloadBadges=mutableMapOf<String,TextView>()
    private val downloadPage=linkedMapOf<String,DownloadRow>()
    private var favoriteStatus: TextView?=null
    private var favoriteCheck: TextView?=null
    private var homeUpdates: TextView?=null
    private val resumeCards=mutableListOf<View>()
    private var episodePanel: EpisodePanel?=null
    private val recovery=RecoveryBudget()
    private var retryPending=false
    private var autoRecovery=false
    private var startPosition=0L
    private var retryPosition=0L
    private var requestedAutoplay=true
    private var retryAutoplay=true
    private var foreground=false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered=false
    private val networkCallback=object: ConnectivityManager.NetworkCallback() {
        // Only a lost connection drops the warm-up. Switching Wi-Fi to mobile data mid-episode must
        // not throw away the next episode that was already paid for by an address lookup and index.
        private fun changed() { main.post { if(!networkAvailable()) cancelPrefetch(); if(foreground && screen=="player" && playError && autoRecovery) scheduleRecovery() } }
        override fun onAvailable(network: Network) { changed() }
        override fun onLost(network: Network) { changed() }
        override fun onCapabilitiesChanged(network: Network,capabilities: NetworkCapabilities) { changed() }
        override fun onBlockedStatusChanged(network: Network,blocked: Boolean) { changed() }
    }
    private val retryRunnable=Runnable {
        retryPending=false
        if(foreground && screen=="player" && playError && autoRecovery) {
            if(!networkAvailable()) scheduleRecovery()
            else if(recovery.consume()) {
                DiagLog.info("Automatic playback recovery ${recovery.attempts}/${recovery.limit} at ${retryPosition}ms")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,recovering=true)
            }
        }
    }
    // Phones and touch panels need a touch entry point; remote-only TVs keep the existing behaviour untouched.
    private val touchInput by lazy { packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN) }
    private lateinit var root: FrameLayout
    /**
     * 首页空闲计时跨首页实例保留：用户从全屏里主动返回过哪一部，回到首页就不再被自动拽回去。
     * 每次进首页新建 HomeFeedScreen 都会新建一份判断，这个记忆就丢了。
     */
    private val autoFullscreenGuard=AutoFullscreenGuard()   // 空闲二十秒，这个时长定义在 core 的默认值里
    private val playbackTransition by lazy { PlaybackTransition(this) }
    private var generation=0
    private var screen="catalog"
    private var tab=0
    private lateinit var librarySources: LibrarySources
    private val sourceButtons=mutableListOf<View>()
    private var page=1
    private var query=""
    private var catalog=emptyList<Series>()
    private var hasMore=false
    private var catalogFocus=""
    private data class CatalogState(val page: Int,val items: List<Series>,val hasMore: Boolean,val ranking: ComicRanking?)
    private val rankBrowser=RankBrowserState()
    private var rankScreen: RankingScreen?=null
    private val rankPrefetchTask=Runnable { prefetchRankBoards() }
    private var rankPrefetched=false
    private var ranking: ComicRanking?=null
    private var rankRefresh: View?=null
    private var rankSubtitle: TextView?=null
    private val tabState=mutableMapOf<Int,CatalogState>()
    private val tabFocus=mutableMapOf<Int,String>()
    private val nav=mutableListOf<View>()
    private val typeButtons=mutableMapOf<ContentType,View>()
    private var searchInput: View?=null
    private var searchButton: View?=null
    private val searchActions=mutableListOf<View>()
    private var historyManage: View?=null
    private var detail: Detail?=null
    private var episodeIndex=0
    private var group=0
    private var synopsisExpanded=false
    private var player: ExoPlayer?=null
    private var video: VideoSource?=null
    private var playbackReady=false
    private var pausedForLifecycle=false
    private lateinit var hud: LinearLayout
    private lateinit var playbackText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    // 播放界面右上角的时钟。它和进度条是同一组东西：只在人还在动这一屏的时候出现，
    // HUD 收起它就收起，所以显隐一律走 setHudVisible，不给它自己的开关。
    private var playbackClock: TextView?=null
    private var clockFormat: java.text.DateFormat?=null
    private var panel=false
    private var transportPlay: TextView?=null
    private var sleepButton: TextView?=null
    // 防误触锁：开启后触屏手势与遥控器确认键都不再改变播放状态，只保留面板开关。
    private var touchLock=false
    private var boostSpeed=false
    private var lastRemoteOkAt=0L
    private var pauseGlyph: PauseGlyph?=null
    private var speedDialog: AlertDialog?=null
    private var pendingSeek: Long?=null
    private var playError=false
    private var lastSaved=0L
    private var quality=""
    private var attemptedQuality=0
    private var currentTrack: VideoTracks.Track?=null
    private var currentRendition: Rendition?=null
    private var currentTiers: List<Rendition> = emptyList()
    private var autoDowngrades=0
    private val tick=object: Runnable {
        override fun run() {
            if(!foreground || isDestroyed) return
            if(screen=="player") {
                if(sleepTimer.poll()) stopForSleep()
                if(hud.visibility==View.VISIBLE) { updateClock(); updatePlaybackText() }
                maybePrefetch()
                val now=android.os.SystemClock.elapsedRealtime()
                if(player?.isPlaying==true && now-lastSaved>5000) { saveProgress(); lastSaved=now }
            }
            main.postDelayed(this,1000)
        }
    }
    private val hideHud=Runnable { if(screen=="player" && !panel && player?.isPlaying==true && !playError) hidePlaybackOverlay() }
    private val seekRunnable=Runnable { pendingSeek?.let { player?.seekTo(it) }; pendingSeek=null }
    private fun dp(value: Number)=(value.toFloat()*resources.displayMetrics.density).toInt()
    private fun widthDp()=resources.displayMetrics.widthPixels/resources.displayMetrics.density
    private fun lp(w: Int=LinearLayout.LayoutParams.MATCH_PARENT,h: Int=LinearLayout.LayoutParams.WRAP_CONTENT)=LinearLayout.LayoutParams(w,h)
    private fun rounded(color: Int,border: Int=Color.TRANSPARENT)=TvStyle.shape(this,color,border)
    private fun text(value: String,size: Float=16f,color: Int=white)=TextView(this).apply { text=value; textSize=size; setTextColor(color); includeFontPadding=false }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun row()=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
    private fun focusStyle(view: View,selected: Boolean=false,finished: Boolean=false) {
        view.id=View.generateViewId(); view.isSelected=selected; view.isFocusable=true; view.isFocusableInTouchMode=true
        fun paint(focused: Boolean) { view.background=if(focused) TvStyle.card(this,true) else if(selected) TvStyle.shape(this,TvStyle.selected,TvStyle.edge,borderDp=1f) else if(finished) TvStyle.shape(this,TvStyle.watchedEpisode,TvStyle.edge,borderDp=1f) else TvStyle.card(this,false) }
        paint(false); view.setOnFocusChangeListener { _,focused -> paint(focused) }
    }
    private fun button(label: String,selected: Boolean=false,finished: Boolean=false,onClick: ()->Unit): TextView = text(label,15f).apply {
        gravity=Gravity.CENTER; setPadding(dp(14),dp(10),dp(14),dp(10)); minHeight=dp(42); if(selected) setTextColor(accent); focusStyle(this,selected,finished); setOnClickListener { onClick() }
    }
    private fun addButton(parent: LinearLayout,label: String,selected: Boolean=false,onClick: ()->Unit): TextView {
        val view=button(label,selected,false,onClick); parent.addView(view,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; rightMargin=dp(8) }); return view
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        librarySources=LibrarySources(this)
        library=Library(this); artwork=ArtworkLoader(this); tvTools=TvTools(this); root=FrameLayout(this).apply { background=TvStyle.backdrop(context) }; setContentView(root)
        CodecCapabilities.init(this)
        CodecCapabilities.logDeviceCapabilities()
        cloudAccount=AccountController(this) { remote ->
            openDetail(remote.series,true,cloudProgress=remote)
        }
        cloudAccount.onHistoryChanged={
            if(homeFeedIdentity!=cloudAccount.recommendationIdentity) {
                homeFeedState.refresh(resetRecommendations=true);homeFeedIdentity=cloudAccount.recommendationIdentity
                if(homeFeed!=null) showCatalog()
            }
            homeFeed?.refreshAccountLabel()
            relatedSection?.refreshLabels()
            detail?.series?.let { accountFavoriteButton?.text=cloudAccount.favoriteActionLabel(it.id) }
            if(screen=="detail" && relatedSection!=null && cloudAccount.signedIn && cloudAccount.reservationState(false).message=="尚未读取预约记录")
                cloudAccount.refreshReservations()
            if(accountHistoryScope!=cloudAccount.historyScope) {
                accountHistoryScope=cloudAccount.historyScope
                listOf(3,4,5).forEach { tabState.remove(it);tabFocus.remove(it) }
                if(accountCatalog()) { page=1;catalogFocus="" }
            }
            if(screen=="catalog" && accountCatalog() && library.isLoaded) {
                val focusNav=nav.any { it.hasFocus() }
                val focusSource=sourceButtons.any { it.hasFocus() }
                val focusManage=historyManage?.hasFocus()==true
                showCatalog(focusNav=focusNav)
                if(focusSource) sourceButtons.getOrNull(1)?.requestFocus()
                else if(focusManage) historyManage?.requestFocus()
                if(cloudAccount.signedIn) {
                    if(tab==5 && cloudAccount.reservationState(reservationOnline).message=="尚未读取预约记录") cloudAccount.refreshReservations()
                    if(isAccountFavorites() && cloudAccount.favoriteState().message=="尚未读取账户收藏") cloudAccount.refreshFavorites()
                }
            }
        }
        updater=AppUpdater(this) { foreground && library.isLoaded && screen=="catalog" && homeFeed==null && !tvTools.showing && !cloudAccount.showing }
        connectivity=getSystemService(ConnectivityManager::class.java)
        runCatching {
            if(android.os.Build.VERSION.SDK_INT>=24) connectivity.registerDefaultNetworkCallback(networkCallback)
            else connectivity.registerNetworkCallback(android.net.NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),networkCallback)
            networkRegistered=true
        }
        favoriteMonitor=FavoriteMonitor(library,repository) { refreshFavoriteLabels() }
        mediaSession=TvMediaSession(this,{ if(foreground && screen=="player") requestPlayback(true) },{ if(foreground && screen=="player") requestPlayback(false) },{ position -> if(foreground && screen=="player") seekTo(position) },{ direction -> skipEpisode(direction) },{ if(foreground && screen=="player") returnToDetail() })
        message(base(),"正在读取本机记录…")
        loadLibrary()
    }
    private fun showLibraryError(problem: Throwable) {
        val body=base(); error(body,problem) { message(base(),"正在读取本机记录…"); loadLibrary() }
    }
    private fun loadLibrary() {
        libraryLoadError=null
        library.loadAsync(onFailure={ problem ->
            if(!isDestroyed) { libraryLoadError=problem; if(foreground) showLibraryError(problem) }
        }) {
            if(!isDestroyed && foreground) { showCatalog(load=true); favoriteMonitor.check(); scheduleRankPrefetch() }
        }
    }
    /** 首屏出现后把榜单读进会话缓存：用户走到排行榜时直接有内容，不用现场等五页。
     *  延迟几秒是为了让本机记录和首页先完成，后台预取不抢首屏的带宽。 */
    private fun scheduleRankPrefetch(delay: Long=4_000) {
        main.removeCallbacks(rankPrefetchTask)
        main.postDelayed(rankPrefetchTask,delay)
    }
    private fun prefetchRankBoards() {
        if(isDestroyed || rankPrefetched) return
        // 不在前台或没有网络时不跑，也不放弃这一轮：稍后重新安排，回到前台或网络恢复时照常预取。
        if(!foreground || !networkAvailable()) { scheduleRankPrefetch(15_000); return }
        // 蜂窝网络下只预热当前默认榜，其余榜单留给用户真正打开时再读，避免后台跑掉二十页流量。
        val metered=connectivity.isActiveNetworkMetered
        val boards=if(metered) listOf(rankBrowser.board) else RankBoard.entries.toList()
        DiagLog.info("Rank prefetch starting boards=${boards.size} metered=$metered")
        boards.forEach { board -> warmRankBoard(board) }
    }
    /** 与排行榜页共用同一个状态机：同榜在途自动去重，所以预取和手动刷新不会互相重复。 */
    private fun warmRankBoard(board: RankBoard) {
        if(rankBrowser.isFresh(board) || !rankBrowser.beginRefresh(board)) return
        rankWorker.submit {
            val result=runCatching { repository.rankSnapshot(board) }
            main.post {
                if(isDestroyed) return@post
                val snapshot=result.getOrNull()
                rankBrowser.endRefresh(board,snapshot)
                // 读到过一次就够了：TTL 内的后续进入零请求，过期后由页面自己静默续期，不在后台反复重跑。
                if(snapshot!=null) rankPrefetched=true
                // 预取完成时用户可能已经停在这个榜上：把已经拿到的数据补进界面，而不是让他继续等。
                if(board==rankBrowser.board) rankScreen?.boardUpdated(board)
                DiagLog.info("Rank prefetch board=${board.label} ok=${snapshot!=null} items=${snapshot?.items?.size ?: 0} pages=${snapshot?.pagesRead ?: 0}/${snapshot?.pagesTotal ?: 0} problem=${result.exceptionOrNull()?.message ?: ""}")
            }
        }
    }
    /**
     * 页面外壳。`rail=true` 时左侧是常驻菜单栏，右侧才是这一页的内容；不带 rail 的详情页与播放页
     * 继续占满整屏（播放页要让画面没有黑边）。
     */
    private fun base(title: String?=null, rail: Boolean=false): LinearLayout {
        root.removeAllViews(); root.background=TvStyle.backdrop(this)
        val horizontal=dp(widthDp()*.05f); val vertical=(resources.displayMetrics.heightPixels*.05f).toInt()
        val container=column()
        if(rail) {
            val shell=row()
            shell.addView(sideRail(),lp(SideRail.widthPx(resources.displayMetrics),-1))
            // 侧栏自己带内边距，内容区只留一条窄的左内边距：海报网格的宽度由 GridMetrics 按
            // SideRail.contentWidthPx 推导，两边算的是同一块宽度。
            container.setPadding(dp(14),vertical,horizontal,vertical)
            shell.addView(container,lp(0,-1).apply { weight=1f }); root.addView(shell,FrameLayout.LayoutParams(-1,-1))
        } else {
            container.setPadding(horizontal,vertical,horizontal,vertical); root.addView(container,FrameLayout.LayoutParams(-1,-1))
        }
        if(title!=null) { val heading=row(); addButton(heading,"‹ 返回") { goBack() }; heading.addView(text(title,22f).apply { setTypeface(null,Typeface.BOLD) },lp(0,dp(44)).apply { weight=1f }); container.addView(heading) }
        return container
    }
    /**
     * 左侧菜单栏：品牌在顶部，七个入口竖向排。
     *
     * 这一排原本横在内容上方，占掉一整条高度预算，也把「当前在哪一栏」压成一行里七个相邻小块。
     * 移到左侧之后方向跟着换：上下键在菜单里走，右键进内容，内容第一行按左键回到当前这一栏。
     * 菜单项一律单行、放不下就省略号，不靠加宽侧栏解决长名字——侧栏宽度由 [SideRail] 一处决定。
     */
    private fun sideRail(): LinearLayout {
        val rail=column().apply { setPadding(dp(10),dp(12),dp(10),dp(12)) }
        val brand=row()
        brand.addView(ImageView(this).apply { setImageResource(com.hongguotv.nativeapp.R.drawable.app_icon) },lp(dp(26),dp(26)).apply { rightMargin=dp(8) })
        brand.addView(text("红果",20f).apply { typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL) })
        rail.addView(brand,lp(-1,-2).apply { bottomMargin=dp(12) })
        listOf("首页","找剧","排行榜","收藏下载","观看历史","账户预约","设置").forEachIndexed { index,label ->
            rail.addView(navButton(label,index),lp(-1,-2).apply { bottomMargin=dp(5) })
        }
        // 菜单内部先串好上下，再由各页面把「右键进内容」接到自己那一屏的第一个控件上。
        nav.forEachIndexed { index,item ->
            item.nextFocusUpId=if(index==0) item.id else nav[index-1].id
            item.nextFocusDownId=if(index==nav.lastIndex) item.id else nav[index+1].id
        }
        rail.addView(text("上下换栏目 · 右键进内容",10f,muted).apply { setPadding(dp(4),dp(10),dp(4),0) })
        return rail
    }
    /**
     * 把左侧菜单和这一屏的第一个控件接起来：菜单里任何一栏按右键都落到 [target]，[target] 按左键
     * 回到当前这一栏。各页面只负责给出自己那一屏的第一个控件，方向怎么定在这里说一次。
     */
    private fun enterContent(target: View) {
        nav.forEach { it.nextFocusRightId=target.id }
        val back=nav.getOrNull(tab)?.id ?: return
        // 目标自己已经有「向左」的去向（同一行里的相邻按钮）时不覆盖它，否则那一行的左右链会被剪断；
        // 那种情况下从这一行回到菜单走 ↑ 仍然通。
        if(target.nextFocusLeftId==View.NO_ID) target.nextFocusLeftId=back
    }
    private fun navButton(label: String,index: Int): TextView {
        val item=text(label,if(widthDp()<1000) 13f else 15f).apply {
            gravity=Gravity.START or Gravity.CENTER_VERTICAL; maxLines=1; ellipsize=TextUtils.TruncateAt.END
            minHeight=dp(40); setPadding(dp(11),dp(9),dp(11),dp(9))
            isFocusable=true; isFocusableInTouchMode=true
            setOnClickListener { switchTab(index) }
        }
        fun paint(focused: Boolean) {
            // 当前所在的一栏恒为橙底深色字，和界面稿一致；焦点落在别的一栏时画一层玻璃加亮边。
            item.setTextColor(if(index==tab) bg else if(focused) TvStyle.text else muted)
            item.background=if(index==tab) rounded(accent) else if(focused) rounded(TvStyle.raised,TvStyle.edge) else rounded(Color.TRANSPARENT)
            item.setTypeface(null,if(index==tab || focused) Typeface.BOLD else Typeface.NORMAL)
        }
        paint(false); item.setOnFocusChangeListener { _,focused -> paint(focused) }; nav+=item
        return item
    }
    private fun loadCover(view: ImageView,url: String) {
        var ancestor: View?=view
        var focused=false
        while(ancestor!=null && ancestor!==root) {
            if(ancestor.isFocused) { focused=true; break }
            ancestor=ancestor.parent as? View
        }
        artwork.load(view,url,if(focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE)
    }
    /**
     * Same read, sized to the grid slot instead of to whatever the frame happens to measure right now.
     * A later re-fit changes the frame, and without a fixed request size that would ask the loader for
     * the same cover again at a new size, which feeds back into the ratio the frames are measured from.
     * The caller is told when the artwork lands so the whole grid can be re-measured once.
     */
    private fun loadCover(view: ImageView,url: String,widthPx: Int,heightPx: Int,onApplied: ()->Unit) {
        var ancestor: View?=view
        var focused=false
        while(ancestor!=null && ancestor!==root) {
            if(ancestor.isFocused) { focused=true; break }
            ancestor=ancestor.parent as? View
        }
        artwork.load(view,url,if(focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE,widthPx,heightPx,onApplied)
    }
    /** The shelves measure their own slots, so they keep asking for the size the view actually has. */
    private fun loadCover(view: ImageView,url: String,onApplied: ()->Unit)=loadCover(view,url,0,0,onApplied)
    private fun cancelWork() {
        deferredWork?.discard?.invoke(); deferredWork=null
        workScope?.cancel(); workScope=null
        workJob?.cancel(true); workJob=null
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }
    private fun invalidatePage() {
        generation++; cancelWork(); artwork.cancelPage()
    }
    private fun releaseCatalogViews() {
        searchSuggestions?.close();searchSuggestions=null
        discoveryScreen?.close();discoveryScreen=null
        continuousCatalog?.let { view ->
            view.capture()?.let { continuousPositions[continuousKey]=it }
            view.close()
        }
        continuousCatalog=null
        while(continuousPositions.size>20) continuousPositions.remove(continuousPositions.keys.first())
        homeFeed?.close();homeFeed=null
        relatedSection=null;accountFavoriteButton=null
        homeScreen?.let { homePosition=it.capturePosition() }
        catalogScroll?.let { scrollPositions[catalogPageKey]=it.scrollY }
        catalogBody=null
        homeScreen=null; selectionPreview=null; catalogScroll=null
        nav.clear(); sourceButtons.clear(); typeButtons.clear(); searchInput=null; searchButton=null; searchActions.clear()
        historyManage=null; rankRefresh=null; rankSubtitle=null; collectionBack=null; favoriteBadges.clear()
        downloadBadges.clear(); downloadPage.clear()
        rankScreen=null
        favoriteStatus=null; favoriteCheck=null; homeUpdates=null; resumeCards.clear()
        catalogCards.clear(); cardImages.clear()
    }
    private fun <T> work(action: ()->T,done: (T)->Unit,failed: (Throwable)->Unit) {
        cancelWork()
        val ticket=generation; val scope=RequestScope(); workScope=scope
        workJob=io.submit {
            try {
                val result=scope.run(action)
                main.post {
                    val discard={ if(result is RemoteVideo) result.close(); Unit }
                    if(isDestroyed || generation!=ticket) discard()
                    else if(foreground) done(result)
                    else { deferredWork?.discard?.invoke(); deferredWork=DeferredUi({ done(result) },discard) }
                }
            } catch(e: Exception) {
                main.post {
                    if(!isDestroyed && generation==ticket) {
                        if(foreground) failed(e) else deferredWork=DeferredUi({ failed(e) })
                    }
                }
            }
        }
    }
    private fun message(parent: LinearLayout,label: String) { parent.addView(text(label,17f,muted).apply { setPadding(0,dp(28),0,dp(18)) }) }
    private fun error(parent: LinearLayout,problem: Throwable,retry: ()->Unit) {
        message(parent,"暂时无法加载，请检查网络后重试。")
        val detail=if(problem is java.net.UnknownHostException) "无法连接内容网站" else if(problem is java.net.SocketTimeoutException) "连接超时" else problem.message.orEmpty().replace(Regex("https?://\\S+"),"[地址]").take(160)
        parent.addView(text(detail,13f,muted)); addButton(parent,"重试",onClick=retry).requestFocus()
    }
    private fun switchTab(next: Int) {
        if(tab==1) { saveDiscoveryDraft();continuousCatalog?.capture()?.let { catalogFocus=it.id } }
        leaveCollection()
        tabState[tab]=CatalogState(page,catalog,hasMore,ranking); tabFocus[tab]=catalogFocus
        tab=next; val saved=tabState[next]; page=saved?.page ?: 1; catalog=saved?.items ?: emptyList(); hasMore=saved?.hasMore ?: false; ranking=saved?.ranking; catalogFocus=tabFocus[next].orEmpty()
        showCatalog(load=(next<=2 && catalog.isEmpty()))
        refreshAccountSection()
    }
    private fun switchContentType(type: ContentType) {
        if(library.contentType==type) return
        leaveCollection()
        (searchInput as? EditText)?.let { query=it.text.toString().trim() }
        library.contentType=type
        tabState.remove(0); tabFocus.remove(0)
        releaseCatalogViews()
        page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""; homePosition=null
        showCatalog(load=(tab==0 || query.isNotBlank()),focusType=true)
    }
    private fun leaveCollection() {
        if(collection==null) return
        collection=null
        collectionReturn?.let { page=it.page; catalog=it.items; hasMore=it.hasMore; ranking=it.ranking }
        catalogFocus=collectionFocus; collectionReturn=null
    }
    private fun showCollection(kind: String) {
        collectionReturn=CatalogState(page,catalog,hasMore,ranking); collectionFocus=catalogFocus
        collection=kind; page=1; catalogFocus=""; showCatalog()
    }
    private fun isAccountHistory()=tab==4 && librarySources.accountHistory
    private fun isAccountFavorites()=tab==3 && librarySources.accountFavorites
    private fun isLocalHistory()=tab==4 && !librarySources.accountHistory
    private fun isLocalFavorites()=tab==3 && librarySources.favoritesSource==0
    private fun isLocalDownloads()=tab==3 && librarySources.localDownloads
    private fun accountCatalog()=isAccountHistory() || isAccountFavorites() || tab==5
    private fun refreshAccountSection() {
        if(isAccountHistory()) cloudAccount.refreshHistory()
        if(isAccountFavorites()) { cloudAccount.refreshFavorites();cloudAccount.refreshHistory() }
        if(tab==5) { cloudAccount.refreshReservations();cloudAccount.refreshHistory() }
    }
    private fun collectionEpisodeLabel(series: Series): String {
        val remote=isAccountFavorites() || isAccountHistory() || tab==5
        val cloud=if(remote) cloudAccount.progress(series.id) else null
        val local=if(!remote) library.progress(series.id) else null
        val update=if(!remote) library.favoriteUpdate(series.id) else null
        val total=maxOf(EpisodeSummary.total(series.badge),EpisodeSummary.total(cloud?.series?.badge.orEmpty()),EpisodeSummary.total(local?.series?.badge.orEmpty()),cloud?.episodeCount ?: 0,update?.total ?: 0)
        return EpisodeSummary.label(total,cloud?.episodeIndex ?: local?.episodeIndex,account=remote,
            ready=cloudAccount.historyReady,loading=cloudAccount.historyLoading,
            markedWatched=!remote && library.watched(series.id),pending=tab==5 && !reservationOnline,added=update?.added ?: 0)
    }
    private fun switchLibrarySource(source: Int) {
        if(tab==3) librarySources.favoritesSource=source else librarySources.accountHistory=source==1
        page=1;catalogFocus="";catalog=emptyList();tabState.remove(tab);tabFocus.remove(tab)
        showCatalog()
        sourceButtons.getOrNull(source)?.requestFocus()
        refreshAccountSection()
    }
    private fun localCatalog()=tab in 3..5 || collection!=null
    private fun localItems(): List<Series> = when(collection) {
        "hot" -> collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }
        "later" -> library.later()
        "updates" -> library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        "resume" -> library.history().filterNot { library.watched(it.series.id) }.map { it.series }
        else -> when {
            isAccountFavorites() -> cloudAccount.favoriteState().rows.map { it.series }
            isAccountHistory() -> cloudAccount.historyRows().map { it.series }
            tab==5 -> cloudAccount.reservationState(reservationOnline).rows.map { it.series }
            isLocalFavorites() -> library.favorites()
            isLocalDownloads() -> downloadedSeries()
            else -> library.history().map { it.series }
        }
    }
    private fun showCatalog(load: Boolean=false,focusNav: Boolean=false,focusType: Boolean=false) {
        relatedSection=null; detailTrail.clear()
        reservationFilters.clear()
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        // Never cache a new page number with the previous page's results while a request is pending.
        if(load) {
            val cached=if(tab==0 && page==1) library.cachedHome(library.contentType) else null
            catalog=cached?.items ?: emptyList(); hasMore=cached?.hasMore ?: false; ranking=null; homeFromCache=cached!=null
        }
        // 菜单栏由 base(rail=true) 生成在左侧，这里只往内容区里放这一页的东西。
        invalidatePage(); screen="catalog"; releaseCatalogViews(); browseHeaderRows=emptyList(); val container=base(rail=true)
        if(tab!=0 && foreground && library.isLoaded && !favoriteMonitor.running) main.post { if(foreground && screen=="catalog") favoriteMonitor.check() }
        if(tab==6) {
            val scroll=ScrollView(this); val body=column(); scroll.addView(body); container.addView(scroll,lp(-1,0).apply { weight=1f })
            settings(body); if(focusNav) nav[tab].requestFocus(); return
        }
        if(tab==0) {
            favoriteMonitor.stop()
            homeFeedIdentity=cloudAccount.recommendationIdentity
            val feed=HomeFeedScreen(this,homeFeedState,nav.toList(),
                { openDetail(it,false) },::accountFavoriteAction,cloudAccount::favoriteActionLabel,
                PublicFeedBackend(library.maxQuality,account=cloudAccount.recommendationCredentials(),startupCache=FeedStartupCache(this)),Media3TrialPlayback(this),
                { series,position -> autoEnterFullscreen(series,position) },
                { series -> warmTransitionCover(series) },autoFullscreenGuard)
            homeFeed=feed
            container.addView(feed,lp(-1,0).apply { weight=1f })
            feed.start(foreground,focusNav)
            return
        }
        if(tab==2) {
            val ranks=RankingScreen(this,rankBrowser,nav,tvTools,{ view,url -> loadCover(view,url) },
                { item -> openDetail(item,false) },{ item,anchor -> quickActions(item,anchor) },
                { board,done ->
                    // 榜单加载走独立并行通道：不与全局 work() 互相取消，快速切换多个榜单时
                    // 各自的读取都会完成并写入会话缓存。
                    rankWorker.submit {
                        val result=runCatching { repository.rankSnapshot(board) }
                        main.post {
                            if(isDestroyed) return@post
                            result.fold(
                                { done(it,null) },
                                { problem ->
                                    // A page that never recovered still carries the rows that did load; hand them
                                    // over so the screen shows a clearly labelled partial board, never an empty one.
                                    done((problem as? IncompleteRankSnapshotException)?.partial,problem.message ?: "网络暂不可用")
                                },
                            )
                        }
                    }
                })
            container.addView(ranks,lp(-1,0).apply { weight=1f })
            rankScreen=ranks
            ranks.start(load,focusNav)
            return
        }
        if(tab==0) {
            val types=row().apply { setPadding(0,dp(2),0,dp(6)) }
            types.addView(text("片库",12f,muted),lp(dp(42),-2))
            ContentType.entries.forEach { type ->
                typeButtons[type]=addButton(types,type.label,library.contentType==type) { switchContentType(type) }
                    .apply { isSelected=library.contentType==type; nextFocusUpId=nav[tab].id; nextFocusLeftId=nav[tab].id }
            }
            types.addView(text("长按确认 · 管理片单",12f,muted).apply { setPadding(dp(14),0,0,0) })
            container.addView(types)
            enterContent(typeButtons.getValue(library.contentType))
        }
        if(tab==1) {
            val searchRow=row(); val input=EditText(this).apply { id=View.generateViewId(); hint="输入剧名、关键词或拼音"; setText(searchDraft ?: query); textSize=16f; setTextColor(white); setHintTextColor(muted); isSingleLine=true; maxLines=1; filters=arrayOf(android.text.InputFilter.LengthFilter(80)); imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH }
            searchRow.addView(input,lp(0,dp(45)).apply { weight=1f; rightMargin=dp(10) })
            fun search() { val next=input.text.toString().trim(); if(next.isBlank()) { returnToDiscovery();return }; runSearch(next) }
            searchInput=input; searchButton=addButton(searchRow,"搜索") { search() }; input.nextFocusUpId=nav[tab].id; searchButton?.nextFocusUpId=input.nextFocusUpId
            lateinit var recent: TextView
            recent=addButton(searchRow,"历史") { showSearchHistory(recent) }; recent.nextFocusUpId=input.nextFocusUpId
            lateinit var phone: TextView
            phone=addButton(searchRow,"手机输入") { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken,0); tvTools.phoneInput(phone) { runSearch(it) } }; phone.nextFocusUpId=input.nextFocusUpId
            searchActions.addAll(listOf(recent,phone))
            if(query.isNotBlank()) searchActions+=addButton(searchRow,"返回分类") { returnToDiscovery() }.apply { nextFocusUpId=input.nextFocusUpId }

            enterContent(input)
            input.setOnEditorActionListener { _,_,_-> search(); true }; container.addView(searchRow)
            searchSuggestions=SearchSuggestionsView(this,input,listOfNotNull(searchButton)+searchActions,
                { if(query.isBlank()) discoveryScreen?.entry()
                  else continuousCatalog?.grid ?: catalogBody?.getFocusables(View.FOCUS_DOWN)?.firstOrNull() },
                repository::searchSuggestions,::runSearch).also { container.addView(it) }
            if(query.isBlank()) {
                val browser=DiscoveryScreen(this,discoveryBrowser,input,{ view,url -> loadCover(view,url) },
                    { openDetail(it,false) },::quickActions,
                    { selection,cursor,done -> work({ repository.filteredDiscovery(selection,cursor) },{ done(it,null) },{ done(null,it) }) })
                discoveryScreen=browser;browser.navigationChanged={ searchSuggestions?.updateNavigation() }
                // Browsing the poster grid downward clears the page of the search and filter rows, on the remote and by dragging.
                browser.onHeaderHidden={ hidden ->
                    searchRow.visibility=if(hidden) View.GONE else View.VISIBLE
                    enterContent(if(hidden) browser.catalogGrid else input)
                    browser.setUpper(if(hidden) nav[tab] else input)
                }
                container.addView(browser,lp(-1,0).apply { weight=1f })
                browser.start(!focusNav);searchSuggestions?.updateNavigation()
                if(focusNav) nav[tab].requestFocus()
                return
            }
            container.addView(text("关键词搜索覆盖全部剧集 · 返回分类可组合筛选",12f,muted).apply { setPadding(0,dp(6),0,dp(5)) })

        } else if(tab>2) {
            val headerRows=mutableListOf<View>()
            val heading=row().apply { setPadding(0,dp(12),0,dp(6)) }
            headerRows+=heading
            heading.addView(text(when(tab) { 3->"收藏下载";4->"观看历史";else->"账户预约" },25f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
            if(isLocalFavorites()) favoriteCheck=addButton(heading,"检查更新") { favoriteMonitor.check(force=true) }.apply { nextFocusUpId=nav[tab].id }
            if(isLocalHistory() && library.history().isNotEmpty()) {
                historyManage=addButton(heading,"管理本机记录") {
                    val rows=library.history()
                    tvTools.choose("选择要管理的本机观看记录",rows.map { it.series.title },historyManage,{ index -> manageHistory(rows[index].series,historyManage) },"清空本机记录") {
                        tvTools.confirm("清空本机观看记录","只删除这台电视的观看进度，账户历史和本机收藏均保留。",historyManage) { library.clearHistory();catalogFocus="";showCatalog() }
                    }
                }.apply { nextFocusUpId=nav[tab].id }
            }
            if(accountCatalog()) {
                historyManage=addButton(heading,if(!cloudAccount.signedIn) "登录红果" else when { isAccountFavorites()->"刷新收藏";isAccountHistory()->"刷新历史";else->"刷新预约" }) {
                    if(!cloudAccount.signedIn) cloudAccount.show() else refreshAccountSection()
                }.apply { nextFocusUpId=nav[tab].id }
                addButton(heading,"账号管理") { cloudAccount.show() }.apply { nextFocusUpId=nav[tab].id }
            }
            container.addView(heading)
            if(tab==3 || tab==4) {
                val sources=row().apply { setPadding(0,dp(4),0,dp(8)) }
                headerRows+=sources
                val labels=if(tab==3) listOf("本机收藏","账户收藏","本机下载") else listOf("本机历史","账户历史")
                val current=if(tab==3) librarySources.favoritesSource else if(librarySources.accountHistory) 1 else 0
                labels.forEachIndexed { index,label ->
                    sourceButtons+=addButton(sources,label,current==index) {
                        if(current!=index) switchLibrarySource(index)
                    }.apply { nextFocusUpId=historyManage?.id ?: favoriteCheck?.id ?: nav[tab].id }
                }
                sourceButtons.forEach { it.nextFocusDownId=it.id }
                sourceButtons.forEachIndexed { index,button ->
                    button.nextFocusLeftId=sourceButtons[maxOf(0,index-1)].id
                    button.nextFocusRightId=sourceButtons[minOf(sourceButtons.lastIndex,index+1)].id
                }
                container.addView(sources)
                // 从菜单右键进来落在当前这一来源；这一排的第一个按钮另外接一条回到菜单的左键，
                // 保证「本机收藏 ← 账户收藏」这样的相邻链不被剪断。
                enterContent(sourceButtons[current])
                sourceButtons.first().nextFocusLeftId=nav.getOrNull(tab)?.id ?: sourceButtons.first().nextFocusLeftId
                favoriteCheck?.nextFocusDownId=sourceButtons[current].id
                historyManage?.nextFocusDownId=sourceButtons[current].id
                val note=when {
                    isAccountFavorites() -> "${cloudAccount.accountLabel} · ${cloudAccount.favoriteState().message}\n与手机红果同步；长按剧集可管理账户收藏"
                    isAccountHistory() -> "${cloudAccount.accountLabel} · ${cloudAccount.historyStatus}\n显示当前账号最近 50 部云端记录，续播使用账号进度"
                    isLocalHistory() -> "只保存在这台电视，管理和清空不影响账户历史"
                    isLocalDownloads() -> "已经存在这台电视上的内容，没有网络也能播。正在缓存的剧也会出现在这里，长按可以停掉它或删掉它的缓存。" + if(unattributedCacheCount()>0) "\n另有 ${unattributedCacheCount()} 个旧版本缓存的片段认不出属于哪部剧，可在播放界面的缓存管理里删除" else ""
                    else -> "只保存在这台电视，不自动上传或合并到账户收藏"
                }
                val noteView=text(note,13f,muted).apply { setPadding(0,0,0,dp(6)) }
                headerRows+=noteView;container.addView(noteView)
            }
            if(tab==5) {
                val state=cloudAccount.reservationState(reservationOnline)
                val noteView=text("${cloudAccount.accountLabel} · ${state.message}\n每类读取最近 20 部预约，以下数量为当前已加载数",13f,muted).apply { setPadding(0,0,0,dp(6)) }
                headerRows+=noteView;container.addView(noteView)
                val filters=row()
                headerRows+=filters
                for(online in listOf(true,false)) {
                    val category=cloudAccount.reservationState(online)
                    val count=if(category.loaded) category.rows.size.toString() else "—"
                    reservationFilters+=addButton(filters,"${if(online) "已上线" else "待上线"} · $count",reservationOnline==online) {
                        reservationOnline=online;page=1;catalogFocus="";showCatalog()
                    }.apply { nextFocusUpId=historyManage!!.id }
                }
                container.addView(filters)
                historyManage?.nextFocusDownId=reservationFilters[if(reservationOnline) 0 else 1].id
                enterContent(historyManage!!)
            }
            if(isLocalFavorites()) {
                val status=text(favoriteMonitor.status,13f,muted).apply { setPadding(0,0,0,dp(6)) }
                favoriteStatus=status;headerRows+=status;container.addView(status)
            }
            browseHeaderRows=headerRows
        }
        val body=column(); catalogBody=body; container.addView(body,lp(-1,0).apply { weight=1f })
        if(localCatalog()) {
            catalog=localItems(); ranking=null; page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=page*pageSize<catalog.size
        }
        if(load) {
            if(tab==0) catalogGrid(body,focusNav,focusType,loading=true)
            else { message(body,"正在加载…"); if(focusType) typeButtons[library.contentType]?.requestFocus() else nav[tab].requestFocus() }
            val requestTab=tab; val requestPage=page; val requestQuery=query; val requestType=library.contentType
            work({
                val result=when(requestTab) { 0 -> repository.home(requestPage,requestType); 2 -> repository.comicRanking(requestPage); else -> repository.search(requestQuery,requestPage,ContentType.SHORT) }
                result
            }, { result ->
                if(requestTab==0 && requestPage==1) library.cacheHome(requestType,result.items,result.hasMore)
                if(requestTab==0 && requestPage==1 && (homeFromCache || tvTools.showing || updater.showing)) {
                    homeScreen?.refresh?.text="热门已更新 · 按确认查看"
                    homeScreen?.refresh?.setOnClickListener { catalog=result.items; hasMore=result.hasMore; ranking=result.ranking; showCatalog() }
                } else {
                    catalog=result.items; hasMore=result.hasMore; ranking=result.ranking
                    val keepNav=nav.any { it.hasFocus() }; val keepType=typeButtons.values.any { it.hasFocus() }
                    val keepInput=searchInput?.hasFocus()==true
                    val keepSuggestion=searchSuggestions?.findFocus()
                    rankSubtitle?.text=ranking?.updatedText?.ifBlank { "来源：红果漫剧热播榜" } ?: "来源：红果漫剧热播榜"
                    body.removeAllViews(); catalogGrid(body,keepNav || focusNav,keepType || focusType)
                    if(keepInput) searchInput?.requestFocus()
                    else if(keepSuggestion!=null) keepSuggestion.requestFocus()
                }
            }, { problem ->
                if(requestTab==0 && requestPage==1) {
                    homeScreen?.refresh?.text=if(catalog.isNotEmpty()) "当前显示上次内容 · 联网后按确认刷新" else "热门暂时无法加载 · 按确认重试"
                    homeScreen?.refresh?.setOnClickListener { showCatalog(true) }
                    return@work
                }
                catalog=emptyList(); hasMore=false; ranking=null; rankSubtitle?.text="榜单加载失败"
                if(problem is SearchSessionExpiredException) {
                    page=1; catalogFocus=""
                    Toast.makeText(this,"搜索结果已过期，已回到第 1 页刷新",Toast.LENGTH_LONG).show()
                    showCatalog(true)
                } else {
                    body.removeAllViews()
                    error(body,problem) { showCatalog(true) }
                    searchSuggestions?.updateNavigation()
                    if(resumeCards.isNotEmpty()) resumeCards.first().requestFocus()
                }
            })
        } else catalogGrid(body,focusNav,focusType)
    }
    private fun catalogGrid(body: LinearLayout,focusNav: Boolean,focusType: Boolean=false,loading: Boolean=false) {
        if(tab==0 && page==1 && collection==null) { renderHome(body,focusNav,focusType,loading); return }
        resumeCards.clear(); catalogCards.clear(); cardImages.clear(); collectionBack=null
        if(collection!=null) {
            val heading=row()
            collectionBack=addButton(heading,"‹ 返回首页") { leaveCollection(); showCatalog() }.apply {
                nextFocusUpId=typeButtons[library.contentType]?.id ?: nav[tab].id
                nextFocusDownId=id
            }
            heading.addView(text(when(collection) { "later" -> "稍后看"; "updates" -> "收藏有更新"; "hot" -> "热门发现"; else -> "接着看" },22f))
            browseHeaderRows=browseHeaderRows+heading
            body.addView(heading)
            typeButtons.values.forEach { it.nextFocusDownId=collectionBack!!.id }
        }
        catalogPageKey="$tab:${collection.orEmpty()}:$page:$query:${if(accountCatalog()) cloudAccount.historyScope else 0}:$reservationOnline:${if(tab==3) librarySources.favoritesSource else if(tab==4) librarySources.accountHistory else -1}"
        if(tab==1 && collection==null) {
            renderContinuousDiscovery(body,focusNav,focusType)
            return
        }
        val preview=SeriesPreview(this); selectionPreview=preview; body.addView(preview)
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }; catalogScroll=scroll
        val list=column(); scroll.addView(list); body.addView(scroll,lp(-1,0).apply { weight=1f })
        var restoringScroll=true
        val displayed=if(localCatalog()) catalog.drop((page-1)*pageSize).take(pageSize) else if(tab==0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        if(displayed.isEmpty()) {
            val empty=when {
                tab==1 -> if(query.isBlank()) "该分类暂无剧集，可切换题材或输入关键词搜索" else "没有找到相关剧集，换个关键词试试"
                isAccountFavorites() -> if(!cloudAccount.signedIn) "登录红果后查看账户收藏，本机收藏仍可使用" else if(cloudAccount.favoriteState().loading) "正在读取账户收藏…" else if(!cloudAccount.favoriteState().loaded) "账户收藏读取失败，请按上方刷新重试" else "暂无已读取的账户收藏，可在手机收藏后刷新"
                isLocalFavorites() -> "在剧集详情中加入本机收藏，喜欢的剧就会出现在这里"
                isLocalDownloads() -> "还没有缓存过任何一集。在剧集详情点「缓存全部」，或在播放界面选「缓存本集」，之后就能离线播放"
                isAccountHistory() -> if(!cloudAccount.signedIn) "登录红果后查看账户历史，本机历史仍可使用" else if(cloudAccount.historyLoading) "正在读取账户观看历史…" else "暂无已读取的云端记录，可按上方刷新重试"
                isLocalHistory() -> "在这台电视播放过的剧集会自动保存在这里"
                tab==5 -> if(!cloudAccount.signedIn) "登录红果账号后，在这里同步手机预约" else if(cloudAccount.reservationState(reservationOnline).loading) "正在读取预约记录…" else if(!cloudAccount.reservationState(reservationOnline).loaded) "预约读取失败，请按上方刷新预约重试" else if(reservationOnline) "当前没有已上线的预约" else "当前没有待上线的预约"
                else -> "本页没有更多内容"
            }
            message(list,if(loading) "正在加载推荐…" else empty)
            if((tab<=2 || localCatalog()) && page>1) addButton(list,"上一页") { page--; showCatalog(!localCatalog()) }
            if((tab<=2 || localCatalog()) && hasMore) addButton(list,"下一页") { page++; showCatalog(!localCatalog()) }
            if(resumeCards.isNotEmpty()) {
                typeButtons.values.forEach { it.nextFocusDownId=resumeCards.first().id }
                resumeCards.forEach { it.nextFocusDownId=it.id }
            }
            if(focusType) typeButtons[library.contentType]?.requestFocus() else if(collectionBack!=null && !focusNav) collectionBack?.requestFocus() else if(sourceButtons.isNotEmpty() && !focusNav) sourceButtons[if(tab==3) librarySources.favoritesSource else if(librarySources.accountHistory) 1 else 0].requestFocus() else if(focusNav || resumeCards.isEmpty()) nav[tab].requestFocus() else resumeCards.first().requestFocus()
            return
        }
        val metrics=resources.displayMetrics
        val usable=SideRail.contentWidthPx(metrics); val count=GridMetrics.columns(metrics,usable); val gap=GridMetrics.gap(metrics); val width=GridMetrics.cardWidth(metrics,count,gap,usable)
        val coverHeight=GridMetrics.posterHeight(width,gap)
        val cards=mutableListOf<View>()
        displayed.chunked(count).forEach { items ->
            val line=row(); line.gravity=Gravity.TOP
            items.forEachIndexed { columnIndex,item ->
                val card=column(); card.setPadding(dp(4),dp(4),dp(4),dp(9)); focusStyle(card); card.contentDescription=item.title; card.tag=item.id; catalogCards[item.id]=card
                val position=if(tab==2) ranking?.positions?.get(item.id) else null
                val artwork=FrameLayout(this); card.addView(artwork,lp(-1,coverHeight))
                // 槽位固定是竖版比例，横 banner 一类的封面由 CoverSlot 自己垫背景，这里不再需要第二层视图。
                val image=CoverSlot(this); artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); loadCover(image,item.cover,width,coverHeight){}; cardImages[item.id]=image to item.cover
                if(tab==2) {
                    val rankLabel=position?.rank?.let { "第 $it 名" } ?: "名次暂无"
                    artwork.addView(text(rankLabel,15f,if((position?.rank ?: Int.MAX_VALUE)<=3) bg else white).apply { setTypeface(null,Typeface.BOLD); setPadding(dp(8),dp(5),dp(8),dp(5)); background=rounded(if((position?.rank ?: Int.MAX_VALUE)<=3) accent else TvStyle.raised) },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START))
                    card.contentDescription="$rankLabel，${item.title}，${position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"}"
                }
                card.addView(text(item.title,14f).apply { maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(7),dp(3),0) },lp(-1,-2).apply { weight=1f })
                val cloud=if(isAccountHistory()) cloudAccount.progress(item.id) else null
                val progress=cloud?.let { WatchProgress(it.series,it.episodeId,it.episodeIndex,it.position,it.duration,false,it.updatedAt) } ?: if(isLocalHistory() || collection=="resume") library.progress(item.id) else null
                val summary=when {
                    tab==5 -> collectionEpisodeLabel(item)+"\n"+selectionStatus(item)
                    tab==3 -> if(isLocalDownloads()) downloadBadge(item) else collectionEpisodeLabel(item)
                    tab==4 -> collectionEpisodeLabel(item)+(progress?.let { " · ${formatTime(it.position)}" } ?: "")
                    tab==2 -> position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"
                    else -> item.badge
                }
                val badge=text(summary,12f,if(tab==2 || isLocalFavorites() || isLocalDownloads()) accent else muted).apply {
                    maxLines=if(tab==5) 3 else if(tab==3 || tab==4) 2 else 1;minLines=maxLines
                    minHeight=dp(if(tab==5) 50 else if(tab==3 || tab==4) 34 else 19)
                    ellipsize=TextUtils.TruncateAt.END;setPadding(dp(3),0,0,0)
                }
                card.addView(badge,lp(-1,-2)); if(isLocalFavorites()) favoriteBadges[item.id]=badge; if(isLocalDownloads()) downloadBadges[item.id]=badge
                card.setOnClickListener { if(reservationNotice(item,card)) return@setOnClickListener; catalogFocus=item.id; openDetail(item,isLocalHistory() || isAccountHistory() || collection=="resume" || collection=="updates",cloudProgress=if(isAccountHistory()) cloudAccount.progress(item.id) else null) }
                card.setOnLongClickListener { catalogFocus=item.id; quickActions(item,card); true }
                card.setOnKeyListener { _,key,event -> if(key==KeyEvent.KEYCODE_MENU) { if(event.action==KeyEvent.ACTION_UP) { catalogFocus=item.id; quickActions(item,card) }; true } else false }
                card.setOnFocusChangeListener { _,focused -> card.background=TvStyle.card(this,focused); if(focused) { catalogFocus=item.id; loadCover(image,item.cover,width,coverHeight){}; preview.show(item,selectionStatus(item)); if(!restoringScroll) scroll.post { scroll.smoothScrollTo(0,when { line.top<scroll.scrollY -> line.top; line.bottom>scroll.scrollY+scroll.height -> (line.bottom-scroll.height).coerceAtLeast(0); else -> scroll.scrollY }) } } }
                // 每一列用同一个宽度、海报用同一个高度，整行天然等高，不需要等封面到达后再逐张改。
                line.addView(card,lp(width,-1).apply { if(columnIndex<count-1) rightMargin=gap }); cards+=card
            }
            list.addView(line,lp(-1,-2).apply { bottomMargin=dp(10) })
        }
        val paging=row(); paging.gravity=Gravity.CENTER
        var prev: View?=null; var next: View?=null
        if(tab<=2 || localCatalog()) {
            prev=addButton(paging,"上一页") { if(page>1) { page--; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=page>1; isFocusable=page>1; alpha=if(page>1) 1f else .4f }
            paging.addView(text(if(localCatalog()) "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页" else if(tab==2 && ranking!=null) "第 $page / ${ranking!!.totalPages} 页" else "第 $page 页",14f,muted).apply { gravity=Gravity.CENTER },lp(dp(if(tab==2) 135 else 95),dp(44)))
            next=addButton(paging,"下一页") { if(hasMore) { page++; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=hasMore; isFocusable=hasMore; alpha=if(hasMore) 1f else .4f }
            if(collection=="hot" && !hasMore && collectionReturn?.hasMore==true) {
                next=addButton(paging,"下一批热门") { collection=null; collectionReturn=null; page=2; catalogFocus=""; showCatalog(true) }
            }
            list.addView(paging,lp(-1,dp(50)))
        }
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%count==0) card.id else cards[index-1].id
            card.nextFocusRightId=if(index%count==count-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<count) (searchInput?.id ?: sourceButtons.getOrNull(if(isAccountHistory() || isAccountFavorites()) 1 else 0)?.id ?: collectionBack?.id ?: reservationFilters.getOrNull(if(reservationOnline) 0 else 1)?.id ?: typeButtons[library.contentType]?.id ?: rankRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: resumeCards.getOrNull(minOf(index,2))?.id ?: nav[tab].id) else cards[index-count].id
            card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else if(index/count<cards.lastIndex/count) cards.last().id else next?.takeIf { it.isFocusable }?.id ?: prev?.takeIf { it.isFocusable }?.id ?: card.id
        }
        enterContent(searchInput ?: typeButtons[library.contentType] ?: rankRefresh ?: favoriteCheck ?: historyManage ?: cards.first())
        rankRefresh?.nextFocusDownId=cards.first().id
        historyManage?.nextFocusDownId=reservationFilters.getOrNull(if(reservationOnline) 0 else 1)?.id ?: cards.first().id
        reservationFilters.forEach { it.nextFocusDownId=cards.first().id }
        favoriteCheck?.nextFocusDownId=cards.first().id
        collectionBack?.nextFocusDownId=cards.first().id
        resumeCards.forEachIndexed { index,v -> v.nextFocusDownId=cards[minOf(index,cards.lastIndex)].id }
        if(resumeCards.isNotEmpty()) cards.take(count).forEachIndexed { index,v -> v.nextFocusUpId=resumeCards[minOf(index,resumeCards.lastIndex)].id }
        else homeUpdates?.let { updates -> updates.nextFocusUpId=typeButtons[library.contentType]?.id ?: nav[0].id; updates.nextFocusDownId=cards.first().id; cards.take(count).forEach { it.nextFocusUpId=updates.id } }
        typeButtons.values.forEach { it.nextFocusDownId=searchInput?.id ?: collectionBack?.id ?: resumeCards.firstOrNull()?.id ?: homeUpdates?.id ?: cards.first().id }
        if(sourceButtons.isNotEmpty()) {
            val selected=sourceButtons[if(isAccountHistory() || isAccountFavorites()) 1 else 0]
            enterContent(selected)
            sourceButtons.forEach { it.nextFocusDownId=cards.first().id }
            favoriteCheck?.nextFocusDownId=selected.id;historyManage?.nextFocusDownId=selected.id
        }
        searchInput?.nextFocusDownId=cards.first().id
        searchButton?.nextFocusDownId=cards[minOf(4,cards.lastIndex)].id
        searchActions.forEach { it.nextFocusDownId=cards[minOf(4,cards.lastIndex)].id }
        // Browsing a row down folds away the title and action rows above the list; the home and settings pages keep theirs.
        val foldRows=if(tab>2 || collection!=null) browseHeaderRows else emptyList()
        if(foldRows.isNotEmpty() && cards.isNotEmpty()) {
            val firstRow=cards.take(count)
            val restoredUp=firstRow.map { it.nextFocusUpId }
            val restoredRight=nav.map { it.nextFocusRightId }
            var rowHeight=0
            var folded=false
            fun fold(value: Boolean) {
                if(value==folded) return
                folded=value
                foldRows.forEach { it.visibility=if(value) View.GONE else View.VISIBLE }
                firstRow.forEachIndexed { index,card -> card.nextFocusUpId=if(value) nav[tab].id else restoredUp[index] }
                nav.forEachIndexed { index,item -> item.nextFocusRightId=if(value) cards.first().id else restoredRight[index] }
            }
            scroll.setOnScrollChangeListener { _,_,scrollY,_,_ ->
                if(rowHeight==0) rowHeight=list.getChildAt(0)?.height ?: 0
                if(rowHeight>0) fold(scrollY>=rowHeight)
            }
        }
        if(focusType) typeButtons[library.contentType]?.requestFocus() else if(focusNav) nav[tab].requestFocus()
        else if(resumeCards.isNotEmpty() && (catalogFocus.isEmpty() || catalogFocus.startsWith("resume:"))) (resumeCards.firstOrNull { it.tag==catalogFocus } ?: resumeCards.first()).requestFocus()
        else cards[displayed.indexOfFirst { it.id==catalogFocus }.coerceAtLeast(0)].requestFocus()
        val savedScroll=scrollPositions[catalogPageKey]
        scroll.post {
            if(catalogScroll!==scroll) return@post
            scroll.post settle@{
                if(catalogScroll!==scroll) return@settle
                savedScroll?.let { scroll.scrollTo(0,it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y=when {
                        line.top<scroll.scrollY -> line.top
                        line.bottom>scroll.scrollY+scroll.height -> if(line.height>=scroll.height) line.top else line.bottom-scroll.height
                        else -> scroll.scrollY
                    }
                    scroll.scrollTo(0,y.coerceAtLeast(0))
                }
                restoringScroll=false
            }
        }
    }
    private fun renderContinuousDiscovery(body: LinearLayout,focusNav: Boolean,focusType: Boolean) {
        val requestQuery=query
        continuousKey=requestQuery
        val upper=searchInput ?: nav[tab]
        lateinit var browser: ContinuousCatalogView
        browser=ContinuousCatalogView(this,GridMetrics.columns(resources.displayMetrics,SideRail.contentWidthPx(resources.displayMetrics)),upper,{ item,recycled ->
            val card=recycled as? CatalogPosterCard ?: CatalogPosterCard(this)
            card.show(item);loadCover(card.image,item.cover);card
        },{ item -> catalogFocus=item.id },
        { item -> catalogFocus=item.id;openDetail(item,false) },
        { item,anchor -> catalogFocus=item.id;quickActions(item,anchor) },{
            val nextPage=page+1
            if(nextPage>100) { hasMore=false;browser.append(emptyList(),false) }
            else work({ repository.search(requestQuery,nextPage,ContentType.SHORT) },{ result ->
                if(continuousCatalog===browser) {
                    val seen=catalog.mapTo(HashSet()) { it.id }
                    catalog=catalog+result.items.filter { seen.add(it.id) }
                    page=nextPage;hasMore=result.hasMore && page<100
                    browser.append(result.items,hasMore)
                }
            },{ problem ->
                if(continuousCatalog===browser) {
                    browser.fail(problem)
                    if(problem is SearchSessionExpiredException) tvTools.confirm("搜索结果已过期","当前列表已保留，是否重新搜索？",browser.next) { runSearch(requestQuery) }
                }
            })
        })
        continuousCatalog=browser
        body.addView(browser,lp(-1,0).apply { weight=1f })
        val position=catalogFocus.takeIf { it.isNotBlank() }?.let { id -> continuousPositions[continuousKey]?.takeIf { it.id==id } ?: ContinuousCatalogView.Position(id,0) }
        browser.show(catalog,hasMore && page<100,position)
        enterContent(searchInput ?: upper)
        searchInput?.nextFocusDownId=browser.grid.id
        searchButton?.nextFocusDownId=browser.grid.id
        searchActions.forEach { it.nextFocusDownId=browser.grid.id }
        searchSuggestions?.updateNavigation()
        if(focusNav) nav[tab].requestFocus()
        else if(focusType) upper.requestFocus()
        else browser.enter()
    }
    private fun reservationNotice(series: Series,anchor: View): Boolean {
        if(tab!=5) return false
        val row=cloudAccount.reservationState(reservationOnline).rows.firstOrNull { it.series.id==series.id } ?: return true
        if(row.online) return false
        tvTools.info(series.title,reservationDescription(row)+"\n上线后可在「已上线」中打开观看。",anchor)
        return true
    }
    private fun reservationDescription(row: CloudReservation): String {
        if(row.online) return "已上线 · 可观看"
        if(row.publishText.isNotBlank()) return "待上线 · ${row.publishText}"
        return if(row.publishAt>0) "待上线 · 预计 "+java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",java.util.Locale.CHINA).format(java.util.Date(row.publishAt))
            else "待上线 · 上线时间暂未公布"
    }
    private fun selectionStatus(series: Series): String {
        if(tab==5) return cloudAccount.reservationState(reservationOnline).rows.firstOrNull { it.series.id==series.id }?.let(::reservationDescription).orEmpty()
        if(isAccountHistory()) return cloudAccount.progress(series.id)?.let { "账号进度 · 第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }.orEmpty()
        val progress=library.progress(series.id)
        val finished=library.watchedEpisodes(series.id).size
        return listOf(if(library.favorite(series.id)) "已在本机收藏" else "",if(library.queued(series.id)) "稍后看" else "",
            if(library.watched(series.id)) "整剧已看完" else if(finished>0) "已看完 $finished 集" else "",
            progress?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
    }
    private fun renderHome(body: LinearLayout,focusNav: Boolean,focusType: Boolean,loading: Boolean) {
        homeUpdateCount=library.updatedFavorites()
        val preview=SeriesPreview(this); selectionPreview=preview; body.addView(preview)
        val top=typeButtons.getValue(library.contentType)
        val home=HomeScreen(this,top,{ view,url,done -> loadCover(view,url,done) },{ item,label -> preview.show(item,if(label.startsWith("第 ")) selectionStatus(item) else listOf(label,selectionStatus(item)).filter { it.isNotBlank() }.joinToString(" · ")) },
            { item,resume -> openDetail(item,resume) },::quickActions,{ catalogFocus=it })
        homeScreen=home; body.addView(home,lp(-1,0).apply { weight=1f })
        val hot=catalog.filterNot { it.id in library.hidden() }
        home.render(homeShelves(),catalogFocus,!focusNav && !focusType,
            if(hasMore) { { page=2; catalogFocus=""; showCatalog(true) } } else null,homePosition)
        home.refresh.text=if(loading) if(homeFromCache) "已显示上次内容 · 正在更新热门…" else "正在更新热门…" else "刷新热门"
        home.refresh.setOnClickListener { showCatalog(true) }
        typeButtons.values.forEach { it.nextFocusDownId=home.firstId() }
        if(focusNav) nav[0].requestFocus() else if(focusType) typeButtons.getValue(library.contentType).requestFocus()
        if(hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged=true
            body.post { DiagLog.info("Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}") }
        }
        if(launchStarted>0) {
            val started=launchStarted; launchStarted=0
            body.post { DiagLog.info("Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}") }
        }
    }
    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent=library.history().filterNot { library.watched(it.series.id) }
        val updates=library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        val later=library.later(); val hidden=library.hidden(); val hot=catalog.filterNot { it.id in hidden }
        return listOf(
            HomeScreen.Shelf("resume","接着看",recent.take(8).map { p -> HomeScreen.Entry(p.series,
                "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",true,
                if(p.duration>0) (p.position*100/p.duration).toInt().coerceIn(0,100) else null) },
                if(recent.size>8) { { showCollection("resume") } } else null),
            HomeScreen.Shelf("updates","收藏有更新",updates.take(8).map { HomeScreen.Entry(it,library.favoriteLabel(it.id),true) },
                if(updates.size>8) { { showCollection("updates") } } else null),
            HomeScreen.Shelf("later","稍后看",later.take(10).map { HomeScreen.Entry(it,"稍后看 · 长按管理") },
                if(later.size>10) { { showCollection("later") } } else null),
            HomeScreen.Shelf("hot","热门发现 · ${library.contentType.label}",hot.take(10).map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) },
                if(hot.size>10) { { showCollection("hot") } } else null))
    }
    private fun refreshLibraryCards(changedId: String,removed: Boolean=false) {
        if(screen!="catalog") return
        val home=homeScreen
        if(home!=null) { home.updateShelves(homeShelves(),requestFocus=true); home.refreshSelection(); return }
        if(removed && (localCatalog() || tab==0)) {
            val oldIds=catalogCards.keys.toList(); val index=oldIds.indexOf(changedId).coerceAtLeast(0)
            if(localCatalog()) {
                catalog=localItems(); page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=page*pageSize<catalog.size
            }
            val remaining=if(localCatalog()) catalog.drop((page-1)*pageSize).take(pageSize) else catalog.filterNot { it.id in library.hidden() }
            catalogFocus=remaining.getOrNull(index.coerceAtMost((remaining.size-1).coerceAtLeast(0)))?.id.orEmpty()
            val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
            artwork.cancelPage(); favoriteBadges.clear()
            catalogBody?.let { body -> body.removeAllViews(); catalogGrid(body,false) }
        } else {
            catalog.firstOrNull { it.id==changedId }?.let { selectionPreview?.show(it,selectionStatus(it)) }
            library.favorites().firstOrNull { it.id==changedId }?.let { favoriteBadges[changedId]?.text=collectionEpisodeLabel(it) }
        }
    }
    private fun quickActions(series: Series,anchor: View) {
        if(reservationNotice(series,anchor)) return
        val actions=mutableListOf<Pair<String,()->Unit>>()
        actions+=(if(library.progress(series.id)!=null || isAccountHistory() && cloudAccount.progress(series.id)!=null) "继续观看" else "直接播放") to {
            openDetail(series,true,cloudProgress=if(isAccountHistory()) cloudAccount.progress(series.id) else null)
        }
        actions+="查看剧集详情" to { openDetail(series) }
        actions+=cloudAccount.favoriteActionLabel(series.id) to { accountFavoriteAction(series,anchor) }
        actions+=(if(library.favorite(series.id)) "取消本机收藏" else "加入本机收藏") to {
            val added=library.toggle(series)
            Toast.makeText(this,if(added) "已加入本机收藏" else "已取消本机收藏",Toast.LENGTH_SHORT).show()
            refreshLibraryCards(series.id,!added && (isLocalFavorites() || collection=="updates"))
            if(added) favoriteMonitor.check()
        }
        if(isLocalHistory()) actions+="管理观看记录" to { manageHistory(series,anchor) }
        if(isLocalDownloads()) {
            val cached=episodeCache.records().filter { it.seriesId==series.id }
            // 正在缓存的剧也能当场停掉：这一页既然写得出「还有几集」，就该给一个停止的入口。
            val queued=cacheQueue?.activeTasks()?.filter { it.series.id==series.id }.orEmpty()
            if(queued.isNotEmpty()) actions+="停止缓存这部剧 · 还有 ${queued.size} 集" to {
                queued.forEach { cacheQueue?.cancel(it.episodeId) }
                Toast.makeText(this,"已停止缓存《${series.title}》",Toast.LENGTH_SHORT).show()
            }
            if(cached.isNotEmpty()) actions+="删除本机缓存 · ${cached.size} 集" to {
                tvTools.confirm("删除缓存","删除《${series.title}》存在这台电视上的 ${cached.size} 集缓存？观看进度与收藏都不受影响。",anchor) {
                    cached.forEach { caches().remove(it.episodeId) }
                    Toast.makeText(this,"已删除 ${cached.size} 集缓存",Toast.LENGTH_SHORT).show()
                    catalog=emptyList();showCatalog()
                }
            }
        }
        tvTools.choose(series.title,actions.map { it.first },anchor,{ actions[it].second() },compact=true)
    }
    private fun accountFavoriteAction(series: Series,anchor: View?) {
        if(!cloudAccount.signedIn) { cloudAccount.show();return }
        if(cloudAccount.favoriteState().loading) { Toast.makeText(this,"账户收藏正在处理，请稍候",Toast.LENGTH_SHORT).show();return }
        if(cloudAccount.favoriteNeedsRefresh(series.id)) { cloudAccount.refreshFavorites();return }
        val add=!cloudAccount.accountFavorite(series.id)
        val scope=cloudAccount.historyScope
        tvTools.confirm(if(add) "加入账户收藏" else "取消账户收藏",
            "${if(add) "将《${series.title}》加入" else "将《${series.title}》从"}${cloudAccount.accountLabel}的红果收藏${if(add) "，手机端也会同步显示" else "中移除"}。本机收藏保持独立。",anchor) {
            if(scope!=cloudAccount.historyScope || !cloudAccount.signedIn) return@confirm
            cloudAccount.changeFavorite(series,add) { message -> tvTools.info("账户收藏",message,anchor) }
        }
    }
    private fun refreshFavoriteLabels() {
        if(screen!="catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id,label) -> val value=library.favorites().firstOrNull { it.id==id }?.let(::collectionEpisodeLabel) ?: library.favoriteLabel(id); if(label.text.toString()!=value) label.text=value }
        favoriteStatus?.text=favoriteMonitor.status
        favoriteCheck?.text=if(favoriteMonitor.running) "正在检查…" else "检查更新"
        homeUpdates?.text="收藏更新 ${library.updatedFavorites()} 部"
        val home=homeScreen
        if(screen=="catalog" && tab==0 && page==1 && collection==null && home!=null && library.updatedFavorites()!=homeUpdateCount) {
            // A stable resume key can be restored without moving the user's selection.
            if(!tvTools.showing && !updater.showing && currentFocus?.tag?.toString()?.startsWith("resume:")==true) {
                homeUpdateCount=library.updatedFavorites(); home.updateShelves(homeShelves())
            } else {
                home.refresh.text="收藏更新 ${library.updatedFavorites()} 部 · 按确认查看"
                home.refresh.setOnClickListener { showCatalog() }
            }
        }
    }
    private fun settings(parent: LinearLayout) {
        parent.addView(text("按你的习惯播放",25f).apply { typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL); setPadding(0,dp(15),0,dp(7)) })
        parent.addView(text("偏好自动保存，下一部剧继续使用。",13f,muted).apply { setPadding(0,0,0,dp(18)) })
        val groups=row().apply { gravity=Gravity.TOP }
        val playback=column(); val device=column()
        listOf(playback,device).forEachIndexed { i,group ->
            group.setPadding(dp(16),dp(16),dp(16),dp(16)); group.background=rounded(surface,TvStyle.edge)
            groups.addView(group,lp(0,-2).apply { weight=1f; if(i==0) rightMargin=dp(16) })
        }
        parent.addView(groups)
        fun heading(group: LinearLayout,title: String,subtitle: String) {
            group.addView(text(title,18f).apply { setTypeface(null,Typeface.BOLD) })
            group.addView(text(subtitle,12f,muted).apply { setPadding(0,dp(5),0,dp(15)) })
        }
        fun setting(group: LinearLayout,label: String,action: ()->Unit): TextView {
            val view=button(label,onClick=action).apply {
                gravity=Gravity.CENTER_VERTICAL; setPadding(dp(13),dp(11),dp(13),dp(11))
                // 行和首页卡片是同一档玻璃：以前这里是实色 #070B12，比身后的墙还暗，整页像贴了一块黑纸，
                // 洗底被挡得一点不剩。玻璃 + 1px 亮边才和分组卡片、其它页面的控件是同一个东西。
                background=TvStyle.card(this@MainActivity,false)
                setOnFocusChangeListener { _,focused -> background=TvStyle.card(this@MainActivity,focused) }
            }
            group.addView(view,lp(-1,-2).apply { bottomMargin=dp(8) })
            return view
        }
        heading(playback,"播放偏好","所有剧集共用，播放中也可调整")
        lateinit var qualityButton: TextView
        qualityButton=setting(playback,"默认清晰度  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton,false) }
        lateinit var defaultSpeed: TextView
        defaultSpeed=setting(playback,"默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(defaultSpeed,false) }
        lateinit var frame: TextView
        frame=setting(playback,"画面模式  ·  ${library.frameMode.labelWithZoom(library.frameZoom)}") { showFramePicker(frame,false) }
        lateinit var autoNextButton: TextView
        autoNextButton=setting(playback,"自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}") {
            library.autoNext=!library.autoNext
            autoNextButton.text="自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}"
        }
        heading(device,"应用与更新","检查新版、查看开源信息")
        lateinit var updates: TextView
        updates=setting(device,"版本与更新  ·  ${BuildConfig.VERSION_NAME}") { updater.show(updates) }
        val license=setting(device,"开源许可") {
            val licenseDialog=AlertDialog.Builder(this).setTitle("开源许可").setMessage("本原生版以 GPL-3.0 发布。\n内容协议与加密处理移植自 drpys（22261ad）。\nAndroidX Media3 / OkHttp：Apache-2.0\nKotlin：Apache-2.0\nBouncy Castle：MIT\n完整源码和许可证见 GitHub：tsukiyo-zero/hongguoTV。").setPositiveButton("关闭",null).create()
            licenseDialog.show(); TvStyle.fitDialog(licenseDialog)
        }
        heading(playback,"红果账户","账户收藏、历史与预约随账号同步")
        val account=setting(playback,"登录与账户管理") { cloudAccount.show() }
        heading(device,"诊断","播放失败时记下的过程，一键复制给别人")
        val diagnostics=setting(device,"诊断日志  ·  ${DiagLog.count()} 条") { showDiagnostics() }
        val left=listOf(qualityButton,defaultSpeed,frame,autoNextButton,account); val right=listOf(updates,license,diagnostics)
        listOf(left,right).forEach { items -> items.forEachIndexed { index,view ->
            view.nextFocusUpId=items.getOrNull(index-1)?.id ?: nav[tab].id
            view.nextFocusDownId=items.getOrNull(index+1)?.id ?: view.id
        } }
        left.forEachIndexed { i,v -> v.nextFocusLeftId=v.id; v.nextFocusRightId=right[minOf(i,right.lastIndex)].id }
        right.forEachIndexed { i,v -> v.nextFocusLeftId=left[minOf(i,left.lastIndex)].id; v.nextFocusRightId=v.id }
        enterContent(qualityButton)
        parent.addView(text("红果 TV  /  ${BuildConfig.VERSION_NAME}    ·    本机记录独立保存，账户内容随登录账号切换",12f,muted).apply { setPadding(dp(2),dp(18),0,dp(10)) })
        nav[tab].requestFocus()
    }
    /**
     * 播放过程的诊断日志：先整份复制到剪贴板，再把最近的部分显示出来。
     *
     * 界面上出现「解不了」「取不到地址」「需要登录」这类提示时，光看那一句分不出败在哪一步。
     * 这里记的是从取址、选档到落败的完整过程，复制一份就能拿去问。内容只含设备与流程事实，
     * 不含 Cookie、令牌、账号，所以贴出去没有隐私问题。
     */
    private fun showDiagnostics() {
        val text=DiagLog.dump()
        if(text.isNotEmpty()) getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("红果 TV 诊断日志",text))
        android.widget.Toast.makeText(this,
            if(text.isEmpty()) "还没有记录，播放一集后再回来" else "已复制 ${DiagLog.count()} 行到剪贴板",
            android.widget.Toast.LENGTH_LONG).show()
        val preview=text.lines().takeLast(120).joinToString("\n")
        val dialog=AlertDialog.Builder(this)
            .setTitle("诊断日志")
            .setMessage(if(preview.isEmpty()) "这里记录取址、选档与播放失败的过程。播放一集后再回来看。" else preview)
            .setNeutralButton("清空",{ _,_ -> DiagLog.clear() })
            .setNegativeButton("关闭",null)
            .create()
        dialog.show(); TvStyle.fitDialog(dialog)
    }
    private fun saveDiscoveryDraft() { (searchInput as? EditText)?.let { searchDraft=it.text.toString() } }
    private fun returnToDiscovery() {
        query="";searchDraft="";page=1;catalog=emptyList();hasMore=false;catalogFocus=""
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchInput?.windowToken,0)
        showCatalog(load=false)
    }
    private fun runSearch(value: String) {
        val clean=value.trim().take(80); if(clean.isEmpty()) { returnToDiscovery();return }
        (searchInput as? EditText)?.let { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken,0) }
        library.rememberSearch(clean,ContentType.SHORT);searchDraft=clean;query=clean;tab=1;page=1;catalogFocus="";showCatalog(true)
    }
    private fun showSearchHistory(anchor: View) {
        val history=library.searches().distinctBy { it.query }
        if(history.isEmpty()) { tvTools.info("搜索历史","搜索过的剧名会保存在这里，最多保留 20 条。",anchor); return }
        tvTools.choose("搜索历史",history.map { it.query },anchor,{ index -> runSearch(history[index].query) },"清空历史") {
            tvTools.confirm("清空搜索历史","清除本机保存的搜索词？",anchor) { library.clearSearches() }
        }
    }
    private fun manageHistory(series: Series,anchor: View?) {
        tvTools.choose(series.title,listOf("继续观看",if(library.watched(series.id)) "恢复未看状态" else "标记整剧已看","删除这条记录"),anchor,{ index ->
            when(index) {
                0 -> openDetail(series,true)
                1 -> { library.setWatched(series.id,!library.watched(series.id)); catalogFocus=series.id; showCatalog() }
                2 -> tvTools.confirm("删除本机观看记录","删除《${series.title}》的本机观看进度？收藏会保留。",anchor) { library.removeHistory(series.id); showCatalog() }
            }
        })
    }
    /** 全屏过渡用的封面尺寸。预热与真正用它必须同一个尺寸，否则提前取到的那张图对不上号。 */
    private fun transitionCoverSize(): IntArray {
        val metrics=resources.displayMetrics
        return intArrayOf(metrics.widthPixels,metrics.heightPixels)
    }
    /**
     * 自动进入全屏前三秒的封面预热：取到的位图留在 ArtworkLoader 的内存缓存里，
     * 那一刻到了遮罩上直接就是现成的画面，不会先空出一段黑。
     */
    private fun warmTransitionCover(series: Series) {
        val size=transitionCoverSize()
        artwork.requestBitmap(series.cover,size[0],size[1]) { }
    }
    /**
     * 首页停留够久自动进入全屏：从试播停下的位置接着播，并做「封面从卡片位置展开」的过渡。
     * 过渡层必须在 openDetail 之后加——openDetail 会重建整个界面，先加会被一起清掉。
     *
     * 封面走 ArtworkLoader.requestBitmap，不走 loadCover：loadCover 绑在当前这一页上，
     * 建播放器那一步的换页会把它清掉，剩下的整段就只剩一层黑（这就是之前进入全屏先黑一下的原因）。
     */
    private fun autoEnterFullscreen(series: Series,position: Long) {
        val from=homeFeed?.stageBounds()
        val size=transitionCoverSize()
        // 用户正在看的就是屏幕上这一部、这一集：接着试播停下的那一秒播，不去读本机的观看进度。
        openDetail(series,autoplay=true,fromTrial=position)
        if(from!=null) playbackTransition.start(from,size[0],size[1],series.cover,"正在继续播放这一集…") { width,height,deliver -> artwork.requestBitmap(series.cover,width,height,deliver) }
    }
    private fun openDetail(series: Series,resume: Boolean=false,autoplay: Boolean=true,cloudProgress: CloudProgress?=null,fromRelated: Boolean=false,forceRemote: Boolean=false,fromTrial: Long?=null) {
        if(!fromRelated) detailTrail.clear()
        relatedSection=null; nextWorkOffer=null
        val accountScope=cloudAccount.historyScope
        pendingDetail=series; detailAutoplay=autoplay
        // 自动进入全屏的也是「直接从预览里进来」：按返回回到首页，不落中间的详情页。
        invalidatePage(); releaseCatalogViews(); screen="detail"; directPlayback=resume || fromTrial!=null; detail=null; synopsisExpanded=false
        // 本机下载里点开的剧本来就是「这台设备上已经有的内容」：直接由缓存拼出列表，不联网也能进、能播。
        if(!forceRemote && isLocalDownloads()) {
            offlineDetail(series)?.let { cached -> showOfflineDetail(series,cached,resume); return }
        }
        val body=base(series.title); message(body,"正在加载剧集…")
        work({ repository.detail(series.id) }, { result ->
            detail=result; library.observeFavorite(series.id,result.episodes.size,System.currentTimeMillis(),acknowledge=true)
            if(cloudProgress!=null && (accountScope!=cloudAccount.historyScope || !cloudAccount.signedIn)) { showCatalog(); return@work }
            val remote=if(resume) cloudProgress else null
            // 从预览自动进来的这一部，起播位置由调用方给：不读本机或云端进度，也不跳到「上次看到」的那一集。
            val progress=if(fromTrial!=null) null else remote?.let { WatchProgress(it.series,it.episodeId,it.episodeIndex,it.position,it.duration,false,it.updatedAt) } ?: library.progress(series.id)
            val target=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
            episodeIndex=target.index; group=episodeIndex/20
            when {
                fromTrial!=null -> playEpisode(target.index,fromTrial,autoplay=detailAutoplay)
                resume -> playEpisode(target.index,target.position,autoplay=detailAutoplay)
                else -> showDetail(false)
            }
        }, { problem ->
            // 断网时不该只留一句「无法连接内容网站」：这部剧有缓存就把缓存列出来，能播就先播。
            val cached=offlineDetail(series)
            if(cached==null) {
                // 连详情都取不到，画面就更不会来了：把过渡层撤掉，别让错误提示盖在一层黑底下。
                playbackTransition.cancel()
                error(body,problem) {
                    if(cloudProgress!=null && accountScope!=cloudAccount.historyScope) showCatalog()
                    else openDetail(series,resume,detailAutoplay,cloudProgress,fromRelated)
                }
            } else {
                if(forceRemote) Toast.makeText(this,"网络不可用，仍然只显示已经缓存的 ${cached.episodes.size} 集",Toast.LENGTH_SHORT).show()
                showOfflineDetail(series,cached,resume)
            }
        } )
    }
    /** 打开离线详情：剧集列表来自本地缓存，集号按缓存时的记录。 */
    private fun showOfflineDetail(series: Series,data: Detail,resume: Boolean) {
        detail=data
        val progress=library.progress(series.id)
        val target=ResumePlayback.target(data.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
        episodeIndex=target.index; group=episodeIndex/20
        if(resume) playEpisode(target.index,target.position,autoplay=detailAutoplay) else showDetail(false)
    }
    /**
     * 断网时用本地缓存拼出一个详情：只包含这台设备上已经缓存下来的集。
     *
     * 拼法在 [offlineDetailOf] 里（那里有测试）；这里只负责把缓存记录交给它。
     */
    private fun offlineDetail(series: Series): Detail? = offlineDetailOf(series,episodeCache.records())
    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage(); releaseCatalogViews(); screen="detail"; val data=detail ?: return showCatalog()
        val body=base("剧集详情")
        val scroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false }; val content=column(); scroll.addView(content); body.addView(scroll,lp(-1,0).apply { weight=1f })
        val hero=row(); hero.gravity=Gravity.TOP; hero.setPadding(0,dp(12),0,dp(12))
        val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER }; hero.addView(image,lp((dp(174)*TvStyle.POSTER_ASPECT).toInt(),dp(174)).apply { rightMargin=dp(24) }); loadCover(image,data.series.cover)
        val info=column(); hero.addView(info,lp(0,-2).apply { weight=1f })
        info.addView(text(data.series.title,26f).apply { setTypeface(null,Typeface.BOLD); maxLines=2; ellipsize=TextUtils.TruncateAt.END })
        info.addView(text("${data.episodes.size} 集  ·  ${data.series.tags}",13f,muted).apply { maxLines=1; setPadding(0,dp(8),0,dp(8)) })
        val description=data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis=text(description,15f,muted).apply { maxLines=if(synopsisExpanded) 20 else 2; ellipsize=TextUtils.TruncateAt.END }
        info.addView(synopsis)
        val actions=row(); actions.setPadding(0,dp(12),0,0); info.addView(actions)
        val progress=library.progress(data.series.id)
        val resumeIndex=progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n>=0 } } ?: 0
        val watched=library.watched(data.series.id)
        val continueTarget=ResumePlayback.target(data.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
        val play=addButton(actions,if(watched) "重新观看" else if(progress!=null) "继续第 ${episodeNumber(data,continueTarget.index)} 集" else "开始观看") {
            playEpisode(if(watched) 0 else continueTarget.index,if(watched) 0 else continueTarget.position)
        }
        lateinit var detailComments: TextView
        detailComments=addButton(actions,"评论 · 第 ${episodeNumber(data,episodeIndex)} 集") { social.showComments(detailComments) }
        val secondary=row().apply { setPadding(0,dp(8),0,0) };info.addView(secondary)
        accountFavoriteButton=addButton(secondary,cloudAccount.favoriteActionLabel(data.series.id)) {
            accountFavoriteAction(data.series,accountFavoriteButton)
        }
        lateinit var favorite: TextView
        favorite=addButton(secondary,if(library.favorite(data.series.id)) "已在本机收藏" else "加入本机收藏") {
            favoriteMonitor.stop()
            val saved=library.toggle(data.series)
            if(saved) library.observeFavorite(data.series.id,data.episodes.size,System.currentTimeMillis(),acknowledge=true)
            favorite.text=if(saved) "已在本机收藏" else "加入本机收藏"
        }
        lateinit var synopsisButton: TextView
        synopsisButton=addButton(secondary,if(synopsisExpanded) "收起简介" else "完整简介") {
            val previousScroll=scroll.scrollY
            synopsisExpanded=!synopsisExpanded
            synopsis.maxLines=if(synopsisExpanded) 20 else 2
            synopsisButton.text=if(synopsisExpanded) "收起简介" else "完整简介"
            scroll.post { scroll.scrollTo(0,previousScroll) }
        }
        lateinit var cacheButton: TextView
        cacheButton=addButton(secondary,detailCacheLabel()) {
            if(caches().pendingCount()>0) caches().cancelAll() else caches().enqueue(data.series,episodePairs(data),library.maxQuality)
            refreshCacheUi()
        }
        detailCacheButton=cacheButton
        content.addView(hero)
        // 离线详情只列已缓存的集：说清列表为什么这么短，并给一个联网后拉全部剧集的入口。
        val offline=data.episodeNumbers!=null
        if(offline) {
            val notice=row().apply { setPadding(0,0,0,dp(10)) }
            notice.addView(text("离线 · 只列出这台设备上已经缓存的 ${data.episodes.size} 集，可在缓存管理里删除",13f,muted).apply { maxLines=2 },lp(0,-2).apply { weight=1f; rightMargin=dp(12) })
            addButton(notice,"加载全部剧集") { openDetail(data.series,forceRemote=true) }
            content.addView(notice)
        }
        // 格子上写「失败」的地方，就该在同一屏说明为什么失败。这一行原来只在选集侧栏里有，
        // 于是详情页看到一排失败标记却没有任何解释，只能猜是不是整个功能坏了。
        val cacheSummaryLine=text("",13f,muted).apply { maxLines=2; visibility=View.GONE }
        detailCacheSummary=cacheSummaryLine
        content.addView(cacheSummaryLine,lp(-1,-2).apply { setMargins(0,dp(6),0,dp(2)) })
        refreshCacheUi()
        val groupRow=row(); groupRow.setPadding(0,dp(3),0,dp(5))
        val maxGroup=data.episodes.lastIndex/20; group=group.coerceIn(0,maxGroup)
        val previous=addButton(groupRow,"‹ 上一组") { if(group>0) { group--; showDetail(true) } }.apply { isEnabled=group>0; isFocusable=group>0; alpha=if(group>0) 1f else .4f }
        groupRow.addView(text(if(offline) "已缓存 ${data.episodes.size} 集" else "第 ${group*20+1}—${minOf((group+1)*20,data.episodes.size)} 集",16f).apply { gravity=Gravity.CENTER },lp(dp(190),dp(42)))
        addButton(groupRow,"下一组 ›") { if(group<maxGroup) { group++; showDetail(true) } }.apply { isEnabled=group<maxGroup; isFocusable=group<maxGroup; alpha=if(group<maxGroup) 1f else .4f }
        lateinit var jump: TextView
        jump=addButton(groupRow,"跳转集数") { tvTools.episodePicker(data.episodes.size,episodeIndex,jump) { target -> episodeIndex=target; group=target/20; showDetail(true) } }
        content.addView(groupRow)
        content.addView(text("橙色为当前集 · 上次为本机续播位置 · 方向键选择，确定播放",12f,muted).apply { setPadding(0,0,0,dp(6)) })
        val episodes=mutableListOf<View>()
        (group*20 until minOf((group+1)*20,data.episodes.size)).toList().chunked(10).forEach { numbers ->
            val line=row()
            numbers.forEach { index ->
                val episodeId=data.episodes[index]
                val finished=library.episodeWatched(data.series.id,episodeId)
                val item=button(episodeLabel(data,index)+episodeMark(data,index,episodeIndex,resumeIndex,progress)+(cacheMark(episodeId)?.let { "\n$it" }.orEmpty()),index==episodeIndex,finished) { playEpisode(index,if(progress?.episodeId==episodeId && !progress.completed) progress.position else 0) }
                item.textSize=12f;item.setPadding(dp(2),dp(3),dp(2),dp(3));item.contentDescription="第 ${episodeNumber(data,index)} 集"+(if(finished) "，已看完" else "")
                line.addView(item,lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }); episodes+=item }
            repeat(10-numbers.size) { line.addView(Space(this),lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }) }
            content.addView(line,lp(-1,dp(49)))
        }
        episodes.forEachIndexed { i,v -> v.nextFocusLeftId=if(i%10==0) v.id else episodes[i-1].id; v.nextFocusRightId=if(i%10==9 || i==episodes.lastIndex) v.id else episodes[i+1].id; if(i>=10) v.nextFocusUpId=episodes[i-10].id; v.nextFocusDownId=if(i+10<episodes.size) episodes[i+10].id else v.id }
        val primary=listOf(play,detailComments)
        play.setTextColor(accent)
        val secondaryActions=listOf(accountFavoriteButton!!,favorite,synopsisButton,cacheButton)
        secondaryActions.forEach { it.textSize=13f;it.setTextColor(muted) }
        primary.forEachIndexed { i,v -> v.nextFocusLeftId=primary.getOrNull(i-1)?.id ?: v.id;v.nextFocusRightId=primary.getOrNull(i+1)?.id ?: v.id;v.nextFocusDownId=secondaryActions[minOf(i,secondaryActions.lastIndex)].id }
        secondaryActions.forEachIndexed { i,v -> v.nextFocusUpId=primary[minOf(i,primary.lastIndex)].id;v.nextFocusLeftId=secondaryActions.getOrNull(i-1)?.id ?: v.id;v.nextFocusRightId=secondaryActions.getOrNull(i+1)?.id ?: v.id;v.nextFocusDownId=jump.id }
        episodes.take(10).forEach { it.nextFocusUpId=jump.id }
        lateinit var section: RelatedWorksView
        fun loadRelated(force: Boolean=false) {
            section.loading()
            work({ repository.related(data.series.id,force) },{ rows -> section.show(rows) },{ section.failed() })
        }
        section=RelatedWorksView(this,episodes,{ view,url -> loadCover(view,url) },cloudAccount::reservationLabel,{ related,anchor ->
            if(related.upcoming) {
                if(!cloudAccount.signedIn) cloudAccount.show()
                else tvTools.choose(related.series.title,listOf(cloudAccount.reservationLabel(related)),anchor,{ _ ->
                    val scope=cloudAccount.historyScope
                    cloudAccount.reserve(related) { message ->
                        if(screen=="detail" && detail?.series?.id==data.series.id && scope==cloudAccount.historyScope)
                            tvTools.info("预约状态",message,anchor)
                    }
                })
            } else {
                if(detailTrail.size>=10) detailTrail.removeFirst()
                detailTrail.addLast(DetailVisit(data,episodeIndex,group))
                openDetail(related.series,fromRelated=true)
            }
        },{ loadRelated(true) })
        relatedSection=section; content.addView(section)
        if(cloudAccount.signedIn && cloudAccount.reservationState(false).message=="尚未读取预约记录") cloudAccount.refreshReservations()
        loadRelated()
        if(cloudAccount.signedIn && !cloudAccount.favoriteState().loaded && !cloudAccount.favoriteState().loading) cloudAccount.refreshFavorites()
        if(focusEpisode) episodes.getOrNull((episodeIndex-group*20).coerceIn(0,episodes.lastIndex))?.requestFocus() else play.requestFocus()
    }
    private fun playEpisode(index: Int,position: Long=0,autoplay: Boolean=true,recovering: Boolean=false,autoDowngrade: Boolean=false) {
        updater.interrupt()
        social.reset()
        val data=detail ?: return
        var playbackStarted=android.os.SystemClock.elapsedRealtime()
        val reuse=screen=="player" && player!=null && playerView!=null && !recovering && !playError
        library.setWatched(data.series.id,false)
        val selectedIndex=index.coerceIn(0,data.episodes.lastIndex)
        if(position==0L && autoplay && !recovering && !playError && queuedEpisode==selectedIndex &&
            queuedNext!=null && player?.hasNextMediaItem()==true) {
            requestedAutoplay=true;pausedForLifecycle=false
            player?.seekToNextMediaItem();player?.play();return
        }
        val targetKey="${data.episodes[selectedIndex]}:${library.maxQuality}"
        // A warm-up for this very episode that is still running is worth waiting a moment for:
        // starting another one would pay for the same address lookup and index twice.
        val warmupInFlight=position==0L && !recovering && prefetchedFor==targetKey && prefetchJob?.isDone==false
        DiagLog.info("Episode transition target=${selectedIndex+1} warmupWaiting=$warmupInFlight warmupAttempts=$prefetchAttempts warmupRunning=${prefetchJob?.isDone==false}")
        saveProgress(); library.flush(); invalidatePage(); favoriteMonitor.stop(); releaseCatalogViews()
        if(reuse) {
            // Keeping the in-flight warm-up must still drop any other queued source: a leftover
            // source would auto-transition to the wrong episode when this one ends.
            cancelRecovery(); clearQueuedEpisode(); if(!warmupInFlight) cancelPrefetch(); tvTools.close()
            episodePanel?.dismiss(); episodePanel=null; speedDialog?.dismiss(); speedDialog=null
            playerListener?.let { player?.removeListener(it) }; playerListener=null
            player?.stop(); player?.clearMediaItems()
            video?.close(); video=null; closeTransport(playbackHttp); playbackHttp=null
            main.removeCallbacks(hideHud); main.removeCallbacks(seekRunnable); pendingSeek=null
        } else releasePlayer()
        artwork.cancelPage(clearMemory=true)
        playbackHttp=null; video=null
        var firstReady=true; var firstFrame=true
        // 重试那条路一定要重新取址（主仓库的 fresh 语义）：自动重试、自动降清、面板上的「立即重试」
        // 都该拿一份新签名，照缓存的地址再试一次只是把同一个失败重复一遍。
        val refetchAddress=recovering || autoDowngrade || playError
        if(!recovering) recovery.reset()
        autoRecovery=false; readySince=0; startPosition=position.coerceAtLeast(0); requestedAutoplay=autoplay
        if(autoplay) sleepStopped=false
        screen="player"; episodeIndex=selectedIndex; group=episodeIndex/20
        panel=false; playError=false; playbackReady=false; episodeDuration=0; quality=""; attemptedQuality=0
        touchLock=false; boostSpeed=false; lastRemoteOkAt=0L
        currentTrack=null; currentRendition=null; currentTiers=emptyList()
        if(!autoDowngrade) autoDowngrades=0; pausedForLifecycle=!autoplay
        player?.playWhenReady=requestedAutoplay
        prefetchAttempts=0; prefetchAttemptAt=0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(!reuse) {
            root.removeAllViews(); root.setBackgroundColor(Color.BLACK)
            val view=PlayerView(this).apply {
                useController=false; resizeMode=frameResizeMode(); isFocusable=false
                setKeepContentOnPlayerReset(true); setShutterBackgroundColor(Color.BLACK); setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
            }
            playerView=view; root.addView(view,FrameLayout.LayoutParams(-1,-1)); applyFrameScale()
            social.attach(root)
            hud=column().apply { setPadding(dp(widthDp()*.05f),dp(20),dp(widthDp()*.05f),(resources.displayMetrics.heightPixels*.05f).toInt()); background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(Color.TRANSPARENT,TvStyle.scrim)) }
            playbackTitle=text("",23f).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END; setTypeface(null,Typeface.BOLD) }; hud.addView(playbackTitle)
            playbackText=text("",15f,muted).apply { setPadding(0,dp(10),0,dp(9)) }; hud.addView(playbackText)
            progressBar=(if(touchInput) SeekBar(this).apply { max=1000; progressTintList=android.content.res.ColorStateList.valueOf(accent); progressBackgroundTintList=android.content.res.ColorStateList.valueOf(surface); splitTrack=false; isFocusable=false; isFocusableInTouchMode=false; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                // Dragging is the phone equivalent of the remote's left/right seek.
                setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar,value: Int,fromUser: Boolean) {
                        val duration=player?.duration ?: 0L
                        if(fromUser && !touchLock && playbackReady && duration>0) playbackText.text="跳转到 ${formatTime(value.toLong()*duration/1000)} · 松手生效"
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) { main.removeCallbacks(hideHud); setHudVisible(true) }
                    override fun onStopTrackingTouch(bar: SeekBar) {
                        if(touchLock) { updatePlaybackText(); return }
                        val duration=player?.duration ?: 0L; if(playbackReady && duration>0) seekTo(bar.progress.toLong()*duration/1000)
                    }
                })
            } else ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=1000; progressTintList=android.content.res.ColorStateList.valueOf(accent); progressBackgroundTintList=android.content.res.ColorStateList.valueOf(surface) }); hud.addView(progressBar,lp(-1,if(touchInput) dp(22) else dp(4)))
            if(!touchInput) hud.addView(text("确认两次 暂停/播放    左右 快退/快进    ↓ 选集    ↑ 更多    返回 收起 / 退出",13f,muted).apply { setPadding(0,dp(12),0,0) })
            controls=column().apply { setPadding(0,dp(12),0,0); visibility=View.GONE }; hud.addView(controls)
            if(touchInput) root.addView(PlaybackTouchLayer(this),FrameLayout.LayoutParams(-1,-1))
            val glyph=PauseGlyph(this).apply { visibility=View.GONE }; pauseGlyph=glyph; root.addView(glyph,FrameLayout.LayoutParams(dp(96),dp(96),Gravity.CENTER))
            root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(hud) },FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
            addPlaybackClock(root)
        }
        playbackTitle.text="${data.series.title}  ·  第 ${episodeNumber(data,episodeIndex)} 集"
        playbackText.text="正在获取播放地址…"; progressBar.progress=0; progressBar.visibility=View.VISIBLE; hidePlaybackOverlay(); pauseGlyph?.visibility=View.GONE
        controls.removeAllViews(); controls.visibility=View.GONE; transportPlay=null; sleepButton=null
        syncMediaSession()
        val requestedId=data.episodes[episodeIndex]; val maxQuality=library.maxQuality; val ticket=generation
        work({ val carried=claimWarmup(targetKey,warmupInFlight)
            carried.first?.let { OpenedStream(it,null,emptyList(),it.trackInfo(),carried.second) }
                ?: openCached(episodeCache,requestedId,maxQuality) { it!=null && CodecCapabilities.hasFailed(it) }
                ?: openStream(repository.http,repository,requestedId,maxQuality,CodecCapabilities::hasFailed,fresh=refetchAddress)
                ?: throw java.io.IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集") }, { opened ->
            val remote=opened.video; video=remote; val carriedOver=opened.http!=null
            if(carriedOver) playbackHttp=opened.http
            quality=playedQualityLabel(opened,maxQuality); attemptedQuality=opened.rendition?.quality ?: 0
            currentTrack=opened.track; currentRendition=opened.rendition; currentTiers=opened.tiers
            val p=player ?: run {
                // 起播门槛 500ms、卡住之后的恢复门槛 2000ms：前者与首页试播用的是同一个值（那条实测首帧两百毫秒级），
                // 后者保持不变——起播可以急着出画面，播放中途 rebuffer 不该跟着一起变松。
                val load=DefaultLoadControl.Builder().setBufferDurationsMs(15000,30000,500,2000).setTargetBufferBytes(12*1024*1024).build()
                val renderers=androidx.media3.exoplayer.DefaultRenderersFactory(this).setEnableDecoderFallback(true)
                ExoPlayer.Builder(this,renderers).setLoadControl(load).build().also {
                    player=it; playerView?.player=it
                    it.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
                    it.setHandleAudioBecomingNoisy(true)
                    it.addAnalyticsListener(playbackDriftListener(it))
                }
            }
            p.setPlaybackSpeed(library.playbackSpeed)
            val listener=object: Player.Listener {
                private fun active()=player===p && generation==ticket && p.currentMediaItem?.mediaId==data.episodes.getOrNull(episodeIndex)
                override fun onPlaybackStateChanged(state: Int) {
                    if(!active()) return
                    if(state==Player.STATE_READY) {
                        if(!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                            playerFailure(PlaybackException("资源没有可解码的视频轨道",null,PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                            return
                        }
                        playbackReady=true;episodeDuration=p.duration.coerceAtLeast(0)
                        if(firstReady) { firstReady=false; readySince=android.os.SystemClock.elapsedRealtime(); DiagLog.info("Playback ready episode=${episodeIndex+1} carried=$carriedOver reused=$reuse elapsedMs=${readySince-playbackStarted}") }
                        if(hud.visibility==View.VISIBLE) updatePlaybackText()
                    }
                    syncMediaSession()
                    if(state==Player.STATE_ENDED) {
                        saveProgress(true)
                        if(sleepTimer.episodeEnded()) stopForSleep()
                        else if(foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext && episodeIndex<data.episodes.lastIndex) playEpisode(episodeIndex+1)
                        else { requestedAutoplay=false; p.pause(); playbackText.text="本集已结束"; showPanel(); if(episodeIndex>=data.episodes.lastIndex) offerNextWork() }
                    }
                }
                override fun onRenderedFirstFrame() {
                    if(player!==p || generation!=ticket) return
                    val rendered=p.currentMediaItem?.mediaId?.let { data.episodes.indexOf(it) } ?: -1
                    if(rendered==episodeIndex) {
                        if(!firstFrame) return
                        firstFrame=false
                        // 画面真的出来了，才把「封面展开」的过渡交出去；在此之前播放器一直藏在封面后面。
                        playbackTransition.finish()
                        // 首帧真的画出来了，这一集用的编码就是这台设备解得开的。记下来——
                        // 之后遇到同样的编码，取址不再为它多花那一次兼容请求（实测一次一秒上下）。
                        CodecCapabilities.notePlayableCodec(currentRendition?.codec)
                        DiagLog.info("Playback first frame episode=${episodeIndex+1} carried=$carriedOver reused=$reuse elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}")
                    } else if(rendered>=0) {
                        // A queued episode renders its first frame before the queue switch is applied, so
                        // that frame belongs to the next episode and must not be timed against this one.
                        DiagLog.info("Next episode rendered its first frame before the queue switch episode=${rendered+1}")
                    }
                }
                override fun onIsPlayingChanged(playing: Boolean) { if(active()) { if(hud.visibility==View.VISIBLE) showHud(); updatePauseGlyph(); syncMediaSession() } }
                override fun onPlaybackParametersChanged(parameters: PlaybackParameters) { if(active()) syncMediaSession() }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,newPosition: Player.PositionInfo,reason: Int) {
                    if(player===p && generation==ticket &&
                        newPosition.mediaItem?.mediaId==queuedNext?.let { data.episodes.getOrNull(queuedEpisode) } &&
                        reason in listOf(Player.DISCONTINUITY_REASON_AUTO_TRANSITION,Player.DISCONTINUITY_REASON_SEEK)) {
                        if(advanceQueuedEpisode(oldPosition.positionMs,reason==Player.DISCONTINUITY_REASON_AUTO_TRANSITION)) {
                            playbackStarted=android.os.SystemClock.elapsedRealtime();firstReady=true;firstFrame=true
                        }
                    }
                    if(active()) syncMediaSession()
                }
                override fun onPlayerError(error: PlaybackException) { if(active()) playerFailure(error) }
            }
            playerListener=listener; p.addListener(listener)
            val source=episodeSource(remote,requestedId)
            p.setMediaSource(source); p.seekTo(position.coerceAtLeast(0)); p.prepare(); p.playWhenReady=foreground && requestedAutoplay && !pausedForLifecycle && episodePanel==null
        }, { problem -> playerFailure(problem) })
    }
    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if(http==null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute { http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
    }
    private fun cancelPrefetch() {
        clearQueuedEpisode()
        prefetchScope?.cancel(); prefetchScope=null
        preparedNext.clear(); prefetchJob?.cancel(true); prefetchJob=null
        closeTransport(prefetchHttp); prefetchHttp=null; prefetchedFor=""
    }
    /** Takes a finished warm-up for this episode, or waits briefly for one that is still running
     *  so a switch never pays for the same address lookup and index twice. Runs off the UI thread. */
    private fun claimWarmup(key: String,waiting: Boolean): Pair<RemoteVideo?,okhttp3.OkHttpClient?> {
        val warm=if(waiting) preparedNext.await(key,1_500) else preparedNext.take(key)
        if(warm==null) { if(waiting) cancelPrefetch(); return Pair(null,null) }
        if(waiting) DiagLog.info("Episode transition carried a warm-up that was still running")
        if(waiting) prefetchJob?.cancel(true)
        prefetchJob=null
        return Pair(warm,prefetchHttp.also { prefetchHttp=null })
    }
    private fun maybePrefetch() {
        val p=player ?: return; val data=detail ?: return
        if(!foreground || !p.isPlaying || !library.autoNext || playError || sleepStopped ||
            sleepTimer.episodesLeft==1 || queuedNext!=null || episodeIndex>=data.episodes.lastIndex) return
        val id=data.episodes[episodeIndex+1]; val quality=library.maxQuality; val key="$id:$quality"
        // 下一集已经在本地就不必再预热：本地打开没有地址查询与首段网络等待，预热反而抢带宽。
        if(episodeCache.cached(id)!=null) return
        if(preparedNext.isFresh(key) || prefetchJob?.isDone==false) return
        val now=android.os.SystemClock.elapsedRealtime()
        val metered=connectivity.isActiveNetworkMetered
        if(readySince==0L || !PrefetchPolicy.canStart(p.currentPosition,p.duration,p.playbackParameters.speed,
                now-readySince,p.bufferedPosition-p.currentPosition,metered)) return
        if(prefetchAttempts>=PrefetchPolicy.maxAttempts(metered) ||
            (prefetchAttempts>0 && now-prefetchAttemptAt<PrefetchPolicy.retryCooldownMs(metered)) || !networkAvailable()) return
        val warmBytes=PrefetchPolicy.warmBytes(metered)
        cancelPrefetch(); prefetchedFor=key; prefetchAttemptAt=now; prefetchAttempts++
        val ticket=preparedNext.begin(key)
        val http=okhttp3.OkHttpClient.Builder().connectTimeout(8,java.util.concurrent.TimeUnit.SECONDS).readTimeout(15,java.util.concurrent.TimeUnit.SECONDS).callTimeout(20,java.util.concurrent.TimeUnit.SECONDS).build()
        val source=ContentRepository(http,playbackSession=PlaybackDeviceSession.shared,
            accountCookie={ if(::cloudAccount.isInitialized) cloudAccount.accountCookie() else "" },
            // 预热下一集也在付这笔取址钱，它直接决定本集结束时接得上接不上。
            codecMemory=CodecCapabilities.memory()); prefetchHttp=http
        val scope=RequestScope(); prefetchScope=scope
        prefetchJob=prefetchWorker.submit {
            var remote: RemoteVideo?=null
            try {
                val prepared=scope.run {
                    val opened=openStream(http,source,id,quality,CodecCapabilities::hasFailed)
                        ?: throw java.io.IOException("没有电视可播放的清晰度")
                    // 已经缓存的下一集在上面就不再预热，走到这里的一定是在线流。
                    opened.remote().also { remote=it; it.warm(warmBytes) }
                }
                if(preparedNext.complete(ticket,key,prepared)) {
                    DiagLog.info("Next episode opening buffered bytes=$warmBytes metered=$metered")
                    main.post { queuePreparedEpisode(key) }
                }
            } catch(error: Exception) {
                remote?.close()
                if(scope.isCancelled()) DiagLog.info("Next episode warmup cancelled by an episode change")
                else DiagLog.warn("Next episode warmup failed ${DiagLog.describe(error)}")
            }
        }
    }
    private fun episodeSource(remote: VideoSource,id: String)=ProgressiveMediaSource.Factory { VideoDataSource(remote) }
        .createMediaSource(MediaItem.Builder().setMediaId(id).setUri("hongguotv://episode/$id").setMimeType(MimeTypes.VIDEO_MP4).build())
    private fun queuePreparedEpisode(key: String) {
        val p=player ?: return;val data=detail ?: return
        val next=episodeIndex+1
        if(!foreground || screen!="player" || playError || !library.autoNext || sleepStopped ||
            sleepTimer.episodesLeft==1 || queuedNext!=null || next !in data.episodes.indices ||
            key!="${data.episodes[next]}:${library.maxQuality}" || p.mediaItemCount!=1 ||
            p.currentMediaItem?.mediaId!=data.episodes[episodeIndex]) return
        val remote=preparedNext.take(key) ?: return
        queuedNext=remote;queuedHttp=prefetchHttp;prefetchHttp=null;queuedEpisode=next
        p.addMediaSource(episodeSource(remote,data.episodes[next]))
        DiagLog.info("Next episode added to playback queue target=${next+1}")
    }
    private fun clearQueuedEpisode() {
        val p=player
        if(queuedNext!=null && p!=null && p.currentMediaItemIndex+1<p.mediaItemCount)
            p.removeMediaItems(p.currentMediaItemIndex+1,p.mediaItemCount)
        queuedNext?.close();queuedNext=null;queuedEpisode=-1
        closeTransport(queuedHttp);queuedHttp=null
    }
    /** Queue transition only: no stop, clearMediaItems, setMediaSource or prepare. */
    private fun advanceQueuedEpisode(oldPosition: Long,completed: Boolean): Boolean {
        val p=player ?: return false;val data=detail ?: return false;val next=queuedNext ?: return false
        if(queuedEpisode!=episodeIndex+1 || p.currentMediaItem?.mediaId!=data.episodes.getOrNull(queuedEpisode)) return false
        val old=WatchProgress(data.series,data.episodes[episodeIndex],episodeIndex,oldPosition.coerceAtLeast(0),
            maxOf(episodeDuration,oldPosition),completed,System.currentTimeMillis())
        library.save(old)
        if(completed) library.markEpisodeWatched(data.series.id,data.episodes[episodeIndex])
        cloudAccount.upload(CloudProgress(old.series,old.episodeId,old.episodeIndex,old.position,old.duration,old.updatedAt),data.episodes.size,true)
        val previous=video;val previousHttp=playbackHttp
        social.reset()
        video=next;playbackHttp=queuedHttp;episodeIndex=queuedEpisode;group=episodeIndex/20
        queuedNext=null;queuedHttp=null;queuedEpisode=-1
        if(p.currentMediaItemIndex>0) p.removeMediaItems(0,p.currentMediaItemIndex)
        previous?.close();closeTransport(previousHttp)
        quality=next.info.quality;pendingSeek=null;startPosition=0
        playbackReady=p.playbackState==Player.STATE_READY;episodeDuration=p.duration.coerceAtLeast(0)
        readySince=android.os.SystemClock.elapsedRealtime();prefetchAttempts=0;prefetchAttemptAt=0
        cancelRecovery();recovery.reset()
        playbackTitle.text="${data.series.title}  ·  第 ${episodeNumber(data,episodeIndex)} 集"
        controls.removeAllViews();controls.visibility=View.GONE;panel=false;transportPlay=null
        saveProgress();syncMediaSession()
        DiagLog.info("Playback queue transition episode=${episodeIndex+1}")
        if(completed && sleepTimer.episodeEnded()) stopForSleep()
        return true
    }
    private fun networkAvailable(): Boolean = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
    private fun currentPosition(): Long = pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition
    /** 重试间隔到了分钟级，写成「180 秒后」没人能一眼看懂；超过一分钟就说几分钟。 */
    private fun formatDelay(ms: Long): String = if (ms < 60_000) "${ms / 1000} 秒" else "${ms / 60_000} 分钟"
    private fun cancelRecovery() { main.removeCallbacks(retryRunnable); retryPending=false; autoRecovery=false }
    private fun scheduleRecovery() {
        if(!foreground || !playError || !autoRecovery || retryPending) return
        if(!recovery.remaining) { autoRecovery=false; DiagLog.warn("Playback recovery exhausted episode=${episodeIndex+1} after ${recovery.limit} automatic attempts"); playbackText.text="暂时取不到这一集的清晰度，已自动重试 ${recovery.limit} 次。可手动重试或切换清晰度。"; return }
        if(!networkAvailable()) { playbackText.text="网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"; return }
        val delay=recovery.delayMillis ?: return
        playbackText.text="${if(retryAutoplay) "自动续播" else "自动回到当前位置"} · 暂时取不到这一集的清晰度 · ${formatDelay(delay)}后重试 ${recovery.attempts+1}/${recovery.limit} · ${formatTime(retryPosition)}"
        retryPending=true; main.postDelayed(retryRunnable,delay)
    }
    /** Detects growing audio/video drift (video frame processing offset stays signed) and
     *  re-seeks to the current position once per cooldown window: a seek flushes the audio
     *  processors and clock basis, which users confirmed restores sync; a pause does not. */
    private fun playbackDriftListener(p: ExoPlayer): AnalyticsListener {
        val guard=PlaybackSyncGuard()
        return object: AnalyticsListener {
            override fun onVideoFrameProcessingOffset(eventTime: AnalyticsListener.EventTime,totalProcessingOffsetUs: Long,frameCount: Int) {
                val window=guard.offer(totalProcessingOffsetUs,frameCount,p.isPlaying) ?: return
                DiagLog.info("Video frame offset ${window.averageUs/1000}ms")
                if(window.resync) main.post {
                    if(player===p && playbackReady && p.isPlaying && pendingSeek==null && !playError) {
                        DiagLog.warn("Resync after audio/video drift ${window.averageUs/1000}ms at ${formatTime(p.currentPosition)}")
                        p.seekTo(p.currentPosition)
                    }
                }
            }
        }
    }
    private fun playedQualityLabel(opened: OpenedStream,maxQuality: Int): String {
        if(opened.cached) return opened.video.info.quality+" · 本地缓存"
        val rendition=opened.rendition ?: return opened.video.info.quality
        val label=if(rendition.quality>0) "${rendition.quality}P" else "自动"
        if(rendition.quality>maxQuality) return label+"（兼容资源）"
        val ideal=opened.tiers.filter { it.quality in 1..maxQuality }.maxOfOrNull { it.quality }
        return if(ideal!=null && rendition.quality<ideal) label+"（自动降清）" else label
    }
    private fun playerFailure(problem: Throwable) {
        retryPosition=currentPosition().coerceAtLeast(0); retryAutoplay=requestedAutoplay && !sleepStopped
        saveProgress(); cancelRecovery(); cancelPrefetch()
        // The device claimed support it doesn't have (MediaCodecList over-reporting): learn the
        // runtime verdict and retry one tier lower automatically instead of surfacing the panel.
        if(problem is PlaybackException && problem.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) {
            val track=currentTrack; val rendition=currentRendition
            when {
                track!=null -> CodecCapabilities.learnFailure(track.fourcc,track.width,track.height)
                rendition!=null -> CodecCapabilities.learnFailure(rendition.codec,rendition.width,rendition.height)
            }
            if(shouldAutoDowngrade(autoDowngrades,2,currentTiers,attemptedQuality)) {
                autoDowngrades++
                DiagLog.warn("Auto downgrading after decoder failure (attempt $autoDowngrades, was ${attemptedQuality}P)")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,autoDowngrade=true)
                return
            }
        }
        // 这一轮播不起来了，界面有话要说：先把「封面展开」那层撤掉，否则重试按钮和说明都被盖在黑底下。
        playbackTransition.cancel()
        playError=true; player?.pause(); progressBar.visibility=View.GONE; setHudVisible(true); controls.removeAllViews(); controls.visibility=View.VISIBLE; panel=true
        val decoding=problem is PlaybackException && problem.errorCode in 3000..4999
        // 源里给的每一档都解不了，和「暂时取不到」是两件事：前者再试一百次也一样，
        // 挂着自动重试只会让人对着屏幕等，所以它不进重试路径，也不给「试更低清晰度」这个按钮。
        val unplayable=problem is NoDecodableRenditionException
        // 取址接口现在只认带账号身份的请求：未登录时每一集都被回 110001。这不是「暂时取不到」，
        // 自动重试三轮也不会变，所以它单独报、单独给入口，不进重试路径。
        val loginRequired=generateSequence(problem) { it.cause }.any { it is PlaybackLoginRequiredException }
        val retryable=!unplayable && !loginRequired && (if(problem is PlaybackException) problem.errorCode in 2000..2999 || problem.errorCode==PlaybackException.ERROR_CODE_TIMEOUT else problem is java.io.IOException)
        // 播放身份拿不到，和取不到播放地址是两件事：分开说清楚，别让人反复换清晰度。
        val registrationFailed=generateSequence(problem) { it.cause }.any { it is PlaybackDeviceRegistrationException }
        val lowerQuality=if(unplayable) null else nextLowerQuality(if(attemptedQuality>0) attemptedQuality else library.maxQuality)
        playbackText.text=when {
            unplayable -> problem.message ?: "这一集没有这台设备能播放的清晰度。"
            decoding -> if(lowerQuality!=null) "电视无法解码当前视频，可尝试更低清晰度。" else "这台电视解不了这一集，可以试别的剧集。"
            registrationFailed -> "播放设备注册失败，请检查网络后重试。"
            loginRequired -> "播放需要登录红果账号。登录后这一集马上能取到地址。"
            else -> "播放失败，可重试或切换清晰度。"
        }
        val actions=row(); controls.addView(actions)
        if(loginRequired) addButton(actions,"登录红果") { cloudAccount.show() }.requestFocus()
        else addButton(actions,"立即重试") { playEpisode(episodeIndex,retryPosition,retryAutoplay) }.requestFocus()
        lowerQuality?.let { lower ->
            addButton(actions,"尝试 ${lower}P") { library.maxQuality=lower; playEpisode(episodeIndex,retryPosition,retryAutoplay) }
        }
        addButton(actions,"返回选集") { returnToDetail(true) }
        if(retryable && !sleepStopped) {
            addButton(controls,"停止自动重试") { cancelRecovery(); playbackText.text="自动重试已停止，观看位置已保留。" }
            autoRecovery=true; scheduleRecovery()
        }
        // 只打最外层类名分不出「解不了」和「取不到地址」：真正的下一层在原因链里。
        DiagLog.error("Playback failure episode=${episodeIndex+1} quality=${attemptedQuality}P", problem)
    }
    /** Touch entry point for phones: one tap opens the same control panel the remote opens with ↑ or
     *  MENU, and a tap while the panel is open collapses it. A double tap in the middle third toggles
     *  pause, double taps in the left/right thirds step ±10s like the DPAD does, and a long press in
     *  any third plays at 3× until the finger lifts. The 防误触锁 disables pause/seek/boost/drag while
     *  keeping the panel open/close path usable, so the lock can always be turned off from its own
     *  button. The layer sits above the danmaku overlay and below the HUD, so panel buttons keep
     *  their own click handling and the remote path is untouched. */
    private inner class PlaybackTouchLayer(context: Context): View(context) {
        private val slop=android.view.ViewConfiguration.get(context).scaledTouchSlop
        private var lastTapAt=0L
        private var downX=0f
        private var downY=0f
        private var moved=false
        private var longPressActive=false
        private val singleTap=Runnable {
            if(isAttachedToWindow && screen=="player") {
                if(playError) showHud() else if(panel) hidePlaybackOverlay() else showPanel()
            }
        }
        private val longPress=Runnable {
            if(isAttachedToWindow && !touchLock && !playError && screen=="player" && playbackReady) {
                longPressActive=true
                main.removeCallbacks(singleTap); lastTapAt=0L
                startBoost()
            }
        }
        private fun scheduleSingleTap() { main.postDelayed(singleTap,350) }
        /** Accessibility services and lint both expect performClick; it routes to the same single-tap path. */
        override fun performClick(): Boolean { super.performClick(); scheduleSingleTap(); return true }
        override fun onTouchEvent(event: MotionEvent): Boolean = when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX=event.x; downY=event.y; moved=false; longPressActive=false
                main.postDelayed(longPress,450)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if(event.pointerCount>1 || kotlin.math.abs(event.x-downX)>slop || kotlin.math.abs(event.y-downY)>slop) {
                    moved=true; main.removeCallbacks(longPress)
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(longPress)
                // 表达式体里不能 return：长按结束与单击判定改成互斥分支，行为与提前返回一致。
                if(longPressActive) { longPressActive=false; stopBoost() }
                else if(event.pointerCount==1 && width>0 && !moved) {
                    val now=android.os.SystemClock.elapsedRealtime()
                    if(now-lastTapAt<350) {
                        main.removeCallbacks(singleTap); lastTapAt=0L
                        if(!touchLock) {
                            val x=event.x
                            if(x<width/3f) seek(-1,0) else if(x>width*2f/3f) seek(1,0) else togglePlayback()
                        }
                    }
                    else { lastTapAt=now; performClick() }
                }
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(longPress)
                if(longPressActive) { longPressActive=false; stopBoost() }
                true
            }
            else -> false
        }
    }
    /** Temporary 3× while the finger is held down; the stored default speed is restored on release. */
    private fun startBoost() {
        val p=player ?: return
        if(!playbackReady || playError || boostSpeed || p.playbackState==Player.STATE_ENDED) return
        boostSpeed=true
        p.setPlaybackSpeed(3f)
        showHud(); updatePlaybackText()
    }
    private fun stopBoost() {
        if(!boostSpeed) return
        boostSpeed=false
        player?.setPlaybackSpeed(library.playbackSpeed)
        updatePlaybackText()
    }
    /** Center glyph shown while the user has paused playback, on both touch and remote paths. */
    private fun updatePauseGlyph() {
        val p=player
        val show=p!=null && screen=="player" && playbackReady && !playError && !sleepStopped &&
            episodePanel==null && !p.playWhenReady && p.playbackState!=Player.STATE_ENDED
        pauseGlyph?.visibility=if(show) View.VISIBLE else View.GONE
    }
    private class PauseGlyph(context: Context): View(context) {
        private val paint=android.graphics.Paint().apply { isAntiAlias=true }
        override fun onDraw(canvas: android.graphics.Canvas) {
            val w=width.toFloat(); val h=height.toFloat()
            val bar=w*0.2f; val gap=w*0.16f; val radius=bar/3f
            paint.color=Color.argb(210,255,255,255)
            canvas.drawRoundRect(w/2f-gap/2f-bar,h*0.28f,w/2f-gap/2f,h*0.72f,radius,radius,paint)
            canvas.drawRoundRect(w/2f+gap/2f,h*0.28f,w/2f+gap/2f+bar,h*0.72f,radius,radius,paint)
        }
    }
    /** 右上角那个时钟说的是「现在几点」，它属于播放这一屏的 HUD，所以显隐完全跟着 HUD 走，
     *  不设自己的开关。屏幕上是纯数字、不铺任何底色，字号比剧集标题更大一档（电视 28、手机 20）——
     *  它是播放期间唯一的读数，该显眼。数字走等宽，免得分钟位一变整块宽度就跳；12/24 小时制跟系统设置。 */
    private fun addPlaybackClock(container: FrameLayout) {
        clockFormat=android.text.format.DateFormat.getTimeFormat(this)
        val clock=text("",if(touchInput) 20f else 28f,white).apply {
            setTypeface(Typeface.MONOSPACE); letterSpacing=.02f; gravity=Gravity.END
            // 纯白数字压在浅色画面上（白墙、天空、雪花屏）会糊掉，所以只留一圈柔和投影把数字托出来，不铺色块。
            // TextView 的文字阴影在 API 28 以下不跟硬件加速共存，本项目最低 API 23，强制软件层保证各机型表现一致。
            setShadowLayer(9f,0f,2f,Color.argb(115,0,0,0))
            setLayerType(View.LAYER_TYPE_SOFTWARE,null)
            isFocusable=false; isFocusableInTouchMode=false; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility=View.GONE
        }
        playbackClock=clock
        updateClock()
        container.addView(clock,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.END).apply { topMargin=dp(20); rightMargin=dp(widthDp()*.05f) })
    }
    private fun updateClock() {
        val clock=playbackClock ?: return; val format=clockFormat ?: return
        clock.text=format.format(java.util.Date())
    }
    /** HUD 唯一的显隐入口：标题、进度条、控制面板和右上角时钟是一组东西，不该出现一半亮一半灭。 */
    private fun setHudVisible(visible: Boolean) {
        hud.visibility=if(visible) View.VISIBLE else View.GONE
        playbackClock?.visibility=if(visible) View.VISIBLE else View.GONE
    }
    private fun hidePlaybackOverlay() {
        main.removeCallbacks(hideHud)
        panel=false; controls.visibility=View.GONE; controls.clearFocus(); setHudVisible(false)
    }
    private fun showHud() {
        if(screen!="player") return
        setHudVisible(true); updateClock(); updatePlaybackText(); main.removeCallbacks(hideHud)
        if(!panel && player?.isPlaying==true) main.postDelayed(hideHud,4500)
    }
    private fun updatePlaybackText() {
        transportPlay?.text=if(player?.playWhenReady==true) "暂停" else "播放"
        sleepButton?.text="定时 ${sleepTimer.label()}"
        if(screen!="player" || playError) return
        if(sleepStopped) { playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"; return }
        if(!playbackReady) { playbackText.text=(if(!requestedAutoplay) "准备后保持暂停 · " else "")+if(video==null) "正在获取播放地址…" else "正在缓冲…"; return }
        val p=player ?: return
        val duration=p.duration.coerceAtLeast(0); val position=pendingSeek ?: p.currentPosition
        val state=when { p.playbackState==Player.STATE_BUFFERING -> "缓冲中"; p.playbackState==Player.STATE_ENDED -> "本集已结束"; !p.playWhenReady -> "已暂停"; else -> "正在播放" }
        val speed=if(boostSpeed) "3x 长按倍速" else PlaybackSpeed.label(p.playbackParameters.speed)
        playbackText.text="$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  $speed"+(if(touchLock) "  ·  已锁定" else "")+(if(sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")+(cacheQueue?.pendingCount()?.takeIf { it>0 }?.let { "  ·  缓存中 $it 集" }.orEmpty())
        progressBar.progress=if(duration>0) (position*1000/duration).toInt().coerceIn(0,1000) else 0
    }
    private fun requestPlayback(play: Boolean) {
        requestedAutoplay=play; pausedForLifecycle=!play
        if(play) sleepStopped=false
        if(!play) { player?.pause(); retryAutoplay=false; saveProgress() }
        else if(playError) { playEpisode(episodeIndex,retryPosition,true); return }
        else if(episodePanel==null) { if(player?.playbackState==Player.STATE_ENDED) player?.seekTo(0); player?.play() }
        if(!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud(); updatePlaybackText(); updatePauseGlyph(); syncMediaSession(); if(panel && episodePanel==null) showPanel()
    }
    private fun togglePlayback()=requestPlayback(!(if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay))
    private fun seekTo(position: Long) {
        val p=player ?: return; if(!playbackReady || p.duration<=0) return
        main.removeCallbacks(seekRunnable); pendingSeek=null
        p.seekTo(position.coerceIn(0,(p.duration-500).coerceAtLeast(0))); updatePlaybackText(); syncMediaSession(); showHud()
    }
    private fun skipEpisode(direction: Int) {
        if(!foreground || screen!="player") return
        val count=detail?.episodes?.size ?: return
        val target=episodeIndex+direction
        if(target in 0 until count) playEpisode(target)
    }
    private fun syncMediaSession() {
        if(!foreground || screen!="player") { mediaSession.deactivate(); return }
        val data=detail ?: return; val p=player
        val state=when {
            playError -> android.media.session.PlaybackState.STATE_ERROR
            sleepStopped || !requestedAutoplay || (p!=null && !p.playWhenReady) -> android.media.session.PlaybackState.STATE_PAUSED
            p==null || !playbackReady || p.playbackState==Player.STATE_BUFFERING -> android.media.session.PlaybackState.STATE_BUFFERING
            p.playbackState==Player.STATE_ENDED -> android.media.session.PlaybackState.STATE_STOPPED
            p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
            else -> android.media.session.PlaybackState.STATE_PAUSED
        }
        mediaSession.update(data.series.title,episodeIndex,p?.duration?.coerceAtLeast(0) ?: 0,currentPosition(),library.playbackSpeed,state,episodeIndex>0,episodeIndex<data.episodes.lastIndex)
    }
    private fun stopForSleep() {
        sleepStopped=true; requestedAutoplay=false; retryAutoplay=false; pausedForLifecycle=true
        cancelRecovery();cancelPrefetch(); player?.pause(); saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"
        showHud(); if(!playError && episodePanel==null) showPanel(); syncMediaSession()
        Toast.makeText(this,"定时停止已生效",Toast.LENGTH_LONG).show()
    }
    private fun showSleepPicker(anchor: TextView) {
        val labels=listOf("关闭定时停止","15 分钟后","30 分钟后","60 分钟后","90 分钟后","本集播完","再播完 3 集","再播完 5 集")
        tvTools.choose("定时停止 · ${sleepTimer.label()}",labels,anchor,{ choice ->
            when(choice) { 0 -> sleepTimer.cancel(); in 1..4 -> sleepTimer.afterMinutes(listOf(15,30,60,90)[choice-1]); else -> sleepTimer.afterEpisodes(listOf(1,3,5)[choice-5]) }
            if(sleepTimer.episodesLeft==1) cancelPrefetch()
            if(anchor.tag!="playback-settings") anchor.text="定时 ${sleepTimer.label()}"; updatePlaybackText(); showHud()
        })
    }
    /** 画面上此刻生效的模式与倍数：面板里正在试的那一项优先于已经存下来的设置，窗口一关就回到库里的值。
     *  预览不落盘，遥控器每按一次都改写 SharedPreferences 没有意义，也避免半途而废的试值被带进备份。 */
    private var framePreview: Pair<VideoFrameMode,Float>?=null
    private fun effectiveFrame()=framePreview ?: (library.frameMode to library.frameZoom)
    private fun frameLabel()=effectiveFrame().first.labelWithZoom(effectiveFrame().second)
    private fun frameResizeMode()=when(effectiveFrame().first) {
        // 自定义放大保持视频比例，超出屏幕的部分由 view 缩放本身裁掉；裁剪铺满交给播放器按比例填满再裁切，
        // 拉伸铺满不保比例。三种黑边处理走的是 Media3 现成的 resizeMode，只有放大倍数是自己乘上去的。
        VideoFrameMode.FIT, VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoFrameMode.CROP -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
    /** 画面放大只作用在播放器上：弹幕、进度条与面板仍按原尺寸排布，遥控器焦点图也不受影响。 */
    private fun applyFrameScale() {
        val view=playerView ?: return
        val mode=effectiveFrame().first
        view.resizeMode=frameResizeMode()
        val scale=if(mode==VideoFrameMode.ZOOM) effectiveFrame().second else 1f
        view.scaleX=scale; view.scaleY=scale
    }
    private fun showFramePicker(anchor: TextView,inPlayer: Boolean) {
        val labels=listOf("完整画面 · 保留比例与全部内容","自定义放大 · 按比例放大画面，黑边变窄",
            "裁剪铺满 · 保留比例撑满屏幕，裁掉超出部分","拉伸铺满 · 画面比例会改变")
        val frame=effectiveFrame()
        // 焦点在哪一行画面就变成哪一行，倍数改的也是眼前这一帧；不确认就退出会退回打开之前的模式与倍数。
        tvTools.frameModePicker("全局画面模式",labels,VideoFrameMode.ZOOM.ordinal,VideoFrameMode.entries.indexOf(frame.first),frame.second,anchor,
            onPreview={ index,zoom -> framePreview=VideoFrameMode.entries[index] to VideoZoom.normalize(zoom); applyFrameScale() },
            onCommit={ index,zoom ->
                library.frameMode=VideoFrameMode.entries[index]; library.frameZoom=VideoZoom.normalize(zoom); framePreview=null; applyFrameScale()
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "画面 " else "画面模式  ·  ")+frameLabel()
            },
            onRevert={ _,_ -> framePreview=null; applyFrameScale() })
    }
    private fun seek(direction: Int,repeat: Int) {
        val p=player ?: return; if(!playbackReady) return
        val duration=p.duration; if(duration<=0) return
        val step=if(repeat>4) 30000 else 10000
        pendingSeek=((pendingSeek ?: p.currentPosition)+direction*step).coerceIn(0,(duration-500).coerceAtLeast(0))
        main.removeCallbacks(seekRunnable); main.postDelayed(seekRunnable,250); updatePlaybackText(); showHud()
    }
    private fun showPanel() {
        if(playError) return
        panel=true; showHud(); controls.visibility=View.VISIBLE; controls.removeAllViews()
        // 全部控制排成一行：暂停、上一集、下一集、选集、防误触锁、播放设置、弹幕设置、评论。
        val transport=row()
        val play=addButton(transport,if(player?.playWhenReady==true) "暂停" else "播放") { togglePlayback() }.also { transportPlay=it }
        addButton(transport,"上一集") { if(episodeIndex>0) playEpisode(episodeIndex-1) }.apply { isEnabled=episodeIndex>0; isFocusable=episodeIndex>0; alpha=if(episodeIndex>0) 1f else .4f }
        addButton(transport,"下一集") { if(episodeIndex<(detail?.episodes?.lastIndex ?: 0)) playEpisode(episodeIndex+1) }.apply { val enabled=episodeIndex<(detail?.episodes?.lastIndex ?: 0); isEnabled=enabled; isFocusable=enabled; alpha=if(enabled) 1f else .4f }
        lateinit var episodes: TextView
        episodes=addButton(transport,"选集") { showEpisodePanel(episodes) }
        addButton(transport,if(touchLock) "🔒" else "🔓",touchLock) { touchLock=!touchLock; showPanel() }
        lateinit var more: TextView
        more=addButton(transport,"播放设置") {
            tvTools.choose("播放设置",listOf("倍速 ${PlaybackSpeed.label(library.playbackSpeed)}","清晰度 ${library.maxQuality}P","画面 ${library.frameMode.labelWithZoom(library.frameZoom)}","定时 ${sleepTimer.label()}","从头播放","重置设备能力记录","缓存管理 · 已缓存 ${episodeCache.records().size} 集"),more,{ choice ->
                main.post {
                    if(screen=="player" && more.isAttachedToWindow) when(choice) {
                        0 -> showSpeedPicker(more)
                        1 -> showQualityPicker(more,true)
                        2 -> showFramePicker(more,true)
                        3 -> showSleepPicker(more)
                        4 -> { seekTo(0); hidePanel() }
                        5 -> {
                            val count=CodecCapabilities.learnedCount()
                            CodecCapabilities.resetLearned()
                            DiagLog.info("Decoder capability lessons reset ($count entries)")
                            playbackText.text=if(count>0) "已清除 $count 条设备能力记录，重新按解码器实际能力选流" else "暂无设备能力记录"
                        }
                        6 -> showCacheManager(more)
                    }
                }
            })
        }.apply { tag="playback-settings" }
        lateinit var danmakuButton: TextView
        danmakuButton=addButton(transport,"弹幕设置") { social.settings(danmakuButton) }
        lateinit var commentsButton: TextView
        commentsButton=addButton(transport,"评论") { social.showComments(commentsButton) }
        // 窄屏（竖屏手机）时这一行可以横向滑动；横屏手机和电视上一行完整显示。
        controls.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; addView(transport) })
        play.requestFocus()
    }
    /** 本剧播完时给出下一步：同一系列的其他季排在最前，其次相似作品。数据就是详情页下方那套相关作品接口，
     *  取不到、或没有可看的东西时不打扰，播放界面保持原来的「本集已结束」。 */
    private fun offerNextWork() {
        val data=detail ?: return
        if(tvTools.showing) return
        if(nextWorkOffer!=null) { showNextWorkPicker(); return }
        playbackText.text="本剧已播完 · 正在找下一季和相似作品…"
        work({ repository.related(data.series.id) }, { rows ->
            if(screen!="player" || detail?.series?.id!=data.series.id) return@work
            val plan=NextWorks.plan(data.series.title,rows)
            if(plan.isEmpty) return@work
            nextWorkOffer=plan
            playbackText.text="本剧已播完 · 可看下一季或相似作品"
            showNextWorkPicker()
        }, { })
    }
    private fun showNextWorkPicker() {
        val plan=nextWorkOffer ?: return; val data=detail ?: return
        // 行文本与「哪一条是真正的下一季」都由 NextWorkPlan.choices 给出；这里只把它换成列表项和下标。
        val choices=plan.choices()
        val labels=choices.map { it.text }; val targets=choices.map { it.work }
        val emphasized=choices.mapIndexedNotNull { index,choice -> if(choice.isNextSeason) index else null }.toSet()
        tvTools.choose("《${data.series.title}》已播完",labels,transportPlay,{ index ->
            val choice=targets.getOrNull(index) ?: return@choose
            if(choice.upcoming) {
                if(!cloudAccount.signedIn) cloudAccount.show()
                else cloudAccount.reserve(choice) { message -> tvTools.info("预约状态",message,transportPlay) }
            } else {
                if(detailTrail.size>=10) detailTrail.removeFirst()
                detailTrail.addLast(DetailVisit(data,episodeIndex,group))
                openDetail(choice.series,resume=true,autoplay=true,fromRelated=true)
            }
        },extra="回到本剧详情",emphasis=emphasized,onExtra={ showDetail(false) })
    }
    private fun showSpeedPicker(anchor: TextView,inPlayer: Boolean=true) {
        if(speedDialog!=null) return
        val speeds=PlaybackSpeed.options
        val selected=speeds.indexOf(library.playbackSpeed)
        val dialog=AlertDialog.Builder(this).setTitle("全局默认倍速")
            .setSingleChoiceItems(speeds.map(PlaybackSpeed::label).toTypedArray(),selected) { popup,index ->
                library.playbackSpeed=speeds[index]
                if(inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "倍速 " else "默认倍速  ·  ")+PlaybackSpeed.label(library.playbackSpeed)
                if(inPlayer) updatePlaybackText()
                popup.dismiss()
            }.setNegativeButton("取消",null).create()
        speedDialog=dialog
        dialog.setOnDismissListener {
            speedDialog=null
            if(anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() }
        }
        dialog.show(); dialog.listView.setSelection(selected); dialog.listView.requestFocus(); TvStyle.fitDialog(dialog)
    }
    private fun showQualityPicker(anchor: TextView,inPlayer: Boolean) {
        val options=PlaybackQuality.options
        val dialog=AlertDialog.Builder(this).setTitle("全局默认清晰度")
            .setSingleChoiceItems(options.map { "${it}P" }.toTypedArray(),options.indexOf(library.maxQuality)) { popup,index ->
                val target=options[index]; val changed=library.maxQuality!=target
                library.maxQuality=target; popup.dismiss()
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "清晰度 " else "默认清晰度  ·  ")+"${target}P"
                if(inPlayer && changed) playEpisode(episodeIndex,currentPosition(),player?.playWhenReady ?: requestedAutoplay)
            }.setNegativeButton("取消",null).create()
        dialog.setOnDismissListener { if(anchor.isAttachedToWindow) anchor.requestFocus() }
        dialog.show(); TvStyle.fitDialog(dialog)
    }
    /** 缓存队列只在第一次用到时建。HTTP 通道沿用播放那一份：同一组 CDN 复用连接，注册下发的 Cookie 也一并带上。 */
    private fun caches(): CacheManager {
        cacheQueue?.let { return it }
        val http=repository.http.newBuilder().readTimeout(60,java.util.concurrent.TimeUnit.SECONDS).build()
        return CacheManager(episodeCache,repository,http,CodecCapabilities::hasFailed,{ main.post { refreshCacheUi() } }).also { cacheQueue=it }
    }
    /** 队列状态一变就画回界面：选集面板的标记、详情页的按钮文字、播放界面的进度、本机下载页的进度。 */
    private fun refreshCacheUi() {
        episodePanel?.refresh()
        detailCacheButton?.text=detailCacheLabel()
        // 摘要行只改文字，不重建整页：详情页重建一次会丢掉焦点与滚动位置，而队列每半秒就报一次进度。
        val summary=cacheSummary()
        detailCacheSummary?.let { line ->
            val value=summary.orEmpty()
            if(line.text.toString()!=value) line.text=value
            line.visibility=if(summary==null) View.GONE else View.VISIBLE
        }
        if(screen=="player" && playbackReady) updatePlaybackText()
        refreshDownloadLabels()
    }
    /**
     * 本机下载页跟着缓存队列走：进度只改卡片上那行文字，整页不动。
     *
     * 进度每半秒报一次，逐次重建整页会让焦点与滚动位置反复丢失，也正是上次 ANR 的那类做法。
     * 只有「该出现的剧」真的变了——比如刚点了缓存全部、这部剧第一次要出现——才重建列表。
     */
    private fun refreshDownloadLabels() {
        if(screen!="catalog" || !isLocalDownloads()) return
        val rows=downloadRows()
        rows.forEach { row -> val label=downloadBadges[row.series.id] ?: return@forEach; val value=downloadBadgeText(row); if(label.text.toString()!=value) label.text=value }
        val shown=downloadPage.keys.toSet()
        val next=rows.map { it.series.id }.toSet()
        downloadPage.clear(); downloadPage.putAll(rows.associateBy { it.series.id })
        if(shown!=next) showCatalog(false)
    }
    /** 一集在缓存里的标记：已缓存、排队、下载中的百分比、失败。 */
    private fun cacheMark(episodeId: String): String? {
        if(episodeCache.cached(episodeId)!=null) return "✓"
        // 只是画一个标记，不该为此建起下载队列（它带自己的线程与 HTTP 通道）。
        val task=cacheQueue?.task(episodeId) ?: return null
        return when(task.state) {
            CacheManager.State.QUEUED -> "…"
            CacheManager.State.RUNNING -> "${task.percent}%"
            CacheManager.State.FAILED -> "失败"
        }
    }
    private fun cacheSummary(): String? {
        val queue=cacheQueue ?: return null
        return cacheSummaryText(queue.pendingCount(),queue.cachedCount(),queue.bytesUsed(),queue.failures().map { CacheFailure(it.episodeIndex,safeCacheError(it.message)) })
    }
    /** 还没看的分集下标：照观看进度往后算，和续播跳到下一集是同一套判断。 */
    private fun unwatchedIndexes(data: Detail): List<Int> {
        val through=library.progress(data.series.id)?.episodeId?.let { data.episodes.indexOf(it) }
        val done=library.watchedEpisodes(data.series.id).mapNotNull { id -> data.episodes.indexOf(id).takeIf { n -> n>=0 } }.toSet()
        return UnwatchedEpisodes.indexes(data.episodes.size,through).filterNot { it in done }
    }
    /** 本机下载列表的一行：已经落盘的集，加上还在排队或正在下载的集与当前这一集的百分比。 */
    private class DownloadRow(val series: Series,val cachedCount: Int,val bytes: Long,val queued: Int,val percent: Int)
    /**
     * 已下载的剧集：按缓存元数据里记下的归属，把落盘的集归到各自的剧上。
     *
     * 归属是缓存时写进去的，这里不联网、不查详情——离线列表不该因为网络不通就空掉。
     * 旧版本缓存的元数据没有归属，它们不进这个列表，只在上方说明里报个数。
     * 正在缓存的剧也算这一页的内容：点了「缓存全部」就该当场看到它在干活，而不是等整部落完才冒出来。
     */
    private fun downloadRows(): List<DownloadRow> {
        val grouped=LinkedHashMap<String, MutableList<CachedEpisode>>()
        episodeCache.records().forEach { row -> if(row.seriesId.isNotEmpty()) grouped.getOrPut(row.seriesId) { mutableListOf() }.add(row) }
        val saved=library.favorites().associateBy { it.id }
        val queued=cacheQueue?.activeTasks()?.groupBy { it.series.id }.orEmpty()
        val ids=LinkedHashSet<String>().apply { addAll(queued.keys); addAll(grouped.keys) }
        return ids.mapNotNull { id ->
            val cached=grouped[id].orEmpty()
            val tasks=queued[id].orEmpty()
            val first=cached.firstOrNull()
            val series=tasks.firstOrNull()?.series
                ?: first?.let { Series(id,it.seriesTitle.ifBlank { saved[id]?.title ?: "剧集 $id" },it.cover.ifBlank { saved[id]?.cover ?: "" }) }
                ?: return@mapNotNull null
            DownloadRow(series,cached.size,cached.sumOf { it.bytes },tasks.size,tasks.maxOfOrNull { it.percent } ?: 0)
        }.sortedWith(compareByDescending<DownloadRow> { it.queued>0 }.thenByDescending { it.bytes })
    }
    private fun downloadedSeries(): List<Series> =
        downloadRows().also { rows -> downloadPage.clear(); downloadPage.putAll(rows.associateBy { it.series.id }) }.map { it.series }
    private fun downloadBadge(series: Series): String = downloadBadgeText(downloadPage[series.id])
    private fun downloadBadgeText(row: DownloadRow?): String {
        if(row==null) return "缓存已不可用"
        if(row.queued>0) {
            val parts=mutableListOf("缓存中")
            if(row.percent>0) parts += "当前 ${row.percent}%"
            if(row.cachedCount>0) parts += "已存 ${row.cachedCount} 集"
            parts += "还有 ${row.queued} 集"
            return parts.joinToString(" · ")
        }
        if(row.cachedCount==0) return "缓存已不可用"
        return "已缓存 ${row.cachedCount} 集 · ${row.bytes/1024/1024} MB"
    }
    private fun unattributedCacheCount(): Int = episodeCache.records().count { it.seriesId.isEmpty() }
    private fun detailCacheLabel(): String {
        val data=detail ?: return "缓存全部"
        val ids=data.episodes.toSet()
        val done=episodeCache.records().count { it.episodeId in ids }
        val pending=cacheQueue?.pendingCount() ?: 0
        return when {
            pending>0 -> "缓存中 · 还有 $pending 集"
            done>=data.episodes.size -> "已全部缓存 · $done 集"
            done>0 -> "已缓存 $done 集 · 缓存全部"
            else -> "缓存全部 ${data.episodes.size} 集"
        }
    }
    /** 缓存目录落在哪一处。缓存出问题时这一句就是判断依据，只写「应用自己的目录」看不出用了哪个。 */
    private fun cacheLocationLabel(): String =
        if (cacheDirectory.path.startsWith(filesDir.path)) "应用内部目录" else "外部私有目录"

    /** 这一集显示的集号。离线详情用缓存里记下的真实集号；没记过的按列表位置算，不冒充「第几集」。 */
    private fun episodeNumber(data: Detail,index: Int): Int {
        val numbers=data.episodeNumbers
        return numbers?.getOrNull(index)?.takeIf { it>0 } ?: (index+1)
    }
    /** 这一集在选集列表上怎么标：当前 > 中途停下 > 播完过。前两个来自进度那一条，第三个是逐集记录。 */
    private fun episodeMark(data: Detail,index: Int,current: Int,resumeIndex: Int,progress: WatchProgress?): String {
        if(index==current) return "\n当前"
        if(index==resumeIndex && progress!=null) return if(progress.completed) "\n已看" else "\n上次"
        if(library.episodeWatched(data.series.id,data.episodes[index])) return "\n已看"
        return ""
    }
    private fun episodeLabel(data: Detail,index: Int): String {
        // 取到局部变量再判空：episodeNumbers 是跨模块的公开属性，编译器不给它做 smart cast。
        val numbers=data.episodeNumbers
        return if(numbers!=null && (numbers.getOrNull(index) ?: 0)<=0) "已缓存" else "${episodeNumber(data,index)}"
    }
    /**
     * 详情里的剧集 →（集号, 分集 id）。集号跟着缓存写进元数据，断网时由缓存拼出来的列表才显示得出
     *  第几集。集号取 [cacheEpisodeIndex]：离线详情里列表位置和真实集号不是一回事，直接拿位置写进
     *  元数据会把错的集号固化下去，下一次打开这部剧就按假集号排。
     */
    private fun episodePairs(data: Detail,indexes: List<Int> = data.episodes.indices.toList()): List<Pair<Int,String>> =
        indexes.mapNotNull { index -> data.episodes.getOrNull(index)?.let { cacheEpisodeIndex(data,index) to it } }
    /** 还没看过的集，已经缓存过的排掉：这一项报的是真的还会下多少集。 */
    private fun unwatchedPairs(data: Detail): List<Pair<Int,String>> =
        unwatchedIndexes(data).filter { index -> data.episodes.getOrNull(index)?.let { episodeCache.cached(it)==null } ?: false }
            .map { index -> cacheEpisodeIndex(data,index) to data.episodes[index] }

    private fun showCacheManager(anchor: TextView) {
        val data=detail
        val queue=caches()
        val rows=queue.cached()
        val current=data?.episodes?.getOrNull(episodeIndex)
        // 已经缓存过的未看集不必再排一遍：这一行报的是真的还会下多少集。
        val unwatched=data?.let { unwatchedPairs(it) } ?: emptyList()
        val labels=listOf(
            if(queue.pendingCount()>0) "停止缓存" else "缓存未缓存的 ${data?.episodes?.size ?: 0} 集",
            if(unwatched.isEmpty()) "没有未看的集可缓存" else "缓存未看的 ${unwatched.size} 集",
            if(current!=null && episodeCache.cached(current)!=null) "删除本集缓存" else "缓存本集",
            "清空全部缓存 · ${rows.size} 集 · ${queue.bytesUsed()/1024/1024} MB",
            "剩余空间 ${queue.freeBytes()/1024/1024} MB · 缓存位置 ${cacheLocationLabel()} · 卸载即清")
        tvTools.choose("缓存管理",labels,anchor,{ choice -> main.post {
            if(screen!="player" && !anchor.isAttachedToWindow) return@post
            when(choice) {
                0 -> if(queue.pendingCount()>0) queue.cancelAll() else data?.let { queue.enqueue(it.series,episodePairs(it),library.maxQuality) }
                1 -> data?.let { queue.enqueue(it.series,unwatched,library.maxQuality) }
                2 -> current?.let { id -> if(episodeCache.cached(id)!=null) queue.remove(id) else data?.let { d -> queue.enqueue(d.series,episodePairs(d,listOf(d.episodes.indexOf(id))),library.maxQuality) } }
                3 -> queue.clear()
            }
            refreshCacheUi()
        } })
    }
private fun showEpisodePanel(anchor: View) {
        val data=detail ?: return
        if(episodePanel!=null) return
        val ticket=generation
        val overlayWasVisible=hud.visibility==View.VISIBLE
        requestedAutoplay=player?.playWhenReady ?: requestedAutoplay
        player?.pause(); saveProgress()
        var resumeOnClose=true
        val next=EpisodePanel(this,data.episodes.size,episodeIndex,
            { current,view,located -> tvTools.episodePicker(data.episodes.size,current,view,located) },
            { selected ->
                if(selected==episodeIndex) episodePanel?.dismiss()
                else { resumeOnClose=false; episodePanel?.dismiss(); playEpisode(selected) }
            },
            {
                episodePanel=null
                if(resumeOnClose && foreground && generation==ticket && screen=="player") {
                    if(requestedAutoplay && !sleepStopped && !pausedForLifecycle) player?.play()
                    if(anchor.isAttachedToWindow) anchor.requestFocus()
                    if(overlayWasVisible) showHud() else hidePlaybackOverlay()
                }
            },lastWatched=library.progress(data.series.id)?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n>=0 } },lastCompleted=library.progress(data.series.id)?.completed==true,done={ library.episodeWatched(data.series.id,data.episodes[it]) },cache=EpisodeCacheUi({ cacheMark(data.episodes[it]) },{ cacheSummary() },{ caches().enqueue(data.series,listOf(cacheEpisodeIndex(data,it) to data.episodes[it]),library.maxQuality) },{ caches().enqueue(data.series,episodePairs(data),library.maxQuality) },{ indexes -> caches().enqueue(data.series,episodePairs(data,indexes),library.maxQuality) }))
        episodePanel=next; next.show(); updatePauseGlyph()
    }
    private fun hidePanel() { if(playError) return; panel=false; controls.visibility=View.GONE; controls.clearFocus(); showHud() }
    private fun formatTime(millis: Long): String { val seconds=(millis.coerceAtLeast(0)/1000); return "%02d:%02d".format(seconds/60,seconds%60) }
    private fun saveProgress(completed: Boolean=false) {
        val p=player ?: return; val data=detail ?: return; if(!playbackReady || episodeIndex !in data.episodes.indices) return
        val progress=WatchProgress(data.series,data.episodes[episodeIndex],episodeIndex,p.currentPosition.coerceAtLeast(0),p.duration.coerceAtLeast(0),completed || p.playbackState==Player.STATE_ENDED,System.currentTimeMillis())
        library.save(progress)
        if(progress.completed) library.markEpisodeWatched(data.series.id,data.episodes[episodeIndex])
        cloudAccount.upload(CloudProgress(progress.series,progress.episodeId,progress.episodeIndex,progress.position,progress.duration,progress.updatedAt),data.episodes.size,completed || !p.isPlaying || !foreground)
    }
    private fun releasePlayer() {
        social.reset()
        cancelRecovery(); cancelPrefetch(); mediaSession.deactivate(); tvTools.close()
        val wasForeground=foreground; foreground=false
        val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss(); foreground=wasForeground
        speedDialog?.dismiss(); speedDialog=null
        main.removeCallbacks(hideHud); main.removeCallbacks(seekRunnable); pendingSeek=null
        playerListener?.let { player?.removeListener(it) }; playerListener=null
        video?.close(); video=null; playerView?.player=null; playerView=null; player?.release(); player=null; playbackReady=false; transportPlay=null; sleepButton=null
        pauseGlyph=null; boostSpeed=false
        // 时钟和这一屏的其它控件一起退场：留着它，下一次起播会往一个已经不在树上的视图里写文字。
        playbackClock?.let { (it.parent as? ViewGroup)?.removeView(it) }; playbackClock=null; clockFormat=null
        closeTransport(playbackHttp); playbackHttp=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun returnToDetail(forceDetail: Boolean=false) {
        // 主动从全屏里出来，就是「这一部先不看了」：回到首页不再被自动拽回同一部。
        detail?.series?.let { autoFullscreenGuard.suppress(it.id) }
        playbackTransition.cancel()
        sleepTimer.cancel(); sleepStopped=false; saveProgress(); library.flush(); invalidatePage(); releasePlayer()
        if(directPlayback && !forceDetail) showCatalog() else { directPlayback=false; showDetail(true) }
    }
    private fun goBack() {
        if(!library.isLoaded) { finish(); return }
        if(screen=="catalog" && tab==0 && homeFeed?.back()==true) return
        if(screen=="catalog" && tab==1 && query.isBlank() && !nav[1].hasFocus()) {
            discoveryScreen?.backToTop();nav[1].requestFocus();return
        }
        when(screen) {
            "player" -> if(hud.visibility==View.VISIBLE && !playError) hidePlaybackOverlay() else returnToDetail()
            "detail" -> {
                val previous=detailTrail.pollLast()
                if(previous==null) showCatalog() else {
                    detail=previous.detail; episodeIndex=previous.episode; group=previous.group; showDetail(false)
                }
            }
            else -> if(tab==1 && query.isNotBlank()) returnToDiscovery() else if(collection!=null) { leaveCollection(); showCatalog() } else if(nav.any { it.hasFocus() }) { if(tab!=0) { switchTab(0); nav[0].requestFocus() } else finish() } else nav.getOrNull(tab)?.requestFocus()
        }
    }
    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed()=goBack()
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if(screen=="player") {
            val key=event.keyCode
            if(key==KeyEvent.KEYCODE_BACK) { if(event.action==KeyEvent.ACTION_UP) goBack(); return true }
            if(key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.KEYCODE_MEDIA_NEXT,KeyEvent.KEYCODE_MEDIA_PREVIOUS,KeyEvent.KEYCODE_MEDIA_STOP,KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,KeyEvent.KEYCODE_MEDIA_REWIND)) {
                if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) when(key) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                    KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1)
                    KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1,0)
                    KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1,0)
                    else -> togglePlayback()
                }
                return true
            }
            if(!panel) {
                if(key in listOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_MENU)) {
                    if(event.action==KeyEvent.ACTION_DOWN) when(key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1,event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1,event.repeatCount)
                        // 遥控器暂停改为确认两次：第一下只唤出控制层，600ms 内第二下才暂停／继续。
                        KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER -> if(event.repeatCount==0) {
                            val now=android.os.SystemClock.elapsedRealtime()
                            if(now-lastRemoteOkAt<600) { lastRemoteOkAt=0L; if(!touchLock) togglePlayback() }
                            else { lastRemoteOkAt=now; showHud() }
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if(event.repeatCount==0) showEpisodePanel(hud)
                        KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_MENU -> if(event.repeatCount==0) showPanel()
                        else -> showHud()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if(!library.isLoaded) return
        when(screen) {
            "player" -> { val position=currentPosition(); val autoplay=player?.playWhenReady==true && !pausedForLifecycle; playEpisode(episodeIndex,position,autoplay) }
            "detail" -> if(detail!=null) showDetail(false)
            else -> showCatalog()
        }
    }
    override fun onResume() {
        super.onResume(); foreground=true; social.foreground(true); main.removeCallbacks(tick); main.post(tick)
        updater.resume()
        if(library.isLoaded) {
            if(initialCatalogPending) showCatalog(load=true)
            else if(restoreStoppedPage) {
                restoreStoppedPage=false
                when(screen) {
                    "player" -> playEpisode(episodeIndex,startPosition,autoplay=false)
                    "detail" -> if(detail!=null) showDetail(false) else pendingDetail?.let { openDetail(it,directPlayback,autoplay=false) } ?: showCatalog()
                    else -> showCatalog(load=!localCatalog() && catalog.isEmpty() && (tab==0 || tab==2 || tab==1))
                }
            } else {
                val waiting=deferredWork; deferredWork=null; waiting?.apply?.invoke()
            }
            homeFeed?.resume()
            if(screen=="catalog" && tab!=0) favoriteMonitor.check()
            if(screen=="player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }
    override fun onPause() {
        searchSuggestions?.cancel()
        social.foreground(false)
        updater.pause();homeFeed?.pause()
        foreground=false; main.removeCallbacks(tick); cancelRecovery(); cancelPrefetch(); mediaSession.deactivate()
        sleepTimer.cancel(); favoriteMonitor.stop(); detailAutoplay=false; requestedAutoplay=false; pausedForLifecycle=true
        player?.pause(); saveProgress(); library.flush(); super.onPause()
    }
    override fun onStop() {
        homeFeed?.close();homeFeed=null
        restoreStoppedPage=true; generation++; cancelWork(); tvTools.close()
        if(screen=="player") { startPosition=currentPosition(); saveProgress(); releasePlayer() }
        artwork.cancelPage(clearMemory=true); library.flush(); super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if(::artwork.isInitialized) artwork.trimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }
    override fun onDestroy() {
        generation++; cancelWork()
        if(networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        social.destroy()
        favoriteMonitor.destroy(); tvTools.destroy(); updater.destroy(); saveProgress(); cloudAccount.destroy(); releasePlayer(); library.close()
        artwork.close(); releaseCatalogViews(); mediaSession.release(); main.removeCallbacksAndMessages(null)
        cacheQueue?.close(); io.shutdownNow(); rankWorker.shutdownNow(); prefetchWorker.shutdownNow(); networkCleanup.shutdown()
        Thread({ repository.http.dispatcher.cancelAll(); repository.http.connectionPool.evictAll(); repository.http.dispatcher.executorService.shutdown() },"hongguotv-network-cleanup").start()
        super.onDestroy()
    }
}
