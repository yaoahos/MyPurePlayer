package com.yaoahos.mypureplayer.ui.local

import android.graphics.drawable.Drawable
import android.webkit.MimeTypeMap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.yaoahos.mypureplayer.data.CloudRestoreMarks
import com.yaoahos.mypureplayer.data.CloudRestoreWatch
import com.yaoahos.mypureplayer.data.GalleryLink
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.VideoItem
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.Role
import com.yaoahos.mypureplayer.ui.components.appGlassSurface
import com.yaoahos.mypureplayer.ui.components.glassPressOverlay
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.GlassPress
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.GlassButtonTone
import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.alertDialogGlassSurface
import com.yaoahos.mypureplayer.ui.components.appGlass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 「打开相册设置」那一行的哨兵包名：只用来标记这一行不是具体应用 */
private const val GALLERY_OPEN = "@open-gallery"

/** 一个相册应用的展示项：包名、名称、图标、能否直接打开这一条 */
private data class AlbumRow(
    val label: String,
    val packageName: String,
    val supportsItem: Boolean,
    val icon: ImageBitmap?,
)

/**
 * 「这条视频是被系统相册云同步放回来的」——点感叹号后的说明卡。
 *
 * 与旧方案的区别（2026-12-14 用户方案）：
 *  · 旧方案在删除后**立刻弹模态框**。回填往往发生在删完十几秒到一分钟后，
 *    那时用户已在做别的事，弹窗既打断操作，关掉之后信息就永久丢失；
 *  · 现在改为**持久标记 + 用户主动点开**。标记挂在卡片左上角，一直有效，
 *    直到用户真的把它处理掉（去相册删掉 / 明确保留）才消失。
 *
 * 列表**只列相册**（用户要求「只筛选相册应用就行」），每项带应用图标与名称 ——
 * 不做成一片灰字按钮。点哪个就用哪个相册打开**那一条视频**：走
 * `com.android.camera.action.REVIEW`（相册真正接收单条视频的动作），
 * 而不是 `ACTION_VIEW`（那是给播放器的，相册只接目录类型）。
 */
