package com.yaoahos.mypureplayer.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import android.util.Log
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yaoahos.mypureplayer.R
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.NewBadge
import com.yaoahos.mypureplayer.data.VideoItem
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import com.yaoahos.mypureplayer.media.Thumbnails
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.os.Handler
import android.os.Looper
import androidx.compose.material3.CircularProgressIndicator

/**
 * 会立刻跳页/播放的卡片专用点击包装。
 *
 * 直接把 onClick 交给 combinedClickable 时，抬起与页面跳转落在同一帧，
 * 卡片当场被销毁，按压层一次都没画出来（真机 30fps 录屏确认）。
 * 这里用主线程 Handler 延后一小段再执行动作，让 [GlassPress.TAP_MS] 的淡片
 * 至少亮一次；Handler 不随 Compose 组合销毁，所以跳页后动作仍会照常执行。
 */
@Composable
fun rememberFlashClick(onClick: () -> Unit): () -> Unit {
    val current by rememberUpdatedState(onClick)
    val handler = remember { Handler(Looper.getMainLooper()) }
    return remember(handler) {
        {
            handler.postDelayed({ current() }, GlassPress.ACTION_DELAY_MS)
        }
    }
}

/**
 * 卡片最多为一个缩略图等几轮再放弃。
 *
 * 与后台的 `MAX_QUIET_RETRIES`（6）对齐：后台已经不再重试的图，前台没必要继续空转。
 * 放弃后卡片保持图标，用户可长按「重置缩略图」明确重来 —— 那是一次真实意图，
 * 应该有无限次机会；而自动重试不行，否则生图一多就会自我放大成卡顿。
 */
private const val MAX_CARD_THUMB_TRIES = 6

/**
 * 卡片为一张网络封面最多等多久（2026-12-12）。
 *
 * 真机标定（士兵突击 28 集，非 faststart MP4，2.4G Wi-Fi，并发 3）：
 *   · 前 28 秒落盘 10 张、再 25 秒到 25 张、总计约 65 秒全部 28 张落盘；
 *   · 45 秒窗口下，最后 3 张落盘时卡片已经退出等待，屏幕上一直是胶片图标
 *     （磁盘里明明有 jpg）——窗口必须覆盖最坏情况。
 * 90 秒 = 28 集 × 约 4 秒 ÷ 3 并发（约 38 秒）再留一倍余量，
 * 兼顾「首屏建会话慢」与「大目录排队」。
 * 真取不出图的片子由后台的免读标记拦截，load() 会立刻返回，不会白等。
 */
private const val CARD_THUMB_WAIT_MS = 90_000L

/**
 * 等待窗口到期后，允许后台仍在努力时续期的最大次数（2026-12-14）。
 *
 * 每次续期重置一个完整 [CARD_THUMB_WAIT_MS]，6 次 ≈ 最长 10.5 分钟，
 * 足够覆盖重条目排队 + 慢重试 + 免读到期；又不至于让真取不出图的卡片协程永久挂着。
 */
private const val CARD_THUMB_MAX_RENEWALS = 6

/** 没有版本事件时，每隔这么久主动重查一次缓存/磁盘 */
private const val CARD_THUMB_POLL_MS = 2_500L

/**
 * 视频缩略图：内存/磁盘缓存命中时秒开，未命中时先铺一层柔和渐变占位再替换，
 * 避免列表滚动时出现大片空白。
 */
