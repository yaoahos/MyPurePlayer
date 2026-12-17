package com.yaoahos.mypureplayer.data

import android.content.Context
import com.yaoahos.mypureplayer.media.Thumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 应用到底把存储用在哪儿了。
 *
 * 为什么单独做一个统计层：此前「清除」入口只认缩略图缓存，而实际占空间的还有
 * 回收站里的整段视频、保险箱里的加密副本、下载过的安装包、保险箱解密出来的临时文件、
 * 抽帧留下的片段、崩溃日志。用户看到系统里「应用占用几个 G」，进设置却只有一个
 * 「20MB 的缩略图缓存」可点 —— 于是就有了「占用很大却没有地方清」。
 *
 * 这里把占用拆成「用户能理解、并且能自己做决定」的几类：
 *  - [thumbnails] / [cache] / [logs] 是可再生的，应用可以直接删；
 *  - 回收站与保险箱装的是用户自己的内容，只能由用户进去逐条处理，
 *    这里只报告大小、给一个入口，绝不代删。
 */
data class StorageParts(
    /** 缩略图缓存（含 .dur 时长、.wh 宽高、抽帧片段、探针日志） */
    val thumbnails: Long = 0L,
    /** 缩略图之外的缓存：字幕缓存、下载的安装包、保险箱播放临时文件等 */
    val cache: Long = 0L,
    /** 崩溃日志 */
    val logs: Long = 0L,
    /** 回收站里的视频（用户内容，只报不删） */
    val trash: Long = 0L,
    val trashCount: Int = 0,
    /** 保险箱里的加密副本（用户内容，只报不删） */
    val vault: Long = 0L,
    val vaultCount: Int = 0,
    /** 播放历史与进度数据文件大小（history.json + playback_marks.json），用于「播放历史」行右侧展示 */
    val history: Long = 0L,
) {
    /** 应用实际占用的总量 */
    val total: Long get() = thumbnails + cache + logs + trash + vault + history

    /** 可以就地清掉、且不会影响任何用户内容的部分 */
    val reclaimable: Long get() = thumbnails + cache + logs + history
}

object AppStorage {

    /** 缩略图目录名，与 [Thumbnails] 内部保持一致；这里只用来排除，不直接读写 */
    private const val THUMB_DIR = "thumbs"

    /**
     * 统计各类占用。
     *
     * 逐项 walking 一次文件树，几万个文件也就几十毫秒，但要放到 IO 线程上算完再回填，
     * 不能放在组合期（那会在进设置页时卡一下）。回收站与保险箱的大小由调用方从
     * 仓库里带过来，避免这里再去依赖 [Graph]。
     */
    suspend fun measure(
        context: Context,
        trashSize: Long,
        trashCount: Int,
        vaultSize: Long,
        vaultCount: Int,
    ): StorageParts = withContext(Dispatchers.IO) {
        StorageParts(
            thumbnails = Thumbnails.diskUsage(context),
            cache = dirSize(context.cacheDir) { it.name != THUMB_DIR },
            logs = dirSize(File(context.filesDir, "logs")),
            trash = trashSize,
            trashCount = trashCount,
            vault = vaultSize,
            vaultCount = vaultCount,
            history = listOf("history.json", "playback_marks.json").sumOf { name ->
                val f = File(context.filesDir, name)
                if (f.isFile) f.length() else 0L
            },
        )
    }

    /** 清掉缩略图缓存（封面、时长、宽高、抽帧片段都在里面） */
    suspend fun clearThumbnails(context: Context) = withContext(Dispatchers.IO) {
        Thumbnails.clear(context)
    }

    /**
     * 清掉缩略图之外的缓存：字幕转换缓存、下载的安装包、保险箱播放时解密出来的临时文件。
     *
     * 只动 `cacheDir` 下不属于缩略图目录的内容 —— 那里的东西全部是可再生的，
     * 系统本身也会在存储吃紧时清掉，只是日常不会主动清。
     *
     * 为什么「没更新、没进保险箱」也会占用：播放带字幕的视频时，字幕转码 / 偏移 /
     * 远程下载会落到 `cache/subs`。导出崩溃日志不再产生缓存：它在内存里拼装后直接
     * 写入用户选择的位置（见 [exportLogs]），旧版本遗留的 `cache/exports` 一并清掉。
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        context.cacheDir.listFiles()?.forEach { f ->
            if (f.name == THUMB_DIR) return@forEach
            runCatching { f.deleteRecursively() }
        }
        // 保险箱播放缓存有自己的句柄与目录约定，走它自己的入口更稳
        runCatching { Graph.vault.clearPlayCache() }
    }

    /** 清掉崩溃日志 */
    suspend fun clearLogs(context: Context) = withContext(Dispatchers.IO) {
        File(context.filesDir, "logs").listFiles()?.forEach { runCatching { it.delete() } }
    }

    /**
     * 把崩溃日志合并成一段文本，交给系统文件选择器写出。
     *
     * 合并而不是逐个分享：一次异常往往连着几条日志（主线程崩溃 + 随后的启动记录），
     * 分开导出用户还得自己找齐。按修改时间倒序拼，最新的排在最前面；
     * 总量截到 [EXPORT_LIMIT]，避免一个刷屏的日志把分享卡住。
     *
     * 在内存里拼装、不再先写到 `cache/exports`（2026-12-17）：那个中间文件会被
     * 「其它缓存」统计进去，界面上「其它缓存」和「崩溃日志」两处都出现日志，用户
     * 分不清哪份在占空间；导出完还得留着等下次清缓存。改为直接返回字节由调用方
     * 写入目标 Uri，顺手清掉旧版本遗留的 `cache/exports`。
     *
     * 返回 null 表示没有可导出的内容，界面据此提示，不要给一个空文件。
     */
    suspend fun exportLogs(context: Context): ByteArray? = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "logs")
        val files = dir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?: return@withContext null
        if (files.isEmpty()) return@withContext null

        // 旧版本导出遗留的临时文件：既不算崩溃日志，也不该继续占着其它缓存
        runCatching { File(context.cacheDir, "exports").deleteRecursively() }

        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val sb = StringBuilder()
        sb.append("MyPurePlayer 日志导出\n")
        sb.append("版本：${com.yaoahos.mypureplayer.BuildConfig.VERSION_NAME}\n")
        sb.append("导出时间：$stamp\n")
        var written = 0L
        for (f in files) {
            if (written >= EXPORT_LIMIT) {
                sb.append("\n（日志过多，其余文件未包含）\n")
                break
            }
            sb.append("\n===== ${f.name} =====\n")
            val text = f.bufferedReader().use { it.readText() }
            val left = (EXPORT_LIMIT - written).toInt()
            val slice = if (text.length > left) text.take(left) else text
            sb.append(slice)
            written += slice.length
        }
        sb.toString().toByteArray(Charsets.UTF_8)
    }

    /** 单次导出的文本上限：够看清一次崩溃的前因后果，又不至于让分享面板等太久 */
    private const val EXPORT_LIMIT = 2L * 1024 * 1024

    // 日志导出不再由应用指定落点：StorageScreen 走系统文件选择器（与配置备份一致），
    // 这里只负责生成文本内容，写入哪个 Uri 由用户决定。

    /** 目录总大小；[skip] 用来排除缩略图目录这类已经单独统计的子项 */
    private fun dirSize(dir: File, skip: (File) -> Boolean = { true }): Long {
        val children = dir.listFiles() ?: return 0L
        var total = 0L
        for (f in children) {
            if (f.isDirectory) {
                if (skip(f)) total += dirSize(f)
            } else {
                total += f.length()
            }
        }
        return total
    }
}
