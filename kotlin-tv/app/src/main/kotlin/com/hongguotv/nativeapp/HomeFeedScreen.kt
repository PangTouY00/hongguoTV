// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.*
import com.hongguotv.core.*
import java.io.Closeable
import java.util.concurrent.Executors

/** A separate trial player. Never calls Library.save or AccountController.upload. */
internal class HomeFeedScreen(
    private val activity: Activity,private val state: DramaFeedState,private val nav: List<View>,
    private val watch: (Series)->Unit,private val favorite: (Series,View)->Unit,
    private val favoriteLabel: (String)->String,
    private val backend: FeedBackend,private val playback: TrialPlayback,
    /** 停留够久就交给界面去全屏播放这一部（第二个参数是试播当前位置，全屏从这儿接着）。默认不接。 */
    private val autoFullscreen: (Series,Long)->Unit = { _,_-> },
    /** 触发前三秒先把这一部的封面按全屏尺寸取好：进入全屏那一刻遮罩上就有画面，不会先空出一段黑。 */
    private val coverWarm: (Series)->Unit = {},
    /** 计时与「用户主动离开过哪一部」的判断。这个判断要跨首页实例保留，所以由界面持有。 */
    private val autoGuard: AutoFullscreenGuard = AutoFullscreenGuard()
): LinearLayout(activity),Closeable {
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newFixedThreadPool(2)
    private var generation=0
    private var scope: RequestScope?=null
    private var job: java.util.concurrent.Future<*>?=null
    private var prefetchScope: RequestScope?=null
    private var prefetchJob: java.util.concurrent.Future<*>?=null
    private var prefetchTarget: String?=null
    private data class CachedTrial(val clip: TrialClip,val savedAt: Long=android.os.SystemClock.elapsedRealtime())
    private val cachedTrials=linkedMapOf<String,CachedTrial>()
    private val attemptedPrefetch=mutableSetOf<String>()
    private var prefetchGeneration=0
    private var attemptedBatch=0
    private var clip: TrialClip?=null
    private var closed=false
    private var active=false
    private var loading=false
    private var failed=false
    private val autoDue=Runnable { idleCheck() }
    /** 自动进入全屏前这么久先把封面取好（见 warmCover）。 */
    private val coverLeadMs=3_000L
    private val coverDue=Runnable { warmCover() }
    /** 按 ↑ 已经提示过「到顶了」，再按一次才把焦点交给顶部导航：不让自动落点把导航堵死。 */
    private var topHintShown=false
    private val stage=FrameLayout(activity)
    private val title=label("发现下一部好剧",25f)
    private val meta=label("第一集试播",13f,TvStyle.accent)
    private val intro=label("喜欢这部作品，就选择观看全集。",15f,TvStyle.muted)
    private val status=label("正在准备热门作品…",15f)
    private val tag=label("热门发现",12f,TvStyle.accent)
    private val actions=LinearLayout(activity).apply { gravity=Gravity.CENTER_VERTICAL }
    private val buttons=mutableListOf<TextView>()
    private val pauseButton: TextView
    private val watchButton: TextView
    private lateinit var favoriteButton: TextView
    private val recommendButton: TextView
    private val comicButton: TextView
    private val realButton: TextView
    private fun dp(n: Int)=(n*resources.displayMetrics.density).toInt()
    private fun label(value: String,size: Float,color: Int=TvStyle.text)=TextView(activity).apply {
        text=value;textSize=size;setTextColor(color);includeFontPadding=false
    }
    private fun lp(w: Int=-1,h: Int=-2)=LayoutParams(w,h)
    private fun button(value: String,action: ()->Unit)=label(value,14f).apply {
        id=View.generateViewId();isFocusable=true;isFocusableInTouchMode=true;isClickable=true
        gravity=Gravity.CENTER;minHeight=dp(44);setPadding(dp(10),dp(10),dp(10),dp(10))
        background=TvStyle.card(activity,false)
        setOnFocusChangeListener { _,_ -> paintButton(this) }
        setOnClickListener { action() }
    }
    private fun paintButton(button: TextView) {
        button.background=TvStyle.card(activity,button.hasFocus())
        button.setTextColor(if(button.isSelected) TvStyle.accent else TvStyle.text)
        button.setTypeface(null,if(button.isSelected) Typeface.BOLD else Typeface.NORMAL)
    }
    init {
        orientation=VERTICAL
        stage.id=View.generateViewId()
        val types=LinearLayout(activity)
        recommendButton=button("推荐") { if(!state.recommendation) { clearCurrent();clearCache();state.recommend();describe();if(state.current!=null) loadCurrent() else loadPage(false) } }
        comicButton=button("漫剧") { changeType(DramaCategory.COMIC) }
        realButton=button("真人剧") { changeType(DramaCategory.REAL) }
        val refresh=button("换一批") { clearCurrent();clearCache();state.refresh();describe();loadPage(false) }
        val typeChoices=listOf(recommendButton,comicButton,realButton,refresh)
        typeChoices.forEachIndexed { i,b ->
            types.addView(b,lp(0,dp(40)).apply { weight=1f;rightMargin=dp(8) })
            b.nextFocusUpId=nav.first().id;b.nextFocusDownId=stage.id
            b.nextFocusLeftId=typeChoices.getOrNull(i-1)?.id ?: b.id
            b.nextFocusRightId=typeChoices.getOrNull(i+1)?.id ?: b.id
        }
        addView(types,lp(-1,dp(48)))
        val content=LinearLayout(activity)
        stage.isFocusable=true;stage.isFocusableInTouchMode=true;stage.isClickable=true
        stage.setPadding(dp(3),dp(3),dp(3),dp(3));stage.background=TvStyle.card(activity,false)
        stage.addView(playback.view,FrameLayout.LayoutParams(-1,-1))
        tag.setPadding(dp(12),dp(8),dp(12),dp(8));tag.background=TvStyle.shape(activity,TvStyle.panel)
        stage.addView(tag,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply { setMargins(dp(10),dp(10),dp(10),0) })
        status.gravity=Gravity.CENTER;status.setPadding(dp(14),dp(12),dp(14),dp(12));status.background=TvStyle.shape(activity,TvStyle.panel)
        stage.addView(status,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply { setMargins(dp(10),0,dp(10),dp(10)) })
        content.addView(stage,lp(0,-1).apply { weight=2.2f;rightMargin=dp(22) })
        val info=LinearLayout(activity).apply { orientation=VERTICAL;setPadding(0,dp(14),0,dp(10)) }
        title.typeface=Typeface.DEFAULT_BOLD;title.maxLines=3;title.ellipsize=TextUtils.TruncateAt.END
        info.addView(title)
        meta.maxLines=2;meta.setPadding(0,dp(12),0,dp(12));info.addView(meta)
        intro.maxLines=6;intro.ellipsize=TextUtils.TruncateAt.END
        info.addView(intro)
        info.addView(Space(activity),lp(1,0).apply { weight=1f })
        info.addView(label("↑ ↓  换一部\n确定  打开操作\n返回  左侧栏目",13f,TvStyle.muted).apply { setLineSpacing(dp(6).toFloat(),1f) })
        content.addView(info,lp(0,-1).apply { weight=1f })
        addView(content,lp(-1,0).apply { weight=1f })
        pauseButton=button("暂停试播") { toggle() }
        watchButton=button("观看全集") { state.current?.let { remember();pause();watch(it) } }
        favoriteButton=button("账户收藏") {
            state.current?.let { state.userPaused=true;playback.pause();remember();paintActions();favorite(it,favoriteButton) }
        }
        buttons+=listOf(pauseButton,watchButton,favoriteButton)
        buttons.forEachIndexed { index,b ->
            actions.addView(b,lp(0,dp(44)).apply { weight=1f;if(index<buttons.lastIndex) rightMargin=dp(10) })
            b.nextFocusLeftId=buttons.getOrNull(index-1)?.id ?: b.id
            b.nextFocusRightId=buttons.getOrNull(index+1)?.id ?: b.id
            b.nextFocusUpId=stage.id;b.nextFocusDownId=b.id
        }
        actions.setPadding(0,dp(10),0,0);actions.visibility=View.GONE;addView(actions)
        stage.nextFocusLeftId=stage.id;stage.nextFocusRightId=stage.id
        stage.nextFocusUpId=stage.id;stage.nextFocusDownId=stage.id
        // 菜单在左侧：右键进首页的片种切换，第一个按钮按左键回到「首页」这一栏。
        val entry=if(state.recommendation) recommendButton else if(state.category==DramaCategory.COMIC) comicButton else realButton
        nav.forEach { it.nextFocusRightId=entry.id }
        entry.nextFocusLeftId=nav.first().id
        stage.setOnFocusChangeListener { _,focused -> stage.background=TvStyle.card(activity,focused) }
        stage.setOnClickListener { showActions() }
        stage.setOnKeyListener { _,key,event ->
            // 按键算不算「用户还在操作」由下面的 dispatchKeyEvent 统一负责，这里只管按键做什么。
            when(key) {
                KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                        if(key==KeyEvent.KEYCODE_DPAD_UP && state.index==0 && topHintShown) nav.first().requestFocus()
                        else move(if(key==KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER -> { if(event.action==KeyEvent.ACTION_UP) showActions();true }
                else -> false
            }
        }
        playback.status={ value ->
            if(!closed && clip!=null) when(value) {
                TrialStatus.BUFFERING -> { status.visibility=View.VISIBLE;status.text="正在加载第一集…" }
                TrialStatus.READY -> { status.visibility=if(state.userPaused) View.VISIBLE else View.GONE;failed=false;status.text=if(state.userPaused) "试播已暂停" else "第一集试播 · 喜欢就看全集";paintActions();prefetchUpcoming();restartIdle() }
                TrialStatus.ENDED -> {
                    status.visibility=View.VISIBLE;remember();state.ended=true;state.userPaused=true
                    status.text="本集试播结束 · 看全集或按 ↓ 换一部";paintActions()
                    // 这一集试播完了而用户没有别的动作，也照常走完空闲计时：进全屏就是接着播正片。
                    if(active && stage.hasFocus()) showActions()
                }
                TrialStatus.ERROR -> { status.visibility=View.VISIBLE;playback.pause();failed=true;status.text="试播暂不可用 · 可重试、换剧或查看全集";paintActions();cancelIdle() }
            }
        }
        describe();paintActions()
    }
    fun start(foreground: Boolean,focusNav: Boolean) {
        if(focusNav) nav[0].requestFocus() else {
            stage.requestFocus()
            // 首屏还在测量时 requestFocus 可能落空；布局完成后再补一次，保证「一进 App 就停在推荐预览上」。
            post { if(!closed && !focusNav && !stage.hasFocus()) stage.requestFocus() }
        }
        if(foreground) resume()
    }
    private val prefetchPoll=object: Runnable { override fun run() {
        if(!active || closed) return
        prefetchUpcoming();main.postDelayed(this,250)
    } }
    fun resume() {
        if(closed || active) return
        active=true;main.removeCallbacks(prefetchPoll);main.postDelayed(prefetchPoll,250)
        if(clip!=null) { if(!state.userPaused && !state.ended) playback.resume();paintActions();prefetchUpcoming() }
        else if(state.current!=null) loadCurrent() else loadPage(false)
        restartIdle()
    }
    fun pause() {
        if(closed) return
        remember();active=false;main.removeCallbacks(prefetchPoll);cancelIdle();playback.pause();cancelRequest();cancelPrefetch();paintActions()
    }
    fun back(): Boolean {
        if(actions.visibility!=View.VISIBLE) return false
        // 从操作面板返回是明确的「先不看了」：这一部不再被自动拽进全屏，换到别的作品照常计时。
        state.current?.let { autoGuard.suppress(it.id) }
        actions.visibility=View.GONE;stage.requestFocus();return true
    }
    fun refreshAccountLabel() { if(!closed) paintActions() }
    private fun showActions() {
        state.current?.let { autoGuard.suppress(it.id) }
        actions.visibility=View.VISIBLE;paintActions()
        (if(watchButton.isEnabled) watchButton else pauseButton).requestFocus()
    }
    /**
     * 用户在首页上的任何输入都算「还在操作」：方向键、点按钮、触摸都会把这一部的空闲计时重新开始。
     * 判断的是人有没有离开这一页，不是焦点停在同一部多久。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean { restartIdle(); return super.dispatchKeyEvent(event) }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean { restartIdle(); return super.dispatchTouchEvent(event) }
    /** 只有「这一页还在前台 + 有一部当前作品 + 取址没失败 + 用户没有明确离开过它」才继续计时。 */
    private fun restartIdle() {
        val series=state.current
        if(closed || !active || series==null || failed || autoGuard.suppressed(series.id)) { cancelIdle();return }
        autoGuard.arm(series.id,android.os.SystemClock.elapsedRealtime())
        main.removeCallbacks(autoDue);main.removeCallbacks(coverDue)
        main.postDelayed(autoDue,autoGuard.idleMs)
        // 用户一动，预热也跟着推后：只有真的快要自动进入全屏时，这张封面才值得提前取。
        main.postDelayed(coverDue,(autoGuard.idleMs-coverLeadMs).coerceAtLeast(0))
    }
    private fun cancelIdle() { main.removeCallbacks(autoDue);main.removeCallbacks(coverDue);autoGuard.cancel() }
    /**
     * 提前把全屏过渡要用的那张封面取好。全屏的过渡层按全屏尺寸要图，首页这块预览上没有封面可复用；
     * 到那一刻现取要几百毫秒到一秒——那就是进入全屏时先黑一下的那一段。
     */
    private fun warmCover() {
        if(closed || !active) return
        val series=state.current ?: return
        if(failed || autoGuard.suppressed(series.id)) return
        val remaining=autoGuard.remaining(android.os.SystemClock.elapsedRealtime()) ?: return
        if(remaining>coverLeadMs) return
        coverWarm(series)
    }
    /** 全屏过渡动画的起点：这块预览此刻在屏幕上的位置（left, top, width, height）。 */
    fun stageBounds(): IntArray? {
        if(!stage.isAttachedToWindow || stage.width<=0 || stage.height<=0) return null
        val location=IntArray(2);stage.getLocationInWindow(location)
        return intArrayOf(location[0],location[1],stage.width,stage.height)
    }
    private fun idleCheck() {
        if(closed || !active) return
        val series=state.current
        val due=series?.let { autoGuard.elapsed(android.os.SystemClock.elapsedRealtime()) }
        if(due==null || series==null || due!=series.id) { restartIdle();return }
        if(failed) { cancelIdle();return }
        remember()
        DiagLog.info("Home auto-fullscreen after idleMs=${autoGuard.idleMs} series=${series.id}")
        autoFullscreen(series,state.position)
    }
    private fun paintActions() {
        pauseButton.text=when { failed || state.current==null -> "重试试播";state.ended -> "重新试播";state.userPaused -> "继续试播";else -> "暂停试播" }
        watchButton.isEnabled=state.current!=null;favoriteButton.isEnabled=state.current!=null
        favoriteButton.text=state.current?.let { favoriteLabel(it.id) } ?: "账户收藏"
        recommendButton.isSelected=state.recommendation
        comicButton.isSelected=!state.recommendation && state.category==DramaCategory.COMIC
        realButton.isSelected=!state.recommendation && state.category==DramaCategory.REAL
        paintButton(recommendButton);paintButton(comicButton);paintButton(realButton)
        stage.keepScreenOn=active && clip!=null && !state.userPaused && !state.ended && !failed
    }
    private fun describe() {
        val series=state.current
        title.text=series?.title ?: "发现下一部好剧"
        meta.text=if(series==null) "第一集试播" else listOf("第一集试播",series.badge,series.tags).filter(String::isNotBlank).joinToString(" · ")
        intro.text=series?.description?.ifBlank { "先试试看，喜欢这部作品就选择观看全集。" } ?: "选择漫剧或真人剧，上下换一部，找到想追的故事。"
        tag.text=if(state.recommendation) "推荐 · 第一集试播" else "${state.category.label}推荐 · 第一集试播"
        paintActions()
    }
    private fun remember() { if(clip!=null) state.position=playback.position() }
    private fun cancelRequest() { generation++;scope?.cancel();scope=null;job?.cancel(true);job=null;loading=false }
    private fun cancelPrefetch() {
        prefetchGeneration++;prefetchScope?.cancel();prefetchScope=null
        prefetchJob?.cancel(true);prefetchJob=null;prefetchTarget=null;attemptedPrefetch.clear();attemptedBatch=0
    }
    private fun closeCached(cached: CachedTrial) { playback.remove(cached.clip.detail.series.id);cached.clip.close() }
    private fun clearCache() { cachedTrials.values.forEach(::closeCached);cachedTrials.clear() }
    private fun clearCurrent(retain: Boolean=false,keepPlayer: Boolean=false,keepPrefetch: Boolean=false) {
        remember();cancelRequest();if(!keepPrefetch) cancelPrefetch();if(!keepPlayer) playback.clear()
        clip?.let {
            if(retain && !failed) {
                cachedTrials.put(it.detail.series.id,CachedTrial(it))?.let(::closeCached)
            } else it.close()
        }
        clip=null
    }
    private fun takeCached(id: String): TrialClip? {
        val cached=cachedTrials.remove(id) ?: return null
        if(android.os.SystemClock.elapsedRealtime()-cached.savedAt>90_000) { closeCached(cached);return null }
        return cached.clip
    }
    private fun <T> request(action: ()->T,discard: (T)->Unit={},done: (T)->Unit) {
        cancelRequest();loading=true;val token=generation;val requestScope=RequestScope();scope=requestScope
        job=worker.submit {
            try {
                val result=requestScope.run(action)
                main.post { if(closed || token!=generation || !active) discard(result) else { loading=false;done(result) } }
            } catch(error: Exception) {
                main.post {
                    if(closed || token!=generation || !active) return@post
                    loading=false;failed=true;status.visibility=View.VISIBLE
                    val message=error.message.orEmpty().replace(Regex("https?://\\S+"),"[地址]").take(90)
                    status.text="暂时无法加载 · ${message.ifBlank { "请重试或换一部" }}";paintActions()
                }
            }
        }
    }
    private fun loadPage(advance: Boolean) {
        if(!active || closed || loading) return
        if(state.page>=100 || (!state.hasMore && state.current!=null)) { status.visibility=View.VISIBLE;status.text="本批作品已看完，可切换类型继续发现";return }
        status.visibility=View.VISIBLE;status.text="正在读取热门作品…"
        val page=state.page+1;val category=state.category;val recommendation=state.recommendation;val cursor=state.recommendationCursor
        request({ if(recommendation) backend.recommendations(page,cursor) else backend.categoryRecommendations(category,page,cursor) }) { result ->
            state.append(result,page)
            if(advance) state.move(1)
            if(state.current==null) { status.text="暂时没有可试播的作品，可切换类型或重试";failed=true;paintActions() }
            else loadCurrent()
        }
    }
    private fun loadCurrent() {
        val series=state.current ?: return
        if(!active || closed) return
        clearCurrent(keepPrefetch=prefetchTarget==series.id);failed=false;describe();status.visibility=View.VISIBLE;status.text="正在准备第一集试播…"
        trimCache()
        val cached=takeCached(series.id)
        if(cached!=null) attach(cached)
        else if(prefetchTarget==series.id && prefetchJob!=null) {
            // Promote the in-flight download instead of cancelling and resolving the same URL again.
            loading=true
            DiagLog.info("Home promoted in-flight preload")
        } else request({ backend.trial(series) },{ it.close() },::attach)
    }
    private fun attach(next: TrialClip) {
        clip=next
        val series=next.detail.series
        meta.text="第一集试播 · 共 ${next.episodeCount} 集"+(series.tags.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        if(series.description.isNotBlank()) intro.text=series.description
        val autoplay=active && !state.userPaused && !state.ended
        playback.setCurrentIndex(state.offset+state.index)
        if(!playback.select(next,state.position,autoplay)) {
            playback.load(next,state.position,autoplay)
            cachedTrials.values.forEach { queueCached(it.clip) }
        }
        paintActions()
    }
    private fun queueCached(clip: TrialClip) {
        val index=state.items.indexOfFirst { it.id==clip.detail.series.id }
        if(index>=0) playback.queue(clip,state.offset+index)
    }
    private fun trimCache() {
        val allowed=state.items.subList((state.index-1).coerceAtLeast(0),minOf(state.index+4,state.items.size)).map { it.id }.toSet()
        val now=android.os.SystemClock.elapsedRealtime()
        val stale=cachedTrials.filter { it.key !in allowed || now-it.value.savedAt>90_000 }.keys.toList()
        stale.forEach { cachedTrials.remove(it)?.let(::closeCached) }
    }
    /** One speculative download at a time, after the current player is ready. */
    private fun prefetchUpcoming() {
        if(closed || !active || clip==null || failed || loading || prefetchJob!=null || !playback.canPrefetch()) return
        trimCache()
        val upcoming=state.items.drop(state.index+1).take(3)
        val next=upcoming.firstOrNull { it.id !in cachedTrials && it.id !in attemptedPrefetch }
        if(next==null) {
            if(upcoming.size<3 && state.hasMore && state.page<100 && attemptedBatch!=state.page+1) prefetchBatch()
            return
        }
        attemptedPrefetch+=next.id;prefetchTarget=next.id
        val token=prefetchGeneration;val requestScope=RequestScope();prefetchScope=requestScope
        prefetchJob=worker.submit {
            val prepared=runCatching { requestScope.run { backend.preload(next) } }.getOrNull()
            main.post {
                if(closed || !active || token!=prefetchGeneration) prepared?.close()
                else {
                    prefetchJob=null;prefetchScope=null;prefetchTarget=null
                    if(state.current?.id==next.id && clip==null) {
                        loading=false
                        if(prepared!=null) attach(prepared) else loadCurrent()
                    } else if(prepared!=null) {
                        cachedTrials.put(next.id,CachedTrial(prepared))?.let(::closeCached)
                        queueCached(prepared)
                    }
                    prefetchUpcoming()
                }
            }
        }
    }
    private fun prefetchBatch() {
        val page=state.page+1;attemptedBatch=page
        val category=state.category;val recommendation=state.recommendation;val cursor=state.recommendationCursor
        val token=prefetchGeneration;val requestScope=RequestScope();prefetchScope=requestScope
        prefetchJob=worker.submit {
            val result=runCatching { requestScope.run { if(recommendation) backend.recommendations(page,cursor) else backend.categoryRecommendations(category,page,cursor) } }.getOrNull()
            main.post {
                if(closed || !active || token!=prefetchGeneration) return@post
                prefetchJob=null;prefetchScope=null
                if(result!=null && page==state.page+1) { state.append(result,page);prefetchUpcoming() }
            }
        }
    }
    private fun move(delta: Int) {
        if(closed || !active) return
        if(delta<0 && state.index==0) { status.visibility=View.VISIBLE;status.text="已到本次浏览的最早作品";topHintShown=true;return }
        topHintShown=false
        if(delta>0 && state.next==null) {
            if(loading) return
            if(!state.hasMore) { status.visibility=View.VISIBLE;status.text="本批作品已看完，可切换类型继续发现";return }
            clearCurrent();loadPage(true);return
        }
        val target=state.items.getOrNull(state.index+delta) ?: return
        val ready=takeCached(target.id)
        clearCurrent(retain=true,keepPlayer=ready!=null,keepPrefetch=target.id==prefetchTarget)
        if(state.move(delta)) {
            if(ready!=null) { failed=false;describe();status.visibility=View.VISIBLE;status.text="正在切换作品…";attach(ready);trimCache() }
            else loadCurrent()
            // 换到另一部作品：这一部的停留计时重新开始，与上一部停留了多久无关。
            restartIdle()
        }
    }
    private fun toggle() {
        if(loading) return
        if(failed || state.current==null || clip==null) {
            if(state.current==null) state.refresh()
            state.userPaused=false;state.ended=false
            if(state.current==null) loadPage(false) else loadCurrent()
            return
        } else if(state.ended) { state.position=0;state.ended=false;state.userPaused=false;playback.restart() }
        else {
            state.userPaused=!state.userPaused
            if(state.userPaused) { remember();state.current?.let { autoGuard.suppress(it.id) };playback.pause() }
            else if(active) { playback.resume();restartIdle() }
        }
        status.visibility=if(state.userPaused) View.VISIBLE else View.GONE
        status.text=if(state.userPaused) "试播已暂停" else "第一集试播 · 喜欢就看全集";paintActions()
    }
    private fun changeType(category: DramaCategory) {
        if(!state.recommendation && state.category==category) return
        clearCurrent();state.select(category)
        topHintShown=false
        clearCache();actions.visibility=View.GONE;stage.requestFocus();describe();if(state.current!=null) loadCurrent() else loadPage(false);restartIdle()
    }
    override fun close() {
        if(closed) return
        main.removeCallbacks(prefetchPoll);cancelIdle()
        clearCurrent();clearCache();closed=true;active=false;stage.keepScreenOn=false
        playback.release();backend.close();worker.shutdownNow()
    }
}