@Composable
fun VideoThumb(
    item: VideoItem,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 14.dp,
    showIcon: Boolean = true,
    /** 宫格卡片用：缩略图铺到卡片边缘，只圆上面两角（与卡片圆角一致） */
    roundedTop: Boolean = false,
    /** 加入播放列表等选择页传 false：只显示已有内存缓存，不触发抽帧/网络读取生成 */
    allowGenerate: Boolean = true,
) {
    val context = LocalContext.current
    // 保险箱临时条目的 id 是 "vault:<entryId>"，封面存在 vault_thumbs 里，
    // 而通用 load 按其解密临时文件路径做 key，取不到那张封面 —— 这里单独走 vaultThumb
    val vaultStoredName = remember(item.id) {
        if (item.id.startsWith("vault:")) {
            val entryId = item.id.removePrefix("vault:").toLongOrNull()
            com.yaoahos.mypureplayer.data.Graph.vault.entries.value
                .firstOrNull { it.id == entryId }?.storedName
        } else null
    }
    // 订阅服务器列表而非 remember 缓存：首帧组合时 servers 可能还没加载完，
    // 缓存一个 null 会导致该缩略图永远走不到抽帧分支。
    // 只有 SMB 条目需要它 —— 本地视频（列表里绝大多数）不该为此挂一套生命周期监听。
    val server = if (item.source == MediaSource.SMB) {
        val servers by Graph.servers.servers.collectAsStateWithLifecycle()
        // 匹配规则与播放一致：共享被移除、默认目录改过、或位置已被限制到别的子目录时，
        // 旧条目不去连，直接没有封面
        remember(item.id, item.uri, item.folderKey, servers) {
            Graph.servers.forSmbItemWithin(item.serverId, item.uri, item.folderKey)
        }
    } else null
    // 「重置缩略图」/ 清除缓存 / 播放登记后 epoch 变化：没有这个 key，卡片会一直显示手里那张旧图
    val thumbEpoch by Thumbnails.epoch.collectAsStateWithLifecycle()

    // 首帧初值：同步查一次内存缓存。
    //
    // 原来 produceState 一律从 null 起步，即使图已经在内存里，屏幕上第一帧画的仍是
    // 占位图标，下一帧才闪成缩略图 —— 每次进文件夹、每次从播放页返回，整屏都要先闪
    // 一下图标，观感就是「每次都在重新加载缩略图」。这里把内存命中直接当作初值，
    // 卡片一出现就是图；未命中再由 LaunchedEffect 走磁盘与生成。
    //
    // **thumbEpoch 不能放进 remember 的 key**（2026-12-12 用户报「出过的图又变占位」）。
    // 之前它在 key 里：只要 epoch 一变（清缓存、播放登记、重置某一张），**整屏每张卡**
    // 都会重建这个 state 并重置成「内存缓存值」；而一屏二十几张缩略图不可能都留在
    // LRU 里，被淘汰的那些立刻退回占位图标，要等 LaunchedEffect 重新走磁盘才回来 ——
    // 用户看到的就是「刚才明明有图，现在又变成胶片图标了」。
    // 现在 epoch 只作为 LaunchedEffect 的触发信号：图变了就去**重新加载并覆盖**，
    // 在新图到达之前屏幕上保留旧图，不再闪回占位。
    var bitmap by remember(item.id, item.dateModified, item.sizeBytes, vaultStoredName, allowGenerate) {
        mutableStateOf(
            (if (allowGenerate) {
                vaultStoredName?.let { Thumbnails.vaultThumb(context, it) }
                    ?: Thumbnails.memoryCached(item)
            } else Thumbnails.memoryCached(item))?.let { BitmapHolder(it) }
        )
    }
    // 选择页（allowGenerate=false）与列表页共用同一份磁盘缓存：列表里已经出过的图
    // 存在 cache/thumbs 的磁盘目录里，memoryCached 只查内存 LRU。选择页原先只用
    // 内存结果，LRU 淘汰或冷启动后全部退回占位图标，必须「去播放/看一遍」才回来。
    // 这里补一次只读磁盘（cached() 不抽帧、不联网），命中就解出来显示，不阻塞组合。
    if (!allowGenerate) {
        LaunchedEffect(item.id, item.dateModified, item.sizeBytes, vaultStoredName, server?.id) {
            if (bitmap != null) return@LaunchedEffect
            val app = context.applicationContext
            val disk = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (vaultStoredName != null) Thumbnails.vaultThumb(app, vaultStoredName)
                else runCatching { Thumbnails.cached(app, item) }.getOrNull()
                    // 隐藏 / .nomedia 视频的缓存可能在关闭开关或保存扫描范围后被清掉，
                    // 选择页只读缓存就拿不到图；按真实路径补一次系统缩略图，不抽帧。
                    ?: runCatching { Thumbnails.systemThumb(app, item) }.getOrNull()
            }
            if (disk != null) bitmap = BitmapHolder(disk)
        }
    }
    // 上一次见到的 epoch，用来判断「这次是不是真的换了图」（与 bitmap 分开记，
    // 不参与 remember，所以不会因为重建而丢）
    var lastEpoch by remember(item.id) { mutableStateOf(thumbEpoch) }
    LaunchedEffect(item.id, item.dateModified, item.sizeBytes, server?.id, thumbEpoch, vaultStoredName, allowGenerate) {
        if (!allowGenerate) return@LaunchedEffect
        // epoch 变化意味着「图可能已经换了」（重置缩略图 / 清缓存 / 播放登记之后），
        // 必须**强制重新加载并覆盖**，不能只在 bitmap == null 时加载；
        // 而 load() 本身对「磁盘没图」会走抽帧，对「磁盘有图」只解码一次。
        //
        // 上一次的值记在 lastEpoch：只有 epoch 真的变了才强制，避免进入页面那一次
        // 把已经在内存里的图白白重解码一遍。
        val epochChanged = lastEpoch != thumbEpoch
        lastEpoch = thumbEpoch
        if (bitmap == null || epochChanged) {
            val loaded = (vaultStoredName?.let { Thumbnails.vaultThumb(context, it) }
                ?: Thumbnails.load(context, item, server))?.let { BitmapHolder(it) }
            // 只有真的拿到了新图才覆盖：拿不到时保留原来那张，
            // 不要因为一次重载失败就把已经显示的图清成占位。
            if (loaded != null) bitmap = loaded
        }
        // 等两类信号：①这一张图自己的完成 / 失败（定向版本，绝大多数情况）；
        // ②全局事件（清缓存、暂停恢复），那才会影响所有卡片。
        // 早先只有全局 thumbVersion：一张图完成就把整屏没图的卡片一起叫醒重取，
        // 20 张图就是近 200 次 load、抽帧任务反复重建，越生成越卡且图越出不来。
        // 现在定向通知把风暴削掉；仍保留错峰延迟，兜住全局事件同时到达的情况。
        //
        // **重试必须有上限**（2026-12-09）：这里原来是 `while (bitmap == null)` 无限等，
        // tries 只用来算退避、从不用于退出。生图任务多时，每张卡的失败都会换来一次
        // 全局版本自增，全屏卡片一起重新 load，而 load 又会重复抽帧 —— 正反馈放大，
        // 越滚越卡。上限与后台的 MAX_QUIET_RETRIES 对齐：后台已经放弃的图，卡片不必
        // 再陪着空转；用户想重来可以手动「重置缩略图」，那是明确意图。
        // **等待按时间算，不按次数**（2026-12-12 修复「磁盘有图但卡片一直占位」）。
        //
        // 期间等两类信号：本条的定向版本（itemVersion）+ 全局版本（清缓存等）；
        // 再叠一个 2.5 秒轮询兜底，避免死等一个永远不会来的通知。一旦 bitmap 有值立刻结束。
        //
        // **等待到期续期**（2026-12-14「可以慢但不能再也不出图」）：
        // 原来窗口一到就无条件退出，之后后台 bumpItem 无人接收 —— 后台后来出图也白搭。
        // 现在到期时若后台仍在努力（任务在途/排队/冷却/免读到期定时器），就再续一个
        // 窗口，直到图出来或后台真正放弃。有续期上限，真取不出的图不会让协程永久挂着。
        // 注意：这里用循环内 collect，**不把 itemVersion 做成 effect key** —— 真机证明
        // 后者会让一次排队返回触发 effect 重启，在重条目抢许可时形成高频空转风暴。
        val itemVersion = Thumbnails.itemVersion(item)
        var deadline = android.os.SystemClock.elapsedRealtime() + CARD_THUMB_WAIT_MS
        var renewals = 0
        while (bitmap == null && android.os.SystemClock.elapsedRealtime() < deadline) {
            val seenGlobal = Thumbnails.thumbVersion.value
            val seenItem = itemVersion.value
            runCatching {
                kotlinx.coroutines.withTimeoutOrNull(CARD_THUMB_POLL_MS) {
                    kotlinx.coroutines.flow.combine(Thumbnails.thumbVersion, itemVersion) { g, i -> g to i }
                        .first { (g, i) -> g != seenGlobal || i != seenItem }
                }
            }
            if (bitmap != null) break
            val bmp = vaultStoredName?.let { Thumbnails.vaultThumb(context, it) }
                ?: Thumbnails.load(context, item, server)
            if (bmp != null) {
                bitmap = BitmapHolder(bmp)
                break
            }
            // 一个轮询周期内图没到、窗口又到期：后台仍在努力就续期，否则退出
            if (bitmap == null && android.os.SystemClock.elapsedRealtime() >= deadline) {
                if (renewals < CARD_THUMB_MAX_RENEWALS &&
                    Thumbnails.hasPendingWork(context.applicationContext, item)
                ) {
                    renewals++
                    deadline = android.os.SystemClock.elapsedRealtime() + CARD_THUMB_WAIT_MS
                }
            }
        }
        // **已有图时也要接收本条定向更新**（2026-12-15 修「重置提示成功但画面不变」）。
        //
        // 上面的等待循环只在 bitmap == null 时运行；重置缩略图时 epoch 先让卡片重载一次
        // （此时新图还没生成，load 返回 null，旧图继续保留），随后后台生成完成只调用
        // bumpItem 递增这条定向版本 —— 已有图的卡片不会再进等待循环，于是新图永远不显示，
        // 用户看到的就是「每次都提示已换一帧画面，实际再也没换过」。
        // 这里只订阅**这一张**的版本号（不是全局广播），收到变化就重新 load 并覆盖，
        // 不会唤醒整屏其它卡片。
        if (bitmap != null) {
            var seenItemVersion = itemVersion.value
            itemVersion.collect { version ->
                if (version == seenItemVersion) return@collect
                seenItemVersion = version
                val reloaded = (vaultStoredName?.let { Thumbnails.vaultThumb(context, it) }
                    ?: Thumbnails.load(context, item, server))?.let { BitmapHolder(it) }
                if (reloaded != null) bitmap = reloaded
            }
        }
        // **等待结束时还没图 → 打一条诊断**（2026-13）。
        //
        // 「磁盘上有图、屏幕上一直是胶片图标」这类问题靠猜太慢：
        // 这一行会把「等了多久、后台是否标记为免读、是否在冷却」一次说清，
        // 下次复现时直接看日志就知道卡在哪一环。
        if (bitmap == null) {
            Log.w(
                "MPPthumb",
                "卡片等不到图 ${item.title} 等了=${
                    android.os.SystemClock.elapsedRealtime() - (deadline - CARD_THUMB_WAIT_MS)
                }ms 免读=${Thumbnails.debugSkipRead(context, item)}",
            )
        }
    }

    // 这里原来是 BoxWithConstraints —— 它本质是 SubcomposeLayout，每张卡都要跑一次
    // 子组合。一屏二十张卡、每张两次（卡片自己一次、缩略图一次）时，滚动每帧都要
    // 重跑几十次子组合，是列表滚动最主要的 CPU 开销（实测 GPU 只占 4ms，主线程 25ms）。
    // 图标尺寸用 layout 修改器按宽度算，纯测量、不子组合。
    // 圆角不再通过 Modifier.clip 实现：clip 会给这张图单独建一个离屏图层，
    // 一屏二十张缩略图就是二十个图层，进入目录时实测 200ms 一帧。
    // 改成「位图当 Shader 铺满圆角路径」——纯 GPU 填充，不建图层。
    // 宫格卡片传 roundedTop：缩略图只圆上面两角，正好贴合卡片的圆角。
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val holder = bitmap
        if (holder != null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .roundedBitmap(
                        bitmap = holder.bitmap,
                        radiusDp = if (roundedTop) PageMetrics.CardRadius else cornerRadius,
                        // 宫格卡片的图只贴住卡片上沿：下面接着标题区，下两角必须保持直角。
                        // 漏了这一个参数会让图片下沿被切出两个缺口，像悬在卡片里的一条圆角条。
                        topOnly = roundedTop,
                    ),
            )
        } else if (showIcon) {
            // 没有缩略图时直接展示影片图标，不再加灰白色背景块去"扩充"成一张卡片的形状。
            // 图标按容器宽度缩放，本身留白由图标的矢量 padding 提供，视觉上就是一枚裸图标。
            Icon(
                imageVector = Icons.Rounded.Movie,
                contentDescription = item.title,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.iconSized(0.68f, min = 28.dp, max = 80.dp),
            )
        }
    }
}

/**
 * 按父容器宽度的 [fraction] 取一个正方形尺寸，并限制在 [min]~[max]。
 *
 * 与 `BoxWithConstraints { (maxWidth * fraction).coerceIn(min, max) }` 等价，
 * 但走 [layout] 而不是 SubcomposeLayout：后者要为每个节点起一次子组合，
 * 卡片列表一屏三十多个时是进入目录最大的一笔主线程开销。
 */
private fun Modifier.iconSized(fraction: Float, min: Dp, max: Dp): Modifier = layout { measurable, constraints ->
    val base = if (constraints.maxWidth == Constraints.Infinity) constraints.maxHeight else constraints.maxWidth
    val side = (base * fraction).coerceIn(min.toPx(), max.toPx()).toInt().coerceAtLeast(1)
    val placeable = measurable.measure(Constraints.fixed(side, side))
    layout(side, side) { placeable.place(0, 0) }
}

/** 用引用包一层，避免 Bitmap 参与 Compose 相等性比较带来的额外开销 */
class BitmapHolder(val bitmap: android.graphics.Bitmap)

/**
 * 把位图当 Shader 铺满一个圆角矩形（上两角圆、下两角直角时传 [topOnly]）。
 *
 * 不用 `Modifier.clip`：后者会为每个节点分配一个离屏图层，这台设备上约 7ms 一个，
 * 一屏二十张缩略图就是 200ms 一帧。Shader 填充是纯 GPU 操作，且 shader 由
 * [androidx.compose.ui.draw.drawWithCache] 按尺寸缓存，稳定滚动时零额外开销。
 */
internal fun Modifier.roundedBitmap(
    bitmap: android.graphics.Bitmap,
    radiusDp: Dp,
    topOnly: Boolean = false,
): Modifier = roundedBrush(BitmapFillBrush(bitmap), radiusDp, topOnly)

/**
 * 把任意 [Brush]（位图 / 渐变）铺满一个圆角矩形，同样不建离屏图层。
 *
 * 保险箱里「没有随条目带进来缩略图」的占位牌也要一层渐变底，原来写的是
 * `clip(...) + background(...)`，和缩略图那条路一样会为每个格子建一个层，
 * 所以这里把形状填充抽出来共用。
 */
internal fun Modifier.roundedBrush(
    brush: Brush,
    radiusDp: Dp,
    topOnly: Boolean = false,
): Modifier = drawWithCache {
    val r = radiusDp.toPx()
    if (r < 0.5f) {
        onDrawBehind { drawRect(brush) }
    } else {
        val cr = androidx.compose.ui.geometry.CornerRadius(r)
        val path = androidx.compose.ui.graphics.Path().apply {
            addRoundRect(
                androidx.compose.ui.geometry.RoundRect(
                    left = 0f,
                    top = 0f,
                    right = size.width,
                    bottom = size.height,
                    topLeftCornerRadius = cr,
                    topRightCornerRadius = cr,
                    bottomRightCornerRadius = if (topOnly) androidx.compose.ui.geometry.CornerRadius.Zero else cr,
                    bottomLeftCornerRadius = if (topOnly) androidx.compose.ui.geometry.CornerRadius.Zero else cr,
                ),
            )
        }
        onDrawBehind { drawPath(path, brush) }
    }
}

