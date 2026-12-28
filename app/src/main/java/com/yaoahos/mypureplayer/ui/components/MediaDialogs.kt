package com.yaoahos.mypureplayer.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yaoahos.mypureplayer.ui.components.alertDialogGlassSurface
import com.yaoahos.mypureplayer.data.Graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.media.Thumbnails
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 长按视频弹出的操作面板。
 * 不支持的操作传 null 即可自动隐藏（例如网络共享没有重命名 / 移动 / 保险箱）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaActionSheet(
    item: VideoItem,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    onAddToQueue: () -> Unit,
    onInfo: () -> Unit,
    onRename: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    onMove: (() -> Unit)? = null,
    onHide: (() -> Unit)? = null,
) {
    AdaptiveSheet(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                // 与 ActionRow / ActionDivider 同一个左缘（24dp）：之前这里是 22dp，
                // 标题比下面每一行都向左凸 2dp，看着像整块内容没摆正。
                Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(44.dp)
                        .background(
                            MaterialTheme.colorScheme.secondaryContainer,
                            RoundedCornerShape(14.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(
                        item.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = item.folderName.ifBlank { Formats.formatSize(item.sizeBytes) },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            // 用普通 Column 而不是 LazyColumn：条目数量固定，LazyColumn 在这里会按最大高度撑开，
            // 导致底部出现大片空白、最后一项被屏幕裁掉。
            Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                ActionRow(Icons.Rounded.PlayArrow, "播放") { onDismiss(); onPlay() }
                ActionRow(Icons.AutoMirrored.Rounded.FormatListBulleted, "加入列表") {
                    onDismiss(); onAddToQueue()
                }
                if (onRename != null || onCopy != null || onMove != null) {
                    ActionDivider()
                    if (onRename != null) {
                        ActionRow(Icons.Rounded.DriveFileRenameOutline, "重命名") {
                            onDismiss(); onRename()
                        }
                    }
                    if (onCopy != null) {
                        ActionRow(Icons.Rounded.ContentCopy, "复制到…") { onDismiss(); onCopy() }
                    }
                    if (onMove != null) {
                        ActionRow(Icons.AutoMirrored.Rounded.DriveFileMove, "移动到…") { onDismiss(); onMove() }
                    }
                }
                ActionDivider()
                if (onShare != null) {
                    ActionRow(Icons.Rounded.Share, "分享") { onDismiss(); onShare() }
                }
                ActionRow(Icons.Rounded.Info, "详情") { onDismiss(); onInfo() }
                if (onHide != null || onDelete != null) {
                    ActionDivider()
                    // 不区分「文件 / 文件夹」：长按的是哪个就隐藏哪个，行为一致，菜单也不堆两行
                    if (onHide != null) {
                        ActionRow(Icons.Rounded.Lock, "隐藏") { onDismiss(); onHide() }
                    }
                    if (onDelete != null) {
                        ActionRow(Icons.Rounded.DeleteOutline, "删除", destructive = true) {
                            onDismiss(); onDelete()
                        }
                    }
                }
            }
        }
    }
}

/**
 * 文件夹长按操作面板。
 * 直接平铺：添加到播放列表 / 信息 / 隐藏 / 删除，不再套一层「移出文件夹」子页。
 * 不支持的操作传 null 即自动隐藏（网络共享只读，没有隐藏 / 删除）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderActionSheet(
    name: String,
    subtitle: String,
    onDismiss: () -> Unit,
    onAddToQueue: (() -> Unit)? = null,
    onInfo: (() -> Unit)? = null,
    onHide: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    AdaptiveSheet(onDismiss = onDismiss) {
        Row(
            // 与 ActionRow / ActionDivider 同左缘，理由同视频操作面板
            Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(44.dp)
                    .background(
                        MaterialTheme.colorScheme.secondaryContainer,
                        RoundedCornerShape(14.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
            if (onAddToQueue != null) {
                ActionRow(Icons.AutoMirrored.Rounded.FormatListBulleted, "加入列表") {
                    onDismiss(); onAddToQueue()
                }
            }
            if (onInfo != null) {
                ActionRow(Icons.Rounded.Info, "详情") { onDismiss(); onInfo() }
            }
            if (onHide != null || onDelete != null) {
                ActionDivider()
                if (onHide != null) {
                    ActionRow(Icons.Rounded.Lock, "隐藏") { onDismiss(); onHide() }
                }
                if (onDelete != null) {
                    // 与视频菜单同一个词：两者做的都是"移入回收站"，不是永久删除
                    ActionRow(Icons.Rounded.DeleteOutline, "删除", destructive = true) {
                        onDismiss(); onDelete()
                    }
                }
            }
        }
    }
}

/** 文件夹信息：名称、位置、视频数量、总大小、来源 */
@Composable
fun FolderInfoDialog(
    name: String,
    location: String,
    videoCount: Int,
    totalSize: Long,
    source: String,
    onDismiss: () -> Unit,
    /**
     * 是否显示「总大小」。
     *
     * 网络文件夹传 false（2026-12-15 用户要求「网络文件夹不用显示总大小信息」）：
     * SMB 目录的大小要遍历整棵子树才知道，当前只统计了本层文件，显示出来
     * 既不准又容易是 0（空目录时那一栏整行空白，用户看着像没取到数据）。
     */
    showTotalSize: Boolean = true,
) {
    AlertDialog(
        shape = RoundedCornerShape(PageMetrics.PanelRadius),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // **宽度保持原样**（2026-12-15 用户明确要求「你不要改弹窗」）。
        //
        // 我上一轮为「居家男独占一行」去动弹窗宽度（关平台默认宽度 + 92% 屏宽），
        // 那是越界改动：用户要的是文字自动换行，不是换一个弹窗尺寸。
        // 这里恢复成原来的书写，宽度交回平台默认。
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        // 玻璃底：与全站卡片同一套材质，弹窗压住内容时仍透出一点页面
        onDismissRequest = onDismiss,
        title = { Text("文件夹详情") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow("名称", name)
                InfoRow("位置", location.ifBlank { "—" }, copyable = true)
                InfoRow("视频", "$videoCount 个")
                // 网络侧不显示总大小：SMB 目录要递归遍历才准，当前只统计本层文件，
                // 空目录还会是 0（那一行整片空白），不如不显示（2026-12-15 用户要求）。
                if (showTotalSize) InfoRow("总大小", Formats.formatSize(totalSize))
                InfoRow("来源", source)
            }
        },
        confirmButton = { GlassDialogButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/**
 * 宽度自适应的底部面板：窄屏占满宽度；宽屏按内容收缩并居中，避免选项被拉散。
 *
 * 底层用自研的 [AppBottomSheet] 而不是 Material3 的 `ModalBottomSheet`：
 * 后者靠布局偏移挪面板、每帧重排整块内容，横屏时位移近千像素会明显掉帧
 * （详细原因见 AppBottomSheet 文件头）。「排列与排序」面板早已切过去，
 * 动作面板继续留在 M3 上就成了全站唯一会卡的那一类弹窗。
 */
@Composable
internal fun AdaptiveSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 20.dp),
            content = content,
        )
    }
}

