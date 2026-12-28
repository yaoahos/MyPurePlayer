package com.yaoahos.mypureplayer.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.util.Base64
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import com.yaoahos.mypureplayer.R
import com.yaoahos.mypureplayer.playback.Playback
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import com.yaoahos.mypureplayer.ui.components.glassPageBackground
import com.yaoahos.mypureplayer.ui.components.isDarkScheme
import com.yaoahos.mypureplayer.ui.components.appGlassBar
import com.yaoahos.mypureplayer.ui.components.appGlassSurface
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.AppOverlayHost
import com.yaoahos.mypureplayer.ui.components.AppOverlayHostView
import com.yaoahos.mypureplayer.ui.components.LocalAppOverlayHost
import com.yaoahos.mypureplayer.ui.components.Notice
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlin.math.abs
import com.yaoahos.mypureplayer.ui.local.LocalScreen
import com.yaoahos.mypureplayer.ui.local.LocalFolderPickerScreen
import com.yaoahos.mypureplayer.ui.local.LocalPickerScreen
import com.yaoahos.mypureplayer.ui.more.AboutScreen
import com.yaoahos.mypureplayer.ui.more.BackupScreen
import com.yaoahos.mypureplayer.ui.more.HistoryScreen
import com.yaoahos.mypureplayer.ui.more.MoreScreen
import com.yaoahos.mypureplayer.ui.more.SettingsScreen
import com.yaoahos.mypureplayer.ui.more.StorageScreen
import com.yaoahos.mypureplayer.ui.more.ScanFoldersScreen
import com.yaoahos.mypureplayer.ui.more.StreamsScreen
import com.yaoahos.mypureplayer.ui.more.TrashScreen
import com.yaoahos.mypureplayer.ui.more.VaultScreen
import com.yaoahos.mypureplayer.ui.network.NetworkScreen
import com.yaoahos.mypureplayer.ui.network.SmbBrowserScreen
import com.yaoahos.mypureplayer.ui.play.PlaylistScreen
import com.yaoahos.mypureplayer.ui.play.PlaylistDetailScreen
import com.yaoahos.mypureplayer.ui.player.PlayerScreen

/**
 * 当前 NavHost 控制器：用 CompositionLocal 下发，而不是一路当参数传。
 *
 * 为什么必须这么绕：`NavHostController` 是一个没有稳定性标注的接口，Compose 编译期
 * 无法证明它"不会变"，于是**凡是把它当参数的 Composable 都不可跳过重组**。
 *
 * 而 AppRoot 在每次导航（进/出内层页面）时都会重组一次 —— 底栏页的一切都挂在
 * `AppShell(tab, navController)` 下面，参数不可跳过 ⇒ 整个壳层连同底下那张
 * "更多"页每进一次设置就要全量重跑一遍组合。实测代价很具体：七张玻璃卡片的取色、
 * 渐变 Brush、投影全部重建，绘制层当场作废，返回时头几帧 GPU 从 9ms 飙到 21ms，
 * 掉一帧 —— 用户说的"从设置、历史返回更多卡顿"就是这个。
 *
 * 改成 CompositionLocal 之后 AppShell 只剩 `tab` 一个参数（枚举，稳定），
 * 路由怎么变都不会再碰壳层，底下那张页面一次也不用重录。
 * 这里用 static 版本：值在整棵树的生命周期内不变，static 比 dynamic 读得更便宜。
 */
val LocalNavController = androidx.compose.runtime.staticCompositionLocalOf<NavHostController?> { null }

/**
 * 壳层当前是否应该"烘"成一张纹理（[androidx.compose.ui.graphics.CompositingStrategy.Offscreen]）。
 *
 * 为什么需要：Compose 每一帧都把**整窗**的绘制指令重放一遍，只有当某个节点是真正的离屏纹理时，
 * 它才会退化成"一次贴图"。转场时新旧两页同时在画，壳层那张"更多"页有 7 张玻璃卡片，
 * 逐帧重放光重录就要 6~8ms，直接顶穿 16.6ms 的预算。
 *
 * 为什么不能一直开着：离屏纹理意味着页面每次内容变化（滚动）都要整屏重烘一遍，
 * 底栏页的列表滚动会因此变重。所以只在**内层页面打开期间**和**转场期间**开 ——
 * 这两种状态下壳层本来就是静止的，烘一次可以用到底；转场结束回到标签页后保持不解烘，
 * 直到用户下一次按下（见 AppShell 里的 pointerInput）：静止时不重绘，留着不花钱，
 * 而那一刻的重建正好藏在"内容还没开始动"的帧里。
 *
 * 用 `MutableState` 下发而不是直接下发 Boolean：读值的地方在 `graphicsLayer {}` 里
 * （非组合作用域），读的是快照值，变化只会让这一个图层失效，不会牵连整棵子树重组 ——
 * 否则每次进/出设置都要把壳层连同页面重组一遍，又回到了当初那个坑。
 */
val LocalShellCached = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.MutableState<Boolean>> {
    androidx.compose.runtime.mutableStateOf(false)
}

/**
 * 壳层当前是否被"盖住"（转场进行中，或内层页面正开着）。
 *
 * 这个值只服务一件事：决定 [LocalShellCached] 那张离屏纹理**什么时候可以拆**。
 * 盖住期间壳层整块被上层页面遮住，拆纹理只会白白多烘一次全屏；而且覆盖层正在
 * 用这张纹理做合成，中途拆掉会让转场后半段退回逐帧重放。所以只有"确实回到
 * 标签页、且没有转场"时才允许释放。
 *
 * 下发方式仍是 static + MutableState：读它的地方在 `pointerInput` 的 await 循环里，
 * 写它的是 AppRoot 的协程，两者都不该牵连组合。
 */
val LocalShellCovered = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.MutableState<Boolean>> {
    androidx.compose.runtime.mutableStateOf(false)
}


/**
 * 需要隐藏壳层常驻底栏的页面集合（按标签页 route 记名）。
 *
 * 两个场景：本地页进入文件夹层级、任意标签页进入多选态。此刻页面自己会显示
 * 底部四宫格操作栏，壳层那条常驻底栏必须让位，否则两条底栏叠在一起。
 * 用 Set 而不是单个 Boolean：标签切换的 180ms 里新旧两页会同时存在，
 * 单个 Boolean 会被两页的 onDispose 互相覆盖成 false（底栏闪一下）。
 */
private val LocalShellBottomBarHidden = androidx.compose.runtime.staticCompositionLocalOf<
    androidx.compose.runtime.MutableState<Set<String>>,
> {
    androidx.compose.runtime.mutableStateOf(emptySet())
}

/** 页面声明「我这段时间要隐藏壳层底栏」；离开或状态恢复时自动撤销。 */
@Composable
fun HideShellBottomBar(hidden: Boolean) {
    val hiddenSet = LocalShellBottomBarHidden.current
    val key = androidx.compose.runtime.currentCompositeKeyHashCode.toString()
    DisposableEffect(key, hidden) {
        if (hidden) hiddenSet.value = hiddenSet.value + key
        else hiddenSet.value = hiddenSet.value - key
        onDispose { hiddenSet.value = hiddenSet.value - key }
    }
}

