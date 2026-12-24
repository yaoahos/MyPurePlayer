package com.yaoahos.mypureplayer.ui.play

import com.yaoahos.mypureplayer.ui.PageMotion
import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.ui.components.WrapLineBreak
import com.yaoahos.mypureplayer.ui.components.wrapText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.flashClick
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.LevelLayout
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.ui.FileLocation
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.FabInsets
import com.yaoahos.mypureplayer.ui.components.GlassFab
import com.yaoahos.mypureplayer.ui.components.GlassEdge
import com.yaoahos.mypureplayer.ui.components.GlassChoiceDialog
import com.yaoahos.mypureplayer.ui.components.GlassChoiceRow
import com.yaoahos.mypureplayer.ui.components.ChoiceItemGap
import com.yaoahos.mypureplayer.ui.components.ListSelection
import java.io.File
import com.yaoahos.mypureplayer.ui.components.MediaInfoDialog
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.SortLayoutSheet
import com.yaoahos.mypureplayer.ui.components.VideoGridCard
import com.yaoahos.mypureplayer.ui.components.VideoThumb
import com.yaoahos.mypureplayer.ui.components.adaptiveMediaGridCells
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.ListRowThumbWidth
import com.yaoahos.mypureplayer.ui.components.ListRowThumbHeight
import com.yaoahos.mypureplayer.ui.components.appGlass
import com.yaoahos.mypureplayer.ui.components.appGlassBar
import com.yaoahos.mypureplayer.ui.components.appGlassSurface
import com.yaoahos.mypureplayer.ui.components.label
import com.yaoahos.mypureplayer.ui.components.glassPressOverlay
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.rememberMediaDuration
import com.yaoahos.mypureplayer.ui.components.rememberResumePosition
import com.yaoahos.mypureplayer.ui.components.selectionCardOutline
import com.yaoahos.mypureplayer.media.Thumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yaoahos.mypureplayer.ui.openPlayer

