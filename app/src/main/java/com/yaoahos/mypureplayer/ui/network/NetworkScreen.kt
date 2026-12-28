package com.yaoahos.mypureplayer.ui.network

import com.yaoahos.mypureplayer.ui.components.AppBottomSheet
import com.yaoahos.mypureplayer.ui.components.Alerts
import com.yaoahos.mypureplayer.ui.components.GlassDialogButton
import com.yaoahos.mypureplayer.ui.components.GlassTextField
import com.yaoahos.mypureplayer.ui.components.GlassButtonTone
import com.yaoahos.mypureplayer.ui.HideShellBottomBar

import androidx.activity.compose.BackHandler

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.yaoahos.mypureplayer.ui.components.collectPressedWithTap
import com.yaoahos.mypureplayer.ui.components.flashClick
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.FileCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.NaturalOrder
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.SmbInput
import com.yaoahos.mypureplayer.data.SmbErrors
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.data.SortKey
import com.yaoahos.mypureplayer.ui.MainScaffold
import com.yaoahos.mypureplayer.ui.MainTab
import com.yaoahos.mypureplayer.ui.Routes
import com.yaoahos.mypureplayer.ui.navigateOnce
import com.yaoahos.mypureplayer.ui.components.GlassFab
import com.yaoahos.mypureplayer.ui.components.FabInsets
import com.yaoahos.mypureplayer.ui.components.ConfirmDialog
import com.yaoahos.mypureplayer.ui.components.appGlass
import com.yaoahos.mypureplayer.ui.components.EmptyState
import com.yaoahos.mypureplayer.ui.components.ListSelection
import com.yaoahos.mypureplayer.ui.components.MediaSortDraft
import com.yaoahos.mypureplayer.ui.components.SelectionAction
import com.yaoahos.mypureplayer.ui.components.SelectionActionBar
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.launchUi
import com.yaoahos.mypureplayer.ui.components.PageTopBar
import com.yaoahos.mypureplayer.ui.components.PageMetrics
import com.yaoahos.mypureplayer.ui.components.PasswordEye
import com.yaoahos.mypureplayer.ui.components.PullRefreshBox
import com.yaoahos.mypureplayer.ui.components.ScrollableFill
import com.yaoahos.mypureplayer.ui.components.SearchField
import com.yaoahos.mypureplayer.ui.components.SortLayoutSheet
import com.yaoahos.mypureplayer.ui.components.SelectionBadge
import com.yaoahos.mypureplayer.ui.components.adaptiveMediaGridCells
import com.yaoahos.mypureplayer.ui.components.WrapLineBreak
import com.yaoahos.mypureplayer.ui.components.listRowColumns
import com.yaoahos.mypureplayer.ui.components.wrapText
import com.yaoahos.mypureplayer.ui.components.mediaCardOutline
import com.yaoahos.mypureplayer.ui.components.selectionCardOutline
import com.yaoahos.mypureplayer.ui.components.rememberRestoredGridState
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkScreen(navController: NavHostController) {
    val scope = rememberCoroutineScope()
    val servers by Graph.servers.servers.collectAsStateWithLifecycle()
    val settings by Graph.settings.settings.collectAsStateWithLifecycle(
        // 首帧就要正确的排列方式：默认值是「网格」，用户若设成列表，
        // 先画网格再切成列表会看到整页重排
        initialValue = Graph.settings.currentOrNull() ?: com.yaoahos.mypureplayer.data.AppSettings(),
    )

    var sheetOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<SmbServer?>(null) }
    // 删除先记录目标，弹确认框；单条与批量共用同一条路径
    var pendingDelete by remember { mutableStateOf<List<SmbServer>?>(null) }
    var testing by remember { mutableStateOf<SmbServer?>(null) }
    // 同一台服务器重复点「测试」时 testing 对象不变，LaunchedEffect 的 key 不会更新，
    // 第二次点击没有任何反应。用递增令牌保证每次点击都真正发起一次测试。
    var testNonce by remember { mutableStateOf(0) }
    // 长按进入选择态；动作只在顶栏与底部操作栏出现
    val selection = remember { ListSelection() }

    HideShellBottomBar(selection.active)
    val selectedServers = remember(servers, selection.ids) {
        servers.filter { selection.contains(it.id.toString()) }
    }
    val soloServer = selectedServers.singleOrNull()
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var sortName by rememberSaveable { mutableStateOf(settings.networkSort) }
    var ascending by rememberSaveable { mutableStateOf(settings.networkAscending) }
    var gridMode by rememberSaveable { mutableStateOf(settings.networkGrid) }
    LaunchedEffect(settings.networkSort, settings.networkAscending, settings.networkGrid) {
        sortName = settings.networkSort
        ascending = settings.networkAscending
        gridMode = settings.networkGrid
    }
    var sortSheetOpen by remember { mutableStateOf(false) }
    var sortDraft by remember { mutableStateOf<MediaSortDraft?>(null) }
    // 全站统一的排序面板语义：两种布局各持一个 state，打开面板时记下首可见项与偏移，
    // 取消时连排序带位置一起还原，确定时跳页首。此前本页无列表 state，是「另一套机制」。
    //
    // 列表 state 用 LazyGridState 而非 LazyListState：列表模式已和本地 / 网络文件夹 /
    // 回收站 / 保险箱统一为 LazyVerticalGrid(columns = listRowColumns())，平板上分 2~3 列，
    // 不再单列铺满。LazyGridState 同样提供 firstVisibleItemIndex / firstVisibleItemScrollOffset
    // 与 scrollToItem，下面的排序快照与回滚逻辑不用改。
    var sortScrollSnapshotNetwork by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var refreshing by remember { mutableStateOf(false) }

    // 共享卡片防连点：flashClick 的延迟反馈不拦截重复点击，快速连点同一张卡片会
    // 连续 navigate 同一个 smb 目的地，压出一叠相同页面（表现为"重复进入同一个文件夹"）。
    // 这里在导航层加闸门，600ms 大于转场时长、短于用户再次主动点击的间隔。
    var navigationPending by remember { mutableStateOf(false) }
    // 预检在飞：记录**正在探测哪个共享**（不是布尔）。
    //
    // 原来是 Boolean，只能挡住连点、没法把「正在连这一台」告诉卡片 ——
    // ServerGridCard / ServerCard 早就写好了 pending 参数和转圈，却一直没人传值，
    // 于是从点击到跳转之间（建 TCP + 认证 + 列根目录，两三秒）界面**一点反应都没有**，
    // 用户体感就是「点击没反应」。改成 id 之后卡片可以按 id 显示转圈，挡连点照旧。
    var probingServerId by remember { mutableStateOf<Long?>(null) }
    val probingServer = probingServerId != null
    // 转圈按 BUSY_SHOW_DELAY_MS 门槛延迟出现：秒连的场景不该闪一下
    var showServerSpinner by remember { mutableStateOf(false) }
    LaunchedEffect(probingServerId) {
        if (probingServerId == null) {
            showServerSpinner = false
        } else {
            kotlinx.coroutines.delay(com.yaoahos.mypureplayer.ui.components.BUSY_SHOW_DELAY_MS)
            if (probingServerId != null) showServerSpinner = true
        }
    }
    LaunchedEffect(navigationPending) {
        if (navigationPending && !probingServer) {
            kotlinx.coroutines.delay(600)
            navigationPending = false
        }
    }
    // **闸门必须有兜底复位**（2026-12-09 修复「点共享位置没反应」）。
    //
    // 原来 `navigationPending` 的复位条件是 `!probingServer`，而 `probingServer`
    // 只在预检协程正常跑完时才会被置 null。一旦 `SmbClient.list` 挂住（服务端 上该共享
    // 已不存在、或网络半死时阻塞读不返回），两个标记会**同时永久为 true**，此后
    // `openServer` 第 193 行 `if (navigationPending || probingServer) return` 会把
    // 每一次点击都吞掉 —— 用户看到的就是「点这个共享位置完全没反应，只有切页正常」。
    //
    // 真机复现路径：点一个共享 → 该共享在 服务端 上已失效 → 预检阻塞 → 之后怎么点都无反应，
    // 且连转圈都不出现（因为 `showServerSpinner` 也在同一个死锁里）。
    // 这里加一个上限：超过 12 秒无论预检是否返回，都强制复位闸门，让用户能再次点击。
    LaunchedEffect(navigationPending, probingServerId) {
        if (!navigationPending && probingServerId == null) return@LaunchedEffect
        // 必须比上方预检的 20s 保险更长，否则探针还在飞就被强制复位，用户可再点一次
        // 叠出第二次连接；正常路径（成功/失败）都会自行清掉这两个标记。
        kotlinx.coroutines.delay(25_000L)
        if (navigationPending || probingServerId != null) {
            navigationPending = false
            probingServerId = null
        }
    }

    /**
     * 打开共享。
     *
     * 规则和「点视频进播放页」一致：**能打开才进**。缓存里已经有根目录（刚浏览过、
     * 或者上一次进来留下的）就直接跳，零等待；没有缓存就在原地探一次，无法访问时
     * 就地弹出说明，不压出一个空页面让用户再退一次。
     */
    fun openServer(server: SmbServer) {
        // 600ms 的转场闸门内的连点：转场正在进行，不需要任何提示。
        if (navigationPending || probingServer) return
        // 门口就把两种不可达挡掉：没有局域网链路（含「只有 VPN、没有 Wi-Fi」），
        // 或服务器不在当前网段。进去也只能看到错误态，不如在这里直接说清楚。
        com.yaoahos.mypureplayer.data.NetworkState
            .unreachableReason(server.name, server.host)
            ?.let { reason ->
                Alerts.error(reason, Alerts.Title.NETWORK)
                return
            }
        navigationPending = true
        fun go() = navController.navigateOnce(Routes.smb(server.id, server.rootPath))
        if (SmbClient.cachedList(server, server.rootPath) != null) {
            go()
            return
        }
        probingServerId = server.id
        scope.launch {
            val probed = try {
                // 不再用软件自设的 10 秒硬上限：连接慢（Wi-Fi 省电、服务端唤醒）
                // 时会把能连上的服务器误报成超时。耗时交给 SMB 协议自身超时兜底；
                // 这里只保留一个远大于最坏建连（8s）的保险，避免协程永久悬挂。
                kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    runCatching { SmbClient.list(server, server.rootPath) }
                } ?: Result.failure(java.util.concurrent.TimeoutException("预检超时"))
            } finally {
                // **无条件复位**：无论正常、异常还是超时，闸门都必须放开，
                // 否则后续点击会被永久吞掉（见上方 LaunchedEffect 的说明）。
                probingServerId = null
                navigationPending = false
            }
            val failure = probed.exceptionOrNull()
            when {
                failure != null -> Alerts.error(
                    SmbErrors.headline(server, failure),
                    Alerts.Title.LOCATION,
                )
                probed.getOrNull() == null -> Alerts.error(
                    "${server.name} 未响应连接请求",
                    Alerts.Title.LOCATION,
                )
                else -> go()
            }
        }
    }

    suspend fun reload() {
        refreshing = true
        Graph.servers.load()
        refreshing = false
    }

    val sortKey = remember(sortName) {
        runCatching { SortKey.valueOf(sortName) }.getOrDefault(SortKey.NAME)
    }
    val filtered = remember(servers, query, sortKey, ascending) {
        val base = servers.filter {
            query.isBlank() ||
                it.name.contains(query, ignoreCase = true) ||
                it.host.contains(query, ignoreCase = true) ||
                it.share.contains(query, ignoreCase = true)
        }
        val comparator: Comparator<SmbServer> = when (sortKey) {
            SortKey.DATE -> compareBy { it.id }
            else -> compareBy(NaturalOrder) { it.name }
        }
        base.sortedWith(if (ascending) comparator else comparator.reversed())
    }
    val filteredKeys = remember(filtered) { filtered.map { it.id.toString() } }
    val networkGridState = rememberRestoredGridState(filteredKeys, filteredKeys.isNotEmpty())
    val networkListState = rememberRestoredGridState(filteredKeys, filteredKeys.isNotEmpty())

    LaunchedEffect(Unit) { reload() }

    BackHandler(enabled = selection.active) { selection.exit() }

    // 搜索框的返回优先于退出页面：先收搜索框并清空关键词。
    // 必须写在上面那条 BackHandler 之后——多条同时启用时，后组合的先拿到事件。
    BackHandler(enabled = searchOpen) {
        searchOpen = false
        query = ""
    }

    // 网络页要做「目录里有没有视频」的递归探测，同样吃 SMB 往返延迟，
    // 停留期间保持 Wi-Fi 低延迟（离开自动释放）。
    val perfContext = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.DisposableEffect(Unit) {
        com.yaoahos.mypureplayer.data.WifiPerf.acquire(perfContext)
        onDispose { com.yaoahos.mypureplayer.data.WifiPerf.release() }
    }

    MainScaffold(
        topBar = {
            if (selection.active) {
                PageTopBar(
                    title = "已选择 ${selectedServers.size} 项",
                    subtitle = null,
                    onBack = { selection.exit() },
                    backIcon = Icons.Rounded.Close,
                    backLabel = "退出选择",
                    actions = {
                        val allSelected = servers.isNotEmpty() && selectedServers.size == servers.size
                        GlassIconButton(onClick = {
                            if (allSelected) selection.clear()
                            else selection.replaceAll(servers.map { it.id.toString() })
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
                    title = "网络视频",
                    subtitle = if (servers.isEmpty()) "添加 SMB 共享后即可直接播放" else "${servers.size} 个共享位置",
                    actions = {
                        // 没有共享位置时搜索/排序都没有对象，右上角只留返回键。
                        // 用全量 servers 而不是 filtered：搜索没命中时按钮必须还在，否则关不掉搜索。
                        if (servers.isNotEmpty()) {
                            GlassIconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                                Icon(Icons.Rounded.Search, contentDescription = "搜索")
                            }
                            GlassIconButton(onClick = {
                                sortDraft = MediaSortDraft(gridMode, sortName, ascending)
                                sortScrollSnapshotNetwork = if (gridMode)
                                    networkGridState.firstVisibleItemIndex to networkGridState.firstVisibleItemScrollOffset
                                else
                                    networkListState.firstVisibleItemIndex to networkListState.firstVisibleItemScrollOffset
                                sortSheetOpen = true
                            }) {
                                Icon(Icons.Rounded.Tune, contentDescription = "排列与排序")
                            }
                        }
                    },
                )
            }
        },
        bottomBar = {
            if (selection.active) {
                val canAct = selectedServers.isNotEmpty()
                SelectionActionBar(
                    actions = listOf(
                        SelectionAction(Icons.Rounded.Cloud, "打开", enabled = canAct && soloServer != null) {
                            soloServer?.let { openServer(it) }
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.NetworkCheck, "测试", enabled = canAct && soloServer != null) {
                            soloServer?.let { testing = it }
                            testNonce++
                            selection.exit()
                        },
                        SelectionAction(Icons.Rounded.Edit, "编辑", enabled = canAct && soloServer != null) {
                            if (soloServer != null) { editing = soloServer; sheetOpen = true }
                            selection.exit()
                        },
                        // 不再提供「创建副本」：新增时地址/账号/共享目录完全相同的条目
                        // 会就地合并成一条（见 ServerRepo.upsert），副本根本存不下来，
                        // 只会把原来那条改名成「xxx-副本」。需要另一个名字就直接编辑。
                        // 删除：单条与批量都要先过确认框（此处只记录目标，不直接删）
                        SelectionAction(Icons.Rounded.DeleteOutline, "删除", enabled = canAct, danger = true) {
                            pendingDelete = selectedServers.toList()
                        },
                    ),
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp),
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
        PullRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { scope.launchUi { reload() } },
            modifier = Modifier.fillMaxSize(),
        ) {
        Column(Modifier.fillMaxSize()) {
            if (searchOpen) {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    onClose = { searchOpen = false; query = "" },
                    placeholder = "搜索共享名称或地址",
                )
            }
            if (filtered.isEmpty()) {
                // 空态也要能下拉：这一页的下拉是「重新加载共享列表」，
                // 空列表恰恰是最需要重载的时候。纯 Column 收不到 nestedScroll 手势。
                ScrollableFill {
                    EmptyState(
                        icon = Icons.Rounded.Cloud,
                        title = if (servers.isEmpty()) "还没有网络共享" else "没有匹配的共享",
                    )
                }
            } else if (gridMode) {
                LazyVerticalGrid(
                    state = networkGridState,
                    columns = adaptiveMediaGridCells(),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = PageMetrics.HPad, end = PageMetrics.HPad, top = PageMetrics.ContentTopGap, bottom = PageMetrics.ContentBottomGap),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(filtered, key = { it.id }) { server ->
                        ServerGridCard(
                            server = server,
                            onClick = {
                                if (selection.active) selection.toggle(server.id.toString())
                                else flashClick { openServer(server) }
                            },
                            onLongClick = { selection.enter(server.id.toString()) },
                            selected = selection.contains(server.id.toString()),
                            selecting = selection.active,
                            lastPlayed = settings.lastRemotePlayedPath.startsWith(server.rootPath),
                        )
                    }
                }
            } else {
                // 与本地首页 / 网络文件夹页列表模式一致：宽屏用 listRowColumns() 分 2~3 列，
                // 手机强制单列。此前用 LazyColumn 单列铺满，平板上两侧留一大片空白。
                LazyVerticalGrid(
                    state = networkListState,
                    columns = listRowColumns(),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = PageMetrics.HPad, end = PageMetrics.HPad, top = PageMetrics.ContentTopGap, bottom = PageMetrics.ContentBottomGap),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(filtered, key = { it.id }) { server ->
                        ServerCard(
                            server = server,
                            onClick = {
                                if (selection.active) selection.toggle(server.id.toString())
                                else flashClick { openServer(server) }
                            },
                            onLongClick = { selection.enter(server.id.toString()) },
                            selected = selection.contains(server.id.toString()),
                            selecting = selection.active,
                            lastPlayed = settings.lastRemotePlayedPath.startsWith(server.rootPath),
                            pending = showServerSpinner && probingServerId == server.id,
                        )
                    }
                }
            }
        }
        }
        // 顶栏第三个图标会被挤出屏幕（所有尺寸都点不到），「添加共享」改放悬浮按钮
        GlassFab(
            onClick = { editing = null; sheetOpen = true },
            contentDescription = "添加共享",
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = FabInsets.margin, bottom = FabInsets.margin),
        )
        }
    }

    if (sheetOpen) {
        ServerEditSheet(
            initial = editing,
            onDismiss = { sheetOpen = false },
            onSaved = { sheetOpen = false },
        )
    }

    pendingDelete?.let { targets ->
        ConfirmDialog(
            title = if (targets.size == 1) "删除共享" else "删除共享位置",
            message = if (targets.size == 1) {
                "是否删除「${targets.first().name}」？已加入播放列表的条目不受影响。"
            } else {
                "是否删除选中的 ${targets.size} 个共享位置？已加入播放列表的条目不受影响。"
            },
            confirmText = "确定",
            destructive = true,
            onConfirm = {
                scope.launchUi {
                    targets.forEach {
                        SmbClient.invalidate(it.id)
                        Graph.servers.delete(it.id)
                    }
                    Notice.success(
                        if (targets.size == 1) "已删除共享" else "已删除 ${targets.size} 个共享",
                    )
                    pendingDelete = null
                    selection.exit()
                }
            },
            onDismiss = { pendingDelete = null },
        )
    }

    // 排序面板取消后还原滚动位置：必须等回滚的排序重组提交后再滚。
    // 原来在 onDismiss 里直接 scrollToItem(index, offset)，那时列表还是预览的
    // 新排序、回滚尚未生效，index 指向的是错的 item —— 就是"经常还原不准"的根因。
    var sortRestoreToken by remember { mutableStateOf(0) }
    LaunchedEffect(sortRestoreToken) {
        if (sortRestoreToken == 0) return@LaunchedEffect
        val (index, offset) = sortScrollSnapshotNetwork ?: return@LaunchedEffect
        if (gridMode) networkGridState.scrollToItem(index, offset)
        else networkListState.scrollToItem(index, offset)
        sortScrollSnapshotNetwork = null
    }

    if (sortSheetOpen) {
        SortLayoutSheet(
            onDismiss = {
                // 全站统一：取消按快照回滚排序与滚动位置，不留在页首。
                sortDraft?.let { draft ->
                    gridMode = draft.grid
                    sortName = draft.key
                    ascending = draft.ascending
                }
                // 只请求还原，真正滚动交给上面的 LaunchedEffect，待回滚重组后执行。
                // 确定时 onApply 已清空快照，这里不会误滚。
                if (sortScrollSnapshotNetwork != null) sortRestoreToken++
                sortDraft = null
                sortSheetOpen = false
            },
            initialGrid = gridMode,
            initialSort = sortKey,
            initialAscending = ascending,
            entries = listOf(SortKey.NAME, SortKey.DATE),
            onPreview = { grid, key, asc ->
                gridMode = grid
                sortName = key.name
                ascending = asc
                // 全站统一：预览即跳页首；按刚选中的布局模式选对应 state。
                scope.launch {
                    if (grid) networkGridState.scrollToItem(0) else networkListState.scrollToItem(0)
                }
            },
            onApply = { grid, key, asc ->
                gridMode = grid
                sortName = key.name
                ascending = asc
                sortDraft = null
                sortScrollSnapshotNetwork = null
                scope.launch {
                    if (grid) networkGridState.scrollToItem(0) else networkListState.scrollToItem(0)
                }
                scope.launchUi { Graph.settings.setNetworkLayout(grid, key.name, asc) }
            },
        )
    }

    testing?.let { server ->
        // 列表页的「测试」是已完成、可继续操作的轻量结果，成功与失败都走顶部提示。
        //
        // 这里和编辑面板的测试**同一通道**（都是 Notice），不存在"第一行内联、其余卡片"
        // 的分裂。面板早已换成 AppBottomSheet（应用内浮层、不盖提示条），原先那条
        // 「面板盖住提示条所以结果要留原地」的注释是过期理由，已删除。
        //
        // 唯一的"原地"提示是字段校验红框（地址框 isError）—— 那是另一种信息：
        // Material Design 的错误规范明确区分「输入错误」（标在字段上、持续到改正）
        // 与「操作结果」（临时提示条）。MUI / M3 的 TextField 都是 error + supportingText
        // 内联、请求结果走 Snackbar；NewPipe 同样把字段校验与请求失败分开处理。
        LaunchedEffect(server.id, testNonce) {
            val result = SmbClient.test(server)
            result.fold(
                onSuccess = { probe ->
                    val shares = probe.shares
                    if (server.share.isBlank() && shares.isNotEmpty()) {
                        Notice.success("「${server.name}」连接正常，找到 ${shares.size} 个共享")
                    } else {
                        Notice.success("「${server.name}」连接正常")
                    }
                },
                onFailure = { Notice.error("「${server.name}」无法连接：${SmbErrors.describe(server, it)}") },
            )
            testing = null
        }
    }

}

