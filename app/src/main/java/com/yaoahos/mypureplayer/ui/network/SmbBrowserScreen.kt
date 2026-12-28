package com.yaoahos.mypureplayer.ui.network

import androidx.activity.compose.BackHandler

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.yaoahos.mypureplayer.ui.components.Alerts
import com.yaoahos.mypureplayer.ui.components.WrapLineBreak
import com.yaoahos.mypureplayer.ui.components.wrapText
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.flashClick
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.ui.state.ToggleableState
import com.yaoahos.mypureplayer.ui.LocalAddPlaylistSelection
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.NaturalOrder
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.SmbErrors
import com.yaoahos.mypureplayer.data.SmbEntry
import com.yaoahos.mypureplayer.data.SmbPath
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.ui.FileLocation
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.DurationBadge
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.FolderInfoDialog
import com.yaoahos.mypureplayer.ui.components.GlassEdge
import com.yaoahos.mypureplayer.ui.components.VideoThumb
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.appGlassBar
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.components.MediaFolderGridCard
import com.yaoahos.mypureplayer.ui.components.MediaSectionLabel
import com.yaoahos.mypureplayer.ui.components.ListRowContainer
import com.yaoahos.mypureplayer.ui.components.ListSelection
import com.yaoahos.mypureplayer.ui.components.MediaFolderRow
import com.yaoahos.mypureplayer.ui.components.MediaInfoDialog
import com.yaoahos.mypureplayer.ui.components.MediaSortDraft
import com.yaoahos.mypureplayer.ui.components.MediaSortDraftSaver
import com.yaoahos.mypureplayer.ui.components.mediaDuration
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.components.PlaylistTargetSheet
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.selectionCounts
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.PullRefreshBox
import com.yaoahos.mypureplayer.ui.components.ScrollableFill
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.SortLayoutSheet
import com.yaoahos.mypureplayer.ui.components.adaptiveMediaGridCells
import com.yaoahos.mypureplayer.ui.components.listRowMinSize
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.VideoGridCard
import com.yaoahos.mypureplayer.ui.components.VideoListRow
import com.yaoahos.mypureplayer.ui.components.rememberRestoredGridState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yaoahos.mypureplayer.ui.openPlayer