/**
 * 播放列表内部：既能管理自建列表，也能管理置顶的「正在播放」（[NOW_PLAYING_ID]）。
 *
 * - 点视频 = 用本列表作为队列起播；
 * - 长按 = 选择态，可播放 / 详情 / 移除（不删文件）；
 * - 顶栏提供搜索 / 清空 / 排序，重命名与删除已移到主页长按菜单；
 * - 右下角 + = 添加视频（本机/网络均先在整页选择来源，再进目录选视频，只取直属视频）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PlaylistDetailScreen(navController: NavHostController, playlistId: String) {
    val scope = rememberCoroutineScope()
    val isNowPlaying = playlistId == NOW_PLAYING_ID
    val playlists by Graph.playlists.playlists.collectAsStateWithLifecycle()
    val queue by Playback.queue.collectAsStateWithLifecycle()
    // 当前播放项与实时进度：列表里正在播放的那一行要显示「位置 / 时长」和一条进度线，
    // 否则用户看不出这一项播到哪了。
    val playerState by Playback.state.collectAsStateWithLifecycle()
    // 每条视频的观看进度来自历史续播位置（本地卡片同款）；收集它才能在播完一条后刷新本页。
    val history by Graph.history.history.collectAsStateWithLifecycle()
    val videos by Graph.local.videos.collectAsStateWithLifecycle()
    val servers by Graph.servers.servers.collectAsStateWithLifecycle()
    val pl = playlists.firstOrNull { it.id == playlistId }

    val title = if (isNowPlaying) "正在播放" else pl?.name ?: "播放列表"
    val allMembers: List<VideoItem> = if (isNowPlaying) queue else pl?.videos.orEmpty()
    val gone = !isNowPlaying && pl == null

    // 自建播放列表里的本地条目也可能是被系统相册/文件管理器删掉的死记录。
    // 每次切回页面按真实文件对账一次，避免点进去才看到"文件不存在"。
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launchUi {
            Graph.playlists.load()
            Graph.local.scan(silent = true)
            val current = Graph.playlists.playlists.value.firstOrNull { it.id == playlistId }
            // 逐个 File.exists() 是系统调用：列表几百条时不能在主线程做
            val stale = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                current?.videos?.filter { item ->
                    item.localPath?.let { path -> path.isNotBlank() && !File(path).exists() } == true
                }.orEmpty()
            }
            if (stale.isNotEmpty()) Graph.playlists.dropGone(stale)
        }
    }

    // 「最近播放」项：当前正在播放的最优先；否则在自建列表里取历史中最近播放且属于本列表的一条。
    // 用来给那一行显示选中态（蓝竖条 + 蓝序号 + 淡蓝底），让用户一眼看出上次看到哪。
    val memberIds = remember(allMembers) { allMembers.map { it.id }.toSet() }
    // 临时播放（回收站/保险箱）时 playerState.item 不在队列里，不能让它占住「最近播放」。
    // 回退到队列里历史最近的一条，让「正在播放」页仍指向用户原本的队列。
    val playingIdInQueue = playerState.item?.id?.takeIf { it in memberIds }
    val recentId: String? = playingIdInQueue
        ?: history.firstOrNull { it.videoId in memberIds }?.videoId
        ?: allMembers.firstOrNull()?.id

    val selection = remember { ListSelection() }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var infoItem by remember { mutableStateOf<VideoItem?>(null) }
    var pendingRemove by remember { mutableStateOf<Set<String>?>(null) }
    var pendingClear by remember { mutableStateOf(false) }
    // 待确认的「删除历史」目标：只清观看记录，不移出列表
    var pendingHistoryDelete by remember { mutableStateOf<List<VideoItem>?>(null) }
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    val appSettings by Graph.settings.settings.collectAsStateWithLifecycle(
        initialValue = Graph.settings.currentOrNull() ?: com.yaoahos.mypureplayer.data.AppSettings(),
    )
    // 排序原先只在内存里：全站其它五个列表页都写 DataStore，只有这里退出再进来
    // 又回到「日期 · 升序」，用户以为排序没生效。现在按「排列与排序应用到所有层级」开关分两种：
    // · 开关开启（全局模式）：读写页面级全局设置，调整对所有播放列表生效；
    // · 开关关闭（逐层模式）：按 playlist:<id> 各自落盘，不同播放列表互不影响。
    val levelKey = "playlist:$playlistId"
    val levelLayouts by Graph.levelLayouts.layouts.collectAsStateWithLifecycle()
    fun initialPlaylistLayout(): LevelLayout {
        if (!appSettings.layoutAllLevels) {
            levelLayouts[levelKey]?.let { return it }
        }
        return LevelLayout(
            grid = appSettings.playlistGrid,
            sort = appSettings.playlistSort,
            ascending = appSettings.playlistAscending,
        )
    }
    val playlistInitial = initialPlaylistLayout()
    var sortKey by rememberSaveable { mutableStateOf(runCatching { SortKey.valueOf(playlistInitial.sort) }.getOrDefault(SortKey.DATE)) }
    var ascending by rememberSaveable { mutableStateOf(playlistInitial.ascending) }
    val context = androidx.compose.ui.platform.LocalContext.current
    var gridMode by remember { mutableStateOf(playlistInitial.grid) }
    LaunchedEffect(
        levelKey, levelLayouts[levelKey], appSettings.layoutAllLevels,
        appSettings.playlistGrid, appSettings.playlistSort, appSettings.playlistAscending,
    ) {
        val sync = initialPlaylistLayout()
        gridMode = sync.grid
        sortKey = runCatching { SortKey.valueOf(sync.sort) }.getOrDefault(SortKey.DATE)
        ascending = sync.ascending
    }
    // 列表滚动状态提升到页面作用域 + 排序后回顶（2026-12-15，与其它五个列表页同语义）。
    // 宫格与列表两种容器各一个状态，按当前模式复位。
    val playlistGridState = remember { androidx.compose.foundation.lazy.grid.LazyGridState() }
    // 列表模式在宽屏用 LazyVerticalGrid(columns = listRowColumns()) 分 2~3 列，状态同用 LazyGridState
    val playlistListState = remember { androidx.compose.foundation.lazy.grid.LazyGridState() }
    var lastSortPlaylist by remember { mutableStateOf(sortKey) }
    var lastAscPlaylist by remember { mutableStateOf(ascending) }
    LaunchedEffect(sortKey, ascending) {
        if (sortKey == lastSortPlaylist && ascending == lastAscPlaylist) return@LaunchedEffect
        lastSortPlaylist = sortKey
        lastAscPlaylist = ascending
        if (gridMode) playlistGridState.scrollToItem(0) else playlistListState.scrollToItem(0)
    }
    // 进入本页就清掉「取不出画面」的判定并恢复抽帧排队。
    //
    // 历史页早就这么做了，播放列表页一直没有 —— 同一批网络视频在这里永远只剩图标，
    // 在历史里却能出图，用户看到的就是「播放列表的缩略图总是缺几张」。
    // 清的是内存计数（重进页面本就该再试一次），不会额外读服务器；
    // 真正的抽帧仍由卡片可见时按需触发，不会一进来就打满带宽。
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            Thumbnails.allowRetry(context, allMembers)
            Thumbnails.resumeRemoteThumbs()
            // **播放列表不做进页预热**（2026-12-16 用户定调，与历史页一致）：
            // 「出图也应该像目录中一样，滑到界面才加入出图队列，否则几百上千条时
            // 队列就太长了」。这里只唤醒失败封面 / 恢复网络抽帧；真正出图由卡片
            // 滚到可见时自己调 load()，按已登记序号入全局 FIFO，先见先得。
        }
    }
    // 离开页面时**不取消**已经排队的抽帧（与 SMB 目录页同一口径，2026-12-09 真机修正）。
    //
    // 原来这里调 `cancelPendingThumbs()`，担心「连进几个播放列表后旧任务堆满
    // remoteSemaphore，新页面排到队尾」。但 onDispose 在进播放页、切换底栏、
    // 转场重建时都会触发，一整批已经读了 4MB 的任务被掐断 —— 回来时整屏只剩图标，
    // 且不会自愈。`inflight` 的复用与 2 路并发限制已经足够防止任务堆积，
    // 所以这里不再主动取消。见 `SmbBrowserScreen` 里同一处改动的完整说明。
    var previewSort by remember { mutableStateOf<Pair<SortKey, Boolean>?>(null) }
    var previewGrid by remember { mutableStateOf<Boolean?>(null) }
    // 全站统一的排序面板语义：打开时记下滚动位置，取消时连排序带位置一起还原。
    // 与其它五页共用同一套 snapshot 模式，不再让本页成为「另一套机制」。
    var sortScrollSnapshotPlaylist by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var addSheetOpen by remember { mutableStateOf(false) }
    var serverPickerOpen by remember { mutableStateOf(false) }

    val members = remember(allMembers, query) {
        val q = query.trim()
        if (q.isEmpty()) allMembers
        else allMembers.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.fileName.contains(q, ignoreCase = true) ||
                it.folderName.contains(q, ignoreCase = true) ||
                it.uri.contains(q, ignoreCase = true)
        }
    }
    val shownMembers = previewSort?.let { (k, asc) -> sortedVideos(members, k, asc) } ?: members
    // **按列表顺序注册缩略图排队序号**（2026-12-14）。
    //
    // 与网络浏览页、历史页同一套机制：卡片各自的 LaunchedEffect 启动先后
    // 与列表顺序无关，必须在这里（子项组合之前）按 index 登记，
    // 出图才会从上到下一张张来，而不是谁抢到连接谁先出。
    remember(shownMembers) {
        Thumbnails.registerQueueOrder(shownMembers)
    }
    val selectedItems = remember(shownMembers, selection.ids) {
        shownMembers.filter { selection.contains(it.id) }
    }
    val soloItem = selectedItems.singleOrNull()
    val historyKeys = remember(history) {
        history.mapTo(HashSet()) { it.videoId to it.source }
    }
    val hasHistory = remember(selectedItems, historyKeys) {
        selectedItems.any { (it.id to it.source) in historyKeys }
    }

    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }
    BackHandler(enabled = !searchOpen && selection.active) { selection.exit() }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        topBar = {
            PageTopBar(
                title = title,
                subtitle = if (selection.active) null else "共 ${allMembers.size} 个视频",
                onBack = {
                    when {
                        searchOpen -> { searchOpen = false; query = "" }
                        selection.active -> selection.exit()
                        else -> navController.popBackStack()
                    }
                },
                backIcon = if (searchOpen || selection.active) Icons.Rounded.Close else Icons.AutoMirrored.Rounded.ArrowBack,
                backLabel = if (searchOpen) "关闭搜索" else if (selection.active) "退出选择" else "返回",
                actions = {
                    // 空列表（含「正在播放」队列为空）时搜索/清空/排序都没有对象，右上角只留返回键。
                    // 判断用 allMembers 而不是 members：搜索没命中时按钮必须还在，否则关不掉搜索。
                    if (!searchOpen && !selection.active && !gone && allMembers.isNotEmpty()) {
                        IconButton(onClick = { searchOpen = true }) {
                            Icon(Icons.Rounded.Search, contentDescription = "搜索")
                        }
                        IconButton(onClick = { pendingClear = true }) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = "清空")
                        }
                        IconButton(onClick = {
                            sortScrollSnapshotPlaylist = if (gridMode)
                                playlistGridState.firstVisibleItemIndex to playlistGridState.firstVisibleItemScrollOffset
                            else
                                playlistListState.firstVisibleItemIndex to playlistListState.firstVisibleItemScrollOffset
                            sortSheetOpen = true
                        }) {
                            Icon(Icons.Rounded.Tune, contentDescription = "排列与排序")
                        }
                    } else if (selection.active) {
                        IconButton(onClick = {
                            if (selectedItems.size == members.size) selection.clear()
                            else selection.replaceAll(members.map { it.id })
                        }) {
                            Icon(
                                // 全选/取消全选用不同图形（2026-12-12 用户要求）
                                if (selectedItems.size == members.size) Icons.Filled.CheckBox
                                else Icons.Outlined.SelectAll,
                                contentDescription = if (selectedItems.size == members.size) "取消全选" else "全选",
                                tint = if (selectedItems.size == members.size) MaterialTheme.colorScheme.primary

                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (selection.active) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .appGlassBar(GlassEdge.TOP)
                        .navigationBarsPadding(),
                ) {
                    SelectionActionBar(
                        actions = listOf(
                            SelectionAction(Icons.Rounded.PlayArrow, "播放", enabled = soloItem != null) {
                                soloItem?.let { item ->
                                    // 播放队列用整份成员列表（已按页面排序写回），搜索只影响展示
                                    val start = allMembers.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
                                    Playback.playChecked(allMembers, start) {
                                        navController.openPlayer(item)
                                    }
                                }
                                selection.exit()
                            },
                            SelectionAction(Icons.Rounded.Info, "详情", enabled = soloItem != null) {
                                soloItem?.let { infoItem = it }
                            },
                            SelectionAction(Icons.Rounded.DeleteOutline, "移除", enabled = selectedItems.isNotEmpty(), danger = true) {
                                // 只弹确认框，退出选择态放到确认之后；取消时保留选中项
                                pendingRemove = selectedItems.map { it.id }.toSet()
                            },
                            // 只清观看记录，不移出播放列表；选中项没有历史时置灰。
                            // 用 forceMore 收进「更多」，前三个主操作保持原样。
                            SelectionAction(
                                Icons.Rounded.DeleteSweep,
                                "删除历史",
                                enabled = selectedItems.isNotEmpty() && hasHistory,
                            ) {
                                val targets = selectedItems
                                if (targets.isNotEmpty()) pendingHistoryDelete = targets
                            },
                            // 找文件位置：同样在「更多」里。跳过去之后返回按目录树走，不回来处。
                            SelectionAction(
                                Icons.Rounded.FolderOpen,
                                "在文件夹中显示",
                                enabled = soloItem?.let { FileLocation.available(it) } == true,
                            ) {
                                soloItem?.let { item ->
                                    // 与历史页同一套：先确认真能定位，再压目录栈。
                                    // 这里以前直接 open，文件被删时进去只剩一个空目录。
                                    scope.launchUi {
                                        val reason = FileLocation.verify(item)
                                        if (reason != null) {
                                            com.yaoahos.mypureplayer.ui.components.Alerts.error(
                                                reason,
                                                if (item.source == com.yaoahos.mypureplayer.data.MediaSource.LOCAL) {
                                                    com.yaoahos.mypureplayer.ui.components.Alerts.Title.FILE
                                                } else {
                                                    com.yaoahos.mypureplayer.ui.components.Alerts.Title.LOCATION
                                                },
                                            )
                                        } else {
                                            FileLocation.open(navController, item)
                                            selection.exit()
                                        }
                                    }
                                }
                            },
                        ),
                        forceMore = true,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                if (searchOpen) {
                    SearchField(
                        query = query,
                        onQueryChange = { query = it },
                        onClose = { searchOpen = false; query = "" },
                        placeholder = "搜索列表内的视频",
                    )
                }
                when {
                    gone -> EmptyState(
                        icon = Icons.Rounded.Info,
                        title = "播放列表不存在",
                    )
                    // 空列表只留图标 + 标题：右下角已有 +，不再写操作指引。
                    allMembers.isEmpty() -> EmptyState(
                        icon = Icons.Rounded.PlayArrow,
                        title = "列表还是空的",
                    )
                    members.isEmpty() -> EmptyState(
                        icon = Icons.Rounded.Search,
                        title = "没有匹配的视频",
                    )
                    else -> {
                        val useGrid = previewGrid ?: gridMode
                        // 播放顺序按整份成员列表（已按页面排序写回），搜索只影响展示
                        fun playAt(item: VideoItem) {
                            // 点当前正在播放的条目只进播放页：不再走 playChecked 重排队列、
                            // 重新起播，否则进度和播放状态都会被无谓地重载。
                            if (playerState.item?.id == item.id) {
                                navController.openPlayer(item)
                                return
                            }
                            val start = allMembers.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
                            Playback.playChecked(allMembers, start) {
                                navController.openPlayer(item)
                            }
                        }
                        // 点卡片先闪一次再播放/跳页：立即跳页会让卡片当场销毁，
                        // 按压淡片一帧都没画出来（用户看到的就是"点了没反应"）。
                        fun flashPlayAt(item: VideoItem) = flashClick { playAt(item) }
                        // 「正在播放」详情页顶部 = 正在播放的内容（旧的播放列表就是这样）：
                        // 当前视频缩略图 + 播放状态 + 实时进度，点一下回到播放器。
                        // 冷启动后播放器状态还没恢复，用队列第一项兜底，保证顶部始终有内容。
                        // 临时播放的视频不在队列里，不能占住顶部大卡片；
                        // 回退到队列里历史最近的一条（与 recentId 同一口径）
                        val heroItem: VideoItem? = allMembers.firstOrNull { it.id == recentId }
                            ?: allMembers.firstOrNull()
                        val hero: @Composable () -> Unit = {
                            if (isNowPlaying && heroItem != null) {
                                NowPlayingHero(
                                    current = heroItem,
                                    // 临时播放时 heroItem 是队列里的另一条，不能套用临时视频的播放态
                                    playing = playerState.item?.id == heroItem.id && playerState.playing,
                                    // 冷启动时播放器状态还没恢复，用视频自身时长兜底，保证参照图里的
                                    // 「位置 / 时长」一行始终有内容；只有确实是当前项才用实时时长。
                                    durationMs = if (playerState.item?.id == heroItem.id && playerState.durationMs > 0L) {
                                        playerState.durationMs
                                    } else {
                                        rememberMediaDuration(heroItem)
                                    },
                                    count = allMembers.size,
                                    // 回到播放器也要先确认文件还在：直接 openPlayer 会在视频
                                    // 已被移走时进到播放页再报错，与全站「能打开才进」不一致
                                    onClick = {
                                        flashClick {
                                            Playback.ensurePlayable(heroItem) { navController.openPlayer(heroItem) }
                                        }
                                    },
                                )
                            }
                        }
                        val playAll: @Composable () -> Unit = {
                            // 与全站同一套玻璃语言：不用实心色块按钮，改用一张 tinted 玻璃行
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .background(
                                        color = appGlass().tintSoft,
                                        shape = RoundedCornerShape(PageMetrics.CardRadius),
                                    )
                                    // 只留一圈细描边：这条按钮又宽又矮，appGlassSurface 的
                                    // 高光贴图拉伸后会在中部留下一道浅色亮带（用户标注的白条）。
                                    .border(
                                        width = 1.dp,
                                        color = appGlass().borderTop,
                                        shape = RoundedCornerShape(PageMetrics.CardRadius),
                                    )
                                    .glassPressable(role = Role.Button, radius = PageMetrics.CardRadius) {
                                        flashClick {
                                            Playback.playChecked(allMembers, 0) {
                                                navController.openPlayer()
                                            }
                                        }
                                    }
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.PlayArrow,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(Modifier.size(8.dp))
                                Text(
                                    "播放全部（${members.size}）",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                        if (useGrid) {
                            LazyVerticalGrid(
                                columns = adaptiveMediaGridCells(),
                                state = playlistGridState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(
                                    start = PageMetrics.HPad,
                                    end = PageMetrics.HPad,
                                    top = 8.dp,
                                    bottom = 96.dp,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (isNowPlaying && heroItem != null) {
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "now-hero") { hero() }
                                }
                                item(span = { GridItemSpan(maxLineSpan) }, key = "play-all") { playAll() }
                                items(shownMembers, key = { it.id }) { item ->
                                    // 与列表视图同一套增删动画：移除条目后下方卡片平滑补位
                                    Box(
                                        Modifier.animateItem(
                                            fadeInSpec = tween(180, easing = PageMotion.Easing),
                                            placementSpec = tween(220, easing = PageMotion.Easing),
                                            fadeOutSpec = tween(150, easing = PageMotion.Easing),
                                        ),
                                    ) {
                                        VideoGridCard(
                                            item = item,
                                            onClick = {
                                                if (selection.active) selection.toggle(item.id) else playAt(item)
                                            },
                                            onLongClick = { selection.enter(item.id) },
                                            selected = selection.contains(item.id),
                                            selecting = selection.active,
                                        )
                                    }
                                }
                            }
                        } else {
                            // 宽屏分 2~3 列（与本地/网络/回收站/保险箱列表模式同一套列宽），
                            // 顶部 hero 与「播放全部」横幅跨整行；手机仍为单列。
                            LazyVerticalGrid(
                                columns = listRowColumns(),
                                state = playlistListState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(
                                    start = PageMetrics.HPad,
                                    end = PageMetrics.HPad,
                                    top = 8.dp,
                                    bottom = 96.dp,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (isNowPlaying && heroItem != null) {
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "now-hero") { hero() }
                                }
                                item(span = { GridItemSpan(maxLineSpan) }, key = "play-all") { playAll() }
                                items(shownMembers, key = { it.id }) { item ->
                                    val isSelected = selection.contains(item.id)
                                    // 「最近播放」呈选中态：蓝竖条 + 淡蓝底。
                                    // 与本地卡片不同，这里逐条显示观看进度：当前项用实时位置，其余读历史续播位置。
                                    val isRecentItem = recentId == item.id
                                    val isCurrent = playerState.item?.id == item.id
                                    val mediaTotal = rememberMediaDuration(item)
                                    val total = if (isCurrent && playerState.durationMs > 0L) {
                                        playerState.durationMs
                                    } else {
                                        mediaTotal
                                    }
                                    val resumeMs = if (isCurrent) {
                                        // 只让当前这一行订阅 200ms 进度流，避免整页随进度重组。
                                        Playback.positionMs.collectAsStateWithLifecycle().value
                                    } else {
                                        // 订阅历史表：删除观看记录后这一行的进度条立刻消失
                                        rememberResumePosition(item)
                                    }
                                    val progressRatio = if (total > 0L && resumeMs > 0L) {
                                        (resumeMs.toFloat() / total).coerceIn(0f, 1f)
                                    } else 0f
                                    val interaction = remember { MutableInteractionSource() }
                                    val pressed by interaction.collectPressedWithTap()
                                    val shape = RoundedCornerShape(PageMetrics.CardRadius)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            // 移除条目后下方平滑补位，曲线与页面转场同一套
                                            .animateItem(
                                                fadeInSpec = tween(180, easing = PageMotion.Easing),
                                                placementSpec = tween(220, easing = PageMotion.Easing),
                                                fadeOutSpec = tween(150, easing = PageMotion.Easing),
                                            )
                                            .then(
                                                if (selection.active) {
                                                    Modifier.selectionCardOutline(
                                                        selected = isSelected,
                                                        selecting = true,
                                                        pressed = pressed,
                                                    )
                                                } else if (isRecentItem) {
                                                    // 「最近播放」整卡染一层淡色，按压再叠一层统一淡片
                                                    Modifier
                                                        .appGlassSurface(shape, tinted = true)
                                                        .glassPressOverlay(pressed, shape, foreground = true)
                                                } else Modifier.mediaCardOutline(pressed = pressed)
                                            )
                                            .combinedClickable(
                                                interactionSource = interaction,
                                                indication = null,
                                                role = Role.Button,
                                                onClickLabel = if (selection.active) "选中/取消选择" else "播放",
                                                onLongClickLabel = "选择",
                                                onLongClick = { selection.enter(item.id) },
                                            ) {
                                                if (selection.active) selection.toggle(item.id) else flashPlayAt(item)
                                            }
                                            .padding(horizontal = 10.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        // 左侧蓝色竖条：仅最近播放项显示，用一个零宽占位对齐其他行
                                        Box(Modifier.width(3.dp).height(40.dp)) {
                                            if (isRecentItem && !selection.active) {
                                                Box(
                                                    Modifier
                                                        .width(3.dp)
                                                        .height(40.dp)
                                                        // 圆角走 background 的 outline，不建离屏图层
                                                        .background(
                                                            MaterialTheme.colorScheme.primary,
                                                            RoundedCornerShape(2.dp),
                                                        ),
                                                )
                                            }
                                        }
                                        Spacer(Modifier.size(8.dp))
                                        // 图位与本地 / 网络文件夹一致：复用 ListRowThumbWidth/Height
                                        // （120×72），避免以后改文件夹时这里漏改。宽度定死、高度按
                                        // 120:72 的比例保底，行被 2 行标题撑高时图不再被拉伸，
                                        // 大字号下也不会把标题挤扁。
                                        // 不能只用 heightIn：列表 item 的高度是不设上限的，
                                        // 上下没有边界时 VideoThumb 内部 fillMaxSize 的图会量到 0 高，
                                        // 所以比例仍然要给，heightIn 只负责保底。
                                        VideoThumb(
                                            item,
                                            Modifier
                                                .width(ListRowThumbWidth)
                                                .heightIn(min = ListRowThumbHeight)
                                                .aspectRatio(ListRowThumbWidth.value / ListRowThumbHeight.value),
                                            cornerRadius = PageMetrics.ThumbRadius,
                                        )
                                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                            Text(
                                                // 统一换行规则（见 TextWrap.kt）
                                                text = wrapText(item.title),
                                                style = MaterialTheme.typography.titleSmall.copy(lineBreak = WrapLineBreak),
                                                // 与本地/网络列表行一致：标题最多三行
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (total > 0L) {
                                                Spacer(Modifier.height(2.dp))
                                                Text(
                                                    if (progressRatio > 0f) {
                                                        "${Formats.formatDuration(resumeMs)} / ${Formats.formatDuration(total)}"
                                                    } else {
                                                        Formats.formatDuration(total)
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (isRecentItem) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    },
                                                    maxLines = 2,
                                                )
                                            }
                                            // 只有真有观看进度的视频才画进度条，不只是当前播放项。
                                            // 看过 0 秒的视频（没点开过）不画：否则每条都挂一根空的灰色轨道。
                                            if (progressRatio > 0f) {
                                                Spacer(Modifier.height(4.dp))
                                                com.yaoahos.mypureplayer.ui.components.WatchProgressBar(
                                                    progress = { progressRatio },
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(3.dp),
                                                    // 全站观看进度统一用主题色；「正在播放」也只靠卡片本身区分
                                                    color = MaterialTheme.colorScheme.primary,
                                                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!isNowPlaying) {
                GlassFab(
                    onClick = { addSheetOpen = true },
                    contentDescription = "添加视频",
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = FabInsets.margin, bottom = FabInsets.margin),
                )
            }
        }
    }

    // 排序面板取消后还原滚动位置：必须等回滚的排序重组提交后再滚。
    // 原来在 onDismiss 里直接 scrollToItem(index, offset)，那时列表还是预览的
    // 新排序、回滚尚未生效，index 指向的是错的 item —— 就是"经常还原不准"的根因。
    var sortRestoreToken by remember { mutableStateOf(0) }
    LaunchedEffect(sortRestoreToken) {
        if (sortRestoreToken == 0) return@LaunchedEffect
        val (index, offset) = sortScrollSnapshotPlaylist ?: return@LaunchedEffect
        if (gridMode) playlistGridState.scrollToItem(index, offset)
        else playlistListState.scrollToItem(index, offset)
        sortScrollSnapshotPlaylist = null
    }

    // 排序面板：预览实时生效，确定后整体写回成员顺序
    if (sortSheetOpen) {
        SortLayoutSheet(
            onDismiss = {
                // 全站统一：取消清掉独立预览态（排序自动回到持久化的 sortKey），
                // 并按打开面板前的快照还原滚动位置，不留在页首。
                previewSort = null
                previewGrid = null
                // 只请求还原，真正滚动交给上面的 LaunchedEffect，待回滚重组后执行。
                if (sortScrollSnapshotPlaylist != null) sortRestoreToken++
                sortSheetOpen = false
            },
            title = "排列与排序",
            showLayout = true,
            initialGrid = gridMode,
            initialSort = sortKey,
            initialAscending = ascending,
            entries = listOf(SortKey.NAME, SortKey.DATE, SortKey.DURATION, SortKey.SIZE),
            onPreview = { grid, key, asc ->
                previewSort = key to asc
                previewGrid = grid
                // 全站统一：预览即跳页首；按刚选中的布局模式选对应 state。
                scope.launch {
                    if (grid) playlistGridState.scrollToItem(0) else playlistListState.scrollToItem(0)
                }
            },
            onApply = { grid, key, asc ->
                val ordered = sortedVideos(allMembers, key, asc)
                sortKey = key
                ascending = asc
                gridMode = grid
                previewSort = null
                previewGrid = null
                sortScrollSnapshotPlaylist = null
                sortSheetOpen = false
                // 全站统一：确定保留新序并停在页首（预览已跳过，这里再兜一次防止
                // 用户点选项后先滚动、再点确定的边界情况）。
                scope.launch {
                    if (grid) playlistGridState.scrollToItem(0) else playlistListState.scrollToItem(0)
                }
                scope.launchUi {
                    if (appSettings.layoutAllLevels) {
                        // 全局模式：写页面级全局设置，对所有播放列表生效
                        Graph.settings.setPlaylistGrid(grid)
                        Graph.settings.setPlaylistSort(key.name, asc)
                    } else {
                        // 逐层模式：只写当前播放列表自己的排列与排序，其它播放列表保持原样
                        Graph.levelLayouts.put(
                            levelKey,
                            LevelLayout(
                                grid = grid,
                                sort = key.name,
                                ascending = asc,
                            ),
                        )
                    }
                }
                if (isNowPlaying) {
                    Playback.reorderQueue(ordered)
                } else {
                    scope.launchUi { Graph.playlists.reorder(playlistId, ordered) }
                }
                // 不弹提示：面板里每次点选都已实时预览，确定后列表立刻按新顺序重排，
                // 结果本身就是反馈；其余五个排序面板入口也都不弹。
            },
        )
    }

    infoItem?.let { MediaInfoDialog(item = it, onDismiss = { infoItem = null }) }

    pendingHistoryDelete?.let { targets ->
        ConfirmDialog(
            title = "删除观看记录",
            message = "已选中的 ${targets.size} 个视频的观看记录将被删除，视频仍保留在列表里。",
            confirmText = "删除",
            destructive = true,
            onConfirm = {
                pendingHistoryDelete = null
                com.yaoahos.mypureplayer.playback.Playback.suppressProgressRewrite(targets.map { it.id })
                scope.launchUi {
                    val n = Graph.history.removeAll(targets.map { it.id })
                    Notice.success(if (n > 0) "已删除 $n 条观看记录" else "没有可删除的观看记录")
                }
                selection.exit()
            },
            onDismiss = { pendingHistoryDelete = null },
        )
    }

    pendingRemove?.let { ids ->
        ConfirmDialog(
            title = if (isNowPlaying) "移出正在播放" else "从列表移除",
            message = if (isNowPlaying) {
                "已选中的 ${ids.size} 个视频将从正在播放移除，不会删除本地文件。"
            } else {
                "已选中的 ${ids.size} 个视频将从「$title」移除，不会删除本地文件。"
            },
            confirmText = "移除",
            destructive = true,
            onConfirm = {
                if (isNowPlaying) {
                    ids.mapNotNull { id -> queue.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
                        .sortedDescending()
                        .forEach { Playback.removeAt(it) }
                    pendingRemove = null
                    selection.exit()
                    Notice.success("已移出正在播放")
                } else {
                    scope.launchUi {
                        Graph.playlists.removeVideos(playlistId, ids)
                        pendingRemove = null
                        selection.exit()
                        Notice.success("已移除 ${ids.size} 个视频")
                    }
                }
            },
            onDismiss = { pendingRemove = null },
        )
    }

    if (pendingClear) {
        ConfirmDialog(
            title = if (isNowPlaying) "清空正在播放" else "清空列表",
            message = "确定清空「$title」中的 ${allMembers.size} 个视频吗？不会删除本地文件。",
            confirmText = "清空",
            destructive = true,
            onConfirm = {
                if (isNowPlaying) Playback.clearQueue()
                else scope.launchUi { Graph.playlists.reorder(playlistId, emptyList()) }
                pendingClear = false
                selection.exit()
                Notice.success("已清空「$title」")
            },
            onDismiss = { pendingClear = false },
        )
    }

    if (addSheetOpen) {
        AddVideoSheet(
            videos = videos,
            servers = servers,
            onDismiss = { addSheetOpen = false },
            // 本机与网络一样：先进整页来源选择，再进目录选视频。不是弹窗。
            onLocal = {
                addSheetOpen = false
                navController.navigateOnce(
                    Routes.localFolderPicker(targetPlaylist = if (isNowPlaying) "" else playlistId)
                )
            },
            onNetwork = { addSheetOpen = false; serverPickerOpen = true },
        )
    }

    if (serverPickerOpen) {
        GlassChoiceDialog(title = "选择共享位置", onDismiss = { serverPickerOpen = false }) {
            // 同上：只保留弹窗自己画的标题
            LazyColumn(
                Modifier.heightIn(max = 280.dp),
                verticalArrangement = Arrangement.spacedBy(ChoiceItemGap),
            ) {
                items(servers, key = { it.id }) { server ->
                    GlassChoiceRow(
                        icon = Icons.Rounded.Cloud,
                        title = server.name,
                        subtitle = server.displayHost,
                    ) {
                        serverPickerOpen = false
                        navController.navigateOnce(
                            Routes.smb(
                                server.id,
                                server.rootPath,
                                addMode = true,
                                targetPlaylist = if (isNowPlaying) "" else playlistId,
                            )
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                GlassDialogButton(onClick = { serverPickerOpen = false }) { Text("取消") }
            }
        }
    }
}

/**
 * 「正在播放」详情页顶部的当前播放内容：缩略图 + 播放状态 + 标题 + 实时进度，
 * 与旧的播放列表顶部展示一致。整张卡可点，点一下回到播放器。
 */