@Composable
internal fun ActionRow(
    icon: ImageVector,
    label: String,
    destructive: Boolean = false,
    // 多选时「播放 / 详情」这类只能对单条执行的操作置灰而不是隐藏：
    // 用户能看见这个操作确实存在，只是当前选中状态不满足条件。
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val base = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val tint = if (enabled) base else base.copy(alpha = 0.38f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 与设置页/关于页同一套按压反馈：关掉矩形波纹，用同圆角的淡片
            .then(
                if (enabled) Modifier.glassPressable(radius = 12.dp, onClick = onClick)
                else Modifier,
            )
            .padding(horizontal = 24.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint)
        Spacer(Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = tint)
    }
}

@Composable
internal fun ActionDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 4.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    )
}

/** 多选态共用的操作项：底部操作栏与「更多操作」面板都读这一份，disabled 只置灰不隐藏。 */
data class SelectionAction(
    val icon: ImageVector,
    val label: String,
    val enabled: Boolean = true,
    val danger: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * 底部选择操作栏：圆角玻璃底 + 等距图标文字，最多四个槽位。
 *
 * 分配规则（用户 2026-11-23 定稿）：
 *  - ≤3 个动作：原样展示，末尾补一个**置灰**的「更多」占位，保持四宫格宽度不跳；
 *  - 4 个动作：四个都直接展示，不出现「更多」；
 *  - ≥5 个动作：前三个直接展示，第四个是真正可用的「更多」，其余动作进面板。
 * 面板内容直接取 [actions] 的第四项之后，绝不重复前三格里的动作。
 * 零选择时 [actions] 里所有 enabled 都是 false，整条栏可见但点不动。
 *
 * [forceMore] 供「历史 / 回收站 / 保险箱」这类恰好四个动作、但要求第 4 个收进
 * 「更多」的页面使用：置 true 时即使只有 4 项也按「前 3 平铺 + 更多」处理。
 */
@Composable
fun SelectionActionBar(
    actions: List<SelectionAction>,
    modifier: Modifier = Modifier,
    moreSheetTitle: String = "更多操作",
    forceMore: Boolean = false,
) {
    var moreOpen by androidx.compose.runtime.remember { mutableStateOf(false) }
    val anyEnabled = actions.any { it.enabled }
    LaunchedEffect(anyEnabled) { if (!anyEnabled) moreOpen = false }

    val foldFourth = forceMore && actions.size == 4
    val shown = when {
        actions.size <= 3 -> actions + SelectionAction(Icons.Rounded.MoreHoriz, "更多", enabled = false) {}
        actions.size == 4 && !foldFourth -> actions
        else -> actions.take(3) + SelectionAction(Icons.Rounded.MoreHoriz, "更多", enabled = anyEnabled) {
            moreOpen = true
        }
    }

    // 悬浮在 Scaffold 内容之上而不占 bottomBar 高度：
    // 测量子项时放开高度上限（不能用 requiredHeight(0.dp)，会把子项压成 0 高度而消失），
    // 布局时向 Scaffold 报 0 高度并把整条玻璃栏向上放进内容区底部。
    // 这样进入/退出选择态内容区高度不变（内层页不再伸展/上弹），
    // 同时恢复上下 8dp 悬浮留白，不再贴底像一整条白色底栏。
    Box(
        Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(
                    constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                )
                layout(placeable.width, 0) {
                    placeable.place(0, -placeable.height)
                }
            },
    ) {
    Box(
        modifier
            .padding(vertical = 8.dp)
            // 平板/横屏下只把这条玻璃底限宽居中，四个按钮仍在条内均分铺开；
            // 不再去挤按钮间距——用户要收的是玻璃条本身，不是把按钮挪近。
            .widthIn(max = PageMetrics.DialogMaxWidth)
            .fillMaxWidth()
            // 与壳层 MainBottomBar 同为 56dp：进入/退出选择态底栏高度不变，列表不上弹
            .height(56.dp)
            .appGlassSurface(shape = RoundedCornerShape(28.dp), strong = true)
            .padding(horizontal = 10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            shown.forEach { action ->
                val tint = when {
                    !action.enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    action.danger -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.primary
                }
                Column(
                    modifier = Modifier
                        .then(
                            if (action.enabled) {
                                // 与设置行同一套按压淡片：图标按钮也是玻璃上的一块可点区域，
                                // 原来这里走的是 M3 波纹，方形边界在圆角卡上很明显
                                Modifier.glassPressable(role = Role.Button, onClick = action.onClick)
                            } else Modifier,
                        )
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(action.icon, contentDescription = action.label, tint = tint, modifier = Modifier.size(21.dp))
                    Text(
                        action.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (action.enabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        },
                        maxLines = 1,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }
    }
    }

    if (moreOpen && (actions.size > 4 || foldFourth)) {
        SelectionMoreSheet(
            title = moreSheetTitle,
            onDismiss = { moreOpen = false },
            actions = actions.drop(3).map { item ->
                // 面板里的动作点完要收起面板，避免留在选择态上反复操作
                item.copy(onClick = { moreOpen = false; item.onClick() })
            },
        )
    }
}

/** 「更多操作」面板：标题 + 图标行；不可用项只变灰，不隐藏。 */
@Composable
fun SelectionMoreSheet(
    actions: List<SelectionAction>,
    onDismiss: () -> Unit,
    title: String = "更多操作",
) {
    AdaptiveSheet(onDismiss = onDismiss) {
        // 左缘统一 24dp：标题、图标、按压片从同一条竖线开始。
        // 之前外层 22 + 行内 4 = 图标在 26dp，标题却在 22dp，缩进看不出规律。
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            actions.forEach { action ->
                val tint = when {
                    !action.enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    action.danger -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.primary
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (action.enabled) {
                                Modifier.glassPressable(role = Role.Button, onClick = action.onClick)
                            } else Modifier,
                        )
                        .padding(vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(action.icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.size(12.dp))
                    Text(
                        action.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (action.enabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        },
                    )
                }
            }
        }
    }
}

/** 重命名：只让用户改基础名，扩展名保持不变 */
@Composable
fun RenameDialog(
    item: VideoItem,
    isError: Boolean = false,
    onTextChange: () -> Unit = {},
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val base = item.fileName.substringBeforeLast('.', item.fileName)
    var text by remember { mutableStateOf(base) }
    val ext = item.fileName.substringAfterLast('.', "")
    val suffixSlot: (@Composable () -> Unit)? = if (ext.isBlank()) null else {
        {
            // 后缀紧跟在文字后面：与输入文字同字号，颜色压暗一点读作「不可编辑」
            Text(
                text = ".$ext",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    AlertDialog(
        shape = RoundedCornerShape(PageMetrics.PanelRadius),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier
            .widthIn(max = PageMetrics.DialogMaxWidth)
            .alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        // 玻璃底：与全站卡片同一套材质，弹窗压住内容时仍透出一点页面
        onDismissRequest = onDismiss,
        title = { Text("重命名") },
        text = {
            Column {
                // AlertDialog 独立窗口会盖住根部 Notice，冲突提示挂在本窗口顶部
                Box(
                    Modifier
                        .fillMaxWidth()
                        .animateContentSize(tween(180, easing = FastOutSlowInEasing)),
                    contentAlignment = Alignment.TopCenter,
                ) { NoticeHost(priority = 1) }
                GlassTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        onTextChange()
                    },
                    label = "文件名",
                    suffix = suffixSlot,
                    isError = isError,
                    // 保持单行隐藏式外观，但打开时把光标直接落末尾、末尾滚进可视区：
                    // 长名称靠拖动光标手柄横跨整段文字才够得到末尾，手指到屏幕边缘就拖不动。
                    initialCursorAtEnd = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "扩展名保持不变，只修改前面的名称。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            GlassDialogButton(
                onClick = { onConfirm(text.trim()) },
                enabled = text.trim().isNotEmpty() && text.trim() != base,
                tone = GlassButtonTone.Accent,
            ) { Text("确定") }
        },
        dismissButton = { GlassDialogButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 信息面板里的「位置」。
 *
 * 本地给真实路径；网络共享给完整 `smb://` 地址 —— 与播放页的「串流地址」、
 * 共享列表的副标题统一：都带协议前缀，复制出去即可直接使用。
 * 只剥掉 `user:pass@`，凭据不该出现在可复制的文本里。
 */
private fun locationOf(item: VideoItem): String = when (item.source) {
    com.yaoahos.mypureplayer.data.MediaSource.LOCAL -> item.localPath ?: item.folderName
    else -> item.uri.replace(Regex("^(smb://)[^/@]+@"), "$1")
}

/** 视频信息 */
@Composable
fun MediaInfoDialog(item: VideoItem, onDismiss: () -> Unit) {
    val context = LocalContext.current
    fun formatTime(ms: Long): String = if (ms > 0) {
        Formats.formatDateTime(ms)
    } else "—"
    val modified = formatTime(item.dateModified)
    AlertDialog(
        shape = RoundedCornerShape(PageMetrics.PanelRadius),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        // 玻璃底：与全站卡片同一套材质，弹窗压住内容时仍透出一点页面
        onDismissRequest = onDismiss,
        title = { Text("视频详情") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InfoRow("名称", item.fileName)
                InfoRow("位置", locationOf(item).ifBlank { "—" }, copyable = true)
                InfoRow("大小", Formats.formatSize(item.sizeBytes))
                // 网络视频的时长是抽帧时补到 Thumbnails 缓存里的，不在 item 上：
                // 只读 item.durationMs 会显示 00:00，而列表卡片明明是 22:51。
                val durationMs = Thumbnails.displayDuration(item).takeIf { it > 0L } ?: item.durationMs
                InfoRow("时长", if (durationMs > 0L) Formats.formatDuration(durationMs) else "未知")
                // 网络视频的宽高同样不在条目上：抽帧/播放时解析出来记进了 Thumbnails 缓存，
                // 和时长一样做一次兜底读取，否则信息页永远是「未知」。
                // 读缓存文件拿宽高是磁盘操作，不能在组合期同步做（SMB 条目还会触发读盘），
                // 先给「未知」，拿到结果再刷新这一行
                // key 带 uri：后台迁移把历史里的本机中转地址改写成 smb:// 之后 id 不变、
                // 地址变了，只按 id 记忆会继续拿旧地址去查分辨率（永远「未知」）。
                // **缓存没有就当场读一次**（2026-12-10 修「分辨率永远未知」）。
                //
                // 原来这里只读 [Thumbnails.cachedSize]，而这份缓存的写入点只有两个：
                //   ① 进播放页前的 [Thumbnails.probeLocalSize]；
                //   ② 抽帧真正走到 `frameFrom` 时顺带的 rememberSize。
                // 于是「只在列表里点开详情、没进过播放页」的视频，两条都没跑过，
                // 分辨率必然显示「未知」—— 本地与网络都是这样。用户看到的就是
                // 「为什么始终未知」，而他只是想知道一个宽高而已。
                //
                // 现在：缓存命中原样返回；没命中直接读一次文件头（本地读路径，
                // 网络读几 KB 头部），顺手落盘，下次连这次读都省了。
                // [probeLocalSize] 对本地会优先读文件而不是 MediaStore ——
                // 部分 ROM 上 MediaStore 给的是「编码尺寸」没应用旋转，方向会反。
                var size by remember(item.id, item.uri) { mutableStateOf<Pair<Int, Int>?>(null) }
                LaunchedEffect(item.id, item.uri) {
                    // 远端分辨率探测是网络 IO，任何失败（SMB 读中断、服务端异常、超时）
                    // 都只能让这一行显示「未知」，绝不能把异常抛回主线程导致闪退。
                    size = runCatching {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            Thumbnails.probeSize(context, item, allowMmrFallback = true)
                        }
                    }.getOrNull()
                }
                val dimension = size
                InfoRow(
                    "分辨率",
                    if (dimension != null) "${dimension.first} × ${dimension.second}" else "未知",
                )
                // **只显示「修改时间」一行**，本地与网络一致。
                //
                // 调研主流同类项目：NextPlayer 的信息面板根本不放任何时间字段；
                // VLC / 文件管理器给的是 mtime（修改时间）。这是唯一跨平台语义确定的时间：
                //   · 创建时间（DATE_TAKEN / 容器 creation_time）：只有手机自拍的视频才填，
                //     从电脑拷进来的电影大多是空的，显示「—」没有意义；
                //   · 加入时间（DATE_ADDED）：是「媒体库什么时候收录」，不是片子本身的时间，
                //     从电脑拷进来就全等于拷贝那天，对判断片源新旧毫无帮助 —— 用户说的
                //     「本地视频不要显示加入时间」正是这个原因。
                // 删掉这两行后，信息面板也不再需要后台解析容器日期那一整套代码。
                InfoRow("修改时间", modified)
                InfoRow(
                    "来源",
                    when (item.source) {
                        com.yaoahos.mypureplayer.data.MediaSource.LOCAL -> "本地"
                        com.yaoahos.mypureplayer.data.MediaSource.SMB -> "网络共享"
                        com.yaoahos.mypureplayer.data.MediaSource.STREAM -> "串流"
                    },
                )
            }
        },
        confirmButton = { GlassDialogButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
internal fun InfoRow(label: String, value: String, copyable: Boolean = false) {
    val context = LocalContext.current
    var copied by remember(value) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1_600)
            copied = false
        }
    }
    // 行高完全由文字内容决定，与原版一致：不加 minHeight、不垂直居中，
    // 这样「名称 / 位置 / 大小 / 时长 / 修改时间 / 来源」单行时高度统一。
    // 复制区挂在值列 Column 上（整列宽、不撑高），标签与参数首行顶部对齐；
    // 标签 52dp + 8dp 间距，四字标签「修改时间」也不会贴着参数。
    Row(verticalAlignment = Alignment.Top) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(52.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(
            Modifier
                .weight(1f)
                .then(
                    if (copyable && value.isNotBlank() && value != "—") {
                        Modifier
                            // 亮片不能靠内边距撑开（2026-12-28 用户反馈：加了内边距后「位置」这一行
                            // 的文字相对其它行缩进，上下几行对不齐）。改为文字位置完全不动，
                            // 只让亮片自身向外扩一圈（expand），四角圆弧落在字形之外的空白区。
                            .glassPressable(role = Role.Button, radius = 10.dp, expand = 5.dp) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText(label, value))
                                copied = true
                            }
                    } else Modifier,
                ),
        ) {
            Text(
                // 换行规则见 TextWrap.kt：断行由排版器按可用宽度决定。
                text = wrapText(value),
                style = MaterialTheme.typography.bodySmall.copy(lineBreak = WrapLineBreak),
                color = if (copied) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
            )
            // 长按面板本身会盖住页面，提示只能就地显示
            if (copied) {
                Text(
                    "已复制到剪贴板",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/**
 * 复制 / 移动的目标目录选择器：真的一层层浏览目录，不再让用户手打路径。
 * 从「已知视频目录」的父目录开始，点文件夹进入，点「选择此目录」确认。
 */
@Composable
fun DirPickerDialog(
    title: String,
    candidates: List<File>,
    onDismiss: () -> Unit,
    onPick: (File) -> Unit,
    /** 源视频所在目录：原地复制/移动没有意义，该目录禁止选为目标。 */
    blockedDir: File? = null,
) {
    // 系统能稳定读写的目录最底层就是 /storage/emulated/0（Environment 的外部存储根）。
    // 再往上走到 /storage/emulated 或 / 既列不出东西、也无权操作，返回到这就该停。
    val root = remember { Environment.getExternalStorageDirectory() }
    var current by remember {
        mutableStateOf(
            // 默认落在源目录的上一层：一进来就停在源目录、确认按钮是灰的，
            // 用户不知道为什么；退一层后目录树与确认态都自然。
            (
                candidates.firstOrNull()?.parentFile
                    ?.takeIf {
                        it.absolutePath.startsWith(root.absolutePath) &&
                            it.absolutePath != blockedDir?.absolutePath
                    }
                    ?: blockedDir?.parentFile
                        ?.takeIf { it.absolutePath.startsWith(root.absolutePath) }
                    ?: root
                )
        )
    }
    // 只比较规范化路径：/sdcard/DCIM 与 /storage/emulated/0/DCIM 是同一个目录。
    val blockedPath = remember(blockedDir) {
        runCatching { blockedDir?.canonicalPath }.getOrNull() ?: blockedDir?.absolutePath
    }
    fun isBlocked(dir: File): Boolean {
        val path = runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath
        return blockedPath != null && path == blockedPath
    }
    // 面包屑：从根到当前目录逐级可点，点任一级直接切过去，不必连按返回。
    val crumbs = remember(current, root) {
        val rootPath = root.absolutePath.trimEnd('/')
        val absolute = current.absolutePath
        if (!absolute.startsWith(rootPath)) {
            listOf(current)
        } else {
            val chain = mutableListOf(root)
            var path = root
            absolute.removePrefix(rootPath).trim('/').split('/').filter { it.isNotBlank() }
                .forEach { segment ->
                    path = File(path, segment)
                    chain.add(path)
                }
            chain.toList()
        }
    }
    var dirs by remember { mutableStateOf<List<File>>(emptyList()) }

    LaunchedEffect(current) {
        dirs = withContext(Dispatchers.IO) {
            runCatching {
                current.listFiles { f ->
                    f.isDirectory && !f.name.startsWith(".") && f.name != "Android"
                }?.sortedBy { it.name.lowercase() }?.toList()
            }.getOrDefault(emptyList()) ?: emptyList()
        }
    }

    AlertDialog(
        shape = RoundedCornerShape(PageMetrics.PanelRadius),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        // 玻璃底：与全站卡片同一套材质，弹窗压住内容时仍透出一点页面
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    crumbs.forEachIndexed { index, file ->
                        if (index > 0) {
                            Text(
                                " › ",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        // 面包屑同样只有文字大小：补到 36dp 高、横向点按区放宽，文字垂直居中
                        Box(
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .glassPressable(radius = 8.dp, role = Role.Button) { current = file }
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (index == 0) "内部存储" else file.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (file.absolutePath == current.absolutePath) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    // 已经站在权限根目录时不再画「上级目录」：再点只会去无权访问的
                    // /storage/emulated，列表空、按钮还没意义。
                    if (current.absolutePath != root.absolutePath) {
                        item {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .glassPressable(radius = 12.dp, role = Role.Button) {
                                        current.parentFile?.let { parent ->
                                            if (parent.absolutePath.startsWith(root.absolutePath)) {
                                                current = parent
                                            }
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.ArrowUpward,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.size(10.dp))
                                Text("上级文件夹", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    items(dirs, key = { it.absolutePath }) { dir ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .glassPressable(radius = 12.dp, role = Role.Button) { current = dir }
                                .padding(horizontal = 10.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Folder, contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.size(10.dp))
                            Text(
                                dir.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                // 目录树与「选择此目录」按钮本身就能看懂，不再写一行操作说明。
            }
        },
        confirmButton = {
            // 停在源目录时提交等于原地复制/移动：无意义且会让文件「消失一下又回来」。
            // 这里连文字一起置灰（GlassDialogButton 的禁用态只压暗填充和边框，文字仍走
            // tone 的强调色；不显式覆盖就会看着像可点）。用户想进它的子目录仍可点列表下钻。
            val blocked = isBlocked(current)
            GlassDialogButton(
                onClick = { onPick(current) },
                enabled = !blocked,
                tone = GlassButtonTone.Accent,
            ) {
                Text(
                    "选择此文件夹",
                    color = if (blocked) {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    } else {
                        androidx.compose.ui.graphics.Color.Unspecified
                    },
                )
            }
        },
        dismissButton = { GlassDialogButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 「加入播放列表」目标选择器：只列出用户自建的播放列表，交由用户决定加到哪一个。
 *
 * 「正在播放」是自动维护的播放队列、不允许手动添加，所以这里不再提供该入口（targetId 永远非空）。
 * 列表项间留出足够呼吸空间，避免条目贴在一起显得拥挤。
 */
@Composable
fun PlaylistTargetSheet(
    onDismiss: () -> Unit,
    onPick: (targetId: String, name: String) -> Unit,
) {
    val playlists by Graph.playlists.playlists.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var creating by remember { mutableStateOf(false) }
    var newName by rememberSaveable { mutableStateOf("") }
    var nameMissing by remember { mutableStateOf(false) }
    GlassChoiceDialog(title = "加入播放列表", onDismiss = onDismiss) {
        // 目标列表 ↔ 新建列表两个步骤之间做淡入淡出 + 轻微横滑 + 尺寸过渡，
        // 标题保持不变，避免点「新建列表」后文字与高度一起瞬间跳变
        AnimatedContent(
            targetState = creating,
            transitionSpec = {
                com.yaoahos.mypureplayer.ui.dialogStepTransform(forward = targetState)
            },
            label = "dialog-step",
        ) { isCreating ->
            if (isCreating) {
                Column(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .animateContentSize(tween(180, easing = FastOutSlowInEasing)),
                        contentAlignment = Alignment.TopCenter,
                    ) { NoticeHost(priority = 1) }
                    Text(
                        "创建后直接把所选视频加入新列表",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(ChoiceNoteGap))
                    GlassTextField(
                        value = newName,
                        onValueChange = {
                            newName = it
                            nameMissing = false
                        },
                        label = "名称",
                        placeholder = "例如：周末观影",
                        isError = nameMissing,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(DialogActionGap))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlassDialogButton(onClick = { creating = false }) { Text("返回") }
                        Spacer(Modifier.width(8.dp))
                        GlassDialogButton(
                            tone = GlassButtonTone.Accent,
                            onClick = {
                                val name = newName.trim()
                                if (name.isEmpty()) {
                                    nameMissing = true
                                    Notice.error("请填写：名称")
                                    return@GlassDialogButton
                                }
                                // 只负责创建，加入与完成提示交给调用方既有的 onPick 流程
                                scope.launch {
                                    if (Graph.playlists.nameTaken(name)) {
                                        nameMissing = true
                                        Notice.error("已存在同名播放列表")
                                        return@launch
                                    }
                                    val pl = Graph.playlists.create(name)
                                    onPick(pl.id, pl.name)
                                }
                            },
                        ) { Text("创建并加入") }
                    }
                }
            } else {
                Column {
                    Text(
                        "选择要把视频加入哪个列表",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(ChoiceNoteGap))
                    LazyColumn(
                        Modifier.heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(ChoiceItemGap),
                    ) {
                        // 「新建列表」与下方已有列表放进同一个 LazyColumn，
                        // 行高、内边距与条目间距完全一致
                        item(key = "new-playlist") {
                            GlassChoiceRow(
                                icon = Icons.Rounded.Add,
                                title = "新建列表",
                                subtitle = "创建并加入所选视频",
                            ) { creating = true }
                        }
                        items(playlists, key = { it.id }) { pl ->
                            GlassChoiceRow(
                                icon = Icons.AutoMirrored.Rounded.FormatListBulleted,
                                title = pl.name,
                                subtitle = "${pl.videos.size} 个视频",
                            ) { onPick(pl.id, pl.name) }
                        }
                    }
                    Spacer(Modifier.height(DialogActionGap))
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        GlassDialogButton(onClick = onDismiss) { Text("取消") }
                    }
                }
            }
        }
    }
}

/**
 * 「添加视频」两步骤弹窗：来源列表 → 选择共享位置，共用同一个玻璃面板。
 *
 * 以前从「从网络共享添加」进来的第二层是另起一个弹窗：关掉前一个、开一个新面板，
 * 视觉上像两个无关弹窗切换「又呆又突兀」。现在在同一个面板内做与
 * 「加入播放列表 → 新建列表」完全同款的两步转场：返回时镜像方向、高度平滑伸缩、
 * 标题随步骤更新。
 */
@Composable
fun AddVideoSourceSheet(
    videos: List<VideoItem>,
    servers: List<SmbServer>,
    onDismiss: () -> Unit,
    onPickLocal: () -> Unit,
    onPickServer: (SmbServer) -> Unit,
) {
    // 0 = 来源列表；1 = 选择共享位置
    var step by remember { mutableStateOf(0) }
    // 标题保持恒定，内容里的步骤小标题说明当前在选什么；避免切换时标题文字瞬跳
    GlassChoiceDialog(
        title = "添加视频",
        onDismiss = onDismiss,
    ) {
        AnimatedContent(
            targetState = step,
            transitionSpec = {
                com.yaoahos.mypureplayer.ui.dialogStepTransform(forward = targetState > initialState)
            },
            label = "dialog-step",
        ) { current ->
            if (current == 1) {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        "选择共享位置",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(bottom = ChoiceNoteGap),
                    )
                    LazyColumn(
                        Modifier.heightIn(max = 280.dp),
                        verticalArrangement = Arrangement.spacedBy(ChoiceItemGap),
                    ) {
                        items(servers, key = { it.id }) { server ->
                            GlassChoiceRow(
                                icon = Icons.Rounded.Cloud,
                                title = server.name,
                                subtitle = server.displayHost,
                            ) { onPickServer(server) }
                        }
                    }
                    Spacer(Modifier.height(DialogActionGap))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlassDialogButton(onClick = { step = 0 }) { Text("返回") }
                        Spacer(Modifier.width(8.dp))
                        GlassDialogButton(onClick = onDismiss) { Text("取消") }
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(ChoiceItemGap)) {
                        GlassChoiceRow(
                            icon = Icons.Rounded.Folder,
                            title = "从本机文件夹添加",
                            subtitle = if (videos.isEmpty()) "还没有扫描到本地视频" else "已扫描 ${videos.size} 个本地视频",
                            enabled = videos.isNotEmpty(),
                            onClick = onPickLocal,
                        )
                        GlassChoiceRow(
                            icon = Icons.Rounded.Cloud,
                            title = "从网络共享添加",
                            subtitle = if (servers.isEmpty()) "还没有添加 SMB 共享" else "已添加 ${servers.size} 个共享位置",
                            enabled = servers.isNotEmpty(),
                            onClick = { step = 1 },
                        )
                    }
                    Spacer(Modifier.height(DialogActionGap))
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        GlassDialogButton(onClick = onDismiss) { Text("取消") }
                    }
                }
            }
        }
    }
}

// 弹窗里「标题 → 说明 → 首条选项」三处纵向间距必须看起来一样宽。
//
// 三处都是「文字盒 + padding」，但两种字体的行盒留白不同：titleMedium 行高 24sp、
// labelSmall 行高 16sp，同样给 10dp 的 padding，标题到说明看起来比说明到卡片宽出
// 将近一个字的距离（真机量：68px 对 50px）。所以显式 padding 要按行盒倒扣。
internal val ChoiceTitleGap: androidx.compose.ui.unit.Dp = 7.dp
internal val ChoiceNoteGap: androidx.compose.ui.unit.Dp = 9.dp
internal val ChoiceItemGap: androidx.compose.ui.unit.Dp = 11.dp

/**
 * 弹窗里「内容 → 底部按钮」的统一间距。
 *
 * 之前各弹窗各写一个值：6dp / 12dp / 16dp / 20dp 都有，同一类面板里按钮
 * 贴内容有紧有松。统一收在 12dp（与 SortLayoutSheet、SMB 编辑面板一致）。
 */
internal val DialogActionGap: androidx.compose.ui.unit.Dp = 12.dp

/**
 * 玻璃选择弹窗内部的圆条选项：用 [AppGlassColors.dialogItem] 这一档亮玻璃，
 * 压在比页面深一档的弹窗面板上（见 [appDialogSurface]）。
 *
 * 不用卡片那档 [AppGlassColors.panel]：面板本身已经压深，选项条若跟着深，
 * 两者只差一两个色阶，一屏选项会糊成一整块——「深玻璃板 + 亮玻璃条」才是浮层该有的层次。
 *
 * [selected] 用于「当前生效的那一项」：底色染主题色 + 标题改强调色 + 右侧打勾，
 * 三处同时出现，避免只换底色在深色主题下看不出选中。
 */
@Composable
fun GlassChoiceRow(
    icon: ImageVector,
    title: String,
    subtitle: String = "",
    enabled: Boolean = true,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val contentAlpha = if (enabled) 1f else 0.5f
    val glass = appGlass()
    val accent = glass.accent
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectPressedWithTap()
    val shape = RoundedCornerShape(GlassPress.radius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (enabled) {
                    Modifier
                        .appGlassSurface(
                            shape,
                            tinted = selected,
                            // 弹窗面板是一块比页面深的淡色玻璃，选项条必须反过来更亮才数得清
                            fillOverride = glass.dialogItem,
                        )
                        // 选项条原先**没有任何按压反馈**：只有选中态变色。
                        // 点一下没反应会让人以为没点上，于是连点两下（第二下才看到选中）。
                        .glassPressOverlay(pressed, shape)
                } else {
                    Modifier
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f), shape)
                }
            )
            // 不再用 Modifier.clip() 做圆角：它会多建一层离屏图层（项目约定里卡片一类的
            // 高频道组件一律不这么画），而这里的底与按压层都已按 Outline 画成圆角。
            // M3 默认 ripple 早就在 clickable 上关掉了，下面是焦点态的最后一道闸。
            // 部分系统会给带 Role.Button 的焦点节点画一个直角白色高亮框，
            // 即使 indication=null 也照画。选项只靠点按使用，禁掉焦点即可彻底消失。
            .focusProperties { canFocus = false }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = (if (selected) accent else MaterialTheme.colorScheme.primary)
                .copy(alpha = contentAlpha),
        )
        Spacer(Modifier.size(12.dp))
        // 文字列 + 右侧对勾。对勾**叠加**在文字列之上、垂直居中于整块文字区。
        //
        // 这里踩过两次坑，注释留着避免再改回去：
        //  1) 最初对勾和文字并排占一列，选中项的文字宽度比未选中项少 32dp，
        //     字体放大 1.15 倍时「不做加密」的「密」被挤到第二行，两个选项行高还不一致；
        //  2) 于是把对勾挪进标题行右侧 —— 换行修好了，但对勾跟着标题跑到上半部分，
        //     整卡垂直居中丢了（用户：勾选位的对勾为什么不居中）。
        //
        // 现在用 Box 叠加：对勾不参与列宽测量，副标题可以一直占满整列；
        // align(CenterEnd) 让它相对**整块文字区**居中，标题 / 副标题两行都在时也对得准。
        // 标题自己留出右侧 26dp，避免长标题顶到对勾上。
        Box(Modifier.weight(1f)) {
            Column {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = (if (selected) accent else MaterialTheme.colorScheme.onSurface)
                        .copy(alpha = contentAlpha),
                    modifier = Modifier.padding(end = 26.dp),
                )
                // 没有副标题就不占那一行高度：空串仍然会画出一行字高，整条被撑高
                if (subtitle.isNotBlank()) {
                    Text(
                        // 统一换行规则（见 TextWrap.kt）：处处可断、标点不入行首
                        text = wrapText(subtitle),
                        style = MaterialTheme.typography.labelSmall.copy(lineBreak = WrapLineBreak),
                        maxLines = 2,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                    )
                }
            }
            if (selected) {
                Icon(
                    Icons.Rounded.Check,
                    contentDescription = "当前设置",
                    tint = accent.copy(alpha = contentAlpha),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(20.dp),
                )
            }
        }
    }
}

/**
 * 玻璃材质的选择对话框（加入播放列表 / 添加视频 / 选择文件夹 / 选择共享位置）。
 *
 * 面板走 [appDialogSurface]（首页同款淡蓝渐变），内部选项走 [GlassChoiceRow]
 * （文件夹卡片同款玻璃）——与首页「淡背景 + 淡蓝玻璃卡」完全同一套层次。
 * 全站底部面板（AppBottomSheet）与确认框（ConfirmDialog）也已统一到 appDialogSurface。
 */
@Composable
fun GlassChoiceDialog(
    title: String,
    onDismiss: () -> Unit,
    /** 在同一弹窗面板内切换步骤时用它：父级给「返回/前进」控制方向，其余调用不传 */
    content: @Composable ColumnScope.() -> Unit,
) {
    // 与 ConfirmDialog / AppBottomSheet 同一策略：有应用内浮层就不开新窗口。
    //
    // 开窗的代价不止「新 Window + ViewRootImpl + Surface 一次全屏布局」（实测 50~65ms），
    // 更明显的是它自带一层**窗口级 dim**（本机实测 0.6）：dim 只压 Activity 窗口、
    // 不压状态栏，于是页面被压成 65/255、状态栏只压到 98/255，两者差 33 个色阶 ——
    // 用户看到的就是「打开播放顺序 / 保留天数时，顶部时间、电池栏变色」。
    // 走应用内浮层后只剩自绘的那一层遮罩，状态栏与页面亮度完全一致。
    val host = LocalAppOverlayHost.current
    if (host != null) {
        AppOverlaySlot { ChoiceBody(title, onDismiss, inOverlay = true, content = content) }
        return
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            // 让窗口内容延伸到状态栏：遮罩要盖住顶栏，否则状态栏会亮着一条
            decorFitsSystemWindows = false,
        ),
    ) {
        ChoiceBody(title, onDismiss, inOverlay = false, content = content)
    }
}

@Composable
private fun ChoiceBody(
    title: String,
    onDismiss: () -> Unit,
    inOverlay: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    // 与 ConfirmDialog / GlassPanelDialog 同一套出现动画：140ms 淡入 + 0.94→1 微缩放。
    // 只有应用内浮层需要自己画：窗口形态自带系统淡入 + 缩放，再叠一层会动两次。
    val enter = remember { Animatable(if (inOverlay) 0f else 1f) }
    LaunchedEffect(inOverlay) {
        if (inOverlay) enter.animateTo(1f, tween(140, easing = FastOutSlowInEasing))
    }
    if (inOverlay) {
        // 浮层没有对话框窗口替它拦返回键
        androidx.activity.compose.BackHandler { onDismiss() }
    } else {
        // 退回窗口形态时把窗口 dim 关掉，否则会和下面的自绘遮罩叠成两层
        DisableDialogWindowDim()
    }
    // 用真实窗口尺寸算高度上限：横屏/折叠屏可用高度很矮，弹窗必须能整体滚动，
    // 否则选项列表会把标题和底部按钮顶出屏幕。
    val windowHeight = with(LocalDensity.current) {
        androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp()
    }
    val panelSlidePx = with(LocalDensity.current) { 12.dp.toPx() }
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(
                    androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.34f)
                )
            }
            // 遮罩上**必须关掉 indication**：默认的 M3 水波纹会把当前主题色（蓝）画在
            // 半透明黑遮罩上，点哪冒哪一团 —— 用户看到的「点弹窗外出现蓝色阴影」就是它。
            // 遮罩只是"点外面关掉"的感应面，不该有任何视觉反馈。
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClickLabel = "关闭",
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                // **顺序不能反**：先 widthIn 限上限，再 fillMaxWidth(0.86f) 取百分比。
                //
                // 反过来写（fillMaxWidth 在前）时，fillMaxWidth 会把约束固定成
                // 「屏宽的 86%」（min = max = 0.86 × parent），后面 widthIn 的 max
                // 会被 constrain 到那个固定 min 上，520dp 的上限等于没写 ——
                // 平板横屏（720dp 宽）下弹窗实占 619dp，横贯整屏、两侧几乎没留边。
                .widthIn(max = PageMetrics.DialogMaxWidth)
                .fillMaxWidth(0.86f)
                .heightIn(max = (windowHeight - 48.dp).coerceAtLeast(240.dp))
                .graphicsLayer {
                    alpha = enter.value
                    scaleX = 0.94f + 0.06f * enter.value
                    scaleY = 0.94f + 0.06f * enter.value
                    // 只让面板轻微滑入，全屏遮罩保持不动，避免动画撕裂
                    translationX = (1f - enter.value) * panelSlidePx
                }
                // 面板直接用首页那张不透明渐变（淡蓝白），像从页面里裁出来的一块；
                // 选项条再叠文件夹卡片同款玻璃，层次与首页「淡背景 + 淡蓝玻璃卡」一致。
                .appDialogSurface(RoundedCornerShape(26.dp))
                // 吞掉面板上的点击，**不能用 clickable(enabled = false)**：禁用态不参与手势
                // 分发、也不消费事件，点在标题或选项之间的空白会穿透到遮罩把弹窗误关掉。
                // 用 enabled 的 clickable + indication = null：能消费点击，又不画水波纹，
                // 且移动超过 touchSlop 就放弃，不会妨碍长列表弹窗自身的滚动。
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            // 滚动必须放在**面板里面**，标题留在滚动区外面。
            //
            // 以前 verticalScroll 挂在面板这一层（在 appDialogSurface 之前），滚动的是
            // "带背景的那一整块"：面板背景、圆角、裁剪框都跟着内容一起滚走，
            // 选中项自身那圈阴影就滚出了面板边缘 —— 用户看到的「滑动时阴影溢出弹窗」。
            // 现在背景与裁剪固定在外层，只有选项列表在滚动，阴影被圆角切掉；
            // 标题不跟着滚，滚到中间也知道自己在看哪个设置。
            Column(modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp)) {
                // title 之前只是形参、从未画出来：所有选择弹窗都少了标题。
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(bottom = ChoiceTitleGap),
                )
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 18.dp),
                ) {
                    content()
                }
            }
        }
    }
}