/**
 * 内层页面（走 NavHost 的那些）的统一根：铺一层不透明底色兜底，避免转场期透底。
 *
 * 为什么需要：转场那 300ms 里两层同时在画，有的页面根节点自带背景（玻璃渐变），
 * 有的没有（例如设置页主体就是个 LazyColumn）。透明部分会透出另一层的内容，
 * 看起来就是「残影」。这里每页统一垫一层不透明底，宿主层就不用猜谁需要兜底。
 *
 * 播放页**不要**用它：它的画面宿主是 SurfaceView，整屏盖住，垫底没有意义，
 * 仍走淡入淡出（见 AppNavHost 里的注释）。
 */
@Composable
private fun PageRoot(content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) { content() }
}

object Routes {
    const val LOCAL = "local"
    const val NETWORK = "network"
    const val PLAY = "play"
    const val MORE = "more"

    const val PLAYER = "player"
    const val SETTINGS = "settings"
    const val BACKUP = "backup"
    const val HISTORY = "history"
    const val ABOUT = "about"
    const val STREAMS = "streams"
    const val TRASH = "trash"
    const val VAULT = "vault"
    const val STORAGE = "storage"
    const val SCAN_FOLDERS_PATTERN = "scanFolders?path={path}"

    fun scanFolders(path: String = ""): String = "scanFolders?path=${encode(path)}"
    const val PLAYLIST_DETAIL = "playlist/{playlistId}"

    // targetPlaylist：加入的目标。空串 = 加入「正在播放」队列；否则为该自建列表 id。
    // 目录层级统一由返回栈承载：从首页进文件夹、或「在文件夹中显示」跳进深层目录，
    // 都是每层压一个 smb 目的地；返回逐级 popBackStack，天然按目录树退回，
    // 不再有 jump 分支 / 页内 AnimatedContent / 手改 zIndex 那套独立动画。
    const val SMB_PATTERN =
        "smb/{serverId}/{path}?addMode={addMode}&targetPlaylist={targetPlaylist}&focus={focus}"
    // 本地文件夹目的地：首页点文件夹、或「在文件夹中显示」跳进来都压这一层，
    // 返回 pop 回首页（带常驻底栏）。本地目录只有一层，没有继续下钻。
    const val LOCAL_FOLDER_PATTERN = "localFolder/{folder}?focus={focus}"
    const val PICKER_PATTERN = "picker/{folder}?targetPlaylist={targetPlaylist}"
    // 添加视频到播放列表时的本机文件夹选择页：整页列表，和网络视频先选共享位置同形态。
    const val LOCAL_FOLDER_PICKER_PATTERN = "localFolderPicker?targetPlaylist={targetPlaylist}"

    // addMode=true：从播放列表进入，点视频只加入目标不跳转，用于批量添加
    fun smb(
        serverId: Long,
        path: String,
        addMode: Boolean = false,
        targetPlaylist: String = "",
        focus: String = "",
    ): String =
        "smb/$serverId/${encode(path)}?addMode=$addMode&targetPlaylist=${encode(targetPlaylist)}" +
            "&focus=${encode(focus)}"

    fun localFolder(folderKey: String, focus: String = ""): String =
        "localFolder/${encode(folderKey)}?focus=${encode(focus)}"

    fun picker(folderKey: String, targetPlaylist: String = ""): String =
        "picker/${encode(folderKey)}?targetPlaylist=${encode(targetPlaylist)}"

    fun localFolderPicker(targetPlaylist: String = ""): String =
        "localFolderPicker?targetPlaylist=${encode(targetPlaylist)}"

    fun playlistDetail(playlistId: String): String = "playlist/${encode(playlistId)}"