@Composable
private fun NowPlayingHero(
    current: VideoItem?,
    playing: Boolean,
    durationMs: Long,
    count: Int,
    onClick: () -> Unit,
) {
    if (current == null) return
    // 200ms 进度流只驱动这张卡片，不让它把整个列表（含所有卡片）一起重组。
    val positionMs by Playback.positionMs.collectAsStateWithLifecycle()
    val accent = com.yaoahos.mypureplayer.ui.components.appGlass().accent
    val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    // 按参照图布局：左侧缩略图 + 中间「状态 / 标题 / 位置·时长」+ 右侧「▶ 播放页」按钮，
    // 底部一条进度线。标题允许两行，时间必须单行——位置与时长之间若塞换行，
    // 会在斜杠后断开成「00:02 /」和「01:19」两行，看着像排版出错。
    // 整卡不再是点击区，进播放页统一走右侧那个明确的按钮。
    val statusLine = if (playing) "正在播放" else "已暂停"
    val timeLine = if (durationMs > 0L) {
        "${Formats.formatDuration(positionMs)} / ${Formats.formatDuration(durationMs)}"
    } else {
        ""
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .appGlassSurface(RoundedCornerShape(PageMetrics.CardRadius), strong = true)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 92.dp, height = 58.dp)) {
                VideoThumb(current, Modifier.fillMaxSize(), cornerRadius = PageMetrics.ThumbRadius)
            }
            Spacer(Modifier.size(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    statusLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = accent,
                    maxLines = 1,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    // 统一换行规则（见 TextWrap.kt）
                    text = wrapText(current.title),
                    style = MaterialTheme.typography.titleSmall.copy(lineBreak = WrapLineBreak),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (timeLine.isNotEmpty()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        timeLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        // 位置 / 时长是一整串，宽度不够时宁可省略也不能折行
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.size(8.dp))
            // 「▶ 播放页」：明确的进播放器入口，替代之前整卡点击
            Row(
                modifier = Modifier
                    .background(accent.copy(alpha = 0.16f), RoundedCornerShape(24.dp))
                    .glassPressable(role = Role.Button, radius = 24.dp, onClick = onClick)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.size(6.dp))
                Text(
                    "播放页",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        // 没开始播（位置还是 0）时不画空轨道：与列表行、宫格卡片的判断保持一致。
        if (durationMs > 0L && positionMs > 0L) {
            Spacer(Modifier.height(8.dp))
            com.yaoahos.mypureplayer.ui.components.WatchProgressBar(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
            )
        }
    }
}
