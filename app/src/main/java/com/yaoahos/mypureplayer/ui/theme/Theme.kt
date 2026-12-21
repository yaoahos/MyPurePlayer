package com.yaoahos.mypureplayer.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.yaoahos.mypureplayer.ui.components.isDarkScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.pow

/**
 * 固定主题色。
 *
 * 为什么不再默认跟随壁纸（动态取色）：
 * 动态取色给的 primary 是从壁纸里"量化"出来的，饱和度常常只有 0.3~0.5、明度也不定
 * （本机实测 #4C5E8B / #51638D，暗板岩蓝）。这套界面里玻璃面的颜色是由 primary 的
 * **色相**推出来的，于是同一个 App 换个壁纸，玻璃的浓淡、栏位与页面的层次就全变了：
 * 遇到低饱和壁纸，玻璃直接塌成灰片 —— 这就是反复出现"没有玻璃质感""底栏不搭"的根。
 *
 * 改成固定几套人工调过的配色后，每一套的色相、饱和度、明度都是确定的，
 * 玻璃层次可以按套校准，不会随壁纸漂移。动态取色仍然保留为开关（默认关闭）。
 */
enum class ThemePalette(
    val key: String,
    /** 设置页里显示的名字 */
    val label: String,
    /** 种子色：只用来定色相与基本气质，具体槽位由 [schemeFrom] 推导 */
    val seed: Color,
) {
    BLUE("blue", "靛蓝", Color(0xFF2F6BFF)),
    TEAL("teal", "青碧", Color(0xFF0E9E9E)),
    // 原来的 #7C5BD9 色相 256°，与靛蓝只差 33°；深色 primary 的色差 ΔE 只有 14.5，
    // 两个色点在同一排里几乎分不清。改到 274° 后与靛蓝、绯樱都拉开到 ΔE≈23（深色）
    VIOLET("violet", "紫罗兰", Color(0xFF9745D4)),
    GREEN("green", "松绿", Color(0xFF2E9E5B)),
    // 青柠补在琥珀与松绿之间的空档；schemeFrom 会把黄绿系偏亮的明度压回统一亮度，
    // 不会在玻璃面板上糊成一片。
    LIME("lime", "青柠", Color(0xFF9ACD32)),
    AMBER("amber", "琥珀", Color(0xFFDE7A22)),
    ROSE("rose", "绯樱", Color(0xFFD24A79)),
    ;

    companion object {
        fun fromKey(key: String?): ThemePalette =
            entries.firstOrNull { it.key == key } ?: BLUE
    }
}

/** 按色相/饱和度/明度取一个颜色 */
private fun hsv(hue: Float, saturation: Float, value: Float): Color =
    Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, saturation, value)))

/** 色相环上偏移（用于 tertiary：不换主色，但给一个互补的辅色） */
private fun shiftHue(hue: Float, delta: Float): Float {
    val h = hue + delta
    return if (h >= 360f) h - 360f else if (h < 0f) h + 360f else h
}

