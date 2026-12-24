package com.yaoahos.mypureplayer.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 极简 JSON 文件存储：单进程、全量读写、mutex 串行化。
 * 数据量很小（服务器列表、播放列表、历史），无需引入数据库。
 */
class JsonStore<T>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val fallback: () -> T,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }
    private val mutex = Mutex()

    @Volatile
    private var cached: T? = null

    /**
     * 上次读取时因文件损坏而回退的留底文件（没损坏则为 null）。
     *
     * 有些调用方不能把「回退默认值」当成「数据本来就是空的」：保险箱把
     * `vault_config.json` 的默认值理解成「从未设置过密码」，用户照着向导重设一次
     * 就会生成新的数据密钥，旧密文从此永远解不开。这里把留底文件暴露出来，
     * 让上层能区分「空」与「坏了」。
     */
    @Volatile
    var corruptBackupFile: File? = null
        private set

    suspend fun read(): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            cached ?: load().also { cached = it }
        }
    }

    suspend fun write(value: T) = withContext(Dispatchers.IO) {
        mutex.withLock { writeLocked(value) }
    }

    /**
     * 删除底层文件，用于「清空」语义 —— 与写空表不同，磁盘上不再留空壳。
     *
     * 背景（2026-12-17）：清除历史原本走 `write(emptyList())`，序列化成 `[]`（2 字节），
     * history.json 与 playback_marks.json 各留 2 字节，存储页「播放历史」行清完仍显示 4B，
     * 用户以为没清干净。这里直接删文件：读取时 [load] 对不存在的文件返回 fallback（空表），
     * 语义与空文件完全一致，且占用归零。顺带清掉可能残留的 .tmp 原子写中间文件。
     */
    suspend fun delete() = withContext(Dispatchers.IO) {
        mutex.withLock { deleteLocked() }
    }

    /** 已在 [mutex] 内调用，供 [delete] 与 [writeLocked] 复用；Mutex 不可重入，勿在锁外直接调 */
    private fun deleteLocked() {
        runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
        val existed = file.exists()
        if (existed) runCatching { file.delete() }
        // 删除失败不能静默：清空类操作若没删掉文件，重启后旧数据会重新出现，
        // 与「已清空」的事实相反。调用方统一按配置写入失败处理。
        if (existed && file.exists()) {
            throw IllegalStateException("配置删除失败：${file.name}")
        }
        cached = fallback()
    }

    /**
     * 读-改-写必须在同一把锁内完成：block(read()) 与 write() 之间若被别的写者
     * 插进来，后写的一方会用不含对方条目的旧快照覆盖落盘 —— 表现为历史/播放列表
     * 「刚记的条目凭空消失」。write 内部也用这把 mutex，所以这里复用同一个
     * writeLocked 而不是再调一次 write（Mutex 不可重入，嵌套会死锁）。
     */
    suspend fun update(block: (T) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = block(cached ?: load().also { cached = it })
            writeLocked(next)
            next
        }
    }

    private fun writeLocked(value: T) {
        val text = json.encodeToString(serializer, value)
        // 空表不落盘（2026-12-17）：把集合清到空时，序列化的 "[]" 会在磁盘上留下一个
        // 2 字节空壳。history.json + playback_marks.json 因此清完仍显示 4B，用户以为没清掉。
        // 删除文件与「读到空表」语义完全等价（load 对不存在的文件返回 fallback），
        // 且一次覆盖所有调用方（clear / dropAll / removeAll 删到空），不用逐处打补丁。
        // 只识别精确的两个空字面量，避免误伤任何非空内容。
        if (text == "[]" || text == "{}") {
            deleteLocked()
            return
        }
        // 原子写：先写临时文件再 rename 覆盖。直接用 writeText 会在写入中途被杀时
        // 留下半截 JSON，下次读到 fallback（空列表），造成历史/播放列表莫名丢失。
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val ok = runCatching {
            file.parentFile?.mkdirs()
            tmp.writeText(text)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val options = arrayOf(
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
                try {
                    java.nio.file.Files.move(tmp.toPath(), file.toPath(), *options)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    // 某些文件系统不支持原子移动，退化为普通替换（仍不会留下半截内容）
                    java.nio.file.Files.move(
                        tmp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                true
            } else {
                // 低版本用 renameTo：Android 基于 POSIX rename，目标存在时原子覆盖
                tmp.renameTo(file)
            }
        }.getOrDefault(false)
        if (!ok) {
            runCatching { tmp.delete() }
            throw IllegalStateException("配置写入失败：${file.name}")
        }
        cached = value
    }

    private fun load(): T {
        if (!file.exists()) return fallback()
        return runCatching { json.decodeFromString(serializer, file.readText()) }
            .getOrElse { t ->
                // 损坏不能无声吞掉：一来下次任意写盘会把空表落盘、销毁现场，
                // 二来「数据凭空消失」这类问题没有日志就完全无法排查。
                // 把损坏文件改名留底，既能恢复现场又不影响本次兜底。
                android.util.Log.e(TAG, "读取 ${file.name} 失败，已回退到空表：${t.message}", t)
                runCatching {
                    val keep = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
                    if (file.renameTo(keep)) corruptBackupFile = keep
                }
                fallback()
            }
    }

    private companion object {
        const val TAG = "JsonStore"
    }
}
