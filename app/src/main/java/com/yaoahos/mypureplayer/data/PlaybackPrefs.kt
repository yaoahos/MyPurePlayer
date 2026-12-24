package com.yaoahos.mypureplayer.data

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.builtins.MapSerializer
import java.io.File

/**
 * 单个「位置」（目录）下的一组播放调节。
 *
 * 用户明确要求：播放页里调的播放顺序、倍速、解码方式、字幕外观、画面比例、音量增强
 * 只对当前视频和**同一位置**的视频生效，不写全局设置、不影响历史记录里其它位置的视频。
 * 因此按 [VideoItem.folderKey]（本地 bucketId / SMB 目录地址）分组存一份覆盖值：
 * 同目录复用、跨目录隔离、退出重进仍保持。所有字段可空 —— 空表示「这个目录没调过，
 * 跟随设置页的全局默认值」，这样全局默认值改动对未单独调过的目录仍然有效。
 */
@Serializable
data class FolderPlaybackPrefs(
    val playMode: Int? = null,
    val rate: Float? = null,
    val hardwareDecode: Boolean? = null,
    val subtitleSize: Int? = null,
    val subtitleColor: Int? = null,
    val subtitleEdge: Int? = null,
    val subtitleLiftPct: Float? = null,
    val subtitleBitmapBrightness: Int? = null,
    val scaleMode: Int? = null,
    val volumeBoost: Float? = null,
) {
    /** 这一组里是否至少调过一项；全空时无需落盘，避免目录列表无限膨胀。 */
    val isEmpty: Boolean
        get() = playMode == null && rate == null && hardwareDecode == null &&
            subtitleSize == null && subtitleColor == null && subtitleEdge == null &&
            subtitleLiftPct == null && subtitleBitmapBrightness == null &&
            scaleMode == null && volumeBoost == null
}

/**
 * 按目录保存的播放调节。JSON 单文件、全量读写，数据量极小（每个调过的目录一条）。
 */
class PlaybackPrefsRepo(context: Context) {
    private val store = JsonStore(
        File(context.filesDir, "folder_playback_prefs.json"),
        MapSerializer(String.serializer(), FolderPlaybackPrefs.serializer()),
    ) { emptyMap() }
    private val rw = Mutex()

    @Volatile
    private var cache: Map<String, FolderPlaybackPrefs> = emptyMap()

    suspend fun load() {
        cache = store.read()
    }

    /** 同步读内存快照：Playback 起播时在同一调用链里取，不能挂 suspend。 */
    fun folder(key: String): FolderPlaybackPrefs = cache[key] ?: FolderPlaybackPrefs()

    /** 读-改-写：更新某个目录的一组调节；整组为空时删掉该目录条目。 */
    suspend fun update(key: String, block: (FolderPlaybackPrefs) -> FolderPlaybackPrefs) {
        rw.withLock {
            val next = cache.toMutableMap()
            val updated = block(next[key] ?: FolderPlaybackPrefs())
            if (updated.isEmpty) next.remove(key) else next[key] = updated
            cache = next
            store.write(next)
        }
    }

    /** 目录不存在（如文件被移走）时清掉它的调节，避免条目无限堆积。 */
    suspend fun remove(keys: Collection<String>) {
        if (keys.isEmpty()) return
        rw.withLock {
            val next = cache.toMutableMap()
            keys.forEach { next.remove(it) }
            cache = next
            store.write(next)
        }
    }
}