/**
 * SMB 目录浏览。
 *
 * 风格与本地页保持一致：搜索 / 排序 / 宫格列表、真实缩略图、长按操作面板。
 * 网络资源只读 —— 面板里只有播放、加入播放列表、信息，没有重命名 / 复制 / 删除 / 保险箱。
 * 自身及所有子目录都没有视频的文件夹直接隐藏。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmbBrowserScreen(
    navController: NavHostController,
    serverId: Long,
    initialPath: String,
    addMode: Boolean = false,
    targetPlaylist: String = "",
    /** 「在文件夹中显示」带来的目标视频标识；命中该卡片则高亮并滚动到它。 */
    focus: String = "",
) {
    // 目录层级完全由 NavHost 返回栈承载：每进一层压一个 smb 目的地、返回逐级 pop。
    // 无论是从网络首页正常浏览，还是「在文件夹中显示」跳进深层目录（进入时已把
    // 从共享根到目标的每一级都压进栈），这里看到的都只是当前这一层，转场只有 NavHost
    // 那一套（PageMotion），不再有 jump 分支 / 页内 AnimatedContent / 手改 zIndex。
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    // 待用户选择目标列表的视频；非空时弹出 PlaylistTargetSheet。
    // 路由带了 targetPlaylist（从播放列表进入）时直接加入，不再弹选择器。
    var pendingAdd by remember { mutableStateOf<List<VideoItem>?>(null) }
    suspend fun commitAdd(targetId: String, name: String, items: List<VideoItem>) {
        if (items.isEmpty()) return
        // 与历史页、起播预检同一道口径：真查一遍再决定谁能进来。
        //
        // 原来只查目录缓存，而缓存在「这目录没缓存」时是放行的 —— 于是刚在 服务端 上
        // 删掉的视频还能被加进列表，且没有任何提示。这里按目录分组、每目录列一次，
        // 本次加入的条目本来就来自当前目录，实际就是复用刚列过的那一份。
        val blocked = withContext(Dispatchers.IO) { FileLocation.verifyBatch(items) }
        val alive = items.filter { it !in blocked }
        if (alive.isEmpty()) {
            val reason = blocked.values.firstOrNull() ?: "所选视频无法访问"
            Alerts.error(reason, FileLocation.titleFor(reason, alive.firstOrNull() ?: items.first()))
            return
        }
        if (alive.size < items.size) {
            Notice.warn("已跳过 ${items.size - alive.size} 个无法访问的视频")
        }
        if (targetId.isEmpty()) {
            Playback.addToQueue(alive)
            Notice.queueAdd(alive.size)
        } else {
            Notice.playlistAdd(name, Graph.playlists.addVideos(targetId, alive))
        }
    }
    /** 目标已由路由指定（从播放列表进入）就直接加入并返回；否则弹目标选择器。 */
    suspend fun commitOrAsk(items: List<VideoItem>) {
        if (items.isEmpty()) return
        if (targetPlaylist.isNotBlank()) {
            val name = Graph.playlists.playlists.value
                .firstOrNull { it.id == targetPlaylist }?.name.orEmpty()
            commitAdd(targetPlaylist, name, items)
            if (!navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                navController.navigateOnce(Routes.playlistDetail(targetPlaylist)) {
                    launchSingleTop = true
                    popUpTo(Routes.PLAY) { inclusive = false }
                }
            }
        } else {
            pendingAdd = items
        }
    }
    val settings by Graph.settings.settings.collectAsStateWithLifecycle(initialValue = Graph.settings.currentOrNull() ?: AppSettings())
    // 最近播放那一条：视频按 id 对上，目录按路径前缀判断（网络目录是多层的，
    // 每一级都要能顺着颜色退回去）
    val lastPlayedId = settings.lastRemotePlayedId
    val lastPlayedPath = settings.lastRemotePlayedPath
    // 「删除历史」按选中视频是否有观看记录决定是否置灰
    val history by Graph.history.history.collectAsStateWithLifecycle()
    var server by remember(serverId) { mutableStateOf(Graph.servers.byId(serverId)) }
    // 本实例显示的目录就是路由参数里的那一层；每层一个独立目的地，预填缓存按它取，
    // 返回时露出的是栈里已有的父目录实例，不会「先画下层再跳成正确内容」。
    val path = initialPath.ifBlank { server?.rootPath ?: "smb:///" }
    // 进出文件夹是新路由实例：用内存缓存同步预填列表与加载态，
    // 第一帧即有内容，不会闪「加载中/刷新图标」（cachedList 是纯内存查找，组合期调用安全）
    var entries by remember(server?.id, path) {
        val srv = Graph.servers.byId(serverId)
        val cached = srv?.let { SmbClient.cachedList(it, path) }
        mutableStateOf(cached?.let { SmbClient.videoOnly(it) } ?: emptyList())
    }
    var loading by remember(server?.id, path) {
        val srv = Graph.servers.byId(serverId)
        mutableStateOf(srv == null || SmbClient.cachedList(srv, path) == null)
    }
    // 只有用户主动下拉刷新才让顶部弧线转圈；进文件夹/首开不闪
    var refreshing by remember { mutableStateOf(false) }
    // 本次 reload 是不是下拉手势发起的：它决定「顶部转圈」还是「内容区转圈」，
    // 两者只能有一个在转（否则同屏两个加载指示，看起来像卡住又像在加载）
    var pullReload by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }
    // 列目录是一次阻塞式网络调用：连续下拉会让多次 list 同时打 服务端，
    // 谁最后结束谁清 spinner，转圈就被拖到最慢那次。同一时刻只允许一次在飞。
    //
    // **用 Mutex 而不是「mutableStateOf + while(delay(60))」**（2026-12-06）：
    // 原实现每 60ms 唤醒一次主线程轮询，而且 reloadRunning 是 mutableState，
    // 每次置位/收旗都触发重组。实测这一条造成：
    //   · gfxinfo 的 High input latency 高达 302 次
    //   · 进入目录的慢帧里「帧外占用」占 60~68ms（帧总耗时 80ms 里的大头）
    // Mutex 在挂起时完全不唤醒线程，锁本身也不参与 View 的状态快照，
    // 语义完全等价（等上一轮收尾再继续），但不再有任何轮询开销。
    val reloadMutex = remember { kotlinx.coroutines.sync.Mutex() }
    var reloadRunning by remember { mutableStateOf(false) }
    val levelKey = com.yaoahos.mypureplayer.data.LevelLayoutRepo.smbKey(serverId, path)
    val levelLayouts by Graph.levelLayouts.layouts.collectAsStateWithLifecycle()
    // 全局模式读设置；逐层模式优先读本目录保存值，没改过则沿用全局当前值作为起点
    fun initialLayout(): com.yaoahos.mypureplayer.data.LevelLayout {
        if (!settings.layoutAllLevels) {
            levelLayouts[levelKey]?.let { return it }
        }
        return com.yaoahos.mypureplayer.data.LevelLayout(
            grid = settings.smbBrowserGrid,
            sort = settings.smbBrowserSort,
            ascending = settings.smbBrowserAscending,
        )
    }
    val initial = initialLayout()
    var gridMode by rememberSaveable { mutableStateOf(initial.grid) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var sortName by rememberSaveable { mutableStateOf(initial.sort) }
    var ascending by rememberSaveable { mutableStateOf(initial.ascending) }
    LaunchedEffect(
        settings.smbBrowserSort, settings.smbBrowserAscending, settings.smbBrowserGrid,
        settings.layoutAllLevels, levelLayouts[levelKey],
    ) {
        val sync = initialLayout()
        sortName = sync.sort
        ascending = sync.ascending
        gridMode = sync.grid
    }
    // 面板的预览会立刻改进上面的正式设置（按一下排序就变了），快照若在旋转时丢掉，
    // 再点「取消」回滚到的就是被预览改过的值 —— 回不到打开面板之前。
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    var sortDraft by rememberSaveable(stateSaver = MediaSortDraftSaver) { mutableStateOf<MediaSortDraft?>(null) }
    var infoItem by remember { mutableStateOf<VideoItem?>(null) }
    // 待确认的「删除历史」目标：只清观看记录，不动 服务端 文件
    var pendingHistoryDelete by remember { mutableStateOf<List<VideoItem>?>(null) }
    var infoFolder by remember { mutableStateOf<Pair<SmbEntry, List<VideoItem>>?>(null) }
    // 长按只进入选择态，动作集中在顶栏 + 底部操作栏。
    val localSelection = remember { ListSelection() }
    // 添加模式用挂在根部的共享选择态（与指定扫描范围同策略）：下钻进子文件夹、
    // 返回上一级都不丢勾选，内层选了视频/子夹时外层文件夹显示「部分已选」。
    val selection = if (addMode) LocalAddPlaylistSelection.current else localSelection

    LaunchedEffect(serverId) {
        if (server == null) {
            Graph.servers.load()
            server = Graph.servers.byId(serverId)
        }
    }

    val activeServer = server

    // 返回的唯一定义：顶栏返回按钮与系统返回键都走这里。
    // 目录层级就是返回栈，一律 popBackStack —— 退到父目录、再退到网络首页，
    // 动画与全站页面转场完全一致（PageMotion）。
    fun stepBack() {
        navController.popBackStack()
    }

    LaunchedEffect(activeServer?.id, path, reloadKey) {
        val srv = activeServer ?: return@LaunchedEffect
        // 同一目录同时只允许一次列目录在飞：阻塞式 smbj 调用不会因为协程取消而中断，
        // 多次叠加会一起抢连接，spinner 要等最慢那次才停。
        //
        // 但**不能一看到忙就直接 return**：切换目录时旧的 LaunchedEffect 被取消、
        // 新的立刻启动，此刻旧协程的 finally 还来不及把旗放下 —— 新目录的加载被
        // 这一行挡掉后就不会再触发，页面一直空着。用户看到的就是「网络列表经常
        // 刷不出来，返回重进又立马正常」。正确做法是等上一轮收尾再继续。
        // 等上一轮列目录收尾：挂起等待，不轮询主线程
        reloadMutex.lock()
        reloadRunning = true
        error = null
        // 只有下拉刷新（reloadKey 递增且来自下拉手势）才驱动顶部弧线；
        // 进文件夹/首开走缓存静默刷新，不再闪图标
        val isPull = pullReload
        pullReload = false
        try {
            if (isPull) refreshing = true
            // 先用缓存把列表画出来：进出文件夹、从播放页返回都是瞬开，
            // 后台再刷新（下拉刷新会带 force 真正去打一次 服务端）。
            val cached = SmbClient.cachedList(srv, path)
            if (cached != null) {
                entries = SmbClient.videoOnly(cached)
                loading = false
            } else {
                loading = true
            }
            // 列目录不再套软件自设的短超时：20s 的等待上限会在连接慢或服务端
            // 刚唤醒时把正常请求误判成「网络位置响应超时」。真正的失败与耗时
            // 交给 SMB 协议自身的超时（建连 8s、读写 45s）给出，这里只在
            // 「有缓存且是下拉刷新」时给一个宽松上限，避免网络卡死时协程永挂。
            // 协议自身已把控制类请求收紧到秒级（建连 4s、事务 3s、读 25s），且
            // SmbClient.withConnection 自身只重建一次连接；这里保险 18s，让
            // 「进入目录」最坏也能在 2 次建连+列表失败后及时出结论，不再干等 180s。
            val listTimeout = if (cached != null) 12_000L else 18_000L
            val listed = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(listTimeout) {
                    SmbClient.list(srv, path, force = isPull)
                }
            }
                // 取消不是失败：否则缓存为空时会把"取消"误报成错误页。
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            when {
                listed.isFailure -> {
                    if (cached == null) {
                        val msg = SmbErrors.describe(srv, listed.exceptionOrNull()!!)
                        // 同一类失败统一走居中弹窗：能退就退回上一页再弹（不留空页面），
                        // 栈底无处可退时只把同一句话留作页面错误态，避免两种样式混用。
                        error = msg
                        navController.popBackStack()
                        Alerts.error(msg, Alerts.Title.LOCATION)
                    }
                }
                listed.getOrNull() == null -> {
                    if (cached == null) {
                        val msg = SmbErrors.describe(srv, java.io.IOException("文件夹列表超时"))
                        error = msg
                        navController.popBackStack()
                        Alerts.error(msg, Alerts.Title.LOCATION)
                    }
                }
                else -> entries = SmbClient.videoOnly(listed.getOrNull()!!)
            }
        } finally {
            // 任何路径（包括外部取消）都要收旗，否则会一直转圈
            loading = false
            refreshing = false
            reloadRunning = false
            runCatching { reloadMutex.unlock() }
        }
    }

    // 进入目录即恢复封面抽帧（播放网络视频时会临时暂停，把通道让给首帧）
    LaunchedEffect(Unit) { Thumbnails.resumeRemoteThumbs() }

    // 转场期间暂停**现生成**缩略图（2026-12-09 新增，与本地页同一套）。
    //
    // 网络抽帧单张要读 4MB 片段再做 4K 解码，比本地系统图重一个量级。进一个大目录时
    // 首屏二十多张卡若在滑入动画期间一起开工，实测卡顿率 31~38%、90 分位 850ms、
    // 线程数从 44 涨到 118（`DefaultDispatcher` 独占 71 个）。
    //
    // 暂停的只是「现生成」：磁盘/内存命中的图照常立刻返回，卡片一出现就有图；
    // 落位后 `resumeLocalThumbs` 自增版本号，没图的卡片自动补，不需要用户重进。
    LaunchedEffect(path) {
        Thumbnails.pauseLocalThumbs()
        try {
            kotlinx.coroutines.delay(320L)
        } finally {
            Thumbnails.resumeLocalThumbs()
        }
    }

    androidx.compose.runtime.DisposableEffect(Unit) {
        // 浏览期间保持 Wi-Fi 低延迟：否则 2.4G 省电会把每个 SMB 往返拖到 20ms 以上，
        // 列目录、抽帧、播放首帧全跟着慢（详见 WifiPerf 的说明）。
        com.yaoahos.mypureplayer.data.WifiPerf.acquire(context)
        onDispose {
            // 离开页面：**不再广播唤醒**，但也不取消已经排队的抽帧。
            //
            // 原来这里调 `cancelPendingThumbs()`，理由是「旧目录任务堵死队列，重置缩略图
            // 排不进队」。真机实测（2026-12-09）证明代价远大于收益：
            //
            //  · `DisposableEffect(Unit)` 的 onDispose 不只在「退出目录」时触发 ——
            //    点进播放页、切到历史/播放列表、页面转场重建，都会执行到这里；
            //  · 那一刻整批抽帧任务被 cancel。它们往往已经读完 4.4MB 数据、正要解码，
            //    取消后这一轮流量白费、结果不落盘；
            //  · 用户回到列表看到的是「一屏 28 集只有 2 集有图，其余全是灰色图标」，
            //    比取消之前更糟，而且再也不会自愈（任务已经没了）。
            //
            // 排队问题改用另一种方式解决：`inflight` 里已有任务时 `computeIfAbsent`
            // 会复用、不会重复创建；并发由 `remoteSemaphore` 限住（2 路），旧任务最多
            // 再跑几秒就结束。真出现「重置缩略图排不进队」，让它在后面等一会也比
            // 「整屏永远没图」好。
            com.yaoahos.mypureplayer.data.WifiPerf.release()
        }
    }

    // 每次进入目录，给这一批网络视频一次重新生成缩略图的机会。
    // 旧逻辑对「连续两次取不出画面」落盘失败标记（有效期一周），用户第一次进目录时
    // 网络抖动被误判后，之后再进同一个文件夹也永远只剩图标。
    // 一次进入目录只 toVideoItems 一次，结果给下面复用（2026-12-06）。
    // 原来 LaunchedEffect 里算一次、`videos` 的 remember 里又算一次，两次都在主线程；
    // 目录里视频多时（一屏之外还有几十上百条），map + sort 的成本翻倍。
    val videoItems = remember(entries, path, activeServer?.id) {
        activeServer?.let { SmbClient.toVideoItems(it, entries, path) } ?: emptyList()
    }

    // 缩略图不再「整目录自启动」（2026-12-17 用户明确指出）。
    // 旧实现进目录就把第 13 条起的全目录一次性塞进后台队列，没滑到的
    // 下方卡片会提前出图 —— 正是用户反复纠正的「纯插队」。
    // 现在只登记「已经滑到过」的条目（见下方基于滚动状态的 snapshotFlow），
    // 且仍走同一条全局 FIFO，先见先得不变；已登记条目离页后继续跑，
    // 不会回归「退首页后这批就再也不新增」。

    val sortKey = remember(sortName) { runCatching { SortKey.valueOf(sortName) }.getOrDefault(SortKey.NAME) }
    // 网络视频的时长靠抽帧补出来，补一条重排一次；其他排序方式不受影响
    val durationVersion by Thumbnails.durationVersion.collectAsStateWithLifecycle()
    val durationTick = if (sortKey == SortKey.DURATION) durationVersion else 0
    val videos = videoItems
    val filteredVideos = remember(videos, query, sortKey, ascending, durationTick) {
        val base = videos.filter { query.isBlank() || it.title.contains(query, ignoreCase = true) }
        val comparator: Comparator<VideoItem> = when (sortKey) {
            SortKey.NAME -> compareBy(NaturalOrder) { it.title }
            SortKey.DATE -> compareBy { it.dateModified }
            SortKey.DURATION -> compareBy { mediaDuration(it) }
            SortKey.SIZE -> compareBy { it.sizeBytes }
        }
        base.sortedWith(if (ascending) comparator else comparator.reversed())
    }
    val folders = remember(entries) { entries.filter { it.isDirectory } }
    val filteredFolders = remember(folders, query, sortKey, ascending) {
        val base = folders.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
        val cmp: Comparator<SmbEntry> = when (sortKey) {
            SortKey.NAME -> compareBy(NaturalOrder) { it.name }
            SortKey.DATE -> compareBy { it.lastModified }
            SortKey.SIZE -> compareBy { it.sizeBytes }
            // 文件夹没有时长：按名称兜底，至少不会是服务器返回的乱序
            SortKey.DURATION -> compareBy(NaturalOrder) { it.name }
        }
        base.sortedWith(if (ascending) cmp else cmp.reversed())
    }
    // 文件夹与视频始终混排展示，不再区分浏览方式
    val visibleVideos = filteredVideos

    // **按列表顺序注册缩略图排队序号**（2026-12-14 用户方案「按列表顺序依次出图」）。
    //
    // 为什么必须在这里做、且必须用 remember（同步）而不是 LaunchedEffect：
    //
    //  1. 卡片是在 `LazyGrid/Column` 里各自 `LaunchedEffect` 启动的，
    //     Compose 不保证这些 effect 的执行先后与列表顺序一致；
    //     而且一旦切到 `Dispatchers.IO` 就被线程池打散。
    //     真机实测把序号分配放进 load 之后，出图顺序变成
    //     E05→E02→E03→E06→E04→E01（完全乱序）。
    //
    //  2. 改用 LaunchedEffect 也不够：它的执行时机在**组合之后**，
    //     此时卡片早已各自跑完兜底分配。真机日志确认卡片拿到的是
    //     E01=1 / E05=7 / E04=8 / E06=9 / E02=10 / E03=11 ——
    //     正是「卡片进入顺序」，不是列表顺序。
    //
    //  3. 组合是自上而下的：这个 remember 所在的位置在 LazyGrid 子项之前，
    //     所以它**一定先于任何卡片执行**。配合 index 升序，序号就是视觉顺序。
    //
    // 每次列表变化（换目录、改排序、搜索）都会重新登记，因此滚动新增的条目
    // 只拿到「当前最大 + 1」，天然排在已在排队的条目之后 —— 这正是用户要的
    // 「后续下滑出现的视频依次按顺序排列」。
    // 进入这一层目录时重置三轮计数（同目录内排序/搜索不会重置，防止无限重试）；
    // 必须放在 registerQueueOrder 之前：reset 会清目录积压表，若在后面会把
    // 刚登记的条目清掉（2026-12-28 「出到一半停住」补排修复配套）。
    remember(initialPath) {
        Thumbnails.resetExtractRounds()
    }
    // **加入播放列表模式不登记队列**（2026-12-28 深度自检）：该模式卡片传
    // allowGenerate=false（不生成缩略图）。不登记就不分配序号，避免无谓写
    // requestSeqs 与后续补排逻辑把「只是来勾选视频」的条目当待生成对象。
    // 保持 remember 无条件调用（只在 lambda 内判 addMode），避免条件组合
    // 改变 remember 槽位导致后续状态错位。
    remember(visibleVideos, addMode) {
        if (!addMode) Thumbnails.registerQueueOrder(visibleVideos)
    }

    // 「在文件夹中显示」的定位描边只在刚跳进来时有意义：它标的是"你要找的就是这一条"。
    // 播完这条视频再返回，描边还亮着会被误认成多选选中态（用户 2026-11-27 反馈）。
    // 路由参数不可变，这里留一份可清空的状态；以 focus 作 key，换目标重新跳转时重新生效。
    var activeFocus by rememberSaveable(focus) { mutableStateOf(focus) }

    // 「在文件夹中显示」的目标定位：列表 state 必须在下面 activeServer 提前返回之前创建，
    // 否则服务器缺失时重组会跳过 remember、回来后 state 归属错位。
    val smbKeys = remember(filteredFolders, visibleVideos) {
        buildList {
            if (filteredFolders.isNotEmpty()) {
                add("h:folders")
                addAll(filteredFolders.map { "d${it.url}" })
            }
            if (visibleVideos.isNotEmpty()) {
                add("h:videos")
                addAll(visibleVideos.map { it.id })
            }
        }
    }
    val gridState = rememberRestoredGridState(smbKeys, smbKeys.isNotEmpty())
    // addMode 也走 LazyVerticalGrid(columns = listRowColumns())：宽屏分 2~3 列
    val listState = rememberRestoredGridState(smbKeys, smbKeys.isNotEmpty())
    val focusIndex = remember(visibleVideos, activeFocus) {
        if (activeFocus.isBlank()) -1
        else visibleVideos.indexOfFirst { FileLocation.matches(it, activeFocus) }
    }
    // 定位只做一次，避免从播放页返回后列表重载把用户滚动位置拽回 focus 条目
    var focusAppliedFor by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(activeFocus, focusIndex, visibleVideos.size, filteredFolders.size, gridMode, addMode) {
        if (focusIndex < 0 || activeFocus.isBlank() || focusAppliedFor == activeFocus) return@LaunchedEffect
        // 等目标出现在列表里（首帧可能还没加载完）再定位；瞬时滚动，不引入新动画。
        // 列表前面还有「文件夹」分区与若干文件夹行，得算上偏移；addMode 用的是另一种布局。
        //
        // 两个分区标题（「文件夹」「视频」）只在有文件夹时出现 —— 视频标题与文件夹分区
        // 是同一个 if 里的，没有子文件夹时列表里没有任何前置项。少算这一档会多滚两格，
        // 在宫格里正好把被定位的那一条滚出屏幕（看起来像没定位）。
        val headerItems = if (filteredFolders.isEmpty()) 0 else 2 + filteredFolders.size
        // addMode 与普通浏览的宫格/列表都是 LazyVerticalGrid（列表模式只是把格子缩到一行高），
        // 这里必须跟布局走。
        if (addMode) {
            listState.scrollToItem((headerItems + focusIndex).coerceAtLeast(0))
        } else {
            gridState.scrollToItem((headerItems + focusIndex).coerceAtLeast(0))
        }
        focusAppliedFor = activeFocus
    }

    // 切换排序 → **回到页面顶部**（2026-12-15 用户指出网络页漏了这一步）。
    //
    // 本地页早就有这套逻辑（LocalScreen 里同名实现），但网络页只在「在文件夹中显示」
    // 定位时滚动，排序变化后仍停在原偏移：用户看到的是「中间某条被挪到顶上」，
    // 第一屏不是排序结果的开头，动作像没生效。补上，语义与本地页保持一致。
    //
    // 只认「值真的变了」：首次组合时上一次等于当前值，自然不动；
    // 用 scrollToItem(0) 而非动画 —— 排序是立刻生效的操作，让用户看一屏条目闪过没有意义。
    // 回顶只在点「确定」时做（2026-12-17）：预览改排序值时不再隐式回顶，
    // 否则取消后无法回到打开面板前的位置。
    var sortScrollSnapshotNet by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    // **只给滑到过的条目入队**（2026-12-17，替代整目录自启动预热）。
    //
    // 已登记条目只增不减：离页后 prefetchJobs 跑在 workScope，所以退首页 /
    // 切目录时这批仍按原 FIFO 继续出图；没滑到的条目绝不入队，消除自启动。
    // 上下各留 4~6 条缓冲，避免快速滑动时卡片先于队列冷启动而闪图标。
    // allowRetry 必须对整批调用一次 —— 它内部每次调用都会自增 thumbVersion，
    // 逐条调用会重演「全局版本广播引发的请求风暴」。
    val warmedThumbs = remember(path, activeServer?.id) { mutableSetOf<String>() }
    LaunchedEffect(visibleVideos, filteredFolders.size, activeServer?.id, addMode) {
        // 加入播放列表模式只挑文件，不预热/生成缩略图，避免大目录加入时产生大量远端读取
        if (addMode) return@LaunchedEffect
        val srv = activeServer ?: return@LaunchedEffect
        snapshotFlow {
            // 分支内分别读取，避免 if/else 被推断成共同父类型 ScrollableState
            if (addMode) {
                listState.firstVisibleItemIndex to listState.layoutInfo.visibleItemsInfo.size
            } else {
                gridState.firstVisibleItemIndex to gridState.layoutInfo.visibleItemsInfo.size
            }
        }.collect { (first, count) ->
            val header = if (filteredFolders.isEmpty()) 0 else 2 + filteredFolders.size
            val from = (first - header - 4).coerceAtLeast(0)
            val to = (first + count - header + 6).coerceAtMost(visibleVideos.lastIndex)
            if (from > to) return@collect
            val fresh = (from..to).mapNotNull { visibleVideos.getOrNull(it) }
                .filter { it.id !in warmedThumbs }
            if (fresh.isEmpty()) return@collect
            fresh.forEach { warmedThumbs.add(it.id) }
            Thumbnails.allowRetry(context, fresh)
            Thumbnails.prefetch(context, fresh, srv)
        }
    }

    if (activeServer == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    /**
     * 播放视频，并撤掉「在文件夹中显示」的定位描边。
     *
     * 只有播的正是被定位的那一条才清：播别的视频时，描边指向的目标还在，仍然有用。
     * 宫格与列表两个分支共用，避免两处各写一遍又把语义写歪。
     */
    fun playFromFocus(item: VideoItem, play: () -> Unit) {
        if (FileLocation.matches(item, activeFocus)) activeFocus = ""
        play()
    }

    val selectedVideos = remember(visibleVideos, selection.ids) {
        visibleVideos.filter { selection.contains("v:${it.id}") }
    }
    val selectedFolders = remember(filteredFolders, selection.ids) {
        filteredFolders.filter { selection.contains("d:${it.url}") }
    }
    val selectedCount = selectedVideos.size + selectedFolders.size

    // 外层文件夹的三态：整夹勾选为 On；只勾了内层视频/子文件夹时为 Indeterminate，
    // 从子目录返回上一级就能一眼看出「这里面选过东西」，与指定扫描范围同口径。
    fun folderToggleState(url: String): ToggleableState {
        val norm = url.trimEnd('/')
        if (selection.contains("d:$norm")) return ToggleableState.On
        val prefix = "$norm/"
        val hasChild = selection.ids.any { key ->
            val p = key.removePrefix("d:").removePrefix("v:")
            p.startsWith(prefix)
        }
        return if (hasChild) ToggleableState.Indeterminate else ToggleableState.Off
    }

    fun toggleAddModeFolder(url: String) {
        val norm = url.trimEnd('/')
        if (selection.contains("d:$norm")) {
            // 取消整夹：连同内层已选的子文件夹 / 视频一起清掉
            val prefix = "$norm/"
            val drop = selection.ids.filter { key ->
                val p = key.removePrefix("d:").removePrefix("v:")
                p == norm || p.startsWith(prefix)
            }.toSet()
            selection.replaceAll(selection.ids - drop)
        } else {
            selection.select("d:$norm")
        }
    }

    /** 跨层级已选项数：已选文件夹之下的零散项不重复计数 */
    fun addSelectedCount(): Int {
        val folders = selection.ids.filter { it.startsWith("d:") }
            .map { it.removePrefix("d:").trimEnd('/') }
        val videos = selection.ids.filter { it.startsWith("v:") }
            .map { it.removePrefix("v:") }
        val topFolders = folders.filterNot { f ->
            folders.any { other -> other != f && f.startsWith("$other/") }
        }
        return topFolders.size + videos.count { v ->
            topFolders.none { f -> v.startsWith("$f/") }
        }
    }
    val soloVideo = selectedVideos.singleOrNull()
    val soloFolder = selectedFolders.singleOrNull()
    val historyKeys = remember(history) {
        history.mapTo(HashSet()) { it.videoId to it.source }
    }
    val hasHistory = remember(selectedVideos, historyKeys) {
        selectedVideos.any { (it.id to it.source) in historyKeys }
    }

    // 系统返回键：选择态下**一次就退出**（2026-12-12 用户全局定调）。
    //
    // 原先是两步：有勾选先清空勾选、原地留在选择页，再按一次才退出。
    // 用户明确要求去掉「先清空选择」那一步 —— 不管勾了几个（哪怕 0 个），
    // 返回就是退出选择态，语义更直接。退出时勾选会一起清掉（selection.exit 内部处理）。
    // 添加模式的选择态常驻（它的返回是退页），不走这条。
    BackHandler(enabled = selection.active && !addMode && infoItem == null && infoFolder == null) {
        selection.exit()
    }

    // 搜索框优先：写在最后才能压过上面那条。
    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    val title = if (path.trimEnd('/') == activeServer.rootPath.trimEnd('/')) {
        activeServer.name
    } else {
        Formats.baseName(path).ifBlank { activeServer.name }
    }
    // 下钻进子文件夹 = 压一个新的 smb 目的地。防连点挡两件事：同一目录自己压自己；
    // 转场期间旧层还活着，它上面的卡片再点一次会叠第二次转场。
    var navigationPending by remember { mutableStateOf(false) }
    // 正在预检的目录地址：这段时间内卡片右上角转圈、不接受第二次点击
    var probingFolder by remember { mutableStateOf<String?>(null) }
    // 预检转圈按 BUSY_SHOW_DELAY_MS 门槛延迟出现：局域网秒进时不闪一下
    var showFolderSpinner by remember { mutableStateOf(false) }
    LaunchedEffect(probingFolder) {
        if (probingFolder == null) {
            showFolderSpinner = false
        } else {
            kotlinx.coroutines.delay(com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS)
            if (probingFolder != null) showFolderSpinner = true
        }
    }
    // **必须同时以 probingFolder 为 key**（2026-12-06 修死锁）。
    //
    // 原来只 key 了 navigationPending，配合「预检成功后保持 pending=true、
    // 交给这里复位」的做法就成了死锁：预检开始时 pending 与 probingFolder 是
    // 同一帧设上的，本效果启动那一次看到 probingFolder != null、不进复位分支；
    // 预检结束时只把 probingFolder 置空、pending 仍是 true ——
    // 而 pending 没变化，本效果不会重跑，**再也没人复位它**。
    // 之后 openFolder 一进门 `if (navigationPending) return` 就挡住，
    // 表现为「点击视频目录没反应」，整页再也进不去。
    //
    // 现在 key 上 probingFolder：预检收尾时它从 target 变 null，本效果重跑，
    // 此时 pending=true 且 probingFolder==null → 走 600ms 复位，与有缓存那条路径一致。
    LaunchedEffect(navigationPending, probingFolder) {
        if (navigationPending && probingFolder == null) {
            kotlinx.coroutines.delay(600) // 大于转场时长，短于用户再次点击的间隔
            navigationPending = false
        }
    }
    /**
     * 进入子文件夹。
     *
     * 和「点网络位置卡片」同一条原则：**打不开就别进去**。缓存里已有内容（旧列表能看）
     * 直接进；没有缓存就先探一次，失败在当前页顶部说一句，不再压出一个
     * 「无法打开这个位置」的空页面让用户再退一次。
     */
    fun openFolder(target: String) {
        if (target == path || navigationPending) return
        val srv = activeServer ?: return
        navigationPending = true
        // 不能加 launchSingleTop：参数化路由只看 destination id，会把上一层目录顶掉，
        // 从子文件夹返回就跳过父目录直达服务器列表。防连点交给上面的 navigationPending。
        fun go() = navController.navigateOnce(Routes.smb(serverId, target, addMode, targetPlaylist))
        if (SmbClient.cachedList(srv, target) != null) {
            go()
            return
        }
        probingFolder = target
        scope.launch {
            val label = runCatching {
                java.net.URLDecoder.decode(target.trimEnd('/').substringAfterLast('/'), "UTF-8")
            }.getOrDefault("这个位置")
            val probed = runCatching { SmbClient.list(srv, target) }
            probingFolder = null
            // **预检成功时不要在这里把 navigationPending 放回 false**（2026-12-06 修）。
            //
            // 原代码无论成败都执行 `navigationPending = false`，紧接着 `go()` 压栈。
            // 于是「转场正在跑」这段时间里旧页面**完全不受保护** —— 旧层还活着、
            // 卡片还能点，第二次点击会再压一层。用户看到的就是：
            //   「点了 A 没反应 → 突然进了 B → 返回又进 A」
            // （A 的预检期间点了 B，B 也被压栈；退一层落在 A，再退一层才回来）
            // 现在成功路径保持 pending=true，由 LaunchedEffect 的 600ms 自动复位收尾，
            // 与「有缓存直接 go()」那条路径的行为一致。
            val failure = probed.exceptionOrNull()
            when {
                failure != null -> Alerts.error(
                    SmbErrors.headline(srv, failure),
                    Alerts.Title.LOCATION,
                )
                probed.getOrNull() == null -> Alerts.error(
                    "文件夹「$label」未响应连接请求",
                    Alerts.Title.LOCATION,
                )
                else -> {
                    // navigationPending 保持 true，交给 600ms 自动复位（见 LaunchedEffect）
                    go()
                }
            }
        }
    }
    // 右上角首页按钮：普通浏览一步回到底栏「网络」首页；添加模式逐级退回当前服务器的
    // 共享根目录（保留底下的播放列表详情页，选完仍可直接加入）。
    fun goHome() {
        if (addMode) {
            repeat(24) {
                val prev = navController.previousBackStackEntry ?: return@repeat
                if (!prev.destination.route.orEmpty().startsWith("smb/")) return@repeat
                if (!navController.popBackStack()) return@repeat
            }
        } else {
            // 直接 pop 到返回栈里的网络底栏首页，比 navigateToTab 的
            // popUpTo + launchSingleTop + restoreState 更稳（后者从内层页回底栏时
            // 会被单顶复用吞掉，按钮看着没反应）。栈里没有首页时才走常规切页。
            if (!navController.popBackStack(Routes.NETWORK, inclusive = false)) {
                com.yaoahos.mypureplayer.ui.navigateToTab(
                    navController,
                    com.yaoahos.mypureplayer.ui.MainTab.NETWORK,
                )
            }
        }
    }
    PageTopBarHost(
        title = title,
        // 普通浏览与添加模式统一显示当前页文件夹/视频数量（不再显示原始路径）
        subtitle = selectionCounts(filteredFolders.size, visibleVideos.size),
        onBack = { stepBack() },
        searchOpen = searchOpen,
        query = query,
        onQueryChange = { query = it },
        onCloseSearch = { searchOpen = false; query = "" },
        onToggleSearch = { searchOpen = !searchOpen; if (!searchOpen) query = "" },
        onOpenSort = {
            sortDraft = MediaSortDraft(gridMode, sortName, ascending)
            sortScrollSnapshotNet = if (addMode)
                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            else
                gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
            sortSheetOpen = true
        },
        // 添加模式的选择态由页面自己控制，不走"多选态顶栏"
        addMode = addMode,
        selectionActive = selection.active && !addMode,
        selectionCount = selectedCount,
        onExitSelection = { selection.exit() },
        onToggleSelectAll = {
            // 全选/取消全选只作用于当前页的可见项，不动其它层级已勾选项
            val allKeys = filteredFolders.map { "d:${it.url}" } + visibleVideos.map { "v:${it.id}" }
            val allSelected = allKeys.isNotEmpty() && allKeys.all { selection.contains(it) }
            if (allSelected) {
                selection.replaceAll(selection.ids - allKeys.toSet())
            } else {
                selection.replaceAll(selection.ids + allKeys)
            }
        },
        allSelected = {
            val allKeys = filteredFolders.map { "d:${it.url}" } + visibleVideos.map { "v:${it.id}" }
            allKeys.isNotEmpty() && allKeys.all { selection.contains(it) }
        },
        onHome = { goHome() },
        bottomBar = {
            if (addMode) {
                // 与本地文件夹选择页完全同构：玻璃底栏 + 「已选 N 个」+ 加入列表
                Box(
                    Modifier
                        .fillMaxWidth()
                        .appGlassBar(GlassEdge.TOP)
                        .navigationBarsPadding(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "已选 ${addSelectedCount()} 项",
                            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        com.yaoahos.mypureplayer.ui.components.GlassButton(
                            text = "加入列表",
                            onClick = {
                                // 汇总所有层级勾选的视频 + 勾选文件夹的直属视频（不递归），按 id 去重。
                                scope.launch {
                                    val srv = activeServer ?: return@launch
                                    val items = collectAddModeItems(srv, selection.ids, entries, path)
                                    if (items.isEmpty()) Notice.error("所选文件夹里没有视频")
                                    else commitOrAsk(items)
                                }
                            },
                            enabled = addSelectedCount() > 0,
                        )
                    }
                }
            } else if (selection.active) {
                val canAct = selectedCount > 0
                SelectionActionBar(
                    actions = listOf(
                        SelectionAction(
                            icon = if (soloFolder != null) Icons.Rounded.Folder else Icons.Rounded.PlayArrow,
                            label = if (soloFolder != null) "打开" else "播放",
                            enabled = canAct && selectedCount == 1,
                        ) {
                            when {
                                soloVideo != null -> playFromFolder(
                                    navController, activeServer, entries, path, soloVideo, filteredVideos,
                                )
                                soloFolder != null -> openFolder(soloFolder.url)
                            }
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.Info, "详情", enabled = canAct && selectedCount == 1) {
                            if (soloVideo != null) infoItem = soloVideo
                            if (soloFolder != null) {
                                scope.launch {
                                    val list = folderVideosOrNull(activeServer, soloFolder.url).orEmpty()
                                    infoFolder = soloFolder to list
                                }
                            }
                            // 详情是只读查看：关掉弹窗后应保留当前勾选，不退出选择态
                        },
                        SelectionAction(Icons.AutoMirrored.Rounded.FormatListBulleted, "加入列表", enabled = canAct) {
                            scope.launch {
                                // 多选：选中的视频 + 每个选中文件夹的直属视频（不递归子目录），按 id 去重
                                val fromFolders = selectedFolders.flatMap { folder ->
                                    folderVideosOrNull(activeServer, folder.url).orEmpty()
                                }
                                val seen = HashSet<String>()
                                val list = (selectedVideos + fromFolders).filter { seen.add(it.id) }
                                if (list.isNotEmpty()) commitOrAsk(list) else Notice.error("这里没有视频")
                            }
                            selection.exit()
                        },
                    ) + listOfNotNull(
                        // 网络封面是按帧猜的：不满意就换下一档取帧策略重来，连着点会在
                        // 几种画面之间循环。放进「更多」，不占主操作位。
                        soloVideo?.let { target ->
                            SelectionAction(
                                Icons.Rounded.Refresh,
                                "重置缩略图",
                                // 关闭缩略图时不生成新封面，重置也没有意义，置灰
                                enabled = canAct && settings.thumbnails,
                            ) {
                                selection.exit()
                                scope.launch {
                                    // 三段式反馈，不再是「提示一下 → 静默几十秒 → 才出结果」。
                                    //
                                    // 原实现只有首尾两条提示，中间全靠干等（内部最长 30s），
                                    // 用户原话：「点击会提示一下，然后就没反应，要等结果才有提示，
                                    // 很难判定到底是在正常还是有问题需要刷新」。
                                    //
                                    // 现在：
                                    //   ① 立刻说「正在重新生成」（已缓存清掉，卡片会先回到占位）
                                    //   ② 重置任务给出结论就直接说结论（首档预算 15s，见 resetThumbnail）
                                    //   ③ 拿不到（大文件仍在后台跑）就说「还在处理，稍后自动刷新」，
                                    //      不再谎报失败 —— 后台跑完会自增 thumbVersion 换图。
                                    Notice.info("正在重新生成缩略图…")
                                    val ok = runCatching {
                                        Thumbnails.resetThumbnail(context, target, activeServer).await()
                                    }.getOrDefault(false)
                                    val finished = Thumbnails.hasCached(context, target)
                                    if (ok) {
                                        Notice.success("已换一帧画面")
                                    } else if (!finished) {
                                        Notice.info("这张图还在后台生成，稍后会自己刷出来")
                                    } else {
                                        Notice.error("这个视频取不到其它画面")
                                    }
                                }
                            }
                        },
                        // 只清观看记录，不动 服务端 上的文件；选中项没有历史时置灰。
                        // 用 forceMore 收进「更多」，不挤占播放/详情/加入列表三个主操作。
                        // 文件夹没有观看记录：只选中文件夹时这一项不出现。
                        if (selectedVideos.isEmpty()) {
                            null
                        } else {
                            SelectionAction(
                                Icons.Rounded.CleaningServices,
                                "删除历史",
                                enabled = canAct && hasHistory,
                            ) {
                                // 只清观看记录，不动 服务端 上的文件；先确认再执行
                                val targets = selectedVideos
                                if (targets.isNotEmpty()) pendingHistoryDelete = targets
                            }
                        },
                    ),
                    forceMore = true,
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp),
                )
            }
        },
    ) { padding ->
        PullRefreshBox(
            isRefreshing = refreshing,
            // 上一次还没回来就忽略这次下拉，别把多次网络请求叠在一起
            onRefresh = { if (!reloadRunning) { pullReload = true; reloadKey++ } },
            // 刷新失败时页面已经写明「无法打开这个位置」，再弹一句「已刷新」是自相矛盾；
            // 成功才提示，失败让错误态自己说话。
            doneText = { if (error != null) null else "已刷新" },
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            Column(Modifier.fillMaxSize()) {
                if (searchOpen) {
                    SearchField(
                        query = query,
                        onQueryChange = { query = it },
                        onClose = { searchOpen = false; query = "" },
                        placeholder = "搜索视频或文件夹",
                    )
                }
                when {
                    error != null -> ScrollableFill {
                        EmptyState(
                            icon = Icons.Rounded.Folder,
                            title = "无法打开这个位置",
                            // 错误正文是诊断信息，保留；「下拉重试」这类操作指引删掉。
                            message = error.orEmpty().trimEnd(),
                        )
                    }

                    // 无缓存的首开/进目录：内容区给一个居中转圈。
                    // 下拉刷新的转圈在顶部弧线，这里用 refreshing 把它让开，
                    // 保证任何时刻屏幕上只有一个加载指示。
                    loading && !refreshing && visibleVideos.isEmpty() && filteredFolders.isEmpty() ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }

                    visibleVideos.isEmpty() && filteredFolders.isEmpty() -> ScrollableFill {
                        // 空态也要能下拉重载：纯 Column 不是滚动节点，nestedScroll 收不到手势。
                        EmptyState(
                            icon = Icons.Rounded.Movie,
                            title = "这里没有视频",
                        )
                    }

                    // 加入播放列表模式：固定用列表形式（不受浏览页的宫格设置影响）。
                    // 文件夹左侧=进入目录、右侧复选框=勾选整个目录的直属视频；
                    // 视频整行=勾选/取消选择，右侧复选框同步显示状态。
                    addMode -> LazyVerticalGrid(
                        columns = listRowColumns(),
                        state = listState,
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
                        if (filteredFolders.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("文件夹") }
                        }
                        items(filteredFolders, key = { "d${it.url}" }) { folder ->
                            AddModeFolderRow(
                                name = folder.name,
                                checked = folderToggleState(folder.url),
                                onEnterFolder = {
                                    flashClick {
                                        openFolder(folder.url)
                                    }
                                },
                                onToggle = { toggleAddModeFolder(folder.url) },
                            )
                        }
                        if (visibleVideos.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("视频") }
                        }
                        items(visibleVideos, key = { it.id }) { video ->
                            AddModeVideoRow(
                                item = video,
                                checked = selection.contains("v:${video.id}"),
                                onToggle = { selection.toggle("v:${video.id}") },
                            )
                        }
                    }

                    gridMode -> LazyVerticalGrid(
                        columns = adaptiveMediaGridCells(),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = PageMetrics.HPad, end = PageMetrics.HPad, top = PageMetrics.ContentTopGap, bottom = PageMetrics.ContentBottomGap),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (filteredFolders.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("文件夹") }
                        }
                        items(filteredFolders, key = { "d${it.url}" }) { folder ->
                            MediaFolderGridCard(
                                name = folder.name,
                                subtitle = "",
                                onClick = {
                                    // 添加模式下文件夹可勾选（整文件夹直属视频加入）；
                                    // 长按需进目录继续浏览。普通浏览则单击进目录、长按进选择。
                                    if (addMode) {
                                        selection.toggle("d:${folder.url}")
                                    } else if (selection.active) {
                                        selection.toggle("d:${folder.url}")
                                    } else {
                                        openFolder(folder.url)
                                    }
                                },
                                onLongClick = {
                                    if (addMode) {
                                        openFolder(folder.url)
                                    } else {
                                        selection.enter("d:${folder.url}")
                                    }
                                },
                                selected = selection.contains("d:${folder.url}"),
                                selecting = selection.active,
                                lastPlayed = folderContainsLastPlayed(lastPlayedPath, folder.url),
                                // 预检中（点完到真正跳转之间）在卡片上转圈，
                                // 否则那几秒里界面毫无反馈，像是点击没响应
                                pending = showFolderSpinner && probingFolder == folder.url,
                            )
                        }
                        if (filteredFolders.isNotEmpty() && visibleVideos.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("视频") }
                        }
                        items(visibleVideos, key = { it.id }) { item ->
                            VideoGridCard(
                                item = item,
                                onClick = {
                                    if (selection.active) {
                                        selection.toggle("v:${item.id}")
                                    } else if (addMode) {
                                        // 添加模式下单击即勾选，明确入选后再点底部「加入列表」
                                        selection.enter("v:${item.id}")
                                    } else {
                                        playFromFocus(item) {
                                            playFromFolder(
                                                navController, activeServer, entries, path, item, filteredVideos,
                                            )
                                        }
                                    }
                                },
                                onLongClick = { selection.enter("v:${item.id}") },
                                selected = selection.contains("v:${item.id}"),
                                selecting = selection.active,
                                focused = FileLocation.matches(item, activeFocus),
                                lastPlayed = item.id == lastPlayedId,
                            )
                        }
                    }

                    else -> LazyVerticalGrid(
                        columns = listRowColumns(),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = PageMetrics.HPad, end = PageMetrics.HPad, top = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentTopGap, bottom = PageMetrics.ContentBottomGap),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (filteredFolders.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("文件夹") }
                        }
                        items(filteredFolders, key = { "d${it.url}" }) { folder ->
                            ListRowContainer {
                                MediaFolderRow(
                                    name = folder.name,
                                    subtitle = "",
                                    onClick = {
                                        if (addMode) {
                                            selection.toggle("d:${folder.url}")
                                        } else if (selection.active) {
                                            selection.toggle("d:${folder.url}")
                                        } else {
                                            openFolder(folder.url)
                                        }
                                    },
                                    onLongClick = {
                                        if (addMode) {
                                            openFolder(folder.url)
                                        } else {
                                            selection.enter("d:${folder.url}")
                                        }
                                    },
                                    selected = selection.contains("d:${folder.url}"),
                                    selecting = selection.active,
                                    lastPlayed = folderContainsLastPlayed(lastPlayedPath, folder.url),
                                    // 列表模式同样要有预检反馈，否则和录屏里一样"点了没反应"
                                    pending = showFolderSpinner && probingFolder == folder.url,
                                )
                            }
                        }
                        if (filteredFolders.isNotEmpty() && visibleVideos.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("视频") }
                        }
                        items(visibleVideos, key = { it.id }) { item ->
                            ListRowContainer {
                                VideoListRow(
                                    item = item,
                                    onClick = {
                                        if (selection.active) {
                                            selection.toggle("v:${item.id}")
                                        } else if (addMode) {
                                            selection.enter("v:${item.id}")
                                        } else {
                                            playFromFocus(item) {
                                                playFromFolder(
                                                navController, activeServer, entries, path, item, filteredVideos,
                                            )
                                            }
                                        }
                                    },
                                    onLongClick = { selection.enter("v:${item.id}") },
                                    selected = selection.contains("v:${item.id}"),
                                    selecting = selection.active,
                                    focused = FileLocation.matches(item, activeFocus),
                                    lastPlayed = item.id == lastPlayedId,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 排序面板取消后还原滚动位置：必须等回滚的排序重组提交后再滚。
    // 原来在 onDismiss 里直接 scrollToItem(index, offset)，那时列表还是预览的
    // 新排序、回滚尚未生效，index 指向的是错的 item —— 就是"经常还原不准"的根因。
    var sortRestoreToken by remember { mutableStateOf(0) }
    LaunchedEffect(sortRestoreToken) {
        if (sortRestoreToken == 0) return@LaunchedEffect
        val (index, offset) = sortScrollSnapshotNet ?: return@LaunchedEffect
        if (addMode) listState.scrollToItem(index, offset)
        else gridState.scrollToItem(index, offset)
        sortScrollSnapshotNet = null
    }

    if (sortSheetOpen) {
        SortLayoutSheet(
            onDismiss = {
                // 取消（含点遮罩/返回键）要把 onPreview 的实时改动回滚到 opening 快照；
                // 确定时 onApply 已先清空 sortDraft，这里不会覆盖已确定的选择。
                sortDraft?.let { draft ->
                    gridMode = draft.grid
                    sortName = draft.key
                    ascending = draft.ascending
                }
                // 只请求还原，真正滚动交给上面的 LaunchedEffect，待回滚重组后执行。
                if (sortScrollSnapshotNet != null) sortRestoreToken++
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
                // 全站统一：预览即跳页首；取消时按 sortScrollSnapshot 还原位置。
                scope.launch {
                    if (addMode) listState.scrollToItem(0) else gridState.scrollToItem(0)
                }
            },
            onApply = { grid, key, asc ->
                gridMode = grid
                sortName = key.name
                ascending = asc
                sortDraft = null
                sortScrollSnapshotNet = null
                scope.launchUi {
                    if (addMode) listState.scrollToItem(0) else gridState.scrollToItem(0)
                    if (settings.layoutAllLevels) {
                        Graph.settings.setSmbBrowserLayout(grid, key.name, asc)
                    } else {
                        // 逐层模式：只写当前目录，其它目录与全局设置都不受影响
                        Graph.levelLayouts.put(
                            levelKey,
                            com.yaoahos.mypureplayer.data.LevelLayout(
                                grid = grid,
                                sort = key.name,
                                ascending = asc,
                            ),
                        )
                    }
                }
            },
        )
    }

    infoFolder?.let { (folder, list) ->
        FolderInfoDialog(
            name = folder.name,
            location = folder.url,
            videoCount = list.size,
            totalSize = list.sumOf { it.sizeBytes },
            source = "网络共享",
            // 网络文件夹不显示总大小（2026-12-15 用户要求）：SMB 目录要递归遍历才准，
            // 当前只统计本层文件；空目录时那一栏还会整行空白。
            showTotalSize = false,
            onDismiss = { infoFolder = null },
        )
    }

    infoItem?.let { MediaInfoDialog(item = it, onDismiss = { infoItem = null }) }

    pendingHistoryDelete?.let { targets ->
        ConfirmDialog(
            title = "删除观看记录",
            message = "是否删除所选 ${targets.size} 个视频的观看记录？不会删除服务器上的文件。",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                pendingHistoryDelete = null
                com.yaoahos.mypureplayer.playback.Playback.suppressProgressRewrite(targets.map { it.id })
                scope.launch {
                    val n = Graph.history.removeAll(targets.map { it.id })
                    Notice.success(if (n > 0) "已删除 $n 条观看记录" else "没有可删除的观看记录")
                }
                selection.exit()
            },
            onDismiss = { pendingHistoryDelete = null },
        )
    }

    // 目标播放列表由用户自己选，加入后直接回到列表详情页
    pendingAdd?.let { items ->
        PlaylistTargetSheet(
            onDismiss = { pendingAdd = null },
            onPick = { targetId, name ->
                pendingAdd = null
                scope.launch {
                    commitAdd(targetId, name, items)
                    // 回到列表详情页。popBackStack 找不到目标时返回 false，页面不会动 ——
                    // 从播放列表标签页直接「添加视频」进来时栈里根本没有详情页，视频加完了
                    // 却停在 SMB 目录、多选态还亮着，看着像没生效。这里补一条兜底导航。
                    if (addMode && !navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                        navController.navigateOnce(Routes.playlistDetail(targetId)) {
                            launchSingleTop = true
                            popUpTo(Routes.PLAY) { inclusive = false }
                        }
                    }
                }
            },
        )
    }
}

/** 这里单独包一层 Scaffold + PageTopBar，是因为网络子页不属于四个主 Tab */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageTopBarHost(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    searchOpen: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onCloseSearch: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenSort: () -> Unit,
    addMode: Boolean,
    selectionActive: Boolean,
    selectionCount: Int,
    onExitSelection: () -> Unit,
    onToggleSelectAll: () -> Unit,
    allSelected: () -> Boolean,
    onHome: () -> Unit,
    bottomBar: @Composable () -> Unit,
    content: @Composable (androidx.compose.foundation.layout.PaddingValues) -> Unit,
) {
    androidx.compose.material3.Scaffold(
        // 内层页面统一铺一张玻璃渐变底：这里之前是 Scaffold 默认的不透明 background，
        // 于是网络浏览/添加页在整站里显得发灰、没有玻璃质感。
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        // 与 MainScaffold 统一 inset 基准：顶部由 PageTopBar 自己处理状态栏，
        // 底部不再由 Scaffold 额外扣手势条，最后一行底距与本地文件夹内部一致。
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            when {
                // 添加模式：不显示"已选择 N 项"和退出选择按钮 —— 选择态是常驻的，
                // 这里只保留标题、全选与搜索/排序，与本地文件夹选择页的信息层级一致。
                addMode -> PageTopBar(
                    title = title,
                    subtitle = subtitle,
                    onBack = onBack,
                    // 加入页右上角与本地选择页一致：搜索当前页文件夹与视频 + 全选
                    actions = {
                        GlassIconButton(onClick = onToggleSearch) {
                            Icon(
                                Icons.Rounded.Search,
                                contentDescription = if (searchOpen) "关闭搜索" else "搜索",
                                tint = if (searchOpen) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        GlassIconButton(onClick = onToggleSelectAll) {
                            Icon(
                                // 全选/取消全选用不同图形（2026-12-12 用户要求）
                                if (allSelected()) Icons.Filled.CheckBox else Icons.Outlined.SelectAll,
                                contentDescription = if (allSelected()) "取消全选" else "全选",
                                tint = if (allSelected()) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        // 右上角最右侧常驻首页：一步回到底栏首页 / 服务器根目录
                        GlassIconButton(onClick = onHome) {
                            Icon(Icons.Outlined.Home, contentDescription = "回到首页")
                        }
                    },
                )
                selectionActive -> PageTopBar(
                    title = "已选择 $selectionCount 项",
                    subtitle = null,
                    onBack = onExitSelection,
                    backIcon = Icons.Rounded.Close,
                    backLabel = "退出选择",
                    actions = {
                        GlassIconButton(onClick = onToggleSelectAll) {
                            Icon(
                                // 全选/取消全选用不同图形（2026-12-12 用户要求）
                                if (allSelected()) Icons.Filled.CheckBox else Icons.Outlined.SelectAll,
                                contentDescription = if (allSelected()) "取消全选" else "全选",
                                tint = if (allSelected()) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        // 选择态不显示首页按钮：避免误触把已勾选项带离当前页
                    },
                )
                else -> PageTopBar(
                    title = title,
                    subtitle = subtitle,
                    onBack = onBack,
                    actions = {
                        GlassIconButton(onClick = onToggleSearch) {
                            Icon(Icons.Rounded.Search, contentDescription = "搜索")
                        }
                        GlassIconButton(onClick = onOpenSort) {
                            Icon(Icons.Rounded.Tune, contentDescription = "排列与排序")
                        }
                        GlassIconButton(onClick = onHome) {
                            Icon(Icons.Outlined.Home, contentDescription = "回到首页")
                        }
                    },
                )
            }
        },
        bottomBar = bottomBar,
    ) { padding -> content(padding) }
}

/**
 * 取某个子文件夹的直属视频（不递归子目录）。
 *
 * 用 [runCatching] 包 SMB 调用时必须把协程取消原样抛出：用户点了「加入列表 / 详情」
 * 立刻返回上页，协程被取消，若把它当成失败，回调里会接着提示「这里没有视频」——
 * 明明只是没等到结果。失败返回 null，由调用方决定提示什么。
 */
private suspend fun folderVideosOrNull(server: SmbServer, folder: String): List<VideoItem>? =
    runCatching { SmbClient.list(server, folder) }
        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        .getOrNull()
        ?.let { SmbClient.videoOnly(it) }
        ?.let { SmbClient.toVideoItems(server, it, folder) }

/**
 * 汇总「加入播放列表」跨层级勾选的视频：所有已选文件夹的直属视频 + 所有单独勾选的视频。
 *
 * 勾选态按 URL 稳定保存在根部共享状态里，下钻/返回不丢；提交时才按目录读回条目，
 * 优先命中 [SmbClient.cachedList]（进入过的目录都有缓存），没缓存再请求一次服务端。
 */
private suspend fun collectAddModeItems(
    server: SmbServer,
    ids: Set<String>,
    currentEntries: List<SmbEntry>,
    currentPath: String,
): List<VideoItem> {
    val folderKeys = ids.filter { it.startsWith("d:") }.map { it.removePrefix("d:").trimEnd('/') }
    val videoKeys = ids.filter { it.startsWith("v:") }.map { it.removePrefix("v:") }.toSet()
    if (folderKeys.isEmpty() && videoKeys.isEmpty()) return emptyList()
    val seen = HashSet<String>()
    val out = ArrayList<VideoItem>()
    fun accept(list: List<SmbEntry>, dir: String) {
        SmbClient.toVideoItems(server, SmbClient.videoOnly(list), dir).forEach { v ->
            val wanted = folderKeys.any { v.id.startsWith("$it/") } || v.id in videoKeys
            if (wanted && seen.add(v.id)) out += v
        }
    }
    accept(currentEntries, currentPath)
    val dirs = (folderKeys + videoKeys.map { it.substringBeforeLast('/') })
        .distinct()
        .filter { it.isNotBlank() && it != currentPath.trimEnd('/') }
    for (dir in dirs) {
        val list = runCatching {
            SmbClient.cachedList(server, dir) ?: SmbClient.list(server, dir)
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull() ?: continue
        accept(list, dir)
    }
    return out
}

/**
 * 播放网络视频：把同目录所有视频排进播放列表，并从当前这一个开始。
 *
 * [ordered] 必须传**页面此刻排好序的列表**（`filteredVideos`）。不传就会退回服务器的
 * 原始目录序（`SmbClient.toVideoItems`），于是播放列表的顺序和页面看到的顺序不一致——
 * 用户按「名称」排好，点第 3 条播放，列表里它却是第 7 个，翻起来完全对不上。
 * 本地页早就传 `orderedAll`（见 startPlayback 的 ordered 参数），这里补齐同一件事。
 */
private fun playFromFolder(
    navController: NavHostController,
    server: SmbServer,
    entries: List<SmbEntry>,
    folderPath: String,
    item: VideoItem,
    ordered: List<VideoItem>? = null,
) {
    val list: List<VideoItem> = ordered
        ?: SmbClient.toVideoItems(server, entries, folderPath)
    val index = list.indexOfFirst { it.uri == item.uri }
    val queue = if (index >= 0) list else listOf(item)
    Playback.playChecked(queue, if (index >= 0) index else 0) {
        navController.openPlayer(item)
    }
}

/**
 * 加入模式下的文件夹行：左侧主区域点击进入子目录继续浏览，右侧复选框才控制是否把
 * 该目录的直属视频勾选进待加入集合。两者点击区域分开，避免「想进目录却误勾选」。
 */
@Composable
private fun AddModeFolderRow(
    name: String,
    checked: ToggleableState,
    onEnterFolder: () -> Unit,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .mediaCardOutline(pressed = false)
            // 与本机选择文件夹页一致：亮片覆盖整行（含复选框一侧），不只落在名称上
            .glassPressable(
                role = Role.Button,
                onClickLabel = "打开文件夹",
                onClick = onEnterFolder,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(start = 6.dp, top = 8.dp, end = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp),
            )
            Spacer(Modifier.size(12.dp))
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.size(8.dp))
        TriStateCheckbox(state = checked, onClick = { onToggle() })
    }
}

/**
 * 加入模式下的视频行：整行可点即勾选/取消，右侧复选框同步显示状态（与本地选择页同构）。
 */
@Composable
private fun AddModeVideoRow(
    item: VideoItem,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    // 勾选态走 selected，按下态才算 pressed：早先借用 pressed 表示勾选，
    // 一进页面被勾中的行就是"按下"色，真正按下去反而没有变化。
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .mediaCardOutline(pressed = pressed, selected = checked)
            .toggleable(
                interactionSource = interaction,
                indication = null,
                value = checked,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = 100.dp, height = 58.dp)) {
            VideoThumb(
                item,
                Modifier.fillMaxSize(),
                cornerRadius = PageMetrics.ThumbRadius,
                allowGenerate = false,
            )
            DurationBadge(
                Formats.formatDuration(item.durationMs),
                Modifier.align(Alignment.BottomEnd).padding(3.dp),
            )
        }
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
        ) {
            Text(
                // 统一换行规则（见 TextWrap.kt）：铺满即换行，只禁止闭合标点落行首
                text = wrapText(item.title),
                style = MaterialTheme.typography.titleSmall.copy(lineBreak = WrapLineBreak),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                Formats.formatSize(item.sizeBytes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Checkbox(checked = checked, onCheckedChange = null)
    }
}

/**
 * 某个网络目录里是否装着最近播放过的那一条。
 *
 * 用路径前缀判断而不是「再列一次目录」：目录的 url 是 smb://host/share/path 形式，
 * 只要最近播放的完整路径以它开头（并且后面紧跟分隔符），这条就一定在它下面。
 * 这样从共享根一路退到任何一层，沿途每一级目录都会被染色。
 */
private fun folderContainsLastPlayed(lastPath: String, folderUrl: String): Boolean {
    if (lastPath.isBlank() || folderUrl.isBlank()) return false
    val dir = folderUrl.trimEnd('/')
    return lastPath == dir ||
        (lastPath.startsWith(dir) && lastPath.getOrNull(dir.length) == '/')
}