/** 相对亮度（WCAG 公式），用来判断一个颜色压在白底/深底上能不能看清 */
private fun Color.relativeLuminance(): Float {
    fun channel(c: Float): Float =
        if (c <= 0.03928f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    return 0.2126f * channel(red) + 0.7152f * channel(green) + 0.0722f * channel(blue)
}

/**
 * 求一个明度，使该色相的相对亮度正好落在 [target]。
 *
 * 为什么不能给所有色相都写 v = 0.94：HSV 的「明度」与「看起来有多亮」不是一回事。
 * 青、绿、黄三个色相天生亮度就接近满值 —— hsv(180, .90, .94) 出来是 #18F0F0，
 * 相对亮度 0.69，压在白底上对比度只有 1.43:1，几乎看不见；同一档位下靛蓝是
 * #2B66F0，亮度 0.16、对比度 4.9:1，清清楚楚。
 *
 * 用户反馈「青碧和松绿主题看不清晰」就是这一条：一套 UI 里所有以 primary 着色的
 * 文字、图标、描边，在青/绿/琥珀/绯樱四套主题下全部掉到 3.3:1 以下。
 *
 * 改成先定目标亮度再反解 v：六套主题的 primary 落在同一个亮度上（浅色 0.185，
 * 白底 4.5:1；深色 0.40，深底 8.7:1），色相各不相同但"看得清"这件事完全一致。
 */
private fun hsvForLuminance(hue: Float, saturation: Float, target: Float): Color {
    var low = 0f
    var high = 1f
    repeat(18) {
        val mid = (low + high) / 2f
        if (hsv(hue, saturation, mid).relativeLuminance() < target) low = mid else high = mid
    }
    return hsv(hue, saturation, (low + high) / 2f)
}

/**
 * 由种子色生成一整套 M3 配色。
 *
 * 不引用 material-color-utilities（多一个依赖、且它生成的容器色偏"设计师口味"，
 * 在自绘玻璃上没有更好）。这里用 HSV 直接排色阶：同一支色相，靠明度分档、
 * 靠饱和度控制浓淡，出来的是一套**严格同族**的颜色 —— 玻璃面掺色时不会串色。
 *
 * 每个槽位的取值目标：
 *   - primary 在浅色下要够深（压在白底上有对比），在深色下要够亮；
 *   - background 带极淡的同色相（不是纯白/纯黑），页面才不会死板；
 *   - 各级 surfaceContainer 之间只差一小档明度，卡片叠上去才有层次。
 */
private fun schemeFrom(
    palette: ThemePalette,
    dark: Boolean,
    /** 动态取色生效时传入壁纸种子；固定配色传 null。明度档位不随种子变化，玻璃层次稳定。 */
    seedOverride: Color? = null,
): ColorScheme {
    val hsvSeed = FloatArray(3)
    android.graphics.Color.colorToHSV((seedOverride ?: palette.seed).toArgb(), hsvSeed)
    val h = hsvSeed[0]
    // 种子的色相固定，饱和度取一个"够鲜艳但不刺眼"的区间
    val sSeed = hsvSeed[1].coerceIn(0.55f, 0.90f)
    val hAlt = shiftHue(h, 152f)

    val error = if (dark) Color(0xFFFFB4AB) else Color(0xFFBA1A1A)
    val onError = if (dark) Color(0xFF690005) else Color(0xFFFFFFFF)
    val errorContainer = if (dark) Color(0xFF93000A) else Color(0xFFFFDAD6)
    val onErrorContainer = if (dark) Color(0xFFFFDAD6) else Color(0xFF410002)
    val scrim = Color(0xFF000000)

    return if (!dark) {
        // 浅色下 primary 用来写字、画图标、描边，必须压在近白页面上看得清。
        // 目标亮度 0.185 对应白底 4.5:1（WCAG AA 正文标准）。
        val primary = hsvForLuminance(h, sSeed, 0.185f)
        val onPrimary = Color.White
        val primaryContainer = hsv(h, (sSeed * 0.34f).coerceAtLeast(0.18f), 0.95f)
        val onPrimaryContainer = hsv(h, (sSeed * 0.92f).coerceAtMost(0.85f), 0.20f)
        // secondary 是"弱化一档的主色"，同样按亮度归一，否则青主题下它比 primary 还亮
        val secondary = hsvForLuminance(h, 0.30f, 0.26f)
        val secondaryContainer = hsv(h, 0.20f, 0.90f)
        val onSecondaryContainer = hsv(h, 0.42f, 0.18f)
        val tertiary = hsvForLuminance(hAlt, 0.62f, 0.24f)
        val tertiaryContainer = hsv(hAlt, 0.42f, 0.92f)
        val onTertiaryContainer = hsv(hAlt, 0.70f, 0.22f)
        val background = hsv(h, 0.045f, 0.998f)
        val onSurface = hsv(h, 0.20f, 0.11f)
        val surfaceVariant = hsv(h, 0.13f, 0.90f)
        val onSurfaceVariant = hsv(h, 0.18f, 0.33f)
        val outline = hsv(h, 0.12f, 0.52f)
        val outlineVariant = hsv(h, 0.11f, 0.80f)

        lightColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            inversePrimary = hsv(h, (sSeed * 0.55f), 0.80f),
            secondary = secondary,
            onSecondary = Color.White,
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = onSecondaryContainer,
            tertiary = tertiary,
            onTertiary = Color.White,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = onTertiaryContainer,
            background = background,
            onBackground = onSurface,
            surface = background,
            onSurface = onSurface,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = onSurfaceVariant,
            surfaceTint = primary,
            inverseSurface = hsv(h, 0.18f, 0.20f),
            inverseOnSurface = hsv(h, 0.08f, 0.95f),
            error = error,
            onError = onError,
            errorContainer = errorContainer,
            onErrorContainer = onErrorContainer,
            outline = outline,
            outlineVariant = outlineVariant,
            scrim = scrim,
            surfaceBright = hsv(h, 0.030f, 1.0f),
            surfaceDim = hsv(h, 0.08f, 0.88f),
            surfaceContainerLowest = Color.White,
            surfaceContainerLow = hsv(h, 0.055f, 0.982f),
            surfaceContainer = hsv(h, 0.065f, 0.966f),
            surfaceContainerHigh = hsv(h, 0.075f, 0.946f),
            surfaceContainerHighest = hsv(h, 0.085f, 0.925f),
        )
    } else {
        // 深色下 primary 要够亮：目标亮度 0.40，压在近黑页面上 8.7:1。
        // 饱和度取 sSeed 的 0.72（不再压到 0.52）：深底会"吃掉"一部分饱和度，
        // 压得太低青碧会变成灰青、松绿会变成灰绿。
        val primary = hsvForLuminance(h, (sSeed * 0.72f), 0.40f)
        val onPrimary = hsv(h, 0.92f, 0.18f)
        val primaryContainer = hsv(h, (sSeed * 0.85f), 0.38f)
        val onPrimaryContainer = hsv(h, 0.26f, 0.95f)
        val secondary = hsvForLuminance(h, 0.26f, 0.34f)
        val secondaryContainer = hsv(h, 0.22f, 0.29f)
        val onSecondaryContainer = hsv(h, 0.14f, 0.92f)
        val tertiary = hsvForLuminance(hAlt, 0.55f, 0.34f)
        val tertiaryContainer = hsv(hAlt, 0.55f, 0.34f)
        val onTertiaryContainer = hsv(hAlt, 0.35f, 0.93f)
        // 背景保留明确的主题色相，但亮度固定在 0.006 附近：
        // 青/绿主题的 v=0.075 出来比蓝主题亮一档，同一套玻璃在它们上面会显得发灰
        val background = hsvForLuminance(h, 0.42f, 0.006f)
        val onSurface = hsv(h, 0.12f, 0.90f)
        val surfaceVariant = hsv(h, 0.18f, 0.28f)
        val onSurfaceVariant = hsv(h, 0.13f, 0.78f)
        val outline = hsv(h, 0.14f, 0.58f)
        val outlineVariant = hsv(h, 0.18f, 0.30f)

        darkColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            inversePrimary = hsv(h, (sSeed * 0.85f), 0.92f),
            secondary = secondary,
            onSecondary = hsv(h, 0.30f, 0.16f),
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = onSecondaryContainer,
            tertiary = tertiary,
            onTertiary = hsv(hAlt, 0.80f, 0.18f),
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = onTertiaryContainer,
            background = background,
            onBackground = onSurface,
            surface = background,
            onSurface = onSurface,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = onSurfaceVariant,
            surfaceTint = primary,
            inverseSurface = hsv(h, 0.08f, 0.90f),
            inverseOnSurface = hsv(h, 0.18f, 0.20f),
            error = error,
            onError = onError,
            errorContainer = errorContainer,
            onErrorContainer = onErrorContainer,
            outline = outline,
            outlineVariant = outlineVariant,
            scrim = scrim,
            surfaceBright = hsvForLuminance(h, 0.26f, 0.030f),
            surfaceDim = background,
            // 深色容器同样按亮度分档（不用 v 值）：v 值下青/绿的容器会明显比蓝更亮，
            // 卡片叠在页面上要么糊成一片、要么突兀
            surfaceContainerLowest = hsvForLuminance(h, 0.44f, 0.003f),
            surfaceContainerLow = hsvForLuminance(h, 0.40f, 0.008f),
            surfaceContainer = hsvForLuminance(h, 0.38f, 0.011f),
            surfaceContainerHigh = hsvForLuminance(h, 0.36f, 0.016f),
            surfaceContainerHighest = hsvForLuminance(h, 0.34f, 0.022f),
        )
    }
}

