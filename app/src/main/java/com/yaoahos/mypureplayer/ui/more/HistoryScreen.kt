package com.yaoahos.mypureplayer.ui.more

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.yaoahos.mypureplayer.ui.PageMotion
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.WrapLineBreak
import com.yaoahos.mypureplayer.ui.components.wrapText
import com.yaoahos.mypureplayer.ui.components.flashClick
import com.yaoahos.mypureplayer.ui.components.PullRefreshBox
import com.yaoahos.mypureplayer.media.Thumbnails
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.HistoryEntry
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.ui.play.sortedVideos
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.ui.FileLocation
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.components.ActionDivider
import com.yaoahos.mypureplayer.ui.components.Alerts
import com.yaoahos.mypureplayer.ui.components.ActionRow
import com.yaoahos.mypureplayer.ui.components.AdaptiveSheet
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.ListSelection
import com.yaoahos.mypureplayer.ui.components.MediaInfoDialog
import com.yaoahos.mypureplayer.ui.components.VideoThumb
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.components.PlaylistTargetSheet
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.MediaSortDraft
import com.yaoahos.mypureplayer.ui.components.SortLayoutSheet
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.SelectionBadge
import com.yaoahos.mypureplayer.ui.components.SelectionMoreSheet
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.selectionCardOutline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yaoahos.mypureplayer.ui.openPlayer
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import com.yaoahos.mypureplayer.ui.components.VideoGridCard
import com.yaoahos.mypureplayer.ui.components.adaptiveMediaGridCells
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.ListRowThumbWidth
import com.yaoahos.mypureplayer.ui.components.ListRowThumbHeight
import com.yaoahos.mypureplayer.ui.components.rememberRestoredGridState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(navController: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val history by Graph.history.history.collectAsStateWithLifecycle()
    val settings by Graph.settings.settings.collectAsStateWithLifecycle(initialValue = Graph.settings.currentOrNull() ?: AppSettings())
    var clearConfirm by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<List<HistoryEntry>?>(null) }
    // 「加入列表」的目标由用户自己选
    var pendingAdd by remember { mutableStateOf<List<com.yaoahos.mypureplayer.data.VideoItem>?>(null) }
    // 长按 = 选中这一条 + 弹出动作面板；多选状态下点按其它条目只切换选中。
    val selection = remember { ListSelection() }
    var infoTarget by remember { mutableStateOf<VideoItem?>(null) }
    // 搜索：与本地页/保险箱同一套交互，返回键先收搜索框再退出选择态
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    // 进入历史页就恢复网络抽帧（对齐 SMB 目录页与播放列表详情页）。
    // 少了这一句，播完网络视频返回历史页时 remotePaused 可能仍是 true，
    // 加上卡片拿到 null 后只在 thumbVersion 变化时重取 —— 封面就一直不出。
    androidx.compose.runtime.LaunchedEffect(Unit) { Thumbnails.resumeRemoteThumbs() }
    var refreshing by remember { mutableStateOf(false) }
    // 排序：历史页也是列表页，却没入口 —— 排序只看「最近播放」一种，
    // 想按标题找一部片子只能自己翻。这里补齐与其它五个列表页同一套面板。
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    var historySort by rememberSaveable { mutableStateOf(SortKey.DATE) }
    var historyAscending by rememberSaveable { mutableStateOf(false) }
    // 网格 / 列表切换：历史页此前只有列表，用户要求补上。
    // 初值从 settings 读（冷启动 rememberSaveable 会丢），与其它六个页面同一套做法。
    val appSettings by Graph.settings.settings.collectAsStateWithLifecycle(
        initialValue = Graph.settings.currentOrNull() ?: com.yaoahos.mypureplayer.data.AppSettings(),
    )
    var historyGrid by rememberSaveable { mutableStateOf(false) }
    // 冷启动 rememberSaveable 是空的，设置到达后同步一次；之后由用户操作驱动。
    LaunchedEffect(appSettings.historyGrid, appSettings.historySort, appSettings.historyAscending) {
        historyGrid = appSettings.historyGrid
        historySort = runCatching { SortKey.valueOf(appSettings.historySort) }.getOrDefault(SortKey.DATE)
        historyAscending = appSettings.historyAscending
    }
    // 打开面板时的排序快照，「取消」按它回滚（面板里的每次点选都会实时改列表）
    // 打开面板时的快照（排列 + 排序键 + 方向）；取消 / 遮罩 / 返回键按它回滚。
    // 缺了这一步就会出现「没点确定也生效了」——预览改的是真状态，不回滚就等于保存。
    var sortDraft by remember { mutableStateOf<Triple<Boolean, SortKey, Boolean>?>(null) }
    // 回顶只在确定时做（2026-12-17）：面板预览会实时改排序值，
    // 隐式回顶会让取消丢掉打开面板前的位置。
    var sortScrollSnapshotHistory by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val selectedEntries = remember(history, selection.ids) {
        history.filter { selection.contains(it.id.toString()) }
    }
    val shown = remember(history, query, historySort, historyAscending) {
        val filtered = if (query.isBlank()) history
        else history.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.fileName.contains(query, ignoreCase = true) ||
                it.folderName.contains(query, ignoreCase = true) ||
                it.uri.contains(query, ignoreCase = true)
        }
        val by: Comparator<HistoryEntry> = when (historySort) {
            SortKey.NAME -> compareBy { it.title.lowercase() }
            SortKey.DATE -> compareBy { it.updatedAt }
            SortKey.DURATION -> compareBy { it.durationMs }
            SortKey.SIZE -> compareBy { it.sizeBytes }
        }
        filtered.sortedWith(if (historyAscending) by else by.reversed())
    }
    // 列表滚动状态提升到页面作用域，按当前可见条目的 key 作锚点恢复
    val shownKeys = remember(shown) { shown.map { it.id.toString() } }
    val historyGridState = rememberRestoredGridState(shownKeys, shownKeys.isNotEmpty())
    val historyListState = rememberRestoredGridState(shownKeys, shownKeys.isNotEmpty())

    // **按列表顺序注册缩略图排队序号**（2026-12-14）。
    //
    // 与网络浏览页同一套机制（详见 SmbBrowserScreen 里的长注释）：卡片走
    // LaunchedEffect 启动，其先后与列表顺序无关；必须在这里、在子项组合之前
    // 按 index 登记，出图才会「从上到下一张张来」。
    //
    // 历史记录一屏也常有十几条网络条目，同样会抢同一条 SMB 连接，
    // 不登记就又会乱序 + 叠超时。
    remember(shown) {
        Thumbnails.registerQueueOrder(shown.map { it.toStub() })
    }

    BackHandler(enabled = selection.active && infoTarget == null) { selection.exit() }
    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    /** 历史条目只存了播放必需字段；详情弹窗尽量用库里的最新 item 补全大小/分辨率/位置。 */
    fun openInfo(entry: HistoryEntry) {
        scope.launchUi { infoTarget = entry.fullItem() }
    }

    LaunchedEffect(Unit) {
        Graph.history.load()
        // 兜底：文件可能是在系统相册 / 文件管理器里被删掉的，那条路径不经过本应用的删除流程，
        // 历史里就会留下一点就报错的死记录。开页时清一次，比让用户自己发现更好。
        Graph.history.pruneMissing()
        // 旧版本绕本机中转播过的网络视频，历史里存的是 `127.0.0.1:端口` 地址。
        // 那个端口随进程消失，这类记录永远出不了缩略图、也定位不到目录。
        // 现在直连 smb://，所以按文件名去同名 SMB 目录找回并就地改正。
        withContext(Dispatchers.IO) { repairLoopbackHistory() }
        // **进页必须唤醒失败过的封面**（2026-12-11 补齐，与本地/SMB/播放列表一致）。
        //
        // 此前只有下拉刷新才调 allowRetry，于是「上一次没出图」的条目在历史页
        // **永远不会被重新尝试**：失败结论与冷却一路续着，用户看到的就是
        // 「历史记录里基本全是占位图，只有手动下拉一次才动」。这里对齐其它三页。
        withContext(Dispatchers.IO) {
            val stubs = Graph.history.history.value.map { it.toStub() }
            runCatching { Thumbnails.allowRetry(context, stubs) }
            Thumbnails.resumeRemoteThumbs()
            // **历史页不做进页预热**（2026-12-16 用户定调）：
            // 「历史记录和播放列表里出图也应该像目录中一样，滑到界面才加入出图队列，
            // 否则历史记录达到几百上千时出图队列就太长了」。
            // 这里只唤醒失败过的封面 / 恢复网络抽帧；真正出图仍由卡片滚到可见时
            // 自己调 load()，按已登记序号入全局 FIFO，先见先得。
            // 与之对照：SMB 目录页的条目数受单目录约束（一屏到几百），才做整目录预热；
            // 历史页动辄上千，不能照搬。
        }
    }

    // 页面停留期间也可能被别的应用删文件：每次切回本页都按 File.exists 对账一次。
    // 只清真不存在的，不会动刚刚播放到一半的记录。
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launchUi { Graph.history.pruneMissing() }
    }

    Scaffold(
        // 透明容器：背景由根部的常驻玻璃层统一绘制，内部页面与底栏页共用同一张底
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 页面级不透明背景：转场时遮住下面那一页，避免残影
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        // 与 MainScaffold 统一 inset 基准，避免 Scaffold 额外扣手势条造成底距不一致
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            PageTopBar(
                title = if (selection.active) "已选择 ${selection.count} 条" else "历史记录",
                subtitle = when {
                    selection.active -> null
                    query.isNotBlank() -> "找到 ${shown.size} 条记录"
                    else -> null
                },
                onBack = {
                    if (selection.active) {
                        selection.exit()
                    } else navController.popBackStack()
                },
                backIcon = if (selection.active) Icons.Rounded.Close else null,
                backLabel = if (selection.active) "退出选择" else "返回",
                actions = {
                    if (selection.active) {
                        // 搜索时「全选」只作用于当前可见的结果，不会把被过滤掉的记录也勾上
                        val allSelected = shown.isNotEmpty() && shown.all { selection.contains(it.id.toString()) }
                        GlassIconButton(onClick = {
                            // 取消全选只清勾选项，不退出选择态（顶栏 X 才是退出）
                            if (allSelected) selection.clear()
                            else selection.replaceAll(shown.map { it.id.toString() })
                        }) {
                            Icon(
                                // 全选/取消全选用不同图形（2026-12-12 用户要求）
                                if (allSelected) Icons.Filled.CheckBox else Icons.Outlined.SelectAll,
                                contentDescription = if (allSelected) "取消全选" else "全选",

                                tint = if (allSelected) MaterialTheme.colorScheme.primary

                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    } else if (history.isNotEmpty()) {
                        // 没有记录时搜索/排序/清空都没有对象，右上角只留返回键。
                        GlassIconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                            Icon(Icons.Rounded.Search, contentDescription = "搜索")
                        }
                        GlassIconButton(onClick = {
                            // 打开面板时记快照：点取消 / 点遮罩 / 返回键都要按它回滚
                            sortDraft = Triple(historyGrid, historySort, historyAscending)
                            sortScrollSnapshotHistory = if (historyGrid)
                                historyGridState.firstVisibleItemIndex to
                                    historyGridState.firstVisibleItemScrollOffset
                            else
                                historyListState.firstVisibleItemIndex to
                                    historyListState.firstVisibleItemScrollOffset
                            sortSheetOpen = true
                        }) {
                            Icon(Icons.Rounded.Tune, contentDescription = "排列与排序")
                        }
                        GlassIconButton(onClick = { clearConfirm = true }) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = "清空历史")
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (selection.active) {
                val single = selectedEntries.size == 1
                val canAct = selectedEntries.isNotEmpty()
                SelectionActionBar(
                    actions = listOf(
                        SelectionAction(Icons.Rounded.PlayArrow, "播放", enabled = canAct && single) {
                            resume(navController, scope, selectedEntries.first(), settings.resumePlayback)
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.Info, "详情", enabled = canAct && single) {
                                openInfo(selectedEntries.first())
                        },
                        // 删除只改历史记录，放前三格；「加入列表」「在文件夹中显示」收进「更多」
                        SelectionAction(Icons.Rounded.DeleteSweep, "删除", enabled = canAct, danger = true) {
                            pendingDelete = selectedEntries.toList()
                        },
                        SelectionAction(
                            Icons.AutoMirrored.Rounded.FormatListBulleted,
                            "加入列表",
                            // 不再按「有没有可用条目」置灰：断网时全部不可用，按钮变灰
                            // 却不说原因，用户只会以为按钮坏了。保持可点，点完直接说清楚
                            // 是哪一条、为什么（见下），也省掉「打开面板再失败」的一步。
                            enabled = canAct,
                        ) {
                            // 先**真查一遍**再决定谁能加入，不再只看目录缓存。
                            //
                            // 真机问题：Wi-Fi 正常、在 服务端 上把文件删了、应用这边还没重新
                            // 列过目录（缓存 5 分钟内仍有效）时，条目照样进播放列表，
                            // 且全程没有任何提示 —— 点开才发现没了。
                            // 现在按目录分组、每目录强制列一次（见 verifyBatch），
                            // 一次加入通常只有一个目录，就是一次网络往返。
                            scope.launchUi {
                                val stubs = selectedEntries.map { it.toStub() }
                                // 真实列目录可能要几百毫秒到两三秒：超过 250ms 才出转圈，
                                // 秒连的场景不会闪一下（与起播预检同一条门槛）。
                                val progress = launch {
                                    kotlinx.coroutines.delay(com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS)
                                    Notice.progress("正在检查视频是否可用")
                                }
                                val blocked = try {
                                    withContext(Dispatchers.IO) { FileLocation.verifyBatch(stubs) }
                                } finally {
                                    progress.cancel()
                                    Notice.clearProgress()
                                }
                                val alive = stubs.filter { it !in blocked }
                                if (alive.isEmpty()) {
                                    // 用第一条的具体原因。同一个网络故障会重复出现在每条上，
                                    // 取第一条即可；文件名已在文本里，用户知道是哪一条。
                                    val (blockedItem, reason) = blocked.entries.first()
                                    // 标题按原因语义选，不再按条目来源猜：
                                    // 以前「〈文件〉已删除」会被配成「网络位置无法访问」，
                                    // 标题和正文互相打脸。
                                    Alerts.error(reason, FileLocation.titleFor(reason, blockedItem))
                                    // 只有「文件真的没了」才清理历史；断网/超时不是死记录，
                                    // 清掉反而让用户回家后找不到条目。
                                    if (blocked.values.any { it.contains("已删除") }) {
                                        Graph.history.pruneMissing()
                                    }
                                } else {
                                    if (blocked.isNotEmpty()) {
                                        Notice.warn("已跳过 ${blocked.size} 个无法访问的视频")
                                        if (blocked.values.any { it.contains("已删除") }) {
                                            Graph.history.pruneMissing()
                                        }
                                    }
                                    pendingAdd = alive
                                }
                            }
                        },
                        // 找文件位置：进「更多」面板。串流地址没有目录，选中它时置灰。
                        SelectionAction(
                            Icons.Rounded.FolderOpen,
                            "在文件夹中显示",
                            enabled = canAct && single &&
                                FileLocation.available(selectedEntries.first().toStub()),
                        ) {
                            val stub = selectedEntries.first().toStub()
                            // 先真查一次再跳：目录列不出来、文件已被删，都在这里给出原因，
                            // 而不是让用户进到目录页才看到「列目录失败」或一个空文件夹。
                            scope.launchUi {
                                val reason = FileLocation.verify(stub)
                                if (reason != null) {
                                    Alerts.error(reason, FileLocation.titleFor(reason, stub))
                                    // 本地文件确实没了：顺手清掉这条死记录，别让它留在历史里
                                    if (stub.source == MediaSource.LOCAL) {
                                        Graph.history.pruneMissing()
                                    }
                                } else {
                                    FileLocation.open(navController, stub)
                                    selection.exit()
                                }
                            }
                        },
                    ),
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp),
                    forceMore = true,
                )
            }
        },
    ) { padding ->
        PullRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                refreshing = true
                scope.launchUi {
                    // 和其他页面的下拉刷新一样：刷新数据、转圈、收圈后一句「已刷新」。
                    // 这里只多一步——把之前失败的网络封面重新排队，界面与提示不另起一套。
                    withContext(Dispatchers.IO) {
                        Thumbnails.allowRetry(context, shown.map { it.toStub() })
                        Thumbnails.resumeRemoteThumbs()
                    }
                    refreshing = false
                }
            },
            // 与本地/网络/SMB 页一致：padding 给刷新容器本身，指示器落在标题栏下方。
            // 之前 padding 只加在内层 Column 上，容器仍从屏幕顶端算起，圈就冒得比别页高。
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
        Column(Modifier.fillMaxSize()) {
            if (searchOpen) {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    onClose = { searchOpen = false; query = "" },
                    placeholder = "搜索观看记录",
                )
            }
            if (shown.isEmpty()) {
                Box(Modifier.fillMaxSize()) {
                    EmptyState(
                        icon = if (query.isNotBlank()) Icons.Rounded.Search else Icons.Rounded.History,
                        title = if (query.isNotBlank()) "没有匹配的内容" else "还没有观看记录",
                    )
                }
            } else if (historyGrid) {
                // 网格：与本地 / 回收站 / 保险箱同一套列宽与间距，
                // 卡片直接复用 VideoGridCard（历史条目转成 VideoItem 视图模型），
                // 进度条传观看进度，与列表行显示的信息一致。
                LazyVerticalGrid(
                    columns = adaptiveMediaGridCells(),
                    state = historyGridState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = PageMetrics.HPad,
                        end = PageMetrics.HPad,
                        top = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentTopGap,
                        bottom = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentBottomGap,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(shown, key = { it.id }) { entry ->
                        val item = remember(entry) { entry.toStub() }
                        VideoGridCard(
                            item = item,
                            onClick = {
                                if (selection.active) {
                                    selection.toggle(entry.id.toString())
                                } else {
                                    flashClick { resume(navController, scope, entry, settings.resumePlayback) }
                                }
                            },
                            onLongClick = { selection.enter(entry.id.toString()) },
                            progress = run {
                                val total = entry.durationMs
                                val pos = entry.positionMs
                                if (total > 0L && pos > 0L) (pos.toFloat() / total).coerceIn(0f, 1f) else null
                            },
                            selected = selection.contains(entry.id.toString()),
                            selecting = selection.active,
                        )
                    }
                }
            } else {
                // 宽屏分 2~3 列（与本地/网络/回收站/保险箱列表模式同一套列宽）：
                // 此前历史页列表仍是 LazyColumn 单列，平板上整行被拉满一整屏宽。
                LazyVerticalGrid(
                    columns = listRowColumns(),
                    state = historyListState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = PageMetrics.HPad,
                        end = PageMetrics.HPad,
                        top = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentTopGap,
                        bottom = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentBottomGap,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(shown, key = { it.id }) { entry ->
                        // 删除、清空、失效清理之后，下方条目平滑补位而不是「跳」上来。
                        // 曲线与页面转场同一套（tween + FastOutSlowIn），不引弹簧；
                        // 只有当前屏的可见条目参与动画，历史再多也不会一次动一整列。
                        Box(
                            Modifier.animateItem(
                                fadeInSpec = tween(180, easing = PageMotion.Easing),
                                placementSpec = tween(220, easing = PageMotion.Easing),
                                fadeOutSpec = tween(150, easing = PageMotion.Easing),
                            ),
                        ) {
                        HistoryRow(
                            entry = entry,
                            selected = selection.contains(entry.id.toString()),
                            selecting = selection.active,
                            onClick = {
                                if (selection.active) {
                                    selection.toggle(entry.id.toString())
                                } else {
                                    flashClick { resume(navController, scope, entry, settings.resumePlayback) }
                                }
                            },
                            onLongClick = {
                                // 长按只进入选择态：不弹「更多操作」面板。
                                // 更多动作由底部操作栏的「更多」按钮显式打开。
                                selection.enter(entry.id.toString())
                            },
                        )
                        }
                    }
                }
            }
        }
        }
    }

    infoTarget?.let { item ->
        MediaInfoDialog(item = item, onDismiss = { infoTarget = null })
    }

    // 排序面板取消后还原滚动位置：必须等回滚的排序重组提交后再滚。
    // 原来在 onDismiss 里直接 scrollToItem(index, offset)，那时列表还是预览的
    // 新排序、回滚尚未生效，index 指向的是错的 item —— 就是"经常还原不准"的根因。
    var sortRestoreToken by remember { mutableStateOf(0) }
    LaunchedEffect(sortRestoreToken) {
        if (sortRestoreToken == 0) return@LaunchedEffect
        val (index, offset) = sortScrollSnapshotHistory ?: return@LaunchedEffect
        if (historyGrid) historyGridState.scrollToItem(index, offset)
        else historyListState.scrollToItem(index, offset)
        sortScrollSnapshotHistory = null
    }

    if (sortSheetOpen) {
        // 历史只有列表一种呈现方式，所以不显示「宫格/列表」那一节；
        // 面板本身与其它页共用，排序方式与升降序保持一致的四项。
        SortLayoutSheet(
            onDismiss = {
                // 取消 / 点遮罩 / 返回键：按打开面板时的快照回滚。
                // 之前这里只写了 sortSheetOpen = false —— 预览已经改了真状态，
                // 不回滚就等于"没点确定也保存了"（用户报的就是这个）。
                sortDraft?.let { (grid, key, asc) ->
                    historyGrid = grid
                    historySort = key
                    historyAscending = asc
                }
                // 只请求还原，真正滚动交给上面的 LaunchedEffect，待回滚重组后执行。
                if (sortScrollSnapshotHistory != null) sortRestoreToken++
                sortDraft = null
                sortSheetOpen = false
            },
            initialGrid = historyGrid,
            initialSort = historySort,
            initialAscending = historyAscending,
            entries = listOf(SortKey.NAME, SortKey.DATE, SortKey.DURATION, SortKey.SIZE),
            showLayout = true,
            onApply = { grid, key, asc ->
                historyGrid = grid
                historySort = key
                historyAscending = asc
                sortDraft = null
                sortScrollSnapshotHistory = null
                sortSheetOpen = false
                scope.launch {
                    if (grid) historyGridState.scrollToItem(0) else historyListState.scrollToItem(0)
                }
                scope.launchUi { Graph.settings.setHistoryLayout(grid, key.name, asc) }
            },
            // 预览：每次点选立刻重排列表，与其它页一致（确定之后才写回设置）。
            onPreview = { grid, key, asc ->
                historyGrid = grid
                historySort = key
                historyAscending = asc
                // 全站统一：预览即跳页首；取消时按 sortScrollSnapshotHistory 还原位置。
                scope.launch {
                    if (grid) historyGridState.scrollToItem(0) else historyListState.scrollToItem(0)
                }
            },
        )
    }

    pendingDelete?.let { entries ->
        ConfirmDialog(
            title = "删除观看记录",
            message = if (entries.size == 1) {
                "是否删除「${entries.first().title}」的这条观看记录？不会删除视频文件。"
            } else {
                "是否删除已选中的 ${entries.size} 条观看记录？不会删除视频文件。"
            },
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                com.yaoahos.mypureplayer.playback.Playback.suppressProgressRewrite(entries.map { it.videoId })
                scope.launchUi { Graph.history.removeByIds(entries.map { it.id }) }
                pendingDelete = null
                selection.exit()
            },
            onDismiss = { pendingDelete = null },
        )
    }

    if (clearConfirm) {
        ConfirmDialog(
            title = "清空历史记录",
            message = "是否清空全部历史记录？清空后无法恢复。",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                scope.launchUi { Graph.history.clear() }
                clearConfirm = false
            },
            onDismiss = { clearConfirm = false },
        )
    }

    pendingAdd?.let { items ->
        PlaylistTargetSheet(
            onDismiss = { pendingAdd = null },
            onPick = { targetId, name ->
                pendingAdd = null
                if (targetId.isEmpty()) {
                    Playback.addToQueue(items)
                    Notice.queueAdd(items.size)
                } else {
                    scope.launchUi {
                        Notice.playlistAdd(name, Graph.playlists.addVideos(targetId, items))
                        // 加完立刻收尾：留在选择态会让用户以为没生效，
                        // 下一次点卡片也变成「继续勾选」，不是他想要的动作
                        selection.exit()
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryRow(
    entry: HistoryEntry,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
) {
    // key 必须带上 uri：后台迁移会把「本机中转地址」的记录改写成 smb://，
    // 条目 id 不变、uri 变了。只按 id 记忆的话卡片仍拿着旧 uri，
    // 缩略图按旧 key 去找 —— 永远命中不了那张新生成的图（用户看到「始终没有缩略图」）。
    val stub = remember(entry.id, entry.uri, entry.source) { entry.toStub() }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    // 与本地 / 网络文件夹同一套：玻璃行卡 + 20dp 圆角 + 120×72 缩略图，
    // 图位直接复用 ListRowThumbWidth/Height 常量，避免以后改文件夹时这里漏改。
    // 早先这里是「裸行」——没有卡片底，只有一条缩略图，切到隔壁页就像换了个 App。
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectionCardOutline(pressed = pressed, selected = selected, selecting = selecting)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onClickLabel = if (selecting) "选中/取消选择" else "继续观看",
                onLongClick = onLongClick,
                onLongClickLabel = "更多操作",
                role = Role.Button,
            )
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = ListRowThumbWidth, height = ListRowThumbHeight)) {
            VideoThumb(stub, Modifier.fillMaxSize(), cornerRadius = PageMetrics.ThumbRadius)
            SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(4.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                // 统一换行规则（见 TextWrap.kt）：铺满即换行，只禁止闭合标点落行首
                text = wrapText(entry.title),
                style = MaterialTheme.typography.titleSmall.copy(lineBreak = WrapLineBreak),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = buildString {
                    append(Formats.formatDuration(entry.positionMs))
                    if (entry.durationMs > 0) append(" / ${Formats.formatDuration(entry.durationMs)}")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val ratio = if (entry.durationMs > 0L && entry.positionMs > 0L) {
                (entry.positionMs.toFloat() / entry.durationMs).coerceIn(0f, 1f)
            } else 0f
            if (ratio > 0f) {
                Spacer(Modifier.height(4.dp))
                com.yaoahos.mypureplayer.ui.components.WatchProgressBar(
                    progress = { ratio },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    // 与播放列表、回收站同一条轨道，玻璃行卡上不换更亮的颜色
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                )
            }
            Text(
                Formats.formatAgo(entry.updatedAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
    }
}

private fun HistoryEntry.toStub(): VideoItem = VideoItem(
    id = videoId,
    title = title,
    fileName = fileName.ifBlank { title },
    uri = uri,
    source = source,
    durationMs = durationMs,
    folderName = folderName,
    folderKey = folderKey,
    serverId = serverId,
    sizeBytes = sizeBytes,
    width = width,
    height = height,
    dateModified = dateModified,
    dateTaken = dateTaken,
    localPath = localPath,
)

/** 用媒体库里的当前条目补全历史记录里没有保存的详情字段 */
private suspend fun HistoryEntry.fullItem(): VideoItem {
    val base = toStub()
    val fresh = when (source) {
        MediaSource.LOCAL -> Graph.local.videos.value.firstOrNull { it.id == videoId }
        MediaSource.SMB -> {
            // 共享被移除、默认目录改过、或位置被限制到子目录后，都不拿历史地址去连，
            // 详情就用手头保存的快照（与起播、封面的归属校验一致）
            val server = Graph.servers.forSmbItemWithin(serverId, uri, folderKey)
            server?.let { srv ->
                runCatching { SmbClient.toVideoItems(srv, SmbClient.list(srv, folderKey), folderKey) }
                    .getOrNull()?.firstOrNull { it.id == videoId }
            }
        }
        MediaSource.STREAM -> null
    } ?: return base
    return base.copy(
        sizeBytes = base.sizeBytes.takeIf { it > 0 } ?: fresh.sizeBytes,
        width = base.width.takeIf { it > 0 } ?: fresh.width,
        height = base.height.takeIf { it > 0 } ?: fresh.height,
        folderName = base.folderName.ifBlank { fresh.folderName },
        dateModified = base.dateModified.takeIf { it > 0 } ?: fresh.dateModified,
        dateTaken = base.dateTaken.takeIf { it > 0 } ?: fresh.dateTaken,
    )
}

/**
 * 继续观看：能还原出同目录队列就还原，还原不了就单条播放。
 */
private fun resume(
    navController: NavHostController,
    scope: kotlinx.coroutines.CoroutineScope,
    entry: HistoryEntry,
    resumePosition: Boolean,
) {
    val start = if (resumePosition) entry.positionMs else 0L
    val stub = entry.toStub()
    scope.launchUi {
        val cfg = Graph.settings.currentOrNull() ?: com.yaoahos.mypureplayer.data.AppSettings()
        val list: List<VideoItem> = when (entry.source) {
            MediaSource.LOCAL -> {
                // 按视频所在目录当前的排序方式排列：全局模式用设置，逐层模式优先用该目录的覆盖值；
                // 从历史点开后播完切下一集的顺序与在那个目录里点开一致。
                val level = if (!cfg.layoutAllLevels) {
                    Graph.levelLayouts.get(
                        com.yaoahos.mypureplayer.data.LevelLayoutRepo.localKey(entry.folderKey),
                    )
                } else null
                val sortText = level?.sort ?: cfg.localSort
                val asc = level?.ascending ?: cfg.localAscending
                val key = runCatching { SortKey.valueOf(sortText) }
                    .getOrDefault(SortKey.DATE)
                val folder = Graph.local.videosInFolder(entry.folderKey)
                sortedVideos(folder, key, asc).ifEmpty { listOf(stub) }
            }
            MediaSource.SMB -> {
                // **无缓存也主动列一次目录**（2026-12-14 用户报「从历史播放，
                // 第一次不加入同目录、第二次才加入」）。
                //
                // 原实现只读 cachedList：第一次点历史时目录缓存为空 → 单条播放；
                // 那次播放/浏览填了缓存，第二次再点才有同目录 —— 用户看到的就是
                // 「同一个历史条目，两次点开行为不一样」。
                //
                // 现在缓存没有就现列。不再用 3 秒硬超时（冷连接时会把正常
                // 列目录砍断、退回单条播放），只在协议自身超时之外加 90 秒保险。
                // 与起播、封面、详情同一条归属校验：网络位置被限制到子目录后，
                // 目录之外的旧快照不能拿来连、也不该拿它的目录拼播放队列。
                val server = Graph.servers.forSmbItemWithin(entry.serverId, entry.uri, entry.folderKey)
                val remote = if (server != null) {
                    val cached = SmbClient.cachedList(server, entry.folderKey)
                    val entries = cached ?: kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                        runCatching { SmbClient.list(server, entry.folderKey) }.getOrNull()
                    }
                    if (entries != null) {
                        val raw = runCatching { SmbClient.toVideoItems(server, entries, entry.folderKey) }
                            .getOrDefault(emptyList())
                        // 队列顺序与该目录当前看到的排序一致：全局模式用设置，
                        // 逐层模式优先用这个目录自己的覆盖值
                        if (cfg.layoutAllLevels) {
                            sortedVideos(raw, smbSortKey(cfg.smbBrowserSort), cfg.smbBrowserAscending)
                        } else {
                            val level = Graph.levelLayouts.get(
                                com.yaoahos.mypureplayer.data.LevelLayoutRepo.smbKey(server.id, entry.folderKey),
                            )
                            sortedVideos(
                                raw,
                                smbSortKey(level?.sort ?: cfg.smbBrowserSort),
                                level?.ascending ?: cfg.smbBrowserAscending,
                            )
                        }
                    } else emptyList()
                } else emptyList()
                remote.ifEmpty { listOf(stub) }
            }

            MediaSource.STREAM -> listOf(stub)
        }
        // 重新扫描后 MediaStore 行号可能变化，id 找不到时用真实路径再匹配一次，
        // 否则会默默播成同目录的第一条（用户感知就是「点历史播错了/打不开」）
        val index = list.indexOfFirst {
            it.id == stub.id || (stub.localPath != null && it.localPath == stub.localPath)
        }
        // 同目录里已经找不到这一条：只拿它自己去做存在性检查，查不到就提示，
        // 不能按 0 起播改成同目录的第一条
        val queue = if (index >= 0) list else listOf(stub)
        Playback.playChecked(queue, index.coerceAtLeast(0), start) {
            navController.openPlayer(stub)
        }
    }
}

/**
 * 把「指向本机中转地址」的历史还原成 SMB 条目。
 *
 * 只还原能找到同名文件的：旧记录里没存目录，只能按文件名在**服务器配置的根目录**下
 * 逐层找一层（再深的目录就要全盘遍历，服务端 上代价太大）。命中即停；找不到就原样留着，
 * 宁可少修一条，也不能把用户的历史改坏。
 *
 * 全程静默：这是后台修复，不该在用户翻历史时弹提示；失败只写日志。
 */
private suspend fun repairLoopbackHistory() {
    val pending = Graph.history.loopbackEntries()
    if (pending.isEmpty()) return
    val servers = Graph.servers.servers.value
    if (servers.isEmpty()) return
    // 候选目录：历史里其它 SMB 条目用过的目录 + 各服务器的根目录。
    // 旧记录本身没存目录，但同一部剧的其它集就在历史里（已是 SMB 源），
    // 直接用它们的 folderKey 试一次命中率最高，也避免了深搜整棵共享树。
    val knownFolders = Graph.history.history.value
        .asSequence()
        .filter { it.source == com.yaoahos.mypureplayer.data.MediaSource.SMB && it.folderKey.isNotBlank() }
        .map { it.folderKey }
        .distinct()
        .toList()
    var fixed = 0
    pending.forEach { entry ->
        val name = entry.fileName.ifBlank { entry.title }
        if (name.isBlank()) return@forEach
        val found = servers.firstNotNullOfOrNull { server ->
            // 先按同目录找（同一部剧的其它集已经指明位置），再退回根目录
            val tried = (knownFolders + server.rootPath).distinct()
            tried.firstNotNullOfOrNull { folder ->
                if (!com.yaoahos.mypureplayer.data.SmbPath.within(folder, server.rootPath)) return@firstNotNullOfOrNull null
                runCatching { findRemoteByName(server, folder, name) }.getOrNull()
            }
        } ?: return@forEach
        if (runCatching { Graph.history.repairLoopbackEntry(entry, found) }.getOrDefault(false)) {
            fixed++
        }
    }
    if (fixed > 0) android.util.Log.i("History", "回环中转地址的历史已还原：$fixed 条")
}

/**
 * 在服务器的根目录下按文件名找一条视频。
 *
 * 只扫根目录一层：旧中转地址记不下目录，全盘递归在 服务端 上可能要几十秒到几分钟，
 * 为了修一条封面不值得。找不到就返回 null，记录原样保留（用户可以照旧点播放）。
 */
private suspend fun findRemoteByName(
    server: com.yaoahos.mypureplayer.data.SmbServer,
    folder: String,
    fileName: String,
): VideoItem? {
    val entries = runCatching { SmbClient.list(server, folder) }.getOrNull() ?: return null
    return SmbClient.toVideoItems(server, entries, folder)
        .firstOrNull { it.fileName.equals(fileName, ignoreCase = true) }
}

/** SMB 目录不提供「时长」字段：按名称兜底（与 SmbBrowserScreen 的排序口径一致） */
private fun smbSortKey(name: String): SortKey =
    runCatching { SortKey.valueOf(name) }
        .getOrDefault(SortKey.NAME)
        .let { if (it == SortKey.DURATION) SortKey.NAME else it }
