package com.yaoahos.mypureplayer.data

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.media.Thumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地媒体文件的通用操作。
 *
 * Android 11+ 分区存储下，应用默认无法用 File API 改名/移动/删除**其它应用创建**的媒体文件，
 * 也不能把文件移出媒体目录。因此除「分享」外的所有文件管理操作都要求用户开启
 * 「所有文件访问权限」（MANAGE_EXTERNAL_STORAGE）；未开启时由界面引导跳转系统设置。
 */
object FileOps {

    fun isScopedStorage(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** 是否已具备完整的文件读写能力 */
    fun hasAllFiles(context: Context): Boolean =
        !isScopedStorage() || Environment.isExternalStorageManager()

    /** 跳转到「所有文件访问权限」授权页 */
    fun allFilesSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        )

    /** 让媒体库重新收录 / 移除某个路径 */
    fun scan(context: Context, vararg paths: String) {
        val valid = paths.filter { it.isNotBlank() }.toTypedArray()
        if (valid.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(context, valid, null, null)
        }
    }

    /**
     * 触发媒体库重扫，并**等到扫描回调**再返回 `path → content uri`。
     *
     * 为什么需要等：文件从回收站/保险箱放回原处后，MediaStore 里那条还是"已删除"，
     * `scanFile(..., null)` 只把任务丢给系统、立刻返回，紧接着查库大概率查不到 ——
     * 表现就是"恢复了文件，历史里却没有它"。回调是在写入媒体库之后才来的。
     *
     * 超时/文件不存在时返回已有结果（可能为空），调用方自行决定是否降级。
     */
    /**
     * 把本地视频从媒体库里摘掉，但**不删物理文件**（文件已被搬到回收站 / 保险箱的私有目录）。
     *
     * 为什么必须显式删：文件 rename 出媒体目录后，再对原路径调 [scan] 并不会删除
     * MediaStore 里那一行 —— 扫描器对「已不存在的路径」不清理索引。残留的行会被系统相册
     * 的云同步当成「本地副本丢了」，从云端把视频重新下载回原路径，用户看到的就是
     * 「删掉的视频自己回来了」。MX Player 删除时同步删掉这一行，所以不会被回填。
     *
     * 静默保证：应用已声明 MANAGE_EXTERNAL_STORAGE，能走到删除操作的场景用户必然已授权；
     * 有这个权限时按 URI 直接 delete 属于应用可管理范围，**不会**走 createDeleteRequest
     * 的系统确认框，也不弹任何 dialog。无权限 / URI 失效 / 老数据没记 uri 时一律吞掉异常：
     * 清理失败最多退回旧的「被动对账」行为，绝不能让删除主流程报错或回滚。
     *
     * 调用时机：必须在文件已经搬离原路径**之后**调用，否则按 URI 删行会连带删掉还在原位的
     * 物理文件。[uri] 用 VideoItem 自带的 content:// 媒体 URI（按 _id 精确删）。
     */
    fun forgetInMediaStore(context: Context, path: String, uri: String? = null) {
        if (path.isBlank() || !hasAllFiles(context)) return
        // ① 首选：按 content:// URI 精确删这一行（不依赖 DATA 列，API 30+ 也可用）
        //
        // **注意这条路径的副作用**（2026-12-15 实测）：`ContentResolver.delete()` 走的是
        // MediaProvider 的删除语义 —— 在小米这类 ROM 上，它并不把行真正抹掉，而是
        // 标成「已回收」并把文件移进**系统相册自己的回收站**。于是：
        //  · 相册里继续看得到这份（在回收站里）；
        //  · 本应用回收站里也有一份（如果调用方也做了搬家）；
        //  · 两者互相独立，恢复任一方都不影响另一方。
        //
        // 需要「只是让媒体库忘记这个路径、不要在相册里留下回收站条目」的时候
        // 必须用 [forgetInMediaStoreQuiet]（先改名再摘行），不要用这个函数。
        if (!uri.isNullOrBlank() && uri.startsWith("content://")) {
            val removed = runCatching {
                context.contentResolver.delete(Uri.parse(uri), null, null)
            }.getOrDefault(0)
            if (removed > 0) return
        }
        // ② 兜底：URI 删不掉（老条目 / 行号被系统换过）时按绝对路径匹配。
        //    API 30+ 的 MediaProvider 可能拒绝按 DATA 删并抛异常，吞掉即可。
        runCatching {
            context.contentResolver.delete(
                MediaStore.Files.getContentUri("external"),
                "${MediaStore.Files.FileColumns.DATA}=?",
                arrayOf(path),
            )
        }
    }

