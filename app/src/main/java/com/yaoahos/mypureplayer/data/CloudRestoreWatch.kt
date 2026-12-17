package com.yaoahos.mypureplayer.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「删掉的视频又被相册云同步放回原处」的检测与上报。
 *
 * ## 为什么删干净了还是会被送回来
 *
 * 本应用的删除链路已经是开源项目里的标准做法：文件 rename 到
 * `Android/data/<包>/files/trash`（不再位于媒体目录）、紧接着把 MediaStore 那一行
 * 显式删掉（见 [FileOps.forgetInMediaStore]）。但**厂商云相册不认这套**：
 *
 *  · **小米**官方规则写明：直接删本地文件不会同步删云端，只有「在相册里删」
 *    并勾选同时删云端才算用户删除；云相册看到本地副本消失，会当成「这台设备的
 *    副本丢了」而从云端补回来。
 *  · **华为**官方规则写明：关闭图库同步期间用文件管理或第三方删本地，
 *    重开同步后「已同步至云端的图库数据会再次同步至设备」。
 *
 * 也就是说：文件层面第三方 App 无论删得多干净，都不在厂商的「用户删除」判定里。
 * 这属于云服务策略，App 层没有强制手段 —— 能做的只有「发现并把处理路径指给用户」。
 *
 * ## 这个对象负责什么
 *
 * 删除/隐藏时把原路径与大小登记到持久待观察清单（保留 7 天）；之后每次本地扫描
 * 在后台复核清单，发现原路径又出现同大小文件就给这一条打上持久标记
 * （[CloudRestoreMarks]），界面卡片据此显示感叹号。不再在内存里跑固定观察窗口。
 *
 * 检测不占主线程：只做 [File.isFile] + [File.length] 元数据查询，放在 IO 上跑。
 */
object CloudRestoreWatch {

    private const val TAG = "CloudRestore"

    /**
     * 查媒体库 URI 的次数与间隔。
     *
     * 云同步回填后媒体库还没收录这个文件，一次查不到很正常（用户报的就是
     * 「第一次只打开了目录」）。3 次 × 200ms 只为覆盖「scan 已经发出、索引还未可见」
     * 这个窗口；再长就不该让用户等 —— 那时代码会退化成打开相册，由用户自己找。
     */
    private const val LOOKUP_RETRIES = 3
    private const val LOOKUP_RETRY_DELAY_MS = 200L

    /**
     * 待复核的一条登记：删除前的文件大小、移出前所在位置（文案用）、登记时间、是否暂停。
     */
    private data class Pending(
        val size: Long,
        val origin: CloudRestoreMarks.Origin,
        val at: Long,
        val paused: Boolean,
    )

    private const val PENDING_FILE = "cloud_restore_pending.json"
    private const val PENDING_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private val pendingMutex = Mutex()

    private fun pendingFile(context: Context): File =
        File(context.applicationContext.filesDir, PENDING_FILE)

    private data class PendingRead(
        val map: LinkedHashMap<String, Pending>,
        /** 解析时丢弃了过期/无效条目或文件损坏，需要回写清理 */
        val dirty: Boolean,
    )

