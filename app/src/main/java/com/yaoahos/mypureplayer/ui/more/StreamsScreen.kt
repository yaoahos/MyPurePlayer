package com.yaoahos.mypureplayer.ui.more

import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.ui.components.GlassTextField
import com.yaoahos.mypureplayer.ui.components.GlassButtonTone
import androidx.activity.compose.BackHandler

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileCopy
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.StreamItem
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.FabInsets
import com.yaoahos.mypureplayer.ui.components.GlassFab
import com.yaoahos.mypureplayer.ui.components.InfoRow
import com.yaoahos.mypureplayer.ui.components.ListSelection
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.NoticeHost
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.SelectionBadge
import com.yaoahos.mypureplayer.ui.components.alertDialogGlassSurface
import com.yaoahos.mypureplayer.ui.components.appGlass
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.selectionCardOutline
import kotlinx.coroutines.launch
import com.yaoahos.mypureplayer.ui.components.launchUi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.yaoahos.mypureplayer.ui.openPlayer

/**
 * 串流地址列表。
 *
 * 交互与「本地视频」对齐：**整行点击 = 播放，长按 = 动作面板**。
 * 早先每行右侧挂着「播放」「删除」两颗按钮，卡片被挤得只剩一小段标题，
 * 而且同一件事在本地页是长按、在这里是点小按钮，两个页面像两个应用。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StreamsScreen(navController: NavHostController) {
    val scope = rememberCoroutineScope()
    val streams by Graph.streams.streams.collectAsStateWithLifecycle()
    // 编辑器：编辑时带目标，新建时为 null
    var editorOpen by remember { mutableStateOf(false) }
    var editorTarget by remember { mutableStateOf<StreamItem?>(null) }
    var infoTarget by remember { mutableStateOf<StreamItem?>(null) }
    var pendingDelete by remember { mutableStateOf<List<StreamItem>?>(null) }
    // 长按进入选择态，不再弹动作面板
    val selection = remember { ListSelection() }
    val selectedStreams = remember(streams, selection.ids) {
        streams.filter { selection.contains(it.id.toString()) }
    }
    val soloStream = selectedStreams.singleOrNull()

    LaunchedEffect(Unit) { Graph.streams.load() }

    BackHandler(enabled = selection.active && infoTarget == null) { selection.exit() }

    fun play(stream: StreamItem) {
        val item = stream.toVideoItem()
        Playback.playSingle(item)
        navController.openPlayer(item)
    }

    Scaffold(
        // 透明容器：背景由根部的常驻玻璃层统一绘制，内部页面与底栏页共用同一张底
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 页面级不透明背景：转场时遮住下面那一页，避免残影
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            if (selection.active) {
                PageTopBar(
                    title = "已选择 ${selectedStreams.size} 项",
                    subtitle = null,
                    onBack = { selection.exit() },
                    backIcon = Icons.Rounded.Close,
                    backLabel = "退出选择",
                    actions = {
                        val allSelected = streams.isNotEmpty() && selectedStreams.size == streams.size
                        GlassIconButton(onClick = {
                            if (allSelected) selection.clear()
                            else selection.replaceAll(streams.map { it.id.toString() })
                        }) {
                            Icon(
                                // 全选/取消全选用不同图形（2026-12-12 用户要求）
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
                    title = "串流",
                    subtitle = "网络视频地址",
                    onBack = { navController.popBackStack() },
                )
            }
        },
        bottomBar = {
            if (selection.active) {
                val canAct = selectedStreams.isNotEmpty()
                SelectionActionBar(
                    actions = listOf(
                        SelectionAction(Icons.Rounded.PlayArrow, "播放", enabled = canAct && soloStream != null) {
                            soloStream?.let { play(it) }
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.Info, "详情", enabled = canAct && soloStream != null) {
                            soloStream?.let { infoTarget = it }
                        },
                        // 编辑是高频操作，放在第三格；删除等危险操作仍在「更多」里
                        SelectionAction(Icons.Rounded.Edit, "编辑", enabled = canAct && soloStream != null) {
                            if (soloStream != null) { editorTarget = soloStream; editorOpen = true }
                            selection.exit()
                        },
                        // 「创建副本」已移除：同一地址配多份备注没有实际用途，
                        // 批量加同名条目反而把源列表弄乱。
                        // 删除：确认框负责二次确认
                        SelectionAction(Icons.Rounded.DeleteOutline, "删除", enabled = canAct, danger = true) {
                            // 只弹确认框；确认删除后才退出选择态，取消时保留选中项
                            pendingDelete = selectedStreams.toList()
                        },
                    ),
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp),
                )
            }
        },
    ) { padding ->
        // 悬浮按钮放在内容层（不是 Scaffold 的 FAB 槽）：
        // 槽位贴着屏幕底边，而底栏页的按钮在底栏之上，来回切页会看到它在同一屏里跳 80dp。
        // 这里补上底栏那段高度，四页的「+」落在同一条水平线上。
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (streams.isEmpty()) {
                Box(Modifier.fillMaxSize()) {
                    EmptyState(
                        icon = Icons.Rounded.Podcasts,
                        title = "还没有串流地址",
                    )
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
                    items(streams, key = { it.id }) { stream ->
                        StreamRow(
                            stream = stream,
                            onClick = {
                                if (selection.active) selection.toggle(stream.id.toString())
                                else flashClick { play(stream) }
                            },
                            onLongClick = { selection.enter(stream.id.toString()) },
                            selected = selection.contains(stream.id.toString()),
                            selecting = selection.active,
                        )
                    }
                }
            }
            GlassFab(
                onClick = { editorTarget = null; editorOpen = true },
                contentDescription = "新建串流",
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    // 内层页没有常驻底栏，补足 56dp 后与网络/播放列表等底栏页的加号同一水平线
                    .padding(end = FabInsets.margin, bottom = FabInsets.margin + FabInsets.bottomBarHeight),
            )
        }
    }

    infoTarget?.let { stream ->
        StreamInfoDialog(stream = stream, onDismiss = { infoTarget = null })
    }

    if (editorOpen) {
        StreamEditorDialog(
            initial = editorTarget,
            onDismiss = { editorOpen = false; editorTarget = null },
            onSave = { name, url ->
                val target = editorTarget
                scope.launch {
                    if (target != null) {
                        // 改了地址：旧地址的快照已经没意义（id 不变，url 变了），
                        // 先把它从「正在播放」里摘掉，再更新配置。
                        Playback.dropStreamFromQueue(listOf(target.url))
                        Graph.streams.update(target.id, name, url)
                        editorOpen = false
                        editorTarget = null
                    } else {
                        // 新建只保存，不自动播放。
                        //
                        // 以前这里是「保存并播放」：填好地址点确定，界面直接跳进播放页。
                        // 但用户加一条串流往往是在整理自己的源列表（一次填好几条），
                        // 加完就被拽去看片打断了手头的事；真要看时在列表里点它就行。
                        // 编辑分支本来也只保存不播放，两者现在一致。
                        Graph.streams.add(name, url)
                        editorOpen = false
                        Notice.success("已添加串流「$name」")
                    }
                }
            },
        )
    }

    pendingDelete?.let { targets ->
        ConfirmDialog(
            title = "删除串流",
            message = if (targets.size == 1) {
                "是否删除「${targets.first().name}」？删除后需要重新添加这条地址。"
            } else "是否删除选中的 ${targets.size} 条串流地址？",
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                scope.launch {
                    // 先把队列里指向这些地址的条目摘掉，再删配置：
                    // 顺序反过来会让「正在播放」短暂留着一条已经没有归宿的串流。
                    Playback.dropStreamFromQueue(targets.map { it.url })
                    targets.forEach { Graph.streams.delete(it.id) }
                }
                pendingDelete = null
                selection.exit()
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

private fun StreamItem.toVideoItem(): VideoItem = VideoItem(
    id = "stream:$id",
    title = name,
    fileName = name,
    uri = url,
    source = MediaSource.STREAM,
    folderName = "串流",
)

/**
 * 一行串流地址。
 *
 * 只留「图标 + 名称 + 地址」，右侧不再有任何按钮：播放交给整行点击，
 * 其余动作都在长按面板里。与本地视频的行卡同一套材质与按压反馈。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StreamRow(
    stream: StreamItem,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    Row(
        Modifier
            .fillMaxWidth()
            .let { base ->
                if (selected) base.selectionCardOutline(pressed = pressed, selected = true, selecting = true)
                else base.mediaCardOutline(pressed)
            }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onClickLabel = if (selecting) "选中/取消选择" else "播放",
                onLongClick = onLongClick,
                onLongClickLabel = "选择",
                role = Role.Button,
            )
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(46.dp)
                .background(appGlass().tintSoft, RoundedCornerShape(PageMetrics.IconTileRadius)),
            contentAlignment = Alignment.Center,
        ) {
            SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(4.dp))
            Icon(
                Icons.Rounded.Podcasts,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                stream.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                stream.url,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 串流详情：名称、地址（可复制）、协议、添加时间 */
