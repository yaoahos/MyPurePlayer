package com.yaoahos.mypureplayer.ui.theme

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.os.Build
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/**
 * 动态取色开关、壁纸色读取、壁纸色监听共用的最低系统版本：Android 12（S / 31）。
 *
 * getWallpaperColors(FLAG_SYSTEM) 与 addOnColorsChangedListener 均为 API 27+，
 * Color.toArgb() 为 26+；门槛统一放在这里，避免开关 31+ 可用、取色却按更高版本
 * 分段的双重口径。
 */
internal const val MIN_WALLPAPER_SDK = 31

internal fun wallpaperColorSupported(): Boolean = Build.VERSION.SDK_INT >= MIN_WALLPAPER_SDK

/** 只响应桌面壁纸变化；单独换锁屏壁纸不该改主色。 */
internal fun isSystemWallpaperChange(which: Int): Boolean =
    which and WallpaperManager.FLAG_SYSTEM != 0

/**
 * 壁纸色变化的应用内广播。
 *
 * 之前只在 Composable 里注册监听 + 回前台递增 epoch：换壁纸发生在系统设置里时，
 * 应用退到后台，MIUI/HyperOS 不保证把回调投给后台应用，回到前台重算也仍读的是
 * SystemUI 卡在旧值的 accent overlay。这里由 Application 常驻监听，回调一到就把
 * 新种子推给主题层；Theme 订阅同一个 StateFlow，前后台都能立刻重算。
 *
 * 这不是常驻服务：监听跟随进程生命周期，进程回收即消失，无轮询、无唤醒。
 */
internal object WallpaperColorBus {
    private val _seed = MutableStateFlow<Color?>(null)
    val seed: StateFlow<Color?> = _seed

    /**
     * 最后一次系统回调的时间。部分 ROM 先推回调、getWallpaperColors 缓存还没刷新，
     * 紧接着回前台重读会拿到旧色并覆盖回调色（表现是"换了壁纸颜色又变回去"）。
     */
    private var lastCallbackAt = 0L

    /**
     * 优先用回调带来的 WallpaperColors 本身选种子：它与 [wallpaperSeedColor] 走同一套
     * 三候选评分，既避免"冷启动一个颜色、换壁纸回来另一个颜色"，也避免在回调线程
     * （主线程 Handler）再补一次 getWallpaperColors 的 IPC。
     */
    @Suppress("NewApi")
    fun publish(context: Context, colors: WallpaperColors?) {
        val next = colors?.let(::seedFrom) ?: wallpaperSeedColor(context)
        lastCallbackAt = System.currentTimeMillis()
        set(next)
    }

    /** 首帧 / 重新打开动态取色时，把已读到的种子推入总线，避免再读一次 IPC。 */
    fun publishSeed(next: Color?) = set(next)

    /** 回前台兜底重读；回调刚到 2 秒内跳过，不让未刷新的缓存覆盖回调色。 */
    fun refresh(context: Context) {
        if (System.currentTimeMillis() - lastCallbackAt < 2_000L) return
        set(wallpaperSeedColor(context))
    }

    private fun set(next: Color?) {
        val current = _seed.value
        if (next == null && current == null) return
        if (next != null && current != null && next.toArgb() == current.toArgb()) return
        _seed.value = next
    }
}

/**
 * 取系统对当前壁纸的取色结果，作为动态配色的种子。
 *
 * 不用 dynamicLightColorScheme()：它读 SystemUI 的 accent overlay，HyperOS 3 上
 * 系统已把壁纸算成蓝色、overlay 却停在旧绿色，于是 App 主色与壁纸完全无关。
 * getWallpaperColors() 拿的是系统对壁纸的真实提取结果，不经过 overlay。
 */
internal fun wallpaperSeedColor(context: Context): Color? {
    if (!wallpaperColorSupported()) return null
    return try {
        WallpaperManager.getInstance(context)
            .getWallpaperColors(WallpaperManager.FLAG_SYSTEM)?.let(::seedFrom)
    } catch (t: Throwable) {
        // ROM 可能在动态壁纸未计算完时抛异常，读不到就回落固定配色。
        null
    }
}

/** 三候选统一挑选：系统回调与主动读取共用同一口径，避免两条路径选出不同颜色。 */
@Suppress("NewApi")
private fun seedFrom(colors: WallpaperColors): Color? {
    // 只取 primaryColor 会踩坑：部分 ROM 三个候选里只有 secondary / tertiary 是
    // 真实色，primary 给 #000000；黑色进 HSV 后饱和度恒为 0，整屏会发灰。
    val candidates = listOf(
        "primary" to colors.primaryColor,
        "secondary" to colors.secondaryColor,
        "tertiary" to colors.tertiaryColor,
    ).mapNotNull { (tag, color) ->
        runCatching { color?.toArgb() }.getOrNull()?.let { tag to it }
    }
    val usable = candidates.filter { (_, argb) -> isUsableSeed(argb) }
    val best = usable.maxByOrNull { (_, argb) -> seedScore(argb) } ?: return null
    return Color(best.second)
}

/** 纯黑、透明、近灰都不适合当种子：喂进 HSV 后没有可用色相，界面会整片发灰。 */
internal fun isUsableSeed(argb: Int): Boolean {
    val alpha = argb ushr 24 and 0xFF
    if (alpha < 0x10) return false
    val r = argb shr 16 and 0xFF
    val g = argb shr 8 and 0xFF
    val b = argb and 0xFF
    if (maxOf(r, g, b) < 24) return false
    val (_, saturation, _) = hslOf(argb)
    return saturation >= MIN_SEED_SATURATION
}

/** 低于这个饱和度视为「近灰」，不能作为动态配色的种子。 */
private const val MIN_SEED_SATURATION = 0.12f

/**
 * 候选排序：饱和度是门槛，明度偏好中间带 0.35~0.65。
 *
 * 只看「够不够艳、够不够亮」会挑到浅粉 / 浅天蓝这类高光色，界面发飘；
 * 中间带满分、两侧线性衰减，才能在壁纸同时有正色与高光时选中正色。
 */
internal fun seedScore(argb: Int): Float {
    val (_, saturation, lightness) = hslOf(argb)
    val lightnessScore = when {
        lightness < 0.35f -> (lightness / 0.35f).coerceIn(0f, 1f)
        lightness > 0.65f -> ((1f - lightness) / 0.35f).coerceIn(0f, 1f)
        else -> 1f
    }
    return saturation * 0.75f + lightnessScore * 0.25f
}

/** 纯 Kotlin HSL：不依赖 android.graphics.Color 的 8bit 量化。 */
private fun hslOf(argb: Int): Triple<Float, Float, Float> {
    val r = (argb shr 16 and 0xFF) / 255f
    val g = (argb shr 8 and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val lightness = (max + min) / 2f
    if (delta == 0f) return Triple(0f, 0f, lightness)
    val saturation = delta / (1f - abs(2f * lightness - 1f))
    val raw = when (max) {
        r -> ((g - b) / delta) % 6f
        g -> (b - r) / delta + 2f
        else -> (r - g) / delta + 4f
    }
    var hue = raw * 60f
    if (hue < 0f) hue += 360f
    return Triple(hue, saturation, lightness)
}