/**
 * 全站统一的尺寸刻度。
 *
 * 这些数字以前散落在各页面里各写一遍，结果是同一层级的元素在不同页上差 2~6dp：
 * 行卡片圆角 18 / 20 / 24 三种、页面左右边距 12 / 16 / 20 三种、
 * 行内边距 6 / 10 / 14 / 16 四种。单看每页都过得去，来回切页就能看到内容在跳。
 *
 * 现在只在这里定一次，页面引用常量：
 *   [HPad]           页面内容左右边距（标题与之对齐，返回键也落在同一条线上）
 *   [CardRadius]     任何"一整块卡/一整行卡"的圆角
 *   [ThumbRadius]    卡片内缩略图的圆角（比卡片小一档，读起来是"嵌在里面"）
 *   [IconTileRadius] 行内方形图标底片（42dp）的圆角
 *   [PanelRadius]    弹窗 / 抽屉 / 底部面板的圆角
 */
object PageMetrics {
    val HPad = 16.dp
    /** 顶栏与列表第一行之间的统一留白（全站内容页/选择页同一档） */
    val ContentTopGap = 8.dp
    /**
     * 列表最后一行与内容区底部的统一留白。
     * 所有列表/浏览页的 Scaffold 统一 contentWindowInsets = 0（顶部由 PageTopBar
     * 自己处理状态栏、底部由各页自己的底栏处理），因此同一档 28dp 即为统一底距，
     * 本地文件夹内部与网络文件夹内部完全一致。
     */
    val ContentBottomGap = 28.dp
    val CardRadius = 20.dp
    val ThumbRadius = 12.dp
    val IconTileRadius = 14.dp
    val PanelRadius = 26.dp

    // 浮层宽度上限：手机上不生效（屏幕本就没这么宽），平板/横屏防止弹窗与底栏被拉满整屏。
    // 底部面板、排列排序弹窗、四格底栏玻璃条与 Dialog 统一到同一档宽度并居中，
    // 否则横屏下一个内容很少的排序弹窗也会横贯整屏，显得又宽又空。
    //
    // 520 → 440（2026-12-08）：520 在 10 英寸平板上仍占 72% 屏宽，选项条被拉成
    // 一条长带、内容区大片空白，用户反馈「平板中的弹窗太宽」。440dp 是常规
    // 对话框的舒适宽度（Material 大屏建议 400~480），手机竖屏早已小于此值不受影响。
    // 同时必须保证「先 widthIn(max) 再 fillMaxWidth(百分比)」—— 顺序反了这条上限会失效。
    val DialogMaxWidth = 440.dp
    val SheetMaxWidth = 520.dp
}

/**
 * 列表多选状态。key 由各页面自己定义（保险箱用 v:/d: 前缀区分视频和文件夹）。
 * 用 Set 而不是状态列表：数量变化时只重组订阅了 [ids] 的地方。
 */
class ListSelection {
    var ids by mutableStateOf<Set<String>>(emptySet())
        private set

    /**
     * 是否处于多选模式。必须和 [ids] 分开：
     * 「取消全选」只是把勾选项清空，用户仍处于选择态（顶栏仍是「已选择 0 项」+ X），
     * 只有点 X / 返回键才是真正退出。早期直接从 ids 推导 active，
     * 一点「取消全选」就退出选择态，用户还要重新长按，属于明显的操作回退。
     */
    var active by mutableStateOf(false)
        private set

    val count: Int get() = ids.size

    fun contains(id: String): Boolean = id in ids

    /** 长按进入选择态并选中这一条 */
    fun enter(id: String) {
        active = true
        if (id !in ids) ids = ids + id
    }

    /**
     * 进入选择态但一条都不选。
     *
     * 「添加视频」这类页面要求一进来就是空选择状态（复选框常驻、可以做全选），
     * 与长按进入的语义不同：这里没有"被长按的那一条"，不能借用 [enter]。
     */
    fun begin() {
        active = true
        ids = emptySet()
    }

    fun toggle(id: String) {
        ids = if (id in ids) ids - id else ids + id
    }

    fun select(id: String) {
        if (id !in ids) ids = ids + id
    }

    fun replaceAll(ids: Collection<String>) {
        this.ids = ids.toSet()
    }

    /** 取消全选：只清勾选项，保留选择态 */
    fun clear() {
        ids = emptySet()
    }

    /** 退出选择态 */
    fun exit() {
        active = false
        ids = emptySet()
    }
}

/**
 * 多选选中角标：半透明深色圆底 + 白色实心对勾，放缩略图右上角。
 * 原 CheckCircle 的对勾是镂空的，会漏出缩略图底色，亮画面上几乎看不清；
 * 换成实心白色对勾后，无论底色明暗都一眼可辨。
 */
@Composable
fun SelectionBadge(
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!selected) return
    Box(
        // 20 → 18dp：与「新」角标（labelSmall + 上下 1dp，实测约 18dp 高）同高
        //（2026-12-28 用户要求「圆形对勾稍微调小一点，和新字标识差不多大小」）。
        modifier
            .size(18.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Check,
            contentDescription = "已选择",
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(12.dp),
        )
    }
}

/**
 * 缩略图左上角的文字角标（回收站里显示保留天数、「新」标记等）。
 *
 * 不加底色，只靠彩色字 + 一层暗色投影压在画面上。缩略图内容不可控，纯白字遇到亮画面
 * 会糊掉，投影是让它在任何画面上都能读出来的最小手段 —— 比半透明底板轻，也不挡画面。
 *
 * [accent] 是「新」标记用的主题强调色：纯白在浅色缩略图上几乎看不见（用户反馈过），
 * 强调色带色相，压在亮画面上还认得出来，也和全站的选中态是同一个颜色。
 * [warn] 留给回收站保留天数那种需要警示的场景（琥珀色）。
 */
@Composable
fun MediaCornerBadge(
    text: String,
    warn: Boolean = false,
    accent: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // 「新」改成主色实底的小胶囊：缩略图有亮有暗，只用主题色文字 + 投影时，
    // 压在雪景、白墙这类亮画面上几乎看不清（用户反馈「有阴影，看不清」）。
    // 实底之后不再需要阴影，对比度由底与字自己保证。
    if (accent) {
        androidx.compose.material3.Surface(
            modifier = modifier,
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ) {
            Text(
                text,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
        return
    }
    // 其余角标（字幕 / 回收站天数）仍是描边文字：它们在缩略图角上是次要信息，
    // 加底会让每张卡都多一块色块。保留阴影保证在画面内容上有边界。
    val density = androidx.compose.ui.platform.LocalDensity.current
    val blur = with(density) { 2.dp.toPx() }
    val lift = with(density) { 0.5.dp.toPx() }
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium.copy(
            shadow = androidx.compose.ui.graphics.Shadow(
                color = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.8f),
                offset = androidx.compose.ui.geometry.Offset(0f, lift),
                blurRadius = blur,
            ),
        ),
        color = if (warn) {
            androidx.compose.ui.graphics.Color(0xFFFFB74D)
        } else {
            androidx.compose.ui.graphics.Color.White
        },
        maxLines = 1,
        modifier = modifier,
    )
}

/**
 * 「被相册云同步放回来」的感叹号角标（可点击）。
 *
 * ## 位置必须与「新」角标重合
 *
 * 上一版把可点区域做成 `padding(6.dp) + size(40.dp)`，18dp 圆点因此被挤到
 * 约 6+11=17dp 的位置，而「新」角标是从 **8dp** 起排的 —— 同一张卡上两者
 * 相差近 10dp，一眼就能看出「它不在那个位置」。这正是用户两次反馈
 * 「感叹号位置还是不对」的原因。
 *
 * 现在改为：外层 40dp 可点区用 [offset] 反向补偿 3dp，
 * 让里面的 18dp 圆点左上角正好落在 **8dp** 的角上（40/2 - 18/2 = 11，
 * 11 - 8 = 3）。视觉位置 = 新角标的位置，只有可点面积更大
 * （18dp 的角标在手机上点不准，40dp 才够）。
 *
 * 颜色用**错误提示的同一档红**（与顶部提示卡片的 error 语气同源）：
 * 这不是信息，是「有件事没办成」——琥珀色读起来像提醒，红色才对得上语义。
 */
@Composable
fun RestoredWarningBadge(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = MaterialTheme.colorScheme.isDarkScheme()
    // 与 NoticeTone.ERROR 的 accent 取值保持一致（见 Notice.kt）
    val red = if (dark) {
        androidx.compose.ui.graphics.Color(0xFFFF8A8A)
    } else {
        androidx.compose.ui.graphics.Color(0xFFD32F2F)
    }
    Box(
        // 可点区 40dp：`TopStart` 对齐时它从容器左上角起算，
        // 圆心落在 20dp、圆点左上角落在 20-9=11dp。
        // 要让圆点落在 8dp（与「新」角标一致），整体左上各挪 -3dp。
        // 用 offset 而不是 padding：padding 会撑进布局尺寸、把同级角标推偏。
        modifier = modifier
            .offset(x = (-3).dp, y = (-3).dp)
            .size(40.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(18.dp)
                .background(red, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "!",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = androidx.compose.ui.graphics.Color.White,
            )
        }
    }
}

/**
 * 多选态的卡片边界：选中 = 2dp 主题色描边 + 主题色薄纱；
 * 未选中但处于多选态 = 1dp 次级描边。底材沿用玻璃卡，不退化成一块纯色板。
 */
