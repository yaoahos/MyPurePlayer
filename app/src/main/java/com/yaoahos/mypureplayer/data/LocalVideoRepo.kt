package com.yaoahos.mypureplayer.data

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yaoahos.mypureplayer.core.Formats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** 本地文件夹分组 */
data class FolderGroup(
    val key: String,
    val name: String,
    val videos: List<VideoItem>,
)

/**
 * 本地视频库：通过 MediaStore 扫描，只保留视频扩展名白名单内的条目。
 * 音频、图片、文档一律不会进入列表。
 */
class LocalVideoRepo(private val context: Context) {

    private val _videos = MutableStateFlow<List<VideoItem>>(emptyList())
    val videos: StateFlow<List<VideoItem>> = _videos.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    /** 后台校验死条目用；不占用扫描主路径，避免进文件夹被 File.exists() 拖慢 */
    private val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * @param silent 静默扫描：不切换 [_scanning]，用于切 tab / ON_RESUME / 首次加载，
     *   避免明明内容没变却闪一下顶部转圈。只有用户主动下拉刷新才传 false 显示转圈。
     */
    suspend fun scan(silent: Boolean = false): Int = withContext(Dispatchers.IO) {
        if (!silent) {
            _scanning.value = true
            // 主动下拉：先让系统把刚落盘、尚未索引的文件收进媒体库，再查库。
            // 下载器/第三方文件管理器写入的文件不一定会通知媒体库，只 query
            // MediaStore 的话刷新一万次也看不到新视频（实测 Download 里 6.7GB
            // 的 mp4 两天没进媒体库）。等回调落定再查，保证一次下拉就能看到。
            ensureMediaIndexed(wait = true)
        } else {
            // 静默路径（回页/操作后）：不挡列表，异步补一次扫描，扫完自动再刷一次。
            ensureMediaIndexed(wait = false)
        }
        try {
            publishFromMediaStore()
        } finally {
            if (!silent) _scanning.value = false
        }
    }

