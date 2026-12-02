// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject

object PlaybackQuality {
    val options=listOf(480,720,1080)
    fun normalize(value: Int)=value.takeIf { it in options } ?: 1080
}

/**
 * 一次播放的自动恢复预算；只有用户主动重试才重置。
 *
 * 延迟按分钟级排。依据是 2026-12-02 本机的一次时间窗监测（见 kotlin-tv/PLAYBACK_V5.md 的
 * 「站方按时间窗放行播放模型」一节）：同一台机器、同一份代码、每一轮都换一份新注册身份，
 * 10:32–10:36 连续 9 轮各拿到五档清晰度，10:37–10:38 连续 3 轮全是 HTTP 200 + 0 字节。
 * 站方对播放模型的放行是按时间窗的，窗宽是分钟级。此前 1s/2.5s/5s 三次只够在同一个窗里
 * 多打几次同样的空响应，然后把「等一会儿就好」报成「已自动重试 3 次，仍无法播放」——
 * 用户那边实测下来的说法是「退出 App 重开才能播」，那笔时间其实只是让窗口过去了。
 */
class RecoveryBudget {
    /** 第一次接住瞬时抖动，后面四次跨过分钟级的空窗。 */
    val delays=listOf(1000L,15_000L,60_000L,180_000L,300_000L)
    val limit get()=delays.size
    var attempts=0; private set
    val remaining get()=attempts<delays.size
    val delayMillis get()=delays.getOrNull(attempts)
    fun consume(): Boolean { if(!remaining) return false; attempts++; return true }
    fun reset() { attempts=0 }
}

data class ResumeTarget(val index: Int,val position: Long)
object ResumePlayback {
    fun target(episodes: List<String>,episodeId: String?,position: Long,completed: Boolean): ResumeTarget {
        require(episodes.isNotEmpty())
        val index=episodes.indexOf(episodeId)
        if(index<0) return ResumeTarget(0,0)
        return if(completed) ResumeTarget((index+1).coerceAtMost(episodes.lastIndex),0)
            else ResumeTarget(index,position.coerceAtLeast(0))
    }
}

/**
 * 哪些集还没看过。
 *
 * 进度只记「最后看到哪一集」，不逐集记，所以未看只能照这个高水位往后算：进度之后的集没看过，
 * 进度这一集和它之前的都算看过——和续播跳到下一集是同一套判断。没有进度就是整部都没看过。
 */
object UnwatchedEpisodes {
    fun indexes(total: Int, watchedThrough: Int?): List<Int> {
        require(total >= 0) { "分集数量异常" }
        if (watchedThrough == null) return (0 until total).toList()
        require(watchedThrough >= -1) { "观看进度位置异常" }
        return (watchedThrough + 1 until total).toList()
    }
}

/** Seen count is a high-water mark, so temporary catalog shrinkage is not a new update. */
data class FavoriteUpdate(val total: Int,val seen: Int,val checkedAt: Long) {
    val added get()=(total-seen).coerceAtLeast(0)
    fun observe(count: Int,now: Long,acknowledge: Boolean=false): FavoriteUpdate {
        require(count>0)
        if(now<checkedAt) return this
        return FavoriteUpdate(count,if(acknowledge) maxOf(seen,count) else seen,now)
    }
    fun json()=JSONObject().put("total",total).put("seen",seen).put("checkedAt",checkedAt)
    companion object {
        fun first(count: Int,now: Long): FavoriteUpdate { require(count>0); return FavoriteUpdate(count,count,now) }
        fun decode(value: JSONObject?)=runCatching {
            require(value!=null)
            val total=value.getInt("total"); val seen=value.getInt("seen"); val time=value.getLong("checkedAt")
            require(total>0 && seen>0 && time>=0)
            FavoriteUpdate(total,seen,time)
        }.getOrNull()
    }
}
