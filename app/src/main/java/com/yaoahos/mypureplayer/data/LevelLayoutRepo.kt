package com.yaoahos.mypureplayer.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File

/** 一个层级（本地首页 / 某个本地文件夹 / 某个 SMB 目录）的独立排列与排序 */
@Serializable
data class LevelLayout(
    val grid: Boolean,
    val sort: String,
    val ascending: Boolean,
    /** 仅本地首页使用：1 文件夹 / 2 视频。其它层级忽略 */
    val browseMode: Int? = null,
)

/**
 * 「排列与排序只对当前层级生效」时的逐层设置。
 *
 * 键按页面类型隔离：本地 `local:root` / `local:<bucketId>`；
 * SMB `smb:<serverId>:<共享>/<相对路径>`（不含主机，改地址后层级仍对得上）。
 * 内存里维护一份 [StateFlow]，页面打开时可直接取到首帧正确的值，不必等磁盘。
 * 数据量很小（只记用户在各层手动改过的项），整表 JSON 落盘。
 */
class LevelLayoutRepo(context: Context) {
    private val store = JsonStore(
        File(context.filesDir, "level_layouts.json"),
        MapSerializer(String.serializer(), LevelLayout.serializer()),
    ) { emptyMap() }

    private val rw = Mutex()

    private val _layouts = MutableStateFlow<Map<String, LevelLayout>>(emptyMap())
    val layouts: StateFlow<Map<String, LevelLayout>> = _layouts.asStateFlow()

    suspend fun load() {
        _layouts.value = store.read()
    }

    fun get(key: String): LevelLayout? = _layouts.value[key]

    /**
     * 写入（或覆盖）当前层级的设置；锁内先落盘成功再更新内存。
     *
     * 不吞磁盘写入失败：写不进去要抛给调用方（页面用 launchUi 弹提示），
     * 否则内存已变、重启后却回到旧值，用户只会以为「设置没保存」。
     */
    suspend fun put(key: String, value: LevelLayout) {
        rw.withLock {
            val next = _layouts.value + (key to value)
            store.write(next)
            _layouts.value = next
        }
    }

    /** 全局统一模式重新开启时清空全部层级覆盖，之后所有层级读全局设置 */
    suspend fun clearAll() {
        rw.withLock {
            store.delete()
            _layouts.value = emptyMap()
        }
    }

    /** 从配置备份恢复逐层覆盖：整体替换（空表同样清空本机残留，与备份快照一致） */
    suspend fun replaceAll(values: Map<String, LevelLayout>) {
        rw.withLock {
            if (values.isEmpty()) store.delete() else store.write(values)
            _layouts.value = values
        }
    }

    companion object {
        fun localKey(folderKey: String?): String =
            if (folderKey.isNullOrBlank()) "local:root" else "local:$folderKey"

        fun smbKey(serverId: Long, path: String): String {
            val loc = SmbPath.split(SmbClient.normalizeDir(path))
            return "smb:$serverId:${loc.share}/${loc.path}"
        }
    }
}
