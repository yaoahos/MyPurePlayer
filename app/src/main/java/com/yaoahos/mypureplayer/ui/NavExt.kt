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

/**
 * 最近一次「按返回栈深压栈」的目录类导航。
 *
 * 为什么需要第二个闸：上面那道只挡「**同一 route** 重复」，挡不住
 * 「A 目录和 B 目录在 380ms 内先后被压栈」—— 那是用户真正遇到的 bug：
 *   「点了 A 文件夹没反应，突然进了 B，返回时又进了 A」
 * 两次 route 不同（`smb/1/电影/A` 与 `smb/1/电影/B`），第一道闸放行两次，
 * 结果栈里多出一层，返回要多按一次、且落点不是用户以为的那里。
 *
 * 所以对**同一目的地模式**（同一 server、同一层级的目录浏览页）再加一条：
 * 前一次导航后 [NAV_GUARD_MS] 内，任何**同模式**的新导航直接丢弃。
 * 用 `smb` 这个 destination 前缀判断，不同 server 也算同模式 —— 用户此刻在
 * 一个目录浏览页里连点两张卡片，本来就应该只有第一下生效。
 */
private const val DIR_MODE_PREFIX = "smb"

/** 同一目的地的连点保护窗口。比页面转场（180ms 底栏 / 300ms 页面）略长一点。 */
private const val NAV_GUARD_MS = 380L

fun NavHostController.navigateOnce(
    route: String,
    /**
     * true 表示这是「一次性压多级目录」的调用（如「在文件夹中显示」按
     * [SmbPath.chainFromRoot] 逐级压栈），**必须跳过同模式去重**，
     * 否则只有第一级会被压进去，返回栈就断了。
     */
    allowChained: Boolean = false,
    builder: NavOptionsBuilder.() -> Unit = {},
) {
    val now = SystemClock.uptimeMillis()
    if (route == lastNavRoute && now - lastNavAt < NAV_GUARD_MS) return
    // 目录浏览页之间的连点：同一模式（smb 前缀）在窗口内只允许第一下。
    // 这一条补的是「A 没进去、却进了 B、返回又见 A」——两次 route 不同，
    // 上面那道闸放行了两次，栈里多一层。
    val isDirMode = route.startsWith(DIR_MODE_PREFIX)
    if (!allowChained && isDirMode &&
        lastNavRoute?.startsWith(DIR_MODE_PREFIX) == true &&
        now - lastNavAt < NAV_GUARD_MS
    ) {
        return
    }
    lastNavRoute = route
    lastNavAt = now
    navigate(route) { builder() }
}
