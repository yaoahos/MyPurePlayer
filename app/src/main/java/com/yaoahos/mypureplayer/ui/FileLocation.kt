package com.yaoahos.mypureplayer.ui

import com.yaoahos.mypureplayer.core.Formats
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.IssueText
import com.yaoahos.mypureplayer.data.LanMismatchException
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.NetworkState
import com.yaoahos.mypureplayer.data.NoLanException
import com.yaoahos.mypureplayer.data.SmbClient
import com.yaoahos.mypureplayer.data.SmbErrors
import com.yaoahos.mypureplayer.data.SmbPath
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.ui.components.Alerts

/**
 * 从播放列表 / 历史记录跳到视频所在的文件夹。
 *
 * 关键约定（用户明确要求）：**跳过去之后返回按目录树走，不再回到来源页**。
 * 本地与网络走**同一套压栈骨架**：先垫对应标签页（顺手把来源页剔出返回栈），
 * 再把「从外到内的目录目的地链」逐级压栈。进入动画只播一次（NavHost 只看最终栈顶），
 * 返回全靠逐级 popBackStack，不引入任何页内目录状态：
 *
 *  - 网络视频：链是共享根 → 目标目录的每一级，返回沿目录树退：
 *    最深目录 → 父目录 → … → 共享根 → 网络页。
 *  - 本地视频：本地只有两层（首页 + 一层文件夹），链里只放一个 localFolder 目的地；
 *    返回 pop 一次就回到带常驻底栏的首页 —— 与网络是同一套机制，只是链长为一。
 *  - 串流没有目录概念，不提供入口（[available] 返回 false）。
 *
 * 之所以要"垫标签页"：四个标签页是应用的根，先把来源页从栈里剔掉、落到对应标签，
 * 用户退完目录后站在一个有意义的位置，而不是凭空弹回历史 / 播放列表。
 */
object FileLocation {

    /** 该条目有没有可定位的目录。串流地址没有本地/网络文件夹。 */
    fun available(item: VideoItem): Boolean =
        item.source != MediaSource.STREAM && unavailableReason(item) == null

    /**
     * 条目已经「够不着」的原因；null 表示可以正常定位/播放。
     *
     * 本地只看文件在不在；网络看服务器是否还在配置里、路径是否仍落在共享目录内。
     * 不探测网络连通性：断网只是暂时打不开，配置没了才是这条记录真的失效。
     * 加入列表、在文件夹中显示、播放都共用这一个判断，避免各页面各查一套、结果不一致。
     */
    fun unavailableReason(item: VideoItem): String? {
        // **格式白名单不在支持范围内时，先于一切检查返回**（2026-13）。
        //
        // 为什么加在这里：历史记录里的条目是数据库快照，**绕过了列表层的
        // `Formats.isVideo` 过滤**。用户删掉 m2ts 支持后，那条旧记录还在，
        // 于是出现两个互相矛盾的提示：
        //   · 点「在文件夹中显示」→ 跳到目录页，目录页用白名单过滤掉了它，
        //     找不到就报「已删除」；
        //   · 点「播放」→ 播放预检只看文件在不在（文件确实还在服务器上），
        //     放行、进播放页，进去才失败。
        //
        // 同一个文件两个结论，用户会以为功能坏了。正确的事实是**第三件事**：
        // 「这个格式不再支持」。把它放在这里，三个入口（加入列表 / 在文件夹中显示 /
        // 播放）拿到的就是同一句话。
        //
        // 放最前面：它比「服务器被移除」「凭据失效」更根本 —— 那些是环境问题，
        // 换台服务器就能播；而格式不支持是这一条记录本身的属性。
        if (!Formats.isVideo(item.fileName)) return unsupportedFormatReason(item)
        return when (item.source) {
        MediaSource.LOCAL ->
            // 文案直接说「已删除」：之前写「原文件已不存在」，用户看到的第一反应是
            // 「不存在和删除了是不是两回事」，还得再确认一次。结论就是没了。
            if (localGone(item)) "${item.fileName} 已删除" else null

        MediaSource.SMB -> {
            val server = Graph.servers.forSmbItem(item.serverId, item.uri)
            if (server == null) "${item.fileName} 所属网络位置已移除"
            else {
                val folder = item.folderKey.ifBlank { item.uri.substringBeforeLast('/', "") }
                when {
                    folder.isBlank() -> "${item.fileName} 没有可用的文件夹信息"
                    !SmbPath.within(folder, server.rootPath) -> "${item.fileName} 已不在当前共享文件夹内"
                    // 账号密码失效曾只在进入目录后才暴露，用户白跑一趟；已记录的认证
                    // 失败在这里直接拦下。重新保存服务器配置会清掉这条记录。
                    SmbClient.knownAuthFailure(server.id) != null ->
                        "${item.fileName} 的网络凭据未通过验证"
                    else -> null
                }
            }
        }

        // 串流没有目录可定位，但**条目本身可能已经不在了**（串流被删、地址被改）。
        // 以前这里无条件 null，于是删掉串流后，历史 / 正在播放里的旧记录加入列表
        // 会「成功」，直到点开播放才失败 —— 与本地「已删除」不是同一套判定。
        MediaSource.STREAM ->
            if (Graph.streams.isAlive(item.id, item.uri)) null else "${item.fileName} 已删除"
        }
    }