    /**
     * 从媒体库取一次并发布给界面。媒体扫描完成后的补刷新也走这里：
     * 不能再调 [scan]，否则会重新进入 [ensureMediaIndexed]，慢扫描超过节流窗口时
     * 会一轮接一轮地反复扫公共目录。
     */
    private suspend fun publishFromMediaStore(): Int = withContext(Dispatchers.IO) {
        try {
            val settingsNow = Graph.settings.freshSnapshot()
            val onlySelected = settingsNow.scanSelectedFolders
            // 开启了「指定扫描范围」但一个都没选：本地视频就是空，不再把全盘结果漏出来
            val selectedRoots = if (onlySelected) {
                settingsNow.scanFolderPaths.map { it.trimEnd('/') }.filter(String::isNotBlank)
            } else emptyList()
            val selectedVideos = if (onlySelected) settingsNow.scanVideoPaths else emptySet()
            if (onlySelected && selectedRoots.isEmpty() && selectedVideos.isEmpty()) {
                if (_videos.value.isNotEmpty()) _videos.value = emptyList()
                return@withContext 0
            }
            val all = queryMediaStore()
            val base = if (onlySelected) {
                all.filter { item ->
                    val path = item.localPath ?: return@filter false
                    path in selectedVideos ||
                        selectedRoots.any { root -> path == root || path.startsWith("$root/") }
                }
            } else all
            val folderKeys = base.mapNotNull { item ->
                item.localPath?.substringBeforeLast('/')?.let { dir -> dir to item.folderKey }
            }.toMap()
            val found = if (settingsNow.showDotHiddenVideos || settingsNow.showNomediaVideos) {
                val knownPaths = base.mapNotNull { it.localPath }.toHashSet()
                val roots = if (onlySelected) selectedRoots.map(::File) else hiddenScanRoots()
                val extras = if (onlySelected) {
                    selectedVideos.mapNotNull { path ->
                        val file = File(path)
                        if (!file.isFile || !file.canRead() || path in knownPaths ||
                            !Formats.isVideo(file.name) ||
                            excludedFromHiddenScan(file)
                        ) return@mapNotNull null
                        val dotFile = HiddenScanPolicy.isHiddenFileName(file.name)
                        val dotDir = HiddenScanPolicy.isHiddenPath(path.substringBeforeLast('/'))
                        val nomedia = HiddenScanPolicy.hasNomedia(file.parentFile ?: return@mapNotNull null)
                        val allowed = (dotFile || dotDir) && settingsNow.showDotHiddenVideos ||
                            nomedia && settingsNow.showNomediaVideos
                        if (allowed) file.toHiddenVideoItem(file.length(), folderKeys) else null
                    }
                } else emptyList()
                (base + extras + scanHiddenVideos(settingsNow, knownPaths + selectedVideos, folderKeys, roots))
                    .distinctBy { it.localPath ?: it.id }
                    .sortedByDescending { it.dateModified }
            } else base
            // 切 tab / ON_RESUME 会重复扫描。内容没变时不替换列表对象，
            // 避免整页重组造成"切到首页闪一下"。只有真正增删/改动才更新。
            if (found != _videos.value) _videos.value = found
            // **延迟复核放到后台**（2026-12-15）：云同步可能在几小时后、甚至应用
            // 重启后才把已删除的文件放回原路径。持久清单由删除/隐藏时登记，每次
            // 本地扫描顺手复核（清单为空只做一次 File.exists）。必须放在列表发布
            // 之后并异步执行：清单条目多时逐条 stat 较慢，不能拖住列表刷新。
            verifyScope.launch { runCatching { CloudRestoreWatch.checkPending(context) } }
            // 死条目校验放到后台：旧实现在扫描主路径上逐条 File.exists()，
            // SD 卡休眠 / 媒体库很大时会把「进文件夹」拖成几十秒（用户反馈的
            // 「偶尔刷新几十秒才展示」）。现在列表先出，再异步摘掉不存在的条目。
            verifyScope.launch { dropMissing(found) }
            found.size
        } catch (e: SecurityException) {
            android.util.Log.w("LocalVideoRepo", "扫描被拒绝", e)
            _videos.value.size
        } catch (t: Throwable) {
            android.util.Log.e("LocalVideoRepo", "扫描失败", t)
            _videos.value.size
        }
    }

    /**
     * 「指定扫描范围」选择页的候选视频：按当前两个隐藏开关全量算出本机所有
     * 可见视频，**不受 scanSelectedFolders / 已选集合影响**。
     *
     * 选择页只展示这些候选视频所在的文件夹，因此不会出现「选进去却没有视频」的
     * 空文件夹；同时隐藏目录 / 点开头文件的可见性完全跟随那两个显示开关，
     * 与本地列表的口径一致。
     */
    suspend fun scanCandidates(): List<VideoItem> = withContext(Dispatchers.IO) {
        try {
            val settingsNow = Graph.settings.freshSnapshot()
            val base = queryMediaStore()
            if (settingsNow.showDotHiddenVideos || settingsNow.showNomediaVideos) {
                val knownPaths = base.mapNotNull { it.localPath }.toHashSet()
                val folderKeys = base.mapNotNull { item ->
                    item.localPath?.substringBeforeLast('/')?.let { dir -> dir to item.folderKey }
                }.toMap()
                (base + scanHiddenVideos(settingsNow, knownPaths, folderKeys, hiddenScanRoots()))
                    .distinctBy { it.localPath ?: it.id }
                    .sortedByDescending { it.dateModified }
            } else {
                base
            }
        } catch (e: SecurityException) {
            android.util.Log.w("LocalVideoRepo", "候选扫描被拒绝", e)
            emptyList()
        } catch (t: Throwable) {
            android.util.Log.e("LocalVideoRepo", "候选扫描失败", t)
            emptyList()
        }
    }

    private var lastMediaScanAt = 0L