/**
 * 动态取色的实际运行结果。
 *
 * 「开启动态取色」不等于「界面真的按壁纸变了」：系统版本不够、ROM 没实现 Material You、
 * 或者壁纸本身是纯黑/纯白/灰阶，取出来的 primary 会是一个接近中性色的灰
 * （实测这类壁纸给的是 #4C5E8B 甚至 #6B6B6B），饱和度只剩 0.1 上下 ——
 * 而整套玻璃的颜色是由 primary 的色相推出来的，色相一旦塌成灰，页面、卡片、底栏
 * 全部一起变灰，用户看到的就是「动态取色失效了」。
 *
 * 所以这里做两件事：**先判定能不能用，不能用就明确回落固定配色**（而不是让界面变灰），
 * 再把原因暴露给设置页 —— 用户需要知道为什么开了没反应。
 */
enum class DynamicColorStatus {
    /** 开关是关的 */
    OFF,

    /** 开关刚打开、壁纸色还在 IO 线程读取：先不报错，也不标"未生效" */
    PENDING,

    /** 正常生效，界面跟随壁纸 */
    ACTIVE,

    /** 系统版本低于 Android 12，没有取色能力 */
    UNSUPPORTED,

    /** 壁纸色彩太少，取出来的主色接近灰色，已回落固定配色 */
    LOW_CHROMA,
}