    /**
     * 「这个格式不再支持」的统一文案。
     *
     * 三个入口共用一句话（见 [unavailableReason] 的注释）：历史页的「在文件夹中显示」、
     * 播放列表的可用性判断、播放前的预检。以前这里各有各的说法 ——
     * 一边说「已删除」、一边进播放页报错，用户无从判断到底哪句是真的。
     */
    fun unsupportedFormatReason(item: VideoItem): String =
        "${item.fileName} 的格式已不再支持"

    /**
     * 本地条目对应的文件是不是已经不在了。
     *
     * 历史 / 播放列表里的记录只存路径，文件可能被别的应用删掉、被清理软件扫走、
     * 或者整张卡拔了。**任何操作动手之前都要先问一句**：不查的话，用户会看到
     * 「加入列表成功」，点播放才发现根本没有这个文件。
     *
     * 判定统一交给 [LocalVideoRepo.isAlive]：能打开才算在。以前这里用
     * `File.exists()`、播放那边用 `canRead()` / content uri，同一条记录会得出
     * 两种结论 —— 用户看到「播放说已删除、加入列表却成功」。
     */
    fun localGone(item: VideoItem): Boolean {
        if (item.source != MediaSource.LOCAL) return false
        return !Graph.local.isAlive(item)
    }

    /**
     * 目标视频的稳定标识，随路由传到目录页用于高亮。
     *
     * 本地 MediaStore 行 id 重扫后会变，不能用；真实路径与文件名稳定。SMB 的 uri 即
     * `smb://host/share/.../文件名`，目录页重新列目录时一致。三者都带上，[matches] 任一
     * 命中即可，避免某个字段在历史快照里缺失导致高亮落空。
     */
    fun focusKeyOf(item: VideoItem): String = when (item.source) {
        MediaSource.SMB -> item.uri.ifBlank { item.fileName }
        MediaSource.LOCAL -> item.localPath?.takeIf { it.isNotBlank() }
            ?: item.uri.takeIf { it.isNotBlank() }
            ?: item.fileName
        MediaSource.STREAM -> ""
    }

    /** 目录页里的条目是否就是 focus 指向的目标；uri / 真实路径 / 文件名任一命中。 */
    fun matches(item: VideoItem, focus: String): Boolean {
        if (focus.isBlank()) return false
        return item.uri.equals(focus, true) ||
            item.localPath?.equals(focus, true) == true ||
            item.fileName.equals(focus, true)
    }