@Composable
fun Modifier.selectionCardOutline(
    selected: Boolean,
    selecting: Boolean,
    pressed: Boolean = false,
    /**
     * 「在文件夹中显示」定位到的那一张：复用选中态的描边 + 薄纱，但不显示勾选圈、
     * 也不进入多选态，单击仍是播放。用它把目标视频从一堆同类卡片里标出来。
     */
    focused: Boolean = false,
): Modifier {
    // focused 只借选中态的外观；一旦进入多选，就完全交回 selected/selecting 管，
    // 避免出现一张「看起来选中却没有勾选圈」的卡让人误判。
    val marked = selected || (focused && !selecting)
    if (!marked && !selecting) return mediaCardOutline(pressed = pressed)
    val shape = RoundedCornerShape(PageMetrics.CardRadius)
    // 用用户当前主题色（与玻璃卡薄纱同源），而不是系统 primary，避免换主题后描边与底色串色。
    val accent = com.yaoahos.mypureplayer.ui.components.appGlass().accent
    // 按压走全站统一的 [glassPressOverlay]：早先按下是把整张卡切成 tinted
    // （主题色 12%），与卡片自己的淡蓝底只差 2~3/255，按下去几乎没有反馈。
    val base = appGlassSurface(
        shape = shape,
        tinted = marked,

    ).glassPressOverlay(pressed, shape, foreground = true)
    val outlined = base.border(
        width = if (marked) 2.dp else 1.dp,
        color = if (marked) accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
        shape = shape,
    )
    if (!marked) return outlined
    // 薄纱必须跟着卡片圆角走。原来是 drawRect（直角铺满），圆角外侧会多出
    // 四个小直角 —— 深色主题下是一圈明显的方角，用户原话「圆角边框之外会漏出直角」。
    return outlined.drawBehind {
        val r = PageMetrics.CardRadius.toPx()
        drawRoundRect(
            color = accent.copy(alpha = 0.10f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
    }
}

/**
 * 文件夹 / 视频 / 网络位置共用的卡片边界。
 *
 * **全站唯一卡片外观入口**：视频卡、文件夹卡、连接卡、更多页入口行、设置分组都用它。
 * 它现在直接把工作交给 [appGlassSurface]，不再自己"平色 + 描边"画一遍 ——
 * 那套画法没有片体渐变和斜向高光，与设置页的玻璃卡放在一屏里就是两种材质：
 * 一个像玻璃片，一个像磨砂色块。
 *
 * 按下时叠一层全站统一的按压淡片（[glassPressOverlay]），强度与节奏和设置页的行完全一致。
 * 早先按下是把整卡切成 [appGlassSurface] 的 `tinted`（主题色 12%）：卡片本身已经带
 * 同色相的底，两者只差 2~3/255，用户反馈"文件夹、视频点了没反应"。
 *
 * [selected] 用于「正在播放的那一行」。再加两条**形状**信号：整片 10% 强调色薄纱 +
 * 左边一根 3.5dp 圆头竖条。形状比颜色更容易在余光里被认出来，也不必把底色压得很重。
 */
@Composable
fun Modifier.mediaCardOutline(
    pressed: Boolean = false,
    selected: Boolean = false,
): Modifier {
    val accent = com.yaoahos.mypureplayer.ui.components.appGlass().accent
    val shape = RoundedCornerShape(PageMetrics.CardRadius)
    val base = appGlassSurface(
        shape = shape,
        tinted = selected,

    ).glassPressOverlay(pressed, shape, foreground = true)
    if (!selected) return base
    return base.drawBehind {
        val r = PageMetrics.CardRadius.toPx()
        drawRoundRect(
            color = accent.copy(alpha = 0.10f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        val w = 3.5.dp.toPx()
        val inset = 9.dp.toPx()
        drawRoundRect(
            color = accent,
            topLeft = androidx.compose.ui.geometry.Offset(0f, inset),
            size = androidx.compose.ui.geometry.Size(w, (size.height - inset * 2f).coerceAtLeast(0f)),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 2f, w / 2f),
        )
    }
}

/**
 * 分区标题：一条短主题色竖线 + 文字。
 *
 * 本地页的「文件夹 / 视频」、设置页的「外观 / 播放 / 存储」、关于页的「功能范围 / 权限说明」
 * 原来有三种写法（带竖条 / 纯彩色小字 / 纯灰字），同一 App 里像三个不同的设计。
 * 现在统一走这一个组件：竖条高度、文字字号、左侧缩进都唯一。
 */
@Composable
fun SectionLabel(
    text: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    Row(
        modifier
            .fillMaxWidth()
            // 顶部不留额外间距：首个分类标题到顶栏 = ContentTopGap(8)，
            // 与文件夹/视频卡片直接到顶栏的距离一致；下方仍留 6dp 与卡片分隔。
            .padding(start = 4.dp, end = 4.dp, top = 0.dp, bottom = if (compact) 4.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(width = 3.dp, height = if (compact) 13.dp else 16.dp)
                // 圆角交给 background 的 outline 画，不再 clip：这是一条 3×16dp 的竖线，
                // 为它单独建一个离屏图层不划算，页面上一出现就是好几条。
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)),
        )
        Text(
            text,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** 旧名保留：本地页仍在用，行为与 [SectionLabel] 完全一致 */
@Composable
fun MediaSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) = SectionLabel(text = text, modifier = modifier)

/**
 * 按屏幕宽度自适应宫格的最小列宽：不写死列数，由 [androidx.compose.foundation.lazy.grid.GridCells.Adaptive]
 * 自己算能放几列。
 *
 * 每一档的值是**按目标列数反推**的，不是"屏幕越大格子越大"：
 * 列数 = floor((可用宽 + 间距) / (minSize + 间距))，间距 10dp、页面左右各 16dp。
 *
 * 手机竖屏原来给 84dp —— 393dp 屏可用 361dp，正好差 1.25dp 放不下第 4 列，
 * 于是掉成 3 列、每格宽 113dp，一行只有三张、每张巨大（用户反馈"一行三个有点太大了"）。
 * 收到 76dp 之后同样宽度稳稳落在 4 列、每格 82.75dp，数量与大小同时改善。
 *
 * 手机横屏（约 851dp）给 124dp → 6 列，每格约 128dp；平板竖屏 5 列、大平板逐步加列。
 */
@Composable
fun adaptiveMediaGridMinSize(): Dp {
    val widthDp = LocalConfiguration.current.screenWidthDp
    // 大屏不再沿用手机的「最小列宽」：平板竖屏约 813dp 时若是 104dp，
    // 会排成 7 列、单卡只有 90dp 左右，缩略图小到看不清。按屏幕档位放大单卡，
    // 平板竖屏稳定在 5 列、横屏 6~7 列，视觉密度与手机竖屏（4 列）保持接近。
    return when {
        widthDp >= 1280 -> 176.dp  // 大平板横屏：约 6~7 列
        widthDp >= 1000 -> 156.dp  // 平板横屏：约 6 列
        widthDp >= 700 -> 148.dp   // 平板竖屏：约 5 列
        widthDp >= 480 -> 112.dp   // 小平板、折叠屏展开、分屏：约 4 列
        else -> 76.dp              // 手机竖屏：4 列
    }
}

/**
 * 宫格列定义：在档位边界保持**列数单调不减**。
 *
 * 直接用 `GridCells.Adaptive(minSize = adaptiveMediaGridMinSize())` 有一个副作用：
 * 屏越宽 minSize 越大（76 → 112 → 148 → 156 → 176dp），跨档那一帧列数会往回掉。
 * 按列数公式 `floor((可用宽+间距)/(minSize+间距))` 实测：
 *   · 1000dp 处 148→156 档：6 → 5 列
 *   · 1280dp 处 156→176 档：7 → 6 列
 * 拖动窗口或旋转屏幕时列数一增一减，观感比「一直少一列」更差。
 *
 * 这里不再把列数交给 Adaptive 隐式换算，而是自己算：
 * 每档取 `max(本档列数, 更窄档位在其上限宽度已达成的列数)`。
 * 下界用的是「更窄档上限宽度」而非「当前宽度用更窄 minSize 反算」——
 * 后者会在大屏上算出十几列，把平板放大的单格又压回手机密度。
 * 单格宽 = (可用宽 - 间距×(列数-1))/列数，仍随屏宽放大。
 */
@Composable
fun adaptiveMediaGridCells(): GridCells {
    val widthDp = LocalConfiguration.current.screenWidthDp
    val available = widthDp - 32f      // 页面左右各 16dp
    val gap = 10f
    fun columns(minSize: Float, width: Float = available): Int =
        ((width + gap) / (minSize + gap)).toInt().coerceAtLeast(1)
    val (minSize, lowerBound) = when {
        widthDp >= 1280 -> 176f to columns(156f, 1280f - 32f)
        widthDp >= 1000 -> 156f to columns(148f, 1000f - 32f)
        widthDp >= 700 -> 148f to columns(112f, 700f - 32f)
        widthDp >= 480 -> 112f to columns(76f, 480f - 32f)
        else -> 76f to 1
    }
    return GridCells.Fixed(maxOf(columns(minSize), lowerBound))
}

/**
 * 列表模式下的多列最小列宽。
 *
 * 手机竖屏给一个很大的值 => 强制单列，行为与旧版一致；
 * 平板/宽屏按此值自动分 2~3 列，避免单列被拉到一千多 dp、右侧留一大片空白。
 * 每列至少 480dp，保证 132dp 缩略图 + 标题 + 时长仍有充足空间。
 */
@Composable
fun listRowMinSize(): Dp {
    val widthDp = LocalConfiguration.current.screenWidthDp
    return when {
        widthDp >= 1600 -> 560.dp  // 大平板横屏：约 3 列
        widthDp >= 1100 -> 520.dp  // 平板横屏：约 2 列
        // 平板竖屏约 813dp：480dp 只能排 1 列，行会被拉得很宽；降到 380dp 得到 2 列。
        widthDp >= 700 -> 380.dp   // 平板竖屏：约 2 列
        else -> 1_000.dp           // 手机：强制单列
    }
}

/**
 * 列表模式用的列定义。
 *
 * 手机上就是**单列**，直接用 [GridCells.Fixed] 而不是
 * `Adaptive(minSize = 1000.dp)`（2026-12-15 用户反馈「列表展示时进入会顿一下，
 * 没有网格进入时快」）。`Adaptive` 每次测量都要按可用宽度反算列数与列宽，
 * 而这里的结果恒为 1 列 —— 白白多一轮计算，首帧就能感觉到那一下。
 * 宽屏仍走 Adaptive，因为那里确实要按宽度分 2~3 列。
 */
@Composable
fun listRowColumns(): GridCells {
    val widthDp = LocalConfiguration.current.screenWidthDp
    return if (widthDp >= 700) GridCells.Adaptive(minSize = listRowMinSize()) else GridCells.Fixed(1)
}

/**
 * 密码框右侧的眼睛图标：点一下在明文与掩码之间切换。
 * 统一用它代替「显示 / 隐藏」文字按钮，输入框右侧宽度固定、不跳动。
 */
@Composable
fun PasswordEye(visible: Boolean, onToggle: () -> Unit) {
    GlassIconButton(onClick = onToggle) {
        Icon(
            imageVector = if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
            contentDescription = if (visible) "隐藏密码" else "显示密码",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun DurationBadge(text: String, modifier: Modifier = Modifier) {
    if (text.isBlank()) return
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(7.dp),
        color = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.62f),
        contentColor = androidx.compose.ui.graphics.Color.White,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

/** 宫格卡片 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun VideoGridCard(
    item: VideoItem,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    progress: Float? = null,
    selected: Boolean = false,
    selecting: Boolean = false,
    /** 「在文件夹中显示」定位到的目标：只加描边，不进多选、单击仍播放。 */
    focused: Boolean = false,
    /** 回收站等页面需要显示原位置等信息时传入；不传则沿用全站统一的「时长 · 大小」。 */
    metaOverride: String? = null,
    metaMaxLines: Int = 1,
    /** 缩略图左上角的角标（回收站：剩余保留天数）；为 null 时不绘制。 */
    badgeText: String? = null,
    badgeWarn: Boolean = false,
    /**
     * 最近播放的那一条：标题着色，便于在一屏里一眼找到上次看到哪儿。
     *
     * 本地与网络用**同一种颜色**（主题主色）。以前两类各用一个色相区分来源，
     * 结果同一屏里出现两种高亮，反而要读者记「哪个颜色代表哪一类」；
     * 主色在这套浅底上对比已经够（浅色下按 4.5:1 定档），一色到底更好认。
     */
    lastPlayed: Boolean = false,
    /**
     * 这条视频是被系统相册云同步放回来的（删过一次又被补回原位）。
     *
     * 卡片左上角显示可点击的感叹号，点它解释来由；**点视频本体仍然是播放** ——
     * 标记只做告知，不占用主操作。
     */
    restoredMark: Boolean = false,
    onMarkClick: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    val flashClick = rememberFlashClick(onClick)
    // 卡片宽度随屏幕变化很大（手机窄列 / 平板宽列），字号跟着分档，避免窄卡片标题更挤、宽卡片字太小
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 100.dp
        // 图片区独立成块，文字信息脱离背景直接排在下方并居中，不再有整卡的浅色底
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .selectionCardOutline(pressed = pressed, selected = selected, selecting = selecting, focused = focused)
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = flashClick,
                    onClickLabel = if (selecting) "选中/取消选择" else "播放",
                    onLongClick = onLongClick,
                    onLongClickLabel = if (onLongClick != null) "更多操作" else null,
                    role = Role.Button,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 缩略图左右不再内缩：直接铺满卡片宽度，由卡片自身的圆角裁切，
            // 一格里能看到的画面更大，一行也就能多放一格。
            // 进度条比例提前算：角标要据此判断"看过的就不再算新片"
            val watch = rememberWatchMeta(item)
            val ratio = if (progress != null) progress else watchProgress(item, watch)
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f),
            ) {
                VideoThumb(item, Modifier.fillMaxSize(), cornerRadius = 0.dp, roundedTop = true)
                // 外部指定的角标（回收站剩余天数）优先；没有时用「新 / 字幕」自动角标。
                // **有感叹号时不显示**：两者占同一个位置（左上角 8dp），叠在一起谁都看不清；
                // 被云同步放回来这条信息比「新」更要紧（它关系到能不能删掉）。
                if (!restoredMark) {
                    (badgeText ?: autoCornerBadge(item, watch))?.let {
                        // 8dp：缩略图上沿是圆角，贴 6dp 时角标右下角会压到圆弧外的空白
                        MediaCornerBadge(
                            it,
                            warn = badgeWarn,
                            accent = badgeText == null && it == "新",
                            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                        )
                    }
                }
                if (restoredMark) {
                    RestoredWarningBadge(
                        onClick = { onMarkClick?.invoke() },
                        modifier = Modifier.align(Alignment.TopStart),
                    )
                }
                SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 5.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // 标题固定单行：不同长度的片名不会因为占 1 行还是 2 行把卡片撑成不同高度。
                //
                // **改回单行**（2026-12-14 用户反馈「完全没必要动网格 UI」）：
                // 宫格的密度靠单行标题 + 固定 18dp 槽位保证，一旦放到两三行，
                // 每张卡高度不一致、一屏放的行数也变了 —— 用户看到的就是「网格变差」。
                // 三行标题是**列表行**的需求（那里一行只有一条，横向空间足够），
                // 见下方 VideoListRow。
                Text(
                    text = item.title,
                    style = if (compact) {
                        MaterialTheme.typography.labelMedium
                    } else {
                        MaterialTheme.typography.titleSmall
                    },
                    color = if (lastPlayed) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        androidx.compose.ui.graphics.Color.Unspecified
                    },
                    // 必须显式居中：Text 一旦 fillMaxWidth，文字默认从行首排，
                    // 父级 Column 的 horizontalAlignment 管不到行内文本。
                    // 缺这一条的表现是「标题贴左、下面的时长居中」，同一张卡片两条基线对不齐。
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().height(18.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaOverride ?: videoMeta(item, withSize = false),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                    // 副标题默认一行（与上面两行标题合计三行，正好是用户要的
                    // 「标题+副标题最多三行」）。回收站例外：它把「原位置 + 删除时间」
                    // 塞进副标题，一行装不下，那里显式传 metaMaxLines = 2。
                    maxLines = metaMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
                // 外部传入的固定进度优先；否则订阅历史，删记录后进度条自己会消失。
                //
                // **槽位恒定 6dp，不论有没有进度都占位**（2026-12-06 修卡片抖动）。
                // 原来是 `if (ratio > 0f)` 才组合 Spacer + 进度条：时长探测完成的那一刻
                // `watchProgress` 才可能从 0 变成 >0（它要求 total>0，而 total 就是时长），
                // 于是卡片高度突然多出 3+3=6dp —— 用户看到的就是
                // 「加载出视频时长时，卡片偶尔会收缩/放大一下」。
                // 现在槽位固定、只把进度条的可见性交给 alpha：布局尺寸永远不变。
                Spacer(Modifier.height(3.dp))
                Box(Modifier.fillMaxWidth(0.86f).height(3.dp)) {
                    if (ratio > 0f) {
                        WatchProgressBar(
                            progress = { ratio.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxSize(),
                            // 与播放列表详情同一条轨道，别在玻璃卡上换成更显眼的 primaryContainer
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                        )
                    }
                }
            }
        }
    }
}

/** 列表行 */
/**
 * 列表行容器：铺满可用宽度，不再限宽居中。
 *
 * 旧版把行限到 720dp 居中，在平板上会在两侧留下大片空白；现在列表布局本身
 * 在宽屏会切换为多列网格，每行自然铺满自己那一列，因此这里只需要铺满即可。
 */
@Composable
fun ListRowContainer(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth()) { content() }
}

/**
 * 列表行左侧图位的统一尺寸（16:9）。
 *
 * 视频行与文件夹行**必须共用这一组值**，否则两者在同一个列表里左右错位、
 * 图标视觉重量也会不一致。
 * 保险箱等其它列表页也引用同一组值，保证全站行高一致。
 *
 * **132×76 / 8dp 内边距 —— 全站原始尺寸（2026-12-14 还原）**。
 * 上一轮为了「一屏多显示 2~3 条」把它缩到 112×63、上下内边距压到 0，
 * 真机上观感是缩略图变成一张小邮票、整行挤在一起，用户原话
 * 「是不是把列表高度和缩略图占位图等高度都缩小了，看着很拥挤」。
 * 列表页主要靠标题辨认，图位够大才好扫；密度靠标题行数控制（三行），
 * 不该靠压图位换行数。
 */
internal val ListRowThumbWidth = 120.dp
internal val ListRowThumbHeight = 72.dp

/**
 * 列表行的上下内边距。
 *
 * 8dp：与图位一起决定整行高度（76 + 8×2 = 92dp），与文件夹行、保险箱行一致。
 */
internal val ListRowVerticalPadding = 8.dp

/** 缩略图与右侧文字之间的留白 */
internal val ListRowTextStartPadding = 12.dp

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun VideoListRow(
    item: VideoItem,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean = false,
    selecting: Boolean = false,
    /** 「在文件夹中显示」定位到的目标：只加描边，不进多选、单击仍播放。 */
    focused: Boolean = false,
    metaOverride: String? = null,
    metaMaxLines: Int = 1,
    /** 缩略图左上角的角标（回收站：剩余保留天数）；为 null 时不绘制。 */
    badgeText: String? = null,
    badgeWarn: Boolean = false,
    /**
     * 最近播放的那一条：标题着色，便于在一屏里一眼找到上次看到哪儿。
     *
     * 本地与网络用**同一种颜色**（主题主色）。以前两类各用一个色相区分来源，
     * 结果同一屏里出现两种高亮，反而要读者记「哪个颜色代表哪一类」；
     * 主色在这套浅底上对比已经够（浅色下按 4.5:1 定档），一色到底更好认。
     */
    lastPlayed: Boolean = false,
    /** 被系统相册云同步放回来：图位左上角挂可点击的感叹号，点视频本体仍是播放 */
    restoredMark: Boolean = false,
    onMarkClick: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    val flashClick = rememberFlashClick(onClick)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectionCardOutline(pressed = pressed, selected = selected, selecting = selecting, focused = focused)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = flashClick,
                onClickLabel = if (selecting) "选中/取消选择" else "播放",
                onLongClick = onLongClick,
                onLongClickLabel = if (onLongClick != null) "更多操作" else null,
                role = Role.Button,
            )
            // **横向也不再留白，只有右侧给文字留出呼吸**：
            // 缩略图贴住卡片上、下、左三条边（用户 2026-12-14 要求）。
            .padding(horizontal = 10.dp, vertical = ListRowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 进度先算：角标据此判断"看过的就不再算新片"
        val watch = rememberWatchMeta(item)
        val ratio = watchProgress(item, watch)
        // 图位 112×63（16:9）：行高从约 92dp 降到约 75dp，一屏多显示 2~3 条。
        // 之前 132×76 是按「大缩略图更好认」定的，但列表页主要靠标题辨认，
        // 过高的行反而让一屏条目变少、滚动成本上升。
        Box(Modifier.size(width = ListRowThumbWidth, height = ListRowThumbHeight)) {
            // **圆角保持 14dp 不变**（图位缩到 112×63 也不跟着缩）：
            // 角标按「14dp 圆角 + 8dp 内边距落在直角区」定位，缩圆角会让 8dp
            // 内边距重新压到圆弧上，角标与圆角打架。尺寸与圆角是两件事。
            VideoThumb(item, Modifier.fillMaxSize(), cornerRadius = 14.dp)
            // 有感叹号时不显示「新 / 字幕」—— 两者位置相同，见宫格卡片处的说明
            if (!restoredMark) {
                (badgeText ?: autoCornerBadge(item, watch))?.let {
                    // 缩略图左上角现在是卡片同款大圆角，角标要避开这段圆弧
                    MediaCornerBadge(
                        it,
                        warn = badgeWarn,
                        accent = badgeText == null && it == "新",
                        modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                    )
                }
            }
            if (restoredMark) {
                RestoredWarningBadge(
                    onClick = { onMarkClick?.invoke() },
                    modifier = Modifier.align(Alignment.TopStart),
                )
            }
            SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(4.dp))
        }
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
        ) {
            // 列表行标题：**最多三行**（2026-12-14 用户要求）。
            //
            // 原来这里压根没有 maxLines —— 默认就是不限行，所以一条
            // `[大明王朝1566].Ming.Dynasty.in.1566.2007.S01E29.1080p.WEB-DL.H264.AAC-UBWEB`
            // 会被完整折成五六行，行高被撑得很高、同一屏的条目长短参差。
            //
            // 三行：既能让长片名可读（截图里那种「大明王朝1566」+ 后续编码），
            // 又不会把行撑到失控；更长的部分省略，详情页看全。
            //
            // **标题与副标题的行数**：标题 3 行、副标题固定 1 行（2026-12-15 与文件夹行统一）。
            //
            // **换行统一走 wrapText**（2026-12-15 用户定调：文字铺满后只要标点不在行首
            // 都可以换行）。之前这里插零宽空格当断点，断点位置与行宽无关，于是
            // 「居家男.」「燃情岁」这类短段经常独占一行、右边一大片空白，各行空白不一。
            // WrapLineBreak + wrapText 不改断点位置，只保证闭合标点不掉到行首，
            // 排版器按可用宽度自然铺满，各行长度才对得齐。
            Text(
                text = wrapText(item.title),
                style = MaterialTheme.typography.titleSmall.copy(lineBreak = WrapLineBreak),
                color = if (lastPlayed) {
                    MaterialTheme.colorScheme.primary
                } else {
                    androidx.compose.ui.graphics.Color.Unspecified
                },
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = metaOverride ?: videoMeta(item),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // 副标题固定 1 行：标题 3 行 + 这里 1 行 = 正好 4 行上限。
                // 与文件夹行统一（那也是 3 行标题）——用户明确要求「视频和文件夹要一起改」，
                // 长片名不再被砍成一截。回收站那种长副标题在列表行同样截断，详情页能看全。
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // 同宫格卡：槽位恒定，避免时长/历史到位后行高跳动
            // 进度槽位**只在真的有进度时才画**（2026-12-15 性能修正）：
            // 原来无论有没有观看记录都摆一个 3dp 高的 Box，一屏十几行就是十几个
            // 空节点参与布局与绘制 —— 列表模式进入比宫格顿一下，这里是一部分原因。
            // 没有进度时行高会少 7dp（4dp Spacer + 3dp Box），但那是正常差异，
            // 反而让「看过 / 没看过」在行高上一眼可分。
            if (ratio > 0f) {
                Spacer(Modifier.height(4.dp))
                WatchProgressBar(
                    progress = { ratio.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                )
            }
        }
    }
}

/**
 * 视频的有效时长：先看列表项自带的 durationMs，再退到抽帧时记下的缓存，
 * 再退到历史记录里的总时长，最后对本地条目查当前媒体库。
 *
 * 最后一档专治「正在播放」列表里的 00:00：那份队列是从 queue.json 恢复的旧快照，
 * 当时的 durationMs 可能是 0，之后 MediaStore 扫到了也不会回写快照。
 */
fun mediaDuration(item: VideoItem): Long {
    val known = Thumbnails.displayDuration(item)
    if (known > 0L) return known
    val fromHistory = Graph.history.historyDuration(item.id, item.source)
    if (fromHistory > 0L) return fromHistory
    if (item.source == MediaSource.LOCAL) {
        Graph.local.videos.value.firstOrNull {
            it.id == item.id || (item.localPath != null && it.localPath == item.localPath)
        }?.durationMs?.takeIf { it > 0L }?.let { return it }
    }
    return 0L
}

/**
 * 全站统一的细进度条。
 *
 * 不用 Material3 的 LinearProgressIndicator：这个版本会在轨道末端画一个 stopIndicator
 * 圆点（默认主题色），看着像多出来的按钮；而不同页面传参不一致又会出现主题色/灰色混用。
 * 这里只画一层轨道 + 一层进度，两端都是圆角、没有多余端点。
 */
@Composable
fun WatchProgressBar(
    progress: () -> Float,
    modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
    trackColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
) {
    // 用 Canvas 直接画两条圆角矩形，不再「clip + 两个 Box + background」。
    //
    // clip 会为这一条 3dp 高的进度条单独建一个离屏图层：宫格里一屏最多二十条
    // 「看过一半」的进度条，就是二十个白建的层。进度直接读 lambda，只在绘制阶段
    // 取值，进度变化只重绘不重组。
    androidx.compose.foundation.Canvas(
        modifier.height(3.dp),
    ) {
        val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f)
        drawRoundRect(color = trackColor, cornerRadius = radius)
        val done = size.width * progress().coerceIn(0f, 1f)
        if (done > 0f) {
            drawRoundRect(
                color = color,
                size = androidx.compose.ui.geometry.Size(done, size.height),
                cornerRadius = radius,
            )
        }
    }
}

