package com.yaoahos.mypureplayer.ui.more

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.NaturalOrder
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.DurationBadge
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.GlassButton
import com.yaoahos.mypureplayer.ui.components.GlassEdge
import com.yaoahos.mypureplayer.ui.components.MediaSectionLabel
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.VideoThumb
import com.yaoahos.mypureplayer.ui.components.appGlassBar
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.selectionCounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 选择页的一行文件夹：路径 + 名称 + 直属可见视频 */
data class ScanFolderEntry(
    val path: String,
    val name: String,
    val videos: List<VideoItem>,
)

/**
 * 指定扫描范围的选择态，跨层级目的地共享同一份勾选与候选视频。
 *
 * 新的选择页只展示「按当前两个隐藏开关能扫到视频的文件夹」（与添加本地视频的筛选一致），
 * 不再逐层浏览空文件夹；文件夹仍按路径前缀递归覆盖其下所有层级的视频，因此用路径前缀
 * 计算对钩 / 横杠并支持在祖先已选时取消其中单条视频（会把祖先展开成其余视频仍选中）。
 */
class ScanSelectionState {
    var ready: Boolean = false
    var folders by mutableStateOf(emptySet<String>())
    var videos by mutableStateOf(emptySet<String>())

    /** 候选视频：按当前 .nomedia / . 开头开关扫出的全部可见视频（不受指定范围影响） */
    var candidates by mutableStateOf<List<VideoItem>>(emptyList())
    var catalogKey: String = ""
    var catalogLoaded: Boolean = false
    var loading by mutableStateOf(false)

    fun resetFrom(folders: Set<String>, videos: Set<String>) {
        this.folders = folders.map { it.trimEnd('/') }.filter(String::isNotBlank).toSet()
        this.videos = videos.map { it.trimEnd('/') }.filter(String::isNotBlank).toSet()
    }

    fun clear() {
        folders = emptySet()
        videos = emptySet()
    }

    fun setCandidates(items: List<VideoItem>, key: String) {
        val changed = catalogKey != key || !catalogLoaded
        catalogKey = key
        catalogLoaded = true
        candidates = items
        if (changed || folders.isNotEmpty() || videos.isNotEmpty()) compact()
    }

    private fun norm(path: String): String = path.trimEnd('/')

    private fun under(path: String, root: String): Boolean {
        val p = norm(path)
        val r = norm(root)
        return p == r || p.startsWith("$r/")
    }

    private fun candidatePaths(): List<String> =
        candidates.mapNotNull { it.localPath?.takeIf(String::isNotBlank) }.distinct()

    fun videoSelected(path: String): Boolean {
        val p = norm(path)
        return folders.any { under(p, it) } || p in videos
    }

    private fun videoSelectedWith(f: Set<String>, v: Set<String>, path: String): Boolean {
        val p = norm(path)
        return f.any { under(p, it) } || p in v
    }

    /** 该文件夹下所有可见视频都已选中 → 对钩 */
    fun folderAllSelected(path: String): Boolean {
        val p = norm(path)
        val underVids = candidatePaths().filter { under(it, p) }
        return underVids.isNotEmpty() && underVids.all { videoSelected(it) }
    }

    /** 该文件夹下只有一部分视频已选 → 横杠 */
    fun folderPartial(path: String): Boolean {
        val p = norm(path)
        if (folderAllSelected(p)) return false
        return candidatePaths().any { under(it, p) && videoSelected(it) }
    }

    fun setFolder(path: String, on: Boolean) {
        val p = norm(path)
        if (p.isBlank()) return
        if (on) {
            folders = folders.filterNot { under(it, p) }.toSet() + p
            videos = videos.filterNot { under(it, p) }.toSet()
        } else {
            val anc = folders.firstOrNull { under(p, it) }
            if (anc != null && norm(anc) != p) {
                // 取消处于已选祖先下的某一支：把祖先展开为其余可见视频的单独选择，
                // 保留其它子文件夹 / 视频的选中态，只清掉本支。
                folders = folders - anc
                val others = candidatePaths().filter { under(it, anc) && !under(it, p) }
                videos = (videos + others).toSet()
            }
            folders = folders.filterNot { under(it, p) }.toSet()
            videos = videos.filterNot { under(it, p) }.toSet()
        }
        compact()
    }

    fun setVideo(path: String, on: Boolean) {
        val p = norm(path)
        if (on) {
            if (!videoSelected(p)) videos = videos + p
        } else {
            val anc = folders.firstOrNull { under(p, it) }
            if (anc != null && norm(anc) != p) {
                // 与 setFolder 同理：祖先整夹选中时取消其中一条视频，保留其余视频仍选中
                folders = folders - anc
                val others = candidatePaths().filter { under(it, anc) && norm(it) != p }
                videos = (videos + others).toSet()
            }
            videos = videos - p
        }
        compact()
    }