    /**
     * 动手前的一次真实检查：返回不可达的原因，null 表示可以继续。
     *
     * [unavailableReason] 只看配置与路径，回答的是「这条记录还有没有归属」；这里再往下
     * 走一步，确认目标此刻真的还在 —— 网络条目列一次目录（`SmbClient.list` 自带缓存，
     * 刚浏览/刚播过就不会再连服务器），目录打不开、或列表里已经找不到这个文件，都算失效。
     *
     * 之所以要「先查再跳」：以前点「在文件夹中显示」直接进目录，进去才由目录页报
     * 「列目录失败」或显示一个空文件夹，用户白跑一趟还分不清是网络问题还是文件没了。
     * 本地只补一项文件夹归属检查（媒体库按 bucket 归类，bucket 号为空就无处可去）。
     */
    suspend fun verify(item: VideoItem): String? {
        unavailableReason(item)?.let { return it }
        return when (item.source) {
            MediaSource.LOCAL ->
                if (item.folderKey.isBlank()) "${item.fileName} 缺少所在文件夹的信息" else null

            MediaSource.SMB -> {
                val server = Graph.servers.forSmbItem(item.serverId, item.uri)
                    ?: return "${item.fileName} 所属网络位置已移除"
                val folder = item.folderKey.ifBlank { item.uri.substringBeforeLast('/', "") }
                if (folder.isBlank()) return "${item.fileName} 没有可用的文件夹信息"
                val entries = runCatching { SmbClient.list(server, folder) }.getOrElse { e ->
                    // 打不开目录时也要说清是谁的问题：只写「无法访问该目录」，
                    // 用户不知道是哪一条记录，还得回头再找一遍。
                    return if (e is NoLanException) {
                        "${item.fileName}：当前没有连接局域网"
                    } else {
                        "${item.fileName}：${SmbErrors.describe(server, e)}"
                    }
                }
                val present = SmbClient.toVideoItems(server, entries, folder)
                    .any { it.id == item.id || matches(it, focusKeyOf(item)) }
                // 目录能列出、里面没有它 —— 就是被删了。以前写「已不在该目录」，
                // 用户以为是记录和目录对不上，实际文件已经没了。
                if (present) null else "${item.fileName} 已删除"
            }

            MediaSource.STREAM -> null
        }
    }

    /**
     * 只看内存缓存的快速判定，供「批量加入列表」这种不适合逐条联网的场合使用。
     *
     * 与 [verify] 的区别：缓存里没有这份目录列表时**放行**（当作未知），不主动连服务器。
     * 理由是一次加入可能带几十条，逐条列目录会把界面拖住几十秒；而刚刚浏览过、
     * 刚播过的目录几乎一定在缓存里（5 分钟内），足以挡住「文件刚被删、马上加入」的场景。
     */
    fun unavailableInCache(item: VideoItem): String? {
        unavailableReason(item)?.let { return it }
        if (item.source != MediaSource.SMB) return null
        val server = Graph.servers.forSmbItem(item.serverId, item.uri) ?: return null
        // 网络不通时不必再查缓存：**加入列表本身不需要联网，但加入后一定播不了**。
        // 以前这里只看目录缓存，断网时缓存还在，于是「网络视频能被加进列表，
        // 点开却报超时」。与起播预检用同一口径，两个动作给出同一个结论。
        // 判定是纯本机的（读 LinkProperties），不联网，批量也不会卡。
        NetworkState.unreachableReason(server.name, server.host)?.let { return it }
        val folder = item.folderKey.ifBlank { item.uri.substringBeforeLast('/', "") }
        if (folder.isBlank()) return null
        val entries = SmbClient.cachedList(server, folder) ?: return null
        val present = SmbClient.toVideoItems(server, entries, folder)
            .any { it.id == item.id || matches(it, focusKeyOf(item)) }
        return if (present) null else "${item.fileName} 已删除"
    }

