package com.yaoahos.mypureplayer.ui.local

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.WrapLineBreak
import com.yaoahos.mypureplayer.ui.components.wrapText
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
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.GlassEdge
import com.yaoahos.mypureplayer.ui.components.appGlassBar
import com.yaoahos.mypureplayer.ui.components.DurationBadge
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.MediaSectionLabel
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.PlaylistTargetSheet
import com.yaoahos.mypureplayer.ui.components.selectionCounts
import com.yaoahos.mypureplayer.ui.components.VideoThumb

/**
 * 本地文件夹批量选择：把某个文件夹里的全部或部分视频加入播放列表。
 *
 * 从播放列表详情进入时目标已由路由参数指定，点「加入列表」直接写入该列表；
 * 从本地主页的通用入口进入（目标为空）才弹选择器让用户挑目标。
 * videosInFolder 只按 bucketId 取该文件夹**直属**视频，子文件夹的视频 bucketId 不同，
 * 天然不会被包含——这正是「不递归嵌套文件夹」的要求。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalPickerScreen(navController: NavHostController, folderKey: String, targetPlaylist: String = "") {
    val scope = rememberCoroutineScope()
    val videos = remember(folderKey) { Graph.local.videosInFolder(folderKey) }
    val selected = remember { mutableStateListOf<String>() }
    val folderName = videos.firstOrNull()?.folderName?.takeIf { it.isNotBlank() } ?: "文件夹"
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(videos, query) {
        val q = query.trim()
        if (q.isBlank()) videos else videos.filter { it.title.contains(q, ignoreCase = true) }
    }
    val allShownSelected = shown.isNotEmpty() && shown.all { it.id in selected }
    // 点「加入列表」后待定加入的视频；非空时弹出目标列表选择器
    var pendingAdd by remember { mutableStateOf<List<com.yaoahos.mypureplayer.data.VideoItem>?>(null) }

    // 搜索时返回键先收搜索；未搜索则直接退页（2026-12-12 用户定调）
    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    Scaffold(
        // 透明容器：背景由根部的常驻玻璃层统一绘制，内部页面与底栏页共用同一张底
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 页面级不透明背景：转场时遮住下面那一页，避免残影
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        // 与 MainScaffold 统一 inset 基准：顶部由 PageTopBar 自己处理状态栏，
        // 底部由本页底栏处理，不再让 Scaffold 额外扣一次手势条。
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            PageTopBar(
                title = folderName,
                subtitle = selectionCounts(0, shown.size),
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
                            if (allShownSelected) {
                                selected.removeAll(shown.map { it.id }.toSet())
                            } else {
                                selected.addAll(shown.map { it.id })
                            }
                        },
                    ) {
                        Icon(
                            // 全选/取消全选用不同图形（2026-12-12 用户要求）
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
            // 底部操作条走玻璃栏：与顶栏、底栏同一套材质，不再是浮在页面上的一块实心色板
            androidx.compose.foundation.layout.Box(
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
                        text = "已选 ${selected.size} 个",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    com.yaoahos.mypureplayer.ui.components.GlassButton(
                        text = "加入列表",
                        onClick = {
                            val items = videos.filter { it.id in selected }
                            if (items.isEmpty()) return@GlassButton
                            if (targetPlaylist.isNotBlank()) {
                                // 从播放列表详情进入：目标已定，直接加入，不弹目标选择。
                                // 收起选择态再逐级退回，列表页就在上一层。
                                scope.launch {
                                    val name = Graph.playlists.playlists.value
                                        .firstOrNull { it.id == targetPlaylist }?.name.orEmpty()
                                    com.yaoahos.mypureplayer.ui.components.Notice.playlistAdd(
                                        name,
                                        Graph.playlists.addVideos(targetPlaylist, items),
                                    )
                                    // 多了「文件夹选择」这一层，加入成功要直接回列表详情，
                                    // 不能停在文件夹页；非播放列表入口没有该目的地时再逐级退。
                                    if (!navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                                        navController.popBackStack()
                                    }
                                }
                            } else {
                                pendingAdd = items
                            }
                        },
                        enabled = selected.isNotEmpty(),
                    )
                }
            }
        },
    ) { padding ->
        if (videos.isEmpty()) {
            // 文件夹里的视频可能在导航后被删除或移入保险箱，不能让页面变成纯空白
            EmptyState(
                icon = Icons.Rounded.Movie,
                title = "这里没有视频",
            )
            return@Scaffold
        }
        // 宽屏分 2~3 列（与其它列表页一致）；手机竖屏仍为单列。
        LazyVerticalGrid(
            columns = listRowColumns(),
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(
                start = PageMetrics.HPad,
                end = PageMetrics.HPad,
                top = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentTopGap,
                bottom = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentBottomGap,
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
                        placeholder = "搜索当前文件夹的视频",
                    )
                }
            }
            if (shown.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    EmptyState(icon = Icons.Rounded.Movie, title = "没有匹配的视频")
                }
            }
            items(shown, key = { it.id }) { item ->
                val checked = item.id in selected
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectPressedWithTap()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        // 与其它列表页同一套行卡：玻璃底 + 20dp 圆角 + 104×60 缩略图。
                        // 勾选态走 selected（左侧竖条 + 薄纱），不再借用 pressed 冒充选中 ——
                        // 那样一进页面就有一半卡片是"按下"色，真正的按下反而看不出变化。
                        .mediaCardOutline(pressed = pressed, selected = checked)
                        // 整行 toggleable：TalkBack 能读出选中状态，触屏点哪都生效。
                        // indication = null：按压反馈已由 mediaCardOutline 统一绘制，
                        // 默认波纹会在这张圆角卡上铺一块直角矩形。
                        .toggleable(
                            interactionSource = interaction,
                            indication = null,
                            value = checked,
                            role = Role.Checkbox,
                            onValueChange = { next ->
                                if (next) selected.add(item.id) else selected.remove(item.id)
                            },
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
                        Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp),
                    ) {
                        Text(
                            // 统一换行规则（见 TextWrap.kt）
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
        }
    }

    // 目标播放列表由用户自己选，加入后回到上一级
    pendingAdd?.let { items ->
        PlaylistTargetSheet(
            onDismiss = { pendingAdd = null },
            onPick = { targetId, name ->
                pendingAdd = null
                if (targetId.isEmpty()) {
                    Playback.addToQueue(items)
                    com.yaoahos.mypureplayer.ui.components.Notice.queueAdd(items.size)
                    if (!navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                        navController.popBackStack()
                    }
                } else {
                    scope.launch {
                        com.yaoahos.mypureplayer.ui.components.Notice.playlistAdd(
                            name,
                            Graph.playlists.addVideos(targetId, items),
                        )
                        if (!navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                            navController.popBackStack()
                        }
                    }
                }
            },
        )
    }
}

/**
 * 添加视频到播放列表时的本机文件夹选择页。
 *
 * 与网络共享的加入模式同一形态：整页「文件夹」分组 + 玻璃卡片 + 右侧复选框 +
 * 底部「已选 N 项 / 加入列表」。点名称进该文件夹挑单个视频，勾选则是整夹加入
 * （保住「直接添加整个文件夹」的能力）。目标已由路由指定时加入后直接回列表。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalFolderPickerScreen(navController: NavHostController, targetPlaylist: String = "") {
    val scope = rememberCoroutineScope()
    val groups = remember { Graph.local.folders() }
    val selected = remember { mutableStateListOf<String>() }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val shownGroups = remember(groups, query) {
        val q = query.trim()
        if (q.isBlank()) groups else groups.filter { it.name.contains(q, ignoreCase = true) }
    }
    val allShownSelected = shownGroups.isNotEmpty() && shownGroups.all { it.key in selected }
    var pendingAdd by remember { mutableStateOf<List<com.yaoahos.mypureplayer.data.VideoItem>?>(null) }

    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    fun commit(items: List<com.yaoahos.mypureplayer.data.VideoItem>) {
        if (items.isEmpty()) {
            com.yaoahos.mypureplayer.ui.components.Notice.error("所选文件夹里没有视频")
            return
        }
        if (targetPlaylist.isBlank()) {
            pendingAdd = items
        } else {
            scope.launch {
                val name = Graph.playlists.playlists.value
                    .firstOrNull { it.id == targetPlaylist }?.name.orEmpty()
                com.yaoahos.mypureplayer.ui.components.Notice.playlistAdd(
                    name,
                    Graph.playlists.addVideos(targetPlaylist, items),
                )
                if (!navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                    navController.popBackStack()
                }
            }
        }
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        // 与 MainScaffold 统一 inset 基准：顶部由 PageTopBar 自己处理状态栏，
        // 底部由本页底栏处理，不再让 Scaffold 额外扣一次手势条。
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            PageTopBar(
                title = "选择文件夹",
                subtitle = selectionCounts(shownGroups.size, 0),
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
                            if (allShownSelected) {
                                selected.removeAll(shownGroups.map { it.key }.toSet())
                            } else {
                                selected.addAll(shownGroups.map { it.key })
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
                        "已选 ${selected.size} 项",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    com.yaoahos.mypureplayer.ui.components.GlassButton(
                        text = "加入列表",
                        enabled = selected.isNotEmpty(),
                        onClick = {
                            val items = groups.filter { it.key in selected }
                                .flatMap { it.videos }
                                .distinctBy { it.id }
                            commit(items)
                        },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (groups.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyState(icon = Icons.Rounded.Folder, title = "这里没有文件夹")
                }
            } else {
                LazyVerticalGrid(
                    columns = listRowColumns(),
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
                    if (searchOpen) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            SearchField(
                                query = query,
                                onQueryChange = { query = it },
                                onClose = { searchOpen = false; query = "" },
                                placeholder = "搜索文件夹",
                            )
                        }
                    }
                    if (shownGroups.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            EmptyState(icon = Icons.Rounded.Folder, title = "没有匹配的文件夹")
                        }
                    } else {
                        item(span = { GridItemSpan(maxLineSpan) }) { MediaSectionLabel("文件夹") }
                    }
                    items(shownGroups, key = { it.key }) { group ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .mediaCardOutline(pressed = false)
                                // 亮片铺满整个选项行（含右侧复选框），不只落在名称上
                                .glassPressable(
                                    role = Role.Button,
                                    onClickLabel = "打开文件夹",
                                ) {
                                    navController.navigateOnce(
                                        Routes.picker(group.key, targetPlaylist = targetPlaylist)
                                    )
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    // 图标向右让出 6dp，避免贴着亮片左侧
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
                                    group.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.size(8.dp))
                            Checkbox(
                                checked = group.key in selected,
                                onCheckedChange = { checked ->
                                    if (checked) selected.add(group.key) else selected.remove(group.key)
                                },
                            )
                        }
                    }
                }
            }

        }
    }

    pendingAdd?.let { items ->
        PlaylistTargetSheet(
            onDismiss = { pendingAdd = null },
            onPick = { targetId, name ->
                pendingAdd = null
                if (targetId.isEmpty()) {
                    Playback.addToQueue(items)
                    com.yaoahos.mypureplayer.ui.components.Notice.queueAdd(items.size)
                    if (!navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                        navController.popBackStack()
                    }
                } else {
                    scope.launch {
                        com.yaoahos.mypureplayer.ui.components.Notice.playlistAdd(
                            name,
                            Graph.playlists.addVideos(targetId, items),
                        )
                        if (!navController.popBackStack(Routes.PLAYLIST_DETAIL, inclusive = false)) {
                            navController.popBackStack()
                        }
                    }
                }
            },
        )
    }
}