/**
 * 续播位置（毫秒）：订阅历史表，而不是读一次快照。
 *
 * 原来这里直接调 [Graph.history.resumePosition]，拿到的是「组合那一刻」的值。
 * 删掉历史后历史表变了，但卡片没有订阅它，于是进度条一直留在原位，
 * 必须手动下拉刷新触发重组才消失。
 */
@Composable
fun rememberResumePosition(item: VideoItem): Long {
    val entries by Graph.history.history.collectAsStateWithLifecycle()
    return remember(entries, item.id, item.source) {
        entries.firstOrNull { it.videoId == item.id && it.source == item.source }?.positionMs ?: 0L
    }
}

/**
 * 一条视频的观看元信息。
 *
 * [updatedAt] 是历史记录最后一次写入的时刻 —— 「新」角标要判断「这条是不是在
 * 用户点过『全部恢复』之后才看的」，光有进度比例不够：恢复那一刻所有视频的进度都
 * 还在，分不出「恢复后看过」和「恢复前看过」。
 */
private data class WatchMeta(val positionMs: Long, val updatedAt: Long)

/** 订阅历史表拿这一条的观看信息；没有记录时两项都为 0。 */
@Composable
private fun rememberWatchMeta(item: VideoItem): WatchMeta {
    val entries by Graph.history.history.collectAsStateWithLifecycle()
    return remember(entries, item.id, item.source) {
        entries.firstOrNull { it.videoId == item.id && it.source == item.source }
            ?.let { WatchMeta(it.positionMs, it.updatedAt) }
            ?: WatchMeta(0L, 0L)
    }
}

