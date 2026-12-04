package com.yaoahos.mypureplayer.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.VideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 拖动进度条时抽一帧做预览。
 *
 * 只对**本地文件**抽帧：`MediaMetadataRetriever` 需要能随机访问的数据源，SMB 是顺序流，
 * 为了预览去下载几十 MB 不划算 —— 网络视频退回列表封面（不精确，但至少能对上片名）。
 *
 * Retriever 是重对象（每次 setDataSource 都要重新打开容器、读索引），所以按路径缓存一个，
 * 换片再重建；同一时刻只允许一个抽帧任务（Mutex），否则拖动时会把 IO 线程塞满。
 */
object SeekFrameLoader {

    private val mutex = Mutex()
    private var retriever: MediaMetadataRetriever? = null
    private var currentKey: String? = null

    /** 预览卡片在屏幕上只有 200dp 宽，解码整帧（4K 片源约 35MB）再缩放纯属浪费 */
    private const val PREVIEW_WIDTH = 480

    suspend fun load(context: Context, item: VideoItem?, positionMs: Long): Bitmap? {
        if (item == null) return null
        if (item.source != MediaSource.LOCAL) return null
        val key = item.localPath ?: item.uri
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                runCatching {
                    val r = ensureRetriever(context, item, key)
                    // CLOSEST_SYNC 只取关键帧：解码成本低一个数量级，预览本来就只需要"大概那一幕"。
                    // 用 CLOSEST 在长片里拖动会明显卡顿。
                    val raw = r.getFrameAtTime(
                        positionMs.coerceAtLeast(0L) * 1_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    ) ?: return@runCatching null
                    val height = (PREVIEW_WIDTH * raw.height.toFloat() / raw.width)
                        .toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(raw, PREVIEW_WIDTH, height, true)
                    if (scaled !== raw) raw.recycle()
                    scaled
                }.getOrNull()
            }
        }
    }

    private fun ensureRetriever(context: Context, item: VideoItem, key: String): MediaMetadataRetriever {
        retriever?.let { if (currentKey == key) return it }
        release()
        val fresh = MediaMetadataRetriever()
        val path = item.localPath
        // 有真实路径就直接用（比 content:// 少一层 provider 查询）；否则交给 ContentResolver
        if (!path.isNullOrBlank() && File(path).canRead()) {
            fresh.setDataSource(path)
        } else {
            fresh.setDataSource(context, Uri.parse(item.uri))
        }
        retriever = fresh
        currentKey = key
        return fresh
    }

    /** 离开播放页时调用：Retriever 持有文件句柄，不释放会一直占着 */
    fun release() {
        runCatching { retriever?.release() }
        retriever = null
        currentKey = null
    }
}