/** 网络位置统一使用云图标，列表与宫格保持同一视觉 */
@Composable
private fun NetworkArtwork(size: androidx.compose.ui.unit.Dp) {
    Icon(
        imageVector = Icons.Rounded.Cloud,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(size),
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ServerCard(
    server: SmbServer,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
    /** 最近播放的那个视频就在这个共享里：标题跟着上色，和视频卡用同一个网络色 */
    lastPlayed: Boolean = false,
    /** 正在对这个共享做首次连接探测：图位压半透明底 + 转圈（与宫格视图一致） */
    pending: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // 2026-12-17 用户定调：行高按「标题两行 + 地址一行」三行预算设计，不拥挤。
        // 与本地文件夹行同一套分档：窄 88×64（整行 84dp）、宽 132×84（整行 104dp）。
        val compact = maxWidth < 430.dp
        val slotWidth = if (compact) 88.dp else 132.dp
        val slotHeight = if (compact) 64.dp else 84.dp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (selecting) {
                        Modifier.selectionCardOutline(
                            selected = selected, selecting = true, pressed = pressed,
                        )
                    } else Modifier.mediaCardOutline(pressed)
                )
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                    onClickLabel = if (selecting) "选中/取消选择" else "打开",
                    onLongClick = onLongClick,
                    onLongClickLabel = "更多操作",
                    role = Role.Button,
                )
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 与文件夹列表行同一图位，图标裸展示、左侧严格对齐
            Box(
                Modifier.size(width = slotWidth, height = slotHeight),
                contentAlignment = Alignment.Center,
            ) {
                NetworkArtwork(size = slotHeight)
                // 首次连接探测中：与宫格视图同一套反馈，别让列表视图"点了没反应"
                if (pending) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (selecting) {
                    SelectionBadge(
                        selected, Modifier.align(Alignment.TopEnd).padding(2.dp),
                    )
                }
            }
            // 2026-12-17 用户定调：标题自动换行，标题 + 地址共用三行预算，总行数超过才截断。
            // 用单个 Text + 富文本，两段的**合计行数**才受同一个 maxLines 约束：
            // 标题短时地址可占两行（窄屏地址看全），标题占两行时地址自然收为一行。
            // 地址只报主机与共享目录：账号属于登录信息，摆在列表上等于把它当公告展示，
            // 而且它不能帮用户区分位置（同一台机器换账号也还是同一个位置）。
            val annotated = buildAnnotatedString {
                withStyle(
                    MaterialTheme.typography.titleSmall.toSpanStyle().copy(
                        // 与本地/历史里的「最近播放」同一个强调色（primary）
                        color = if (lastPlayed) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            androidx.compose.ui.graphics.Color.Unspecified
                        },
                    ),
                ) {
                    append(wrapText(server.name))
                }
                append("\n")
                withStyle(
                    MaterialTheme.typography.labelMedium.toSpanStyle().copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                ) {
                    append(wrapText(server.displayHost))
                }
            }
            Text(
                text = annotated,
                modifier = Modifier.weight(1f).padding(start = 12.dp, end = 8.dp),
                style = MaterialTheme.typography.titleSmall.copy(lineBreak = WrapLineBreak),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ServerGridCard(
    server: SmbServer,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean = false,
    selecting: Boolean = false,
    /** 最近播放的那个视频就在这个共享里：标题跟着上色，和视频卡用同一个网络色 */
    lastPlayed: Boolean = false,
    /**
     * 正在对这个共享做首次连接探测。
     *
     * 没有它的时候，点服务器卡片到真正跳进去之间可能有两三秒（要建 TCP、认证、
     * 列根目录），而界面**一点反馈都没有** —— 用户说的「进入网络连接时顿几秒没反应」。
     * 这段是网络 I/O，压不下去，但必须让用户看见在动。
     */
    pending: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    // 与视频 / 文件夹卡片完全同构：同一外框、同一 16:9 图形区、同一文字层级
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 100.dp
        // 与文件夹图标同一比例（0.72×卡宽），云图标和缩略图同一个体量
        val iconSize = (maxWidth * 0.72f).coerceIn(42.dp, 130.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (selecting) {
                        Modifier.selectionCardOutline(
                            selected = selected, selecting = true, pressed = pressed,
                        )
                    } else Modifier.mediaCardOutline(pressed)
                )
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                    onClickLabel = if (selecting) "选中/取消选择" else "打开",
                    onLongClick = onLongClick,
                    onLongClickLabel = "更多操作",
                    role = Role.Button,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 图形区与缩略图同尺寸：图标铺满这一块，卡片边界即内容边界
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f),
                contentAlignment = Alignment.Center,
            ) {
                NetworkArtwork(size = iconSize)
                // 首次连接探测中：图标位压一层半透明底 + 转圈。
                // 直接盖在图标上、不占额外布局，卡片尺寸不因此跳动。
                if (pending) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp),
                            strokeWidth = 2.5.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (selecting) {
                    SelectionBadge(
                        selected, Modifier.align(Alignment.TopEnd).padding(6.dp),
                    )
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 5.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    server.name,
                    style = if (compact) {
                        MaterialTheme.typography.labelMedium
                    } else {
                        MaterialTheme.typography.titleSmall
                    },
                    color = if (lastPlayed) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        androidx.compose.ui.graphics.Color.Unspecified
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    // 标题已经是主机地址了，副标题再重复一遍只是噪音，这里只留共享目录
                    server.share.ifBlank { server.displayHost },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServerEditSheet(
    initial: SmbServer?,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    // **地址校验改为输入框变红**，不再在面板里另写一行提示文字。
    //
    // 用户原话：「内联提示是否能改为把参数输入框变红警告」。这确实更贴合 Material
    // 的做法：M3 的 TextField 自带 `isError`（描边/标签变红 + 辅助文字），错误就标在
    // 出错的那个字段上，视线不用离开正在填的输入框；另起一行 Text 既重复又会被
    // 弹窗滚动区挤到看不见。
    //
    // buildServer() 只在 parsed.host 为空时返回 null，所以只有「服务器地址」需要标红。
    // 连接测试的成功/失败仍走顶部 Notice，与全站操作结果同一通道。
    // **必填校验改为点按钮时才发生**（用户 2026-12-09 定调）：
    // 打开面板不标红、按钮也不置灰；点了测试/保存发现地址为空才走顶部圆角提示卡片
    // （复用全站 Notice）+ 标红该框。面板是应用内浮层，根部 Notice 会盖在面板上方。
    val scope = rememberCoroutineScope()
    // 旧坏数据兜底：host 里若混入共享目录（例如历史修复后的 192.168.1.19 + share 2:1445），
    // 打开编辑时按 SmbInput 重新规整，避免再次保存把错位值落回去。
    val normalizedInitial = remember(initial) {
        if (initial == null) null else {
            val p = SmbInput.parse(initial.host)
            val fixed = SmbInput.repair(initial.host, initial.share)
            when {
                fixed != null -> initial.copy(
                    host = SmbInput.address(fixed),
                    share = fixed.share,
                )
                p.share.isNotBlank() -> initial.copy(
                    host = SmbInput.address(p),
                    share = initial.share.ifBlank { p.share },
                )
                // host 里出现「IP 少了末位 + 非空 share」形态：尝试按坏数据还原
                else -> {
                    val parts = initial.host.split('.')
                    val shareTrim = initial.share.trim()
                    if (parts.size == 4 && parts[3].length == 2 && shareTrim.matches(Regex("""^\d(?::\d{1,5})?$"""))) {
                        val fixed2 = SmbInput.repair(initial.host, shareTrim)
                        if (fixed2 != null) initial.copy(host = SmbInput.address(fixed2), share = fixed2.share)
                        else initial
                    } else initial
                }
            }
        }
    }
    var name by remember { mutableStateOf(normalizedInitial?.name.orEmpty()) }
    var nameError by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf(normalizedInitial?.host.orEmpty()) }
    var submitAttempted by remember { mutableStateOf(false) }
    val hostError = submitAttempted && host.isBlank()
    var share by remember { mutableStateOf(normalizedInitial?.share.orEmpty()) }
    var shareError by remember { mutableStateOf(false) }
    var user by remember { mutableStateOf(normalizedInitial?.username.orEmpty()) }
    var password by remember { mutableStateOf(normalizedInitial?.password.orEmpty()) }
    var testing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    // 已保存的密码是否因本机密钥变化而读不出来：换机/还原后界面只能看到空密码，
    // 不给诊断就会误以为自己记错了。保存成功后 Repo 会清掉这个标志，提示自动消失。
    val credentialKeyLost by Graph.servers.credentialKeyLost.collectAsStateWithLifecycle()

    // **改用全站统一的 AppBottomSheet**（原来是全项目唯一残留的 M3 ModalBottomSheet）。
    //
    // 换掉的理由不是"看起来差不多"，而是 M3 那套在这个表单上有四个实际代价
    // （完整说明见 AppBottomSheet.kt 文件头）：布局偏移挪面板导致每帧重排、进场弹簧
    // 尾段拖长、锚点随内容高度变化会重启动画、以及**它开的是独立窗口**
    // —— 独立窗口会盖住应用内的顶部提示条，本文件上面那句
    // 「测试结果也在这里显示一份」就是因为这个限制才写的。
    // 换到应用内浮层之后，材质、动画节奏与其它面板一致，也不再额外开窗（省 50~65ms）。
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                // 键盘弹出时整块内容让位并可以滚动：五个输入框 + 两个按钮在手机上
                // 撑不满一屏，不给滚动的话内容会被压在键盘下面、输入框被挤成一条
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (initial == null) "添加 SMB 共享" else "编辑 SMB 共享",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                "填共享地址与账号",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 「测试连接」抽成可复用动作：密码框键盘的 Done 键也走它，
            // 填完五个字段不用手动收起键盘再找按钮
            val runTest: () -> Unit = {
                val draft = buildServer(initial, name, host, share, user, password)
                if (draft == null) {
                    // 点按钮才校验：顶部圆角提示列出缺的必填项，并把地址框标红
                    submitAttempted = true
                    Notice.error("请填写：服务器地址")
                } else if (!testing) {
                    testing = true
                    scope.launchUi {
                        val result = SmbClient.test(draft)
                        testing = false
                        // **测试结果走顶部 Notice**（原来是面板内的 InlineResult）。
                        //
                        // 原来内联的唯一理由是「M3 ModalBottomSheet 是独立窗口，
                        // 会盖住应用内顶部的提示条」。面板已经换成 AppBottomSheet
                        // （应用内浮层，层级在 NoticeOverlay 之下），这个限制不存在了 ——
                        // 结果提示与全站其它操作（网络位置预检、SMB 目录打开）同一条通道，
                        // 用户不必在"有的失败弹顶部、有的写在表单里"之间来回适应。
                        //
                        // 顺带解决一个真实问题：成功时内联那行字会一直留在面板上，
                        // 用户改完地址再测、看到同一句「连接成功」会分不清是哪一次的结果。
                        // Notice 是瞬时提示，天然按次出现。
                        result.fold(
                            onSuccess = { probe ->
                                if (draft.share.isBlank()) {
                                    if (probe.hint == null && probe.shares.isNotEmpty()) {
                                        shareError = false
                                        Notice.success("连接成功，找到 ${probe.shares.size} 个共享")
                                    } else {
                                        // 地址和共享目录都没填，且服务器不允许枚举共享：
                                        // 这一步测试「通过」却进不去，必须直接指出缺共享目录。
                                        shareError = true
                                        Notice.error("请填写：共享文件夹（服务器不允许列出共享）")
                                    }
                                } else {
                                    Notice.success("连接成功")
                                }
                            },
                            onFailure = { Notice.error(SmbErrors.describe(it)) },
                        )
                    }
                }
            }

            OutlinedInput(
                value = name,
                onValueChange = { name = it; nameError = false },
                label = "名称（如：家庭服务器）",
                isError = nameError,
            )
            OutlinedInput(
                value = host,
                onValueChange = { host = it },
                label = "服务器地址（可粘贴完整路径）",
                isError = hostError,
                placeholder = "192.168.1.10 或 192.168.1.10/media",
                // 地址栏用 URI 键盘：. / : / \ 这些符号在第一屏，且不被输入法当普通文本纠错
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
            )
            OutlinedInput(
                value = share,
                onValueChange = { share = it; shareError = false },
                label = "共享文件夹（留空则列出服务器共享）",
                isError = shareError,
                placeholder = "media",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            )
            OutlinedInput(
                value = user,
                onValueChange = { user = it },
                label = "用户名（匿名访问留空）",
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            )
            OutlinedInput(
                value = password,
                onValueChange = { password = it },
                label = "密码",
                visualTransformation = if (showPassword) androidx.compose.ui.text.input.VisualTransformation.None
                else PasswordVisualTransformation(),
                trailing = {
                    PasswordEye(visible = showPassword) { showPassword = !showPassword }
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { runTest() }),
            )
            if (initial != null && credentialKeyLost) {
                Text(
                    "原密码因本机密钥变化无法还原，请重新输入后保存",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = (-4).dp),
                )
            }

            // **与 SortLayoutSheet 的按钮区逐字对齐**（2026-12-09）：
            // 两边都是 AppBottomSheet，按钮样式不该有两套。原来这里混用了两个组件 ——
            // 「测试」是裸 GlassDialogButton（文字走默认 bodyLarge 16sp），
            // 「保存」用 GlassButton（内部写死 labelLarge 14sp）—— 同一行里两个字号，
            // 和排列排序面板（两个都 16sp）也不一样。用户一眼就看出"字体不一样"。
            //
            // 现在两个都用 GlassDialogButton、文字都不写 style（跟随弹窗默认），
            // 间距 8dp、右对齐；面板 Column 统一的 12dp 间距正好与 SortLayoutSheet 一致，
            // 不再在密码框和按钮之间额外垫 12dp（那里曾出现 24dp 的大空档）。
            val draftNow = buildServer(initial, name, host, share, user, password)
            val unchanged = initial != null && draftNow != null &&
                draftNow.name == initial.name &&
                draftNow.host == initial.host &&
                draftNow.share == initial.share &&
                draftNow.username == initial.username &&
                draftNow.password == initial.password &&
                draftNow.domain == initial.domain
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GlassDialogButton(onClick = runTest, enabled = !saving) {
                    Text(if (testing) "测试中…" else "测试")
                }
                Spacer(Modifier.size(8.dp))
                GlassDialogButton(
                    onClick = {
                        val draft = buildServer(initial, name, host, share, user, password)
                        if (draft == null) {
                            submitAttempted = true
                            Notice.error("请填写：服务器地址")
                        } else if (!saving) {
                            scope.launchUi {
                                if (Graph.servers.nameTaken(draft.name, draft.id)) {
                                    nameError = true
                                    Notice.error("已存在同名 SMB 名称")
                                    return@launchUi
                                }
                                // 地址与共享目录都没填时，保存前必须先确认服务器真能列出共享；
                                // 否则会出现「保存成功、点进去却提示不允许列出共享」。
                                if (draft.share.isBlank()) {
                                    saving = true
                                    val result = SmbClient.test(draft)
                                    saving = false
                                    val probe = result.getOrNull()
                                    val failure = result.exceptionOrNull()
                                    if (failure != null) {
                                        // 连接/认证失败就如实报，不要伪装成「不允许列出共享」
                                        Notice.error(SmbErrors.describe(failure))
                                    } else if (probe == null || probe.hint != null || probe.shares.isEmpty()) {
                                        shareError = true
                                        Notice.error("请填写：共享文件夹（服务器不允许列出共享）")
                                    } else {
                                        shareError = false
                                        SmbClient.invalidate(draft.id)
                                        Graph.servers.upsert(draft)
                                        Notice.success(if (initial == null) "已添加共享" else "已保存修改")
                                        onSaved()
                                    }
                                } else {
                                    SmbClient.invalidate(draft.id)
                                    Graph.servers.upsert(draft)
                                    Notice.success(if (initial == null) "已添加共享" else "已保存修改")
                                    onSaved()
                                }
                            }
                        }
                    },
                    // 主操作在**最右**且用强调色，与「确定」同一位置、同一语气
                    tone = GlassButtonTone.Accent,
                    enabled = !saving && !testing && !unchanged,
                ) { Text(if (saving) "保存中…" else "保存") }
            }
        }
    }
}

