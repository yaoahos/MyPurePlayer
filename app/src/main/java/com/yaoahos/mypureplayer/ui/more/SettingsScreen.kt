package com.yaoahos.mypureplayer.ui.more

import android.os.Build

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.ACCENT_ADJUST_MAX
import com.yaoahos.mypureplayer.data.ACCENT_ADJUST_MIN
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.AppStorage
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.IssueText
import com.yaoahos.mypureplayer.data.PlayModes
import com.yaoahos.mypureplayer.data.VaultRepo
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.components.glassToggleable
import com.yaoahos.mypureplayer.ui.components.GlassChoiceDialog
import com.yaoahos.mypureplayer.ui.components.GlassChoiceRow
import com.yaoahos.mypureplayer.ui.components.ChoiceItemGap
import com.yaoahos.mypureplayer.ui.components.ChoiceNoteGap
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.ui.theme.ThemePalette
import com.yaoahos.mypureplayer.ui.theme.adjustAccentColor
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.SectionLabel
import com.yaoahos.mypureplayer.ui.components.appGlassSurface
import com.yaoahos.mypureplayer.ui.components.appGlass
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.theme.DynamicColorStatus
import com.yaoahos.mypureplayer.ui.theme.ThemeRuntime
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(navController: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scanSelection = LocalScanSelection.current
    // 保留 null：见下方 if —— 真实设置还没读到时不能先画默认值，
    // 否则「硬件解码」这种被用户改过的开关会从默认位置滑到真实位置。
    val settingsState by Graph.settings.settings.collectAsStateWithLifecycle(
        initialValue = Graph.settings.currentOrNull(),
    )
    val settings = settingsState ?: AppSettings()
    // 保险箱保存方式移到了本页的「存储」分区；冷启动直接进设置页时也要读磁盘配置，
    // 否则会内存里的默认值当成用户当前设定来显示，切换的门禁判断也会用错。
    val vaultEntries by Graph.vault.entries.collectAsStateWithLifecycle()
    val vaultConfig by Graph.vault.config.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { Graph.vault.load() }
    var playModeDialog by remember { mutableStateOf(false) }
    var trashDaysDialog by remember { mutableStateOf(false) }
    var vaultModeDialog by remember { mutableStateOf(false) }
    var newBadgeDialog by remember { mutableStateOf(false) }

    Scaffold(
        // 透明容器：背景由根部的常驻玻璃层统一绘制，内部页面与底栏页共用同一张底
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        // 页面级不透明背景：转场时遮住下面那一页，避免残影
        modifier = Modifier.fillMaxSize().glassPageBackground(),
        topBar = {
            // 与底栏页共用同一个标题栏：字号、副标题、返回键位置全部一致，
            // 否则从「更多」点进来时标题会从 16dp 跳到 64dp、高度也矮一截
            PageTopBar(
                title = "设置",
                subtitle = "外观、显示、播放、存储",
                onBack = { navController.popBackStack() },
            )
        },
    ) { padding ->
        if (settingsState == null) {
            // 只在冷启动后立刻冲进设置页的极短窗口里出现（正常路径从「更多」点进来，
            // 启动预热早已完成）。画几张空卡片而不是先渲染控件：宁可晚一帧出内容，
            // 也不要让开关/选中环先按默认值画一遍再滑过去。
            SettingsLoading(Modifier.padding(padding))
        } else {
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                // 与列表页首行统一：顶栏与第一个分组标题之间留 ContentTopGap。
                .padding(top = com.yaoahos.mypureplayer.ui.components.PageMetrics.ContentTopGap)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsGroup("外观") {
                // 标题写「主题模式」而不是「深色模式」：这一排有三个选项，深色只是其中之一。
                // 外层分组已叫「外观」，这里不再重复用「外观模式」。
                Text(
                    "主题模式",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(start = 16.dp, top = 14.dp),
                )
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val glass = appGlass()
                    listOf(0 to "跟随系统", 1 to "浅色", 2 to "深色").forEach { (value, label) ->
                        // 选中态：主题色薄纱 + 强调色文字，不加对勾（三个短标签内放图标会挤）。
                        // 原来用 M3 FilterChip，选中是一块灰蓝实心胶囊，和下面主题色的
                        // 描边圆点、播放顺序的玻璃选项条都不是一种材料（用户反馈不一致）。
                        val selected = settings.darkMode == value
                        val shape = RoundedCornerShape(14.dp)
                        Row(
                            Modifier
                                .weight(1f)
                                .appGlassSurface(shape, tinted = selected)
                                .glassPressable(
                                    role = Role.RadioButton,
                                    radius = 14.dp,
                                    onClickLabel = label,
                                ) {
                                    if (!selected) scope.launchUi { Graph.settings.setDarkMode(value) }
                                }
                                .padding(vertical = 10.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (selected) glass.accent else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                // 固定配色：手动挑的色相，玻璃层次可以按套校准。
                // 动态取色开着时色点变淡（表示当前不生效），但点一下就切回固定配色 ——
                // 比"先去下面关开关、再回来挑颜色"少一步
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "主题色",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = when {
                            !settings.dynamicColor -> ThemePalette.fromKey(settings.themePalette).label
                            // 动态取色开了但没生效时，这里必须说实话：
                            // 否则用户看到"跟随壁纸"而界面还是靛蓝，会以为开关坏了
                            ThemeRuntime.dynamicStatus == DynamicColorStatus.ACTIVE ||
                                ThemeRuntime.dynamicStatus == DynamicColorStatus.PENDING -> "跟随壁纸"
                            else -> "未生效 · ${ThemePalette.fromKey(settings.themePalette).label}"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (
                            settings.dynamicColor &&
                            ThemeRuntime.dynamicStatus != DynamicColorStatus.ACTIVE &&
                            ThemeRuntime.dynamicStatus != DynamicColorStatus.PENDING &&
                            ThemeRuntime.dynamicStatus != DynamicColorStatus.OFF
                        ) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                PalettePicker(
                    selected = ThemePalette.fromKey(settings.themePalette),
                    dimmed = settings.dynamicColor,
                    onSelect = {
                        scope.launchUi {
                            Graph.settings.setThemePalette(it.key)
                            // 选了固定配色就关掉动态取色，否则选了没反应
                            if (settings.dynamicColor) Graph.settings.setDynamicColor(false)
                        }
                    },
                )
                SettingsSwitchRow(
                    title = "动态取色",
                    subtitle = "从壁纸提取主题色，覆盖上方配色",
                    checked = settings.dynamicColor,
                    onCheckedChange = { scope.launchUi { Graph.settings.setDynamicColor(it) } },
                )
                // 开了但没生效时说清原因，并且明确"现在用的是哪套配色" ——
                // 静默回落到自选色会让人以为开关坏了
                if (settings.dynamicColor) {
                    val status = ThemeRuntime.dynamicStatus
                    if (status == DynamicColorStatus.UNSUPPORTED || status == DynamicColorStatus.LOW_CHROMA) {
                        val paletteLabel = ThemeRuntime.fallbackPalette.label
                        DynamicColorHint(
                            text = when (status) {
                                DynamicColorStatus.UNSUPPORTED ->
                                    "系统不支持取色（需 Android 12），已沿用「$paletteLabel」。"
                                else ->
                                    "这张壁纸取不出主色，已沿用「$paletteLabel」。换张有颜色的壁纸即可。"
                            },
                        )
                    }
                }
                // 主题色调节放在动态取色下方：动态取色决定用哪套原色，
                // 这里只在这套原色上做亮度/饱和度微调，页面底色不参与。
                SettingsSwitchRow(
                    title = "主题色调节",
                    subtitle = "调节强调色深浅，不改变页面底色",
                    checked = settings.accentAdjustEnabled,
                    onCheckedChange = {
                        scope.launchUi { Graph.settings.setAccentAdjustEnabled(it) }
                    },
                )
                if (settings.accentAdjustEnabled) {
                    AccentAdjustControls(
                        saturation = settings.accentSaturation,
                        brightness = settings.accentBrightness,
                        onSaturation = {
                            scope.launchUi { Graph.settings.setAccentSaturation(it) }
                        },
                        onBrightness = {
                            scope.launchUi { Graph.settings.setAccentBrightness(it) }
                        },
                    )
                }
            }

            SettingsGroup("显示") {
                // 排列与排序的作用范围：属浏览展示行为，归入「显示」。
                // 关闭后每个层级（本地首页/文件夹、SMB 各目录）各自独立；
                // 重新开启时按用户要求先把所有页面的排列与排序重置为默认，再统一生效。
                SettingsSwitchRow(
                    title = "排列与排序应用到所有层级",
                    subtitle = "统一应用到所有层级",
                    checked = settings.layoutAllLevels,
                    onCheckedChange = { on ->
                        scope.launchUi {
                            Graph.settings.setLayoutAllLevels(on)
                            if (on) {
                                Graph.levelLayouts.clearAll()
                                Notice.success("已重置所有排列与排序")
                            } else {
                                Notice.success("排列与排序仅对当前层级生效")
                            }
                        }
                    },
                )
                SettingsSwitchRow(
                    title = "缩略图",
                    subtitle = "关闭后不再生成，本地只用系统缩略图",
                    checked = settings.thumbnails,
                    onCheckedChange = { on ->
                        scope.launchUi {
                            Graph.settings.setThumbnails(on)
                            if (on) {
                                Thumbnails.enableAll()
                                Notice.success("已开启缩略图")
                            } else {
                                Thumbnails.disableAll(context)
                                Notice.success("已关闭缩略图")
                            }
                        }
                    },
                )
                SettingsSwitchRow(
                    title = "显示 .nomedia 忽略的视频",
                    subtitle = "显示被 .nomedia 忽略的视频",
                    checked = settings.showNomediaVideos,
                    onCheckedChange = {
                        scope.launchUi {
                            Graph.settings.setShowNomediaVideos(it)
                            if (it && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                                !android.os.Environment.isExternalStorageManager()
                            ) {
                                Notice.warn("需文件访问权限才能显示隐藏内容")
                            }
                            Graph.local.scan(silent = true)
                        }
                    },
                )
                SettingsSwitchRow(
                    title = "显示 . 开头隐藏的视频",
                    subtitle = "包含以「.」开头的文件",
                    checked = settings.showDotHiddenVideos,
                    onCheckedChange = {
                        scope.launchUi {
                            Graph.settings.setShowDotHiddenVideos(it)
                            if (it && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                                !android.os.Environment.isExternalStorageManager()
                            ) {
                                Notice.warn("需文件访问权限才能显示隐藏内容")
                            }
                            Graph.local.scan(silent = true)
                        }
                    },
                )
                SettingsSwitchRow(
                    title = "指定扫描范围",
                    subtitle = "仅扫描所选项目；未选时本地视频展示为空",
                    checked = settings.scanSelectedFolders,
                    onCheckedChange = {
                        scope.launchUi {
                            Graph.settings.setScanSelectedFolders(it)
                            Graph.local.scan(silent = true)
                        }
                    },
                )
                if (settings.scanSelectedFolders) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .glassPressable(onClick = {
                                scanSelection.ready = false
                                navController.navigateOnce(Routes.scanFolders())
                            })
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("选择扫描内容", style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(3.dp))
                            val count = settings.scanFolderPaths.size + settings.scanVideoPaths.size
                            Text(
                                if (count == 0) "未选择" else "已选 $count 项",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            SettingsGroup("播放") {
                // 播放顺序放在「自动加载同名字幕」上方：它是整组播放行为的入口，
                // 先决定怎么播，再决定字幕/解码这些播的时候怎么呈现。
                Row(
                    Modifier
                        .fillMaxWidth()
                        .glassPressable(onClick = { playModeDialog = true })
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "播放顺序",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "${PlayModes.label(settings.playMode)}：${PlayModes.description(settings.playMode)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // 副标题只写「关闭时」的表现，开启时的行为由标题本身表达
                // （2026-12-12 用户定调：简化，不再解释返回到哪里）。
                //
                // 之前写过「返回上一页」，会误导：实际返回的位置取决于从哪儿进的播放页
                // （文件夹 / 播放列表 / 保险箱都各自回各自的地方），并不是固定的「上一页」。
                // 现在把开启侧整句去掉，既不再有歧义，也更短。
                SettingsSwitchRow(
                    title = "播完退出播放界面",
                    subtitle = "关闭时播完停在最后一帧",
                    checked = settings.exitPlayerWhenDone,
                    onCheckedChange = { scope.launchUi { Graph.settings.setExitPlayerWhenDone(it) } },
                )
                SettingsSwitchRow(
                    title = "自动加载同名字幕",
                    subtitle = "播放时自动匹配",
                    checked = settings.autoLoadSubtitle,
                    onCheckedChange = { scope.launchUi { Graph.settings.setAutoLoadSubtitle(it) } },
                )
                SettingsSwitchRow(
                    title = "硬件解码",
                    subtitle = "关闭后改用软件解码",
                    checked = settings.hardwareDecode,
                    onCheckedChange = { scope.launchUi { Graph.settings.setHardwareDecode(it) } },
                )
                SettingsSwitchRow(
                    title = "记忆播放进度",
                    subtitle = "从上次位置继续播放",
                    checked = settings.resumePlayback,
                    onCheckedChange = { scope.launchUi { Graph.settings.setResumePlayback(it) } },
                )
                // 无痕放在「记忆播放进度」下方：两者都是「记不记」的事，挨着读得通
                SettingsSwitchRow(
                    title = "无痕播放",
                    subtitle = "不记录新的观看记录",
                    checked = settings.incognito,
                    onCheckedChange = {
                        scope.launchUi { Graph.settings.setIncognito(it) }
                        Notice.success(if (it) "已开启无痕播放" else "已关闭无痕播放")
                    },
                )
                SettingsSwitchRow(
                    title = "回到桌面时开启小窗",
                    subtitle = "回到桌面时自动进入小窗",
                    checked = settings.pipOnHome,
                    onCheckedChange = { scope.launchUi { Graph.settings.setPipOnHome(it) } },
                )
                SettingsSwitchRow(
                    title = "跟随视频方向自动转屏",
                    subtitle = "关闭后不随视频自动转屏",
                    checked = settings.followVideoOrientation,
                    onCheckedChange = { scope.launchUi { Graph.settings.setFollowVideoOrientation(it) } },
                )
                // 横屏视频默认允许 180° 翻转：手机倒过来画面跟着转正，躺床上看不用把手机翻回去。
                // 与「跟随视频方向自动转屏」完全独立：后者管「是否按视频宽高比自动切横/竖」，
                // 前者管「已经处于横屏时是否允许 180° 翻转」（含手动横屏的场景），互不依赖。
                SettingsSwitchRow(
                    title = "横屏时允许翻转",
                    subtitle = "关闭后不翻转横屏方向",
                    checked = settings.landscapeFlip,
                    onCheckedChange = { scope.launchUi { Graph.settings.setLandscapeFlip(it) } },
                )
            }

            SettingsGroup("存储") {
                SettingsSwitchRow(
                    title = "回收站自动清理",
                    subtitle = "超过天数按最旧开始清理",
                    checked = settings.trashAutoClean,
                    onCheckedChange = { scope.launchUi { Graph.settings.setTrashAutoClean(it) } },
                )
                // 天数只在开关打开时露出：关着的时候它没有任何作用，摆在那里只会让人以为还在清理
                if (settings.trashAutoClean) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .glassPressable(onClick = { trashDaysDialog = true })
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("保留天数", style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(3.dp))
                            Text(
                                "删除超过 ${settings.trashRetentionDays} 天的视频",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        // 纯值标签不留空格：与回收站角标「30天」保持同一口径。
                        // 整句文案（下方「删除超过 N 天的视频」）仍按项目一贯的数字中文混排加空格。
                        Text(
                            "${settings.trashRetentionDays}天",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                // 紧跟「保留天数」：两项都是「存多久 / 怎么存」的选择，放在同一「存储」分区。
                Row(
                    Modifier
                        .fillMaxWidth()
                        .glassPressable(onClick = { vaultModeDialog = true })
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("保险箱保存方式", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            if (vaultConfig.mode == VaultRepo.MODE_HIDDEN)
                                "改名隐藏，移入移出更快"
                            else "加密存储，移入移出较慢",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (vaultConfig.mode == VaultRepo.MODE_HIDDEN) "隐藏" else "加密",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .glassPressable(onClick = { navController.navigateOnce(Routes.STORAGE) })
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "存储占用",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            // 明细与当前大小都在独立页面里看，这里只说明包含哪些内容
                            "缩略图缓存、其它缓存、日志，以及回收站与保险箱",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // 「新」是列表卡片上的标记，属于数据清理而不是播放行为，放在存储区更贴合
                // 用户找它的路径。点进去给两个方向的选择：全部恢复 / 全部清除 ——
                // 只给「清除」时，想重新看到角标只能删应用数据（用户明确要求过要能选）。
                Row(
                    Modifier
                        .fillMaxWidth()
                        .glassPressable { newBadgeDialog = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "重置标识",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "全部标记为新，或清除全部标记",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            SettingsGroup("备份与恢复") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .glassPressable(onClick = { navController.navigateOnce(Routes.BACKUP) })
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "配置备份",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "存到本机或 WebDAV，按设备自动备份",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
        }
    }

    if (playModeDialog) {
        GlassChoiceDialog(title = "播放顺序", onDismiss = { playModeDialog = false }) {
            listOf(
                PlayModes.NO_AUTO to Icons.Rounded.Pause,
                PlayModes.SEQUENCE to Icons.Rounded.SkipNext,
                PlayModes.LOOP_ALL to Icons.Rounded.Repeat,
                PlayModes.LOOP_ONE to Icons.Rounded.RepeatOne,
                PlayModes.SHUFFLE to Icons.Rounded.Shuffle,
            ).forEach { (mode, icon) ->
                GlassChoiceRow(
                    icon = icon,
                    title = PlayModes.label(mode),
                    subtitle = PlayModes.description(mode),
                    selected = settings.playMode == mode,
                    onClick = {
                        playModeDialog = false
                        if (settings.playMode != mode) {
                            scope.launchUi { Graph.settings.setPlayMode(mode) }
                            Notice.success("已设为${PlayModes.label(mode)}")
                        }
                    },
                )
                Spacer(Modifier.height(ChoiceItemGap))
            }
        }
    }

    // 保留天数只给三档：自定义天数对用户没有实际意义，还会让「超过多少天」的提示变得不确定。
    // 三档属于互斥单选，与「播放顺序」完全同类，因此复用同一套玻璃选项弹窗，
    // 而不是再手搓一个只有文字行的 AlertDialog。
    if (trashDaysDialog) {
        GlassChoiceDialog(title = "回收站保留天数", onDismiss = { trashDaysDialog = false }) {
            listOf(
                30 to "空间紧张时优先清理",
                60 to "兼顾空间与回看",
                90 to "尽量多留一段时间",
            ).forEach { (days, hint) ->
                GlassChoiceRow(
                    icon = Icons.Rounded.DeleteSweep,
                    title = "${days}天",
                    subtitle = hint,
                    selected = settings.trashRetentionDays == days,
                    onClick = {
                        trashDaysDialog = false
                        if (settings.trashRetentionDays != days) {
                            scope.launchUi { Graph.settings.setTrashRetentionDays(days) }
                            Notice.success("保留天数已设为 $days 天")
                        }
                    },
                )
                Spacer(Modifier.height(ChoiceItemGap))
            }
        }
    }

    // 与「保留天数」同一套单选弹窗。切换只决定之后加入的视频怎么写，
    // 已有文件按自己的文件名判断格式，所以非空时整体灰化，不做"顺手迁移"。
    if (vaultModeDialog) {
        val canSwitch = vaultEntries.isEmpty()
        GlassChoiceDialog(title = "保险箱保存方式", onDismiss = { vaultModeDialog = false }) {
            Text(
                "两种方式均需密码进入保险箱，区别只在文件本身：",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = ChoiceNoteGap),
            )
            // 顺序与默认值一致：默认是「隐藏保存」，所以它排第一。
            // 用户打开面板第一眼看到的就是当前生效的那一项，不用逐行对照。
            GlassChoiceRow(
                icon = Icons.Rounded.VisibilityOff,
                title = "隐藏保存",
                subtitle = "仅混淆文件名，移入移出更快",
                selected = vaultConfig.mode == VaultRepo.MODE_HIDDEN,
                enabled = canSwitch,
                onClick = {
                    vaultModeDialog = false
                    if (vaultConfig.mode != VaultRepo.MODE_HIDDEN) {
                        scope.launchUi {
                            Graph.vault.setMode(VaultRepo.MODE_HIDDEN).fold(
                                onSuccess = { Notice.success("已设为隐藏保存") },
                                onFailure = { Notice.error(IssueText.reason(it, "切换失败")) },
                            )
                        }
                    }
                },
            )
            Spacer(Modifier.height(ChoiceItemGap))
            GlassChoiceRow(
                icon = Icons.Rounded.Lock,
                title = "加密保存",
                subtitle = "加密改写内容，移入移出较慢",
                selected = vaultConfig.mode != VaultRepo.MODE_HIDDEN,
                enabled = canSwitch,
                onClick = {
                    vaultModeDialog = false
                    if (vaultConfig.mode != VaultRepo.MODE_ENCRYPT) {
                        scope.launchUi {
                            Graph.vault.setMode(VaultRepo.MODE_ENCRYPT).fold(
                                onSuccess = { Notice.success("已设为加密保存") },
                                onFailure = { Notice.error(IssueText.reason(it, "切换失败")) },
                            )
                        }
                    }
                },
            )
            if (!canSwitch) {
                Spacer(Modifier.height(ChoiceItemGap))
                Text(
                    "保险箱非空，无法切换。请先移出全部视频。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }

    // 「新」标识的重置是**双向**的：既能全部恢复，也能全部清除。
    // 只给「清除」时，想重新看到角标（换手机、导进一批旧片）只能清应用数据。
    //
    // 两个选项都是**动作**，不画选中态：原来按当前值打勾，默认是「已清除」时
    // 「清除全部标识」就带着高亮，读起来像"默认选中了这一项"，其实是"现在就是清除状态"。
    // 说明只留标题下一行当前状态，选项不再各带一段解释（用户要求：一行说完）。
    if (newBadgeDialog) {
        GlassChoiceDialog(title = "重置标识", onDismiss = { newBadgeDialog = false }) {
            Text(
                when (settings.newBadgeSince) {
                    com.yaoahos.mypureplayer.data.NewBadge.ALL_NEW -> "当前：所有视频都带标记"
                    com.yaoahos.mypureplayer.data.NewBadge.NONE -> "当前：没有标记"
                    else -> "当前：仅新增的视频带标记"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // 与标题、选项卡片同一条左缘：原来加了 6dp 起始缩进，
                // 一行说明比上下都向右探出半个字，读起来像错位。
                modifier = Modifier.padding(bottom = ChoiceNoteGap),
            )
            GlassChoiceRow(
                icon = Icons.Rounded.Restore,
                title = "全部标记为新",
                subtitle = "全部标记为新",
                onClick = {
                    newBadgeDialog = false
                    scope.launchUi {
                        Graph.settings.setNewBadgeSince(com.yaoahos.mypureplayer.data.NewBadge.ALL_NEW)
                        Notice.success("已全部标记为新")
                    }
                },
            )
            Spacer(Modifier.height(ChoiceItemGap))
            GlassChoiceRow(
                icon = Icons.Rounded.DeleteSweep,
                title = "清除全部标识",
                subtitle = "清除全部标记",
                onClick = {
                    newBadgeDialog = false
                    scope.launchUi {
                        Graph.settings.setNewBadgeSince(com.yaoahos.mypureplayer.data.NewBadge.NONE)
                        Notice.success("已清除全部标识")
                    }
                },
            )
        }
    }

}

@Composable
private fun SettingsLoading(modifier: Modifier = Modifier) {
    // 只铺卡片底、不画任何控件：这是「设置还没读到」的占位，不是骨架屏。
    // 占位时间通常不到一帧（启动预热已经在跑），所以不必做灰条动画。
    Column(
        modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(232.dp, 264.dp, 190.dp).forEach { h ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .height(h)
                    .appGlassSurface(RoundedCornerShape(PageMetrics.CardRadius)),
            ) {}
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        // 分区标题与本地页「文件夹 / 视频」同一套写法（蓝竖条 + titleSmall），
        // 不再是"彩色小字"这种第二套样式
        SectionLabel(title)
        Column(
            Modifier
                .fillMaxWidth()
                .appGlassSurface(RoundedCornerShape(PageMetrics.CardRadius), clipContent = true),
        ) { content() }
    }
}

/**
 * 动态取色没有生效时的原因说明。
 *
 * 放在开关正下方、用同一块卡片的 tintSoft 底色，读起来是"这一项的状态"而不是全局警告；
 * 文案必须同时回答两件事：为什么没生效、现在实际用的是哪套颜色。
 */
@Composable
private fun DynamicColorHint(text: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp)
            .background(appGlass().tintSoft, RoundedCornerShape(PageMetrics.IconTileRadius))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            Icons.Rounded.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(15.dp),
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        // 整行 toggleable：点文字也能切换，Switch 的 onCheckedChange 置空避免双重焦点。
        // 走 glassToggleable：原生 toggleable 的按压波纹是直角矩形，在圆角玻璃卡里会
        // 露出一块方形高亮/白框，改为同圆角的淡色按压片。
        Modifier
            .fillMaxWidth()
            .glassToggleable(value = checked, onValueChange = onCheckedChange)
            .padding(horizontal = 16.dp, vertical = 12.dp),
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
        Spacer(Modifier.size(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * 主题色调节：预览块 + 两个倍率滑块。
 *
 * 预览用的是 ThemeRuntime.rawPrimary（动态取色生效时就是壁纸主色），
 * 与 Theme.kt 里套到界面上的调节结果同源；关掉开关时倍率不生效。
 */
@Composable
private fun AccentAdjustControls(
    saturation: Float,
    brightness: Float,
    onSaturation: (Float) -> Unit,
    onBrightness: (Float) -> Unit,
) {
    // 拖动必须用本地即时值：原来 Slider 的 value 直接读 settings 的 DataStore 回读，
    // 每次 onValueChange 都 launch 一次写盘，回读比手指慢一步，连续拖动时旧值把滑块
    // 拉回去 —— 就是"不灵敏、有时不动"。现在拖动只改本地 state，松手才写盘一次；
    // 外部值（配置恢复）变化时再把本地值同步回来。
    var satDraft by remember { mutableFloatStateOf(saturation) }
    var briDraft by remember { mutableFloatStateOf(brightness) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(saturation) { if (!dragging) satDraft = saturation }
    LaunchedEffect(brightness) { if (!dragging) briDraft = brightness }

    val base = if (ThemeRuntime.rawPrimary != Color.Unspecified) {
        ThemeRuntime.rawPrimary
    } else {
        MaterialTheme.colorScheme.primary
    }
    // 预览也用草稿值：拖动当场看到颜色变化，不等写盘回读（与 MyFileBox 一致）。
    val preview = adjustAccentColor(base, satDraft, briDraft)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("预览", style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.size(12.dp))
        Box(
            Modifier
                .size(28.dp)
                .background(preview, RoundedCornerShape(8.dp)),
        )
    }
    AccentAdjustSlider(
        label = "饱和度",
        value = satDraft,
        onValueChange = { satDraft = it; dragging = true },
        onValueChangeFinished = {
            dragging = false
            onSaturation(satDraft)
        },
    )
    AccentAdjustSlider(
        label = "亮度",
        value = briDraft,
        onValueChange = { briDraft = it; dragging = true },
        onValueChangeFinished = {
            dragging = false
            onBrightness(briDraft)
        },
    )
    Spacer(Modifier.height(6.dp))
}

/**
 * 主题色调节滑块。
 *
 * 用原生 M3 Slider：无障碍语义、键盘/滚轮与触摸边缘情况由官方维护。
 * 热区只在 thumb 附近是 Material3 的既定行为，此处不做自绘替代。
 */
@Composable
private fun AccentAdjustSlider(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.width(48.dp),
        )
        // M3 Slider 默认取 colorScheme.primary，正好就是调节后的主题色，
        // 不需要另写一套颜色参数；轨道与滑块都在同一色族。
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = ACCENT_ADJUST_MIN..ACCENT_ADJUST_MAX,
            modifier = Modifier.weight(1f),
        )
        Text(
            "${Math.round(value * 100)}%",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(42.dp),
        )
    }
}

/**
 * 主题色选择器：一排色点 + 当前配色名。
 *
 * 用色点而不是文字 Chip：颜色本身就是信息，一排中文名反而要读。
 * 选中项外面加一圈同色描边（不是白圈），在浅色卡片上也看得出选的是哪个。
 */
@Composable
private fun PalettePicker(
    selected: ThemePalette,
    dimmed: Boolean,
    onSelect: (ThemePalette) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            // 7 个色点在窄屏上按 34dp + 间距会超出可用宽度，Row 会把最后一个 Box
            // 横向压扁成椭圆（实测 114×128，其余是 98×98 正圆）。加横向滚动兜底，
            // 让每个色点拿满自己的宽度；正常宽度下不会滚动，窄屏也能完整选到最后一个。
            .horizontalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ThemePalette.entries.forEach { palette ->
            val isSelected = palette == selected && !dimmed
            // 外圈（选中环）+ 内点：圈与点同一个色相，但圈更淡 —— 选中时读作"被圈住的色点"，
            // 不像加了一个白底胶囊那么抢眼
            Box(
                modifier = Modifier
                    // size 在父级空间不足时会被压缩成椭圆；requiredSize 锁定正方形，
                    // 配合上面的 horizontalScroll，超出部分滚动而不是挤扁
                    .requiredSize(34.dp)
                    .clip(CircleShape)
                    .then(
                        if (isSelected) {
                            Modifier
                                .background(palette.seed.copy(alpha = 0.22f))
                                .border(1.5.dp, palette.seed, CircleShape)
                        } else {
                            Modifier
                        },
                    )
                    .glassPressable(
                        role = Role.RadioButton,
                        // 色点是 34dp 的正圆：圆角取一半，按压淡片才与色点同形
                        radius = 17.dp,
                        onClickLabel = palette.label,
                    ) { onSelect(palette) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .requiredSize(if (isSelected) 20.dp else 26.dp)
                        .background(
                            if (dimmed) palette.seed.copy(alpha = 0.30f) else palette.seed,
                            CircleShape,
                        ),
                )
            }
        }
    }
}
