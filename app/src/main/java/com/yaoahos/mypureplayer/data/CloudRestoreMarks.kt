package com.yaoahos.mypureplayer.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 「这条视频被云同步放回来了」——持久标记，**永不自动消除**。
 *
 * ## 设计（2026-12-14 用户方案定稿）
 *
 * 之前几版都想「帮用户消掉这份多出来的文件」，结果越做越复杂：弹窗打断操作、
 * 引导去相册删、还要判断删成功没有。用户提出的方案更简单也更诚实：
 *
 *  · **两份就两份**。回收站/保险箱里那份照常保留、照常展示；
 *    原位置被云同步补回来的这份也照常展示。
 *  · 被补回来的那份打上感叹号，说明「这是被恢复的，要根治得去相册里删 / 关掉云同步」。
 *  · **感叹号不会自动消除**：去相册删掉、或把本地这份再删一次，云端那份都还在，
 *    所以标记继续挂着。它不代表「文件还在不在」，而代表「这个视频曾被补回来过」。
 *  · **用户可执行「忽略」**：二次确认后不再提示本次恢复（标记摘除）。
 *    若之后云同步又补一次，那是**新的一次**，会重新打标记 ——
 *    所以每条标记都带 [Mark.at] 时间戳，新回填就是新记录。
 *  · **唯一自动清除的场景**：用户在回收站/保险箱里点「恢复」。那时库里那份
 *    搬回原位置、重复消失，由恢复流程显式调用 [clear]。
 *
 * 这个约定让标记的含义变得确定：**感叹号 = 现在同时存在两份**。
 * 它不需要猜用户「处理过没有」，因此不会说谎，也不会自己消失。
 *
 * ## 存储
 *
 * `files/cloud_restored.json`：只存**原路径**与标记时间、来源。
 * 不缓存文件信息（文件可能又被删掉、又变大小）。
 */
object CloudRestoreMarks {

    private const val TAG = "CloudRestoreMarks"
    private const val FILE_NAME = "cloud_restored.json"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 标记的来源：这条是从哪条路径被移走的（只用于文案措辞，不再改变处置方式）。
     *
     * 两种来源现在用**同一套处置**（都提示去相册删 / 关云同步），
     * 保留这个字段只为在弹窗里说清楚「回收站里还有一份」还是「保险箱里还有一份」。
     */
    enum class Origin { TRASH, VAULT }

    /** 一条标记 */
    data class Mark(val at: Long, val origin: Origin)

    /** 原路径 → 标记 */
    private val _marks = MutableStateFlow<Map<String, Mark>>(emptyMap())
    val marks: StateFlow<Map<String, Mark>> = _marks.asStateFlow()

    private var loaded = false

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    suspend fun load(context: Context) = withContext(Dispatchers.IO) {
        if (loaded) return@withContext
        loaded = true
        val f = file(context)
        if (!f.exists()) return@withContext
        runCatching {
            val arr = JSONArray(f.readText())
            val map = buildMap {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val path = o.optString("path")
                    val at = o.optLong("at")
                    // 旧版本只写了 path/at，没有 origin；按回收站处理即可（那是原始场景）
                    val origin = runCatching {
                        Origin.valueOf(o.optString("origin", Origin.TRASH.name))
                    }.getOrDefault(Origin.TRASH)
                    if (path.isNotBlank() && at > 0L) put(path, Mark(at, origin))
                }
            }
            // 后台延迟复核可能与本方法的磁盘读取并发：合并已有（更新的）标记，
            // 避免刚由 checkPending 写入的标记被这份旧快照覆盖。
            val merged = map.toMutableMap()
            val current = _marks.value
            current.forEach { (path, mark) ->
                val existing = merged[path]
                if (existing == null || mark.at >= existing.at) merged[path] = mark
            }
            _marks.value = merged
        }.onFailure {
            android.util.Log.w(TAG, "读取恢复标记失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    private fun persist(context: Context) {
        val snapshot = _marks.value
        scope.launch {
            runCatching {
                val arr = JSONArray()
                snapshot.forEach { (path, mark) ->
                    arr.put(
                        JSONObject()
                            .put("path", path)
                            .put("at", mark.at)
                            .put("origin", mark.origin.name),
                    )
                }
                val f = file(context)
                val tmp = File(f.parentFile, "${f.name}.tmp")
                tmp.writeText(arr.toString())
                if (!tmp.renameTo(f)) tmp.delete()
            }.onFailure {
                android.util.Log.w(TAG, "写入恢复标记失败：${it.javaClass.simpleName} ${it.message}")
            }
        }
    }

    /**
     * 标记一条「被云同步放回来」的视频。
     *
     * 调用点：[CloudRestoreWatch] 检测到回填之后。
     */
    fun mark(context: Context, path: String, origin: Origin = Origin.TRASH) {
        if (path.isBlank()) return
        _marks.value = _marks.value + (path to Mark(System.currentTimeMillis(), origin))
        persist(context)
    }

    /** 这条路径当前是否带着「被恢复」标记 */
    fun isMarked(path: String?): Boolean =
        !path.isNullOrBlank() && _marks.value.containsKey(path)

    /** 取一条标记（用于文案措辞：回收站里还有一份 / 保险箱里还有一份） */
    fun markOf(path: String?): Mark? =
        if (path.isNullOrBlank()) null else _marks.value[path]

    /**
     * 摘掉标记。两个调用场景：
     *
     *  1. **用户从回收站/保险箱恢复**：库里那份搬回原位置，重复消失，标记不再成立；
     *  2. **用户执行「忽略」并二次确认**：表示不再接收本次恢复的提示。
     *
     * 注意第 2 种只是忽略**这一次**：之后若云同步再补一次，[mark] 会写一条带新
     * 时间戳的记录，感叹号重新出现 —— 这正是用户要的「再次恢复又是新问题」。
     */
    fun clear(context: Context, path: String) {
        if (path.isBlank() || !_marks.value.containsKey(path)) return
        _marks.value = _marks.value - path
        persist(context)
    }

    fun clearAll(context: Context) {
        if (_marks.value.isEmpty()) return
        _marks.value = emptyMap()
        persist(context)
    }
}