private fun buildServer(
    initial: SmbServer?,
    name: String,
    host: String,
    share: String,
    user: String,
    password: String,
): SmbServer? {
    // 地址里可能带着 smb:// 前缀、\\ 反斜杠、端口，甚至整条路径，
    // 统一拆成 host + share，避免「地址填对了却报路径不存在」
    val parsed = SmbInput.parse(host)
    // 自定义端口必须跟着 host 一起存下去：只存 parsed.host 的话，
    // 用户填 192.168.3.6:1000 保存后端口就丢了，连接又退回 445。
    val cleanHost = SmbInput.address(parsed)
    if (parsed.host.isBlank()) return null
    val cleanShare = share.trim().trim('/').ifBlank { parsed.share }
    return SmbServer(
        id = initial?.id ?: 0L,
        name = name.trim().ifBlank { cleanHost },
        host = cleanHost,
        username = user.trim(),
        password = password,
        // 域输入框已移除；旧记录里的域在编辑保存时也一并清空
        domain = "",
        share = cleanShare,
    )
}

@Composable
private fun OutlinedInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    isError: Boolean = false,
    placeholder: String? = null,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation =
        androidx.compose.ui.text.input.VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
    keyboardOptions: androidx.compose.foundation.text.KeyboardOptions =
        androidx.compose.foundation.text.KeyboardOptions.Default,
    keyboardActions: androidx.compose.foundation.text.KeyboardActions =
        androidx.compose.foundation.text.KeyboardActions.Default,
) {
    GlassTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        isError = isError,
        placeholder = placeholder,
        visualTransformation = visualTransformation,
        trailingIcon = trailing,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        modifier = Modifier.fillMaxWidth(),
    )
}