/**
 * 关掉对话框窗口自带的 dim。
 *
 * Compose 的 Dialog 会给自己那个窗口设一层 dim（本机实测 0.6），而本项目每个弹窗
 * 都已经在内容里自绘遮罩。两层叠加的结果是「遮罩下的页面 65/255、状态栏 98/255」，
 * 状态栏亮出一横条。只有窗口形态需要这一步；应用内浮层没有独立窗口。
 */
@Composable
internal fun DisableDialogWindowDim() {
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.LaunchedEffect(view) {
        // 逐级向上找：Compose Dialog 的根 View 直接实现 DialogWindowProvider，
        // 但 AlertDialog 内部还套着 Surface / 布局，父链不止一层。
        var parent: android.view.ViewParent? = view.parent
        while (parent != null) {
            if (parent is androidx.compose.ui.window.DialogWindowProvider) {
                parent.window?.setDimAmount(0f)
                return@LaunchedEffect
            }
            parent = (parent as? android.view.View)?.parent ?: parent.parent
        }
    }
}

/** 排序字段与显示名 */
val SortKey.label: String
    get() = when (this) {
        SortKey.NAME -> "名称"
        SortKey.DATE -> "日期"
        SortKey.DURATION -> "时长"
        SortKey.SIZE -> "大小"
    }

