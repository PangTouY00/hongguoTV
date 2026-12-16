// SPDX-License-Identifier: GPL-3.0-only
// 端到端复现用户报的那一步：从搜索/首页找到这部剧，再打开它的详情。
// 2026-12-16 站方详情页换成客户端渲染以后，旧路径在这里会抛「页面没有内容数据」；
// 改完以后详情应当给出片名、海报、简介与全量分集。
//
//   REPO=/storage/emulated/0/Work/.wt-detail/kotlin-tv \
//     CLASS=com.hongguotv.core.DetailChainProbe \
//     sh "$DSH_WORKSPACE/.toolchain/scripts/run-any-probe.sh" DetailChainProbe [关键词] [额外的 series_id…]
package com.hongguotv.core

object DetailChainProbe {
    private fun show(label: String, id: String, repo: ContentRepository) {
        println("--- $label id=$id ---")
        try {
            val detail = repo.detail(id)
            println("  片名: ${detail.series.title}")
            println("  角标: ${detail.series.badge}   标签: ${detail.series.tags}")
            println("  简介: ${detail.series.description.take(60)}")
            println("  海报: ${detail.series.cover.take(90)}")
            println("  分集: ${detail.episodes.size} 条，前 3 条 ${detail.episodes.take(3)}")
            // 详情通了不代表取址通了，用户报的正是「试看能播、继续播放不能播」，这一段一起验掉。
            val first = detail.episodes.firstOrNull() ?: return
            try {
                val stream = repo.stream(first)
                println("  第 1 集取址: ${stream.quality} ${stream.url.take(70)}…")
            } catch (problem: Exception) {
                println("  第 1 集取址失败: ${problem.javaClass.simpleName} ${problem.message}")
            }
        } catch (problem: Exception) {
            println("  失败: ${problem.javaClass.simpleName} ${problem.message}")
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        val keyword = args.getOrNull(0) ?: "我一介凡人，女帝闺女竟喊我爹爹"
        val extra = args.drop(1)
        val repo = ContentRepository()
        val found = mutableListOf<Pair<String, String>>()
        for (type in listOf(ContentType.SHORT, ContentType.COMIC)) {
            println("=== 搜索「$keyword」· ${type.label} ===")
            val rows = try { repo.search(keyword, 1, type).items } catch (e: Exception) {
                println("  搜索失败: ${e.javaClass.simpleName} ${e.message}"); emptyList()
            }
            rows.take(4).forEach { println("  命中 ${it.id}  ${it.title}  ${it.badge}") }
            rows.firstOrNull()?.let { found += type.label to it.id }
        }
        found.forEach { (label, id) -> show("搜索结果 $label", id, repo) }
        extra.forEach { show("命令行给定", it, repo) }
    }
}
