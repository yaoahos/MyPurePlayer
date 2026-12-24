package com.yaoahos.mypureplayer.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.playback.Playback
import java.lang.ref.WeakReference

/**
 * 当前在前台的 Activity。
 *
 * 播放跳转散落在本地 / 历史 / 网络 / 播放列表 / 保险箱等 9 个入口，逐个往下传 Context
 * 既啰嗦又容易漏。这里由 [com.yaoahos.mypureplayer.App] 统一登记前后的 Activity，
 * 跳转前直接取用。
 */
object PlayerEntryActivity {
    private var ref: WeakReference<Activity>? = null

    fun onResumed(activity: Activity) {
        ref = WeakReference(activity)
    }

    fun onPaused(activity: Activity) {
        if (ref?.get() === activity) ref = null
    }

    fun current(): Activity? = ref?.get()
}

/**
 * 进播放页之前先把屏幕方向定下来。
 *
 * 原先只靠播放页里的 `LaunchedEffect` 请求方向：跳转先发生、转场动画按竖屏布局跑完，
 * 之后才轮到方向请求生效 —— 用户看到的是「点开视频先竖着出现一屏，再转成横屏」。
 * 这里在**点击跳转的那一刻**就按视频宽高请求方向，让系统旋转与 300ms 的页面转场并行。
 *
 * 尺寸从三处取，逐级回退：
 * 1. 列表项自带的宽高（本地视频由 MediaStore 扫描时就有）；
 * 2. [Thumbnails.cachedSize]：网络视频第一次播完后会把真实分辨率落盘，之后再进同一个
 *    文件不用等解码。**这一条是「第二次进同一集不闪竖屏」的关键**；
 * 3. 都取不到就放弃预判，交给播放页拿到解码尺寸后再转 —— 只会发生在从未播过的网络视频上。
 */
fun preparePlayerOrientation(item: VideoItem?) {
    val activity = PlayerEntryActivity.current() ?: return
    // 小窗由系统决定尺寸，改 Activity 方向会让退出小窗停在错误朝向
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity.isInPictureInPictureMode) return
    // Android 16 / targetSdk 36 在 sw≥600dp 上强制接管方向，请求一律被忽略；
    // 平板上提前请求只会白做，这里直接跳过（播放页里同样是无效请求）。
    val cfg = activity.resources.configuration
    if (cfg.smallestScreenWidthDp >= 600) return
    val item0 = item ?: return
    // **尺寸判定不再在主线程读文件**（2026-12-14 StrictMode 定位）。
    //
    // 原实现直接调 `Thumbnails.probeLocalSize`，而它对本地条目会
    // `MediaMetadataRetriever.setDataSource(path)` —— 在点击跳转那一帧的主线程上
    // 打开容器解元数据。真机 StrictMode 日志里成片出现
    // `probeLocalSize(Thumbnails.kt:2250) → cacheDir(8204)`，
    // 这是「点开视频手一顿」的直接来源之一。
    //
    // 现在的分工：
    //  · 缓存里有（`cachedSize`，只读内存/小文件，微秒级）→ 立刻用，方向照旧一次到位；
    //  · 缓存里没有 → 先用条目自带宽高（MediaStore 扫描时就有，绝大多数本地视频有）
    //    预判方向，同时把真读文件头丢到后台记住，**下次**就准。
    //    MediaStore 的宽高在部分 ROM 上是编码尺寸（未应用旋转），可能预判错一次；
    //    但「偶尔错一次、首帧纠正」远好于「每次点开都卡一下」。
    val size = Thumbnails.cachedSize(activity, item0)
    if (size == null) Thumbnails.probeLocalSizeAsync(activity, item0)
    val width = size?.first ?: item0.width
    val height = size?.second ?: item0.height
    if (width <= 0 || height <= 0 || width == height) return
    // 横屏时允许 180° 翻转：躺床上、插着充电线时画面能跟着转正。
    // 竖屏视频不跟翻转——竖屏内容 180° 翻转的收益远小于误触代价。
    //
    // 用 USER_LANDSCAPE 而不是 SENSOR_LANDSCAPE：后者**无视系统的方向锁**、纯按重力感应
    // 选 90 还是 270。用户开着「方向锁定」时（很多人一直开着），手机稍微倾斜就可能先被
    // 判成反向横屏、再随着姿态稳定翻回正向 —— 这就是「方向不对、还转了两次」。
    // USER_LANDSCAPE 在方向锁定下直接用锁定值，不锁定时才跟感应，两种设置都符合直觉。
    val allowFlip = runCatching { Graph.settings.currentOrNull()?.landscapeFlip }.getOrNull() ?: true
    // 关掉「跟随视频方向自动转屏」后这里**必须什么都不写**：跳转前先按视频宽高比
    // 改写方向会让系统立刻转一次，等播放页里那个开关又把方向交还系统再转回来 ——
    // 用户看到的就是「关了开关，还是跟着视频方向旋转一下再回去」。
    val followVideo = runCatching { Graph.settings.currentOrNull()?.followVideoOrientation }.getOrNull() ?: true
    if (!followVideo) return
    val requested = if (width > height) {
        if (allowFlip) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    } else {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
    if (activity.requestedOrientation != requested) {
        activity.requestedOrientation = requested
    }
}

/**
 * 跳转播放页的统一入口：先把方向按当前要播的视频定好，再导航。
 *
 * 传 [item] 让方向判定用上「即将播放的这一条」，而不是「上一次播的那一条」：
 * 后者在从列表点进另一个视频时是错的，会让第一次转场按上一条的方向跑。
 */
fun NavHostController.openPlayer(item: VideoItem? = Playback.state.value.item) {
    preparePlayerOrientation(item)
    // 目标没有可播内容时补一次起播。
    //
    // 「正在播放」详情页顶部的卡片、媒体通知、冷启动后恢复的入口都只做导航，
    // 而播放器可能已经被 [Playback.stopAfterExit] 停到 IDLE（退出播放页时为了让
    // 系统播放栏收起）。直接进去就是黑屏 + 播放键按了没反应 —— 用户原话
    // 「正在播放点击播放页播放不了视频」。
    if (item != null && Playback.needsRestartFor(item)) {
        Playback.playFromEntry(item)
    }
    navigate(Routes.PLAYER)
}