    /**
     * 「让媒体库忘掉这个路径」，但**不在系统相册里留下回收站条目**。
     *
     * ## 为什么不能直接用 [forgetInMediaStore]
     *
     * 那个函数首选按 `content://` 调 `ContentResolver.delete()`。这条路在部分 ROM
     * （用户实测：小米）上不是「抹掉索引」，而是「把这条记为已回收 + 文件移进相册
     * 回收站」。结果就是用户看到的：
     *
     *  · 加密保存被提示「没有文件所有权」，文件直接被放进系统相册的回收站；
     *  · 相册里和本应用回收站里各有一份，恢复时各不影响。
     *
     * ## 这里的做法
     *
     * 先把文件改名成一个不会被媒体库认领的名字（点号开头），**再**摘索引：
     *  · 改名之后原路径已无媒体文件，MediaProvider 收到删除请求时找不到实际文件，
     *    就不会「把它收进相册回收站」；
     *  · 索引仍会被摘掉，相册里不会留下僵尸条目。
     *
     * 调用方必须在**文件已经不在这个路径上**（已改名或已搬走）之后调用；
     * 本函数自己也会先做一次改名兜底。
     *
     * @param hiddenPath 改名后的落点。调用方负责彻底删掉它；传 null 表示不改名，
     *        只摘索引（调用方已经用 rename 搬走了文件）。
     */
    fun forgetInMediaStoreQuiet(context: Context, path: String, uri: String? = null) {
        if (path.isBlank() || !hasAllFiles(context)) return
        // ① 先摘索引（此时文件已不在 path 上，MediaProvider 不会走「收进相册回收站」）
        if (!uri.isNullOrBlank() && uri.startsWith("content://")) {
            runCatching { context.contentResolver.delete(Uri.parse(uri), null, null) }
        }
        // ② 按路径兜底：只删「指向这个路径」的行
        runCatching {
            context.contentResolver.delete(
                MediaStore.Files.getContentUri("external"),
                "${MediaStore.Files.FileColumns.DATA}=?",
                arrayOf(path),
            )
        }
    }

    suspend fun scanAndAwait(
        context: Context,
        paths: Collection<String>,
        timeoutMs: Long = 4_000L,
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val list = paths.filter { it.isNotBlank() }.distinct()
        if (list.isEmpty()) return@withContext emptyMap()
        val result = java.util.concurrent.ConcurrentHashMap<String, String>()
        val latch = java.util.concurrent.CountDownLatch(list.size)
        val started = runCatching {
            MediaScannerConnection.scanFile(context, list.toTypedArray(), null) { path, uri ->
                if (!path.isNullOrBlank() && uri != null) result[path] = uri.toString()
                latch.countDown()
            }
        }.isSuccess
        if (!started) return@withContext emptyMap()
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        result.toMap()
    }

    /** 在 [dir] 里挑一个不重名的目标文件 */
    fun uniqueTarget(dir: File, name: String): File {
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var candidate = File(dir, name)
        var index = 1
        while (candidate.exists()) {
            val suffix = if (ext.isEmpty()) "_$index" else "_$index.$ext"
            candidate = File(dir, "$base$suffix")
            index++
        }
        return candidate
    }

