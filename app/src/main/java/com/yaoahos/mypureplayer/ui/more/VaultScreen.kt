package com.yaoahos.mypureplayer.ui.more

import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.ui.components.GlassTextField
import com.yaoahos.mypureplayer.ui.components.GlassButtonTone
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.flashClick
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.CloudRestoreMarks
import com.yaoahos.mypureplayer.data.CloudRestoreWatch
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.NaturalOrder
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.data.VaultEntry
import com.yaoahos.mypureplayer.data.VaultRepo
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.components.ActionDivider
import com.yaoahos.mypureplayer.ui.components.Alerts
import com.yaoahos.mypureplayer.ui.components.ActionRow
import com.yaoahos.mypureplayer.ui.components.AdaptiveSheet
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.ui.components.BitmapHolder
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.InfoRow
import com.yaoahos.mypureplayer.ui.components.ListSelection
import com.yaoahos.mypureplayer.ui.components.MediaSortDraft
import com.yaoahos.mypureplayer.ui.components.MediaSortDraftSaver
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.NoticeHost
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.PasswordEye
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.SelectionBadge
import com.yaoahos.mypureplayer.ui.components.SelectionMoreSheet
import com.yaoahos.mypureplayer.ui.components.SortLayoutSheet
import com.yaoahos.mypureplayer.ui.components.adaptiveMediaGridCells
import com.yaoahos.mypureplayer.ui.components.alertDialogGlassSurface
import com.yaoahos.mypureplayer.ui.components.appGlass
import com.yaoahos.mypureplayer.ui.components.appGlassSurface
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.listRowMinSize
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.ListRowThumbWidth
import com.yaoahos.mypureplayer.ui.components.ListRowThumbHeight
import com.yaoahos.mypureplayer.ui.components.ListRowVerticalPadding
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.roundedBitmap
import com.yaoahos.mypureplayer.ui.components.roundedBrush
import com.yaoahos.mypureplayer.ui.components.selectionCardOutline
import com.yaoahos.mypureplayer.ui.components.rememberRestoredGridState
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.yaoahos.mypureplayer.ui.openPlayer