/** 卡片进度条比例：位置与总时长都走可订阅的来源，历史增删后立即跟着变。 */
@Composable
private fun watchProgress(item: VideoItem, meta: WatchMeta): Float {
    val total = rememberMediaDuration(item)
    return if (total > 0L && meta.positionMs > 0L) {
        (meta.positionMs.toFloat() / total).coerceIn(0f, 1f)
    } else {
        0f
    }
}

/**
 * 列表缩略图的自动角标：7 天内新增且没看过的标「新」，其次标「字幕」。
 *
 * 「已看」不在这里表达 —— 卡片底部的进度条已经说明了看到哪儿，
 * 再加一个「已看」角标是同一件事说两遍。
 *
 * 关于「新」的判断口径（用户问过三次）：
 * - 基础是「文件修改时间在 7 天内」**且**「没看过」（只要出过画面就算看过）；
 * - 用户在设置里做过「重置」之后，按那一项的结果走：
 *   全部恢复 → [NewBadge.ALL_NEW] 所有视频先都带角标，**之后再播过的逐个摘掉**
 *   （按 [com.yaoahos.mypureplayer.data.AppSettings.newBadgeResetAt] 这个时刻区分）；
 *   全部清除 → [NewBadge.NONE] 所有都不带；
 *   普通时间戳基线 → 只有比基线更新的文件才算新。
 *
 * 这里直接读设置快照（[com.yaoahos.mypureplayer.data.SettingsRepo.currentOrNull]），
 * 不订阅 flow：一屏二十张卡各挂一套设置订阅，滚动会明显变重。
 * 重置动作发生在设置页，回到列表时列表本来就会重建，读到的自然是最新基线。
 */