    /**
     * 规范化：若某个候选文件夹下的所有可见视频都已选中（无论是逐条还是整夹），
     * 折叠为「整夹选中」一个节点，减少零散视频路径；只处理含有直属可见视频的文件夹。
     */
    private fun compact() {
        val vids = candidatePaths()
        // 扫描失败 / 没权限时 candidates 可能为空：此时不能清空已保存选择
        if (vids.isEmpty()) return
        val parents = vids.map { it.substringBeforeLast('/') }.toSet()
        var f = folders
            .filter { folder -> vids.any { under(it, folder) } }
            .filterNot { x -> folders.any { o -> o != x && under(x, o) } }
            .toSet()
        var v = videos
            .filter { it in vids && f.none { folder -> under(it, folder) } }
            .toSet()
        for (p in parents.sortedByDescending { it.length }) {
            if (f.any { under(p, it) }) continue
            val underVids = vids.filter { under(it, p) }
            if (underVids.isNotEmpty() && underVids.all { videoSelectedWith(f, v, it) }) {
                f = f.filterNot { under(it, p) }.toSet() + p
                v = v.filterNot { under(it, p) }.toSet()
            }
        }
        folders = f
        videos = v
    }

    fun selectedCount(): Int {
        val topFolders = folders.filterNot { f ->
            folders.any { other -> other != f && under(f, other) }
        }
        return topFolders.size + videos.count { vv -> folders.none { under(vv, it) } }
    }

    fun persistableFolders(): Set<String> = folders.filterNot { f ->
        folders.any { other -> other != f && under(f, other) }
    }.toSet()

    fun persistableVideos(): Set<String> =
        videos.filter { vv -> folders.none { under(vv, it) } }.toSet()

    /** 当前候选视频按直属文件夹分组（仅含有视频的文件夹），名称升序 */
    fun folderEntries(): List<ScanFolderEntry> =
        candidates
            .filter { !it.localPath.isNullOrBlank() }
            .groupBy { it.localPath!!.substringBeforeLast('/') }
            .map { (dir, list) ->
                ScanFolderEntry(
                    path = dir,
                    name = dir.substringAfterLast('/').ifBlank { dir },
                    videos = list.sortedWith(compareBy(NaturalOrder) { it.title }),
                )
            }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}

val LocalScanSelection = staticCompositionLocalOf<ScanSelectionState> {
    error("ScanSelectionState 未注入")
}