@Composable
private fun StreamInfoDialog(stream: StreamItem, onDismiss: () -> Unit) {
    val scheme = stream.url.substringBefore("://", "").ifBlank { "未知" }.uppercase(Locale.ROOT)
    val added = Formats.formatDateTime(stream.id)
    AlertDialog(
        shape = RoundedCornerShape(26.dp),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text("串流详情") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow("名称", stream.name)
                InfoRow("地址", stream.url, copyable = true)
                InfoRow("协议", scheme)
                InfoRow("添加时间", added)
            }
        },
        confirmButton = { GlassDialogButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/**
 * 新建 / 编辑串流。
 *
 * [initial] 为空即新建。
 *
 * 两种情形都**只保存**、不自动播放：新建是「往源列表里添一条」，编辑是「改个地址」，
 * 都不是「现在就看」。要看时在列表里点那一条即可 —— 那才是明确的播放动作。
 */
@Composable
private fun StreamEditorDialog(
    initial: StreamItem?,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var nameMissing by remember(initial) { mutableStateOf(false) }
    var url by remember(initial) { mutableStateOf(initial?.url.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    val editing = initial != null

    // 必填校验与 SMB 面板同一套：打开时不标红、按钮可点；点保存才出顶部提示 + 标红地址框
    var submitAttempted by remember { mutableStateOf(false) }
    val urlMissing = submitAttempted && url.isBlank()
    val scope = rememberCoroutineScope()
    // 校验与保存抽成一个动作：确认按钮与地址栏键盘 Done 共用，避免两处规则漂移
    val submit = {
        val clean = url.trim()
        val scheme = clean.substringBefore("://", "").lowercase()
        when {
            clean.isBlank() -> {
                submitAttempted = true
                Notice.error("请填写：地址")
            }
            scheme !in SUPPORTED_SCHEMES -> error = "地址格式错误"
            else -> scope.launchUi {
                val finalName = name.trim().ifBlank { clean.substringAfterLast('/') }
                if (initial != null && finalName == initial.name && clean == initial.url) {
                    return@launchUi
                }
                if (Graph.streams.nameTaken(finalName, initial?.id ?: 0L)) {
                    nameMissing = true
                    Notice.error("已存在同名串流")
                    return@launchUi
                }
                onSave(finalName, clean)
            }
        }
        Unit
    }

    AlertDialog(
        shape = RoundedCornerShape(26.dp),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text(if (editing) "编辑串流" else "新建串流") },
        text = {
            // 名称/地址两个输入框 + 错误行，横屏大字号下弹窗会放不下：让内容自己滚
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // AlertDialog 是独立窗口，会盖住根部的 NoticeOverlay；
                // 在面板内再挂一个共用同一条消息的宿主，提示仍是那张顶部圆角卡片。
                Box(
                        Modifier
                            .fillMaxWidth()
                            .animateContentSize(tween(180, easing = FastOutSlowInEasing)),
                        contentAlignment = Alignment.TopCenter,
                    ) { NoticeHost(priority = 1) }
                GlassTextField(
                    value = name,
                    onValueChange = { name = it; nameMissing = false },
                    label = "名称",
                    isError = nameMissing,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                GlassTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        if (it.isNotBlank()) error = null
                    },
                    label = "地址",
                    placeholder = "http:// 或 rtsp://",
                    // 地址栏用 URI 键盘且键盘 Done 直接保存，不用手动收起键盘再点按钮
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    isError = urlMissing || error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.takeIf { !urlMissing }?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            GlassDialogButton(
                onClick = { submit() },
                enabled = initial == null ||
                    name.trim().ifBlank { url.trim().substringAfterLast('/') } != initial.name ||
                    url.trim() != initial.url,
                tone = GlassButtonTone.Accent,
            ) {
                // 新建与编辑都只保存，不自动播放（逻辑在 onSave 里），文案必须与行为一致。
                Text("保存")
            }
        },
        dismissButton = {
            GlassDialogButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

// 只收 Media3 真有 DataSource 的 scheme：http/https 走 DefaultHttpDataSource，
// rtsp 走 media3-exoplayer-rtsp（Media3 只识别 rtsp 与 rtspt，不识别 rtsps，
// 放行 rtsps 只会「存下来却打不开」）。udp/rtp 没有对应数据源（SmbRoutingDataSource
// 会落到 DefaultDataSource 并抛 "Unsupported URI scheme"），同样不放行。
// HLS/DASH 仍走 http(s)，由 media3-exoplayer-hls/dash 按 URL 自动识别，无需单列 scheme。
private val SUPPORTED_SCHEMES = setOf(
    "http", "https", "rtsp", "rtspt",
)