    /**
     * 让系统媒体库收一遍公共视频目录。
     *
     * 只查 MediaStore 是不够的：下载器、浏览器、第三方文件管理器写进 Download 的
     * 文件不一定发 MEDIA_SCANNER_SCAN_FILE，媒体库里就一直没有这条记录。app 的
     * 下拉刷新以前只是重新 query，于是「文件在、列表里永远没有」。
     *
     * 扫描主目录（Download/DCIM/Movies/Pictures）而不是遍历全盘：MediaScanner
     * 自己会递归，且这些正好是视频会落盘的地方。节流防止切 tab / 操作后刷新
     * 反复扫描公共目录。
     */
    private suspend fun ensureMediaIndexed(wait: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastMediaScanAt < MEDIA_SCAN_MIN_GAP_MS) return
        lastMediaScanAt = now
        val paths = listOf(
            Environment.DIRECTORY_DOWNLOADS,
            Environment.DIRECTORY_DCIM,
            Environment.DIRECTORY_MOVIES,
            Environment.DIRECTORY_PICTURES,
        ).mapNotNull { type ->
            runCatching { Environment.getExternalStoragePublicDirectory(type)?.absolutePath }
                .getOrNull()
                ?.takeIf { File(it).isDirectory }
        }.distinct().toTypedArray()
        if (paths.isEmpty()) return