/**
 * 「指定扫描范围」的选择页。
 *
 * 根层级只列出「当前条件下能扫到视频的文件夹」（与添加本地视频的筛选一致），
 * 顶部显示当前页可选文件夹 + 可选视频数量；点进文件夹后只列该文件夹的可见视频，
 * 允许单独勾选。整页与「添加视频」共用同一套行卡、搜索、全选、清除与底栏。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanFoldersScreen(navController: NavHostController, path: String) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val selection = LocalScanSelection.current
    val settings by Graph.settings.settings.collectAsStateWithLifecycle(
        initialValue = Graph.settings.currentOrNull() ?: AppSettings(),
    )
    val nowKey = "${settings.showDotHiddenVideos}|${settings.showNomediaVideos}"
    // 仅从设置页新进入时载入一次；从文件夹返回根目录不重置未保存的勾选
    if (path.isEmpty()) {
        LaunchedEffect(Unit) {
            if (selection.ready) return@LaunchedEffect
            val s = Graph.settings.currentOrNull() ?: return@LaunchedEffect
            selection.resetFrom(s.scanFolderPaths, s.scanVideoPaths)
            selection.ready = true
        }
    }
    // 候选视频跟随当前两个隐藏开关；开关变化时重扫一次
    LaunchedEffect(nowKey) {
        if (selection.catalogKey == nowKey && selection.catalogLoaded) return@LaunchedEffect
        selection.loading = true
        val list = Graph.local.scanCandidates()
        selection.setCandidates(list, nowKey)
        selection.loading = false
    }

    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val inFolder = path.isNotBlank()
    val entries = remember(selection.candidates, selection.catalogKey) { selection.folderEntries() }
    val shownFolders = remember(entries, query) {
        val q = query.trim()
        if (q.isBlank()) entries else entries.filter { it.name.contains(q, ignoreCase = true) }
    }
    val directVideos = remember(entries, path) {
        if (!inFolder) emptyList()
        else entries.firstOrNull { it.path == path }?.videos
            ?: selection.candidates
                .filter { it.localPath?.substringBeforeLast('/') == path }
                .sortedWith(compareBy(NaturalOrder) { it.title })
    }
    val shownVideos = remember(directVideos, query) {
        val q = query.trim()
        if (q.isBlank()) directVideos else directVideos.filter { it.title.contains(q, ignoreCase = true) }
    }
    val folderTitle = remember(path) {
        path.substringAfterLast('/').ifBlank { "选择扫描内容" }
    }
    val allShownSelected = if (inFolder) {
        shownVideos.isNotEmpty() && shownVideos.all { selection.videoSelected(it.localPath.orEmpty()) }
    } else {
        shownFolders.isNotEmpty() && shownFolders.all { selection.folderAllSelected(it.path) }
    }
    val hasSelection = selection.selectedCount() > 0
    // 顶部只统计当前页面上实际列出的可选项目：根页只有文件夹、文件夹页只有视频；
    // 数量为 0 的类别由 selectionCounts 自动省略，不出现「0 个文件夹」之类。
    val subtitle = if (inFolder) {
        selectionCounts(0, shownVideos.size)
    } else {
        selectionCounts(shownFolders.size, 0)
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            PageTopBar(
                title = if (inFolder) folderTitle else "选择扫描内容",
                subtitle = subtitle,
                onBack = { navController.popBackStack() },
                actions = {
                    GlassIconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                        Icon(
                            Icons.Rounded.Search,
                            contentDescription = if (searchOpen) "关闭搜索" else "搜索",
                            tint = if (searchOpen) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    GlassIconButton(
                        onClick = {
                            if (inFolder) {
                                if (allShownSelected) {
                                    shownVideos.forEach { selection.setVideo(it.localPath.orEmpty(), false) }
                                } else {
                                    shownVideos.forEach { selection.setVideo(it.localPath.orEmpty(), true) }
                                }
                            } else {
                                if (allShownSelected) {
                                    shownFolders.forEach { selection.setFolder(it.path, false) }
                                } else {
                                    shownFolders.forEach { selection.setFolder(it.path, true) }
                                }
                            }
                        },
                    ) {
                        Icon(
                            if (allShownSelected) Icons.Filled.CheckBox else Icons.Outlined.SelectAll,
                            contentDescription = if (allShownSelected) "取消全选" else "全选",
                            tint = if (allShownSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                },
            )
        },
        bottomBar = {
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
                        "已选 ${selection.selectedCount()} 项",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    GlassButton(
                        text = "完成",
                        onClick = {
                            scope.launchUi {
                                Graph.settings.setScanFolderPaths(selection.persistableFolders())
                                Graph.settings.setScanVideoPaths(selection.persistableVideos())
                                Graph.local.scan(silent = true)
                                val popped = navController.popBackStack(Routes.SETTINGS, inclusive = false)
                                if (popped == false) navController.popBackStack()
                            }
                        },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                selection.loading && selection.candidates.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
                    }
                }
                inFolder && shownVideos.isEmpty() -> {
                    EmptyState(icon = Icons.Rounded.Movie, title = if (query.isBlank()) "这里没有视频" else "没有匹配的视频")
                }
                !inFolder && shownFolders.isEmpty() -> {
                    EmptyState(
                        icon = Icons.Rounded.Folder,
                        title = if (query.isBlank()) "这里没有可选文件夹" else "没有匹配的文件夹",
                    )
                }
                else -> LazyVerticalGrid(
                    columns = listRowColumns(),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = PageMetrics.HPad,
                        end = PageMetrics.HPad,
                        top = PageMetrics.ContentTopGap,
                        bottom = PageMetrics.ContentBottomGap,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (searchOpen) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            SearchField(
                                query = query,
                                onQueryChange = { query = it },
                                onClose = { searchOpen = false; query = "" },
                                placeholder = if (inFolder) "搜索当前文件夹的视频" else "搜索文件夹",
                            )
                        }
                    }
                    if (inFolder) {
                        item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("视频") }
                        items(shownVideos, key = { it.id }) { item ->
                            val filePath = item.localPath.orEmpty()
                            val checked = selection.videoSelected(filePath)
                            val interaction = remember(item.id) { androidx.compose.foundation.interaction.MutableInteractionSource() }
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
                                        onValueChange = { on -> selection.setVideo(filePath, on) },
                                    )
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(width = 104.dp, height = 60.dp)) {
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
                                    Modifier.weight(1f).padding(horizontal = 12.dp),
                                ) {
                                    Text(
                                        item.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.size(2.dp))
                                    Text(
                                        Formats.formatSize(item.sizeBytes),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Checkbox(checked = checked, onCheckedChange = null)
                            }
                        }
                    } else {
                        item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("文件夹") }
                        items(shownFolders, key = { it.path }) { entry ->
                            val childPath = entry.path
                            val checked = selection.folderAllSelected(childPath)
                            val partial = selection.folderPartial(childPath)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .mediaCardOutline(pressed = false)
                                    // 亮片覆盖整个选项行（含右侧复选框）
                                    .glassPressable(onClick = {
                                        navController.navigateOnce(Routes.scanFolders(childPath))
                                    })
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
                                        entry.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TriStateCheckbox(
                                    state = when {
                                        checked -> ToggleableState.On
                                        partial -> ToggleableState.Indeterminate
                                        else -> ToggleableState.Off
                                    },
                                    // 祖先整夹选中时内层仍可编辑；部分选中点一下变为全选
                                    enabled = true,
                                    onClick = { selection.setFolder(childPath, !checked) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