private fun autoCornerBadge(item: VideoItem, meta: WatchMeta): String? {
    val settings = Graph.settings.currentOrNull()
    val baseline = settings?.newBadgeSince ?: 0L
    val resetAt = settings?.newBadgeResetAt ?: 0L
    // 「全部恢复」是一个**时刻**，不是永久标签：那一刻起全部按未读算，
    // 之后真的播过的（历史更新时间晚于恢复时刻）才逐个摘掉。
    // 以前这里是直接 return "新"，点过一次「全部恢复」就再也摘不下来 ——
    // 用户看到的就是「播放视频后新标识不消失」。
    if (baseline == NewBadge.ALL_NEW) {
        val readAfterReset = meta.updatedAt > 0L && meta.updatedAt > resetAt
        return if (readAfterReset) null else "新"
    }
    // 看过就摘：原来要求进度超过片长 1%，两小时的片子得播满一分多钟才摘得掉，
    // 看几秒退出来标识还挂着。按「出过画面」算（300ms，与历史写入的门槛一致）。
    if (meta.positionMs > 300L) return null
    // 网络视频没有「文件修改时间」：SMB 的 mtime 要与服务器时区对齐才可信，
    // 部分固件直接给 0，按时间判断会让它们永远不新。
    val isNew = if (baseline == NewBadge.NONE) {
        false
    } else {
        val weekAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        item.dateModified > maxOf(weekAgo, baseline)
    }
    if (isNew) return "新"
    if (item.hasSubtitle) return "字幕"
    return null
}

/**
 * 卡片副标题只保留「时长 · 大小」两项：
 * 观看进度交给卡片底部的进度条表达，不再堆「已看 / 百分比 / 总时长」三段文字。
 */
@Composable
private fun videoMeta(item: VideoItem, withSize: Boolean = true): String {
    val total = rememberMediaDuration(item)
    val parts = mutableListOf<String>()
    if (total > 0L) parts.add(Formats.formatDuration(total))
    // 手机端窄卡片放不下两段信息，只留时长，避免一行被省略号切得零碎
    if (withSize && item.sizeBytes > 0L) parts.add(Formats.formatSize(item.sizeBytes))
    return parts.joinToString(" · ")
}

/**
 * 卡片上要显示的时长。
 *
 * 网络视频的时长要等后台探测完容器才有，所以这里订阅时长版本号：
 * 每补上一个就精确重绘对应的卡片，而不是整页刷新或一直显示 0。
 */
@Composable
fun rememberMediaDuration(item: VideoItem): Long {
    // 条目本身带时长（本地视频由 MediaStore 扫出，网络视频抽帧后也会写回）时不需要
    // 订阅任何东西：本地一屏二十张卡就能少挂二十套生命周期监听，滚动明显更轻。
    if (item.durationMs > 0L) return item.durationMs
    val version by Thumbnails.durationVersion.collectAsStateWithLifecycle()
    return remember(item.id, item.durationMs, version) { mediaDuration(item) }
}


/**
 * 文件夹图形：只画图形本身，底色与圆角由外面的卡片统一决定。
 *
 * 颜色用主色的柔和版本（primary 的 82% 不透明度），和视频缩略图的照片放在一起时
 * 不会因为一块高饱和实心色跳在眼前。
 *
 * 尺寸完全交给调用方：[modifier] 定宽度，本函数按 [FOLDER_ART_RATIO] 推出高度。
 * 图形画布已经在 `folder_card.xml` 里收到包围盒，所以这里拿到的矩形就是
 * **看得见的那个矩形**，卡片边距可以直接按它算，不用再减去图形内部留白。
 */
@Composable
private fun FolderArtwork(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.82f)
    // 矢量图标先栅格化再画。
    //
    // 一个目录里三十多个文件夹卡片时，每张卡都要在离屏层里重画一遍矢量路径，
    // 首次进入要 100ms 以上一帧。同一 tint 的图标在所有卡上是完全一样的，
    // 所以只栅格化一次（512px 足够任何卡片尺寸）、之后所有卡片共享同一张位图，
    // 绘制退化成一次 drawImage。
    val bitmap = remember(tint) { folderArtBitmap(context, FOLDER_ART_PX, tint) }
    val artModifier = modifier.aspectRatio(FOLDER_ART_RATIO)
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            modifier = artModifier,
            // 位图本身已是 57:41，FillBounds 只是避免亚像素误差在边缘留一条缝
            contentScale = ContentScale.FillBounds,
        )
    } else {
        Icon(
            painter = painterResource(R.drawable.folder_card),
            contentDescription = null,
            tint = tint,
            modifier = artModifier,
        )
    }
}

/**
 * 文件夹图形的宽高比，与 `folder_card.xml` 的画布一致（56:45）。
 *
 * 就是设计稿原比例。卡片高度锁死在视频卡尺寸时，为了让宽度铺满，图形被压到 1.9:1，
 * 文件夹成了一根横条；往回走到 1.39:1 仍然偏扁、顶部留白只剩 3dp。
 * 现在卡片允许比视频卡高一点，比例回到 1.24:1，标签与主体的关系才是设计意图。
 */
private const val FOLDER_ART_RATIO = 56f / 45f
private const val FOLDER_ART_RATIO_H = 45f / 56f

/** 文件夹图标预渲染宽度；卡片最宽约 180dp（大平板），按 3x 密度留足余量 */
private const val FOLDER_ART_PX = 512

/** 文件夹图标位图缓存：key = 尺寸 + 颜色，条目极少（同一列表里所有卡共用一张） */
private val folderArtCache = android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(6)

private fun folderArtBitmap(
    context: android.content.Context,
    px: Int,
    tint: androidx.compose.ui.graphics.Color,
): androidx.compose.ui.graphics.ImageBitmap? {
    val key = "$px:${tint.value}"
    folderArtCache.get(key)?.let { return it }
    return runCatching {
        val drawable = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.folder_card)
            ?: return null
        androidx.core.graphics.drawable.DrawableCompat.setTint(drawable, tint.toArgb())
        // 按图形自己的比例栅格化。原先塞进 px×px 的方形 bounds，VectorDrawable 会把
        // 非等比拉到正方形，文件夹因此显得又方又窄。
        val h = (px * FOLDER_ART_RATIO_H).toInt().coerceAtLeast(1)
        drawable.setBounds(0, 0, px, h)
        val bmp = android.graphics.Bitmap.createBitmap(px, h, android.graphics.Bitmap.Config.ARGB_8888)
        drawable.draw(android.graphics.Canvas(bmp))
        bmp.asImageBitmap().also { folderArtCache.put(key, it) }
    }.getOrNull()
}