    /**
     * 批量加入列表前的**真实**校验：返回每条的失败原因（null = 可以加入）。
     *
     * 为什么不能只查缓存：[unavailableInCache] 在「这份目录没缓存」时是放行的（当作未知），
     * 于是 Wi-Fi 正常、但刚在 服务端 上删掉文件、应用这边还没重新列过目录时，条目照样
     * 能加进播放列表 —— 用户点开才发现没了，且过程中**没有任何提示**。
     * 这条路径以前为了不卡界面而选择"宁可放过"，代价正好落在这类场景上。
     *
     * 现在的做法：**按目录分组，每个目录只真实列一次**（force 绕过 5 分钟缓存）。
     * 一次加入通常来自同一个目录，代价就是一次列目录的网络往返；跨多个目录时最多
     * 每目录一次，仍然远小于「逐条探测」。调用方应同时显示进度提示。
     *
     * 目录列不出来（服务器关机、超时）时把原因给这一组的每一条：用户至少知道
     * 现在加不进去，而不是加进去一堆打不开的东西。
     */
    suspend fun verifyBatch(items: List<VideoItem>): Map<VideoItem, String> {
        val out = HashMap<VideoItem, String>()
        // 先做零成本判定：配置层（服务器移除、越界）、网络层（断网、网段不符）、本地文件。
        val rest = ArrayList<VideoItem>()
        items.forEach { item ->
            val quick = unavailableReason(item) ?: networkOnlyReason(item)
            if (quick != null) out[item] = quick else rest += item
        }
        if (rest.isEmpty()) return out

        // 本地条目：真的去打开一次（isAlive 已经是唯一口径）。
        rest.filter { it.source == MediaSource.LOCAL }.forEach { item ->
            if (localGone(item)) out[item] = IssueText.gone(item.fileName)
        }

        // 网络条目：按「服务器 + 目录」分组，每组列一次。
        rest.filter { it.source == MediaSource.SMB }
            .groupBy { item ->
                val server = Graph.servers.forSmbItemWithin(item.serverId, item.uri, item.folderKey)
                val folder = item.folderKey.ifBlank { item.uri.substringBeforeLast('/', "") }
                (server?.id ?: -1L) to folder
            }
            .forEach { (groupKey, group) ->
                val (serverId, folder) = groupKey
                val server = group.firstNotNullOfOrNull { item ->
                    Graph.servers.forSmbItemWithin(item.serverId, item.uri, item.folderKey)
                }
                if (server == null || serverId < 0L) {
                    group.forEach { out[it] = IssueText.serverRemoved(it.fileName) }
                    return@forEach
                }
                if (folder.isBlank()) {
                    group.forEach { out[it] = IssueText.noDirInfo(it.fileName) }
                    return@forEach
                }
                val entries = runCatching { SmbClient.list(server, folder, force = true) }
                    .getOrElse { e ->
                        // 缺共享名 / 越界等已经在前面的零成本判定里拦掉了，走到这里
                        // 基本都是网络类失败：整组给同一个原因（网络问题不属于某一条）。
                        val reason = if (e is NoLanException) {
                            IssueText.noLan(server.name)
                        } else if (e is LanMismatchException) {
                            IssueText.notInLan(server.name)
                        } else {
                            SmbErrors.describe(server, e)
                        }
                        group.forEach { out[it] = reason }
                        return@forEach
                    }
                val present = SmbClient.toVideoItems(server, entries, folder)
                val ids = present.mapTo(HashSet()) { it.id }
                val keys = present.mapTo(HashSet()) { focusKeyOf(it).lowercase() }
                group.forEach { item ->
                    val hit = item.id in ids ||
                        focusKeyOf(item).takeIf { it.isNotBlank() }?.lowercase()?.let {
                            it in keys || present.any { p -> matches(p, focusKeyOf(item)) }
                        } == true
                    if (!hit) out[item] = IssueText.gone(item.fileName)
                }
            }
        return out
    }

    /**
     * 只看网络可达性（不发请求）：断网、或服务器不在当前网段。
     *
     * 单独抽出来是因为加入列表、起播、目录页三处都要用同一句话，
     * 而它们各自对「还有没有别的毛病」的关心程度不同。
     */
    fun networkOnlyReason(item: VideoItem): String? {
        if (item.source != MediaSource.SMB) return null
        val server = Graph.servers.forSmbItem(item.serverId, item.uri) ?: return null
        return NetworkState.unreachableReason(server.name, server.host)
    }

