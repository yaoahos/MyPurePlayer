package com.yaoahos.mypureplayer.ui.local

import com.yaoahos.mypureplayer.data.IssueText
import com.yaoahos.mypureplayer.data.CloudRestoreWatch
import com.yaoahos.mypureplayer.data.CloudRestoreMarks
import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.ui.components.GlassButtonTone
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.data.FileOps
import com.yaoahos.mypureplayer.data.FolderGroup
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.NaturalOrder
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.ui.HideShellBottomBar
import java.io.File
import com.yaoahos.mypureplayer.ui.MainScaffold
import com.yaoahos.mypureplayer.ui.MainTab
import com.yaoahos.mypureplayer.ui.FileLocation
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.alertDialogGlassSurface
import com.yaoahos.mypureplayer.ui.components.appDialogSurface
import com.yaoahos.mypureplayer.ui.components.DirPickerDialog
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.FolderInfoDialog
import com.yaoahos.mypureplayer.ui.components.MediaFolderGridCard
import com.yaoahos.mypureplayer.ui.components.ListRowContainer
import com.yaoahos.mypureplayer.ui.components.ListSelection
import com.yaoahos.mypureplayer.ui.components.MediaFolderRow
import com.yaoahos.mypureplayer.ui.components.MediaInfoDialog
import com.yaoahos.mypureplayer.ui.components.MediaSortDraft
import com.yaoahos.mypureplayer.ui.components.MediaSortDraftSaver
import com.yaoahos.mypureplayer.ui.components.mediaDuration
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.PlaylistTargetSheet
import com.yaoahos.mypureplayer.ui.components.RenameDialog
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.ScrollableFill
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.SelectionMoreSheet
import com.yaoahos.mypureplayer.ui.components.SortLayoutSheet
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS
import com.yaoahos.mypureplayer.ui.components.adaptiveMediaGridCells
import com.yaoahos.mypureplayer.ui.components.listRowMinSize
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.VideoGridCard
import com.yaoahos.mypureplayer.ui.components.VideoListRow
import com.yaoahos.mypureplayer.ui.components.rememberRestoredGridState
import com.yaoahos.mypureplayer.ui.components.selectionCounts
import com.yaoahos.mypureplayer.ui.more.VaultSetupDialog
import com.yaoahos.mypureplayer.ui.more.VaultUnlockDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.yaoahos.mypureplayer.ui.openPlayer

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalScreen(
    navController: NavHostController,
    /**
     * 文件夹目的地：非空表示本页是 NavHost 里的一层目录，只显示该目录视频；
     * 首页（壳层 tab）恒为 null。目录层级完全由 NavHost 承载 —— 进文件夹 push 一个
     * 目的地、返回 pop，与其它内层页走同一套转场，页内不再有第二套弹簧动画。
     */
    initialFolderKey: String? = null,
    /** 「在文件夹中显示」带来的目标视频标识；命中该卡片则高亮并滚动到它。 */
    focus: String = "",
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val videos by Graph.local.videos.collectAsStateWithLifecycle()
    // 长按操作里的「删除历史」要按当前选中的视频判断有没有记录，没有就置灰
    val history by Graph.history.history.collectAsStateWithLifecycle()
    val scanning by Graph.local.scanning.collectAsStateWithLifecycle()
    val vaultConfig by Graph.vault.config.collectAsStateWithLifecycle()
    // 保险箱是否已解锁（数据密钥在内存里）。锁定状态下直接隐藏必然失败，
    // 必须先让他输一次密码 —— 见下方 onHide 分支。
    val vaultUnlocked by Graph.vault.unlocked.collectAsStateWithLifecycle()
    val settings by Graph.settings.settings.collectAsStateWithLifecycle(
        initialValue = Graph.settings.currentOrNull() ?: com.yaoahos.mypureplayer.data.AppSettings(),
    )

    // null = 全部视频（首页）；非 null = 本页所在的文件夹目的地（固定不变）。
    // 目录层级改由 NavHost 目的地承载：进文件夹 push、返回 pop，不再在页内改这个值。
    val currentFolderKey: String? = initialFolderKey
    // 进入本层文件夹时记下真实目录路径并跨扫描刷新保持：
    // 隐藏视频的 folderKey 是目录绝对路径、MediaStore 条目是 bucketId，
    // 去掉开头「.」重命名后 folderKey 会变，但目录没变。按路径兜底匹配就不会
    // 出现「当前文件夹没有视频」，也不需要换路由（换路由会闪一下像移动）。
    val folderPathState = remember(currentFolderKey) { mutableStateOf<String?>(null) }
    LaunchedEffect(currentFolderKey, videos) {
        if (currentFolderKey != null && folderPathState.value == null) {
            folderPathState.value = videos.firstOrNull { it.folderKey == currentFolderKey }
                ?.localPath?.substringBeforeLast('/')
        }
    }
    val levelKey = com.yaoahos.mypureplayer.data.LevelLayoutRepo.localKey(currentFolderKey)
    val levelLayouts by Graph.levelLayouts.layouts.collectAsStateWithLifecycle()
    // 全局模式读设置；逐层模式优先读本层保存值，没改过则沿用全局当前值作为起点
    fun initialLayout(): com.yaoahos.mypureplayer.data.LevelLayout {
        if (!settings.layoutAllLevels) {
            levelLayouts[levelKey]?.let { return it }
        }
        return com.yaoahos.mypureplayer.data.LevelLayout(
            grid = settings.localGrid,
            sort = settings.localSort,
            ascending = settings.localAscending,
            browseMode = settings.localBrowseMode,
        )
    }

    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val initial = initialLayout()
    var gridMode by rememberSaveable { mutableStateOf(initial.grid) }
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    var sortName by rememberSaveable { mutableStateOf(initial.sort) }
    var ascending by rememberSaveable { mutableStateOf(initial.ascending) }

    // 进文件夹防连点：flashClick 只是延后动作、并不拦重复点击，快速连点同一张
    // 文件夹卡片会连 push 两层相同目的地，返回时要按两次才退出来。转场期间旧页
    // 还活着，它上面的卡片再点一次同样会叠第二次转场。与 SMB 目录页同一套做法：
    // 一次放行后锁 600ms（大于 300ms 转场、短于用户再次点击的间隔）。
    var folderNavPending by remember { mutableStateOf(false) }
    LaunchedEffect(folderNavPending) {
        if (folderNavPending) {
            kotlinx.coroutines.delay(600)
            folderNavPending = false
        }
    }
    fun openFolder(key: String) {
        if (folderNavPending) return
        folderNavPending = true
        // 不能加 launchSingleTop：参数化路由只看 destination id，会把上一层目录顶掉，
        // 从子文件夹返回就跳过父目录。防连点交给 folderNavPending。
        navController.navigateOnce(Routes.localFolder(key))
    }
    // 1 文件夹 / 2 视频：本地视频的「文件夹 / 视频」浏览方式切换（2026-11-22 按用户要求恢复）
    var browseMode by rememberSaveable { mutableIntStateOf(initial.browseMode ?: settings.localBrowseMode) }
    // 设置在别处被改（配置恢复 / 切换全局层级开关 / 本层覆盖更新）时同步；
    // 只盯与排列排序有关的字段，改主题等不会覆盖页内草稿。
    LaunchedEffect(
        settings.localGrid, settings.localSort, settings.localAscending,
        settings.localBrowseMode, settings.layoutAllLevels, levelLayouts[levelKey],
    ) {
        val sync = initialLayout()
        gridMode = sync.grid
        sortName = sync.sort
        ascending = sync.ascending
        browseMode = sync.browseMode ?: settings.localBrowseMode
    }

    // 返回统一交给 NavHost：文件夹目的地 pop 掉自己就露出下面的首页（带常驻底栏）。
    // 本地目录只有一层（进入某个文件夹后只列视频、不再往下钻），所以一次 pop 到位，
    // 不存在「先退回首页文件夹、再返回一次才见底栏」的中间态。
    // 系统返回键与顶栏返回按钮都走这条路，动画与全站页面转场完全一致（PageMotion）。
    BackHandler(enabled = currentFolderKey != null) { navController.popBackStack() }

    // 搜索框的返回同样优先于"退出应用"：先收搜索框并清空关键词。
    // 必须写在上面那条 BackHandler **之后**——同一时刻有多个启用时，
    // 后组合的那个先拿到事件，否则会先去退文件夹（或直接退到桌面）。
    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    // 只有多选态才让壳层常驻底栏让位给页面自己的四宫格操作栏。
    // 文件夹目的地与其它内层页一致：靠 PageRoot 的不透明背景把底栏盖住，
    // 进/出时由页面侧滑"一体"遮住或露出底栏。之前这里额外把底栏从组合里
    // 直接移除，导致底栏先闪消失、页面才滑入，返回时反过来（底栏最后才闪出来）。
    var sortDraft by rememberSaveable(stateSaver = MediaSortDraftSaver) { mutableStateOf<MediaSortDraft?>(null) }

    // 长按只进入选择态；动作从顶栏 / 底部四宫格操作栏发起。
    val selection = remember { ListSelection() }

    HideShellBottomBar(selection.active)

    var infoFolder by remember { mutableStateOf<FolderGroup?>(null) }
    var pendingFolderDelete by remember { mutableStateOf<FolderGroup?>(null) }
    var renameItem by remember { mutableStateOf<VideoItem?>(null) }
    var renameError by remember { mutableStateOf(false) }
    var infoItem by remember { mutableStateOf<VideoItem?>(null) }
    // 详情弹窗打开时返回键只关弹窗，不能顺手把选择态也退掉
    BackHandler(enabled = selection.active && !searchOpen && infoItem == null && infoFolder == null) {
        selection.exit()
    }
    var dirOp by remember { mutableStateOf<Pair<VideoItem, Boolean>?>(null) } // item to copyFlag
    var vaultSetupOpen by remember { mutableStateOf(false) }
    // 待隐藏内容：group 非空表示整目录隐藏，保险箱里才会还原成一个文件夹；
    // 单个视频留空，加入后就直接躺在保险箱首页（不凭空长出一个上层目录）
    var pendingHide by remember { mutableStateOf<VaultHide?>(null) }
    // 隐藏前需要先解锁保险箱：把这些视频暂存，解锁成功后接着隐藏
    var unlockThenHide by remember { mutableStateOf<VaultHide?>(null) }
    var permissionDialog by remember { mutableStateOf(false) }
    // 权限对话框不能只是"告诉用户去开启"：确认框已经收起了，用户授权回来后
    // 必须接着执行刚才那一步，否则只能重新长按、重新确认，还容易拿到过期条目。
    var pendingPermissionOp by remember { mutableStateOf<(() -> Unit)?>(null) }
    var busyText by remember { mutableStateOf<String?>(null) }
    // 可量化的长任务（加密进保险箱）额外带百分比与副标题；普通忙碌只转圈。
    var busyProgress by remember { mutableStateOf<Float?>(null) }
    var busyDetail by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<VideoItem?>(null) }
    // 多选删除（含多选里的文件夹）：与单条一样先确认，不能因为「选了好几个」就跳过
    var pendingMultiDelete by remember { mutableStateOf<List<VideoItem>?>(null) }
    // 「被相册云同步放回来」的持久标记（原路径 → 标记时间）。
    // 卡片左上角据此显示感叹号；点感叹号弹说明，点视频本体让用户选用哪个应用打开。
    val cloudRestoredMarks by CloudRestoreMarks.marks.collectAsStateWithLifecycle()
    // 点感叹号后要解释的条目（不是删除后立刻弹窗：回填常在几十秒后才发生，
    // 那时用户已在做别的事，弹窗会打断操作且关掉就丢失）
    var cloudRestoredInfo by remember { mutableStateOf<VideoItem?>(null) }
    // 删除历史（批量）：只清观看记录，不动文件，同样要二次确认
    var pendingHistoryDelete by remember { mutableStateOf<List<VideoItem>?>(null) }
    // 「加入列表」的目标由用户自己选
    var pendingAdd by remember { mutableStateOf<List<VideoItem>?>(null) }

    /** 需要完整文件权限的操作统一走这里；缺权限时把动作存住，授权回来自动续做 */
    fun guarded(action: () -> Unit) {
        if (FileOps.hasAllFiles(context)) {
            action()
        } else {
            pendingPermissionOp = action
            permissionDialog = true
        }
    }

    /** 授权返回后重新扫描媒体库，再用最新条目续做刚才被拦下的操作 */
    fun resumePendingPermissionOp() {
        val op = pendingPermissionOp ?: return
        pendingPermissionOp = null
        permissionDialog = false
        scope.launch {
            Graph.local.scan(silent = true)
            op()
        }
    }

    val sortKey = remember(sortName) { runCatching { SortKey.valueOf(sortName) }.getOrDefault(SortKey.DATE) }

    val permission = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED,
        )
    }
    fun askPermission() {
        com.yaoahos.mypureplayer.MainActivity.requestPermission(context, permission) { ok ->
            granted = ok
            if (ok) scope.launch { Graph.local.scan(silent = true) }
        }
    }

    /**
     * 自动扫描节流时间戳，**每个页面实例各一份**。
     *
     * 之前是文件级全局变量：从本地页切到别处、再回到本地页（新实例）时，
     * 仍会被上一个实例写入的时间戳挡住，1.5 秒内的「回来就补一次扫描」被静默跳过，
     * 表现为刚删/加的视频回到本地页还没出现。现在随实例 remember，节流只在
     * 同一个实例内生效（同一页面里来回切页仍不重复扫），换实例从 0 起算。
     */
    val lastAutoScanAt = remember { mutableLongStateOf(0L) }

    /**
     * 回到本页时补一次静默扫描。
     *
     * 必须**等转场结束**再扫：MediaStore 查询回来会换掉整个 videos 列表，
     * 列表重建 + 缩略图解码如果正好压在页面滑入的那 300ms 上，表现就是
     * 「从里层页面返回底栏时卡一下」—— 用户这次的第二条反馈。
     * 页面内进文件夹之所以流畅，就是因为那条路径不重建整个列表。
     *
     * 另外加一个最小间隔：连续来回切页时不要每次都扫（内容没变，白扫）。
     */
    fun autoScan() {
        if (!granted) return
        val now = System.currentTimeMillis()
        if (now - lastAutoScanAt.longValue < AUTO_SCAN_MIN_GAP_MS) return
        lastAutoScanAt.longValue = now
        scope.launch { Graph.local.scan(silent = true) }
    }

    LaunchedEffect(Unit) {
        // 文件夹目的地只读首页已经加载好的内存数据：进 Camera 这类视频很多目录时，
        // 一次 MediaStore 全量扫描 + 保险箱/回收站读盘正好压在 300ms 转场落位那一帧，
        // 就是"进文件夹卡一下"的来源。扫描只在首页做，文件夹里需要刷新时走下拉刷新。
        if (currentFolderKey == null) {
            if (granted) autoScan() else askPermission()
            Graph.vault.load()
            Graph.trash.load()
            // 「被相册云同步放回来」的标记：读盘一次，之后由 flow 推送
            CloudRestoreMarks.load(context)
        }
    }

    // **不再做自动对账**（2026-12-14 方案定稿）。
    //
    // 早先这里会在「本地列表查不到这个路径」时自动摘掉感叹号，逻辑是
    // 「文件都没了，标记也该没」。但新约定下感叹号的含义是
    // **「现在同时存在两份」**，而不是「文件还在不在」：
    //  · 用户彻底删除后，本地那份没了，**云端还留着** —— 感叹号必须继续挂，
    //    它正是在说「你以为删干净了，其实没有」；
    //  · 用户去相册里删掉后，云端那份也没了，但只要回收站/保险箱里那份还在，
    //    标记就仍然有意义（下次恢复还是会产生第二份）。
    // 唯一消除条件是「从回收站/保险箱恢复」，由那条流程显式调用 clear()。

    // 首次进视频多的文件夹会掉帧：首屏十几张卡同时生成缩略图（分配位图+JPEG落盘+
    // 重组）压在 300ms 滑入动画上。转场期间先暂停本地缩略图生成，落位后再统一
    // 恢复、渐次出图；磁盘缓存命中的（滑到底后再进）不受影响，照常秒开。
    LaunchedEffect(currentFolderKey) {
        if (currentFolderKey == null) return@LaunchedEffect
        Thumbnails.pauseLocalThumbs()
        try {
            delay(TRANSITION_SETTLE_MS)
        } finally {
            Thumbnails.resumeLocalThumbs()
        }
        // 进目录时给本地条目一次自愈机会（2026-12-09 补齐）。
        //
        // 此前本地**没有**任何恢复入口：`allowRetry` 内部只清 SMB 条目，本地列表页
        // 也从不调用它。于是「刚录完 / 刚拷进来」的文件在媒体库出图之前失败两次，
        // 就落下一周的判死标记 —— 用户看到的是「这个视频第一次没生成，以后一直没有图」。
        // 这里放在转场落位之后调用，只清「近期失败」的标记（窗口见
        // `LOCAL_RESCUE_WINDOW_MS`），不会每进一次目录就把所有坏文件重抽一遍。
        Thumbnails.allowRetry(context, videos)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (FileOps.hasAllFiles(context)) resumePendingPermissionOp()
        // 文件夹页不在 ON_RESUME 里全量扫描，否则每次从视频详情/播放页返回都会重建整张列表
        if (!granted || currentFolderKey != null) return@LifecycleEventEffect
        scope.launch {
            // 让转场先跑完（页面切换约 300ms 落位）
            delay(TRANSITION_SETTLE_MS)
            autoScan()
        }
    }

    val durationVersion by Thumbnails.durationVersion.collectAsStateWithLifecycle()
    val durationTick = if (sortKey == SortKey.DURATION) durationVersion else 0
    // 先按目录收窄，再过滤/排序。
    //
    // 旧实现对着整个本地库做一次 filter + sortedWith，再在结果里挑出本目录的视频。
    // 首页（几千条）需要这样；但进了文件夹页只要本目录那几十上百条，却也把全库
    // 重新排一遍 —— 每次进入都是一次纯属白干的主线程开销，视频越多越明显。
    val folderPath = folderPathState.value
    val baseVideos = remember(videos, currentFolderKey, folderPath) {
        if (currentFolderKey == null) videos else videos.filter { v ->
            v.folderKey == currentFolderKey ||
                (folderPath != null && v.localPath?.substringBeforeLast('/') == folderPath)
        }
    }
    // 播放队列用这份：只按页面排序，不含搜索过滤 —— 搜索只影响显示
    val orderedAll = remember(baseVideos, sortKey, ascending, durationTick, cloudRestoredMarks) {
        val comparator: Comparator<VideoItem> = when (sortKey) {
            SortKey.NAME -> compareBy(NaturalOrder) { it.title }
            SortKey.DATE -> compareBy { it.dateTaken.takeIf { t -> t > 0L } ?: it.dateModified }
            SortKey.DURATION -> compareBy { mediaDuration(it) }
            SortKey.SIZE -> compareBy { it.sizeBytes }
        }
        val sorted = baseVideos.sortedWith(if (ascending) comparator else comparator.reversed())
        // **带感叹号的置顶，且不吃排序影响**（2026-12-14 用户要求）。
        //
        // 这些视频「现在同时存在两份」，是需要用户马上处理的那几条；排在列表中间
        // 会被随手滑过去。所以无论按标题/日期/时长/大小排、也无论正序倒序，
        // 它们始终在最上面。
        //
        // 置顶组**内部仍按当前排序规则**排（用户要求「置顶的视频之间可以遵循其排序效果」）：
        // 上面这句 `sorted` 已经按 comparator 排好，这里只做一次分区（partition），
        // 天然保留了各自组内的相对顺序，不需要再排一遍。
        val (marked, others) = sorted.partition { cloudRestoredMarks.containsKey(it.localPath) }
        marked + others
    }
    val filtered = remember(orderedAll, query) {
        if (query.isBlank()) orderedAll else orderedAll.filter { item ->
            item.title.contains(query, ignoreCase = true) ||
                item.fileName.contains(query, ignoreCase = true) ||
                item.folderName.contains(query, ignoreCase = true)
        }
    }

    // 文件夹分组只有首页用得到：目录页不分文件夹，也不显示文件夹卡片。
    // 目录页跳过这次 groupBy + 排序，同样是「进入时少做一件与当前页无关的事」。
    val groups = if (currentFolderKey == null) {
        remember(videos) { Graph.local.folders() }
    } else {
        emptyList()
    }
    // v:/d: 前缀区分视频与文件夹，避免两者 id 恰好相同
    val selectedVideos = remember(videos, selection.ids) {
        videos.filter { selection.contains("v:${it.id}") }
    }
    val historyKeys = remember(history) {
        history.mapTo(HashSet()) { it.videoId to it.source }
    }
    val hasHistory = remember(selectedVideos, historyKeys) {
        selectedVideos.any { (it.id to it.source) in historyKeys }
    }
    val selectedGroups = remember(groups, selection.ids) {
        groups.filter { selection.contains("d:${it.key}") }
    }
    val selectedCount = selectedVideos.size + selectedGroups.size
    val soloVideo = selectedVideos.singleOrNull()
    val soloGroup = selectedGroups.singleOrNull()
    // filtered 已经在目录页按 folderKey 收窄过，这里直接就是本页要显示的视频
    val scopedVideos = filtered
    val currentFolderName = remember(currentFolderKey, scopedVideos) {
        if (currentFolderKey == null) ""
        else scopedVideos.firstOrNull()?.folderName?.takeIf { it.isNotBlank() } ?: "文件夹"
    }
    // browseMode=1（文件夹）：只列文件夹；进入某个文件夹后只列该文件夹的视频。
    // browseMode=2（视频）：铺平列出全部视频，不显示文件夹、退出文件夹层级。
    val visibleFolders = remember(groups, query, browseMode, currentFolderKey) {
        if (currentFolderKey != null || browseMode == 2) emptyList()
        else groups.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
    }
    // 搜索时**必须**铺平所有命中视频，不管当前是「文件夹」浏览方式。
    // 旧实现只按 browseMode 决定铺不铺视频，于是首页搜 "Big" 只拿文件夹名去匹配，
    // 明明有 Big Buck Bunny 也回「没有匹配的内容」—— 用户只会以为搜索坏了。
    // 进了某个文件夹时 scopedVideos 已经只剩本目录，这里不会跨目录。
    val searching = query.isNotBlank()
    val visibleVideos = when {
        searching -> scopedVideos
        browseMode == 1 && currentFolderKey == null -> emptyList()
        else -> scopedVideos
    }

    // 「在文件夹中显示」的定位描边只在刚跳进来时有意义：它标的是"你要找的就是这一条"。
    // 用户播完这条视频再返回，描边还亮着就会被误认成多选选中态（用户 2026-11-27 反馈）。
    // 因此这里不直接用路由参数，而是留一份可清空的状态：匹配到的那条一开始播放就置空。
    // 用 rememberSaveable 记住 focus 作为输入：换一个目标重新跳转时能重新生效。
    var activeFocus by rememberSaveable(focus) { mutableStateOf(focus) }

    // 「在文件夹中显示」的目标定位：瞬时滚动到目标卡片，不引入新动画。
    // 列表前面可能有文件夹行（首页场景），算上偏移；文件夹目的地里 visibleFolders 为空。
    val localKeys = remember(visibleFolders, visibleVideos) {
        visibleFolders.map { "d${it.key}" } + visibleVideos.map { it.id }
    }
    val gridState = rememberRestoredGridState(localKeys, localKeys.isNotEmpty())
    val focusIndex = remember(visibleVideos, activeFocus) {
        if (activeFocus.isBlank()) -1
        else visibleVideos.indexOfFirst { FileLocation.matches(it, activeFocus) }
    }
    // 定位只做一次：返回播放页后数据重载可能再次触发本 effect，若不限一次
    // 会把用户原本的滚动位置强行拽回 focus 条目（「返回列表位置不对」）。
    var focusAppliedFor by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(activeFocus, focusIndex, visibleVideos.size, visibleFolders.size, browseMode, gridMode) {
        if (focusIndex < 0 || activeFocus.isBlank() || focusAppliedFor == activeFocus) return@LaunchedEffect
        gridState.scrollToItem((visibleFolders.size + focusIndex).coerceAtLeast(0))
        focusAppliedFor = activeFocus
    }

    // 切换排序 → **回到页面顶部**（2026-12-14 用户要求）。
    //
    // 原来排序一变，列表内容整体重排，但滚动位置还停在原来的偏移上 ——
    // 用户看到的是「中间某一条被挪到了顶上」，第一屏不再是排序结果的开头，
    // 排序动作在视觉上像没生效。这里在排序键 / 方向变化时把列表滚回顶部。
    //
    // 用 `scrollToItem(0)` 而不是动画：排序是立刻生效的操作，
    // 让用户等一段滚动动画没有意义，反而会看到一堆条目从眼前闪过。
    //
    // **不用 `sortSettled` 那种「首次跳过」的写法**：它依赖 LaunchedEffect
    // 第一次执行的时机，而这一页在切排序时会先重组、再让 effect 重启，
    // 判定经常错位（实测：切换后列表没回顶）。这里改为记住**上一次的值**，
    // 只有它真的变了才滚 —— 首次组合时「上一次」等于当前值，自然不动。
    // 回顶不再由「排序值变化」隐式触发（2026-12-17）。
    // 面板的 onPreview 会实时改正式排序值，隐式回顶会让「点几下再取消」
    // 丢掉打开面板前的位置。现在只在确定时回顶，取消按快照恢复。
    var sortScrollSnapshot by remember { mutableStateOf<Pair<Int, Int>?>(null) }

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

    /**
     * 忙碌遮罩的统一实现。
     *
     * [showProgress] 为 false 时只有转圈（重命名、复制、移入回收站这些瞬时的或
     * 无法估量的操作）；为 true 时显示条形进度。加密一个大文件要几秒到几十秒，
     * 只转圈会让人以为卡死；百分比按 1% 节流（加密回调是 256KB 一次的，
     * 不节流会把重组打爆）。
     */
    /**
     * 自动刷新收圈之后再发提示。
     *
     * 以前是「先 Notice、后 scan()」：数据层扫描几十毫秒就结束，但下拉刷新指示器
     * 收起要走动画，提示条已经出现在顶部，列表上方的圈还在转 —— 用户看到的就是
     * 「提示已出、刷新按钮没消失」。这里把扫描、等待落位、提示串成同一条顺序。
     */
    suspend fun scanThenNotice(text: String, error: Boolean = false) {
        // 静默扫描：操作完成后列表要更新，但不必让下拉刷新图标再转一次。
        // 只有用户亲手下拉才显示指示器；这里是「删完顺手刷新」，出提示就够了。
        Graph.local.scan(silent = true)
        // 若此刻正好有用户发起的刷新在跑，等它收圈后再提示，避免两段反馈叠在一起。
        val deadline = System.currentTimeMillis() + 1_500L
        while (Graph.local.scanning.value && System.currentTimeMillis() < deadline) {
            delay(30L)
        }
        kotlinx.coroutines.android.awaitFrame()
        if (error) Notice.error(text) else Notice.success(text)
    }

    fun runBusyInternal(
        text: String,
        showProgress: Boolean,
        block: suspend ((Float, String?) -> Unit) -> String,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        scope.launch {
            // 遮罩延迟 [BUSY_SHOW_DELAY_MS] 出现，与下拉刷新同一门槛。
            //
            // 真机实测：移入回收站从点确认到文件消失只要 209ms（rename，不复制），
            // 但遮罩一进一出要 400ms 以上 —— 用户看到的是「闪了一下的转圈」。
            // 250ms 内完成的直接出结果，没有转圈；真的慢（保险箱加密、复制大文件）
            // 才看到遮罩。带进度条的操作不延迟，它们本来就要跑几秒。
            val showJob = launch {
                if (!showProgress) kotlinx.coroutines.delay(BUSY_SHOW_DELAY_MS)
                busyProgress = if (showProgress) 0f else null
                busyDetail = null
                busyText = text
            }
            var lastPercent = -1
            val report: (Float, String?) -> Unit = { fraction, detail ->
                val value = fraction.coerceIn(0f, 1f)
                val percent = (value * 100).toInt()
                if (percent != lastPercent) {
                    lastPercent = percent
                    busyProgress = value
                    if (detail != null) busyDetail = detail
                }
            }
            val result = runCatching { block(report) }
            showJob.cancel()
            busyText = null
            busyProgress = null
            busyDetail = null
            // 显式语气，不再靠中文关键词猜；异常即失败，成功结果统一 success。
            // 两种结果都等这次自动刷新收圈后再提示，顺序一致。
            result.fold(
                onSuccess = { scanThenNotice(it) },
                onFailure = { scanThenNotice(IssueText.reason(it, "操作失败"), error = true) },
            )
            onDone?.invoke(result.isSuccess)
        }
    }

    fun runBusyProgress(
        text: String,
        block: suspend ((Float, String?) -> Unit) -> String,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        runBusyInternal(text, showProgress = true, block, onDone)
    }

    fun runBusy(
        text: String,
        onDone: ((Boolean) -> Unit)? = null,
        block: suspend () -> String,
    ) {
        runBusyInternal(text, showProgress = false, block = { block() }, onDone = onDone)
    }

    // 目录层级改由 NavHost 目的地承载后，这一层不再是「页内位移」，而是整页转场：
    // 进入时新页从右滑入、返回时旧页右滑出，全部由 AppNavHost 的 page 套动画接管。
    // 因此不再需要页内 Animatable / graphicsLayer，也不再需要额外垫背景补空白。
    Box(Modifier.fillMaxSize().glassPageBackground()) {
    MainScaffold(
        topBar = {
            if (selection.active) {
                PageTopBar(
                    title = "已选择 $selectedCount 项",
                    subtitle = null,
                    onBack = { selection.exit() },
                    backIcon = Icons.Rounded.Close,
                    backLabel = "退出选择",
                    actions = {
                        val allKeys = visibleFolders.map { "d:${it.key}" } + visibleVideos.map { "v:${it.id}" }
                        val allSelected = allKeys.isNotEmpty() && selectedCount == allKeys.size
                        GlassIconButton(onClick = {
                            // 取消全选只清勾选项，不退出选择态
                            if (allSelected) selection.clear()
                            else selection.replaceAll(allKeys)
                        }) {
                            Icon(
                                // **全选/取消全选要有不同的图形**（2026-12-12 用户要求）。
                                // 原先两种状态都是 SelectAll，勾满后右上角毫无变化，
                                // 看不出「再点一下是取消」。
                                if (allSelected) Icons.Filled.CheckBox else Icons.Outlined.SelectAll,
                                contentDescription = if (allSelected) "取消全选" else "全选",

                                tint = if (allSelected) MaterialTheme.colorScheme.primary

                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    },
                )
            } else {
                PageTopBar(
                    title = if (currentFolderKey == null) "本地视频" else currentFolderName,
                    subtitle = when {
                        videos.isEmpty() -> "自动扫描本机视频"
                        // 与各类选择页同一口径：只显示本页面实际存在的类别与数量
                        else -> selectionCounts(visibleFolders.size, visibleVideos.size)
                    },
                    onBack = if (currentFolderKey != null) ({ navController.popBackStack() }) else null,
                    actions = {
                        // 没有视频时搜索/排序都没有对象，右上角只留返回键。
                        // 用全量 videos 而不是 visible*：搜索没命中时按钮必须还在，否则关不掉搜索。
                        if (videos.isNotEmpty()) {
                            GlassIconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                                Icon(Icons.Rounded.Search, contentDescription = "搜索")
                            }
                            GlassIconButton(onClick = {
                                sortDraft = MediaSortDraft(gridMode, sortName, ascending, browseMode)
                                sortScrollSnapshot = gridState.firstVisibleItemIndex to
                                    gridState.firstVisibleItemScrollOffset
                                sortSheetOpen = true
                            }) {
                                Icon(Icons.Rounded.Tune, contentDescription = "排列与排序")
                            }
                        }
                    },
                )
            }
        },
        bottomBar = {
            if (selection.active) {
                val canAct = selectedCount > 0
                val sheetVideos = selectedVideos + selectedGroups.flatMap { it.videos }
                SelectionActionBar(
                    actions = listOf(
                        SelectionAction(
                            icon = if (soloGroup != null) Icons.Rounded.Folder else Icons.Rounded.PlayArrow,
                            label = if (soloGroup != null) "打开" else "播放",
                            enabled = canAct && selectedCount == 1,
                        ) {
                            when {
                                soloVideo != null -> {
                                    selection.exit()
                                    startPlayback(navController, soloVideo, orderedAll)
                                }
                                soloGroup != null -> {
                                    selection.exit()
                                    navController.navigateOnce(Routes.localFolder(soloGroup.key))
                                }
                            }
                        },
                        SelectionAction(Icons.Rounded.Info, "详情", enabled = canAct && selectedCount == 1) {
                            if (soloVideo != null) infoItem = soloVideo else if (soloGroup != null) infoFolder = soloGroup
                        },
                        // 隐藏支持多选：无论选的是视频还是文件夹，都拆成一条条视频
                        // 平铺进保险箱，不再维持目录结构（整夹加入/还原要反复读写，太慢）。
                        SelectionAction(
                            Icons.Rounded.Lock,
                            "隐藏",
                            enabled = canAct && sheetVideos.isNotEmpty(),
                        ) {
                            guarded {
                                val request = when {
                                    selectedCount == 1 && soloVideo != null ->
                                        VaultHide(listOf(soloVideo))
                                    sheetVideos.isNotEmpty() -> VaultHide(sheetVideos)
                                    else -> null
                                }
                                if (request != null) {
                                    when {
                                        !vaultConfig.enabled -> { pendingHide = request; vaultSetupOpen = true }
                                        !vaultUnlocked -> unlockThenHide = request
                                        else -> hideToVault(request, context) { text, block -> runBusyProgress(text, block) }
                                    }
                                }
                            }
                            selection.exit()
                        },
                        // 以下都在「更多」里：加入列表与分享是只读，其余会改动文件或保险箱
                        SelectionAction(
                            Icons.AutoMirrored.Rounded.FormatListBulleted,
                            "加入列表",
                            enabled = canAct && sheetVideos.isNotEmpty(),
                        ) {
                            // 目标由用户选，不默认进正在播放
                            pendingAdd = sheetVideos
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.Share, "分享", enabled = canAct && soloVideo != null) {
                            soloVideo?.let { FileOps.share(context, it) }
                        },
                        SelectionAction(Icons.Rounded.DriveFileRenameOutline, "重命名", enabled = canAct && soloVideo != null) {
                            soloVideo?.let { guarded { renameItem = it } }
                            // 与「重置缩略图」「删除」一致：打开重命名就退出选择态，
                            // 否则改名刷新后页面仍停留在已选择 N 项，选中项还是旧条目。
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.ContentCopy, "复制到…", enabled = canAct && soloVideo != null) {
                            soloVideo?.let { guarded { dirOp = it to true } }
                            selection.exit()
                        },
                        SelectionAction(Icons.AutoMirrored.Rounded.DriveFileMove, "移动到…", enabled = canAct && soloVideo != null) {
                            soloVideo?.let { guarded { dirOp = it to false } }
                            selection.exit()
                        },
                        // 「重置缩略图」本地也有，排在「删除」上方：破坏性操作放最后。
                        //
                        // 以前只有网络页挂了这个入口：本地电影一旦抽成了黑图（片头黑场、
                        // 片长 10% 处正好是转场），就只能等用户清整个缩略图缓存，
                        // 而那个动作会连带清掉所有好图。单条重抽既精准又不牵动别人。
                        //
                        // 交互与网络页逐条一致（三段式反馈）：先提示正在生成、6 秒内
                        // 拿到结果给结论、拿不到就说还在后台跑 —— 不同页面同一操作不该有两套说法。
                        SelectionAction(
                            // 与网络页同一个图标：同一个动作在不同页面不该长得不一样
                            Icons.Rounded.Refresh,
                            "重置缩略图",
                            // 关闭缩略图时不生成新封面，重置也没有意义，置灰
                            enabled = canAct && soloVideo != null && settings.thumbnails,
                        ) {
                            val target = soloVideo
                            selection.exit()
                            if (target != null) {
                                scope.launch {
                                    Notice.info("正在重新生成缩略图…")
                                    val ok = runCatching {
                                        Thumbnails.resetThumbnail(context, target, null).await()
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
                        SelectionAction(Icons.Rounded.DeleteOutline, "删除", enabled = canAct, danger = true) {
                            when {
                                // 单条/单文件夹走确认框：确认后才退出选择态，取消时保留选中项
                                soloVideo != null -> pendingDelete = soloVideo
                                soloGroup != null -> pendingFolderDelete = soloGroup
                                else -> {
                                    // 多选：同样先弹确认框，确认后才真正移入回收站
                                    val targets = selectedVideos + selectedGroups.flatMap { it.videos }
                                    if (targets.isNotEmpty()) pendingMultiDelete = targets
                                }
                            }
                        },
                    ) + listOfNotNull(
                        // 只清观看记录，不动视频文件；选中项里没有任何历史时置灰。
                        // 文件夹本身没有观看记录，只选中文件夹时这一项直接不出现，
                        // 而不是摆一个永远点不动的灰按钮。
                        if (selectedVideos.isEmpty()) {
                            null
                        } else {
                            SelectionAction(
                                Icons.Rounded.DeleteSweep,
                                "删除历史",
                                enabled = canAct && hasHistory,
                            ) {
                                val targets = selectedVideos
                                if (targets.isNotEmpty()) pendingHistoryDelete = targets
                                selection.exit()
                            }
                        },
                    ),
                    moreSheetTitle = if (selectedCount == 1) {
                        soloVideo?.title ?: soloGroup?.name ?: "更多操作"
                    } else "已选择 $selectedCount 项",
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp),
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
        com.yaoahos.mypureplayer.ui.components.PullRefreshBox(
            isRefreshing = scanning,
            onRefresh = { scope.launch { Graph.local.scan() } },
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(Modifier.fillMaxSize()) {
                if (searchOpen) {
                    SearchField(
                        query = query,
                        onQueryChange = { query = it },
                        onClose = { searchOpen = false; query = "" },
                    )
                }

                when {
                    // 三种空态都套 ScrollableFill：空页面也要能下拉刷新。
                    // 之前它们是不可滚动的 Column，nestedScroll 收不到任何手势 ——
                    // 列表为空时下拉毫无反应，只能去点中间的按钮。
                    !granted -> ScrollableFill {
                        EmptyState(
                            icon = Icons.Rounded.Lock,
                            title = "需要视频读取权限",
                            actionLabel = "授予权限",
                            onAction = { askPermission() },
                        )
                    }

                    // 首扫与下拉刷新统一交给 PullRefreshBox 顶部的转圈，
                    // 不再在这里另画一个居中转圈，避免「上面一个、中间一个」两个刷新提示。
                    videos.isEmpty() -> ScrollableFill {
                        // 不给按钮：这一页的空态本身就能下拉刷新（外层 PullRefreshBox +
                        // ScrollableFill），按钮只是把同一个动作抄了一遍，还占掉空态的视觉重心。
                        EmptyState(
                            icon = Icons.Rounded.Movie,
                            title = "还没有本地视频",
                        )
                    }

                    visibleFolders.isEmpty() && visibleVideos.isEmpty() -> ScrollableFill {
                        // 分两种：搜索没命中 / 这个文件夹本来就是空的。
                        val searching = query.isNotBlank()
                        EmptyState(
                            icon = if (searching) Icons.Rounded.Search else Icons.Rounded.CreateNewFolder,
                            title = if (searching) "没有匹配的内容" else "这个文件夹是空的",
                        )
                    }

                    gridMode -> LazyVerticalGrid(
                        columns = adaptiveMediaGridCells(),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = PageMetrics.HPad, end = PageMetrics.HPad, top = PageMetrics.ContentTopGap, bottom = PageMetrics.ContentBottomGap),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // 「文件夹 / 视频」由 browseMode 决定，同一时刻只铺一种，不加分组标题。
                        items(visibleFolders, key = { "d${it.key}" }) { group ->
                            MediaFolderGridCard(
                                name = group.name,
                                subtitle = "${group.videos.size} 个视频",
                                onClick = {
                                    if (selection.active) selection.toggle("d:${group.key}")
                                    else openFolder(group.key)
                                },
                                onLongClick = { selection.enter("d:${group.key}") },
                                selected = selection.contains("d:${group.key}"),
                                selecting = selection.active,
                                // 这个目录里装着最近播放的那一条：标题一起上色，
                                // 从抽屉里退回来也能顺着颜色找到上次看到哪
                                lastPlayed = group.videos.any { it.id == settings.lastLocalPlayedId },
                            )
                        }
                        items(visibleVideos, key = { it.id }) { item ->
                            VideoGridCard(
                                item = item,
                                onClick = {
                                    if (selection.active) selection.toggle("v:${item.id}")
                                    else {
                                        playFromFocus(item) { startPlayback(navController, item, orderedAll) }
                                    }
                                },
                                onLongClick = { selection.enter("v:${item.id}") },
                                selected = selection.contains("v:${item.id}"),
                                selecting = selection.active,
                                lastPlayed = item.id == settings.lastLocalPlayedId,
                                focused = FileLocation.matches(item, activeFocus),
                                restoredMark = cloudRestoredMarks.containsKey(item.localPath),
                                onMarkClick = { cloudRestoredInfo = item },
                            )
                        }
                    }

                    else -> LazyVerticalGrid(
                        columns = listRowColumns(),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = PageMetrics.HPad, end = PageMetrics.HPad, top = PageMetrics.ContentTopGap, bottom = PageMetrics.ContentBottomGap),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // 同宫格视图：文件夹 / 视频由 browseMode 决定，无需分组标题。
                        items(visibleFolders, key = { "d${it.key}" }) { group ->
                            ListRowContainer {
                                MediaFolderRow(
                                    name = group.name,
                                    subtitle = "${group.videos.size} 个视频",
                                    // 与网格卡片一致显示视频数量；副标题与标题作为一组相对图标整体居中。
                                    showSubtitle = true,
                                    onClick = {
                                        if (selection.active) selection.toggle("d:${group.key}")
                                        else openFolder(group.key)
                                    },
                                    onLongClick = { selection.enter("d:${group.key}") },
                                    selected = selection.contains("d:${group.key}"),
                                    lastPlayed = group.videos.any { it.id == settings.lastLocalPlayedId },
                                    selecting = selection.active,
                                )
                            }
                        }
                        items(visibleVideos, key = { it.id }) { item ->
                            ListRowContainer {
                                VideoListRow(
                                    item = item,
                                    onClick = {
                                        if (selection.active) selection.toggle("v:${item.id}")
                                        else {
                                            playFromFocus(item) { startPlayback(navController, item, orderedAll) }
                                        }
                                    },
                                    onLongClick = { selection.enter("v:${item.id}") },
                                    selected = selection.contains("v:${item.id}"),
                                    selecting = selection.active,
                                    lastPlayed = item.id == settings.lastLocalPlayedId,
                                    focused = FileLocation.matches(item, activeFocus),
                                    // 被相册云同步放回来的那一条：左上角挂感叹号。
                                    // 点感叹号解释来由（不播放），点视频本体仍然正常播放 ——
                                    // 标记不能挡住主操作。
                                    restoredMark = cloudRestoredMarks.containsKey(item.localPath),
                                    onMarkClick = { cloudRestoredInfo = item },
                                )
                            }
                        }
                    }
                }
            }
        }

            busyText?.let { text ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        Modifier
                            // 与全站弹窗同一块玻璃面板。早先这里用 panelStrong（近实色白片），
                            // 扫描/导入时这块浮层比其它弹窗白一大截，像另一套 UI。
                            .appDialogSurface(
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(PageMetrics.PanelRadius),
                                
                            )
                            .padding(horizontal = 28.dp, vertical = 22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val progress = busyProgress
                        if (progress == null) {
                            CircularProgressIndicator(Modifier.padding(2.dp))
                            Text(text, style = MaterialTheme.typography.bodyMedium)
                        } else {
                            // 有条形进度时不再叠一个转圈：标题 → 正在处理的文件 → 进度条 → 百分比，
                            // 与保险箱页解密、移出的进度弹窗保持同一套信息顺序。
                            Text(text, style = MaterialTheme.typography.bodyMedium)
                            busyDetail?.let { detail ->
                                Text(
                                    detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                )
                            }
                            com.yaoahos.mypureplayer.ui.components.WatchProgressBar(
                                progress = { progress },
                                modifier = Modifier.width(200.dp),
                            )
                            Text(
                                "${(progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
    }

    // ------------------------------------------------------------ 面板与对话框

    infoFolder?.let { group ->
        FolderInfoDialog(
            name = group.name,
            location = group.videos.firstOrNull()?.localPath
                ?.substringBeforeLast('/').orEmpty(),
            videoCount = group.videos.size,
            totalSize = group.videos.sumOf { it.sizeBytes },
            source = "本地",
            onDismiss = { infoFolder = null },
        )
    }

    renameItem?.let { item ->
        RenameDialog(
            item = item,
            isError = renameError,
            onTextChange = { renameError = false },
            onDismiss = {
                renameItem = null
                renameError = false
            },
            onConfirm = { newName ->
                // 与播放列表重命名完全同一套处理：点确定先同步校验同名冲突，
                // 不关弹窗、不置灰、不进忙碌遮罩、不触发列表重扫，顶部错误卡 + 标红；
                // 否则弹窗底下会闪一下黑影（runBusy 的遮罩/扫描引起的窗口重排）。
                val ext = item.fileName.substringAfterLast('.', "")
                val target = if (ext.isBlank()) newName else "$newName.$ext"
                val clash = item.localPath?.let { path ->
                    File(path).parentFile?.let { dir -> File(dir, target).exists() }
                } == true
                if (clash) {
                    renameError = true
                    Notice.error("同名文件已存在")
                    return@RenameDialog
                }
                // 与播放列表重命名完全同一套处理：不弹忙碌遮罩、不关弹窗、不触发重扫，
                // 成功才关弹窗并后台静默刷新列表；失败保留输入、输入框标红 + 顶部错误卡。
                scope.launch {
                    // 不回查 freshById：那会先触发一次全量扫描，弹窗还开着时就刷新底层列表，
                    // 表现为重命名瞬间弹窗底部页面闪一下。当前条目来自刚加载的列表，直接用即可。
                    val result = runCatching { FileOps.rename(context, item, newName) }
                        .getOrElse { Result.failure(it) }
                    result.fold(
                        onSuccess = {
                            renameItem = null
                            renameError = false
                            Notice.success("已重命名为 $newName")
                            Graph.local.scan(silent = true)
                            // 不再换路由：本层文件夹已按真实目录路径兜底匹配，
                            // 隐藏属性变化后仍留在同一页，普通重命名一样无闪动。
                        },
                        onFailure = {
                            renameError = true
                            Notice.error(IssueText.reason(it, "重命名失败"))
                        },
                    )
                }
            },
        )
    }

    infoItem?.let { item ->
        MediaInfoDialog(item = item, onDismiss = { infoItem = null })
    }

    dirOp?.let { (item, isCopy) ->
        DirPickerDialog(
            title = if (isCopy) "复制到" else "移动到",
            candidates = FileOps.knownVideoDirs(videos),
            // 源视频所在目录不允许作为目标：原地复制/移动没有意义。
            blockedDir = item.localPath?.let { File(it).parentFile },
            onDismiss = { dirOp = null },
            onPick = { dir ->
                dirOp = null
                // 同卷移动是瞬间的 rename；跨卷复制可能要几十秒，只转圈会让人以为卡死，
                // 所以这里直接用进度条形态，百分比由 copyFile 回报。
                runBusyProgress(
                    if (isCopy) "正在复制…" else "正在移动…",
                    { report ->
                        val fresh = Graph.local.freshById(item.id) ?: item
                        val onProgress: (Float) -> Unit = { report(it, null) }
                        val result = if (isCopy) FileOps.copyTo(context, fresh, dir, onProgress)
                        else FileOps.moveTo(context, fresh, dir, onProgress)
                        result.unwrapUserError("操作失败")
                        if (isCopy) "复制完成" else "移动完成"
                    },
                    onDone = { ok ->
                        if (ok) {
                            // 操作成功后留在原目录、还亮着选择态会让用户以为没做完：
                            // 清掉选择并直接落到目的文件夹，刚放进去的那条高亮。
                            selection.exit()
                            val destKey = Graph.local.videos.value.firstOrNull {
                                it.localPath?.substringBeforeLast('/') == dir.absolutePath
                            }?.folderKey
                            if (destKey != null) {
                                navController.navigateOnce(Routes.localFolder(destKey, focus = item.id)) {
                                    // 清掉源文件夹页：文件移走后那页已空，返回时不该再落到它。
                                    // 保留本地首页（LOCAL）作为目的文件夹的上一层，返回即回首页。
                                    popUpTo(Routes.LOCAL) { inclusive = false }
                                }
                            }
                        }
                    },
                )
            },
        )
    }

    unlockThenHide?.let { request ->
        VaultUnlockDialog(
            title = "解锁后隐藏",
            onDismiss = {
                unlockThenHide = null
                // 解锁后又不隐藏了：这次认证没有产生任何动作，不该留下解锁会话
                Graph.vault.lock()
            },
            onUnlocked = {
                unlockThenHide = null
                hideToVault(request, context) { text, block -> runBusyProgress(text, block) }
            },
        )
    }

    if (vaultSetupOpen) {
        VaultSetupDialog(
            onDismiss = { vaultSetupOpen = false; pendingHide = null },
            onDone = {
                vaultSetupOpen = false
                val request = pendingHide
                pendingHide = null
                if (request != null && request.items.isNotEmpty()) {
                    hideToVault(request, context) { text, block -> runBusyProgress(text, block) }
                }
            },
        )
    }

    // 排序面板取消后还原滚动位置：必须等回滚的排序重组提交后再滚。
    // 原来在 onDismiss 里直接 scrollToItem(index, offset)，那时列表还是预览的
    // 新排序、回滚尚未生效，index 指向的是错的 item —— 就是"经常还原不准"的根因。
    var sortRestoreToken by remember { mutableStateOf(0) }
    LaunchedEffect(sortRestoreToken) {
        if (sortRestoreToken == 0) return@LaunchedEffect
        val (index, offset) = sortScrollSnapshot ?: return@LaunchedEffect
        gridState.scrollToItem(index, offset)
        sortScrollSnapshot = null
    }

    if (sortSheetOpen) {
        // 「文件夹 / 视频」浏览方式只在首页层级有意义：进到某个文件夹后列表里全是该目录
        // 的视频，没有文件夹可切，面板里再摆一个浏览方式是无效选项。
        val inFolder = currentFolderKey != null
        SortLayoutSheet(
            onDismiss = {
                // 取消（含点遮罩/按返回键）要把 onPreview 的实时改动全部回滚到 opening 快照；
                // 只对"没点确定"生效——确定时 onApply 已先清空 sortDraft，这里不会覆盖。
                sortDraft?.let { draft ->
                    gridMode = draft.grid
                    sortName = draft.key
                    ascending = draft.ascending
                    browseMode = draft.browseMode
                }
                // 只请求还原，真正滚动交给上面的 LaunchedEffect，待回滚重组后执行。
                if (sortScrollSnapshot != null) sortRestoreToken++
                sortDraft = null
                sortSheetOpen = false
            },
            initialGrid = gridMode,
            initialSort = sortKey,
            initialAscending = ascending,
            entries = listOf(SortKey.NAME, SortKey.DATE, SortKey.DURATION, SortKey.SIZE),
            browseMode = if (inFolder) null else browseMode,
            onPreviewBrowseMode = { mode -> browseMode = mode },
            onApplyBrowseMode = { mode ->
                browseMode = mode
                // 「媒体浏览方式」只在首页出现；若确实在文件夹目的地里被切到「视频」，
                // 用 pop 退回首页，而不是改页内状态（目录层级已交给 NavHost）。
                if (mode == 2 && currentFolderKey != null) navController.popBackStack()
            },
            onPreview = { grid, key, asc ->
                gridMode = grid
                sortName = key.name
                ascending = asc
                // 全站统一：预览即跳页首，与「确定」同一手感。用户点选排序后立刻
                // 看到新顺序的头部；取消时 onDismiss 按 sortScrollSnapshot 回到原位。
                scope.launch { gridState.scrollToItem(0) }
            },
            onApply = { grid, key, asc ->
                gridMode = grid
                sortName = key.name
                ascending = asc
                sortDraft = null
                sortScrollSnapshot = null
                scope.launchUi {
                    gridState.scrollToItem(0)
                    if (settings.layoutAllLevels) {
                        Graph.settings.setLocalLayout(grid, key.name, asc, browseMode)
                    } else {
                        // 逐层模式：只写本层，其它层级与全局设置都不受影响。
                        // 「媒体浏览方式」只在本地首页有，层级里只在首页键保存它。
                        Graph.levelLayouts.put(
                            levelKey,
                            com.yaoahos.mypureplayer.data.LevelLayout(
                                grid = grid,
                                sort = key.name,
                                ascending = asc,
                                browseMode = if (currentFolderKey == null) browseMode else null,
                            ),
                        )
                    }
                }
            },
        )
    }

    pendingDelete?.let { item ->
        ConfirmDialog(
            title = "删除视频",
            message = "是否将「${item.fileName}」移入回收站？可从回收站恢复。",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                pendingDelete = null
                selection.exit()
                guarded {
                    runBusy("正在移入回收站…") {
                        val fresh = Graph.local.freshById(item.id) ?: item
                        val existing = fresh.localPath?.let { File(it).exists() } == true
                        if (!existing) {
                            // 路径已失效：把陈旧条目从列表摘掉，并说明列表已刷新
                            Graph.forgetGone(listOf(fresh))
                            "文件已不在原位置，列表已刷新"
                        } else {
                            Graph.trash.moveToTrash(fresh).unwrapUserError("删除失败").let {
                                    // 文件已经不在原处：历史和播放列表里的这一条同时摘掉
                                    Graph.forgetGone(listOf(fresh))
                                    // **观察一段时间看它会不会被云同步送回来**：
                                    // 厂商云相册不认「第三方删文件」这个动作，只认
                                    // 「在相册里删」，于是本地副本消失会被判成「丢了一份」，
                                    // 过一会儿又从云端补回原路径。
                                    //
                                    // 发现后**只打标记、不弹窗**：回填常在删完十几秒到
                                    // 一分钟后才发生，那时用户已经在做别的事，弹窗既打断
                                    // 操作、关掉信息也丢失；而真正能处理它的动作必须发生在
                                    // 那条视频的入口上。所以标记落到卡片左上角（感叹号），
                                    // 点它说明来由，点视频本体让用户自己选用哪个应用打开。
                                    // fresh.localPath 在此分支已非空（上面刚用它做过存在性判断）
                                    val path = fresh.localPath.orEmpty()
                                    if (path.isNotBlank()) {
                                        CloudRestoreWatch.watchAfterDelete(
                                            context = context,
                                            paths = listOf(path),
                                            expectedSizes = mapOf(path to fresh.sizeBytes),
                                        )
                                    }
                                    "已移入回收站"
                            }
                        }
                    }
                }
            },
            onDismiss = { pendingDelete = null },
        )
    }

    pendingMultiDelete?.let { targets ->
        ConfirmDialog(
            title = "删除视频",
            message = "是否将这 ${targets.size} 个视频移入回收站？可从回收站恢复。",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                pendingMultiDelete = null
                selection.exit()
                guarded {
                    scope.launch {
                        // 一次批量搬运、只落盘一次：逐个调 moveToTrash 时每搬一个都要
                        // 全量重写 trash.json 并推一次列表，50 个视频就是 50 次写盘。
                        val result = Graph.trash.moveManyToTrash(targets)
                        val movedPaths = result.moved.mapTo(HashSet()) { it.originalPath }
                        val movedItems = targets.filter { it.localPath in movedPaths }
                        // 只摘成功的：失败的还躺在原处，历史和播放列表也该继续留着
                        Graph.forgetGone(movedItems)
                        // 批量同样观察云同步回填（发现就逐条打标记，不弹窗）
                        val watched = movedItems.mapNotNull { it.localPath?.takeIf(String::isNotBlank) }
                        if (watched.isNotEmpty()) {
                            CloudRestoreWatch.watchAfterDelete(
                                context = context,
                                paths = watched,
                                expectedSizes = movedItems.associate { (it.localPath ?: "") to it.sizeBytes },
                            )
                        }
                        val failed = targets.size - result.moved.size
                        // 与单条删除同一条时序：先让自动刷新收圈，再出提示。
                        when {
                            result.moved.isEmpty() ->
                                scanThenNotice(result.firstError ?: "删除失败", error = true)
                            failed > 0 -> scanThenNotice(
                                "已移入回收站 ${result.moved.size} 个，" +
                                    "$failed 个失败：${result.firstError ?: "请检查存储权限"}",
                                error = true,
                            )
                            else -> scanThenNotice("已将 ${result.moved.size} 个视频移入回收站")
                        }
                    }
                }
            },
            onDismiss = { pendingMultiDelete = null },
        )
    }

    pendingHistoryDelete?.let { targets ->
        ConfirmDialog(
            title = "删除观看记录",
            message = "是否删除已选中的 ${targets.size} 个视频的观看记录？不会删除视频文件。",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                pendingHistoryDelete = null
                // 删记录前先抑制这几条的进度回写：否则刚删掉的行会被播放器
                // 下一次进度上报重新写回来（「删了又出现」）。
                com.yaoahos.mypureplayer.playback.Playback
                    .suppressProgressRewrite(targets.map { it.id })
                scope.launch {
                    val n = Graph.history.removeAll(targets.map { it.id })
                    Notice.success(if (n > 0) "已删除 $n 条观看记录" else "没有可删除的观看记录")
                }
                selection.exit()
            },
            onDismiss = { pendingHistoryDelete = null },
        )
    }

    pendingFolderDelete?.let { group ->
        ConfirmDialog(
            title = "删除文件夹里的视频",
            message = "是否将「${group.name}」里的 ${group.videos.size} 个视频移入回收站？可从回收站恢复。",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                pendingFolderDelete = null
                selection.exit()
                guarded {
                    runBusy("正在移入回收站…") {
                        // 授权往返期间列表可能已经变了，按 key 重新取这一组，
                        // 而不是拿对话框里记住的旧 FolderGroup 去删。
                        val fresh = Graph.local.freshFolder(group.key) ?: group
                        val existing = fresh.videos.any { it.localPath?.let { p -> File(p).exists() } == true }
                        if (!existing) {
                            Graph.forgetGone(fresh.videos)
                            "文件夹里的视频已不在原位置，列表已刷新"
                        } else {
                            // 只搬视频、不搬目录：目录里往往还混着字幕/封面等非视频文件，
                            // 整体搬走等于把它们一起删了。搬空之后原目录若已空，才把它删掉。
                            // 回收站里是**一条条视频**（不是一条文件夹记录），恢复时各自回原位。
                            val result = Graph.trash.moveFolderToTrash(fresh.videos)
                            // 只清真正搬走的那些（部分失败时留在原处的仍可继续看）
                            val movedPaths = result.moved.mapTo(HashSet()) { it.originalPath }
                            Graph.forgetGone(fresh.videos.filter { it.localPath in movedPaths })
                            val failed = fresh.videos.size - result.moved.size
                            when {
                                result.moved.isEmpty() -> result.firstError ?: "删除失败"
                                failed > 0 -> "已移入回收站 ${result.moved.size} 个，" +
                                    "$failed 个失败：${result.firstError ?: "请检查存储权限"}"
                                else -> "已把「${fresh.name}」里的 ${result.moved.size} 个视频移入回收站"
                            }
                        }
                    }
                }
            },
            onDismiss = { pendingFolderDelete = null },
        )
    }

    // 点感叹号后解释「它是被相册云同步放回来的」，并让用户自己选一个应用打开
    // （选相册 → 在相册里删掉才是真正删掉）。
    cloudRestoredInfo?.let { target ->
        CloudRestoredDialog(item = target, onDismiss = { cloudRestoredInfo = null })
    }

    if (permissionDialog) {
        AlertDialog(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(26.dp),
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.alertDialogGlassSurface(),
            tonalElevation = 0.dp,
            onDismissRequest = { permissionDialog = false; pendingPermissionOp = null },
            title = { Text("需要「所有文件访问权限」") },
            text = {
                Text(
                    "重命名、移动、删除需要「所有文件访问」权限。" +
                        "仅用于本机视频管理，不会上传数据。",
                )
            },
            confirmButton = {
                GlassDialogButton(onClick = {
                    permissionDialog = false
                    runCatching { context.startActivity(FileOps.allFilesSettingsIntent(context)) }
                }, tone = GlassButtonTone.Accent) { Text("去开启") }
            },
            dismissButton = {
                GlassDialogButton(onClick = { permissionDialog = false; pendingPermissionOp = null }) { Text("取消") }
            },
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
                    scope.launch {
                        Notice.playlistAdd(name, Graph.playlists.addVideos(targetId, items))
                    }
                }
            },
        )
    }
}

/**
 * 一次「隐藏」请求：只有视频列表，目录结构不再保留。
 */
private data class VaultHide(val items: List<VideoItem>)

/**
 * 把视频加密移入保险箱。长按面板与文件夹批量加入都走这一条路径。
 */
private fun hideToVault(
    request: VaultHide,
    /** 只用于启动「云同步回填」观察；加密本身不碰系统服务 */
    context: android.content.Context,
    runBusy: (String, suspend ((Float, String?) -> Unit) -> String) -> Unit,
) {
    if (request.items.isEmpty()) return
    runBusy("正在加密移入保险箱…") { report ->
        try {
            Graph.vault.add(request.items) { index, total, p ->
                // 多文件时总进度按「第几个 + 这个文件的百分比」折算，副标题给出文件名，
                // 否则一串大文件连着加密时，界面只有百分比没有「在动哪一个」。
                val count = total.coerceAtLeast(1)
                val overall = ((index + p) / count).coerceIn(0f, 1f)
                val name = request.items.getOrNull(index)?.fileName
                report(overall, if (total > 1 && name != null) "第 ${index + 1}/$total 个 · $name" else name)
            }.unwrapUserError("移入失败").let { count ->
                    // 加密成功后明文已删除，历史和播放列表里的对应条目一并摘掉
                    Graph.forgetGone(request.items)
                    // **只有「隐藏保存」才需要观察回填**（2026-12-15 修正）。
                    //
                    // 两种保存方式对原文件的处理根本不同，这是用户实测到的差异的成因：
                    //
                    //  · **隐藏保存**（`isHiddenMode`）：`renameTo()` 把原文件**移走**
                    //    到 `Android/media/<包名>/.vault`。原路径上真的没有文件了，
                    //    系统相册看到「本地副本消失」才会从云端补一份回来 ——
                    //    所以这里必须观察，补回来就要打标记。
                    //
                    //  · **加密保存**：`Crypto.encrypt()` 是**读源文件、另写一份密文**，
                    //    原文件**全程没有被移动或删除**，只是最后 `source.delete()`。
                    //    但相册那边看到的是「文件被本应用删掉了」这个动作，
                    //    小米相册会把它移进**自己的回收站**（所以不会自动补回）；
                    //    于是系统相册与本应用回收站里各有一份、互不影响。
                    //    这种情况下没有「原路径又被写回」这回事，
                    //    若仍开启观察，只会把「用户自己留着的原文件」误判成云同步回填
                    //    —— 那正是「从回收站/保险箱恢复时会提示被云备份恢复」的误报来源。
                    val hiddenNow = Graph.vault.isHiddenMode
                    if (hiddenNow) {
                        val watched = request.items.mapNotNull { it.localPath?.takeIf(String::isNotBlank) }
                        if (watched.isNotEmpty()) {
                            CloudRestoreWatch.watchAfterDelete(
                                context = context,
                                paths = watched,
                                expectedSizes = request.items.associate { (it.localPath ?: "") to it.sizeBytes },
                                origin = CloudRestoreMarks.Origin.VAULT,
                            )
                        }
                    }
                    "已将 $count 个视频移入保险箱"
            }
        } finally {
            // 在本地页解锁只服务于这一次加密动作，做完就把数据密钥从内存里收掉。
            // 否则「刚隐藏过视频」会变成之后进入保险箱免认证的通行证。
            Graph.vault.lock()
        }
    }
}

/**
 * 播放本地视频时，自动把同目录下的全部视频排进播放列表，并从点击的这一个开始播。
 */
fun startPlayback(
    navController: NavHostController,
    item: VideoItem,
    /** 当前页已经按用户所选方式排好的列表；传入后播放顺序与界面完全一致 */
    ordered: List<VideoItem>? = null,
    /** 回收站：不写入「正在播放」 */
    ephemeral: Boolean = false,
) {
    val folderVideos = when {
        ordered != null -> ordered
        item.source == MediaSource.LOCAL -> Graph.local.videosInFolder(item.folderKey)
        else -> emptyList()
    }
    val list = folderVideos.ifEmpty { listOf(item) }
    val index = list.indexOfFirst { it.id == item.id }
    // 目录列表里已经没有这一条（扫描之后又被删掉）时只播它自己：
    // 按 0 起播会默默换成同目录的第一条，用户看到的是「点 A 播了 B」。
    Playback.playChecked(
        if (index >= 0) list else listOf(item),
        index.coerceAtLeast(0),
        ephemeral = ephemeral,
    ) {
        // 把即将播放的这一条显式传进去：只读 Playback.state 可能还是上一次的对象，
        // 首次进入按上一条的方向起转场就会「先竖一下」
        navController.openPlayer(item)
    }
}

/**
 * 把业务失败从「成功字符串」里摘出来，转成异常交给 runBusy 的失败通道。
 *
 * 以前多处写 `result.fold(onSuccess = { "完成" }, onFailure = { IssueText.reason(...) })`，
 * 返回的是一个普通 String；runBusy 只把它当成功文案，于是「同名文件已存在」
 * 这类失败会以绿色成功提示弹出、弹窗还会被关掉。抛出的中文文案被 IssueText.reason
 * 判为已润色原样透出，最终走 Notice.error（红色）并保留用户输入。
 */
private fun <T> Result<T>.unwrapUserError(fallback: String): T = fold(
    onSuccess = { it },
    onFailure = { throw IllegalStateException(IssueText.reason(it, fallback)) },
)

/** 自动扫描的最小间隔：来回切页时不必每次都查一遍 MediaStore */
private const val AUTO_SCAN_MIN_GAP_MS = 1_500L
/** 等页面转场落位后再做重活（扫描 / 列表重建） */
private const val TRANSITION_SETTLE_MS = 320L