        // MediaScannerConnection.scanFile 内部 new Handler()，必须在有 Looper 的
        // 线程调用；IO 协程没有 Looper，所以切到 Main 发起。挂起的是协程，不阻塞主线程。
        val scanAndWait: suspend () -> Unit = {
            withContext(Dispatchers.Main) {
                withTimeoutOrNull(MEDIA_SCAN_WAIT_MS) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        val left = AtomicInteger(paths.size)
                        MediaScannerConnection.scanFile(context, paths, null) { _, _ ->
                            if (left.decrementAndGet() == 0 && cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
        }
        if (wait) {
            scanAndWait()
        } else {
            verifyScope.launch {
                scanAndWait()
                // 扫描让新条目进了媒体库，此时再查一次才拿得到；silent 不闪转圈。
                // 直接查库发布，不走 scan()，避免再触发一轮媒体扫描。
                publishFromMediaStore()
            }
        }
    }

    /**
     * 隐藏视频的补充扫描（由「.nomedia 忽略」「. 开头隐藏」两个开关分别控制）。
     *
     * `.nomedia` 目录与 `.` 开头的文件/目录都不在 MediaStore 中，只能文件遍历；
     * 借鉴两阶段并行扫描：先递归收集候选文件（只 readdir），再固定线程池并行 stat。
     * 同目录的隐藏视频复用 MediaStore 条目的 folderKey，避免被拆成两个文件夹。
     */
    private suspend fun scanHiddenVideos(
        settingsNow: AppSettings,
        knownPaths: Set<String>,
        folderKeys: Map<String, String>,
        roots: List<File>,
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        if (!settingsNow.showDotHiddenVideos && !settingsNow.showNomediaVideos) return@withContext emptyList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !Environment.isExternalStorageManager()
        ) return@withContext emptyList()

        val batches = mutableListOf<List<File>>()
        for (root in roots) {
            collectHiddenBatches(
                root, 0, inNomedia = false, inDotHidden = false,
                showNomedia = settingsNow.showNomediaVideos,
                showDotHidden = settingsNow.showDotHiddenVideos,
                into = batches,
            )
        }
        if (batches.isEmpty()) return@withContext emptyList()

        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val out = java.util.Collections.synchronizedList(ArrayList<VideoItem>())
        try {
            for (batch in batches) {
                pool.execute {
                    for (file in batch) {
                        val path = file.absolutePath
                        if (path in knownPaths) continue
                        val size = runCatching { file.length() }.getOrDefault(0L)
                        if (size <= 0L) continue
                        out.add(file.toHiddenVideoItem(size, folderKeys))
                    }
                }
            }
        } finally {
            pool.shutdown()
            runCatching { pool.awaitTermination(15, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val items = out.toList()
        // 隐藏视频不在 MediaStore 中，后台补齐时长与缩略图，避免列表上长时间空白
        if (items.isNotEmpty()) {
            verifyScope.launch {
                // 只补时长；缩略图交给卡片按可见性请求，避免后台提前失败留下失败记录
                items.forEach { item ->
                    com.yaoahos.mypureplayer.media.Thumbnails.ensureDuration(context, item)
                }
            }
        }
        items
    }

    private fun hiddenScanRoots(): List<File> {
        val roots = linkedSetOf<String>()
        Environment.getExternalStorageDirectory().absolutePath.let { roots += it }
        context.getExternalFilesDirs(null).filterNotNull().forEach { dir ->
            val path = dir.absolutePath
            val cut = path.substringBefore("/Android/", "")
            if (cut.isNotBlank() && cut != path) roots += cut
        }
        return roots.map { File(it) }.filter { it.isDirectory }
    }

    private fun collectHiddenBatches(
        dir: File,
        depth: Int,
        inNomedia: Boolean,
        inDotHidden: Boolean,
        showNomedia: Boolean,
        showDotHidden: Boolean,
        into: MutableList<List<File>>,
    ) {
        if (depth > 8) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        val nomediaHere = inNomedia || (showNomedia && HiddenScanPolicy.hasNomedia(dir))
        val dotHere = inDotHidden || (showDotHidden && HiddenScanPolicy.isDotHiddenFolder(dir))
        val here = mutableListOf<File>()
        for (child in children) {
            if (excludedFromHiddenScan(child)) continue
            if (child.isDirectory) {
                collectHiddenBatches(
                    child, depth + 1, nomediaHere, dotHere, showNomedia, showDotHidden, into,
                )
            } else if (child.isFile && Formats.isVideo(child.name)) {
                val byNomedia = showNomedia && nomediaHere
                val byDot = showDotHidden &&
                    (dotHere || HiddenScanPolicy.isHiddenFileName(child.name))
                if (byNomedia || byDot) here += child
            }
        }
        if (here.isNotEmpty()) into += here
    }

    /** 回收站、保险箱、应用私有目录与系统残留目录一律不进入隐藏扫描 */
    private fun excludedFromHiddenScan(file: File): Boolean =
        HiddenScanPolicy.excludedPath(file.absolutePath, context.packageName)

    private fun File.toHiddenVideoItem(size: Long, folderKeys: Map<String, String>): VideoItem {
        val uri = android.net.Uri.fromFile(this).toString()
        val folder = parentFile
        val folderPath = folder?.absolutePath.orEmpty()
        return VideoItem(
            id = uri,
            title = Formats.stripExtension(name),
            fileName = name,
            uri = uri,
            source = MediaSource.LOCAL,
            sizeBytes = size,
            dateModified = lastModified(),
            folderName = folder?.name.orEmpty(),
            // 与同目录的 MediaStore 条目共用分组键，避免隐藏视频单独成一组
            folderKey = folderKeys[folderPath] ?: folderPath,
            localPath = absolutePath,
        )
    }

    private fun queryMediaStore(): List<VideoItem> {
        val collection: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = buildList {
            add(MediaStore.Video.Media._ID)
            add(MediaStore.Video.Media.DISPLAY_NAME)
            add(MediaStore.Video.Media.DURATION)
            add(MediaStore.Video.Media.SIZE)
            add(MediaStore.Video.Media.DATE_MODIFIED)
            add(MediaStore.Video.Media.DATE_ADDED)
            add(MediaStore.Video.Media.BUCKET_ID)
            add(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            add(MediaStore.Video.Media.WIDTH)
            add(MediaStore.Video.Media.HEIGHT)
            // 旋转角决定「显示方向」，与编码尺寸是两件独立的事。API 29 才有这一列，
            // 低版本拼进 projection 会让整条查询因未知列失败，所以按版本加。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Video.Media.ORIENTATION)
                // 系统相册显示的那个时间就是这个：媒体库从容器元数据里索引出的拍摄/创建时间。
                // 只有 API 29+ 才有这一列（毫秒），低版本拼进来会让整条查询失败。
                add(MediaStore.Video.Media.DATE_TAKEN)
            }
            add(MediaStore.Video.Media.DATA)
        }.toTypedArray()

        // MediaStore.Video 本身已只含视频；扩展名白名单在下面逐行做，避免
        // 把十几种 LIKE 条件下推进 query()，那在部分设备上反而更慢且大小写行为不一致。
        val result = ArrayList<VideoItem>()
        val cursor: Cursor? = context.contentResolver.query(
            collection,
            projection,
            null,
            null,
            "${MediaStore.Video.Media.DATE_MODIFIED} DESC",
        )

        cursor?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val dateIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
            val addedIdx = c.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
            val bucketIdIdx = c.getColumnIndex(MediaStore.Video.Media.BUCKET_ID)
            val bucketNameIdx = c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            val wIdx = c.getColumnIndex(MediaStore.Video.Media.WIDTH)
            val hIdx = c.getColumnIndex(MediaStore.Video.Media.HEIGHT)
            val orientationIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                c.getColumnIndex(MediaStore.Video.Media.ORIENTATION)
            } else {
                -1
            }
            // DATE_TAKEN 只有 API 29+ 存在，且单位是**毫秒**（DATE_ADDED/MODIFIED 是秒）
            val takenIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                c.getColumnIndex(MediaStore.Video.Media.DATE_TAKEN)
            } else {
                -1
            }
            val dataIdx = c.getColumnIndex(MediaStore.Video.Media.DATA)

            while (c.moveToNext()) {
                val name = c.getString(nameIdx) ?: continue
                if (!Formats.isVideo(name)) continue
                val size = if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L
                if (size <= 0L) continue

                val id = c.getLong(idIdx)
                val data = if (dataIdx >= 0) c.getString(dataIdx) else null
                // MediaStore 行可能比物理文件活得久（文件管理器删除不经过本应用）。
                // 这里不再逐条 File.exists()：那是扫描路径上的同步 I/O，慢存储上
                // 几百条就能拖几十秒。改成扫完由 [dropMissing] 在后台对账摘除。
                val contentUri = ContentUris.withAppendedId(collection, id)
                val bucketId = if (bucketIdIdx >= 0 && !c.isNull(bucketIdIdx)) c.getString(bucketIdIdx) else null
                val bucketName = if (bucketNameIdx >= 0) c.getString(bucketNameIdx) else null

                val folderKey = bucketId ?: data?.substringBeforeLast('/', "") ?: ""
                val folderName = bucketName?.takeIf { it.isNotBlank() }
                    ?: data?.substringBeforeLast('/')?.substringAfterLast('/')
                    ?: ""

                val rawW = if (wIdx >= 0) c.getInt(wIdx) else 0
                val rawH = if (hIdx >= 0) c.getInt(hIdx) else 0
                // MediaStore 的 WIDTH/HEIGHT 是**编码尺寸**：竖屏拍摄的视频通常是
                // 「横向 1920×1080 + 旋转 90°」。直接拿它判断方向，播放页会先按横屏
                // 布局、等解码器报出真实尺寸再转回竖屏 —— 用户看到的就是「本地竖屏
                // 视频先横一下再竖过来」，而网络条目没有尺寸、走的是「不猜方向」，
                // 所以没有这个问题。这里按旋转角换回**显示**宽高，让列表与播放页
                // 从一开始就拿到正确方向。
                //
                // 只在「编码仍是横的 + 旋转 90/270」时交换：个别 ROM 扫描时已经把旋转
                // 应用到 WIDTH/HEIGHT（此时 rawW < rawH），再交换一次反而会把竖屏变回
                // 横屏，这个条件同时兼容两种实现。
                val rotation = if (orientationIdx >= 0 && !c.isNull(orientationIdx)) {
                    c.getInt(orientationIdx)
                } else {
                    0
                }
                val swap = rotation % 180 != 0 && rawW > rawH
                val width = if (swap) rawH else rawW
                val height = if (swap) rawW else rawH

                result.add(
                    VideoItem(
                        id = contentUri.toString(),
                        title = Formats.stripExtension(name),
                        fileName = name,
                        uri = contentUri.toString(),
                        source = MediaSource.LOCAL,
                        durationMs = if (durIdx >= 0) c.getLong(durIdx) else 0L,
                        sizeBytes = size,
                        dateModified = if (dateIdx >= 0) c.getLong(dateIdx) * 1000L else 0L,
                        // DATE_ADDED 是秒级时间戳，这里只是「媒体库什么时候收录的」
                        dateAdded = if (addedIdx >= 0) c.getLong(addedIdx) * 1000L else 0L,
                        // DATE_TAKEN 按文档是毫秒，但个别 ROM 会写成秒级 —— 那样直接展示
                        // 会跑到 1970 年。小于 1e11（约 1973 年）的毫秒值不可能是真实拍摄时间，
                        // 按秒补齐。宁可用一条兜底规则，也不要给用户看一个荒唐的日期。
                        dateTaken = if (takenIdx >= 0 && !c.isNull(takenIdx)) {
                            val raw = c.getLong(takenIdx)
                            if (raw in 1L until 100_000_000_000L) raw * 1000L else raw
                        } else {
                            0L
                        },
                        folderName = folderName,
                        folderKey = folderKey,
                        width = width,
                        height = height,
                        localPath = data,
                    ),
                )
            }
        }

        // 同目录字幕：每个目录只 list 一次，按文件名词干建索引再匹配。
        // 不能放到卡片里逐条查 —— 滚动时每帧 open 一次目录会把列表拖垮。
        // 目录数通常几十个，一次扫描多花一两百毫秒，换来列表上直接看出哪一集有字幕。
        val subtitleStems = HashMap<String, Set<String>>()
        for (i in result.indices) {
            val item = result[i]
            val dir = item.localPath?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() } ?: continue
            val stems = subtitleStems.getOrPut(dir) {
                runCatching {
                    File(dir).listFiles()
                        ?.asSequence()
                        ?.filter { it.isFile && Formats.isSubtitle(it.name) }
                        ?.map { it.name.substringBeforeLast('.').lowercase() }
                        ?.toSet()
                        ?: emptySet()
                }.getOrDefault(emptySet())
            }
            if (stems.isNotEmpty() && stems.contains(item.fileName.substringBeforeLast('.').lowercase())) {
                result[i] = item.copy(hasSubtitle = true)
            }
        }

        return result
    }

