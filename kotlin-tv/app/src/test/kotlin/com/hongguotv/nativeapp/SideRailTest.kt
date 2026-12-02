// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.hongguotv.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

/**
 * 目录页的菜单栏在左侧，不在内容上方。
 *
 * 这条测试锁的是这次改动的全部意图，而且只从屏幕上量：
 * 1. 七个栏目都在屏幕左侧、自上而下排成一列，宽度不超过侧栏本身；
 * 2. 方向跟着换过来——菜单里按上下换栏目，按右键落到这一屏的第一个控件，那个控件按左键回到当前这一栏；
 * 3. 海报网格不越过侧栏右边界，列数按真正剩下的那块宽度推导。
 * 布局位置只能从 measure/layout 之后的真实坐标读，所以这里走完整的一次排版。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[23,26],qualifiers="w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class SideRailTest {
    private val labels=listOf("首页","找剧","排行榜","收藏下载","观看历史","账户预约","设置")

    @Test fun tabsStandInALeftRailAndHandRightIntoTheContent() {
        val controller=historyPage()
        try {
            val activity=controller.get()
            switchTab(activity,4)
            val root=layout(controller)
            val menu=labels.map { label -> texts(root).first { it.text.toString()==label } }

            // 都在左侧，并且自上而下排成一列。View.getLeft() 是相对父节点的坐标，
            // 要判断「在屏幕左侧」必须把每一层的偏移累加起来，这里全部按屏幕上的绝对位置量。
            val rail=SideRail.widthPx(activity.resources.displayMetrics)
            menu.forEach {
                val left=absoluteLeft(it)
                assertTrue("「${it.text}」在屏幕上的左边界是 $left，不在侧栏（宽 $rail）里", left>=0 && left<rail)
                assertTrue("「${it.text}」的右边界 ${left+it.width} 超出侧栏宽度 $rail", left+it.width<=rail)
            }
            for (index in 1 until menu.size)
                assertTrue("菜单应当自上而下排，「${menu[index].text}」没有排在「${menu[index-1].text}」下面",
                    absoluteTop(menu[index])>absoluteTop(menu[index-1]))

            // 当前这一栏按上下走到相邻栏，按右键落到内容里第一个控件，那个控件按左键回到当前栏。
            val current=menu[4]
            assertEquals(menu[3].id,current.nextFocusUpId)
            assertEquals(menu[5].id,current.nextFocusDownId)
            val entry=root.findViewById<View>(current.nextFocusRightId)
            assertNotNull("当前栏按右键应当落到这一屏的第一个控件", entry)
            assertEquals(current.id, entry!!.nextFocusLeftId)
        } finally { controller.destroy() }
    }

    @Test fun contentAreaStartsWhereTheRailEnds() {
        val controller=historyPage()
        try {
            val activity=controller.get()
            switchTab(activity,4)
            val root=layout(controller)
            val metrics=activity.resources.displayMetrics
            val rail=SideRail.widthPx(metrics)
            // android.R.id.content → MainActivity 的 root → 这一页的外壳（左侧栏 + 内容区两块）。
            val shell=((root as ViewGroup).getChildAt(0) as ViewGroup).getChildAt(0) as ViewGroup
            assertEquals("目录页的外壳应当是左侧栏加内容区两块", 2, shell.childCount)
            val railView=shell.getChildAt(0); val content=shell.getChildAt(1)
            assertEquals("侧栏宽度只由 SideRail 一处推导", rail, railView.width)
            assertEquals("内容区必须从侧栏的右边界开始", rail, absoluteLeft(content))
            assertTrue("内容区越过了屏幕右边界：${absoluteLeft(content)}+${content.width} > ${metrics.widthPixels}",
                absoluteLeft(content)+content.width<=metrics.widthPixels)
            // 海报网格按这块宽度推导时不会超出内容区：列数与列宽用的是同一个口径。
            val gap=GridMetrics.gap(metrics)
            val columns=GridMetrics.columns(metrics,SideRail.contentWidthPx(metrics))
            val gridWidth=GridMetrics.cardWidth(metrics,columns,gap,SideRail.contentWidthPx(metrics))*columns+gap*(columns-1)
            assertTrue("按内容区推导的网格宽 $gridWidth 超过内容区宽 $content.width", gridWidth<=content.width)
            // 带侧栏的页面不会比按整屏算出更多列。
            assertTrue("列数不该按整屏算", columns<=GridMetrics.columns(metrics))
        } finally { controller.destroy() }
    }

    /** 一台只有本机观看历史的设备：这一页不需要网络，卡片数量固定，排版结果只由布局决定。 */
    private fun historyPage() = Robolectric.buildActivity(MainActivity::class.java).create().also { controller ->
        val library=field(controller.get(),"library") as Library
        val history=(1..8).map { index -> BackupProgress(Series("$index","历史剧$index"),"e$index",index,1000,90000,false,1000L+index) }
        setField(library,"index",LibraryIndex(BackupData(emptyList(),history,emptySet(),emptyList(),BackupSettings())))
    }
    private fun layout(controller: org.robolectric.android.controller.ActivityController<MainActivity>): View {
        val root=controller.get().findViewById<View>(android.R.id.content)
        root.measure(View.MeasureSpec.makeMeasureSpec(960,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(540,View.MeasureSpec.EXACTLY))
        root.layout(0,0,960,540)
        ShadowLooper.idleMainLooper()
        return root
    }
    /** View.getLeft()/getTop() 只相对父节点；判断「在屏幕左侧」要先把自己在每一层里的偏移加起来。 */
    private fun absoluteLeft(view: View): Int {
        var x=view.left; var node: Any?=view.parent
        while(node is View) { x+=node.left; node=node.parent }
        return x
    }
    private fun absoluteTop(view: View): Int {
        var y=view.top; var node: Any?=view.parent
        while(node is View) { y+=node.top; node=node.parent }
        return y
    }
    private fun texts(view: View): List<TextView> = if(view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else if(view is TextView) listOf(view) else emptyList()
    private fun switchTab(activity: MainActivity,tab: Int)=MainActivity::class.java.getDeclaredMethod("switchTab",Int::class.javaPrimitiveType).apply { isAccessible=true }.invoke(activity,tab)
    private fun field(target: Any,name: String)=target::class.java.getDeclaredField(name).apply { isAccessible=true }.get(target)
    private fun setField(target: Any,name: String,value: Any?)=target::class.java.getDeclaredField(name).apply { isAccessible=true }.set(target,value)
}