@Composable
fun CloudRestoredDialog(
    item: VideoItem,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val path = item.localPath.orEmpty()
    val mime = remember(path) {
        runCatching {
            MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(path.substringAfterLast('.', "").lowercase())
        }.getOrNull()
    } ?: "video/*"
    // 这条标记是从哪条路径来的：回收站 / 保险箱。处置方式完全不同，文案与按钮都要分。
    val origin = remember(path) { CloudRestoreMarks.markOf(path)?.origin } ?: CloudRestoreMarks.Origin.TRASH
    val fromVault = origin == CloudRestoreMarks.Origin.VAULT

    // **库里那份还在不在**：直接订阅回收站/保险箱的实际条目。
    //
    // 这决定了文案说的是「两份」还是「一份」。不能靠标记里的 origin 猜：
    // 用户完全可能在这里彻底删掉了库里那份，而标记还挂着（标记本来就不自动消除）。
    // 用 realtime 订阅而不是读一次快照 —— 用户就在这一页操作，条目随时会变。
    val trashEntries by Graph.trash.entries.collectAsStateWithLifecycle()
    val vaultEntries by Graph.vault.entries.collectAsStateWithLifecycle()
    val hasKeeper = remember(path, origin, trashEntries, vaultEntries) {
        if (path.isBlank()) return@remember false
        if (fromVault) {
            vaultEntries.any { it.originalPath == path }
        } else {
            trashEntries.any { it.originalPath == path }
        }
    }

    // 点「忽略」→ 二次确认。这是**不可撤销的语义动作**（软件从此忽略本次恢复），
    // 而且用户很容易误点（它就在「知道了」旁边），所以必须再问一次。
    var confirmClear by remember(path) { mutableStateOf(false) }

    // 相册列表 + 媒体库 URI。两者都是查询，放 IO（主线程查 PackageManager /
    // ContentResolver 会命中 StrictMode，本项目真机已记录过）。
    var albums by remember(path) { mutableStateOf<List<AlbumRow>>(emptyList()) }
    var mediaUri by remember(path) { mutableStateOf<String?>(null) }
    var loaded by remember(path) { mutableStateOf(false) }
    LaunchedEffect(path) {
        val (list, uri) = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = GalleryLink.albumApps(context, mime).map { app ->
                // 取应用图标：装了很多应用时有点慢，所以在 IO 上做；
                // 失败就留空，下面画首字母占位，不影响可用性。
                val drawable: Drawable? = runCatching { pm.getApplicationIcon(app.packageName) }
                    .getOrNull()
                val bmp = runCatching { drawable?.toBitmap(96, 96)?.asImageBitmap() }.getOrNull()
                AlbumRow(app.label, app.packageName, app.supportsItem, bmp)
            }
            val u = runCatching { CloudRestoreWatch.mediaUriFor(context, path) }.getOrNull()
            apps to u
        }
        albums = list
        mediaUri = uri
        loaded = true
    }

    // **二次确认不另开一个 Dialog**：Android 上两个 AlertDialog 同时存在时，
    // 后一个常常被前一个的窗口挡住（真机实测点该按钮没反应）。
    // 所以改成同一个 Dialog 内切换内容 —— 关掉外层再开意图确认，反而更绕。
    if (confirmClear) {
        ConfirmDialog(
            title = "忽略本次恢复",
            message = "是否忽略本次恢复？该标记将被移除，本应用不再提示本次系统相册的恢复。\n\n" +
                "文件不受影响。此后若系统相册再次还原该视频，将作为一次新的恢复重新标记。",
            confirmText = "确定",
            onConfirm = {
                // 只摘标记，**不动任何文件**：用户可能就是想留下这份。
                if (path.isNotBlank()) CloudRestoreMarks.clear(context, path)
                confirmClear = false
                onDismiss()
                Notice.success("已忽略本次恢复")
            },
            onDismiss = { confirmClear = false },
            destructive = true,
        )
        return
    }

    AlertDialog(
        shape = RoundedCornerShape(26.dp),
        containerColor = Color.Transparent,
        modifier = Modifier.alertDialogGlassSurface(),
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text("该视频已被系统相册恢复") },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                // 首段：状态说明。**份数用加粗数字**（2026-12-15 用户要求），
                // 让「1 份 / 2 份」这个关键事实从整段文字里站出来 ——
                // 它决定了下面的处置建议，值得加重。
                val keeper = if (fromVault) "保险箱" else "回收站"
                Text(
                    buildAnnotatedString {
                        if (hasKeeper) {
                            append("该视频已移入${keeper}，系统相册又将原文件还原到了原位置，" +
                                "当前共存在 ")
                        } else {
                            append("该视频曾在${keeper}中被彻底删除，系统相册仍将原文件还原到了" +
                                "原位置，当前仅存 ")
                        }
                        withStyle(
                            SpanStyle(
                                fontWeight = FontWeight.Bold,
                                // 数字要真正「跳出来」：中文小字号下 Bold 与 Regular
                                // 的字重差几乎看不出来，所以同时放大一档并上主题色
                                fontSize = 15.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                        ) {
                            append(if (hasKeeper) "2" else "1")
                        }
                        append(" 份。")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "彻底解决：于相册内删除该视频，并关闭系统相册中对应文件夹的云同步。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!hasKeeper) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "如需保留此文件并停止提示，可执行「忽略」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    "使用相册打开",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))

                when {
                    !loaded -> Text(
                        "正在检索相册应用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    albums.isEmpty() -> Text(
                        "未检测到相册应用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // **点相册后不弹任何提示**（2026-12-15 用户要求「已在相册中打开的
                    // 提示没必要，用户跳转后也看不到」）。原来按 Route 分别弹
                    // success/info/warn 三种 Notice —— 都在应用切到相册之后才出现，
                    // 用户切回来时早被清掉了，纯属噪音。现在只处理失败：
                    // 打不开才留在本页并给一句原因，其余直接关对话框。
                    else -> albums.forEach { album ->
                        AlbumOption(
                            album = album,
                            onClick = {
                                val route = GalleryLink.openWith(
                                    context, mediaUri, mime, album.packageName,
                                )
                                if (route == GalleryLink.Route.NONE) {
                                    Notice.error("「${album.label}」无法打开该视频")
                                } else {
                                    onDismiss()
                                }
                            },
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
        },
        confirmButton = {
            GlassDialogButton(onClick = onDismiss, tone = GlassButtonTone.Accent) { Text("取消") }
        },
        dismissButton = {
            GlassDialogButton(onClick = { confirmClear = true }) { Text("忽略") }
        },
    )

}

/**
 * 一个相册选项：图标 + 应用名 + 能力说明，整行可点。
 *
 * ## 样式必须与全站弹窗选项一致（2026-12-15 用户反馈「与软件内风格不搭」）
 *
 * 上一版自己写了 `.background(glass.dialogItem) + .border(...) + .clickable(...)`：
 *  · 没有玻璃面板的渐变与描边层次，看起来是一块平涂色块；
 *  · 按压反馈走的是 Material 默认 ripple —— 那是**方形**的亮片，
 *    与本项目全站统一的圆角淡片（[glassPressOverlay]）完全不同，
 *    用户原话「其点击反馈的亮片也不符合要求，还是直角的」。
 *
 * 现在完全照 [GlassChoiceRow] 的做法（那正是全站弹窗选项的标准实现）：
 * `appGlassSurface(fillOverride = dialogItem)` 拿玻璃底 + `glassPressOverlay`
 * 拿统一圆角淡片 + 关掉 ripple + 禁焦点（避免系统画直角高亮框）。
 */
@Composable
private fun AlbumOption(
    album: AlbumRow,
    onClick: () -> Unit,
) {
    val glass = appGlass()
    val shape = RoundedCornerShape(GlassPress.radius)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    Row(
        Modifier
            .fillMaxWidth()
            // 玻璃底：弹窗面板比自己更深一档，选项条反过来更亮才数得清
            .appGlassSurface(shape, fillOverride = glass.dialogItem)
            // 按下亮片：与卡片/列表项/按钮同一套颜色、圆角、时长
            .glassPressOverlay(pressed, shape)
            // 不用 Modifier.clip()：项目约定里高频道组件一律不建离屏图层，
            // 底与按压层都已按 Outline 画成圆角
            .focusProperties { canFocus = false }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (album.icon != null) {
            Image(
                bitmap = album.icon,
                contentDescription = null,
                modifier = Modifier.size(32.dp),
            )
        } else {
            // 取不到图标时用首字母占位，不让整行塌成纯文字
            Column(
                Modifier
                    .size(32.dp)
                    .background(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                        RoundedCornerShape(8.dp),
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    album.label.take(1),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                album.label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                // 说清能力：能直接打开这条 vs 只能开首页。
                // 这句比任何说明都直接 —— 用户点之前就知道会不会落到首页。
                if (album.supportsItem) "可打开这条视频" else "仅能打开相册首页",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}
