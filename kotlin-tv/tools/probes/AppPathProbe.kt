// SPDX-License-Identifier: GPL-3.0-only
// SPDX-License-Identifier: GPL-3.0-only
// 产品意义上的数字：完全走我们线上那条取址链（首页目录 → 剧集列表 → streamLadder，
// 内含三域名轮换与「每轮换新注册身份」），统计逐集能不能拿到清晰度。
// 与 YieldProbe 的区别：那里是手工构造单条请求做形状对照，这里是 App 真实会跑的路径。
//
//   REPO=/storage/emulated/0/Work/.wt-main/kotlin-tv \
//     CLASS=com.hongguotv.core.AppPathProbe \
//     sh /storage/emulated/0/Work/.toolchain/scripts/run-any-probe.sh AppPathProbe [集数]
package com.hongguotv.core

object AppPathProbe {
    @JvmStatic fun main(args: Array<String>) {
        val limit = args.getOrNull(0)?.toIntOrNull() ?: 6
        val repo = ContentRepository()
        val page = try {
            repo.home(1)
        } catch (error: Exception) {
            println("首页目录失败 ${error.javaClass.simpleName} ${error.message?.take(80)}")
            return
        }
        println("首页条目 ${page.items.size} 个；取前 $limit 部，各取第一集，走线上完整取址链")
        var total = 0
        var ok = 0
        var playable = 0
        page.items.filter { it.id.isNotBlank() }.take(limit).forEach { item ->
            val title = item.title.take(14)
            val episodes = try {
                repo.detail(item.id).episodes
            } catch (error: Exception) {
                println("  FAIL $title 剧集列表 ${error.javaClass.simpleName} ${error.message?.take(50)}")
                emptyList()
            }
            val episode = episodes.firstOrNull()
            if (episode == null) {
                println("  SKIP $title 没有可用集号")
                return@forEach
            }
            total += 1
            try {
                val ladder = repo.streamLadder(episode, true)
                ok += 1
                val codecs = ladder.renditions.joinToString(", ") { "${it.codec} ${it.width}x${it.height}" }
                if (ladder.renditions.any { !it.codec.contains("bytevc2", ignoreCase = true) }) playable += 1
                println("  OK   $title 集=$episode ${ladder.renditions.size} 档 [$codecs]")
            } catch (error: Exception) {
                println("  FAIL $title 集=$episode ${error.javaClass.simpleName} ${error.message?.take(60)}")
            }
        }
        println("产品路径小结：拿到清晰度 $ok/$total，其中含可直接解码的档 $playable/$total")
    }
}