/**
 * 保险箱。
 *
 * 交互与「本地视频」一致 —— 搜索、排列与排序、点击播放、长按菜单；
 * 内容一律按视频平铺，不再区分文件夹（整目录加入也拆成一条条视频），
 * 这样加入与还原都是同一条批处理路径，不会为了维持目录结构反复读写文件。
 *
 * 之前这里只有一行「锁图标 + 文件名 + 三个小按钮」：点整行没反应（只能点右侧那颗
 * 小小的播放键）、不能搜索、不能排序、不能长按，用户原话是
 * 「保险箱内的样式应该像本地视频一样，区别只是加密了」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(navController: NavHostController) {
    val scope = rememberCoroutineScope()
    val entries by Graph.vault.entries.collectAsStateWithLifecycle()
    val config by Graph.vault.config.collectAsStateWithLifecycle()
    val unlocked by Graph.vault.unlocked.collectAsStateWithLifecycle()
    // 保险箱进度单独存在 playback_marks.json（vault:<id>），历史页管不到；
    // 「清除播放进度」按选中有没有进度点亮，没进度时置灰，避免点了像没反应。
    val marks by Graph.progress.marks.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }

    // 保险箱内禁止截屏 / 录屏（FLAG_SECURE）：整个保险箱页面（含锁定态、解锁面板、
    // 列表与详情弹窗）都受保护，而不仅是播放保险箱视频那一个界面。是否开启由
    // 「更多」里的开关控制（默认开启），关闭后仅本页不设 FLAG_SECURE。
    // 播放页单独按「保险箱播放 + 该开关」判断，离开本页后由 VaultScreen 的
    // onDispose 清掉，互不残留。
    DisposableEffect(config.blockCapture) {
        val window = activity?.window
        if (config.blockCapture) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            // 离开保险箱：只清自己加的那一份；播放页/标题仍会按需重设
            if (config.blockCapture) window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    var setupOpen by remember { mutableStateOf(false) }
    // 打开对话框那一刻是否已经启用过：首次设置完要说"保险箱已启用"，
    // 说"密码已更新"会让第一次用的用户以为点了什么危险操作
    var setupWasEnabled by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    val appSettings by Graph.settings.settings.collectAsStateWithLifecycle(
        initialValue = Graph.settings.currentOrNull() ?: com.yaoahos.mypureplayer.data.AppSettings(),
    )
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var gridMode by rememberSaveable { mutableStateOf(appSettings.vaultGrid) }
    var sortName by rememberSaveable { mutableStateOf(appSettings.vaultSort) }
    var ascending by rememberSaveable { mutableStateOf(appSettings.vaultAscending) }
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    var sortDraft by rememberSaveable(stateSaver = MediaSortDraftSaver) { mutableStateOf<MediaSortDraft?>(null) }
    LaunchedEffect(appSettings.vaultGrid, appSettings.vaultSort, appSettings.vaultAscending) {
        gridMode = appSettings.vaultGrid
        sortName = appSettings.vaultSort
        ascending = appSettings.vaultAscending
    }
    // 列表滚动状态提升到页面作用域（2026-12-15）：
    // 原来它在内容分支里 `remember`，每次重组都新建一个，滚动位置也就无法在排序
    // 变化后主动复位 —— 用户切换排序时第一屏不是新顺序的开头。与回收站、本地页同语义。
    // 回顶只在确定时做（2026-12-17），取消按打开面板前的快照恢复。
    var sortScrollSnapshotVault by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    // 长按 = 选中 + 弹面板；关掉面板后点按其它条目继续加选。
    val selection = remember { ListSelection() }
    var infoEntry by remember { mutableStateOf<VaultEntry?>(null) }
    var restoreTarget by remember { mutableStateOf<List<VaultEntry>?>(null) }
    var deleteTarget by remember { mutableStateOf<List<VaultEntry>?>(null) }

    var disableConfirm by remember { mutableStateOf(false) }
    // 关闭保险箱 = 清掉门禁 + 把内容全部解密搬回原目录，属于不可逆操作。
    // 必须先在同一个对话框里验明身份（密码或指纹），不能只点一下「关闭」就执行。
    var disablePin by remember { mutableStateOf("") }
    var showDisablePin by remember { mutableStateOf(false) }
    var disableError by remember { mutableStateOf<String?>(null) }
    var disableBusy by remember { mutableStateOf(false) }
    // 修改密码前校验旧密码
    var oldPinCheck by remember { mutableStateOf(false) }
    var oldPinText by remember { mutableStateOf("") }
    var showOldPin by remember { mutableStateOf(false) }
    var oldPinError by remember { mutableStateOf<String?>(null) }
    var oldPinMissing by remember { mutableStateOf(false) }
    var oldPinBusy by remember { mutableStateOf(false) }
    // 「修改密码」刚验证过的原密码：改密码时要靠它解出原数据密钥再重包，
    // 否则新密码会绑到一把新密钥上，旧文件全部解不开。
    var verifiedOldPin by remember { mutableStateOf<String?>(null) }
    // 操作结果一律走顶部通用提示卡（Notice），不再在列表上方挂一行局部小字。
    // 解密播放、移出、关闭保险箱共用同一个进度弹窗：标题 / 当前文件（或第几个）/ 0~1 进度。
    // 三者都是「把整个文件解一遍」的长任务，用同一套信息顺序，用户不用重新适应。
    var progressTitle by remember { mutableStateOf<String?>(null) }
    var progressDetail by remember { mutableStateOf("") }
    var progressValue by remember { mutableStateOf(0f) }

    LaunchedEffect(Unit) { Graph.vault.load() }

    // 离开保险箱页的自动上锁已上移到常驻的 AppRoot（监听返回栈里 VAULT 是否消失）。
    // 这里曾监听本页 NavBackStackEntry 的 ON_DESTROY，但组合 dispose 时先执行的
    // removeObserver 会把 observer 摘掉，返回时收不到销毁事件 —— 实测「退出未锁」。
    // 切后台由 MainActivity.onStop 锁；工具栏的锁图标仍可手动立即上锁。

    val sortKey = remember(sortName) {
        runCatching { SortKey.valueOf(sortName) }.getOrDefault(SortKey.DATE)
    }

    // ------------------------------------------------------------ 数据整理
    // 全部按视频平铺：groupKey 只保留在数据里兼容旧条目，界面不再按它分组，
    // 加入 / 还原也不需要维护目录层级（用户 2026-12-09 要求，整夹操作太慢）。
    val filtered = remember(entries, query, sortKey, ascending) {
        val base = entries.filter { e ->
            query.isBlank() ||
                e.title.contains(query, ignoreCase = true) ||
                e.fileName.contains(query, ignoreCase = true) ||
                e.originalFolderName.contains(query, ignoreCase = true)
        }
        val comparator: Comparator<VaultEntry> = when (sortKey) {
            SortKey.NAME -> compareBy(NaturalOrder) { it.title }
            // 保险箱的「日期」排序按**文件修改日期**，不按隐藏日期
            // （2026-12-15 用户要求）。理由：日期排序在本应用的口径一直是
            // 「影片本身的日期」（本地列表也按 dateTaken/dateModified），
            // 而隐藏是一个操作动作 —— 按它排，用户看到的顺序与自己认知的
            // 「这片子新旧」无关。隐藏日期仍在详情里可见（「隐藏时间」）。
            // 旧条目可能没记 originalModified（0），这时退回隐藏日期，
            // 避免它们全部挤到列表末尾。
            SortKey.DATE -> compareBy { it.originalModified.takeIf { t -> t > 0L } ?: it.addedAt }
            SortKey.DURATION -> compareBy { it.durationMs }
            SortKey.SIZE -> compareBy { it.sizeBytes }
        }
        base.sortedWith(if (ascending) comparator else comparator.reversed())
    }
    val filteredKeys = remember(filtered) { filtered.map { it.id.toString() } }
    val vaultGridState = rememberRestoredGridState(filteredKeys, filteredKeys.isNotEmpty())
    val selectedEntries = remember(entries, selection.ids) {
        entries.filter { selection.contains("v:${it.id}") }
    }
    val selectedCount = selectedEntries.size
    val hasProgress = remember(selectedEntries, marks) {
        val keys = selectedEntries.mapTo(HashSet()) {
            com.yaoahos.mypureplayer.data.PlaybackProgressRepo.vaultKey(it.id)
        }
        marks.any { it.key in keys && it.positionMs > 0L }
    }

    // 注意：这里不能再根据「选中数归零」自动退出选择态。
    // 取消全选后 selectedCount == 0 是合法状态，顶栏应保持「已选择 0 项」+ X。

    // 返回键只负责退出多选：内容已平铺，没有文件夹层级需要逐层退回。
    BackHandler(enabled = selection.active && infoEntry == null) { selection.exit() }

    // 搜索框打开时返回键先收搜索框，再退出页面。
    // 写在上面那条之后，保证同时启用时它先拿到事件。
    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    /**
     * 进度写入按 1% 节流。
     *
     * Crypto 的回调是每 256KB 一次，1GB 文件就是四千多次；每次都写状态会让整页重组，
     * 反而拖慢解密本身。每次操作新建一个，闭包里各自记上次的百分比。
     */
    fun progressReporter(): (Float) -> Unit {
        var lastPercent = -1
        return { raw ->
            val value = raw.coerceIn(0f, 1f)
            val percent = (value * 100).toInt()
            if (percent != lastPercent) {
                lastPercent = percent
                progressValue = value
            }
        }
    }

    /**
     * 页面上的写操作协程统一从这里起。
     *
     * 解密/移出/关闭保险箱都是「先动文件、后写索引」，中途抛出的异常一旦逃到页面协程，
     * 用户看到的就是闪退 —— 而且此时文件往往已经处理完了，失败提示反而更准确。
     * 出错时顺手收起进度弹窗，否则一个不会往前走的进度条会一直盖在屏幕上。
     * 取消信号原样抛出：那是页面退出的正常流程。
     */
    fun launchUi(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                progressTitle = null
                // 失败走弹窗（阻断性结果），不能只给一条轻量顶部提示。
                Alerts.error(
                    t.message?.takeIf { it.isNotBlank() } ?: "操作失败，请重试",
                    Alerts.Title.OPERATION,
                )
            }
        }
    }

    fun play(entry: VaultEntry) {
        launchUi {
            // MV4（1.0.5 起）可以边读边解：不用先解密一份完整副本，
            // 也就没有「点开等几十秒」和「磁盘空间不够播不了」这两个问题。
            // 只有老文件（MV3 整体 CBC）还需要走下面的整体解密。
            // 保险箱播放用当前列表顺序构造临时队列（仍不污染「正在播放」），
            // 这样「上一曲 / 下一曲」与播完连播、退出都按真实顺序生效。
            // 仅 MV3 老密文需要整体解密，退化为单条目播放。
            val queue = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val playable = filtered.filter { Graph.vault.isRandomAccessible(it) }
                val idx = playable.indexOfFirst { it.id == entry.id }
                if (idx >= 0) {
                    idx to playable.map { Graph.vault.entryToVideoItem(it, Graph.vault.fileOf(it)) }
                } else {
                    null
                }
            }
            if (queue != null) {
                Playback.play(queue.second, queue.first, ephemeral = true)
                navController.openPlayer()
                return@launchUi
            }
            progressTitle = if (Graph.vault.isPlainStored(entry)) "正在移入" else "正在解密"
            progressDetail = entry.fileName
            progressValue = 0f
            val report = progressReporter()
            val file = Graph.vault.preparePlayback(entry) { p -> report(p) }
            progressTitle = null
            if (file != null) {
                val item = Graph.vault.entryToVideoItem(entry, file)
                Playback.play(listOf(item), 0, ephemeral = true)
                navController.openPlayer()
            } else {
                // 分两种：文件没了 / 密钥对不上。以前统一写"文件可能已损坏"，
                // 用户既不知道能不能救，也不知道该找谁 —— 现在按真实原因说话。
                // 这是「点了没打开」，属于被阻断的操作，走弹窗。
                Alerts.error(
                    Graph.vault.lastPlaybackError ?: if (Graph.vault.isPlainStored(entry))
                        "无法打开，文件可能已损坏" else "解密失败，文件可能已损坏",
                    Alerts.Title.PLAYBACK,
                )
            }
        }
    }

    fun restoreEntries(targets: List<VaultEntry>) {
        launchUi {
            var ok = 0
            val failed = mutableListOf<String>()
            val total = targets.size.coerceAtLeast(1)
            val report = progressReporter()
            // **还原时的三种情形**（2026-12-15 用户要求，与回收站同一口径）。
            //
            // 先看原路径上现在有没有同名同大的文件：
            //  ① 没有（系统相册还没恢复）→ 正常还原，摘标记；
            //  ② 有（系统相册已经恢复）→ 原位置已有一份，没必要再放一份进去：
            //     彻底删掉保险箱里这条，只保留原位置那份，并摘标记；
            //  ③ 同时发生 → 无法预判，还原后做一次事后收敛（见循环之后的处理）。
            //
            // 判据统一为「同名 + 大小相差 ≤ 4KB」；对不上就不动，
            // 那可能是用户自己后来放的同名文件。
            val alreadyThere = targets.filter { entry ->
                val live = java.io.File(entry.originalPath)
                live.isFile && entry.sizeBytes > 0L &&
                    kotlin.math.abs(live.length() - entry.sizeBytes) <= 4_096L
            }
            if (alreadyThere.isNotEmpty()) {
                // ② 情形：原位置已有一份，删掉保险箱里这条
                Graph.vault.deletePermanently(alreadyThere)
                alreadyThere.forEach { entry ->
                    val path = entry.originalPath
                    if (path.isNotBlank() && CloudRestoreMarks.isMarked(path)) {
                        CloudRestoreMarks.clear(context, path)
                    }
                }
            }
            // **还原前先暂停这些路径的待观察条目**（2026-12-15，与回收站同一原因）：
            // 隐藏保存的还原是把文件从 .vault 移回原路径，随后触发的本地扫描会把
            // 这次写入误认为「系统相册写回」，在恢复后重新打上标记。
            // 成功后删除条目，失败则重新放开观察。
            val watchedPaths = targets.map { it.originalPath }.filter { it.isNotBlank() }
            CloudRestoreWatch.suspendWatch(context, watchedPaths)
            val succeededPaths = alreadyThere.map { it.originalPath }
                .filter { it.isNotBlank() }.toMutableList()
            val failedPaths = mutableListOf<String>()
            val remaining = targets - alreadyThere.toSet()
            val handledAlready = alreadyThere.size
            ok += handledAlready
            try {
                remaining.forEachIndexed { index, entry ->
                    progressTitle = "正在还原视频"
                    progressDetail = if (targets.size > 1) {
                        "第 ${index + 1}/${targets.size} 个 · ${entry.fileName}"
                    } else {
                        entry.fileName
                    }
                    report(index.toFloat() / total)
                    // 批量移出推迟扫描：循环结束后统一扫一次，避免逐条 IPC 卡住界面
                    Graph.vault.restore(
                        entry = entry,
                        onProgress = { p -> report(((index + p) / total).coerceIn(0f, 1f)) },
                        deferScan = targets.size > 1,
                    ).fold(
                        onSuccess = {
                            ok++
                            // 还原成功才摘标记：文件已回到原路径，重复不再成立。
                            // 失败的原样不动，标记必须继续挂着。
                            val path = entry.originalPath
                            if (path.isNotBlank()) succeededPaths += path
                            if (path.isNotBlank() && CloudRestoreMarks.isMarked(path)) {
                                CloudRestoreMarks.clear(context, path)
                            }
                        },
                        onFailure = {
                            failed += it.message ?: entry.fileName
                            if (entry.originalPath.isNotBlank()) failedPaths += entry.originalPath
                        },
                    )
                }
            } finally {
                progressTitle = null
            }
            Graph.local.scan(silent = true)
            // 成功（含原位置已有一份）的删除待观察条目；失败的重新放开观察：
            // 成功的已经主动放回原路径，之后扫描再看到文件只可能是本次还原的产物。
            if (succeededPaths.isNotEmpty()) {
                CloudRestoreWatch.completeWatch(context, succeededPaths)
            }
            if (failedPaths.isNotEmpty()) CloudRestoreWatch.resumeWatch(context, failedPaths)
            when {
                failed.isEmpty() && targets.size == 1 ->
                    Notice.success("已还原：${targets.first().fileName}")
                failed.isEmpty() -> Notice.success("已还原 $ok 个视频")
                else -> Notice.warn("已还原 $ok 个，${failed.size} 个失败：${failed.first()}")
            }
            selection.exit()
        }
    }

    fun requestRestore() {
        if (selectedEntries.isNotEmpty()) restoreTarget = selectedEntries.toList()
    }

    fun requestDelete() {
        if (selectedEntries.isNotEmpty()) deleteTarget = selectedEntries.toList()
    }

    Scaffold(
        // 透明容器：背景由根部的常驻玻璃层统一绘制，内部页面与底栏页共用同一张底
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 页面级不透明背景：转场时遮住下面那一页，避免残影
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        // 与 MainScaffold 统一 inset 基准：本地文件夹内部与保险箱/网络文件夹
        // 最后一行距底一致（Scaffold 不再额外扣一次手势条）。
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            PageTopBar(
                title = if (selection.active) "已选择 $selectedCount 项" else "保险箱",
                subtitle = when {
                    selection.active -> null
                    !config.enabled -> "尚未设置密码"
                    !unlocked -> "已锁定"
                    entries.isEmpty() -> "已解锁 · 暂无内容"
                    else -> "共 ${entries.size} 个视频 · " + Formats.formatSize(Graph.vault.totalSize())
                },
                onBack = {
                    if (selection.active) selection.exit() else navController.popBackStack()
                },
                backIcon = if (selection.active) Icons.Rounded.Close else null,
                backLabel = if (selection.active) "退出选择" else "返回",
                actions = {
                    if (selection.active) {
                        val allKeys = filtered.map { "v:${it.id}" }
                        val allSelected = allKeys.isNotEmpty() && selectedCount == allKeys.size
                        GlassIconButton(onClick = {
                            if (allSelected) {
                                // 取消全选只清勾选项，保留选择态
                                selection.clear()
                            } else {
                                selection.replaceAll(allKeys)
                            }
                        }) {
                            Icon(
                                // 全选/取消全选用不同图形（2026-12-12 用户要求）
                                if (allSelected) Icons.Filled.CheckBox else Icons.Outlined.SelectAll,
                                contentDescription = if (allSelected) "取消全选" else "全选",

                                tint = if (allSelected) MaterialTheme.colorScheme.primary

                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    } else if (config.enabled && unlocked) {
                        // 没有条目时搜索与排序都没有对象，右上角只保留「更多」里的设置项。
                        if (entries.isNotEmpty()) {
                            GlassIconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                                Icon(Icons.Rounded.Search, contentDescription = "搜索")
                            }
                            GlassIconButton(onClick = {
                                sortDraft = MediaSortDraft(gridMode, sortName, ascending)
                                sortScrollSnapshotVault = vaultGridState.firstVisibleItemIndex to
                                    vaultGridState.firstVisibleItemScrollOffset
                                sortSheetOpen = true
                            }) {
                                Icon(Icons.Rounded.Tune, contentDescription = "排列与排序")
                            }
                        }
                        // 不再提供「立即锁定」按钮：退出保险箱页（或切后台）已由 AppNav / MainActivity 自动锁定
                        Box {
                            GlassIconButton(onClick = { menuOpen = true }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "更多")
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(if (config.blockCapture) "允许截屏" else "禁止截屏") },
                                    onClick = {
                                        menuOpen = false
                                        val next = !config.blockCapture
                                        scope.launch {
                                            val ok = Graph.vault.setBlockCapture(next)
                                            when {
                                                !ok -> Notice.error("设置失败，请重试")
                                                next -> Notice.success("已禁止在保险箱内截屏")
                                                else -> Notice.success("已允许在保险箱内截屏")
                                            }
                                        }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("修改密码") },
                                    onClick = {
                                        menuOpen = false
                                        oldPinText = ""
                                        oldPinError = null
                                        oldPinCheck = true
                                    },
                                )
                                DropdownMenuItem(
                                    // 文案必须写「点下去会发生什么」，并且一行能读完
                                    text = { Text(if (config.biometric) "关闭指纹" else "开启指纹") },
                                    onClick = {
                                        menuOpen = false
                                        if (config.biometric) {
                                            // 关闭指纹直接生效，无需验证
                                            scope.launch {
                                                val ok = Graph.vault.setBiometric(false)
                                                if (ok) Notice.success("已关闭指纹") else Notice.error("关闭失败，请重试")
                                            }
                                        } else {
                                            val act = activity
                                            if (act == null || !VaultBiometric.available(context)) {
                                                Notice.error("当前设备未录入指纹，无法开启指纹")
                                            } else {
                                                // 用生物密钥的加密 Cipher 走一次认证：
                                                // 认证成功后系统才放行该密钥，才能封装数据密钥。
                                                VaultBiometric.enroll(
                                                    act,
                                                    onAuthed = { cipher ->
                                                        scope.launch {
                                                            val ok = Graph.vault.setBiometricWithCipher(cipher)
                                                            if (ok) Notice.success("已开启指纹") else Notice.error("开启失败，请重试")
                                                        }
                                                    },
                                                    // 取消返回空串：不要把它当成一条提示显示出来
                                                    onError = { if (it.isNotBlank()) Notice.error(it) },
                                                )
                                            }
                                        }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("关闭保险箱") },
                                    onClick = { menuOpen = false; disableConfirm = true },
                                )
                            }
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (selection.active) {
                val single = selectedCount == 1
                val canAct = selectedCount > 0
                val soloVideo = selectedEntries.singleOrNull()
                SelectionActionBar(
                    actions = listOf(
                        SelectionAction(Icons.Rounded.PlayArrow, "播放", enabled = canAct && single) {
                            soloVideo?.let { play(it) }
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.Info, "详情", enabled = canAct && single) {
                            soloVideo?.let { infoEntry = it }
                        },
                        // 「还原」在第三格；彻底删除不可撤销，收进「更多」
                        SelectionAction(Icons.Rounded.Restore, "还原", enabled = canAct) { requestRestore() },
                        SelectionAction(Icons.Rounded.DeleteForever, "彻底删除", enabled = canAct, danger = true) {
                            requestDelete()
                        },
                        // 进度在独立的 playback_marks.json，历史页管不到，只能在这里清
                        SelectionAction(
                            // 与「还原」的 Restore 图标区分开：扫帚只清记录、不动视频
                            Icons.Rounded.DeleteSweep,
                            "清除播放进度",
                            enabled = hasProgress,
                        ) {
                            val keys = selectedEntries.map {
                                com.yaoahos.mypureplayer.data.PlaybackProgressRepo.vaultKey(it.id)
                            }
                            // 保险箱进度由播放轮询写独立表；不挡住就会清完又冒出来
                            com.yaoahos.mypureplayer.playback.Playback.suppressProgressRewrite(keys)
                            scope.launch { Graph.progress.dropAll(keys) }
                            Notice.success("已清除 ${keys.size} 个视频的播放进度")
                            selection.exit()
                        },
                    ),
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp),
                    forceMore = true,
                )
            }
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when {
                !config.enabled -> EmptyState(
                    icon = Icons.Rounded.Shield,
                    title = "保险箱未启用",
                    actionLabel = "设置密码",
                    onAction = {
                        setupWasEnabled = config.enabled
                        verifiedOldPin = null
                        setupOpen = true
                    },
                )

                !unlocked -> VaultUnlockPanel(config = config, onUnlocked = {})

                entries.isEmpty() -> EmptyState(
                    icon = Icons.Rounded.LockOpen,
                    title = "保险箱是空的",
                )

                else -> Column(Modifier.fillMaxSize()) {
                    if (searchOpen) {
                        SearchField(
                            query = query,
                            onQueryChange = { query = it },
                            onClose = { searchOpen = false; query = "" },
                            placeholder = "搜索保险箱内的视频",
                        )
                    }
                    // 搜到 0 条也要把搜索框留在原地。
                    //
                    // 以前这个空态是外层 when 的一个分支：一旦没有匹配，整块内容被它
                    // 顶掉，搜索框跟着消失、关键词却还在 —— 用户只看到「没有匹配的内容」，
                    // 想改关键词只能按返回键，而返回键又把整个搜索撤了。
                    // 列表状态已提升到页面作用域（见上方 vaultGridState），这里直接用，
                    // 不再在分支里新建，否则每次重组滚动位置都会丢。
                    if (filtered.isEmpty()) {
                        val searching = query.isNotBlank()
                        EmptyState(
                            icon = if (searching) Icons.Rounded.Search else Icons.Rounded.LockOpen,
                            title = if (searching) "没有匹配的内容" else "保险箱是空的",
                        )
                    } else if (gridMode) {
                        LazyVerticalGrid(
                            columns = adaptiveMediaGridCells(),
                            state = vaultGridState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = PageMetrics.HPad,
                                end = PageMetrics.HPad,
                                top = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentTopGap,
                                bottom = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentBottomGap,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(filtered, key = { it.id }) { entry ->
                                val videoKey = "v:${entry.id}"
                                VaultGridCard(
                                    entry = entry,
                                    onClick = {
                                        if (selection.active) selection.toggle(videoKey)
                                        else flashClick { play(entry) }
                                    },
                                    onLongClick = {
                                        // 长按只进入选择态，不弹更多面板
                                        selection.enter(videoKey)
                                    },
                                    selected = selection.contains(videoKey),
                                    selecting = selection.active,
                                )
                            }
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = listRowColumns(),
                            state = vaultGridState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = PageMetrics.HPad,
                                end = PageMetrics.HPad,
                                top = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentTopGap,
                                bottom = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentBottomGap,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(filtered, key = { it.id }) { entry ->
                                val videoKey = "v:${entry.id}"
                                VaultListRow(
                                    entry = entry,
                                    onClick = {
                                        if (selection.active) selection.toggle(videoKey)
                                        else flashClick { play(entry) }
                                    },
                                    onLongClick = {
                                        // 长按只进入选择态，不弹更多面板
                                        selection.enter(videoKey)
                                    },
                                    selected = selection.contains(videoKey),
                                    selecting = selection.active,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    infoEntry?.let { entry ->
        VaultInfoDialog(entry = entry, onDismiss = { infoEntry = null })
    }

    // ------------------------------------------------------------ 对话框
    if (oldPinCheck) {
        AlertDialog(
            shape = RoundedCornerShape(26.dp),
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.alertDialogGlassSurface(),
            tonalElevation = 0.dp,
            onDismissRequest = {
                oldPinCheck = false
                oldPinText = ""
                oldPinError = null
                oldPinMissing = false
            },
            title = { Text("验证当前密码") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    // AlertDialog 是独立窗口：根部 NoticeOverlay 会被盖住，这里挂同一个宿主
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .animateContentSize(tween(180, easing = FastOutSlowInEasing)),
                        contentAlignment = Alignment.TopCenter,
                    ) { NoticeHost(priority = 1) }
                    Text(
                        "修改密码前，请先输入当前密码确认身份。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    GlassTextField(
                        value = oldPinText,
                        onValueChange = {
                            oldPinText = Graph.vault.normalizePin(it)
                            oldPinError = null
                            if (it.isNotBlank()) oldPinMissing = false
                        },
                        label = "当前密码",
                        isError = oldPinError != null || (oldPinMissing && oldPinText.isBlank()),
                        visualTransformation = if (showOldPin) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = { PasswordEye(showOldPin) { showOldPin = !showOldPin } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    oldPinError?.let { err ->
                        Text(
                            err,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            },
            confirmButton = {
                GlassDialogButton(
                    onClick = {
                        if (oldPinBusy) return@GlassDialogButton
                        if (oldPinText.isBlank()) {
                            oldPinMissing = true
                            Notice.error("请填写：当前密码")
                            return@GlassDialogButton
                        }
                        oldPinMissing = false
                        oldPinBusy = true
                        scope.launch {
                            val ok = runCatching { Graph.vault.verifyPin(oldPinText) }.getOrDefault(false)
                            oldPinBusy = false
                            if (ok) {
                                verifiedOldPin = oldPinText
                                oldPinCheck = false
                                oldPinText = ""
                                oldPinError = null
                                setupWasEnabled = config.enabled
                                setupOpen = true
                            } else {
                                oldPinError = "密码错误"
                                Graph.vault.vibrateWrongPin(context)
                            }
                        }
                    },
                tone = GlassButtonTone.Accent,
                ) { Text(if (oldPinBusy) "验证中…" else "确定") }
            },
            dismissButton = {
                GlassDialogButton(onClick = {
                    oldPinCheck = false
                    oldPinText = ""
                    oldPinError = null
                }) { Text("取消") }
            },
        )
    }

    if (setupOpen) {
        VaultSetupDialog(
            onDismiss = { setupOpen = false; verifiedOldPin = null },
            onDone = {
                setupOpen = false
                verifiedOldPin = null
                Notice.success(if (setupWasEnabled) "密码已更新" else "保险箱已启用")
            },
            currentPin = verifiedOldPin,
        )
    }

    restoreTarget?.let { targets ->
        AlertDialog(
            shape = RoundedCornerShape(26.dp),
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.alertDialogGlassSurface(),
            tonalElevation = 0.dp,
            onDismissRequest = { restoreTarget = null },
            title = { Text("还原到原文件夹") },
            text = {
                Text(
                    if (targets.size == 1) {
                        "是否将「${targets.first().fileName}」还原到原文件夹？还原后会重新出现在本地视频列表中。"
                    } else {
                        "是否将选中的 ${targets.size} 个视频还原到各自原来的文件夹？"
                    },
                )
            },
            confirmButton = {
                GlassDialogButton(onClick = {
                    restoreTarget = null
                    restoreEntries(targets)
                }, tone = GlassButtonTone.Danger) { Text("确定") }
            },
            dismissButton = { GlassDialogButton(onClick = { restoreTarget = null }) { Text("取消") } },
        )
    }

    deleteTarget?.let { targets ->
        AlertDialog(
            shape = RoundedCornerShape(26.dp),
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.alertDialogGlassSurface(),
            tonalElevation = 0.dp,
            onDismissRequest = { deleteTarget = null },
            title = { Text("彻底删除") },
            text = {
                Text(
                    if (targets.size == 1) {
                        "是否永久删除「${targets.first().fileName}」？无法恢复。"
                    } else {
                        "是否永久删除选中的 ${targets.size} 个视频？无法恢复。"
                    },
                )
            },
            confirmButton = {
                GlassDialogButton(onClick = {
                    deleteTarget = null
                    launchUi {
                        Graph.vault.deletePermanently(targets)
                        Notice.success(
                            if (targets.size == 1) "已删除" else "已删除 ${targets.size} 个视频",
                        )
                        selection.exit()
                    }
                }, tone = GlassButtonTone.Danger) { Text("确定") }
            },
            dismissButton = { GlassDialogButton(onClick = { deleteTarget = null }) { Text("取消") } },
        )
    }

    if (disableConfirm) {
        fun closeVault() {
            if (disableBusy) return
            disableBusy = true
            // 确认框立刻收起，换成进度弹窗：关闭保险箱要逐个解密，几十秒里停在
            // 一个带密码框的对话框上，既看不出进展，也分不清到底点没点动。
            disableConfirm = false
            disablePin = ""
            disableError = null
            val all = entries
            launchUi {
                progressTitle = "正在还原视频"
                progressDetail = if (all.isEmpty()) "没有需要还原的视频" else "共 ${all.size} 个视频"
                progressValue = 0f
                val report = progressReporter()
                try {
                    val result = Graph.vault.disable { index, total, p ->
                        all.getOrNull(index)?.let { entry ->
                            val detail = if (total > 1) {
                                "第 ${index + 1}/$total 个 · ${entry.fileName}"
                            } else {
                                entry.fileName
                            }
                            if (progressDetail != detail) progressDetail = detail
                        }
                        report(((index + p) / total.coerceAtLeast(1)).coerceIn(0f, 1f))
                    }
                    Graph.local.scan(silent = true)
                    // 关闭成功以配置里门禁已被清掉为准；失败时 result.message 写清原因（门禁仍保留）
                    val closed = !Graph.vault.config.value.enabled
                    if (closed) Notice.success(result.message) else Notice.error(result.message)
                } finally {
                    progressTitle = null
                    disableBusy = false
                }
            }
        }
        fun dismissDialog() {
            if (disableBusy) return
            disableConfirm = false
            disablePin = ""
            disableError = null
        }

        // 开启了指纹就先用指纹：用户提的是「关闭保险箱时默认不是使用指纹」。
        // 与解锁页同一套规则：只自动弹一次，取消后仍可手动点「用指纹确认」。
        val canBio = config.biometric && activity != null && VaultBiometric.available(context)
        LaunchedEffect(disableConfirm, canBio) {
            if (!canBio || activity == null) return@LaunchedEffect
            VaultBiometric.authenticate(
                activity,
                onSuccess = { closeVault() },
                onError = { if (it.isNotBlank()) disableError = it },
            )
        }

        AlertDialog(
            shape = RoundedCornerShape(26.dp),
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.alertDialogGlassSurface(),
            tonalElevation = 0.dp,
            onDismissRequest = { dismissDialog() },
            title = { Text("关闭保险箱") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "是否关闭保险箱？保险箱里的 ${entries.size} 个视频会被放回原文件夹，" +
                            "密码与指纹设置一并清除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        if (config.biometric) "验证指纹确认身份，也可以输入密码：" else "输入密码确认身份：",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Spacer(Modifier.height(8.dp))
                    GlassTextField(
                        value = disablePin,
                        // 与设置/解锁同一套归一：全角数字转半角
                        onValueChange = { disablePin = Graph.vault.normalizePin(it); disableError = null },
                        label = "密码",
                        isError = disableError != null,
                        visualTransformation = if (showDisablePin) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (config.biometric) {
                                    val act = activity
                                    GlassIconButton(
                                        enabled = act != null && !disableBusy,
                                        onClick = {
                                            if (act == null) return@GlassIconButton
                                            if (!VaultBiometric.available(context)) {
                                                disableError = "当前设备未录入指纹，请改用密码"
                                                return@GlassIconButton
                                            }
                                            VaultBiometric.authenticate(
                                                act,
                                                onSuccess = { closeVault() },
                                                onError = { if (it.isNotBlank()) disableError = it },
                                            )
                                        },
                                    ) {
                                        Icon(Icons.Rounded.Fingerprint, contentDescription = "用指纹确认")
                                    }
                                }
                                PasswordEye(showDisablePin) { showDisablePin = !showDisablePin }
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    disableError?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            },
            confirmButton = {
                GlassDialogButton(
                    // 下限与设置页一致（4 位）。之前写死 6，设了 4 位密码的用户
                    // 永远点不亮「关闭」，看起来就是「保险箱关不掉」。
                    enabled = disablePin.length in VaultRepo.MIN_PIN..VaultRepo.MAX_PIN && !disableBusy,
                    onClick = {
                        disableBusy = true
                        scope.launch {
                            val ok = runCatching { Graph.vault.verifyPin(disablePin) }
                                .getOrDefault(false)
                            disableBusy = false
                            if (ok) {
                                closeVault()
                            } else {
                                disablePin = ""
                                disableError = "密码错误"
                                Graph.vault.vibrateWrongPin(context)
                            }
                        }
                    },
                tone = GlassButtonTone.Danger,
                ) { Text(if (disableBusy) "处理中…" else "确定") }
            },
            dismissButton = {
                GlassDialogButton(onClick = { dismissDialog() }, enabled = !disableBusy) { Text("取消") }
            },
        )
    }

    progressTitle?.let { title ->
        AlertDialog(
            shape = RoundedCornerShape(26.dp),
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.alertDialogGlassSurface(),
            tonalElevation = 0.dp,
            onDismissRequest = {},
            title = { Text(title) },
            text = {
                Column {
                    if (progressDetail.isNotBlank()) {
                        Text(
                            progressDetail,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    com.yaoahos.mypureplayer.ui.components.WatchProgressBar(
                        progress = { progressValue },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "${(progressValue * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {},
        )
    }

    // 排序面板取消后还原滚动位置：必须等回滚的排序重组提交后再滚。
    // 原来在 onDismiss 里直接 scrollToItem(index, offset)，那时列表还是预览的
    // 新排序、回滚尚未生效，index 指向的是错的 item —— 就是"经常还原不准"的根因。
    var sortRestoreToken by remember { mutableStateOf(0) }
    LaunchedEffect(sortRestoreToken) {
        if (sortRestoreToken == 0) return@LaunchedEffect
        val (index, offset) = sortScrollSnapshotVault ?: return@LaunchedEffect
        vaultGridState.scrollToItem(index, offset)
        sortScrollSnapshotVault = null
    }

    if (sortSheetOpen) {
        SortLayoutSheet(
            onDismiss = {
                // 取消回滚到打开面板时的快照；确定时 onApply 已先清空 sortDraft
                sortDraft?.let { draft ->
                    gridMode = draft.grid
                    sortName = draft.key
                    ascending = draft.ascending
                }
                // 只请求还原，真正滚动交给上面的 LaunchedEffect，待回滚重组后执行。
                if (sortScrollSnapshotVault != null) sortRestoreToken++
                sortDraft = null
                sortSheetOpen = false
            },
            initialGrid = gridMode,
            initialSort = sortKey,
            initialAscending = ascending,
            entries = listOf(SortKey.NAME, SortKey.DATE, SortKey.DURATION, SortKey.SIZE),
            onPreview = { grid, key, asc ->
                gridMode = grid
                sortName = key.name
                ascending = asc
                // 全站统一：预览即跳页首；取消时按 sortScrollSnapshotVault 还原位置。
                scope.launch { vaultGridState.scrollToItem(0) }
            },
            onApply = { grid, key, asc ->
                gridMode = grid
                sortName = key.name
                ascending = asc
                sortDraft = null
                sortScrollSnapshotVault = null
                scope.launch {
                    vaultGridState.scrollToItem(0)
                    Graph.settings.setVaultLayout(grid, key.name, asc)
                }
            },
        )
    }
}

// ---------------------------------------------------------------- 数据模型

// ---------------------------------------------------------------- 列表卡片

/**
 * 保险箱视频卡（网格）。
 *
 * 尺寸、间距、标题行高都与 [com.yaoahos.mypureplayer.ui.components.VideoGridCard] 一致。
 * 缩略图优先用加入保险箱前随条目带进来的封面；没有才退回锁牌，不为预览去解密密文。
 */
/** 保险箱进度条：进度存在 playback_marks.json（vault:<id>），不在历史里 */
@Composable
private fun vaultProgressRatio(entry: VaultEntry): Float {
    val marks by Graph.progress.marks.collectAsStateWithLifecycle()
    val mark = marks.firstOrNull {
        it.key == com.yaoahos.mypureplayer.data.PlaybackProgressRepo.vaultKey(entry.id)
    }
    val position = mark?.positionMs ?: 0L
    val total = mark?.durationMs?.takeIf { it > 0L } ?: entry.durationMs
    return if (total > 0L && position > 0L) {
        (position.toFloat() / total).coerceIn(0f, 1f)
    } else 0f
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun VaultGridCard(
    entry: VaultEntry,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 100.dp
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .selectionCardOutline(pressed = pressed, selected = selected, selecting = selecting)
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                    onClickLabel = if (selecting) "选中/取消选择" else "播放",
                    onLongClick = onLongClick,
                    onLongClickLabel = "更多操作",
                    role = Role.Button,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                // 与普通网格卡一致：图片上两角跟着卡片圆角，下两角保持直角接标题区。
                // 这里原来用默认 radius=0，直角图片盖在圆角卡片上，四边出现两层轮廓。
                VaultArtwork(
                    entry = entry,
                    iconSize = 34.dp,
                    radius = PageMetrics.CardRadius,
                    topOnly = true,
                )
                SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // 与本地网格卡一致：显示 title（不含扩展名），而非 fileName
                Text(
                    text = entry.title.ifBlank { entry.fileName },
                    style = if (compact) {
                        MaterialTheme.typography.labelMedium
                    } else {
                        MaterialTheme.typography.titleSmall
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().height(18.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    // 网格卡只显示时长（与本地网格同一规则）
                    text = vaultMeta(entry, withSize = false),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val ratio = vaultProgressRatio(entry)
                if (ratio > 0f) {
                    Spacer(Modifier.height(3.dp))
                    com.yaoahos.mypureplayer.ui.components.WatchProgressBar(
                        progress = { ratio },
                        modifier = Modifier.fillMaxWidth(0.86f).height(3.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                    )
                }
            }
        }
    }
}

/** 保险箱视频行（列表） */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun VaultListRow(
    entry: VaultEntry,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectionCardOutline(pressed = pressed, selected = selected, selecting = selecting)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onClickLabel = if (selecting) "选中/取消选择" else "播放",
                onLongClick = onLongClick,
                onLongClickLabel = "更多操作",
                role = Role.Button,
            )
            .padding(horizontal = 10.dp, vertical = ListRowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = ListRowThumbWidth, height = ListRowThumbHeight)) {
            // 占位图标跟着图位一起放大（132×76 配 32dp；原来图位是 112×63、配 26dp）
            VaultArtwork(entry = entry, iconSize = 32.dp, radius = 14.dp)
            SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(4.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            // 用 title 而不是 fileName：本地列表显示的也是 title（不含扩展名）。
            // 原来这里直接放 fileName，同一部片子在保险箱里多一段 `.mp4`，
            // 与用户要求的「与本地保持一致」不符。
            Text(
                text = entry.title.ifBlank { entry.fileName },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = vaultMeta(entry),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val ratio = vaultProgressRatio(entry)
            if (ratio > 0f) {
                Spacer(Modifier.height(3.dp))
                com.yaoahos.mypureplayer.ui.components.WatchProgressBar(
                    progress = { ratio },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                )
            }
        }
    }
}

/** 加密内容的占位牌：有随条目带进来的缩略图就铺满，否则退回同族薄纱 + 锁图标 */
@Composable
private fun VaultArtwork(
    entry: VaultEntry,
    iconSize: androidx.compose.ui.unit.Dp,
    radius: androidx.compose.ui.unit.Dp = 0.dp,
    topOnly: Boolean = false,
) {
    val context = LocalContext.current
    // 以密文名为 key：条目在保险箱里不会变；移出时这张图也会跟着搬回本地路径
    val thumb by produceState<BitmapHolder?>(initialValue = null, entry.storedName) {
        value = Thumbnails.vaultThumb(context, entry.storedName)?.let { BitmapHolder(it) }
    }
    val holder = thumb
    if (holder != null) {
        // 与本地/SMB 缩略图同一条路：位图当 Shader 铺进圆角，不建离屏图层
        Box(Modifier.fillMaxSize().roundedBitmap(holder.bitmap, radius, topOnly))
        return
    }
    val glass = appGlass()
    val brush = remember(glass.tintSoft) {
        Brush.verticalGradient(
            listOf(glass.tintSoft.copy(alpha = 0.20f), glass.tintSoft.copy(alpha = 0.06f)),
        )
    }
    Box(
        Modifier
            .fillMaxSize()
            .roundedBrush(brush, radius, topOnly),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Lock,
            contentDescription = "已保护",
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.70f),
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * 元信息文案。
 *
 * 宫格宽度只有 150dp 上下，塞「大小 · 时长 · 日期」三段会被省略号切成
 * "30.2 KB · …"，等于什么都没说 —— 与本地页宫格保持一致：只留时长
 * （没有时长才退回大小），列表行空间足够，才把三段都写全。
 */
/**
 * 保险箱卡片副标题：**与本地视频完全一致**（时长 · 大小）。
 *
 * 2026-12-15 用户要求「回收站和保险箱中视频显示信息跟本地保持一致，无论是网格
 * 还是列表，信息顺序也一样」。原来这里多挂了「· MM-dd」的加入日期，
 * 导致同一屏里保险箱卡比本地卡多一项、顺序也不一致。
 *
 * 加入日期（现称「隐藏时间」）是**详情**层面的信息，不进列表副标题 ——
 * 与本地列表不显示日期、只在详情里看修改时间的设计保持一致。
 * 原来的 [compact] 参数（卡片只留时长）一并去掉：两种布局现在用同一份字符串，
 * 网格与列表不会再出现同一部片子信息不同的情况。
 */
private fun vaultMeta(entry: VaultEntry, withSize: Boolean = true): String = buildString {
    if (entry.durationMs > 0L) append(Formats.formatDuration(entry.durationMs))
    // **网格卡片不带大小**，与本地网格完全一致（`videoMeta(withSize = false)`）：
    // 窄卡一行放不下「时长 · 大小」，会被省略号切碎，本地早就因此只留时长。
    if (withSize && entry.sizeBytes > 0L) {
        if (isNotEmpty()) append(" · ")
        append(Formats.formatSize(entry.sizeBytes))
    }
}



/**
 * 保险箱条目详情。
 *
 * 这里不给缩略图、也不抽帧：内容是为了看不到才加密的，为了"详情"去解密一帧
 * 等于把保险箱的意义拆掉。能说清"这是什么、原来在哪、多大、多久"就够了。
 */
@Composable
private fun VaultInfoDialog(entry: VaultEntry, onDismiss: () -> Unit) {
    val added = Formats.formatDateTime(entry.addedAt)
    AlertDialog(
        shape = RoundedCornerShape(26.dp),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text("视频详情") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow("名称", entry.fileName)
                InfoRow(
                    "原位置",
                    entry.originalPath.substringBeforeLast('/').ifBlank { entry.originalPath },
                    copyable = true,
                )
                InfoRow(
                    "时长",
                    if (entry.durationMs > 0L) Formats.formatDuration(entry.durationMs) else "未知",
                )
                InfoRow(
                    "分辨率",
                    if (entry.width > 0 && entry.height > 0) "${entry.width} × ${entry.height}"
                    else "未知",
                )
                InfoRow("大小", Formats.formatSize(entry.sizeBytes))
                // 保险箱与本地 / 网络详情不同：这里保留一个「移入动作」的时间戳，
                // 它说的是**什么时候把这条移进保险箱**，是用户在本应用里做过的操作，
                // 与媒体库那个「收录时间」不是一回事。文件时间统一只给「修改时间」。
                //
                // 措辞按 2026-12-15 用户要求：这个字段叫「隐藏时间」而不是「加入时间」——
                // 用户执行的动作用的就是「隐藏」（本地按钮即此名，见项目约定），
                // 叫「加入」是同一动作的两种叫法，读起来像两个不同的事。
                if (entry.originalModified > 0L) {
                    InfoRow("修改时间", Formats.formatDateTime(entry.originalModified))
                }
                InfoRow("隐藏时间", added)
                // 「状态」这个名字容易被读成「可用/损坏」，而这里表达的其实是
                // **文件是怎么存的**（明文隐藏 还是 密文加密）。改为「保存方式」，
                // 取值也同步简化为「隐藏 / 加密」（原「已隐藏 / 已加密」）。
                InfoRow(
                    "保存方式",
                    if (Graph.vault.isPlainStored(entry)) "隐藏" else "加密",
                )
            }
        },
        confirmButton = { GlassDialogButton(onClick = onDismiss) { Text("关闭") } },
    )
}
