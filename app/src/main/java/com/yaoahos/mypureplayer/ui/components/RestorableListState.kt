package com.yaoahos.mypureplayer.ui.components

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalConfiguration
import kotlinx.coroutines.yield

/**
 * 列表滚动状态 + 「可见首项 key 与像素偏移」锚点。
 *
 * 单靠 `LazyGridState.Saver` 的 index/offset 在横竖屏切换时会错位：播放页横屏
 * 期间底层列表虽被盖住，仍会按更宽的屏幕重新分列；多列布局把原来的 index
 * 重新解释成「所在行的首项」，偏移也跟着改。返回竖屏时如果直接信这个被
 * 重排过的位置，就会落在原来位置的上一格 / 大半格。
 *
 * 锚点只由下面几种时机写入：
 *  - 初始布局落定后记一次起点（`key` 尚为空时）；
 *  - 用户真实滚动（isScrollInProgress）时，把当前宽度记为记录宽度并记下首项 key；
 *  - 松手后的最终帧，只在宽度与记录宽度一致、且首项 key 没变时只补偏移。
 * 横竖屏重排造成的不同宽度静止帧、以及 key 被重排换掉后的帧一律忽略。
 * 当宽度回到记录宽度后，按 key 找下标并还原像素偏移；恢复期间暂停记录。
 */
private data class ScrollSnap(
    val index: Int,
    val offset: Int,
    val scrolling: Boolean,
    val canForward: Boolean,
)

private class GridAnchor {
    var key: String = ""
    var offset: Int = 0
    /** 记录锚点时的屏幕宽度；播放页横屏期间不改写 */
    var widthDp: Int = 0
    /** 正在执行 scrollToItem 恢复，期间忽略位置变化 */
    var restoring: Boolean = false
    /** 离开前是否停在列表最底（仅在重新进入/切宽时用来贴底，不做持续监听） */
    var atEnd: Boolean = false
}

/**
 * 锚点必须随页面状态一起保存：内层目的地（文件夹页 / SMB 目录页 / 播放列表详情…）
 * 进播放页时会被 NavHost 从组合里移除，普通 `remember` 会丢。丢了锚点后在横屏
 * 播放期间列表已按多列重排，返回竖屏时只剩被重排夹过的旧下标，底部位置就会偏。
 */
private val GridAnchorSaver = listSaver<GridAnchor, Any>(
    save = { listOf(it.key, it.offset, it.widthDp, it.atEnd) },
    restore = { saved ->
        GridAnchor().apply {
            key = saved.getOrNull(0) as? String ?: ""
            offset = saved.getOrNull(1) as? Int ?: 0
            widthDp = saved.getOrNull(2) as? Int ?: 0
            atEnd = saved.getOrNull(3) as? Boolean ?: false
        }
    },
)

@Composable
fun rememberRestoredGridState(
    itemKeys: List<String>,
    dataReady: Boolean,
): LazyGridState {
    val state = rememberSaveable(saver = LazyGridState.Saver) { LazyGridState() }
    val widthDp = LocalConfiguration.current.screenWidthDp
    val widthState = rememberUpdatedState(widthDp)
    val keysState = rememberUpdatedState(itemKeys)
    val anchor = rememberSaveable(saver = GridAnchorSaver) { GridAnchor() }
    if (anchor.widthDp == 0) anchor.widthDp = widthDp

    LaunchedEffect(state) {
        snapshotFlow {
            ScrollSnap(
                state.firstVisibleItemIndex,
                state.firstVisibleItemScrollOffset,
                state.isScrollInProgress,
                state.canScrollForward,
            )
        }.collect { snap ->
            val index = snap.index
            val offset = snap.offset
            val scrolling = snap.scrolling
            val canForward = snap.canForward
            if (anchor.restoring) return@collect
            val width = widthState.value
            val key = keysState.value.getOrNull(index) ?: return@collect
            if (scrolling) {
                // 用户主动滚动：记录当前宽度、首项、偏移与是否已到最底
                anchor.widthDp = width
                anchor.key = key
                anchor.offset = offset
                anchor.atEnd = !canForward
                return@collect
            }
            // 只有宽度一致、且首项还是锚点那一条时才补记最终偏移；
            // 横竖屏重排后首项换了、或宽度不同，一律不覆写锚点。
            if (width == anchor.widthDp && (anchor.key.isEmpty() || anchor.key == key)) {
                anchor.key = key
                anchor.offset = offset
                if (!canForward) anchor.atEnd = true
            }
        }
    }

    // 只在「宽度回到记录时」或数据首次就绪时恢复一次，不能把 itemKeys 的变化
    // 当作恢复时机：扫描/缩略图/刷新会让列表对象变化，若每次都按旧锚点再滚一次，
    // 停在底部时就会往上弹一下。恢复与否交由位置比对决定（同排序面板取消时的做法）。
    val latestKeys = rememberUpdatedState(itemKeys)
    LaunchedEffect(widthDp, dataReady) {
        if (!dataReady) return@LaunchedEffect
        val keys = latestKeys.value
        if (keys.isEmpty()) return@LaunchedEffect
        // 宽度和锚点记录时不同（播放页横屏 / 转屏中）：不在这里恢复
        if (widthDp != anchor.widthDp) return@LaunchedEffect
        val key = anchor.key
        if (key.isBlank()) return@LaunchedEffect
        val idx = keys.indexOf(key)
        if (idx < 0) return@LaunchedEffect
        if (anchor.atEnd) {
            // 离开前停在列表最底：用超大 offset 把最后一项一次钉在视口底部。
            //
            // 原来这里在 80ms 间隔里重试 5 次（视口高度变化就再滚一次），
            // 位置虽然最终对了，但播完退出时用户会看到列表先落定、又往上弹一下。
            // 顶栏与底栏已统一用 systemBarsIgnoringVisibility，视口高度在退出过程中
            // 不会跳变，一次定位就够；再滚只会制造可见的二次位移。
            anchor.restoring = true
            try {
                state.scrollToItem(keys.lastIndex, Int.MAX_VALUE)
                yield()
            } finally {
                anchor.restoring = false
            }
            return@LaunchedEffect
        }
        if (state.firstVisibleItemIndex == idx && state.firstVisibleItemScrollOffset == anchor.offset) {
            return@LaunchedEffect
        }
        anchor.restoring = true
        try {
            state.scrollToItem(idx, anchor.offset)
            // 让这一轮的布局校正彻底落定，再重新接受用户滚动
            yield()
        } finally {
            anchor.restoring = false
        }
    }
    return state
}
