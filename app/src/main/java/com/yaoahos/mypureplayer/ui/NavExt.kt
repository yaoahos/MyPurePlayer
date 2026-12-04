package com.yaoahos.mypureplayer.ui

import android.os.SystemClock
import androidx.navigation.NavHostController
import androidx.navigation.NavOptionsBuilder

/**
 * 防重复进入的导航。
 *
 * 入口页的行/卡片在转场那两三百毫秒里仍然可点，连点两次就会把同一个目的地压两遍：
 * 用户进去后按返回，回到的还是同一个页面，得再按一次才真的退出来 —— 这就是
 * 「重复进入网络连接、文件夹、播放列表」的来源。之前只有网络列表和 SMB 目录
 * 各自写了 navigationPending，其余二十多个入口都没有保护。
 *
 * 只保留一道闸：同一 route 在 [NAV_GUARD_MS] 内的重复触发直接丢弃。
 *
 * **不能用 `launchSingleTop`**：Navigation 判断 singleTop 看的是「目的地 id」，
 * 而 SMB 浏览页所有目录共用同一个目的地 `smb/{serverId}/{path}`。一旦带上它，
 * 每进一层子目录都会**替换栈顶**而不是压栈 —— 表现就是进目录没有转场动画、
 * 返回一次直接跳回网络首页。去重只按完整 route 字符串判断，不同目录的 route 不同，
 * 逐级压栈不受影响。
 *
 * 只记在主线程访问，故用普通变量；导航全部由 UI 事件触发，不存在并发写。
 */
private var lastNavRoute: String? = null
private var lastNavAt = 0L

/** 同一目的地的连点保护窗口。比页面转场（180ms 底栏 / 300ms 页面）略长一点。 */
private const val NAV_GUARD_MS = 380L

fun NavHostController.navigateOnce(route: String, builder: NavOptionsBuilder.() -> Unit = {}) {
    val now = SystemClock.uptimeMillis()
    if (route == lastNavRoute && now - lastNavAt < NAV_GUARD_MS) return
    lastNavRoute = route
    lastNavAt = now
    navigate(route) { builder() }
}