object ThemeRuntime {
    var dynamicStatus: DynamicColorStatus by mutableStateOf(DynamicColorStatus.OFF)
        internal set

    /** 动态取色不可用时实际沿用的配色，设置页用它拼提示文案 */
    var fallbackPalette: ThemePalette by mutableStateOf(ThemePalette.BLUE)
        internal set

    /** 未调节的实际主色：设置页的主题色预览据此计算，与动态取色/固定配色同源 */
    var rawPrimary: Color by mutableStateOf(Color.Unspecified)
        internal set
}

/**
 * 按倍率调节主题色：HSV 空间只缩放饱和度与明度，色相不动。
 *
 * 与 MyFileBox 用同一套浮点 RGB↔HSV 换算，而不是 android.graphics.Color 的
 * 8bit 量化接口：后者先把 Color 压成 ARGB int 再反解，来回各丢一次精度，
 * 同样的倍率两边调出来会差几级色阶（用户 2026-12-21 反馈"颜色不太一样"）。
 * 这个纯函数不依赖 Android 平台，倍率 1f 时原样返回。
 *
 * 只用于 primary 相关槽位，页面底色仍由未调节的原色推导，不会跟着滑块漂移。
 */
internal fun adjustAccentColor(color: Color, saturation: Float, brightness: Float): Color {
    if (saturation == 1f && brightness == 1f) return color.copy(alpha = 1f)
    val hsv = color.toHsvFloat()
    val s = (hsv[1] * saturation).coerceIn(0f, 1f)
    val v = (hsv[2] * brightness).coerceIn(0f, 1f)
    return hsvFloatToColor(hsv[0], s, v)
}

/** RGB→HSV，全程浮点；与 MyFileBox ui.theme.SemanticColors 的实现一致。 */
private fun Color.toHsvFloat(): FloatArray {
    val r = red
    val g = green
    val b = blue
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    if (delta <= 0f) return floatArrayOf(0f, 0f, max)
    val hue = when (max) {
        r -> ((g - b) / delta) % 6f
        g -> (b - r) / delta + 2f
        else -> (r - g) / delta + 4f
    }.let { if (it < 0f) it + 6f else it } * 60f
    return floatArrayOf(hue, delta / max, max)
}

