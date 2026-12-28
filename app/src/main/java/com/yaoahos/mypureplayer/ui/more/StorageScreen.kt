package com.yaoahos.mypureplayer.ui.more

import com.yaoahos.mypureplayer.data.IssueText
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.AppStorage
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.StorageParts
import com.yaoahos.mypureplayer.data.VaultRepo
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.dialogStepTransform
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.GlassChoiceDialog
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.GlassButtonTone
import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.SectionLabel
import com.yaoahos.mypureplayer.ui.components.alertDialogGlassSurface
import com.yaoahos.mypureplayer.ui.components.appGlassSurface
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.glassPressable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 存储占用：应用的空间到底花在哪儿，以及哪些可以自己清掉。
 *
 * 为什么要有这一页：此前「清除」只有一个缩略图入口，而真正能占几百兆到几个 G 的
 * 还有回收站、保险箱、字幕等其它缓存、抽帧片段和崩溃日志。
 * 用户在系统设置里看到「应用占用几个 G」，回到应用里却找不到对应的地方，
 * 只能整份清数据 —— 那会连播放记录和设置一起丢掉。
 *
 * 这里把占用分成两类，边界必须写清楚：
 *  - 「可清理」：缓存、片段、日志，全部可再生，删了不影响任何内容；
 *  - 「你会自己决定」：回收站与保险箱装的是用户自己的视频，**本页只报大小、给入口**，
 *    绝不代删（那里删掉就真的没了）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageScreen(navController: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 仓库里的条目数随时会变（在回收站里删了一个再回来），所以用 collect 而不是读一次
    val trash by Graph.trash.entries.collectAsStateWithLifecycle()
    val vault by Graph.vault.entries.collectAsStateWithLifecycle()
    val vaultConfig by Graph.vault.config.collectAsStateWithLifecycle()
    // 播放历史条数：冷启动直接进这一页时历史可能还没 load，这里主动触发一次，
    // 让「清除历史」按钮显示的条数与历史页一致。
    val historyEntries by Graph.history.history.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { Graph.history.load() }

    // 统计要 walking 一遍文件树，几万个缩略图文件每个都要一次系统调用：
    // 不能放在组合期（那是主线程），算完再回填。先给 null，页面显示「计算中」。
    var parts by remember { mutableStateOf<StorageParts?>(null) }
    var reload by remember { mutableStateOf(0) }

    // 保险箱配置与条目原本只在本地页 / 保险箱页加载。冷启动后直接进这一页时
    // 内存还是默认值，显示出来的保存方式会与磁盘上的真实设定不一致，切换判断也会用错当前值。
    LaunchedEffect(Unit) { Graph.vault.load() }

    LaunchedEffect(trash.size, trash.sumOf { it.sizeBytes }, vault.size, reload) {
        parts = AppStorage.measure(
            context = context,
            trashSize = trash.sumOf { it.sizeBytes },
            trashCount = trash.size,
            vaultSize = vault.sumOf { it.sizeBytes },
            vaultCount = vault.size,
        )
    }

    var confirm by remember { mutableStateOf<ClearTarget?>(null) }
    // 崩溃日志有两种处理，且都不是「清了就完」——点开一个面板让用户选，而不是在行尾塞按钮
    var logDialog by remember { mutableStateOf(false) }

    // 与「配置备份 → 保存到本机」用同一套系统文件选择器：用户自己决定日志落在哪里、
    // 叫什么名字。以前固定写进「下载/MyPurePlayer」，用户还想存到网盘或别的目录时
    // 只能事后再搬一次。
    val saveLogs = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    // 导出在内存里拼装，不再落 cache/exports 中间文件（否则会算进「其它缓存」，
                    // 与「崩溃日志」行造成两处都有日志的混淆）；清掉旧版本遗留后刷新一次大小。
                    val bytes = AppStorage.exportLogs(context) ?: error("没有可导出的日志")
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(bytes)
                    } ?: error("无法写入所选位置")
                }
            }
            result.onSuccess {
                Notice.success("日志已保存到所选位置")
                reload++
            }
                .onFailure { Notice.error(IssueText.reason(it, "导出失败")) }
        }
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        topBar = {
            PageTopBar(
                title = "存储占用",
                subtitle = "缓存、回收站与诊断文件",
                onBack = { navController.popBackStack() },
            )
        },
    ) { padding ->
        val p = parts
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TotalCard(parts = p)

            StorageGroup("可以直接清理") {
                StorageRow(
                    title = "播放历史",
                    subtitle = "观看记录与续播进度",
                    size = p?.history,
                    onClick = { confirm = ClearTarget.HISTORY },
                )
                StorageRow(
                    title = "缩略图缓存",
                    subtitle = "封面、时长与取帧片段",
                    size = p?.thumbnails,
                    onClick = { confirm = ClearTarget.THUMBNAILS },
                )
                StorageRow(
                    title = "其它缓存",
                    subtitle = "字幕、安装包与临时文件",
                    size = p?.cache,
                    onClick = { confirm = ClearTarget.CACHE },
                )
                StorageRow(
                    title = "崩溃日志",
                    subtitle = "异常退出记录",
                    size = p?.logs,
                    onClick = { logDialog = true },
                )
            }

            StorageGroup("你自己的视频") {
                StorageRow(
                    title = "回收站",
                    subtitle = if (trash.isEmpty()) "还没有删过本地视频"
                    else "${trash.size} 个视频，进去可以恢复或彻底删除",
                    size = p?.trash,
                    onClick = { navController.navigateOnce(Routes.TRASH) },
                )
                StorageRow(
                    title = "保险箱",
                    subtitle = if (vault.isEmpty()) "还没有加入视频"
                    else "${vault.size} 个视频，${if (vaultConfig.mode == VaultRepo.MODE_HIDDEN) "隐藏" else "加密"}存放在本机",
                    size = p?.vault,
                    onClick = { navController.navigateOnce(Routes.VAULT) },
                )
            }

        }
    }

    val target = confirm
    if (target != null) {
        // 0 字节时确认按钮置灰：点「清除」什么也不会发生，留着可点只会让人以为没生效
        // 历史不是字节而是条数，单独用条数判断是否可清
        val targetSize = when (target) {
            ClearTarget.THUMBNAILS -> parts?.thumbnails ?: 0L
            ClearTarget.CACHE -> parts?.cache ?: 0L
            ClearTarget.LOGS -> parts?.logs ?: 0L
            ClearTarget.HISTORY -> historyEntries.size.toLong()
        }
        ConfirmDialog(
            title = target.title,
            message = target.message(parts),
            confirmText = "确定",
            destructive = true,
            confirmEnabled = targetSize > 0L,
            onConfirm = {
                confirm = null
                scope.launch {
                    when (target) {
                        ClearTarget.THUMBNAILS -> AppStorage.clearThumbnails(context)
                        ClearTarget.CACHE -> AppStorage.clearCache(context)
                        ClearTarget.LOGS -> AppStorage.clearLogs(context)
                        ClearTarget.HISTORY -> {
                            // 不抑制播放器回写：播放历史随时生效。正在播放的条目若继续推进，
                            // 写回新的历史/进度是预期行为，用户清完当下即为空，之后由播放自然重建。
                            Graph.history.clear()
                            Graph.progress.clear()
                        }
                    }
                    // 清完必须重新量一次：留在页面上的旧数字会让人以为没清掉
                    reload++
                    Notice.success(target.done)
                }
            },
            onDismiss = { confirm = null },
        )
    }

    if (logDialog) {
        LogDialog(
            size = parts?.logs,
            onExport = {
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                    .format(java.util.Date())
                saveLogs.launch("MyPurePlayer-日志-$stamp.txt")
            },
            onClear = {
                scope.launch {
                    AppStorage.clearLogs(context)
                    reload++
                    Notice.success(ClearTarget.LOGS.done)
                }
            },
            onDismiss = { logDialog = false },
        )
    }

}