    /**
     * 立刻从本地列表摘掉已经不在原位的条目，不依赖 MediaStore 的异步扫描回调。
     *
     * 删除走的是 `MediaScannerConnection.scanFile(...)` 无回调版本，媒体库更新有延迟。
     * 如果只等刷新去重新 query，删除后短时间内那条死记录还在；用户在文件管理器里删的
     * 文件更是根本不经过本应用。这里按 id 或原路径对账，立刻把列表收紧。
     */
    /**
     * 后台对账：MediaStore 里有行、但真实文件已经不在了。
     *
     * 只处理拿得到 localPath 的条目；DATA 不可得时宁可留着（不能误删用户可见的条目）。
     * 发现死条目后走 [dropGone] 从当前列表摘掉，与手动删除后的即时清理同一条路径。
     */
    private fun dropMissing(items: List<VideoItem>) {
        if (items.isEmpty()) return
        val gone = items.filterNot { isAlive(it) }
        if (gone.isNotEmpty()) dropGone(gone)
    }

    /**
     * 这条本地记录现在还能不能真的打开。
     *
     * 以前各页面各查一套：历史快照用 `File.exists()`、播放用 `canRead()`、
     * 别处又走 `content://` 打开 —— 同一条记录会得出不同结论，用户看到的就是
     * 「播放说文件已删除，加入列表却成功」。现在只有一个答案：**能打开才算在**。
     *
     * 先按路径重定位到媒体库里的最新条目（重扫后 id 会变），再依次试
     * 「路径可读」「content uri 可打开」；任一成立即视为还在。
     */
    fun isAlive(item: VideoItem): Boolean {
        if (item.source != MediaSource.LOCAL) return false
        // 只在「同一路径」或「同一 id」里找最新记录，刻意不用 relocate 的同名兜底：
        // 那个兜底是给重扫后 id 变化准备的，拿来判存活会让「删掉 A 夹的 01.mp4、
        // B 夹还有同名文件」被判成还在，正是「已删除却还能加入列表」的来源之一。
        val path = item.localPath
        val live = _videos.value.firstOrNull { !path.isNullOrBlank() && it.localPath == path }
            ?: _videos.value.firstOrNull { it.id == item.id }
            ?: item
        val livePath = live.localPath
        // 分区存储下 canRead() 偶尔会被拒，但同一路径的 content uri 仍能打开；
        // 两种方式都试过才判死，避免把能播的文件说成「已删除」。
        if (!livePath.isNullOrBlank() && File(livePath).canRead()) return true
        val uri = runCatching { Uri.parse(live.uri) }.getOrNull() ?: return false
        return when (uri.scheme) {
            "content" -> runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { }
            }.getOrNull() != null

            "file" -> File(uri.path.orEmpty()).canRead()
            else -> false
        }
    }

    fun dropGone(items: Collection<VideoItem>) {
        if (items.isEmpty()) return
        val ids = items.map { it.id }.toSet()
        val paths = items.mapNotNull { it.localPath }.toSet()
        val next = _videos.value.filterNot { item ->
            item.id in ids || (item.localPath != null && item.localPath in paths)
        }
        if (next.size != _videos.value.size) _videos.value = next
    }

    fun videosInFolder(folderKey: String): List<VideoItem> =
        _videos.value
            .filter { it.folderKey == folderKey }
            .sortedWith(compareBy(NaturalOrder) { it.fileName })

    /**
     * 按 MediaStore id 取最新的条目。
     *
     * 权限授权要离开应用去系统设置，回来时列表可能已经变了；文件操作必须拿这条
     * 重新查过的记录，不能拿授权前记住的旧对象 —— 旧对象里的路径可能已失效，
     * 表现就是「授权后重试提示文件不存在」。
     */
    suspend fun freshById(id: String): VideoItem? {
        scan(silent = true)
        return _videos.value.firstOrNull { it.id == id }
    }

    /**
     * 在已加载的本地库里重新定位一条记录。
     *
     * 播放列表、历史记录里存的本地条目是「加入那一刻」的快照：`content://` 行号在
     * 重新扫描媒体库、文件被移动/重命名后可能失效，从别的设备恢复的备份更是整批
     * 对不上。播放前用这个函数把旧快照换成当前库里真实存在的条目，避免出现
     * 「地址没变却打不开」。
     *
     * 匹配顺序：真实路径 → id → 文件名（同名多条时用大小消歧）。
     */
    fun relocate(item: VideoItem): VideoItem? {
        val all = _videos.value
        if (all.isEmpty()) return null
        item.localPath?.takeIf { it.isNotBlank() }?.let { path ->
            all.firstOrNull { it.localPath == path }?.let { return it }
        }
        all.firstOrNull { it.id == item.id }?.let { return it }
        val sameName = all.filter { it.fileName.equals(item.fileName, ignoreCase = true) }
        return when {
            sameName.isEmpty() -> null
            item.sizeBytes > 0L ->
                sameName.firstOrNull { it.sizeBytes == item.sizeBytes } ?: sameName.first()
            else -> sameName.first()
        }
    }

    /** 按文件夹 key（MediaStore bucket id）重新取这一组视频 */
    suspend fun freshFolder(key: String): FolderGroup? {
        scan(silent = true)
        val items = _videos.value.filter { it.folderKey == key }
        return items.firstOrNull()?.let { FolderGroup(key, it.folderName, items) }
    }

    fun folders(): List<FolderGroup> =
        _videos.value
            .groupBy { it.folderKey }
            .map { (key, list) ->
                FolderGroup(
                    key = key,
                    name = list.firstOrNull()?.folderName?.takeIf { it.isNotBlank() } ?: "其它",
                    videos = list.sortedWith(compareBy(NaturalOrder) { it.fileName }),
                )
            }
            .sortedBy { it.name.lowercase(Locale.getDefault()) }
}

/** 同一段时间内只让系统扫一次公共目录，避免每次切 tab 都递归扫 Download/DCIM */
private const val MEDIA_SCAN_MIN_GAP_MS = 5_000L
/** 主动下拉时最多等这么久让扫描回调落定；超时就按当前媒体库结果出列表 */
private const val MEDIA_SCAN_WAIT_MS = 6_000L