    private fun readPendingLocked(context: Context): PendingRead {
        val out = LinkedHashMap<String, Pending>()
        val file = pendingFile(context)
        if (!file.exists()) return PendingRead(out, dirty = false)
        var dirty = false
        val now = System.currentTimeMillis()
        runCatching {
            val arr = org.json.JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                if (o == null) {
                    dirty = true
                    continue
                }
                val path = o.optString("path")
                val at = o.optLong("at")
                if (path.isBlank() || at <= 0L || now - at > PENDING_TTL_MS) {
                    dirty = true
                    continue
                }
                val origin = runCatching {
                    CloudRestoreMarks.Origin.valueOf(
                        o.optString("origin", CloudRestoreMarks.Origin.TRASH.name),
                    )
                }.getOrDefault(CloudRestoreMarks.Origin.TRASH)
                out[path] = Pending(
                    size = o.optLong("size", 0L),
                    origin = origin,
                    at = at,
                    paused = o.optBoolean("paused", false),
                )
            }
        }.onFailure {
            dirty = true
            android.util.Log.w(TAG, "读取待观察清单失败：${it.javaClass.simpleName} ${it.message}")
        }
        return PendingRead(out, dirty)
    }

    private fun writePendingLocked(context: Context, map: Map<String, Pending>) {
        val file = pendingFile(context)
        if (map.isEmpty()) {
            // 清空/过期后直接删文件：下次扫描只做一次 File.exists() 就返回。
            runCatching { file.delete() }
            return
        }
        runCatching {
            val arr = org.json.JSONArray()
            map.forEach { (path, p) ->
                arr.put(
                    org.json.JSONObject()
                        .put("path", path)
                        .put("size", p.size)
                        .put("origin", p.origin.name)
                        .put("at", p.at)
                        .put("paused", p.paused),
                )
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) tmp.delete()
        }.onFailure {
            android.util.Log.w(TAG, "写入待观察清单失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    private suspend fun updatePending(
        context: Context,
        block: (MutableMap<String, Pending>) -> Boolean,
    ) = withContext(Dispatchers.IO) {
        pendingMutex.withLock {
            val read = readPendingLocked(context)
            val changed = block(read.map)
            if (changed || read.dirty) writePendingLocked(context, read.map)
        }
    }

    /**
     * 本地扫描后复核持久待观察清单：几小时后（或重启后）才被云同步放回的文件
     * 在这里补打标记。
     *
     * 调用方在 [LocalVideoRepo.publishFromMediaStore] 里已用后台协程异步触发，
     * 不阻塞列表发布。读取时顺带清理过期/损坏条目，全部清空则删除清单文件。
     */
    suspend fun checkPending(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!pendingFile(app).exists()) return@withContext
        val matched = pendingMutex.withLock {
            val read = readPendingLocked(app)
            val map = read.map
            val found = mutableListOf<Pair<String, Pending>>()
            val it = map.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                val p = e.value
                if (p.paused) continue
                val f = File(e.key)
                if (!f.isFile) continue
                if (p.size > 0L && kotlin.math.abs(f.length() - p.size) > 4096L) continue
                found += e.key to p
                it.remove()
            }
            if (found.isNotEmpty() || read.dirty) writePendingLocked(app, map)
            found
        }
        if (matched.isEmpty()) return@withContext
        CloudRestoreMarks.load(app)
        matched.forEach { (path, p) ->
            android.util.Log.w(TAG, "系统相册把已删除的文件放回原处（延迟检测）：$path（来源=${p.origin}）")
            CloudRestoreMarks.mark(app, path, p.origin)
        }
    }

    /**
     * 暂停观察这些路径：用户已经开始「恢复/还原」它们，之后出现在原路径上的
     * 文件是**恢复出来的**，不是系统相册写回的，不能再打标记。
     *
     * 把持久清单里的对应条目置为 paused（落盘），这样恢复过程中触发的本地扫描
     * 以及进程重启后的延迟复核都不会把用户自己还原出来的文件误标。
     *
     * 调用点：回收站与保险箱的恢复流程入口。
     */
    suspend fun suspendWatch(context: Context, paths: Collection<String>) {
        val clean = paths.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        val app = context.applicationContext
        updatePending(app) { map ->
            var changed = false
            clean.forEach { path ->
                val cur = map[path] ?: return@forEach
                if (!cur.paused) {
                    map[path] = cur.copy(paused = true)
                    changed = true
                }
            }
            changed
        }
    }

    /**
     * 恢复流程结束后重新允许观察（只用于失败路径）。
     *
     * 为什么失败要放开：失败的条目文件没动、原路径仍为空，若系统相册随后真写回
     * 一份，那确实是新的一次恢复，必须继续监测。
     */
    suspend fun resumeWatch(context: Context, paths: Collection<String>) {
        val clean = paths.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        val app = context.applicationContext
        updatePending(app) { map ->
            var changed = false
            clean.forEach { path ->
                val cur = map[path] ?: return@forEach
                if (cur.paused) {
                    map[path] = cur.copy(paused = false)
                    changed = true
                }
            }
            changed
        }
    }

    /**
     * 恢复成功后直接删除这些路径的待观察条目。
     *
     * 不再用「永久 paused 保留到 7 天过期」：用户已经主动把库里那份搬回原路径，
     * 这次删除的恢复问题已经处理完；之后若再删除，[watchAfterDelete] 会登记新条目。
     * 直接删除可避免清单随恢复操作不断积累无效条目。
     */
    suspend fun completeWatch(context: Context, paths: Collection<String>) {
        val clean = paths.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        val app = context.applicationContext
        updatePending(app) { map ->
            var changed = false
            clean.forEach { path -> if (map.remove(path) != null) changed = true }
            changed
        }
    }

    /**
     * 在删除/隐藏成功时登记待观察条目。
     *
     * 发现文件回到原路径就给这一条**打上持久标记**（[CloudRestoreMarks]），
     * 列表卡片据此显示感叹号。不弹模态提示：回填往往发生在删完十几秒到一分钟
     * 之后，弹窗既打断操作，关掉之后信息也永久丢失 —— 用户真正需要的是
     * 下次看到这条视频时被告知「它是被相册云同步放回来的」。
     *
     * ## 为什么不再有 90 秒前台采样窗口（2026-12-15 收敛）
     *
     * 旧实现除持久清单外还会在内存里跑 90 秒、6 次采样。但删除后条目已从列表
     * 摘除，采样打上标记也不会立刻出现新卡片；而列表刷新必然经过本地扫描，
     * [checkPending] 在同一轮扫描里会完成同样的复核。两条机制判定完全重复，
     * 因此现在只保留持久清单：
     *  · 删除/隐藏时把 {原路径, 大小, 来源, 时间} 落盘到
     *    `files/cloud_restore_pending.json`（保留 [PENDING_TTL_MS] 7 天）；
     *  · 每次本地扫描后 [checkPending] 按「同路径 + 大小相差 ≤4KB」复核，
     *    命中就打标记并从清单移除；
     *  · 恢复/还原流程 [suspendWatch] 先把条目置为 paused（防止扫描把用户
     *    自己恢复出来的文件误标），成功后 [completeWatch] 删除条目，
     *    失败则 [resumeWatch] 放开继续观察。
     *
     * @param paths 刚被移走的**原路径**（不是回收站里的新路径）
     * @param expectedSizes 删除前的文件大小，用于排除「同名但不同文件」的新录像；
     *        0 表示不校验
     */
    suspend fun watchAfterDelete(
        context: Context,
        paths: List<String>,
        expectedSizes: Map<String, Long> = emptyMap(),
        origin: CloudRestoreMarks.Origin = CloudRestoreMarks.Origin.TRASH,
    ) {
        val targets = paths.filter { it.isNotBlank() }.distinct()
        if (targets.isEmpty()) return
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        // 直接落盘（挂起直到写完）：调用方随后可能立刻触发本地扫描，
        // 同步登记可避免「扫描先于清单写入」导致漏检。
        updatePending(app) { map ->
            targets.forEach { path ->
                map[path] = Pending(
                    size = expectedSizes[path] ?: 0L,
                    origin = origin,
                    at = now,
                    paused = false,
                )
            }
            true
        }
    }

    /**
     * 这条被回填的文件是否还有可用的封面/媒体库记录。
     *
     * 回填的文件是「云端的副本」，MediaStore 那行已被我们删掉，所以它可能
     * 暂时不在媒体库里 —— 没进媒体库的路径，`ACTION_VIEW` 的 content URI 也没有，
     * 只能打开相册首页。调用方据此选择提示文案与按钮。
     *
     * **这是 ContentResolver 查询，必须在后台调用**：它运行在「弹出提示卡」这一帧，
     * 放主线程会命中 StrictMode（真机日志里出现过
     * `CloudRestoreWatch.mediaUriFor(CloudRestoreWatch.kt:106)`）。
     * 所以做成挂起函数，由调用方在 remember/LaunchedEffect 里 IO 上取。
     */
    /**
     * 查这个文件在媒体库里的 `content://media/external/video/media/<id>`。
     *
     * ## 为什么要多试几次 + 主动扫一下（2026-12-15 修正）
     *
     * 用户报「第一次只打开了所在目录，第二次才直接打开视频」。根因是：
     * 云同步把文件写回原路径时，**MediaStore 还没有收录它** ——
     * 文件已经在磁盘上，但媒体库索引里没有这一行，`query` 返回 null。
     * 于是第一次退化成「打开相册首页」，相册自己扫一遍之后第二次才查得到。
     *
     * 现在：
     *  · 先扫一次这个文件（`scanFile`），让媒体库立刻建立索引；
     *  · 再查；查不到就在短暂间隔后再查最多 [LOOKUP_RETRIES] 次（扫完到可见有延迟）；
     *  · 同时用 `Video.Media` 与 `Files` 两张表查，`_DATA` 在部分 ROM 上
     *    对 `Files` 需要更高权限（`Video` 表命中率更高）。
     */
    suspend fun mediaUriFor(context: Context, path: String): String? =
        withContext(Dispatchers.IO) {
            if (path.isBlank()) return@withContext null
            // 让媒体库先收录这个文件：云同步刚写回时索引里通常还没有它
            runCatching { FileOps.scan(context, path) }
            repeat(LOOKUP_RETRIES) { attempt ->
                lookupMediaUri(context, path)?.let { return@withContext it }
                // 第一次到第二次之间给媒体库一点时间；最后一轮不必再等
                if (attempt < LOOKUP_RETRIES - 1) delay(LOOKUP_RETRY_DELAY_MS)
            }
            null
        }

    /** 在 `Video.Media` 与 `Files` 两张表里按 `_DATA` 找这一行 */
    private fun lookupMediaUri(context: Context, path: String): String? {
        val dataCol = android.provider.MediaStore.MediaColumns.DATA
        val candidates = listOf(
            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            android.provider.MediaStore.Files.getContentUri("external"),
        )
        for (base in candidates) {
            val found = runCatching {
                context.contentResolver.query(
                    base,
                    arrayOf(android.provider.MediaStore.MediaColumns._ID),
                    "${dataCol}=?",
                    arrayOf(path),
                    null,
                )?.use { c ->
                    if (!c.moveToFirst()) null else c.getLong(0)
                }
            }.getOrNull() ?: continue
            // 只有 Video 表能用 video/... 的路径；Files 表命中的 id 同样可取
            // Video.Media 的 URI 形式（媒体库对同一行 id 的两种视图一致）
            return "${android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI}/$found"
        }
        return null
    }
}