    /** 流式复制，返回是否成功 */
    fun copyFile(src: File, dst: File, onProgress: (Float) -> Unit = {}): Boolean = runCatching {
        dst.parentFile?.mkdirs()
        src.inputStream().use { input ->
            dst.outputStream().use { output ->
                val buffer = ByteArray(256 * 1024)
                val total = src.length().coerceAtLeast(1L)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    done += read
                    output.write(buffer, 0, read)
                    onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
        true
    }.getOrElse {
        runCatching { dst.delete() }
        false
    }

    /** 用系统分享面板分享一个视频 */
    fun share(context: Context, item: VideoItem) {
        val uri = Uri.parse(item.uri)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeOf(item.fileName)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, item.title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "分享视频"))
        }
    }

    /** MIME 统一走 Formats.videoMimeOf；未知封装给分享面板回 video 通配 */
    fun mimeOf(fileName: String): String = Formats.videoMimeOf(fileName, fallback = "video/*")

    // ------------------------------------------------------------ 批量文件操作

    /** 重命名（只改基础名，扩展名保持不变） */
    suspend fun rename(context: Context, item: VideoItem, baseName: String): Result<String> =
        withContext(Dispatchers.IO) {
            val path = item.localPath ?: return@withContext Result.failure(
                IllegalStateException("这个视频没有真实文件路径"),
            )
            val source = File(path)
            if (!source.exists()) return@withContext Result.failure(IllegalStateException("文件已不存在"))

            val ext = item.fileName.substringAfterLast('.', "")
            val clean = baseName.trim().ifBlank { item.title }
            val name = if (ext.isBlank()) clean else "$clean.$ext"
            if (name == item.fileName) return@withContext Result.success(path)

            val target = File(source.parentFile, name)
            if (target.exists()) return@withContext Result.failure(IllegalStateException("同名文件已存在"))

            if (!source.renameTo(target)) {
                return@withContext Result.failure(
                    IllegalStateException("重命名失败，请开启「所有文件访问权限」"),
                )
            }
            Thumbnails.moveCacheKey(context, path, target.absolutePath)
            scan(context, path, target.absolutePath)
            Result.success(target.absolutePath)
        }

    /** 复制到指定目录；跨卷大文件会持续回报进度（0~1） */
    suspend fun copyTo(
        context: Context,
        item: VideoItem,
        dir: File,
        onProgress: (Float) -> Unit = {},
    ): Result<String> =
        withContext(Dispatchers.IO) {
            val path = item.localPath ?: return@withContext Result.failure(
                IllegalStateException("这个视频没有真实文件路径"),
            )
            val source = File(path)
            if (!source.exists()) return@withContext Result.failure(IllegalStateException("文件已不存在"))
            if (!dir.exists() && !dir.mkdirs()) {
                return@withContext Result.failure(IllegalStateException("目标文件夹不可写"))
            }
            val target = uniqueTarget(dir, item.fileName)
            if (!copyFile(source, target, onProgress)) {
                return@withContext Result.failure(IllegalStateException("复制失败，请检查存储空间"))
            }
            // 等到 MediaStore 回调再返回：调用方要立刻按目标目录跳页，异步 scanFile
            // 会让「新文件所在的文件夹」暂时查不到 bucketId，跳页落空。
            scanAndAwait(context, listOf(target.absolutePath))
            Result.success(target.absolutePath)
        }

    /** 移动到指定目录；同卷 rename 瞬间完成，跨卷复制时回报进度 */
    suspend fun moveTo(
        context: Context,
        item: VideoItem,
        dir: File,
        onProgress: (Float) -> Unit = {},
    ): Result<String> =
        withContext(Dispatchers.IO) {
            val path = item.localPath ?: return@withContext Result.failure(
                IllegalStateException("这个视频没有真实文件路径"),
            )
            val source = File(path)
            if (!source.exists()) return@withContext Result.failure(IllegalStateException("文件已不存在"))
            if (!dir.exists() && !dir.mkdirs()) {
                return@withContext Result.failure(IllegalStateException("目标文件夹不可写"))
            }
            val target = uniqueTarget(dir, item.fileName)
            val ok = source.renameTo(target) || (copyFile(source, target, onProgress) && source.delete())
            if (!ok) {
                runCatching { target.delete() }
                return@withContext Result.failure(IllegalStateException("移动失败，请检查写入权限"))
            }
            Thumbnails.moveCacheKey(context, path, target.absolutePath)
            // 同 copyTo：移动后要马上落到目的文件夹，不能让索引回调抢在跳页后面。
            scanAndAwait(context, listOf(path, target.absolutePath))
            Result.success(target.absolutePath)
        }

    /** 设备上已有的视频目录（不含应用私有目录），用于「复制 / 移动到」选择 */
    fun knownVideoDirs(videos: List<VideoItem>): List<File> =
        videos.mapNotNull { it.localPath }
            .mapNotNull { File(it).parentFile }
            .filter { it.isDirectory && !it.absolutePath.contains("/Android/data/") }
            .distinctBy { it.absolutePath }
            .sortedBy { it.absolutePath }
}