/**
 * 崩溃日志的处理对话框。
 *
 * 之前把「导出」放在行尾当次级按钮：那一列在别处只放大小数字，突然多出一个
 * 带交互的文字，也和整页「点一行 → 弹确认框」的节奏不一致。
 * 现在整行统一成入口，导出与清除都在这个对话框里，与全站其它确认框同一套
 * 玻璃底、标题与按钮样式。
 */
@Composable
private fun LogDialog(
    size: Long?,
    onExport: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val hasLogs = size != null && size > 0L
    var confirming by remember { mutableStateOf(false) }
    // 与「加入播放列表 → 新建列表」共用应用内浮层与同一套二层转场，
    // 不再关闭一个 Dialog 窗口再开另一个（窗口 dim 会让状态栏颜色跳一下）
    GlassChoiceDialog(title = "崩溃日志", onDismiss = onDismiss) {
        AnimatedContent(
            targetState = confirming,
            transitionSpec = { dialogStepTransform(forward = targetState) },
            label = "dialog-step",
        ) { step ->
            if (step) {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        "是否清除全部崩溃日志${if (size != null && size > 0L) "（${Formats.formatSize(size)}）" else ""}？",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(com.yaoahos.mypureplayer.ui.components.DialogActionGap))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlassDialogButton(onClick = { confirming = false }) { Text("返回") }
                        Spacer(Modifier.width(8.dp))
                        GlassDialogButton(
                            tone = GlassButtonTone.Danger,
                            onClick = { onClear(); onDismiss() },
                        ) { Text("确定") }
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        if (hasLogs) {
                            "共 ${Formats.formatSize(size)}。导出为一个文本文件；清除不影响播放与设置。"
                        } else {
                            "暂无日志。应用异常退出时才会记录。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(com.yaoahos.mypureplayer.ui.components.DialogActionGap))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlassDialogButton(
                            onClick = { onDismiss(); onExport() },
                            enabled = hasLogs,
                            tone = GlassButtonTone.Accent,
                        ) { Text("导出") }
                        Spacer(Modifier.width(8.dp))
                        GlassDialogButton(
                            onClick = { confirming = true },
                            enabled = hasLogs,
                            tone = GlassButtonTone.Danger,
                        ) { Text("清除") }
                    }
                }
            }
        }
    }
}

