package com.yaoahos.mypureplayer.ui.more

import com.yaoahos.mypureplayer.data.IssueText
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.util.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.collectAsState
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.BuildConfig
import com.yaoahos.mypureplayer.R
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.UpdateChannel
import com.yaoahos.mypureplayer.data.UpdateChecker
import com.yaoahos.mypureplayer.data.UpdateLog
import com.yaoahos.mypureplayer.data.UpdateResult
import com.yaoahos.mypureplayer.ui.components.isDarkScheme
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.components.ChoiceItemGap
import com.yaoahos.mypureplayer.ui.components.GlassChoiceDialog
import com.yaoahos.mypureplayer.ui.components.GlassChoiceRow
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.components.glassToggleable
import com.yaoahos.mypureplayer.ui.components.GlassButton
import com.yaoahos.mypureplayer.ui.components.GlassPanelDialog
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.SectionLabel
import com.yaoahos.mypureplayer.ui.components.appGlassSurface
import com.yaoahos.mypureplayer.ui.components.appGlass
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.UpdateResultDialog
import com.yaoahos.mypureplayer.ui.components.UpdateReadyDialog
import com.yaoahos.mypureplayer.data.UpdatePrompt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yaoahos.mypureplayer.ui.components.WrapLineBreak
import com.yaoahos.mypureplayer.ui.components.wrapText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(navController: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    // 项目地址固定指向项目主页，图标与标题都可点开
    val projectUrl = UpdateChecker.projectUrl()

    // 「更新」属于关于页：版本号在这里，检查更新与更新日志自然跟着版本走。
    // （曾短暂挪到更多页，那是把「操作」和「说明」拆开了，反而找不到；
    //  更多页现在是纯入口列表，不再承担更新。）
    val releaseNotes = remember(context) { UpdateLog.load(context) }
    var showLog by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var channelDialog by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf<UpdateResult?>(null) }
    // 下载状态与通知栏统一走 UpdatePrompt：与启动检查那条路径共用同一套下载、
    // 进度通知和"已下载"确认，不再各写一遍（之前两个入口的行为并不一致）
    val download by UpdatePrompt.download.collectAsStateWithLifecycle()
    // 全局更新弹窗（冷启动 / 回前台自动检查）与关于页手动检查的弹窗互斥：
    // 两条检查路径可能同时回来，否则会和本页 UpdateResultDialog 叠成两层。
    val globalPrompt by UpdatePrompt.state.collectAsStateWithLifecycle()
    val downloading = download?.running == true
    val progress = download?.progress ?: 0

    // collectAsState 而非 WithLifecycle：后者在本页停驻时不会把新值推下来，
    // 「启动时检查更新」改完返回会显示旧值。
    // 徽章不依赖这条 state：深浅直接读 MaterialTheme，改外观由主题重组带过去。
    val settings by Graph.settings.settings.collectAsState(
        initial = Graph.settings.currentOrNull() ?: AppSettings()
    )

    Scaffold(
        // 透明容器：背景由根部的常驻玻璃层统一绘制，内部页面与底栏页共用同一张底
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 页面级不透明背景：转场时遮住下面那一页，避免残影
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        topBar = {
            PageTopBar(
                title = "关于",
                subtitle = "版本、更新与开源协议",
                onBack = { navController.popBackStack() },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PageMetrics.HPad),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 顶部只留一点呼吸感：这里是一整块居中的图标 + 名称，
            // 沿用列表页的 24dp 会在顶栏和图标之间空出一整行（用户反馈过）
            Spacer(Modifier.height(8.dp))
            // 图标 / 标题整块可点，直接跳项目主页
            Column(
                // 整块铺满宽度：原来宽度跟着文字走，按下去只有文字那一小条亮起来，
                // 和设置页「整行都能按」的手感不是一回事。现在是一整条横贯屏幕的淡片。
                Modifier
                    .fillMaxWidth()
                    .glassPressable(
                        onClick = {
                            runCatching { uriHandler.openUri(projectUrl) }
                                .onFailure { Notice.error("这台设备上没有可打开网页的应用") }
                        },
                        radius = PageMetrics.CardRadius,
                    )
                    .padding(horizontal = 18.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AppIconBadge(size = 78.dp)
                Text(
                    "MyPurePlayer",
                    fontSize = 21.sp,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.padding(top = 10.dp),
                )
                Text(
                    "专注视频播放的安卓客户端",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "本地 · 网络 · 字幕 · 投屏",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                Text(
                    BuildConfig.VERSION_NAME,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Spacer(Modifier.height(22.dp))

            // 框架与版本号统一在「更多」页顶部列出，这里不再重复罗列组件清单；
            // 关于页只保留「版本 / 协议 / 项目地址」这类与发布相关的事实。
            InfoCard(
                listOf(
                    "版本" to "${BuildConfig.VERSION_NAME}（build ${BuildConfig.VERSION_CODE}）",
                    "运行环境" to "Android 7.0 及以上 · arm64",
                    "开源协议" to "MIT License",
                    // 项目地址显示完整的 https:// 前缀，让用户看到的是可识别的链接协议
                    "项目地址" to projectUrl,
                ),
            )

            Spacer(Modifier.height(20.dp))
            Section(
                "功能范围",
                "本地视频、SMB 共享、网络串流、字幕、播放列表、回收站、保险箱与投屏。" +
                    "网络共享只读，不改远程文件。视频解码与 HDR / 杜比视界显示取决于设备系统解码器与屏幕。" +
                    "不支持 ISO 与 TS 系（ts / m2ts / mts / m2t / tp / trp）。",
            )
            Section(
                "权限说明",
                "「所有文件访问」用于重命名、移动、删除与回收站，只处理你浏览到的视频，不上传。" +
                    "「通知」用于播放控制与后台音频；「媒体读取」用于扫描本地视频；" +
                    "网络与 Wi-Fi 权限用于 SMB 访问与投屏发现；「安装未知应用」只用于安装更新包。",
            )
            Section(
                "手势",
                "单击显示控件；双击左右两侧快退或快进 10 秒、双击中间暂停或继续；" +
                    "左侧上下滑亮度，右侧上下滑音量，横滑快进快退；长按 2 倍速。",
            )
            Section(
                "字幕",
                "播放时自动匹配字幕，也可手动选择。外挂 SRT / VTT 与内嵌 SRT 等文本字幕可调字号、颜色、描边与位置；" +
                    "外挂 ASS / SSA 去掉样式后按文本重排；内嵌 ASS / SSA 按片源样式渲染，外观不可调；" +
                    "图形字幕（PGS / VobSub / DVB）按位图渲染，可调整上下位置与亮度。",
            )
            Section(
                "播放列表",
                "打开视频时自动把同文件夹的视频加入「正在播放」，也可在「播放」页手动添加。",
            )
            Section(
                "开源协议",
                "MIT 协议开源，可自由使用与修改，请保留版权声明。",
            )
            // 组件明细、项目地址与许可全文都在「查看完整许可」里，这里只给分类结论，
            // 避免在正文重复罗列一长串组件名（用户反馈读起来啰嗦）。
            SectionFrame("第三方组件", contentPadding = PaddingValues(0.dp)) {
                Text(
                    "随包组件采用 Apache-2.0、MIT、ISC 与 LGPL-2.1+；明细、项目地址与许可全文见下方。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 18.sp,
                    // 说明文字与「查看完整许可」收紧：原来文字底部 8dp + 行顶部 14dp
                    // 叠成 22dp，卡片里看着空一大截。行本身仍留 10dp 上下，
                    // 按压高度约 40dp，不会变成难点的一小条。
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 2.dp),
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .glassPressable(onClick = { showLicenses = true })
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "查看完整许可",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.height(11.dp))
            // 更新相关设置与操作统一放在关于页底部，与版本号在同一页。
            // 版式与上方「功能范围 / 权限说明」等区块完全一致：同一个标题层级、
            // 同一张 22dp 圆角卡、同样的 16dp 内边距，只是行内多了一个开关或箭头。
            UpdateSection(
                channelLabel = UpdateChannel.fromKey(settings.updateChannel).label,
                onPickChannel = { channelDialog = true },
                autoCheck = settings.autoCheckUpdate,
                onAutoCheck = { scope.launch { Graph.settings.setAutoCheckUpdate(it) } },
                checking = checking,
                onCheck = {
                    if (!checking) {
                        checking = true
                        scope.launch {
                            val selected = UpdateChannel.fromKey(settings.updateChannel)
                            val result = UpdateChecker.check(selected, BuildConfig.VERSION_NAME)
                            checking = false
                            result.fold(
                                onSuccess = { info ->
                                    val actual = info.latest.channel
                                    val note = if (actual == selected) {
                                        "（${selected.label}）"
                                    } else {
                                        "（${selected.label} 暂不可用，已自动回退 ${actual.label}）"
                                    }
                                    if (info.hasUpdate) {
                                        // 手动检查就地弹窗时先撤掉全局弹窗，避免两个「发现新版本」同时出现
                                        UpdatePrompt.dismiss()
                                        update = info
                                    } else Notice.success("已是最新版本 ${info.current} $note")
                                },
                                onFailure = { Notice.error(IssueText.reason(it, "检查更新失败")) },
                            )
                        }
                    }
                },
                hasLog = releaseNotes.isNotEmpty(),
                onOpenLog = { showLog = true },
            )
            Spacer(Modifier.height(32.dp))
        }
    }

    if (channelDialog) {
        GlassChoiceDialog(title = "更新渠道", onDismiss = { channelDialog = false }) {
            val current = UpdateChannel.fromKey(settings.updateChannel)
            UpdateChannel.entries.forEach { channel ->
                GlassChoiceRow(
                    icon = Icons.Rounded.CloudDownload,
                    title = channel.label,
                    subtitle = when (channel) {
                        UpdateChannel.GITEE -> "国内直连，默认"
                        UpdateChannel.GITHUB -> "GitHub Releases"
                    },
                    selected = current == channel,
                    onClick = {
                        channelDialog = false
                        if (current != channel) {
                            scope.launchUi {
                                Graph.settings.setUpdateChannel(channel.key)
                                Notice.success("已切换更新渠道：${channel.label}")
                            }
                        }
                    },
                )
                Spacer(Modifier.height(ChoiceItemGap))
            }
        }
    }

    if (showLicenses) {
        LicenseDialog(context = context, onDismiss = { showLicenses = false })
    }

    if (showLog) {
        // 用全站统一的玻璃弹窗外壳，不再用 M3 AlertDialog：
        // AlertDialog 自带「标题—正文—按钮」三段各 24dp 的留白，按钮本身还有 48dp
        // 最小触控高度，叠起来就是关闭键上下两大块空白。这里内边距由弹窗外壳统一给
        // （左右 22dp / 上下 20dp），底部按钮只隔 16dp，按钮换成与「测试 / 保存」
        // 同一种玻璃按钮。
        GlassPanelDialog(title = "更新日志", onDismiss = { showLog = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (releaseNotes.isEmpty()) {
                    Text(
                        "暂无更新日志。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                releaseNotes.forEachIndexed { index, note ->
                    if (index > 0) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                    Text(
                        buildString {
                            append(note.date)
                            if (note.version.isNotBlank()) append("    v${note.version}")
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                    // 逐条平铺，保留 md 里的「新增：」「优化：」前缀，不再按分类切组。
                    // 分类标题会把同一句话拆成标题+正文两行，一版 22 条时反而多占一大截高度；
                    // 原文自带类别前缀，平铺照样看得出是新增还是修复。
                    note.notes.forEachIndexed { lineIndex, line ->
                        Text(
                            "· $line",
                            style = MaterialTheme.typography.bodySmall,
                            lineHeight = 18.sp,
                            modifier = Modifier.padding(top = if (lineIndex == 0) 8.dp else 4.dp),
                        )
                    }
                }
                // 「查看更早的版本」属于**内容**，跟在最后一条日志后面，随日志一起滚动。
                // 固定在底部按钮栏时，它和「关闭」并排、和正文脱节，读起来像第二个关闭键；
                // 而它要跳转的是"这份日志之外的更早版本"，语义上就该在正文末尾。
                if (releaseNotes.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "查看更早的版本",
                        style = MaterialTheme.typography.labelLarge,
                        color = appGlass().accent,
                        modifier = Modifier
                            .glassPressable(
                                radius = 10.dp,
                                onClick = {
                                    runCatching { uriHandler.openUri("$projectUrl/releases") }
                                        .onFailure { Notice.error("这台设备上没有可打开网页的应用") }
                                },
                            )
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
            Spacer(Modifier.height(com.yaoahos.mypureplayer.ui.components.DialogActionGap))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GlassButton(text = "关闭", onClick = { showLog = false })
            }
        }
    }

    // 下载完成后优先弹「立即安装」，不再叠加「发现新版本」——与全局 UpdatePromptHost
    // 的互斥逻辑一致，否则两个 AlertDialog 会一起出现、点哪个都被另一个盖住。
    val readyApk = download?.takeIf { !it.running && it.apkPath != null }
    update?.let { info ->
        // 自动检查稍后回来时，把本页弹窗让给全局弹窗，保证同一时刻只有一个更新提示
        if (globalPrompt != null || readyApk != null) return@let
        UpdateResultDialog(
            result = info,
            downloading = downloading,
            progress = progress,
            errorText = download?.error,
            onDismiss = { update = null },
            onDownload = {
                if (downloading) return@UpdateResultDialog
                if (info.latest.apkUrl == null) {
                    if (UpdateChecker.openPage(context, info.latest.pageUrl)) update = null
                    else Notice.error("没有可以打开浏览器的应用")
                } else {
                    UpdatePrompt.startDownload(context, info.latest)
                }
            },
        )
    }

    // 下载完成：与全局提示一致，先问一句再装；全局已有弹窗时让位，避免叠加
    readyApk?.let {
        if (globalPrompt != null) return@let
        UpdateReadyDialog(
            version = update?.latest?.version.orEmpty(),
            onInstall = { UpdatePrompt.installDownloaded(context) },
            onDismiss = {
                UpdatePrompt.dismissDownload()
                update = null
            },
        )
    }
}

/** 「更新」区块：标题加粗在上、状态小字在下，右侧只保留必要开关，不再塞说明文字 */
@Composable
private fun UpdateSection(
    channelLabel: String,
    onPickChannel: () -> Unit,
    autoCheck: Boolean,
    onAutoCheck: (Boolean) -> Unit,
    checking: Boolean,
    onCheck: () -> Unit,
    hasLog: Boolean,
    onOpenLog: () -> Unit,
) {
    // 内边距交给每一行自己给（contentPadding = Zero）：行才能贴到卡片左右边界，
    // 与设置页的开关行按下时是同一个范围。
    SectionFrame("更新", contentPadding = PaddingValues(vertical = 0.dp)) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                // 整行可切换：与设置页开关行保持同一套交互，玻璃条任意位置都能开关；
                // Switch 只作视觉指示，onCheckedChange 置空，避免子控件与整行各切换一次。
                //
                // 用 glassToggleable 而不是原生 toggleable：后者的按压波纹是一块**直角**
                // 矩形，压在圆角玻璃条里就是用户反复提到的「白色细框 / 矩形阴影」。
                // 这里关掉波纹，改成同圆角的主题色淡片，按压反馈仍保留。
                Modifier
                    .fillMaxWidth()
                    .glassToggleable(value = autoCheck, onValueChange = onAutoCheck)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "启动时检查更新",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "每次冷启动自动检查一次",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(checked = autoCheck, onCheckedChange = null)
            }
            UpdateActionRow(
                title = "更新渠道",
                value = channelLabel,
                onClick = onPickChannel,
            )
            UpdateActionRow(
                title = "检查更新",
                // 下方只留版本号：原来那句「点击检查是否有新版本」既是废话，
                // 也把一行状态文字挤成两行，反而不像"状态"了
                value = if (checking) "正在检查…" else "当前版本 ${BuildConfig.VERSION_NAME}",
                onClick = onCheck,
            )
            UpdateActionRow(
                title = "更新日志",
                value = if (hasLog) "查看各版本更新内容" else "暂无更新日志",
                onClick = if (hasLog) onOpenLog else null,
            )
        }
    }
}

/** 整行可点：粗体标题在上，小字状态在下；没有右侧文字和箭头 */
@Composable
private fun UpdateActionRow(
    title: String,
    value: String,
    onClick: (() -> Unit)?,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    // 与开关行同一套：关掉矩形波纹，改成同圆角的按压淡片
                    Modifier.glassPressable(onClick = onClick)
                } else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            // 统一换行规则（见 TextWrap.kt）
            text = wrapText(value),
            style = MaterialTheme.typography.labelSmall.copy(lineBreak = WrapLineBreak),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 应用图标徽章：与桌面自适应图标完全同源——同一份矢量前景 + 同一套深色渐变底。
 *
 * 不能用 painterResource(R.mipmap.ic_launcher)：那是 adaptive-icon XML，
 * Compose 的 painterResource 只支持矢量与 PNG/WebP，加载 XML 会在进入
 * 「更多 / 关于」页时抛 IllegalArgumentException 直接闪退。
 */
@Composable
fun AppIconBadge(
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    // 桌面自适应图标只显示 108 视口中心的 72×72（1/1.5 缩放），
    // 这里把两层矢量按 1.5 倍画进徽章并裁切，可见图案与桌面图标完全一致。
    //
    // 必须用 requiredSize 而不是 size：size 会 constrain 到父级传入的
    // max 约束（Box 给子项的 max 就是自身边长），1.5 倍会被夹回 1.0 倍，
    // 实际画的是完整 108 视口 —— 盘径只占徽章 51%，比桌面小一大截。
    // requiredSize 不受父约束限制，超出部分交给外层 clip 裁掉。
    //
    // 底板保留，但 2026-12-10 用户定调去掉可见区内缘的收口渐变：
    // 底板只负责给蓝球一块不融进壁纸的底色，轮廓交给前景自带的接触暗环。
    // 收口层从 ic_launcher_background(_night).xml 中一并移除，桌面与徽章同源。
    // 底板同样读 ic_launcher_background.xml，不再手抄渐变：
    // background/foreground 都是普通 <vector>，painterResource 能直接加载
    // （只有 mipmap-anydpi-v26 的 adaptive-icon XML 不行）。
    //
    // 深色图标必须由代码显式选资源，不能靠资源限定符：
    // 限定符跟随的是「系统」深色模式，而本应用允许在设置里强制深色/浅色。
    // 系统浅色 + 应用强制深色时，按限定符取图仍会拿到浅色版，
    // 结果就是深色页面上摆了一块白板（真机复现过）。
    // 所以按 isDarkScheme()（读实际生效配色，已兼容强制开关与动态取色）选图。
    // 桌面图标没有代码参与，固定用浅色板：MIUI 桌面把图标位图缓存在桌面进程里，
    // 既不认系统深色变化，也不认覆盖安装，只有重启桌面或重启手机才重建。
    // 与其给一枚切了也不动的夜间图标，不如统一浅色，桌面始终是设计基准那版。
    //
    // 深浅由 isDarkScheme() 直接读实际生效配色，父页面不需要再传值。
    val dark = MaterialTheme.colorScheme.isDarkScheme()
    val (bgRes, fgRes) = if (dark) {
        R.drawable.ic_launcher_background_night to R.drawable.ic_launcher_foreground_night
    } else {
        R.drawable.ic_launcher_background to R.drawable.ic_launcher_foreground
    }
    val shape = RoundedCornerShape(size * 0.26f)
    Box(
        modifier
            .size(size)
            .shadow(
                elevation = 3.dp,
                shape = shape,
                clip = false,
                ambientColor = Color(0x30254A8C),
                spotColor = Color(0x30254A8C),
            )
            .clip(shape),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(bgRes),
            contentDescription = null,
            modifier = Modifier.requiredSize(size * 1.5f),
        )
        Image(
            painter = painterResource(fgRes),
            contentDescription = null,
            modifier = Modifier.requiredSize(size * 1.5f),
        )
    }
}


@Composable
private fun InfoCard(rows: List<Pair<String, String>>) {
    Column(
        Modifier
            .fillMaxWidth()
            .appGlassSurface(RoundedCornerShape(PageMetrics.CardRadius))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        rows.forEach { (label, value) ->
            Row(Modifier.fillMaxWidth()) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(76.dp),
                )
                Text(
                    // 项目地址等长文本同样按全站换行规则折行（见 TextWrap.kt）
                    text = wrapText(value),
                    style = MaterialTheme.typography.bodySmall.copy(lineBreak = WrapLineBreak),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun Section(title: String, body: String) {
    SectionFrame(title) {
        Text(
            body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 18.sp,
        )
    }
}

/** 关于页所有区块的统一外壳：小标题 + 22dp 圆角卡，标题与卡片的间距只在这里定义 */
@Composable
private fun SectionFrame(
    title: String,
    /**
     * 卡片内容的内边距。
     *
     * 纯文字区块需要左右 16dp；而「更新」区是整行可点的（与设置页同构），
     * 行必须能贴到卡片边界，否则按下去只有中间一段亮 —— 就是"关于的点击反馈
     * 比设置小一圈"的来源。这类区块传 [PaddingValues.Zero]，内边距由行自己给。
     */
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
        // 分区标题与设置页、本地页共用 SectionLabel：蓝竖条 + titleSmall
        SectionLabel(title)
        Spacer(Modifier.height(3.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .appGlassSurface(RoundedCornerShape(PageMetrics.CardRadius), clipContent = true)
                .padding(contentPadding),
            content = content,
        )
    }
}

/**
 * 开源许可全文。
 *
 * 许可文本放在 assets/licenses 下随安装包分发（Apache-2.0 / LGPL-2.1 / ISC 全文
 * 与组件归属清单），这里只是把它们读出来给用户看 —— 分发合规靠的是「包里确实带着
 * 这几份文本」，而不是页面上写一句组件名。
 *
 * 文本可能几十 KB，用 [produceState] 在 IO 上读一次并缓存；切换标签不再重读。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LicenseDialog(context: android.content.Context, onDismiss: () -> Unit) {
    val docs = remember {
        listOf(
            "组件声明" to "licenses/THIRD-PARTY.txt",
            "Apache-2.0" to "licenses/Apache-2.0.txt",
            "MIT" to "licenses/MIT.txt",
            "Bouncy Castle" to "licenses/BouncyCastle.txt",
            "LGPL-2.1" to "licenses/LGPL-2.1.txt",
            "ISC" to "licenses/libass-ISC.txt",
        )
    }
    // 四份文本一次读完并缓存：侧滑时不再重读文件，切换只是一次页面动画
    val texts by produceState(initialValue = emptyList<String>(), context) {
        value = withContext(Dispatchers.IO) {
            docs.map { (_, path) ->
                runCatching {
                    context.assets.open(path).bufferedReader().use { it.readText() }
                }.getOrDefault("许可文本读取失败，请从项目仓库查看。")
            }
        }
    }
    val pagerState = rememberPagerState(pageCount = { docs.size })
    val scope = rememberCoroutineScope()
    // 点标签时自增，驱动正文做一次淡入（拖拽翻页不走这条，仍跟手横移）
    var fadeTick by remember { mutableIntStateOf(0) }
    // 面板高度上限由宿主给：UpdateDialogs 里是 heightIn(max = windowHeight - 48dp)
    // 再整块 verticalScroll。以前 pager 与正文列写死 420dp，横屏窗口只剩 300 多 dp 时
    // 面板先被限高开始滚，里面还套一层 420dp 的滚动 —— 就是「弹窗里再套滚动、内容被裁」。
    // 现在按窗口高度算正文可用高度（180dp = 面板上限扣掉的 48dp + 标题/标签行/内边距约 132dp），
    // 不再写死；正文自己滚，外层就不会再滚。上下限都要收窄：
    // 下限太小正文没法读，上限太大竖屏会白占一大片。
    val windowHeight = with(LocalDensity.current) {
        LocalWindowInfo.current.containerSize.height.toDp()
    }
    val bodyMax = (windowHeight - 180.dp).coerceIn(120.dp, 560.dp)
    GlassPanelDialog(title = "开源许可", onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth()) {
            // 六个标签在系统字号放大后会溢出被面板裁掉，让这一行自己横向滚，
            // 而不是缩字或换行。
            //
            // 用 LazyRow 而不是 Row + horizontalScroll：后者只是能手动滑，
            // 左右拖正文翻页时标签行不会动，滑到后几页时当前标签一直藏在视野外
            // （用户 2026-12-21 反馈）。LazyListState 能在 currentPage 变化时把
            // 当前标签主动滚进来，手动滑这一行也照常。
            val tabListState = rememberLazyListState()
            LaunchedEffect(pagerState.currentPage) {
                tabListState.animateScrollToItem(pagerState.currentPage)
            }
            LazyRow(
                state = tabListState,
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(docs) { i, (label, _) ->
                    val on = i == pagerState.currentPage
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        color = if (on) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .background(
                                if (on) appGlass().tintSoft else Color.Transparent,
                                RoundedCornerShape(9.dp),
                            )
                            .clickable {
                                // **点标签不再 animateScrollToPage**（2026-12-06 按用户要求）。
                                // 原来会横向滑过一整屏正文，观感是"文字横着溜过去"。
                                // 现在改为：无位移跳到该页 + 正文淡入（fadeTick 驱动）。
                                scope.launch { pagerState.scrollToPage(i) }
                                fadeTick++
                            }
                            .padding(horizontal = 7.dp, vertical = 6.dp),
                    )
                }
            }
            // **点标签淡入、拖拽才翻页**（2026-12-06 按用户要求改）。
            //
            // 原来是纯 HorizontalPager + animateScrollToPage：点标签会让整屏正文
            // 横向滑过（"文字横着溜过去"），观感不够利落。
            // 现在：点标签用 scrollToPage 无位移定位（由上面的标签点击触发），
            // 再由 pager 内部的淡入负责过渡；左右拖仍然跟手翻页 —— 那本来就是
            // "滑动"该有的样子，不需要改。
            HorizontalPager(
                state = pagerState,
                // 高度由窗口决定（heightIn 的上限来自上面的 bodyMax），不再写死 420dp：
                // 横屏时正文跟着窗口一起变矮，不会出现「外层限高滚动 + 内层 420dp 滚动」
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = bodyMax),
            ) { page ->
                // 点标签（fadeTick 变化）时做一次淡入：alpha 从 0 回到 1。
                // 拖拽翻页时 fadeTick 不变，走 pager 自己的横移，不被这里干扰。
                val fade = remember(fadeTick) { Animatable(if (fadeTick == 0) 1f else 0f) }
                LaunchedEffect(fadeTick) {
                    if (fadeTick > 0) {
                        fade.animateTo(1f, tween(durationMillis = 160))
                    }
                }
                val alpha = fade.value
                Column(
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        rememberLicenseText(texts.getOrElse(page) { "正在读取…" }),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        // 等宽：许可文本里有大量缩进与条款编号，比例字体读起来会散
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 17.sp,
                        modifier = Modifier.alpha(alpha),
                    )
                }
            }
        }
    }
}

/**
 * 只整理显示格式，不改 assets 里的许可全文：
 * 去掉整行分隔符、去掉行尾空格、公共缩进与连续空行收成一条。
 * 条款文字一个字不动，分发合规仍以包内原文为准。
 */
/** 组件条目标题：`1. AndroidX / Jetpack …` */
private val LicenseComponentHeading = Regex("""^\d+\.\s+\S""")

/** 组件内的子标题：`使用方式与合规说明：` 这种整行短句，末尾是冒号 */
private val LicenseSubHeading = Regex("""^[^：\s][^：]{0,24}：$""")

/**
 * 组装弹窗里显示的许可文本。
 *
 * 纯文本一行到底时，组件名和它的「版本 / 许可 / 版权」几行长得一样，扫读时分不清
 * 哪一行是新组件的开始 —— 这是「看着很乱」的主要原因。这里只给**结构**加权重：
 * 组件编号行和子标题行用正文色 + 半粗，其余保持次级色，条款文字一个字不动。
 */
@androidx.compose.runtime.Composable
private fun rememberLicenseText(raw: String): AnnotatedString {
    val headingColor = MaterialTheme.colorScheme.onSurface
    return androidx.compose.runtime.remember(raw, headingColor) {
        val body = formatLicenseText(raw)
        buildAnnotatedString {
            body.lineSequence().forEachIndexed { index, line ->
                if (index > 0) append('\n')
                val isHeading = LicenseComponentHeading.containsMatchIn(line) ||
                    LicenseSubHeading.matches(line.trim())
                if (isHeading) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = headingColor)) {
                        append(line)
                    }
                } else {
                    append(line)
                }
            }
        }
    }
}

private fun formatLicenseText(raw: String): String {
    val lines = raw.lineSequence().map { it.trimEnd() }.toList()
    // 法律条文整段右移时统一左移，避免左边缘留一大片空白；结构化声明（组件清单）
    // 本身从第 0 列起，common 为 0，逐级缩进原样保留。
    val indents = lines.filter { it.isNotBlank() }
        .map { it.indexOfFirst { c -> !c.isWhitespace() } }
    val common = indents.minOrNull()?.takeIf { it in 1..8 } ?: 0
    val out = StringBuilder()
    var blanks = 0
    lines.forEach { line ->
        val text = if (line.isBlank()) "" else line.drop(common)
        val t = text.trim()
        // 分隔线（----- / ===== / *****）不直接显示：等宽字体下就是一条扎眼的横杠。
        // 但它标的是「这里换了一个组件 / 换了一节」，直接删掉会让编号条目连成一片，
        // 正是用户说的「看着很乱」。折成一个空行，边界保留、噪音去掉。
        val isRule = t.length >= 6 && t.all { it == '-' || it == '=' || it == '*' }
        if (isRule) {
            if (blanks == 0) out.append('\n')
            blanks = 1
        } else if (text.isBlank()) {
            if (blanks == 0) out.append('\n')
            blanks++
        } else {
            blanks = 0
            out.append(text).append('\n')
        }
    }
    return out.toString().trim()
}