/** 文件夹宫格卡片：本地与网络共用，保持同一套视觉语言 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun MediaFolderGridCard(
    name: String,
    subtitle: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean = false,
    selecting: Boolean = false,
    /** 这个目录里装着最近播放过的那一条：标题跟着上色，逐级退出去也能顺着找到 */
    lastPlayed: Boolean = false,
    /**
     * 正在对这个目录做首次预检（`SmbClient.list` 还没回来）。
     *
     * 没有它的时候，点文件夹到真正跳进去之间可能好几秒（服务端 慢/DLNA 目录深），
     * 而界面**一点反馈都没有** —— 就是用户说的「点击没反应」。
     * 预检是网络 I/O，压不下去，但必须让用户看见在动。
     */
    pending: Boolean = false,

) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    val flashClick = rememberFlashClick(onClick)
    // 这里原来用 BoxWithConstraints 取 maxWidth 来决定图标尺寸与字号。
    // 它是 SubcomposeLayout：每张卡都要在**离屏图层内**再跑一次子组合，
    // 一屏三十多个文件夹卡片时，进入目录的首次绘制实测要 147ms 一帧。
    // 现在字号按屏幕宽度分档（与 adaptiveMediaGridMinSize 的档位一致），
    // 图标只给 `fillMaxWidth + aspectRatio` —— 纯测量，不做子组合。
    val compact = LocalConfiguration.current.screenWidthDp < 480
    // 文字区左右与底部的内边距，取视频卡文字区的同一个值（5dp），两套卡的标题左边缘才对得齐。
    // 顺带说明：两张卡**并不同高**（文件夹卡多出图形区那一截），所以它们只以「分组」形式出现，
    // 本地 / SMB / 保险箱都是先「文件夹」段再「视频」段，不会同排；
    // 回收站曾经混排，现在只有视频。
    val gap = 5.dp
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectionCardOutline(pressed = pressed, selected = selected, selecting = selecting)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = flashClick,
                onClickLabel = if (selecting) "选中/取消选择" else "打开",
                onLongClick = onLongClick,
                onLongClickLabel = if (onLongClick != null) "更多操作" else null,
                role = Role.Button,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 图形区 1.38:1 → **1.58:1**（2026-12-11 用户反馈「列表里文件夹卡太高、显得空」）。
        //
        // 1.38 是按「图标要够大、一眼认出是文件夹」定的，但实测在 4 列网格里
        // 单卡高约 105dp，一屏行数偏少、上下留白显松散。放宽到 1.58 后：
        //   · 卡片高度降约 12%，一屏多显示近一行；
        //   · 图标仍然按高度撑满，只是横向略收，56:45 的文件夹比例不变；
        //   · 标题与数量的排版、内边距全部不动，视觉重心不会变。
        // 视频卡片不受影响（它有自己的 16:9 图位）。
        Box(Modifier.fillMaxWidth().aspectRatio(1.58f)) {
            FolderArtwork(
                Modifier
                    .align(Alignment.Center)
                    .fillMaxHeight()
                    .padding(top = 8.dp, bottom = 2.dp),
            )
            // 预检中：图标压半透明底 + 转圈。盖在图标上、不占额外布局，尺寸不跳动。
            if (pending) {
                Box(
                    Modifier
                        .matchParentSize()
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(26.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(6.dp))
        }
        Column(
            Modifier
                .fillMaxWidth()
                // 上边距 3dp 而不是 gap(=5)：图标已经下坐 3dp，这段再留 5dp 就是双重留白。
                // 下边距保持 5dp，与「数量 ↔ 卡底」的 6.5dp 对齐。
                .padding(horizontal = gap)
                .padding(top = 3.dp, bottom = gap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 标题固定单行并占固定高度，保证长短名称的卡片高度完全一致。
            //
            // 行高跟着行盒一起收：原来 18dp 盒配 20sp 行高，墨迹上下各留 3dp、
            // 两行字之间空 4.5dp，卡片下半截看着松散（用户：「文字之间的行距缩小一点」）。
            // 现在标题 17dp 盒 + 17sp 行高、数量行 14sp，两行墨迹之间空 3dp。
            Text(
                name,
                style = (if (compact) {
                    MaterialTheme.typography.labelMedium
                } else {
                    MaterialTheme.typography.titleSmall
                }).copy(lineHeight = 17.sp),
                color = if (lastPlayed) {
                    MaterialTheme.colorScheme.primary
                } else {
                    androidx.compose.ui.graphics.Color.Unspecified
                },
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().height(17.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                    // 数量/位置都是短文本，恒单行：卡片高度靠它固定，多行会把同排卡片撑不齐
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 文件夹列表行 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun MediaFolderRow(
    name: String,
    subtitle: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean = false,
    selecting: Boolean = false,
    showSubtitle: Boolean = false,
    /** 这个目录里装着最近播放过的那一条：标题跟着上色 */
    lastPlayed: Boolean = false,
    /** 正在对这个目录做首次预检：图位压半透明底 + 转圈（与宫格卡片同一套反馈） */
    pending: Boolean = false,

) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectPressedWithTap()
    val flashClick = rememberFlashClick(onClick)
    // 图位按**这张卡片自身的列宽**分档，与网络首页共享位置列表行（ServerCard）同一套算法。
    // 2026-12-17 用户定调：标题自动换行，标题 + 数量合计最多三行，三行时不拥挤：
    //   窄卡片（手机单列）88×64 → 整行 64+10×2 = 84dp；
    //   宽卡片（平板多列）132×84 → 整行 84+10×2 = 104dp。
    // 三行文字约 58dp（titleSmall×2 + labelSmall + 3dp 间距），图位留有余量。
    // 只改文件夹行本身，不动全局 ListRowThumbWidth/Height（视频行 12-14 的大图位决定保留）。
    // 本组件本地首页与 SMB 文件夹页共用，两处一起对齐。
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 430.dp
        val slotWidth = if (compact) 88.dp else 132.dp
        val slotHeight = if (compact) 64.dp else 84.dp
        Row(
            Modifier
                .fillMaxWidth()
                .selectionCardOutline(pressed = pressed, selected = selected, selecting = selecting)
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = flashClick,
                    onClickLabel = if (selecting) "选中/取消选择" else "打开",
                    onLongClick = onLongClick,
                    onLongClickLabel = if (onLongClick != null) "更多操作" else null,
                    role = Role.Button,
                )
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(width = slotWidth, height = slotHeight),
                contentAlignment = Alignment.Center,
            ) {
                // 图标高度贴满图位、宽度按 56:45 比例推出，
                // 与网络首页「图标尺寸 = 图位高度」同一体量，不会在小图位里溢出。
                FolderArtwork(Modifier.fillMaxHeight())
                // 预检中：盖在图标上的半透明底 + 转圈，尺寸不跳动
                if (pending) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                SelectionBadge(selected, Modifier.align(Alignment.TopEnd).padding(4.dp))
            }
            // 2026-12-17 用户定调：标题自动换行，标题 + 数量合计最多三行，超过才截断。
            // 数量固定占一行，标题因此最多两行；没有数量时标题可用满三行。
            // wrapText + WrapLineBreak 让每行铺满、闭合标点不掉到行首。
            val hasSubtitle = showSubtitle && subtitle.isNotBlank()
            Column(
                Modifier.weight(1f).padding(start = 8.dp, end = 8.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = wrapText(name),
                    style = MaterialTheme.typography.titleSmall.copy(lineBreak = WrapLineBreak),
                    color = if (lastPlayed) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        androidx.compose.ui.graphics.Color.Unspecified
                    },
                    maxLines = if (hasSubtitle) 2 else 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (hasSubtitle) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 内联搜索框 */
@Composable
fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
    placeholder: String = "搜索视频名称",
) {
    // 搜索框一出现就自动聚焦并弹出软键盘，省去用户再点一次输入框。
    // 必须 remember：直接 new 出来的实例每次重组都会换新，LaunchedEffect 持有的
    // 还是旧实例，requestFocus 就永远落空了。
    val focusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    // **关闭时必须同时清焦点 + 收键盘**（2026-12-11 真机修复）。
    //
    // 原来 onClose 只做状态切换，输入框的焦点还在：键盘收起又弹回、
    // 并持续吞掉列表区的点击 —— 真机上表现为「搜索打开后，点任何卡片都没反应」。
    // 焦点不清，输入法就会一直把后续触摸当作"切回输入框"处理。
    val closeAll = {
        keyboard?.hide()
        focusManager.clearFocus(force = true)
        onClose()
    }
    GlassTextField(
        value = query,
        onValueChange = onQueryChange,
        // 搜索框自带语义，不再画一行「搜索」标签；用胶囊形与表单里的方框区分开
        placeholder = placeholder,
        leadingIcon = {
            Icon(
                Icons.Rounded.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingIcon = {
            // **有内容时先「清空」，空了才「关闭」**（2026-12-13 用户报
            // 「清空搜索关键字时会直接退出搜索」）。
            //
            // 原来这里只有一个 X，语义是「关闭搜索」：用户点了它以为在清空关键字，
            // 结果整个搜索态都退了 —— 还得再点一次放大镜重进，刚搜到一半的位置也没了。
            // 现在按常见做法区分两段：
            //   · 输入框有字 → 点一下只清文本，搜索态保留、焦点保留（可以立刻重打）
            //   · 输入框为空 → 点一下才退出搜索
            // 两个动作都用 Close 图标，但语义与提示不同，用户按「有没有字」直觉就能猜对。
            val hasText = query.isNotEmpty()
            GlassIconButton(
                onClick = {
                    if (hasText) {
                        onQueryChange("")
                        // 清空后把焦点留在输入框末尾：用户多半是要重新输一个词，
                        // 若此时把键盘收掉反而多一步。
                        runCatching { focusRequester.requestFocus() }
                    } else {
                        closeAll()
                    }
                },
            ) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = if (hasText) "清空搜索关键字" else "关闭搜索",
                )
            }
        },
        shape = RoundedCornerShape(28.dp),
        // **光标落在关键字末尾**（2026-12-13 用户报「从搜索内容退出后，
        // 光标会出现在关键字的最左侧」）。
        //
        // 不传这个参数时 GlassTextField 用 `TextFieldValue(value)`，
        // 而它的 selection 默认是 `TextRange.Zero` —— 也就是**最左侧**。
        // 搜索框又是「一出现就自动聚焦」的，于是用户看到的永远是一个
        // 停在开头的闪烁光标：上次搜过的词还在，光标却在第一个字前面，
        // 想接着改就得先手动挪到末尾。
        initialCursorAtEnd = true,
        keyboardOptions = KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
        // 按键盘「搜索」键也要收键盘：搜完通常立刻要滚动/点结果，
        // 键盘挡着半屏会让人以为列表点不动。
        keyboardActions = KeyboardActions(
            onSearch = {
                keyboard?.hide()
                focusManager.clearFocus(force = true)
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .focusRequester(focusRequester),
    )
}

/** 空状态 */
@Composable
fun EmptyState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    // 默认只留图标 + 标题：各页空白态不再塞操作说明；message 仅用于错误正文等诊断信息。
    message: String = "",
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // 空状态图标块也走玻璃片体：之前是一块几乎不透明的 panelStrong 矩形，
        // 在满屏玻璃卡片里像贴了个实心色块；圆角同时从 28 收回面板档（26）
        Box(
            Modifier.appGlassSurface(
                shape = RoundedCornerShape(PageMetrics.PanelRadius),
                strong = true,
            ),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(22.dp).size(34.dp),
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (message.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(20.dp))
            // 全站按钮 2026-11-25 已统一为玻璃；这里原来是 M3 的 FilledTonalButton
            // （实色胶囊、自带 M3 水波纹），是空态里唯一没跟上的一处。
            GlassButton(text = actionLabel, onClick = onAction)
        }
    }
}