/** 三个可清理项。用枚举而不是三份布尔，免得同时弹出两个确认框 */private enum class ClearTarget(val title: String, val done: String) {
    THUMBNAILS("清除缩略图缓存", "已清除缩略图缓存"),
    CACHE("清除其它缓存", "已清除其它缓存"),
    LOGS("清除崩溃日志", "已清除崩溃日志"),
    HISTORY("清除播放历史", "已清除播放历史");

    /** 为 0 时明说「没有」，不再拼出一个「（）」——formatSize(0) 是空串 */
    fun message(parts: StorageParts?): String {
        // 四项统一用各自的数据文件大小：历史清的是 history.json + playback_marks.json，
        // 这两个文件的字节数就是右侧与确认框里显示的大小（清完为 0 字节）。
        val size = parts?.let { p ->
            when (this) {
                THUMBNAILS -> p.thumbnails
                CACHE -> p.cache
                LOGS -> p.logs
                HISTORY -> p.history
            }
        }
        if (size == 0L) {
            return when (this) {
                THUMBNAILS -> "当前没有可清除的缩略图缓存。"
                CACHE -> "当前没有可清除的其它缓存。"
                LOGS -> "当前没有崩溃日志。"
                HISTORY -> "当前没有观看记录。"
            }
        }
        val amount = if (size != null) "（${Formats.formatSize(size)}）" else ""
        return when (this) {
            THUMBNAILS -> "是否清除全部缩略图缓存$amount？下次浏览列表时会重新生成。"
            CACHE -> "是否清除其它缓存$amount？包含字幕缓存、安装包与保险箱临时文件，正在下载的更新将被取消。"
            LOGS -> "是否清除全部崩溃日志$amount？"
            HISTORY -> "是否清除播放历史$amount？视频文件不受影响。"
        }
    }
}

/**
 * 顶部总占用。
 *
 * 只写两个数字：一共占了多少、其中多少可以立刻清掉。
 * 不画环形图也不画进度条 —— 各家的「其它」口径都不一样，画出来反而要解释。
 */
@Composable
private fun TotalCard(parts: StorageParts?) {
    Column(
        Modifier
            .fillMaxWidth()
            .appGlassSurface(RoundedCornerShape(PageMetrics.CardRadius))
            .padding(horizontal = 16.dp, vertical = 18.dp),
    ) {
        Text("应用占用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Text(
            if (parts == null) "计算中…"
            else if (parts.total > 0L) Formats.formatSize(parts.total) else "0 B",
            style = MaterialTheme.typography.headlineSmall,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            if (parts == null) "正在统计各类文件"
            else if (parts.reclaimable == 0L) "当前没有可以直接清理的内容"
            else "其中 ${Formats.formatSize(parts.reclaimable)} 可以直接清理",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StorageGroup(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SectionLabel(title)
        Column(
            Modifier
                .fillMaxWidth()
                .appGlassSurface(RoundedCornerShape(PageMetrics.CardRadius), clipContent = true),
        ) { content() }
    }
}

/**
 * 一行：标题、一句说明、右侧大小。
 *
 * 大小没算出来时右侧留空而不是写「0B」：0 和「还没算完」在用户眼里完全是两件事，
 * 写成 0 会让人以为那里本来就没东西。
 */
@Composable
private fun StorageRow(
    title: String,
    subtitle: String,
    size: Long?,
    onClick: () -> Unit,
    trailing: String? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .glassPressable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(3.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (trailing != null) {
            Text(
                trailing,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        } else if (size != null) {
            Text(
                // formatSize(0) 返回空串，右侧留白会像「还没算完」。为零明写「无」，
                // 与确认框里「当前没有……」的说法一致。
                if (size > 0L) Formats.formatSize(size) else "无",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
