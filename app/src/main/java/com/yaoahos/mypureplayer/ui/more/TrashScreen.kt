package com.yaoahos.mypureplayer.ui.more

import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.ui.components.GlassButtonTone
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.CloudRestoreMarks
import com.yaoahos.mypureplayer.data.CloudRestoreWatch
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.NaturalOrder
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.data.TrashEntry
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.InfoRow
import com.yaoahos.mypureplayer.ui.components.ListRowContainer
import com.yaoahos.mypureplayer.ui.components.ListSelection
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.MediaSortDraft
import com.yaoahos.mypureplayer.ui.components.MediaSortDraftSaver
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.SelectionBadge
import com.yaoahos.mypureplayer.ui.components.SelectionMoreSheet
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.SortLayoutSheet
import com.yaoahos.mypureplayer.ui.components.VideoGridCard
import com.yaoahos.mypureplayer.ui.components.Alerts
import com.yaoahos.mypureplayer.ui.components.VideoListRow
import com.yaoahos.mypureplayer.ui.components.adaptiveMediaGridCells
import com.yaoahos.mypureplayer.ui.components.alertDialogGlassSurface
import com.yaoahos.mypureplayer.ui.components.flashClick
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.listRowMinSize
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.rememberRestoredGridState
import com.yaoahos.mypureplayer.ui.local.startPlayback
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 回收站：删除的本地视频暂存在这里，可随时恢复；
 * 只有在这里再次删除才会真正抹掉。
 *
 * 列表里**只有视频**：删除整个文件夹时，是把里面的视频逐个搬进来、各自记住原路径，
 * 而不是为目录留一条「文件夹记录」。恢复时每个视频回到它原来所在的位置，
 * 原目录不在了会按需重建 —— 结果和没删过一样，但这里不会出现点不开、不能播的条目。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(navController: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by Graph.trash.entries.collectAsStateWithLifecycle()
    // 「清除播放进度」是否点亮要按选中项里到底有没有进度判断：
    // 回收站的进度有两处来源 —— 历史记录（卡片进度条读它）与原路径上的进度表（清时会一起删）。
    val history by Graph.history.history.collectAsStateWithLifecycle()
    val marks by Graph.progress.marks.collectAsStateWithLifecycle()

    var confirmClear by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<List<TrashEntry>?>(null) }
    // 单击视频直接播放、长按进入选择态 —— 与本地/历史/保险箱全站一致。
    // 选中后由底部那套四格操作栏（播放/详情/恢复/彻底删除）接管，不再另起一套菜单。
    val selection = remember { ListSelection() }
    var infoTarget by remember { mutableStateOf<TrashEntry?>(null) }
    // 操作结果一律走顶部通用提示卡（Notice），不再在列表上方挂一行局部小字。
    // 搜索：与本地页/历史记录同一套交互，返回键先收搜索框再退出选择态
    // 搜索：与本地页/历史记录同一套交互，返回键先收搜索框再退出选择态
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val selectedEntries = remember(entries, selection.ids) {
        entries.filter { selection.contains(it.id.toString()) }
    }
    // 回收站里只有视频：有进度才允许清（历史里的 trash:<id> 或原路径的进度表）。
    val hasProgress = remember(selectedEntries, history, marks) {
        selectedEntries.any { entry ->
            history.any { it.videoId == "trash:${entry.id}" && it.positionMs > 0L } ||
                marks.any { it.key == entry.originalPath && it.positionMs > 0L }
        }
    }

    BackHandler(enabled = selection.active && infoTarget == null) { selection.exit() }
    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    // 排列与排序：退出再进来要保住，所以初值取自持久化设置，确定时再写回 DataStore。
    val appSettings by Graph.settings.settings.collectAsStateWithLifecycle(
        initialValue = Graph.settings.currentOrNull() ?: com.yaoahos.mypureplayer.data.AppSettings(),
    )
    // 排序与面板状态一并存过配置变更：面板的预览会立刻改进正式设置（按一下排序就变了），
    // 快照若在旋转时丢掉，再点「取消」回滚到的就是被预览改过的值，回不到打开面板之前。
    var sortKey by rememberSaveable { mutableStateOf(runCatching { SortKey.valueOf(appSettings.trashSort) }.getOrDefault(SortKey.DATE)) }
    var ascending by rememberSaveable { mutableStateOf(appSettings.trashAscending) }
    var sortSheetOpen by rememberSaveable { mutableStateOf(false) }
    var sortDraft by rememberSaveable(stateSaver = MediaSortDraftSaver) { mutableStateOf<MediaSortDraft?>(null) }
    // 宫格 / 列表：与本地页、播放列表共用同一个「排列与排序」面板。
    var gridMode by rememberSaveable { mutableStateOf(appSettings.trashGrid) }
    LaunchedEffect(appSettings.trashGrid, appSettings.trashSort, appSettings.trashAscending) {
        gridMode = appSettings.trashGrid
        sortKey = runCatching { SortKey.valueOf(appSettings.trashSort) }.getOrDefault(SortKey.DATE)
        ascending = appSettings.trashAscending
    }
    // 列表滚动状态提升到页面作用域，只为一个目的：**切换排序后回到顶部**。
    // 之前宫格/列表各自在容器里隐式创建状态，排序一变内容整体重排、滚动位置不动，
    // 用户看到「中间某条被挪到顶上」，第一屏不是排序结果的开头（2026-12-15 用户报）。
    // 与本地页、网络页同一套语义：只在值真的变了才滚，首次组合不动。
    // 两种模式都是 LazyVerticalGrid（列表只是把格子缩到一行高），共用一个状态即可。
    // 回顶只在确定时做（2026-12-17），取消按打开面板前的快照恢复。
    var sortScrollSnapshotTrash by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    LaunchedEffect(Unit) {
        Graph.trash.load()
        // **不再做云同步对账，也不再提示**（2026-12-15 用户要求）。
        //
        // 原来这里会调用 reconcileCloudRestored 把「原位置已被补回」的条目自动删掉，
        // 并弹一条「已移除 N 条重复记录」——
        //  · 那是替用户销毁一份真实文件；
        //  · 而且用户在本页看不到任何异常（列表本来就是删过的东西），
        //    只有回到本地视频才看得到带感叹号的副本，「一看便知」。
        // 保留全部条目，重复由用户自己判断。
        Graph.local.scan(silent = true)
        // 自动清理放在「进入回收站页」而不是冷启动：冷启动时用户在别的页面，
        // 文件被悄悄删掉却不知道发生了什么；在这里清完能立刻给出提示，
        // 列表也已经刷新到清理后的样子。
        val settings = Graph.settings.settings.first()
        if (settings.trashAutoClean) {
            val result = Graph.trash.autoClean(settings.trashRetentionDays)
            if (result.removed > 0) {
                Notice.info(
                    "已自动清理 ${result.removed} 个超过 ${settings.trashRetentionDays} 天的视频，" +
                        "释放 ${Formats.formatSize(result.freedBytes)}",
                )
            }
        }
    }

    // 存储卡被拔掉时，卡上的条目仍留在列表里（否则会"凭空消失"，插回来才又出现），
    // 但文件此刻读不到。这里标记出来，避免点开才发现播不了。
    // 放在 IO 里算：条目多时逐条 stat 也不该占主线程。
    var missingIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    LaunchedEffect(entries) {
        missingIds = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            entries.filterNot { Graph.trash.fileOf(it).exists() }.mapTo(HashSet()) { it.id }
        }
    }
    fun unavailable(entry: TrashEntry): Boolean = entry.id in missingIds

    /**
     * 卡片副标题。
     *
     * 读不到文件时把「原来在哪」整段换成原因，而不是在末尾追加 ——
     * 卡片宽度只够显示两行，追加的提示必然被省略号切掉，用户反而看不到。
     */
    /**
     * 剩余保留天数角标。
     *
     * 两个条件同时成立才显示：自动清理开着（否则保留期不生效，写了就是空承诺），
     * 且文件当前读得到（存储卡没插时卡片已经在报「存储卡未插入」，再挂一个天数
     * 会让人以为这条快到期要删了 —— 实际它只是暂时读不到）。
     */
    fun retentionOf(entry: TrashEntry): Pair<String, Boolean>? =
        if (appSettings.trashAutoClean && !unavailable(entry)) {
            retentionBadge(entry, appSettings.trashRetentionDays)
        } else {
            null
        }

    fun entryItem(entry: TrashEntry): VideoItem {
        val file = Graph.trash.fileOf(entry)
        // 物理文件是随机名 + `.trash`，扩展名不再能说明封装格式：
        // - `fileName` 仍填原文件名，标题、MIME、缩略图的容器提示都靠它；
        // - 播放器靠内容嗅探识别封装（LocalStreamServer 的 MIME 同样取 fileName），
        //   所以这里不能把 uri 里的文件名当成类型依据。
        return VideoItem(
            id = "trash:${entry.id}",
            title = entry.fileName.substringBeforeLast('.', entry.fileName),
            fileName = entry.fileName,
            uri = "file://${file.absolutePath}",
            source = MediaSource.LOCAL,
            durationMs = entry.durationMs,
            sizeBytes = entry.sizeBytes,
            // 优先显示文件原本的修改时间；旧条目没记录时才退回删除时间。
            // 用删除时间会让「回收站里看一眼信息」得到的日期全是删除当天。
            dateModified = entry.originalModified.takeIf { it > 0L } ?: entry.deletedAt,
            folderName = entry.originalFolderName,
            folderKey = "trash",
            width = entry.width,
            height = entry.height,
            localPath = file.absolutePath,
        )
    }

    fun onEntryClick(entry: TrashEntry) {
        if (selection.active) {
            selection.toggle(entry.id.toString())
        } else if (unavailable(entry)) {
            Notice.warn("存储卡未插入，插回后可播放或恢复")
        } else {
            // 单击即播放（与本地/历史/保险箱一致）。先闪一下再跳播放器。
            // 回收站里的文件是完整搬到暂存区的，可直接播放，不必先恢复。
            flashClick { startPlayback(navController, entryItem(entry), ephemeral = true) }
        }
    }

    fun onEntryLongClick(entry: TrashEntry) {
        // 长按进入选择态，由底部四格操作栏（播放/详情/恢复/彻底删除）接管。
        // 已在多选态时长按只切换勾选，与全站其它列表一致。
        selection.enter(entry.id.toString())
    }

    /**
     * 页面上所有「写操作」协程统一从这里起。
     *
     * 数据层已经把异常收敛成 Result，但页面协程本身没有异常兜底 —— 只要漏出一个，
     * 用户看到的就是闪退而不是提示（「恢复完文件就闪退」就是这么发生的）。
     * 取消信号必须原样抛出：那是页面退出时的正常流程，不该被当成失败提示。
     */
    fun launchUi(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                // 失败走弹窗（阻断性结果），按项目约定归 [Alerts]。
                Alerts.error(
                    t.message?.takeIf { it.isNotBlank() } ?: "操作失败，请重试",
                    Alerts.Title.OPERATION,
                )
            }
        }
    }

    fun restoreEntries(targets: List<TrashEntry>) {
        if (targets.isEmpty()) return
        launchUi {
            // 全选几十项时恢复要挪文件、重扫媒体库，前后得几秒；超过 250ms 才出顶部进度卡，
            // 否则点完确认框页面毫无变化，看起来像没响应（与删除卡死是同一类观感问题）
            val progress = scope.launch {
                kotlinx.coroutines.delay(com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS)
                Notice.progress(
                    if (targets.size == 1) "正在恢复：${targets.first().fileName}"
                    else "正在恢复 ${targets.size} 项…",
                )
            }
            try {
                // 交给仓储层批量做：逐条调用的话，每条都要等媒体库回调、重扫本地库、
                // 重写历史 —— 全选几十项恢复会串行等十几秒
                // **恢复时的三种情形**（2026-12-15 用户提出的分情况处置）
                //
                // 恢复前先看这一条的原路径上现在有没有文件，据此分三种情况：
                //
                //  ① 系统相册尚未恢复（原路径是空的）
                //     最干净：直接把库里那份搬回去，摘掉标记即可。
                //     这正是 TrashRepo 的默认行为，不需要额外动作。
                //
                //  ② 系统相册已经恢复（原路径上已有同名同大的文件）
                //     此刻手机里确实有两份。用户点「恢复」的意思是「我要它回到原位置」，
                //     而原位置**已经有了**一份内容相同的 —— 那就没必要再放一份进去。
                //     处置：把回收站里这一条**彻底删除**（含落盘文件与索引），
                //     只保留原路径上那一份，并摘掉标记。结果是一份、位置正确、无提示。
                //
                //  ③ 同时恢复（原路径在判断的瞬间是空的，但刚搬进去的过程中相册也写回了一份）
                //     无法事先判定，只能事后收敛：恢复完成后再查一次原路径，
                //     若出现了**两份同名同大**的文件（本应用刚放的那份 + 相册写回的那份），
                //     删掉其中一份（保留本应用刚放的那份，因为它的 mtime 是按原值写回的）。
                //     这样无论相册在我们前后何时写回，结果都收敛成一份。
                //
                // 判据统一为「同名 + 大小相差不超过 4KB」：太小可能是截断，太大就不是同一份。
                // 大小对不上时一律不动 —— 那可能是用户自己后来放的同名文件，不能替他删。
                val alreadyRestored = targets.filter { entry ->
                    val live = java.io.File(entry.originalPath)
                    live.isFile && entry.sizeBytes > 0L &&
                        kotlin.math.abs(live.length() - entry.sizeBytes) <= 4_096L
                }
                // ② 情形：不再搬一份进去，直接彻底删掉库里这一条
                if (alreadyRestored.isNotEmpty()) {
                    Graph.trash.deletePermanently(alreadyRestored)
                    alreadyRestored.forEach { entry ->
                        CloudRestoreMarks.clear(context, entry.originalPath)
                    }
                }
                // ① 与 ③ 情形：正常恢复（③ 的事后收敛在下面统一做）
                val toRestore = targets - alreadyRestored.toSet()
                // **恢复前先暂停这些路径的待观察条目**（2026-12-15）。
                //
                // 否则恢复后紧接着的本地扫描会把**我们刚恢复出来的这份**
                // 误判成系统相册写回，重新打上标记 —— 用户看到的就是
                // 「恢复完成后又提示已被系统相册恢复」。成功后删除条目、
                // 失败则重新放开观察（见下）。
                val watchedPaths = targets.map { it.originalPath }.filter { it.isNotBlank() }
                CloudRestoreWatch.suspendWatch(context, watchedPaths)
                val result = if (toRestore.isEmpty()) {
                    com.yaoahos.mypureplayer.data.TrashRepo.RestoreManyResult(
                        0, emptyList(), emptyList(),
                    )
                } else {
                    Graph.trash.restoreMany(toRestore)
                }
                Graph.local.scan()
                // **只对「恢复失败」的路径重新允许观察**（2026-12-15）。
                //
                // 恢复成功的那些随后会由 completeWatch 直接删除待观察条目：
                // 文件是我们主动放回原路径的，之后的扫描不该再把它当成系统相册写回。
                // 失败的条目文件没动，原路径仍是空的，若系统相册真写回一份，
                // 那确实是新的一次恢复，必须继续监测。
                val failedNames = result.failures.mapTo(HashSet()) { it.first }
                val failedPaths = toRestore.filter { it.fileName in failedNames }
                    .map { it.originalPath }
                    .filter { it.isNotBlank() }
                if (failedPaths.isNotEmpty()) CloudRestoreWatch.resumeWatch(context, failedPaths)

                // ③ 情形的事后收敛：相册可能在我们搬完之后才写回。
                //
                // 判据：同一原路径下出现了**两份同名同大**的文件（本应用刚放的那份 +
                // 相册写回的那份）。此时保留**本应用刚放的那份**（它的 mtime 是按原值
                // 写回的真实日期），删掉另一份。
                //
                // 只删「同目录、同基名、同大小、且不是刚恢复的那一条路径」的文件；
                // 大小或基名有任何不同就不动（可能是用户自己的同名文件）。
                result.restoredIds.forEach { id ->
                    val entry = toRestore.firstOrNull { it.id == id } ?: return@forEach
                    val dir = java.io.File(entry.originalPath).parentFile ?: return@forEach
                    // 恢复流程在同名时会自动改名（`xxx (1).mp4`），所以**不能**假设
                    // 落点就是 originalPath：把同目录下所有「基名相同 + 后缀相同」
                    // 且大小对得上的文件都当作候选，只在候选**多于一份**时才收敛。
                    //
                    // 收敛规则：保留 mtime 与原文件最接近的那一份。
                    //  · 本应用恢复时会把 `originalModified` 写回（真实日期）；
                    //  · 相册写回的那份 mtime 是「系统写入的此刻」，通常差得远。
                    // 于是留下的一定是「日期看起来对」的那份，符合用户预期。
                    val base = entry.fileName.substringBeforeLast('.')
                    val ext = entry.fileName.substringAfterLast('.', "")
                    val candidates = runCatching {
                        dir.listFiles().orEmpty().filter { f ->
                            f.isFile &&
                                f.name.substringBeforeLast('.') == base &&
                                f.name.substringAfterLast('.', "") == ext &&
                                kotlin.math.abs(f.length() - entry.sizeBytes) <= 4_096L
                        }
                    }.getOrDefault(emptyList())
                    // 只有出现多份才需要删，单份不动
                    if (candidates.size <= 1) return@forEach
                    val keep = candidates.minByOrNull { f ->
                        // originalModified 为 0（老条目没记日期）时，退化为「留最早的那份」
                        if (entry.originalModified > 0L) {
                            kotlin.math.abs(f.lastModified() - entry.originalModified)
                        } else {
                            f.lastModified()
                        }
                    } ?: return@forEach
                    candidates.filter { it.absolutePath != keep.absolutePath }
                        .forEach { dup -> runCatching { dup.delete() } }
                    // 被删掉的副本对应的媒体库行也要摘，否则相册里会留一条指向
                    // 已不存在路径的僵尸记录
                    candidates.filter { it.absolutePath != keep.absolutePath }
                        .forEach { dup -> com.yaoahos.mypureplayer.data.FileOps.forgetInMediaStoreQuiet(context, dup.absolutePath) }
                }

                // **恢复成功的条目才摘标记**：标记语义是「原位置与库里各有一份」，
                // 恢复把库里那份搬回原位置后，重复不再成立。
                // 用仓储层返回的 `restoredIds`（早期版本误用 failures 里的文件名去比
                // entry.id，永远不相等，结果把所有条目都当成功 —— 失败的条目
                // 反而在恢复后继续挂「已恢复」提示）。
                val doneIds = result.restoredIds.toSet() + alreadyRestored.map { it.id }.toSet()
                val donePaths = targets.filter { it.id in doneIds }
                    .map { it.originalPath }.filter { it.isNotBlank() }
                donePaths.forEach { path ->
                    if (CloudRestoreMarks.isMarked(path)) {
                        CloudRestoreMarks.clear(context, path)
                    }
                }
                // 恢复完成：删除这些路径的待观察条目，不再保留 paused 到过期
                CloudRestoreWatch.completeWatch(context, donePaths)
                // 提示总量：② 情形（原位置已有）也算「处置完成」
                val handled = result.restored + alreadyRestored.size
                when {
                    result.failures.isEmpty() && handled == 1 ->
                        Notice.success("已恢复：${targets.first().fileName}")
                    result.failures.isEmpty() -> Notice.success("已恢复 $handled 项")
                    handled == 0 -> Notice.error("恢复失败：${result.failures.first().second}")
                    else -> Notice.warn("已恢复 $handled 项，" +
                        "${result.failures.size} 项失败：${result.failures.first().second}")
                }
            } finally {
                // 进度条还没出或还在转都要收干净，否则会一直挂在顶部不消失
                progress.cancel()
                Notice.clearProgress()
                // 出错也要退出选择态：列表已经变了，底部栏再挂着旧勾选只会让人误操作
                selection.exit()
            }
        }
    }

    val shown = remember(entries, sortKey, ascending, query) {
        val comparator: Comparator<TrashEntry> = when (sortKey) {
            SortKey.NAME -> compareBy(NaturalOrder) { it.fileName }
            SortKey.DATE -> compareBy { it.deletedAt }
            SortKey.DURATION -> compareBy { it.durationMs }
            SortKey.SIZE -> compareBy { it.sizeBytes }
        }
        val matched = if (query.isBlank()) entries else entries.filter {
            it.fileName.contains(query, ignoreCase = true) ||
                it.originalPath.contains(query, ignoreCase = true) ||
                it.originalFolderName.contains(query, ignoreCase = true)
        }
        matched.sortedWith(if (ascending) comparator else comparator.reversed())
    }
    val shownKeys = remember(shown) { shown.map { it.id.toString() } }
    val trashGridState = rememberRestoredGridState(shownKeys, shownKeys.isNotEmpty())

    Scaffold(
        // 透明容器：背景由根部的常驻玻璃层统一绘制，内部页面与底栏页共用同一张底
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 页面级不透明背景：转场时遮住下面那一页，避免残影
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            PageTopBar(
                title = if (selection.active) "已选择 ${selection.count} 项" else "回收站",
                // 只说明"这里是什么"，不再报数量、不再教怎么点：
                // 条目数在每张卡片上有，操作方式点一下就知道，标题下面塞两行提示只会变成噪音。
                subtitle = when {
                    selection.active -> null
                    query.isNotBlank() -> "找到 ${shown.size} 项"
                    // 回收站只处理本机文件：网络共享上的视频没有本地路径，删除走的是
                    // 服务端自己那一套，不会进这里。注释里曾把它误写成界面文案，
                    // 那样会把「回收站只收本地视频」这件事说反。
                    entries.isEmpty() -> "删除的本地视频会先放在这里"
                    // 占用一眼可见：回收站是"暂存"，用户需要知道它到底压着多少空间
                    else -> "${entries.size} 项 · 占用 ${
                        Formats.formatSize(entries.sumOf { it.sizeBytes })
                    }"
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
                        // 搜索时「全选」只作用于当前可见的结果
                        val allSelected = shown.isNotEmpty() && shown.all { selection.contains(it.id.toString()) }
                        GlassIconButton(onClick = {
                            // 取消全选只清勾选项，不退出选择态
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
                    } else if (entries.isNotEmpty()) {
                        // 回收站空时搜索/排序/清空都没有对象，右上角只留返回键。
                        GlassIconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                            Icon(Icons.Rounded.Search, contentDescription = "搜索")
                        }
                        // 排序：删掉的是一个文件夹时也要能按名字找回来
                        GlassIconButton(onClick = {
                            sortDraft = MediaSortDraft(gridMode, sortKey.name, ascending)
                            sortScrollSnapshotTrash = trashGridState.firstVisibleItemIndex to
                                trashGridState.firstVisibleItemScrollOffset
                            sortSheetOpen = true
                        }) {
                            Icon(Icons.Rounded.Tune, contentDescription = "排列与排序")
                        }
                        // 清空是破坏性操作：图标也用错误色，不再和普通动作长一样
                        GlassIconButton(onClick = { confirmClear = true }) {
                            Icon(
                                Icons.Rounded.DeleteSweep,
                                contentDescription = "清空回收站",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (selection.active) {
                val single = selectedEntries.size == 1
                val canAct = selectedEntries.isNotEmpty()
                // 回收站里只有视频，单选即可播放
                val playableVideo = selectedEntries.singleOrNull()
                SelectionActionBar(
                    actions = listOf(
                        SelectionAction(Icons.Rounded.PlayArrow, "播放", enabled = playableVideo != null) {
                            playableVideo?.let { startPlayback(navController, entryItem(it), ephemeral = true) }
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.Info, "详情", enabled = canAct && single) {
                            infoTarget = selectedEntries.first()
                        },
                        SelectionAction(Icons.Rounded.Restore, "恢复", enabled = canAct) {
                            restoreEntries(selectedEntries.toList())
                        },
                        // 彻底删除不可撤销，收进「更多」
                        SelectionAction(Icons.Rounded.DeleteForever, "彻底删除", enabled = canAct, danger = true) {
                            deleteTarget = selectedEntries.toList()
                        },
                        // 回收站里的视频也在播放时留下进度，但不在历史页里，只能在这里清
                        SelectionAction(
                            // 不能沿用「删除历史」的 History 图标：本页「恢复」是同类回转箭头，
                            // 两个图标挨着看不出区别。用扫帚表达"清掉记录、不动文件"。
                            Icons.Rounded.DeleteSweep,
                            "清除播放进度",
                            enabled = hasProgress,
                        ) {
                            val videos = selectedEntries
                            val keys = videos.map { "trash:${it.id}" }
                            // 正在播的回收站视频仍在队列里，不挡住轮询会立刻写回历史
                            com.yaoahos.mypureplayer.playback.Playback.suppressProgressRewrite(keys)
                            scope.launch {
                                Graph.history.removeAll(keys)
                                // 恢复时会按原路径把暂存进度写回历史，这里要一起清掉
                                videos.forEach { Graph.progress.drop(it.originalPath) }
                            }
                            Notice.success("已清除 ${videos.size} 个视频的播放进度")
                            selection.exit()
                        },
                    ),
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp),
                    forceMore = true,
                )
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (searchOpen) {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    onClose = { searchOpen = false; query = "" },
                    placeholder = "搜索回收站",
                )
            }

            if (shown.isEmpty()) {
                EmptyState(
                    icon = if (query.isNotBlank()) Icons.Rounded.Search else Icons.Rounded.DeleteOutline,
                    title = if (query.isNotBlank()) "没有匹配的内容" else "回收站是空的",
                )
                return@Column
            }

            // 列宽、卡片、缩略图全部沿用本地视频那套组件：
            // 回收站以前自己写了一套 150dp 的宫格，手机上只有 2 列、卡片明显比本地页大一号，
            // 同一批文件在两个页面之间跳来跳去尺寸不一致。现在两边的格子数与卡片尺寸必然相同。
            if (gridMode) {
                LazyVerticalGrid(
                    columns = adaptiveMediaGridCells(),
                    state = trashGridState,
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
                    items(shown, key = { it.id }) { entry ->
                        val badge = retentionOf(entry)
                        VideoGridCard(
                            item = entryItem(entry),
                            onClick = { onEntryClick(entry) },
                            onLongClick = { onEntryLongClick(entry) },
                            selected = selection.contains(entry.id.toString()),
                            selecting = selection.active,

                            badgeText = badge?.first,
                            badgeWarn = badge?.second ?: false,
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = listRowColumns(),
                    state = trashGridState,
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
                    items(shown, key = { it.id }) { entry ->
                        val badge = retentionOf(entry)
                        ListRowContainer {
                            VideoListRow(
                                item = entryItem(entry),
                                onClick = { onEntryClick(entry) },
                                onLongClick = { onEntryLongClick(entry) },
                                selected = selection.contains(entry.id.toString()),
                                selecting = selection.active,

                                badgeText = badge?.first,
                                badgeWarn = badge?.second ?: false,
                            )
                        }
                    }
                }
            }
        }
    }

    infoTarget?.let { entry ->
        TrashInfoDialog(entry = entry, onDismiss = { infoTarget = null })
    }

    // 排序面板取消后还原滚动位置：必须等回滚的排序重组提交后再滚。
    // 原来在 onDismiss 里直接 scrollToItem(index, offset)，那时列表还是预览的
    // 新排序、回滚尚未生效，index 指向的是错的 item —— 就是"经常还原不准"的根因。
    var sortRestoreToken by remember { mutableStateOf(0) }
    LaunchedEffect(sortRestoreToken) {
        if (sortRestoreToken == 0) return@LaunchedEffect
        val (index, offset) = sortScrollSnapshotTrash ?: return@LaunchedEffect
        trashGridState.scrollToItem(index, offset)
        sortScrollSnapshotTrash = null
    }

    if (sortSheetOpen) {
        SortLayoutSheet(
            onDismiss = {
                // 取消回滚到打开面板时的快照；确定时 onApply 已先清空 sortDraft
                sortDraft?.let { draft ->
                    gridMode = draft.grid
                    sortKey = runCatching { SortKey.valueOf(draft.key) }.getOrDefault(SortKey.DATE)
                    ascending = draft.ascending
                }
                // 只请求还原，真正滚动交给上面的 LaunchedEffect，待回滚重组后执行。
                if (sortScrollSnapshotTrash != null) sortRestoreToken++
                sortDraft = null
                sortSheetOpen = false
            },
            title = "排列与排序",
            initialGrid = gridMode,
            initialSort = sortKey,
            initialAscending = ascending,
            entries = listOf(SortKey.NAME, SortKey.DATE, SortKey.DURATION, SortKey.SIZE),
            onPreview = { grid, key, asc ->
                // 实时预览：选完不必等「确定」才看到效果，且立刻跳到新顺序的页首
                gridMode = grid
                sortKey = key
                ascending = asc
                // 全站统一：预览即跳页首；取消时按 sortScrollSnapshotTrash 还原位置。
                scope.launch { trashGridState.scrollToItem(0) }
            },
            onApply = { grid, key, asc ->
                gridMode = grid
                sortKey = key
                ascending = asc
                sortDraft = null
                sortScrollSnapshotTrash = null
                sortSheetOpen = false
                scope.launch {
                    trashGridState.scrollToItem(0)
                    Graph.settings.setTrashLayout(grid, key.name, asc)
                }
            },
        )
    }

    deleteTarget?.let { targets ->
        ConfirmDialog(
            title = "彻底删除",
            message = if (targets.size == 1) {
                "是否永久删除「${targets.first().fileName}」？无法恢复。"
            } else {
                "是否永久删除已选中的 ${targets.size} 项？无法恢复。"
            },
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                deleteTarget = null
                launchUi {
                    // 真删文件（清空时还要扫多个卷的残留），超过 250ms 才出顶部进度卡
                    val progress = scope.launch {
                        kotlinx.coroutines.delay(com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS)
                        Notice.progress("正在彻底删除…")
                    }
                    try {
                        Graph.trash.deletePermanently(targets)
                    } finally {
                        progress.cancel()
                        Notice.clearProgress()
                    }
                    Notice.success(
                        if (targets.size == 1) "已彻底删除" else "已彻底删除 ${targets.size} 项",
                    )
                    selection.exit()
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }

    if (confirmClear) {
        ConfirmDialog(
            title = "清空回收站",
            message = "是否永久删除回收站中的 ${entries.size} 项内容？无法恢复。",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                confirmClear = false
                launchUi {
                    val progress = scope.launch {
                        kotlinx.coroutines.delay(com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS)
                        Notice.progress("正在清空回收站…")
                    }
                    val left = try {
                        Graph.trash.clear()
                    } finally {
                        progress.cancel()
                        Notice.clearProgress()
                    }
                    // 有删不掉的要如实说：说「已清空」而这些条目下次启动又冒出来，
                    // 会让用户以为清空功能坏了
                    if (left == 0) Notice.success("回收站已清空")
                    else Notice.warn("已清空，$left 项因文件被占用没能删除")
                }
            },
            onDismiss = { confirmClear = false },
        )
    }
}

/**
 * 回收站卡片上的「原来在哪」：只取父目录名，完整路径放进详情。
 * 卡片宽度只有八十多 dp，塞完整路径必然被省略号切成没有信息量的半截。
 */
private fun trashLocation(entry: TrashEntry): String {
    val parent = entry.originalPath.substringBeforeLast('/')
    val name = parent.substringAfterLast('/').ifBlank { parent }
    return name.ifBlank { "未知位置" }
}

/** 一天的毫秒数，保留期按自然日算 */
private const val DAY_MS = 24L * 3600_000L

/**
 * 缩略图左上角的保留期角标：还能在回收站里放几天。
 *
 * 只写「30天」「已超期」，不写「剩余」—— 卡片空间小，两个字换不来额外信息。
 * 数字与「天」之间不留空格：角标是紧贴缩略图的一行小字，空格会让它显得松、还容易被折行。
 *
 * 显示的是**保留期**：自动清理开启后，超过保留天数的条目会在下次启动时被清掉。
 *
 * 剩余按自然日向上取整：删除后 23 小时显示「1天」，不会一删就变成 0 天。
 */
private fun retentionBadge(entry: TrashEntry, retentionDays: Int): Pair<String, Boolean>? {
    if (retentionDays <= 0) return null
    val left = entry.deletedAt + retentionDays * DAY_MS - System.currentTimeMillis()
    if (left <= 0L) return "已超期" to true
    val days = ((left + DAY_MS - 1) / DAY_MS).toInt()
    return "${days}天" to (days <= 3)
}

/**
 * 回收站条目详情。
 *
 * 这里必须显示**原位置**而不是回收站里的存放路径：用户来这里就是想确认
 * "这东西原来在哪"，给他一条 `Android/data/.../trash/1723_xxx.mp4` 毫无用处。
 */
@Composable
private fun TrashInfoDialog(entry: TrashEntry, onDismiss: () -> Unit) {
    val deletedAt = Formats.formatDateTime(entry.deletedAt)
    AlertDialog(
        shape = RoundedCornerShape(26.dp),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text("视频详情") },
        text = {
            // 字段名与顺序对齐本地视频的「视频详情」（MediaDialogs）：位置 → 大小 → 时长
            // → 分辨率 → 时间。两处弹窗长得一样、顺序却不同，用户会以为看的是两个不同的东西。
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InfoRow("名称", entry.fileName)
                InfoRow("原位置", entry.originalPath.substringBeforeLast('/', ""), copyable = true)
                InfoRow("大小", Formats.formatSize(entry.sizeBytes))
                InfoRow(
                    "时长",
                    if (entry.durationMs > 0L) Formats.formatDuration(entry.durationMs) else "未知",
                )
                InfoRow(
                    "分辨率",
                    if (entry.width > 0 && entry.height > 0) "${entry.width} × ${entry.height}"
                    else "未知",
                )
                // 标签与取值对齐：这里拿的是删除前记下的 mtime，就该叫「修改时间」。
                // 原先写成「创建时间」但值仍是 mtime —— 用户一眼看出不对。
                // 旧条目没记（0）就显示未知，不拿删除时间顶替。
                InfoRow(
                    "修改时间",
                    if (entry.originalModified > 0L) Formats.formatDateTime(entry.originalModified) else "未知",
                )
                InfoRow("删除时间", deletedAt)
            }
        },
        confirmButton = { GlassDialogButton(onClick = onDismiss) { Text("关闭") } },
    )
}