    /**
     * 一句原因该配哪个弹窗标题。
     *
     * 以前每处调用自己 if/else 猜：`reason.contains("Wi-Fi")||contains("局域网")` 命中
     * 网络类，其余条目只要来源是 SMB 就给「网络位置无法访问」—— 于是「〈文件名〉已删除」
     * 被配上了「网络位置无法访问」，标题和正文互相打脸（真机上就是这样弹的）。
     *
     * 标题存在的意义是让人一眼知道该做什么，所以按**原因语义**判，而不是按条目来源：
     *  - 与网络有关（网段、连接、超时、凭据）→ NETWORK / LOCATION；
     *  - 文件本身没了 / 缺目录信息 → FILE；
     *  - 其余 → OPERATION。
     */
    fun titleFor(reason: String, item: VideoItem?): String = when {
        reason.contains(IssueText.GONE_SHORT) ||
            reason.contains("已删除") ||
            reason.contains("缺少") ||
            reason.contains("没有可用的文件夹") ||
            reason.contains("已不在当前共享文件夹内") -> Alerts.Title.FILE

        reason.contains("Wi-Fi") ||
            reason.contains("局域网") ||
            reason.contains("凭据") ||
            reason.contains("超时") ||
            reason.contains("无法连接") ||
            reason.contains("网络不通") -> Alerts.Title.NETWORK

        item?.source == MediaSource.SMB -> Alerts.Title.LOCATION
        else -> Alerts.Title.OPERATION
    }

    fun open(navController: NavHostController, item: VideoItem) {
        // 一律先判可用性再跳：以前 SMB 走顶部提示条、本地走弹窗，同一个动作两种反馈；
        // 而且调用方可能没经过 available() 就进来（例如直接点详情里的入口）。
        val reason = unavailableReason(item)
        if (reason != null) {
            Alerts.error(reason, titleFor(reason, item))
            return
        }
        // 统一只做两件事：算好「垫底标签页 + 从外到内的目录目的地链」，然后共用一段压栈。
        // 返回时全交给 NavHost 逐级 pop；本地链长 1、网络链长 N，机制完全一致。
        val (tabRoute, folderChain) = when (item.source) {
            MediaSource.SMB -> {
                // 这几处以前是裸 return：条件不满足时点了毫无反应，用户以为按钮坏了。
                // 能走到这里说明 unavailableReason 没拦住，但配置信息仍可能不全，
                // 一律给一句明确的失败原因，不再静默退出。
                val server = Graph.servers.forSmbItem(item.serverId, item.uri)
                if (server == null) {
                    Alerts.error(
                        IssueText.serverRemoved(item.fileName),
                        titleFor(IssueText.serverRemoved(item.fileName), item),
                    )
                    return
                }
                val folder = item.folderKey.ifBlank { item.uri.substringBeforeLast('/', "") }
                if (folder.isBlank()) {
                    Alerts.error(
                        IssueText.noDirInfo(item.fileName),
                        titleFor(IssueText.noDirInfo(item.fileName), item),
                    )
                    return
                }
                // focus 带的是目标视频的稳定标识（uri / 真实路径 / 文件名），只有最深的
                // 目标目录那一层需要高亮；中间的各级目录传空，避免返回时父目录也亮着。
                val chain = SmbPath.chainFromRoot(server.rootPath, folder)
                val last = chain.lastIndex
                Routes.NETWORK to chain.mapIndexed { index, path ->
                    Routes.smb(server.id, path, focus = if (index == last) focusKeyOf(item) else "")
                }
            }

            MediaSource.LOCAL -> {
                val folder = item.folderKey
                if (folder.isBlank()) {
                    Alerts.error(
                        IssueText.noFolder(item.fileName),
                        titleFor(IssueText.noFolder(item.fileName), item),
                    )
                    return
                }
                Routes.LOCAL to listOf(Routes.localFolder(folder, focus = focusKeyOf(item)))
            }

            MediaSource.STREAM -> {
                Alerts.error("串流地址没有可定位的文件夹", Alerts.Title.LOCATION)
                return
            }
        }

        // 先把对应标签垫在栈底并把来源页剔掉，落点固定在该标签页。
        navController.navigateOnce(tabRoute) {
            popUpTo(navController.graph.findStartDestination().id) { inclusive = false }
            launchSingleTop = true
        }
        // 从外到内逐级压目录；返回栈本身即目录树历史，按返回键逐级 pop 露出父目录。
        // allowChained = true：这是「一次性逐级压栈」，必须绕过 navigateOnce 的
        // 同模式去重，否则只有第一级会进去、返回栈断掉（见 NavExt 注释）。
        folderChain.forEach { path -> navController.navigateOnce(path, allowChained = true) }
    }
}