    fun encode(raw: String): String =
        Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun decode(encoded: String): String = try {
        String(Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
    } catch (t: Throwable) {
        ""
    }
}

/** 添加视频到播放列表时的跨层级勾选态，与指定扫描范围一样由根部共享 */
val LocalAddPlaylistSelection = androidx.compose.runtime.staticCompositionLocalOf<
    com.yaoahos.mypureplayer.ui.components.ListSelection
> { error("AddPlaylistSelection 未注入") }

enum class MainTab(
    val route: String,
    val label: String,
    val icon: ImageVector,
    /** 选中态用的实心图标 */
    val iconSelected: ImageVector,
    val labelRes: Int,
) {
    // 未选中统一用空心线条、选中换成实心同款：**形状**本身就在说明"当前在哪一栏"，
    // 不必靠把颜色堆得更重（第 19 轮："底栏选中再明显一点，一眼就能看出来"）。
    LOCAL(Routes.LOCAL, "本地", Icons.Outlined.VideoLibrary, Icons.Filled.VideoLibrary, R.string.tab_local),
    NETWORK(Routes.NETWORK, "网络", Icons.Outlined.Cloud, Icons.Filled.Cloud, R.string.tab_network),
    // 播放列表统一用「条目列表」图标，与「添加到播放列表」操作完全一致，
    // 不再用带播放箭头的变体，避免同一个功能出现两种图标
    PLAY(
        Routes.PLAY, "播放",
        Icons.AutoMirrored.Outlined.FormatListBulleted,
        Icons.AutoMirrored.Filled.FormatListBulleted,
        R.string.tab_play,
    ),
    MORE(Routes.MORE, "更多", Icons.Outlined.Apps, Icons.Filled.Apps, R.string.tab_more),
    ;

    /**
     * 图标视觉尺寸。
     *
     * 云朵这一枚的笔画外接框比视频库 / 条目列表 / 九宫格都小一圈，同样按 24dp 画出来
     * 看着就是「矮一头」（用户原话：「网络共享的云图标是不是有些小了」）。
     * 单独放大一档，四枚图标的视觉重量才一致。
     */
    val iconSize: androidx.compose.ui.unit.Dp
        get() = if (this == NETWORK) 27.dp else 24.dp
}

/**
 * 底栏页的骨架：顶栏 + 内容。**不含底栏**。
 *
 * 底栏归壳层（[AppShell]）所有，这样切标签时它一步不动（"常驻"），
 * 而进内层页面时内层页面是整屏覆盖层，会连底栏一起盖住（"一体"）。
 * 之前底栏放在每一页的 Scaffold 里，切标签时两条底栏对穿，
 * 进内层页面时底栏又要靠自己的淡入淡出去追页面的位移 —— 怎么调都有先后。
 */
@Composable
fun MainScaffold(
    topBar: @Composable () -> Unit,
    // 多选态的四宫格操作栏。放在 Scaffold 的 bottomBar 槽里，
    // 这样内容与壳层底栏都不会被它盖住；默认空 = 普通状态。
    bottomBar: @Composable () -> Unit = {},
    // 整页级的位移 / 裁剪等修饰符（页内转场用）
    modifier: Modifier = Modifier,
    content: @Composable (PaddingValues) -> Unit,
) {
    androidx.compose.material3.Scaffold(
        // 每个页面自己铺一张不透明背景：转场时进入的那页遮住离开的那页，
        // 不会出现两页内容互相透出的"残影"
        modifier = modifier.fillMaxSize().glassPageBackground(),
        topBar = { topBar() },
        bottomBar = bottomBar,
        // 顶栏自己处理状态栏，内容区由壳层扣掉底栏，这里不再补 inset
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
    ) { padding ->
        Box(Modifier.fillMaxSize()) { content(padding) }
    }
}

/**
 * 常驻壳层：内容区 + 底栏。
 *
 * 结构完全对齐 MySafePass 的 MainTabShell：
 *  - 顶栏由各页自己画（这个软件每页的顶栏标题/按钮都不同）；
 *  - **内容区**是唯一参与标签转场的部分，横向对穿；
 *  - **底栏**在内容区之外，任何切换都不动，只有选中态跟着变。
 *
 * 底栏既然"常驻"，就不再有任何自己的进场/退场动画，也就不存在
 * 「底栏先出来一截、页面还在路上」这种对不齐的可能——它压根不动。
 *
 * **参数只有 `tab` 一个**（枚举，稳定）：路由变化时 AppShell 能被整块跳过。
 * 控制器从 [LocalNavController] 读，不占参数位置 —— 详见该 Local 的注释。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppShell(tab: MainTab, animateTabChange: Boolean) {
    val navController = LocalNavController.current ?: return
    // 每个标签页各自保存 rememberSaveable 状态：切走再切回来，
    // 滚动位置、搜索词、宫格/列表选择都还在（与 NavHost 的 saveState 等价）。
    val tabStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val cs = MaterialTheme.colorScheme
    // 底栏背后那层纯色 = 页面渐变最底端的颜色。页面内容区到这就结束了，
    // 两者同色，接缝看不见——不用为此再画一张全屏渐变。
    val barBackdrop = com.yaoahos.mypureplayer.ui.components.pageGradientBottom(cs)
    val cached = LocalShellCached.current
    val covered = LocalShellCovered.current
    val hiddenBottomSet by LocalShellBottomBarHidden.current
    val bottomBarHidden = hiddenBottomSet.isNotEmpty()

    Column(
        Modifier
            .fillMaxSize()
            // 转场 / 内层页面打开期间把整层烘成纹理：之后每帧只是复用这张贴图，
            // 卡片、文字、投影都不再重放。详见 LocalShellCached 的注释。
            //
            // 壳层**不做任何位移**（2026-11-22 用户定稿）：它常驻渲染标签页，
            // 返回时只由覆盖在上面的内层页面侧滑退出，露出原本就静止的本地视频页。
            // 之前给壳层加过 -W/3 视差位移，结果是"进入首页时整个本地页跟着滑一下"，
            // 且冷启动时 activeTab 首帧为 null 会把壳层先推走再滑回 —— 全是多余的
            // 花哨动作。返回只保留干净的侧滑。
            .graphicsLayer {
                compositingStrategy =
                    if (cached.value) androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                    else androidx.compose.ui.graphics.CompositingStrategy.Auto
            }
            // 离屏合成什么时候关：**回到页面后的第一下点击 / 滑动时**，不是定时器。
            //
            // 之前是转场结束 600ms 后自动关，代价是静止画面里凭空多出一帧 16ms 的全屏重建
            // （逐帧数据里那次 16.4ms / GPU 11.1ms 就是它）——用户刚好在这个时刻看着这一页，
            // 任何多余的动作都容易被读成"又卡一下"。
            //
            // 改成用户按下时关：那一下本来就要重新组合、重新绘制，重建图层藏在
            // "内容还没开始动"的那一帧里；而静止时保持离屏烘焙没有任何代价
            // （画面不变就不需要重绘）。反过来说，如果一直不关，那么之后任何一次
            // 点击引发的重绘都要重烘一整屏 1080×2340 的纹理，点一下卡一下，更糟。
            // 只在"确实回到标签页、且没有转场/内层页面压着"时动手：
            // 覆盖层期间拆纹理既要多重烘一次全屏，又会把转场要用的那张拆掉。
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (covered.value || !cached.value) continue
                        if (event.type != androidx.compose.ui.input.pointer.PointerEventType.Press) continue
                        // 底栏上那一条（约底部 15%）不在此列：切标签本来就要用这张纹理，
                        // 拆掉反而让切换变成逐帧重录。
                        val y = event.changes.firstOrNull()?.position?.y ?: size.height.toFloat()
                        if (y < size.height * 0.85f) cached.value = false
                    }
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                // 内容区必须裁剪：对穿时两页各占满宽，不裁剪会滑到顶栏/底栏上方
                .clipToBounds(),
        ) {
            androidx.compose.animation.AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    // 只有「用户主动切底栏」（底栏 ↔ 底栏）才播满宽对穿。
                    // 从内层页面返回 / 返回栈恢复时 tab 值也会变化，但那只是壳层状态
                    // 在同步，此刻该动的是覆盖层（侧滑退出），底栏页必须原地不动 ——
                    // 否则就会看到网络 / 播放 / 更多从右侧滑入（本地页本就是初值，不动）。
                    if (!animateTabChange) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else {
                        // 方向按栏位左右顺序、180ms tween（见 PageMotion.tabEnter）。
                        // 不做淡入：新页从半透明淡入会让整页文字先虚后实，读起来就是"糊一下"。
                        val toRight = tabDirection(initialState.route, targetState.route) ?: true
                        tabEnter(toRight) togetherWith tabExit(toRight)
                    }
                },
                label = "tab-content",
            ) { target ->
                // 控制器在这个 lambda **内部**取，不让它成为闭包捕获值：
                // 捕获了不稳定对象，内容 lambda 本身就不可跳过，上面省下来的重组又白费了。
                val nav = LocalNavController.current ?: return@AnimatedContent
                tabStates.SaveableStateProvider(target.route) {
                    when (target) {
                        MainTab.LOCAL -> LocalScreen(nav)
                        MainTab.NETWORK -> NetworkScreen(nav)
                        MainTab.PLAY -> PlaylistScreen(nav)
                        MainTab.MORE -> MoreScreen(nav)
                    }
                }
            }
        }

        // 底栏：常驻。玻璃条下面垫一层与页面底部同色的底，
        // 内容从它下面滚过时才有"半透明一条"的层次。
        // 进文件夹 / 选择态时整条移除，不保留占位高度 —— 内容区直接铺到底，
        // 由页面自己的四宫格操作栏接管底部。
        if (!bottomBarHidden) {
            // 横屏 / 平板（宽度 >= 600dp）：底栏不再是一条被"切短、贴底"的矩形 —— 那样
            // 两侧突然断掉、又死死贴着屏幕底边，很丑。改成一条四边留白、大圆角的
            // **悬浮玻璃长条**：本身收窄居中，看起来浮在背景之上，和弹窗同一种材质。
            // 竖屏手机仍是原来的贴底满宽玻璃条（本就满宽，不触发限宽）。
            val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600
            // 用「忽略可见性」的系统栏 inset：播放页沉浸全屏隐藏系统栏时，底层壳层
            // 底栏高度不会跟着跳动，退出播放后列表也不会因可用高度变化而位移；
            // 普通页面读到的仍是真实值（不是历史最大值），不会出现与手势条重叠。
            // 普通页面会自己处理底部手势条避让；只有底栏页由壳层统一处理，因此这里
            // 只在底栏页需要把整条抬到导航栏上方，内页不会双重叠加。
            val bottomBarInset = Modifier.windowInsetsPadding(
                WindowInsets.systemBarsIgnoringVisibility
                    .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            )
            if (wide) {
                Box(
                    Modifier
                        // 自绘行不再吸收系统手势区，这层 padding 把整条抬到手势横条上方，
                        // 且落在玻璃**外面**，不会像之前那样在胶囊内部空出一截。
                        .then(bottomBarInset)
                        .align(Alignment.CenterHorizontally)
                        // 先限宽再 fillMaxWidth：反了会被撑满整屏，widthIn(max) 收不回来。
                        .widthIn(max = PageMetrics.SheetMaxWidth)
                        .fillMaxWidth()
                        // 四边留白是"悬浮"的关键：下方和左右都露出背景，条子才像浮着而不是贴边。
                        // 上下留白对称（都是 10dp）——之前是 6/14，底部明显多一截空白。
                        .padding(horizontal = 24.dp, vertical = 10.dp)
                        // 投影已去掉：玻璃片是半透明的，shadow 画在片体**下面**，
                        // 会从内部透上来一层灰影，看起来就像标题和图标自带了一道阴影。
                        // 胶囊的"浮起"改由四边留白 + 上亮下暗的描边表达，不再靠投影。
                        .appGlassSurface(
                            shape = RoundedCornerShape(28.dp),
                            strong = true,
                        ),
                ) {
                    // 自绘的紧凑图标行（56dp），不再是 M3 NavigationBar 的 80dp +
                    // 内部手势区 padding —— 那正是胶囊底部空白的根源。
                    MainBottomBar(tab, navController)
                }
            } else {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(barBackdrop)
                        // 投影已去掉，理由同宽屏分支：玻璃条是半透明的，shadow 会从片体
                        // 内部透出来，在标题与图标下方形成一层灰影；贴底的一条本来也不需要
                        // 靠投影"浮起"。
                        .appGlassBar(com.yaoahos.mypureplayer.ui.components.GlassEdge.TOP)
                        // 自绘紧凑行后，手势区不再由 M3 NavigationBar 内部吸收，
                        // 这里显式补上，避免图标文字压到系统手势条。
                        .then(bottomBarInset),
                ) {
                    MainBottomBar(tab, navController)
                }
            }
        }
    }
}

/** 点击底栏与左右滑动共用同一条导航路径，避免两处行为日后走偏。 */
internal fun navigateToTab(navController: NavHostController, tab: MainTab) {
    navController.navigateOnce(tab.route) {
        popUpTo(navController.graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * 四个标签页的左右滑动切换。
 *
 * 必须挂在 AppRoot 的最外层容器：标签页在 NavHost 里是四个空的 destination，
 * 那层 NavHost 全屏盖在常驻壳层之上，手势放进 AppShell 的内容区根本收不到事件。
 *
 * 只观察不消费：不跟手平移，松手后走 AnimatedContent 原有的 180ms 对穿，
 * 这样壳层常驻渲染与 SaveableStateProvider 的状态保存都不用动。
 */
private fun Modifier.mainTabSwipe(
    enabled: Boolean,
    tab: MainTab,
    bottomHidden: androidx.compose.runtime.MutableState<Set<String>>,
    navController: NavHostController,
): Modifier = pointerInput(enabled, tab) {
    // enabled 直接由 activeTab != null 决定：进任何内层页面（含播放页）都会
    // 变成 false 并重启本节点，不需要再读那个会在启动时卡住的 shellCovered。
    if (!enabled) return@pointerInput
    val distanceThreshold = 56.dp.toPx()
    val velocityThreshold = 0.35f // px/ms，快速轻扫也算一次切换
    var startX = 0f
    var startY = 0f
    var lastX = 0f
    var lastAt = 0L
    var velocityX = 0f
    var tracking = false
    var lastSwitchAt = 0L
    val fromTab = tab
    // 本次手势里是不是**我们自己**消费了事件。
    //
    // 排序面板的「排序方式」那一行是 horizontalScroll，横向拖动时子节点会把移动事件
    // 消费掉。父节点挂在最外层、只看 dx 与速度，于是同一次横拖既滚了那一行、又切了底栏。
    // 子节点已经消费的移动事件一律放弃本次换页手势（自己消费的不算）。
    var consuming = false

    awaitPointerEventScope {
        while (true) {
            // Main pass：作为最外层父节点先于页面组件看到事件，并且这里的
            // consume() 能被同 pass 的 clickable 看见。Initial pass 的消费
            // 挡不住卡片点击 —— 实测在「更多」页横滑会误开历史记录。
            val event = awaitPointerEvent(PointerEventPass.Main)
            // 只认单指：第二根手指落下就放弃，不与缩放等手势抢
            if (event.changes.size > 1) {
                tracking = false
                continue
            }
            val change = event.changes.firstOrNull()
            when (event.type) {
                PointerEventType.Press -> {
                    if (bottomHidden.value.isNotEmpty() || change == null) {
                        tracking = false
                        continue
                    }
                    startX = change.position.x
                    startY = change.position.y
                    lastX = startX
                    lastAt = System.nanoTime()
                    velocityX = 0f
                    consuming = false
                    tracking = true
                }

                PointerEventType.Move -> {
                    if (!tracking || change == null) continue
                    // 别人先消费了（可横滚的行、缩放手势等）—— 这次不是换页手势
                    if (change.isConsumed && !consuming) {
                        tracking = false
                        continue
                    }
                    val dx = change.position.x - startX
                    val dy = change.position.y - startY
                    if (abs(dy) > abs(dx) && abs(dy) > 10f) {
                        tracking = false // 纵向滚动优先，不是换页手势
                        continue
                    }
                    // 一旦确认横向，就持续消费这些移动事件：卡片上的 clickable
                    // 因此取消 tap，横滑不会顺手点开某一行。
                    if (abs(dx) > 12f && abs(dx) > abs(dy)) {
                        change.consume()
                        consuming = true
                    }
                    val now = System.nanoTime()
                    val dt = (now - lastAt) / 1_000_000f
                    if (dt > 0f) velocityX = (change.position.x - lastX) / dt
                    lastX = change.position.x
                    lastAt = now
                }

                PointerEventType.Release -> {
                    if (!tracking || change == null) continue
                    tracking = false
                    if (bottomHidden.value.isNotEmpty()) continue
                    // 抬手时若半路被子节点接手（比如滚动行先动了一步），照旧不换页
                    if (change.isConsumed && !consuming) continue
                    val dx = change.position.x - startX
                    val far = abs(dx) >= distanceThreshold
                    val fast = abs(velocityX) >= velocityThreshold && abs(dx) >= 12f
                    if (!far && !fast) continue
                    // 转场中忽略新一次滑动，避免连滑直接跳过一页
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastSwitchAt < 300L) continue
                    val index = MainTab.entries.indexOf(fromTab)
                    val target = index + if (dx < 0f) 1 else -1
                    if (target in MainTab.entries.indices) {
                        // 这次抬手已经判定为换页，就别再让它落到页面卡片上变成点击
                        // （在「更多」页横滑会误开历史记录，实测过）。
                        change.consume()
                        lastSwitchAt = nowMs
                        navigateToTab(navController, MainTab.entries[target])
                    }
                }

                else -> Unit
            }
        }
    }
}

@Composable
private fun MainBottomBar(
    current: MainTab,
    navController: NavHostController,
) {
    // 自绘紧凑底栏，替掉 M3 NavigationBar。
    //
    // 为什么换掉：M3 NavigationBar 写死 80dp 高，内部还会把系统手势区的 padding
    // 一起画进自己身体里。底栏做成悬浮胶囊后，那截手势区空白就落在玻璃**内部**，
    // 顶部留白 ~20dp、底部却 ~41dp，明显不平衡（真机量过）。调外层 padding 没用，
    // 因为多出来的高度在 NavigationBar 内部。自绘才能把高度与留白完全掌控。
    //
    // 现在：整行固定 56dp，上图标下文字、上下留白对称；每个 item 仍保留
    // 选中态（图标+文字换成强调色，不画底板）和全站统一的玻璃按压反馈。
    // 手势区由外层容器负责（竖屏 Box 上显式 navigationBarsPadding），不再混进玻璃。
    val accent = com.yaoahos.mypureplayer.ui.components.appGlass().accent
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().height(56.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MainTab.entries.forEach { tab ->
            val selected = current == tab
            Column(
                modifier = Modifier
                    .weight(1f)
                    .glassPressable { if (current != tab) navigateToTab(navController, tab) }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // 选中不给底板：图标与文字换成强调色，本身就是全部提示。
                // 那层 56x28 的圆角块在图标后面更像一块"选中方块"，压在玻璃底上尤其显眼。
                // 尺寸仍然保留，只当占位，切换时上下不跳动。
                Box(
                    Modifier.size(width = 56.dp, height = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (selected) tab.iconSelected else tab.icon,
                        contentDescription = stringResource(tab.labelRes),
                        tint = if (selected) accent else muted,
                        modifier = Modifier.size(tab.iconSize),
                    )
                }
                Text(
                    stringResource(tab.labelRes),
                    color = if (selected) accent else muted,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold
                    else androidx.compose.ui.text.font.FontWeight.Normal,
                )
            }
        }
    }
}

/**
 * 两个页面是否都属于底栏页：是则返回切换方向（true = 往右切），否则返回 null。
 * 只有底栏之间才按左右顺序取方向，里层页面继续走前进 / 返回。
 */
private fun tabDirection(from: String?, to: String?): Boolean? {
    if (from == null || to == null || from == to) return null
    val fromIndex = MainTab.entries.indexOfFirst { it.route == from }
    val toIndex = MainTab.entries.indexOfFirst { it.route == to }
    if (fromIndex < 0 || toIndex < 0) return null
    return toIndex > fromIndex
}

@Composable
fun AppRoot() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val route = backStackEntry?.destination?.route
    val context = LocalContext.current

    // 切页即关提示：顶部圆角卡片讲的是上一页刚发生的事，留到新页会变成误导。
    // 按 route 触发（底栏互切也是换 route），清掉消息与去重记录；新页随后发的
    // 同文案提示仍会立刻出现。
    androidx.compose.runtime.LaunchedEffect(route) { Notice.clear() }

    // 保险箱门禁：VAULT 从返回栈消失即上锁。放在常驻的 AppRoot 而非 VaultScreen 内部——
    // 页面里曾用 DisposableEffect 监听 NavBackStackEntry 的 ON_DESTROY，但组合 dispose 时
    // 的 removeObserver 会先于 ON_DESTROY 事件执行，返回时 observer 已被摘掉、永远收不到
    // 销毁回调，表现就是「退出保险箱没锁」。这里改成看返回栈里 VAULT 是否还在：
    // 进播放页 / 从播放页返回 VAULT 时它都还在栈里 → 不锁，看完视频返回免重输；
    // 真正返回退出或切底栏把它弹栈 → 锁。MainActivity.onStop 另负责切后台立即锁。
    val vaultInStack = remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(navController) {
        navController.currentBackStack.collect { stack ->
            val present = stack.any { it.destination.route == Routes.VAULT }
            if (vaultInStack.value && !present) com.yaoahos.mypureplayer.data.Graph.vault.lock()
            vaultInStack.value = present
        }
    }
    // 整个应用只有一个浮层宿主：同一时刻只会有一个面板/确认框，复用同一个槽位即可
    val overlayHost = remember { AppOverlayHost() }
    // 指定扫描范围的多级选择态：按层级压栈时所有层级共享同一份勾选
    val scanSelection = remember { com.yaoahos.mypureplayer.ui.more.ScanSelectionState() }
    // 添加视频到播放列表的多级选择态：与扫描范围同策略挂在根部，
    // 下钻进子文件夹、返回上一级都不丢勾选，外层还能显示「部分已选」。
    val addSelection = remember { com.yaoahos.mypureplayer.ui.components.ListSelection() }
    // 同一批勾选只在「添加视频到播放列表」这条流程里有效：离开详情/添加页就清掉，
    // 下次再进不会带着上次的勾选。
    androidx.compose.runtime.LaunchedEffect(navController) {
        navController.currentBackStack.collect { stack ->
            val top = stack.lastOrNull()
            val route = top?.destination?.route.orEmpty()
            val inAddFlow = route == Routes.PLAYLIST_DETAIL ||
                (route.startsWith("smb/") && top?.arguments?.getBoolean("addMode") == true)
            if (!inAddFlow && addSelection.count > 0) addSelection.clear()
        }
    }
    // 壳层页面的系统栏 inset 快照：只在非播放页时更新，播放页沉浸隐藏/恢复系统栏
    // 不会改写底层壳层的顶栏与底栏高度，避免返回瞬间列表重新布局导致位置上滑。
    val openPlayerSignal by com.yaoahos.mypureplayer.playback.Playback.openPlayerSignal
        .collectAsStateWithLifecycle()
    val exitPlayerSignal by com.yaoahos.mypureplayer.playback.Playback.exitPlayerSignal
        .collectAsStateWithLifecycle()

    // 当前标签：进内层页面时 route 已经换成内层页面的路由，这里保留最后一个标签，
    // 让壳层在底下继续显示原来那一页。
    //
    // 壳层只吃 [tab] 这一个参数（不直接读 route）：打开/关闭内层页面时 tab 不变，
    // 壳层就能整块跳过重组 —— 否则每进一次设置，整页（列表、缩略图、排序）都要重跑一遍 body。
    // 初值必须按当前 route 推导，不能固定 LOCAL。
    //
    // rememberNavController 跨配置变化（旋转 / Activity 重建）会恢复返回栈：若恢复出来
    // 停在 NETWORK / PLAY / MORE，而 lastTab 从 LOCAL 起步，壳层内容区的 AnimatedContent
    // 就会看到 tab 从 LOCAL 变成目标页、播一次 tabEnter(toRight=true) —— 表现正是
    // 「从内部页面或桌面返回时，底栏页面从右侧滑入」。本地页本就是 LOCAL、值不变，
    // 所以三栏里只有本地看着正常。首帧取对之后，返回时 tab 值稳定，只剩覆盖层侧滑退出。
    // **用 rememberSaveable 保存**（2026-12-15）：旋转 / 进程重建时，若当时停在内层
    // 页面（如从「更多」进的设置），仅靠首帧 route 推导会得到默认 LOCAL —— 内层页
    // 下面垫着错误标签页，返回时底栏内容会从 LOCAL 直接跳回「更多」。保存 lastTab
    // 后配置变化也能还原来源标签页。存枚举名（String）确保可被 Bundle 持久化。
    var lastTabName by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(
            (MainTab.entries.firstOrNull { it.route == route } ?: MainTab.LOCAL).name,
        )
    }
    val lastTab = MainTab.entries.firstOrNull { it.name == lastTabName } ?: MainTab.LOCAL
    val activeTab = MainTab.entries.firstOrNull { it.route == route }
    androidx.compose.runtime.SideEffect {
        if (activeTab != null) lastTabName = activeTab.name
    }
    val tab = activeTab ?: lastTab

    // 这次 tab 变化是不是「用户主动切底栏」（底栏 ↔ 底栏）。
    // 从内层页面返回时 route 由内层页变成底栏（旧值不是底栏路由），壳层只是状态同步，
    // 该动的是覆盖层（侧滑退出）；若也播横向对穿，就会看到网络 / 播放 / 更多从右侧滑入。
    // 必须在组合期算好再传给 AppShell，放到 LaunchedEffect 里会晚一帧、赶不上 transitionSpec。
    val prevRoute = remember { mutableStateOf<String?>(null) }
    val userTabSwitch = remember(route) {
        val previous = prevRoute.value
        val result = previous != null && route != null && previous != route &&
            MainTab.entries.any { it.route == previous } &&
            MainTab.entries.any { it.route == route }
        prevRoute.value = route
        result
    }

    // 壳层什么时候该烘成纹理：
    //  - NavHost 正在做转场（visibleEntries 里同时有两页）；
    //  - 或者内层页面开着且不是播放页。
    // 转场结束后立刻关掉，恢复成直接绘制，底栏页的列表滚动不受影响。
    //
    // 播放页单独排除：那张纹理是整屏 10MB，播放时显存要留给解码器和渲染，
    // 而播放页本来就整屏盖住壳层，没有任何可见收益。
    val shellCached = remember { mutableStateOf(false) }
    // 与 shellCached 同步维护的"壳层被盖住"标记：给 AppShell 判断何时才允许拆纹理。
    // 单独一个值而不是直接复用 shellCached —— 后者只会被置 true（见下面的注释），
    // 需要"盖住了"和"已经烘过"两种语义分开才判断得出来。
    val shellCovered = remember { mutableStateOf(false) }
    // 特别注意：**不要**用 `collectAsState` 把 visibleEntries 变成 AppRoot 的组合依赖。
    // 返回时它至少变两次，而 AppRoot 一重组就要重跑 NavHost 的 builder（重建导航图），
    // 再叠加转场结束的重新布局，正好构成落位那一帧的 20ms。放在协程里读，
    // 只写 shellCached 这个快照值 —— 读它的地方在 graphicsLayer 中，不会回头重组。
    val activeTabNow = androidx.compose.runtime.rememberUpdatedState(activeTab)
    val routeNow = androidx.compose.runtime.rememberUpdatedState(route)
    androidx.compose.runtime.LaunchedEffect(navController) {
        navController.visibleEntries.collect { entries ->
            // 转场中，或内层页面（播放页除外）正开着
            val innerOpen = activeTabNow.value == null && routeNow.value != Routes.PLAYER
            val covering = entries.size > 1 || innerOpen
            shellCovered.value = covering
            if (covering) shellCached.value = true
        }
    }
    // visibleEntries 只在条目数变化时发出：返回标签页时 route 变了、条目数却可能不变，
    // 上面的 collect 就不会重算，covered 卡在 true —— 壳层一直留在离屏合成，
    // 列表每滚一帧都要重烘整屏。这里在 activeTab / route 变化时补算一次。
    androidx.compose.runtime.LaunchedEffect(activeTab, route) {
        val entries = navController.visibleEntries.value
        val innerOpen = activeTab == null && route != Routes.PLAYER
        val covering = entries.size > 1 || innerOpen
        shellCovered.value = covering
        if (covering) shellCached.value = true
    }
    /**
     * 转场结束后**不主动**把壳层从 Offscreen 切回 Auto。
     *
     * 早先是"返回后 600ms 关掉"，理由是底栏页滚动会更重。但那一下在静止画面里
     * 凭空多出一帧 16ms 的全屏重建（逐帧数据实测 16.4ms / GPU 11.1ms），而且恰好
     * 落在用户刚回到这一页、还盯着画面的时候 —— 这是"转场结束还卡一下"的候选之一。
     *
     * 现在改由 AppShell 的 pointerInput 决定：用户一开始滑动（内容还没移动的那一帧）
     * 就关，把重建成本藏在没有位移的时刻；静止时烘焙不产生任何重绘，留着不花钱。
     */

    // 只有播放页按视频方向自动切换；其它页面一律跟随系统横竖屏设置。
    // 值没变就别写：setRequestedOrientation 要走一趟 ActivityTaskManager，
    // 部分 ROM 还会顺带做一次窗口检查 —— 每返回一次都白付这个成本。
    androidx.compose.runtime.LaunchedEffect(route) {
        // 方向必须在「离开播放页的这一刻（转场开始）」就放开，而不是等 PlayerScreen
        // 的 onDispose（转场结束）。否则整个退出转场里 Activity 仍锁在视频方向，
        // 用户先看到横屏铺开的历史页，转场结束才「啪」地转成竖屏。
        //
        // 之前为避免转场中翻竖屏露出「首帧暂停页」，这里曾等到 playerScreenVisible=false；
        // 但那个问题的真正修复是把 stopAfterExit 移到 onDispose、并在退场时抓帧隐藏画面层
        // （见 PlayerScreen.exitPlayer），方向提前放开不会再看到会重排的 SurfaceView。
        // 前后试过三版：放在 route 变化（转场开始）时，播放页还在滑出、Activity
        // 已按竖屏重排，底层列表页先竖屏铺开，用户看到「横屏内容被裁一刀」；
        // 放在 PlayerScreen.onDispose（转场进行中）时，那一帧窗口还在跑退出动画，
        // 系统会先按传感器朝向摆一次（横），动画结束再按用户偏好摆回来（竖）——
        // 就是「先横再竖」。
        //
        // 最终不加任何延迟：立刻交还方向。此刻播放页正在滑出，它自己那块画面层
        // 对方向不敏感，而底层列表页在转场期间被盖住，提前转竖不会露出来。
        // 这段窗口里方向看门狗靠 orientationReleaseRequested 停手，不会把方向纠回去。
        if (route != Routes.PLAYER &&
            !com.yaoahos.mypureplayer.playback.Playback.pictureInPicture
        ) {
            com.yaoahos.mypureplayer.playback.Playback.orientationReleaseRequested = true
            val act = context as? Activity
            if (act != null) {
                // **立刻交还方向，不要等转场**。
                //
                // 这是「横屏返回先横一次」的最终成因：之前延迟 340ms 才开放，
                // 那段时间里窗口仍然锁在横屏，用户按返回的第一帧看到的就是横屏内容；
                // 等延迟到点、系统再转一次竖屏，才知道"原来是竖的"—— 中间那一下就是
                // 用户说的"先横一次再恢复"。
                //
                // 立刻放开是安全的：此刻播放页正在滑出、它自己那块画面对方向不敏感
                // （SurfaceView 由 SurfaceControl 按当前窗口重建），而底层列表页
                // 在转场期间是被盖住的，系统提前开始转竖不会被看见。
                // 反过来如果等转场结束才放开，用户必然先看到一次横屏。
                if (act.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }

    // “用其它应用打开 / 投屏恢复”进来的视频：直接进播放页。
    // 触发后立即消费信号，避免退出软件再进入时 StateFlow 重放旧值导致自动续播。
    androidx.compose.runtime.LaunchedEffect(openPlayerSignal) {
        if (openPlayerSignal <= 0) return@LaunchedEffect
        // **必须读实时 route，不能用组合里捕获的 `route`**。
        //
        // 捕获值是 LaunchedEffect 建立那一刻的快照：连点两次时第一次已经导航到播放页，
        // 第二次进来 `route` 仍是被捕获的"列表页"，于是又 navigate 一次 ——
        // 屏幕上是两层播放页叠着（录屏帧 37-43 里那一片重影就是它），
        // 返回还得按两次。改成直接问 navController 现在在哪。
        val nowRoute = navController.currentBackStackEntry?.destination?.route
        val shouldNavigate = nowRoute != Routes.PLAYER
        // 外部应用发起的播放：先把内层页面清掉，只留底栏壳层。
        //
        // 场景：用户在保险箱页 → 切到别的应用（onStop 即上锁）→ 那边点视频
        // 「用本软件打开」。不清栈的话播放页会叠在仍在栈顶的保险箱页上，
        // 那一页的「锁定中」验证面板与播放页抢同一块屏幕 —— 用户看到的就是
        // 「播放页里冒出一个保险箱验证弹窗」。
        val fromExternal = com.yaoahos.mypureplayer.playback.Playback.openFromExternal
        // 无论是否真的跳转，都先消费掉：信号是“一次性事件”，不是可重放的状态
        com.yaoahos.mypureplayer.playback.Playback.consumeOpenPlayer()
        if (fromExternal && nowRoute != Routes.PLAYER) {
            // 只清内层页，底栏标签页本身保留（popUpTo 到起始目的地、不 inclusive）
            navController.popBackStack(
                navController.graph.findStartDestination().id,
                inclusive = false,
            )
        }
        if (shouldNavigate) {
            // 跳转前先把方向定好。
            //
            // 这条路径（点列表项 → playChecked → 信号）以前是"先跳、进去再摆方向"：
            // 转场已经按列表页的竖屏跑完，播放页发现是横屏又翻一次 —— 用户抱怨的
            // 「打开视频转了两次」就是它。方向必须在 navigate 之前按**即将播的这条**定。
            com.yaoahos.mypureplayer.ui.preparePlayerOrientation(
                com.yaoahos.mypureplayer.playback.Playback.pendingItem.value
                    ?: com.yaoahos.mypureplayer.playback.Playback.state.value.item,
            )
            // launchSingleTop 兜住"已经停在播放页"的情况；navigateOnce 兜住 380ms 内的连点。
            navController.navigateOnce(Routes.PLAYER) { launchSingleTop = true }
        }
    }

    // 播完退出开关：只在播放页还在前台时 pop；后台音频/小窗里也在播放时不能
    // 把用户当前页面踢走，但信号照样消费，避免下次进播放页被旧值影响。
    androidx.compose.runtime.LaunchedEffect(exitPlayerSignal) {
        if (exitPlayerSignal <= 0) return@LaunchedEffect
        // 播完自动退出由 PlayerScreen 自己收：它要先抓下最后一帧再 pop，
        // 与手动返回走同一条「抓帧 → 滑出」路径，避免退出瞬间视频层闪黑。
        // 这里只负责「当前不在播放页」时的信号消费，避免旧值残留到下次进播放页。
        val shouldPop = route == Routes.PLAYER
        if (!shouldPop) com.yaoahos.mypureplayer.playback.Playback.consumeExitPlayer()
    }

    // 两层层级（与 MySafePass 同构）：
    //   ① 壳层 = 标签页内容 + 常驻底栏，**始终合成**，切标签只换内容区；
    //   ② 覆盖层 = 内层页面（设置 / 保险箱 / 播放 / SMB 浏览…），整屏滑入，
    //      滑进来的过程中把壳层连同底栏一起盖住 —— 底栏不需要任何自己的动画，
    //      "一体进出"是几何关系本身给的，不是两支动画去对齐。
    //
    // NavHost 仍然负责全部路由与返回栈，但标签页那 4 个目的地图层是**空的**：
    // 它们只用来切标签（以及给返回栈一个落点），真正的界面由壳层常驻渲染。
    // 这样一来，进内层页面不会销毁标签页的组合状态，返回时也不用重建整页 ——
    // 这正是之前"从 6 个页面返回底栏卡顿"的来源：每返回一次都要重新组合一页。
    val bottomHiddenState = remember { mutableStateOf(emptySet<String>()) }

    Box(
        Modifier
            .fillMaxSize()
            // 只铺一层纯色兜底
            .background(MaterialTheme.colorScheme.background)
            // 滑动切换挂在最外层：NavHost 那层全屏容器会盖住常驻壳层，
            // 手势放壳层里收不到事件。enabled 只在四个底栏页为真。
            .mainTabSwipe(activeTab != null, tab, bottomHiddenState, navController),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalNavController provides navController,
            LocalShellCached provides shellCached,
            LocalShellCovered provides shellCovered,
            LocalShellBottomBarHidden provides bottomHiddenState,
            // 浮层宿主：动作面板 / 确认框都挂到这里，画在同一个窗口里，
            // 不再各自去开一个 Dialog 窗口（开窗那一帧实测 50~65ms）
            LocalAppOverlayHost provides overlayHost,
            com.yaoahos.mypureplayer.ui.more.LocalScanSelection provides scanSelection,
            LocalAddPlaylistSelection provides addSelection,
        ) {
            AppShell(tab = tab, animateTabChange = userTabSwitch)

            AppNavHost()

            // 必须是最后一个子节点：遮罩要盖住壳层、内层页面与底栏
            AppOverlayHostView(overlayHost)
        }
    }
}


/**
 * 覆盖层的 NavHost。**故意不接收任何参数**。
 *
 * 这里是"按下返回后要等半拍才动"的直接来源。`AppRoot` 每次路由变化都会重组
 * （它要维护 lastTab、横竖屏、外部打开视频这些副作用），而 NavHost 一旦作为它的
 * 子节点直接写在 body 里，`navController` 这个不稳定接口就被闭包捕获 —— 上层一重组，
 * NavHost 就跟着重组，`remember(route, startDestination, builder)` 的 key 里
 * builder 是新的 lambda，于是**整张导航图被重建**：12 个 destination 连同参数表全部
 * 重新实例化。逐帧数据里返回第一帧 `AnimationStart → PerformTraversalsStart`（这一阶段
 * 实际就是重组）要 9–10ms，就是这笔开销。
 *
 * 把 NavHost 收进一个无参 composable、控制器改从 [LocalNavController] 读：
 * 参数表为空 ⇒ 编译期可跳过 ⇒ 上层重组时整块跳过，导航图只在首次组合时建一次。
 * 返回/前进的第一帧因此少掉一次建图，动画起步更跟手。
 */
@Composable
private fun AppNavHost() {
    val navController = LocalNavController.current ?: return
    NavHost(
        navController = navController,
        startDestination = Routes.LOCAL,
        modifier = Modifier.fillMaxSize(),
        // 全软件一套转场：两层视差模型（详见 PageMotion）——
        // 前进 = 新页 `+W→0`、旧页 `0→-W/3`；返回 = 当前页 `0→+W`、目标页 `-W/3→0`，
        // 严格镜像。navigation-compose 2.10.2 的 AnimatedContent 以**单个 entry**
        // 为目标（contentKey = entry.id），popEnter 正常播放，返回时 z 把目标页压到
        // 下层 —— 不需要任何手动补满。
        //
        // 返回就是干净的侧滑，没有第二层位移：当前页 popExit 推出右侧，
        // 露出底下原本就静止的标签页（界面由 AppShell 常驻渲染，目的地图层是空的）。
        // 不再给壳层加"从 -W/3 补满"的视差代偿——那是"进入首页时本地页滑一下"的来源，
        // 用户 2026-11-22 定稿：返回只保留水平侧滑，不要花哨动作。
        //
        // MIUI 的窗口缩小卡片预览已通过清单 `enableOnBackInvokedCallback=false` 关掉，
        // 应用侧只播这一次水平位移即可，不要再叠任何缩放 / 第二个位移 / 淡化。
        enterTransition = { forwardEnter },
        exitTransition = { forwardExit },
        popEnterTransition = { popEnter },
        popExitTransition = { popExit },
        // 页面尺寸恒定，关掉尺寸动画，避免内容拉伸 / 文字模糊
        sizeTransform = null,
    ) {
        // 标签页：空图层。界面由 AppShell 常驻渲染，这里只占一个返回栈位置。
        composable(Routes.LOCAL) {}
        composable(Routes.NETWORK) {}
        composable(Routes.PLAY) {}
        composable(Routes.MORE) {}

        // 播放页单独用淡入淡出，其余覆盖层仍是水平滑动。
        //
        // 原因：播放画面宿主是 SurfaceView（HDR 唯一可行路径，见 view_player.xml）。
        // SurfaceView 是独立硬件图层，不参与 Compose 图层的 translationX —— 继续用
        // 水平滑动会出现「背景滑走、画面钉在原地」的错位。alpha 走 SurfaceControl，
        // SurfaceView 能正常淡入淡出。
        //
        // 进出用 220/200ms tween：旧的弹簧尾部拖得太长，画面像"黏"在屏幕上；
        // 早先"系统动画缩放会把 tween 压到 55ms"的判断已被慢放连拍证伪。
        // 退出分两种：
        //   ① 退出前抓到了最后一帧（Playback.exitSnapshotReady）——画面已换成普通位图，
        //      整页可以缩到 92% 再淡出，观感是"画面收回列表"，也不留 SurfaceView 残影；
        //   ② 没抓到（播完自动退出、Surface 正在重建）——保持纯淡出。缩放会把不跟变换的
        //      SurfaceView 甩在后面，比淡出更难看。
        fun playerExitSpec(): androidx.compose.animation.ExitTransition =
            if (Playback.exitSnapshotReady) {
                scaleOut(
                    animationSpec = PageMotion.PlayerExitScaleSpec,
                    targetScale = PageMotion.PLAYER_EXIT_SCALE,
                ) + fadeOut(animationSpec = PageMotion.PlayerFadeOut)
            } else {
                fadeOut(animationSpec = PageMotion.PlayerFadeOut)
            }


        composable(
            route = Routes.PLAYER,
            enterTransition = { fadeIn(animationSpec = PageMotion.PlayerFadeIn) },
            exitTransition = { playerExitSpec() },
            popEnterTransition = { fadeIn(animationSpec = PageMotion.PlayerFadeIn) },
            popExitTransition = { playerExitSpec() },
        ) { PlayerScreen(navController) }
        composable(Routes.SETTINGS) { PageRoot { SettingsScreen(navController) } }
        composable(Routes.BACKUP) { PageRoot { BackupScreen(navController) } }
        composable(Routes.HISTORY) { PageRoot { HistoryScreen(navController) } }
        composable(Routes.ABOUT) { PageRoot { AboutScreen(navController) } }
        composable(Routes.STREAMS) { PageRoot { StreamsScreen(navController) } }
        composable(Routes.TRASH) { PageRoot { TrashScreen(navController) } }
        composable(Routes.VAULT) { PageRoot { VaultScreen(navController) } }
        composable(Routes.STORAGE) { PageRoot { StorageScreen(navController) } }
        composable(
            route = Routes.SCAN_FOLDERS_PATTERN,
            arguments = listOf(
                navArgument("path") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val path = Routes.decode(entry.arguments?.getString("path").orEmpty())
            PageRoot { ScanFoldersScreen(navController, path) }
        }

        composable(
            route = Routes.SMB_PATTERN,
            arguments = listOf(
                navArgument("serverId") { type = NavType.LongType },
                navArgument("path") { type = NavType.StringType },
                navArgument("addMode") { type = NavType.BoolType; defaultValue = false },
                navArgument("targetPlaylist") { type = NavType.StringType; defaultValue = "" },
                navArgument("focus") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val serverId = entry.arguments?.getLong("serverId") ?: 0L
            val path = Routes.decode(entry.arguments?.getString("path").orEmpty())
            val addMode = entry.arguments?.getBoolean("addMode") ?: false
            val targetPlaylist = Routes.decode(entry.arguments?.getString("targetPlaylist").orEmpty())
            val focus = Routes.decode(entry.arguments?.getString("focus").orEmpty())
            // 目录层级就是返回栈：每进一层压一个 smb 目的地，返回 pop 露出父目录。
            // 无论是从网络首页正常浏览，还是「在文件夹中显示」跳进深层目录，走的是同一条路，
            // 因此前进 / 返回动画只有 NavHost 那一套（PageMotion），不再有 jump 特例。
            PageRoot { SmbBrowserScreen(navController, serverId, path, addMode, targetPlaylist, focus) }
        }

        // 本地文件夹目的地：首页点文件夹、或「在文件夹中显示」跳进来都压这一层，
        // 返回 pop 回首页。整页转场与全站一致（PageMotion 的 page 套），
        // 页内不再有第二套弹簧动画、也没有"退回首页文件夹却没底栏"的中间态。
        composable(
            route = Routes.LOCAL_FOLDER_PATTERN,
            arguments = listOf(
                navArgument("folder") { type = NavType.StringType },
                navArgument("focus") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val folder = Routes.decode(entry.arguments?.getString("folder").orEmpty())
            val focus = Routes.decode(entry.arguments?.getString("focus").orEmpty())
            PageRoot {
                LocalScreen(navController, initialFolderKey = folder, focus = focus)
            }
        }

        composable(
            route = Routes.LOCAL_FOLDER_PICKER_PATTERN,
            arguments = listOf(
                navArgument("targetPlaylist") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val targetPlaylist = Routes.decode(entry.arguments?.getString("targetPlaylist").orEmpty())
            PageRoot { LocalFolderPickerScreen(navController, targetPlaylist) }
        }

        composable(
            route = Routes.PICKER_PATTERN,
            arguments = listOf(
                navArgument("folder") { type = NavType.StringType },
                navArgument("targetPlaylist") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val folder = Routes.decode(entry.arguments?.getString("folder").orEmpty())
            val targetPlaylist = Routes.decode(entry.arguments?.getString("targetPlaylist").orEmpty())
            PageRoot { LocalPickerScreen(navController, folder, targetPlaylist) }
        }

        composable(
            route = Routes.PLAYLIST_DETAIL,
            arguments = listOf(navArgument("playlistId") { type = NavType.StringType }),
        ) { entry ->
            val playlistId = Routes.decode(entry.arguments?.getString("playlistId").orEmpty())
            PageRoot { PlaylistDetailScreen(navController, playlistId) }
        }
    }
}