/** HSV→RGB，全程浮点；与 MyFileBox ui.theme.SemanticColors 的实现一致。 */
private fun hsvFloatToColor(hue: Float, saturation: Float, value: Float): Color {
    val c = value * saturation
    val x = c * (1f - kotlin.math.abs((hue / 60f) % 2f - 1f))
    val m = value - c
    val sector = ((hue % 360f) + 360f) % 360f / 60f
    val (r, g, b) = when {
        sector < 1f -> Triple(c, x, 0f)
        sector < 2f -> Triple(x, c, 0f)
        sector < 3f -> Triple(0f, c, x)
        sector < 4f -> Triple(0f, x, c)
        sector < 5f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(r + m, g + m, b + m, alpha = 1f)
}

/** 壁纸种子读取状态：Pending 让首帧不误报"取不出主色"。 */
private sealed interface SeedState {
    data object Pending : SeedState
    data object Unusable : SeedState
    data class Ready(val color: Color) : SeedState
}

private fun seedStateOf(seed: Color?): SeedState =
    if (seed == null) SeedState.Unusable else SeedState.Ready(seed)

@Suppress("ProduceStateDoesNotAssignValue")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyPurePlayerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    palette: ThemePalette = ThemePalette.BLUE,
    dynamicColor: Boolean = false,
    accentAdjustEnabled: Boolean = false,
    accentSaturation: Float = 1f,
    accentBrightness: Float = 1f,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    // 动态取色与壁纸读取共用 MIN_WALLPAPER_SDK（Android 12 / 31）。
    val dynamicSupported = dynamicColor && wallpaperColorSupported()
    val refreshScope = rememberCoroutineScope()
    // 订阅 Application 层常驻的壁纸色总线：前后台换壁纸都能立刻拿到新种子。
    // getWallpaperColors 走 IPC，首帧读取放 IO；key 带 dynamicSupported，拨开关
    // 那一帧就重新取初值，不会拿着关闭时的 null。
    val seedState by produceState<SeedState>(SeedState.Pending, context, dynamicSupported) {
        if (!dynamicSupported) {
            value = SeedState.Unusable
            return@produceState
        }
        // 首帧只读一次，并把结果推入总线：既省掉一次 IPC，也保证随后 collect
        // 拿到的是同一份种子（重新打开动态取色时不会退回上次会话的旧值）。
        val initialSeed = withContext(Dispatchers.IO) { wallpaperSeedColor(context) }
        value = seedStateOf(initialSeed)
        WallpaperColorBus.publishSeed(initialSeed)
        WallpaperColorBus.seed.collect { latest ->
            value = seedStateOf(latest ?: withContext(Dispatchers.IO) { wallpaperSeedColor(context) })
        }
    }
    // 部分 ROM 不发 OnColorsChanged 回调，回前台再兜底重读一次（总线内部按色值去重）。
    if (dynamicSupported) {
        LifecycleResumeEffect(Unit) {
            refreshScope.launch(Dispatchers.IO) { WallpaperColorBus.refresh(context) }
            onPauseOrDispose { }
        }
    }
    val effectiveSeed = (seedState as? SeedState.Ready)?.color

    val status = when {
        !dynamicColor -> DynamicColorStatus.OFF
        !wallpaperColorSupported() -> DynamicColorStatus.UNSUPPORTED
        seedState is SeedState.Pending -> DynamicColorStatus.PENDING
        effectiveSeed == null -> DynamicColorStatus.LOW_CHROMA
        else -> DynamicColorStatus.ACTIVE
    }
    // 整套派生挂在根部，任何一次重组都会重跑；但真正影响配色的只有 palette / 明暗 / 种子。
    // 壁纸种子进入 schemeFrom 只替换色相来源，饱和度与明度档位仍由本项目的同族配色
    // 规则决定：底色不会随壁纸浓淡漂移，玻璃层次保持稳定。
    val baseScheme = remember(palette, darkTheme, effectiveSeed) {
        schemeFrom(palette, darkTheme, effectiveSeed)
    }
    // 调节只作用于主题色相关槽位；background / surface 各档仍用未调节的原色，
    // 所以滑块不会把整页底色拉亮或压暗（与 MyFileBox 的口径一致）。
    val tunedPrimary = remember(baseScheme, accentAdjustEnabled, accentSaturation, accentBrightness) {
        if (accentAdjustEnabled) {
            adjustAccentColor(baseScheme.primary, accentSaturation, accentBrightness)
        } else {
            baseScheme.primary
        }
    }
    val colorScheme = remember(
        baseScheme, tunedPrimary, accentAdjustEnabled, accentSaturation, accentBrightness,
    ) {
        if (tunedPrimary == baseScheme.primary) {
            baseScheme
        } else {
            baseScheme.copy(
                primary = tunedPrimary,
                // 明度被拉高时白字会糊在主题色上，按相对亮度换深色前景
                onPrimary = if (tunedPrimary.relativeLuminance() > 0.35f) {
                    Color(0xFF0B1220)
                } else {
                    Color.White
                },
                inversePrimary = adjustAccentColor(
                    baseScheme.inversePrimary,
                    accentSaturation,
                    accentBrightness,
                ),
                surfaceTint = tunedPrimary,
            )
        }
    }

    androidx.compose.runtime.SideEffect {
        ThemeRuntime.dynamicStatus = status
        ThemeRuntime.fallbackPalette = palette
        ThemeRuntime.rawPrimary = baseScheme.primary
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
    ) {
        // 全站波纹配色。
        //
        // M3 控件的默认波纹取 `onSurface` 的 10%：浅色主题下就是一层几乎看不见的灰，
        // 压在同样是近白的玻璃卡上，实测只差 2~3/255 —— 用户反馈"图标按钮、文字按钮
        // 点了没有任何反馈"。深色下是白 10%，同样偏淡。
        //
        // 这里把波纹的颜色与强度对齐到 [glassPressFill]：亮色 = 主题色 20%，
        // 深色 = 白 12%。于是图标按钮、文字按钮、按钮、筛选片按下去的亮度，
        // 和设置行、卡片上的按压淡片是同一个数值 —— 全站只有一种"按下去了"的颜色。
        val pressColor = if (colorScheme.isDarkScheme()) Color.White else colorScheme.primary
        val pressAlpha = if (colorScheme.isDarkScheme()) 0.12f else 0.20f
        CompositionLocalProvider(
            LocalRippleConfiguration provides RippleConfiguration(
                color = pressColor,
                rippleAlpha = RippleAlpha(
                    pressedAlpha = pressAlpha,
                    focusedAlpha = pressAlpha,
                    draggedAlpha = pressAlpha,
                    // 悬停（触控板/鼠标）刻意淡一档：它不等于"按下去"
                    hoveredAlpha = 0.06f,
                ),
            ),
        ) {
            content()
        }
    }
}
