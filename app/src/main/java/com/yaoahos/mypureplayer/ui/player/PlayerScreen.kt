package com.yaoahos.mypureplayer.ui.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Rational
import android.view.WindowManager
import android.Manifest
import androidx.core.content.ContextCompat
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.PlayModes
import com.yaoahos.mypureplayer.data.SubtitleFile
import com.yaoahos.mypureplayer.data.SubtitleTrack
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.playback.SubtitleShift
import com.yaoahos.mypureplayer.data.PlayerUiState
import com.yaoahos.mypureplayer.ui.components.Alerts
import com.yaoahos.mypureplayer.ui.components.DurationBadge
import com.yaoahos.mypureplayer.ui.components.GlassIconButton
import com.yaoahos.mypureplayer.ui.components.Notice
import com.yaoahos.mypureplayer.ui.components.glassPressable
import com.yaoahos.mypureplayer.ui.components.glassPressLevel
import com.yaoahos.mypureplayer.ui.components.WrapLineBreak
import com.yaoahos.mypureplayer.ui.components.wrapText
import com.yaoahos.mypureplayer.ui.components.roundedBitmap
import java.io.File
import com.yaoahos.mypureplayer.ui.components.VideoThumb
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/** 手势过程中的居中 / 侧边提示 */
/** 横向滑满一整屏对应的快进/快退时长，决定拖动时的手感 */
private const val SEEK_SPAN_MS = 120_000f

/**
 * 控制条自动隐藏延时。
 *
 * 原为 4200ms：从弹出到收起只有四秒出头，点完一个按钮手指还没落到下一个上就淡出了。
 * 延到 6 秒，并且每次在控制条上按下都会重新计时（见 controlsTick），
 * 连续操作时只要手指还在控制条上，就不会在两次点击之间被收走。
 */
private const val CONTROLS_AUTO_HIDE_MS = 6_000L

/**
 * 加载圈最短可见时长。
 *
 * 只用来兜住「圈刚画出来就撤」那种闪一下的观感；圈已经转够这么久就立刻撤，
 * 不再固定再等 320ms —— 那 320ms 常常正好落在画面刚出来的时候，看起来就是
 * 「已经在播，圈还在转」。
 */
private const val SPINNER_MIN_VISIBLE_MS = 320L

/**
 * 控制栏动作按钮的统一尺寸。
 *
 * 顶栏与底栏此前各写一套（顶栏 48dp/22dp、底栏 44~48dp/19~20dp），同一个图标在上下
 * 两栏里大小和视觉重量都不一样 —— 用户原话「顶部按钮和底部按钮大小等样式好像不一样」。
 * 现在两栏共用这一组尺寸，图标统一 22dp。
 */
private val BarActionSize = 44.dp
private val BarActionIcon = 22.dp

/**
 * 两栏共用的左右内边距。
 *
 * 之前顶栏是 6dp、底栏是 12dp，最后一枚按钮在上下两条线上错开 6dp —— 一屏同时看
 * 顶栏右端的「更多」和底栏右端的工具按钮，边缘对不齐就很明显（用户原话：
 * 「顶栏和底栏布局不对称、右侧边距不一致」）。现在两栏统一取这一档，
 * 顶栏与底栏的首尾按钮落在同一条竖线上。
 */
private val BarSideInset = 8.dp
/**
 * 时间/进度条这一行贴到屏幕边缘的留白。
 *
 * **与 [TimeBarGap] 取同值**（2026-12-16 用户要求「时间与进度条之间再近一点，
 * 时间与屏幕边缘再远一点，使得两者之间的空隙正好相等」）。
 *
 * 空隙相等的前提是两列宽度贴合文字（不设固定列宽、列内不留多余空间），
 * 这样「时间到进度条」恒等于 TimeBarGap、「时间到屏幕边缘」恒等于本值，
 * 两段永远相等，且与读数长短无关。
 */
private val TimeRowInset = 4.dp
/**
 * 进度条行与下方按钮行之间的垂直间距。
 *
 * 用户反馈（2026-12-15）：进度条与底部控制栏之间留白太大。进度条行本身有 44dp
 * 触摸热区（可视线条只有 6dp，上下各留约 19dp 空白），若再加行间距就是双重空白，
 * 所以这里取 0，让两行直接贴住；留白只由触摸热区提供。
 */
private val TimeBarToControlGap = 0.dp
/**
 * 进度条与两侧时间之间的空隙。
 *
 * 与 [TimeRowInset] 同值，两者共同保证左右两段空隙相等。
 */
private val TimeBarGap = 4.dp

/**
 * 进度条两侧时间列的固定宽度（左右同值）。
 *
 * **这是「切换时间时进度条不收缩」与「两处空隙相等」能同时成立的组合**：
 *
 * 1. 列宽固定 ⇒ 轨道两端的像素位置恒定，切换「剩余」时进度条一点都不动；
 * 2. 文字在列内**居中** ⇒ 列内余白平均分到左右两侧，
 *    于是「时间到进度条」与「时间到屏幕边缘」两段恒等：
 *        空隙 = TimeRowInset + (列宽 - 文字宽)/2
 *    左右两段同式，必然相等，且与读数长短无关。
 *    （之前用「文字靠进度条一侧对齐」时，余白全堆在外侧，
 *     导致离边缘 17~36dp 乱飘，那才是空隙看起来不一致的原因。）
 *
 * 50dp 的取法：12sp 下最宽读数「-1:02:15」约 49.7dp，刚好容得下；
 * 再小会挤字，再大则常态读数（12:34，33.4dp）的两侧余白过大、显得空。
 */
private val TimeColumnWidth = 50.dp


/** 手动旋转方向；null 表示按视频比例自动决定，按钮只在横屏 / 竖屏之间切换 */
private enum class RotationMode { LANDSCAPE, PORTRAIT }

private sealed interface GestureHud {
    data class Brightness(val percent: Int) : GestureHud
    /**
     * 音量手势浮层。
     *
     * [percent] 是系统媒体音量（0..100），[boostPct] 是超出 100% 之后的软件增强
     * （0..200）。两者是同一条手势上的前后两段：先把音量推满，再往上才开始增强。
     */
    data class Volume(val percent: Int, val boostPct: Int = 0) : GestureHud
    data class Seek(val targetMs: Long, val deltaMs: Long, val durationMs: Long) : GestureHud
    data object Speed : GestureHud
}

@OptIn(ExperimentalMaterial3Api::class)
/**
 * 播放页的图标按钮：圆形白色按压淡片，替代 M3 IconButton 的方形波纹。
 *
 * 播放页所有按钮都压在视频/深色浮层上，M3 默认的 ripple 在这里既偏暗又是方形
 * （调用方传了自定义 size，M3 自带的圆形裁切就失效了）。全站按压色在浅色主题下是
 * 主题色 20%，压在深色画面上会发灰；这里统一换成白 12%，与侧栏里 [GlassRow] 的按压同一档。
 */
@Composable
private fun PlayerIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) = GlassIconButton(
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    fillOverride = com.yaoahos.mypureplayer.ui.player.PlayerPressFill,
    content = content,
)

/**
 * 控制栏上的一个动作按钮。
 *
 * 动作由 [PlayerAction] 描述，图标按当前播放状态现算（播放顺序这类会变），
 * 选中态统一用主题强调色 —— 之前写死青色，换主题后它是画面里唯一不属于该配色的颜色。
 */
@Composable
private fun PlayerActionButton(
    action: PlayerAction,
    state: PlayerUiState,
    active: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (active) playerGlass().accent else Color.White
    PlayerIconButton(onClick = onClick, modifier = Modifier.size(BarActionSize)) {
        if (action == PlayerAction.AB) {
            // **A-B 用字母本身，跟 VLC 一致**（2026-12-16 用户要求：
            // 「用 AB 字形图标，这样与其它图标尺寸也能保持一致」）。
            //
            // Material 里没有一个语义正确又好看的 A-B 图标：Abc 是小写「abc」，
            // 会被读成「文本/字体」；Segment、CompareArrows、SwapHoriz、SyncAlt
            // 表达的是区间或换向，看着像裁剪、镜像；Repeat 那一组又已被播放顺序占用。
            // VLC 的做法就是直接显示字母（首次点击 A 亮、再次点击 B 亮），
            // 这里照做：用 Text 在同一个图标格里画「AB」。
            //
            // **字号要大得多**（2026-12-16 用户反馈「还是太小了」）。
            //
            // 之前按「与 Material 图标占格比例相当」定成 13sp，但那是算错了：
            // fontSize 描述的是整个 em 框，大写字母的帽高只有约 0.72em，
            // 13sp 落到屏幕上只有 9.4dp 高，而 Material 图标在同样的格里
            // 图形高约 16dp —— 视觉上自然只有图标的一半，显得又小又细。
            //
            // 现在按「帽高接近图标」反推：要 ~14dp 帽高需 fontSize ≈ 19sp，
            // 但两个大写字母并排的宽度会用掉 26dp+，超出 22dp 图标格。
            // 取 16sp：帽高 11.5dp、宽约 23.7dp。
            // 宽度会略微超过 22dp 图标格，这没关系 ——
            // 外层是 44dp 的按钮，容器用 fillMaxSize 不裁切，
            // 稍微出格反而与两侧 24dp 的 Material 图标更等重。
            // 字号不再往上加：17sp 起「AB」会逼近按钮内边距，视觉上挤到相邻按钮。
            //
            // **字重用 SemiBold 而不是 Bold**（2026-12-16 用户反馈「线条有点太粗了，稍微细一点」）：
            // 同字号下 Bold 的笔画比 Material 图标的 2dp 描边粗一档，
            // 放在一排细线条图标中间显得糊；SemiBold 的笔画宽度刚好与之相当。
            //
            // **字号 16sp → 18sp**（同日后续反馈「细了之后需要放大才能保持尺寸跟其它图标一样」）：
            // 字重变细后视觉重量随之变轻，只能靠加大字号补回来。
            // 18sp 的帽高约 13dp、宽约 25.9dp —— 44dp 按钮去掉约 8dp 内边距后
            // 可用约 28dp，这个宽度留有余量；19sp 起（宽 27.4dp）就会顶到内边距。
            //
            // 同时**去掉 22dp 的尺寸限制**（用 fillMaxSize 而不是 size）：
            // 文字在 44dp 按钮内居中，不会被图标格裁切，也不会撑大按钮。
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "AB",
                    color = tint,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.sp,
                    maxLines = 1,
                )
            }
        } else {
            Icon(
                imageVector = action.iconFor(state),
                contentDescription = action.label,
                tint = tint,
                modifier = Modifier.size(BarActionIcon),
            )
        }
    }
}


/**
 * 「更多」面板里一行的标题：带上当前取值，让人不用点进去就知道现在是什么状态。
 */
private fun actionRowTitle(
    action: PlayerAction,
    state: PlayerUiState,
    abRange: Pair<Long, Long>?,
    landscape: Boolean,
): String = when (action) {
    PlayerAction.AUDIO -> if (state.backgroundAudio) "恢复画面" else "后台播放音频"
    PlayerAction.MUTE -> if (state.muted) "静音：开（点击恢复）" else "静音：关"
    PlayerAction.PLAY_MODE -> "播放顺序：${PlayModes.label(state.playMode)}"
    PlayerAction.SPEED -> "播放速度：${if (state.playbackRate == 1f) "1.0×" else "${state.playbackRate}×"}"
    PlayerAction.DECODE -> if (state.hardwareDecode) "解码：硬件" else "解码：软件"
    PlayerAction.SCALE -> "画面比例：${Playback.scaleLabel(state.scaleMode)}"
    PlayerAction.AB -> when {
        abRange == null -> "A-B 循环"
        abRange.second <= abRange.first -> "A-B 循环：已设 A 点，点击设置 B 点"
        else -> "A-B 循环：${Formats.formatDuration(abRange.first)}-${Formats.formatDuration(abRange.second)}"
    }
    PlayerAction.ROTATE -> if (landscape) "旋转为竖屏" else "旋转为横屏"
    PlayerAction.MIRROR -> if (state.mirrored) "镜像画面：开" else "镜像画面：关"
    else -> action.label
}

/**
 * 可长按拖动排序的一列行，「更多」面板与「编辑控制栏」共用。
 *
 * 拖动期间的规则（用户要求「拖动时预览位置，释放后生效，不要回弹」）：
 * - 真正的列表顺序**在松手之前不动**，只算一个 [preview] 目标位置；
 * - 被拖的那一行直接跟手（不加动画，否则手感发飘）；
 * - 让位的那几行用 160ms 缓动平移一个行高，看着是「让开」而不是「跳一格」；
 * - 松手时才 [onCommit] 提交重排。提交与位移归零发生在同一帧：物理位置已经
 *   换成了预览时的位置，所以位移必须立刻归零 —— 再动画一次就成了「弹一下」，
 *   而且归零与重排在同一个快照里，不会留下半透明残影。
 *
 * 行高固定：[rowHeight] 用来把「手指移动了多少像素」换算成「跨过了几行」，
 * 行高不固定这个除法就没有意义，拖动会一跳一跳。
 */
@Composable
private fun ReorderableActionRows(
    items: List<PlayerAction>,
    rowHeight: Dp,
    enabled: Boolean = true,
    onCommit: (from: Int, to: Int) -> Unit,
    row: @Composable (action: PlayerAction, dragging: Boolean) -> Unit,
) {
    val rowPx = with(LocalDensity.current) { rowHeight.toPx() }
    if (items.isEmpty() || rowPx <= 0f) return
    var dragIndex by remember(items) { mutableIntStateOf(-1) }
    var dragDy by remember(items) { mutableFloatStateOf(0f) }
    val preview = if (dragIndex < 0) {
        -1
    } else {
        (dragIndex + (dragDy / rowPx).roundToInt()).coerceIn(0, items.lastIndex)
    }
    Column(Modifier.fillMaxWidth()) {
        items.forEachIndexed { index, action ->
            val dragging = index == dragIndex
            val shift = when {
                dragIndex < 0 || dragging || preview == dragIndex -> 0f
                index in minOf(dragIndex, preview)..maxOf(dragIndex, preview) ->
                    if (index > dragIndex) -rowPx else rowPx
                else -> 0f
            }
            val animated by animateFloatAsState(
                targetValue = shift,
                animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
                label = "rowShift",
            )
            val offsetY = when {
                dragIndex < 0 -> 0f
                dragging -> dragDy
                else -> animated
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(rowHeight)
                    // 被拖的行画在同段其它行之上，否则下半截会被后绘制的行盖住
                    .zIndex(if (dragging) 1f else 0f)
                    .graphicsLayer { translationY = offsetY }
                    .then(
                        if (!enabled) Modifier else Modifier.pointerInput(items, index) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    dragIndex = index
                                    dragDy = 0f
                                },
                                onDragCancel = {
                                    dragIndex = -1
                                    dragDy = 0f
                                },
                                onDragEnd = {
                                    val from = dragIndex
                                    val to = (from + (dragDy / rowPx).roundToInt())
                                        .coerceIn(0, items.lastIndex)
                                    dragIndex = -1
                                    dragDy = 0f
                                    if (from >= 0 && to != from) onCommit(from, to)
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragDy += amount.y
                                },
                            )
                        },
                    ),
            ) {
                row(action, dragging)
            }
        }
    }
}

/**
 * 「编辑控制栏」里的一段：一段一个栏位，段内可长按拖动排序。
 *
 * 每一行右侧都固定给**两个**调节按钮，三段用同一条规则（用户要求「顶栏、底栏及
 * 收起状态都按该规则展示」）：
 * - 上栏：「下栏」「收起」
 * - 下栏：「上栏」「收起」
 * - 收起：「上栏」「下栏」
 * 只有两个按钮，位置固定，按到第几个就知道会发生什么，不用先读文字判断上下文。
 */
@Composable
private fun BarEditorSection(
    title: String,
    hint: String,
    items: List<PlayerAction>,
    state: PlayerUiState,
    onReorder: (from: Int, to: Int) -> Unit,
    onMove: (PlayerAction, BarSlot) -> Unit,
) {
    val glass = playerGlass()
    val (first, firstSlot, second, secondSlot) = when (title) {
        "上栏" -> EditorMove("下栏", BarSlot.BOTTOM, "收起", BarSlot.HIDDEN)
        "下栏" -> EditorMove("上栏", BarSlot.TOP, "收起", BarSlot.HIDDEN)
        else -> EditorMove("上栏", BarSlot.TOP, "下栏", BarSlot.BOTTOM)
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = glass.accent,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                hint,
                style = MaterialTheme.typography.labelSmall,
                color = glass.onGlassSecondary,
            )
        }
        ReorderableActionRows(
            items = items,
            rowHeight = EditorRowHeight,
            onCommit = onReorder,
        ) { action, dragging ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(EditorRowHeight)
                    // 同上：拖动中的行要先垫**不透明**实底，半透明实底照样透字
                    .background(
                        if (dragging) glass.panelSolid.copy(alpha = 1f) else Color.Transparent,
                        RoundedCornerShape(12.dp),
                    )
                    .background(
                        if (dragging) glass.selectedFill else Color.Transparent,
                        RoundedCornerShape(12.dp),
                    )
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.requiredWidth(18.dp), contentAlignment = Alignment.Center) {
                    // AB 与其它两处一致，用字母而不是矢量图标（原因见 PlayerAction.iconFor）
                    if (action == PlayerAction.AB) {
                        Text(
                            text = "AB",
                            color = glass.onGlassSecondary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.sp,
                            maxLines = 1,
                        )
                    } else {
                        Icon(
                            action.iconFor(state),
                            contentDescription = null,
                            tint = glass.onGlassSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    action.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = glass.onGlass,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                EditorMoveButton(first) { onMove(action, firstSlot) }
                Spacer(Modifier.width(2.dp))
                EditorMoveButton(second) { onMove(action, secondSlot) }
            }
        }
        if (items.isEmpty()) {
            Text(
                "这一段是空的",
                style = MaterialTheme.typography.labelSmall,
                color = glass.onGlassSecondary,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

/** 编辑面板里一行右侧的两个调节按钮：文字 + 目标栏位 */
private data class EditorMove(
    val firstLabel: String,
    val firstSlot: BarSlot,
    val secondLabel: String,
    val secondSlot: BarSlot,
)

@Composable
private fun EditorMoveButton(label: String, onClick: () -> Unit) {
    // 触控目标最小 48×40dp：文字只有 labelSmall 一小块，原先只有文字+8/6dp 内边距，
    // 点在文字周围空白处没反应。padding 放进 clickable 之内，整块都可点。
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 40.dp)
            .glassPressable(radius = 10.dp, fillOverride = PlayerPressFill) { onClick() }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = playerGlass().accent,
        )
    }
}

/** 编辑面板的行高：拖动排序按它换算跨行数，改这里就不会出现「拖了一行跳两行」 */
private val EditorRowHeight = 46.dp

/** 「更多」面板的行高：同样参与拖动换算，比编辑面板略矮一点，一屏能多列一条 */
private val MoreRowHeight = 44.dp

/**
 * 「更多」面板里的一行：图标 + 标题（带当前取值）+ 选中勾。
 *
 * 之前这里只有文字，和上下两栏里带图标的按钮对不上，同一个动作在两处认起来像两个东西。
 *
 * 「编辑控制栏」这一行也用它（带 [subtitle]），保证图标大小、左缩进、标题字号与
 * 上面的动作行完全一致 —— 之前它借用 GlassRow，图标 24dp、缩进 12dp、标题还是
 * another 一档字号，摆在同一张面板里明显不齐。
 */
@Composable
private fun MoreActionRow(
    icon: ImageVector,
    title: String,
    active: Boolean,
    dragging: Boolean,
    onClick: () -> Unit,
    subtitle: String? = null,
    // **AB 这一行不走 ImageVector**（2026-12-16）：
    // Material 没有语义正确的 A-B 图标（Abc 是小写 abc，会被读成文本/字体），
    // 因此改成像 VLC 那样直接显示字母。这里传字母，非空时优先于 icon 渲染。
    iconText: String? = null,
) {
    val glass = playerGlass()
    val contentColor = if (active) glass.accent else glass.onGlass
    Row(
        Modifier
            .fillMaxWidth()
            // 父级已经固定了行高，这里要撑满，否则按压缩放只盖住文字那一小条
            .fillMaxHeight()
            // 拖动中的行会浮到别的行上面：底色必须**完全不透明**。
            // panelSolid 本身还带 0.86/0.94 的 alpha，铺在这层玻璃上依旧透，
            // 下面那一行的文字会从缝里冒出来，看着像重影（真机截图确认过）。
            .background(
                if (dragging) glass.panelSolid.copy(alpha = 1f) else Color.Transparent,
                RoundedCornerShape(12.dp),
            )
            .background(
                if (dragging) glass.selectedFill else Color.Transparent,
                RoundedCornerShape(12.dp),
            )
            .glassPressable(radius = 12.dp, fillOverride = PlayerPressFill) { onClick() }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 图标格固定 18dp 宽：所有动作的共同左边界，标题不会因为某个图标偏宽而错位
        Box(Modifier.requiredWidth(18.dp), contentAlignment = Alignment.Center) {
            if (iconText != null) {
                // 字母型图标（只有 AB 用）。
                // 字号 13sp：18dp 格内两个大写字母的实际上限（宽约 19.2dp，略出格）。
                // 再小会明显小于周围图标 —— 「太小了」就是这么来的
                // （12sp 时帽高只占格的 48%，而图标约占 70%）。
                // 允许略出格：外层是行内 Box，不会被裁切，视觉重量才与图标接近。
                Text(
                    text = iconText,
                    color = contentColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.sp,
                    maxLines = 1,
                )
            } else {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = glass.onGlassSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (active) {
            Icon(
                Icons.Rounded.Check,
                contentDescription = null,
                tint = glass.accent,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(navController: NavHostController) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val windowInfo = LocalWindowInfo.current
    // **窗口实际朝向以根容器实测像素尺寸为准**：Activity 声明了
    // `configChanges=orientation|screenSize`，旋转时不会重建 Activity；单看
    // LocalConfiguration 在部分机型上不会跟着变，关闭「跟随视频方向自动转屏」后
    // 旋转手机画面仍不转（用户实证）。这里在根 Box 上 onSizeChanged 记录实际尺寸，
    // 再以 LocalWindowInfo 的 containerSize 作补充，两者都拿不到才退回 dp 配置。
    var rootWindowSize by remember { mutableStateOf(IntSize.Zero) }
    fun isWindowLandscape(): Boolean {
        val size = if (rootWindowSize.width > 0 && rootWindowSize.height > 0) {
            rootWindowSize
        } else {
            windowInfo.containerSize
        }
        return if (size.width > 0 && size.height > 0) {
            size.width > size.height
        } else {
            configuration.screenWidthDp > configuration.screenHeightDp
        }
    }
    val state by Playback.state.collectAsStateWithLifecycle()
    // 投屏控制页显示条件：已连上（rendererName）或正在连接（castConnecting）。
    // 点选设备后立刻进入控制页，不等 SOAP 握手完成；普通顶栏/底栏/手势同时全部让位。
    val castUiActive = state.rendererName.isNotBlank() || state.castConnecting.isNotBlank()
    // 进度独立订阅：每 200ms 的进度更新只重组进度条/时间文本，不带动整页。
    //
    // 这里刻意**不**用 `by`：委托在函数作用域读 `.value`，等于让这个两千多行的
    // composable 每 200ms 全量重组一次；点号取用只在底部控制栏那两行读值，
    // 重组范围就收在那一小块里。
    val playbackPosition = Playback.positionMs.collectAsStateWithLifecycle()
    val pipActive by Playback.pictureInPictureState.collectAsStateWithLifecycle()
    // 面板用 displayQueue：普通播放=正在播放队列，回收站/保险箱临时播放=当前那一条
    val queue by Playback.displayQueue.collectAsStateWithLifecycle()
    val tracks by Playback.subtitleTracks.collectAsStateWithLifecycle()
    val subtitleFiles by Playback.subtitleFiles.collectAsStateWithLifecycle()
    val audioTracks by Playback.audioTracks.collectAsStateWithLifecycle()
    val appSettings by Graph.settings.settings.collectAsStateWithLifecycle(initialValue = Graph.settings.currentOrNull() ?: AppSettings())
    // 当前生效的字幕外观：本轮覆盖 / 当前目录调节 / 全局默认三者合并后的结果，
    // 面板读数与画面必须一致（见 Playback.effectiveCaption）
    val captionOverride by Playback.effectiveCaption.collectAsStateWithLifecycle()
    val pipOnHome = appSettings.pipOnHome
    // A-B 循环区间：null = 未设，first=A，second=B（0 表示还没设 B）
    val abRange by Playback.abRepeat.collectAsStateWithLifecycle()
    val subtitleShift by Playback.subtitleShiftMs.collectAsStateWithLifecycle()


    /**
     * 顶栏标题 / 进度条显示用的条目与时长：**跟随画面就绪，不跟随 state 立刻换**。
     *
     * 切上一个/下一个时，`_state.item` 立刻换成新条目，而 SurfaceView 上还是上一集的
     * 最后一帧（新的一条要解码出首帧才覆盖）。这几十到几百毫秒里，标题和进度条已经
     * 是新片的、画面还是旧片 —— 用户感知就是「信息跳了、画面没跳」。
     *
     * 修法是让这两处**一起等**：`preparing` 期间保持旧条目的标题和进度，首帧到达
     * （preparing 落回 false）再一次性切换。画面与文字因此始终描述同一条视频。
     *
     * 注意 progress 不能用旧值：那会让进度条停在上一集的位置不动。这里只在
     * `preparing && 条目已变` 的窗口内冻结显示，其余时刻一律直接用实时值。
     */
    var shownItem by remember { mutableStateOf(state.item) }
    var shownDuration by remember { mutableStateOf(state.durationMs) }
    /**
     * 换片窗口内冻结的进度位置。
     *
     * **不能等到 LaunchedEffect 里才取**：上一版就是那样写的，结果 `state.item` 一换成
     * 新条目、`playbackPosition` 就被 Playback 清成 0，effect 取到的是 0 —— 用户看到的
     * 正是「标题和加载动画还停在旧片，进度条却提前清零了」。
     *
     * 正解是**平时持续跟着走**：只要不在换片窗口，每一帧都把当前位置记下来；
     * 一旦进入换片窗口（item 变了且 preparing），就停止更新，定格在切换前最后一帧。
     * 这样标题、加载动画、进度条三者一起等首帧，切换瞬间再一起动。
     */
    var frozenPosition by remember { mutableStateOf(0L) }
    val switching = state.preparing && state.item?.id != shownItem?.id
    // 只在进入换片窗口的瞬间读一次真实进度并定格；绝不能在 PlayerScreen 根级持续读
    // playbackPosition.value —— 那会让整个播放页每 200ms 全量重组一次
    LaunchedEffect(switching) {
        if (switching) frozenPosition = Playback.positionMs.value
    }
    // durationMs 也要进 key：外部 content:// 的总时长可能在 READY 之后才由 Timeline
    // 解析出来。只按 item/preparing 对齐的话，晚到的 durationMs 永远不会被 shownDuration
    // 接住，右侧就一直是 --:--、进度条分母为 0，即使位置在走比例也恒为 0。
    LaunchedEffect(state.item?.id, state.preparing, state.durationMs) {
        // 没有在换片窗口里（或本来就是同一条）就直接对齐
        if (!state.preparing || shownItem?.id == state.item?.id) {
            shownItem = state.item
            shownDuration = state.durationMs
        }
    }
    // 播放失败的两种展示方式，按**错误发生的时间点**分流（用户 2026-12-09 明确要求）：
    //
    //  - 起播前就能确定的（文件不存在、没有读取权限）→ 退回上一页 + 弹窗。
    //    这类"点之前就知道打不开"，让用户先进播放页黑一下再看到一行字、再自己退回，
    //    体验像闪退。Playback 用 [PlayerUiState.errorPreflight] 标出这一档。
    //  - 加载/播放过程中才暴露的（解码器、格式、断流、超时）→ 留在播放页错误态 + 重试。
    //
    // 之前一刀切成"全部留在播放页"，把第一条也塞进去了 —— 用户随即指出
    // 「视频文件不存在为什么也在播放界面报错」。
    LaunchedEffect(state.error) {
        val err = state.error ?: return@LaunchedEffect
        if (!state.errorPreflight) return@LaunchedEffect
        // 先退出再弹：提示挂在还在淡出的播放页上，看起来就是"播放页里弹框 + 一起消失"。
        // 等 320ms 让 pop 转场走完，用户只看到「回到列表 + 一条稳稳的弹窗」。
        if (navController.previousBackStackEntry != null) {
            navController.popBackStack()
            kotlinx.coroutines.delay(320L)
        }
        Alerts.error(err, Alerts.Title.PLAYBACK)
    }
    // **解码方式被自动切换 / 手动切换被拒 → 顶部轻提示**（2026-12-13）。
    //
    // 这不是错误，是「换了个方式播」或「不让你切」，所以走 Notice 顶部卡，
    // 不走 Alerts 居中弹窗（后者语义是「操作被阻断/失败」）。
    // 用 key 只认 note 内容：同一条只提示一次，重建播放器不会重复弹。
    LaunchedEffect(state.decodeFallbackNote, state.error) {
        val note = state.decodeFallbackNote
        if (note.isBlank()) return@LaunchedEffect
        // **播放失败时不要再弹解码提示**（2026-12-13 用户报「切换解码方式时
        // 解码提示与打不开提示会重叠」）。
        //
        // 两个提示的宿主不同（Notice 是顶部卡、Alerts 是居中弹窗），
        // 同时出现时顶部卡会压在弹窗上沿，看起来像两张叠在一起。
        // 有 error 时用户最需要知道的是「打不开」，解码方式这件事往后放：
        // 清掉这条 note，等错误处理完（下次起播）自然不会再提示。
        if (state.error != null) {
            Playback.clearDecodeFallbackNote()
            return@LaunchedEffect
        }
        Notice.info(note)
        Playback.clearDecodeFallbackNote()
    }

    // currentEverPlayed / playedIds 保留：其它逻辑（如错误态是否显示重试）仍可能用到。

    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    val activity = remember(context) { context.findActivity() }
    val exitView = LocalView.current

    /**
     * 顶栏只避让「挖孔 / 刘海」，不避状态栏。
     *
     * 播放页是沉浸式全屏，状态栏本来就被隐藏了 —— 给它留位等于凭空多出一条空白，
     * 顶栏就永远悬在屏幕下方一截（用户原话「为什么固定下沉了一段」）。
     * 只用 displayCutoutPadding()：横屏时孔在侧边、这里为 0，顶栏直接贴顶；
     * 竖屏时避开前置相机孔。状态栏 inset 不参与，也就不会再随栏位显隐上下跳。
     */

    /**
     * 当前播的是不是保险箱里的视频。
     *
     * 保险箱的承诺是「私密」，但画面一旦上屏，系统侧还有三个出口：
     * 最近任务缩略图、截图、录屏。这三个都归 `FLAG_SECURE` 管 —— 不加的话，
     * 刚播过的私密视频会留一张定格画面在最近任务里，截图也能直接存进相册。
     */
    val isVaultPlayback = state.item?.id?.startsWith("vault:") == true
    val vaultConfig by com.yaoahos.mypureplayer.data.Graph.vault.config.collectAsStateWithLifecycle()
    // 保险箱视频只有在「保险箱内禁止截屏」开启时才上 FLAG_SECURE（默认开启）。
    // 锁屏页/保险箱列表页的保护由 VaultScreen 负责；用户在保险箱「更多」里关掉开关后，
    // 播放界面也同步放开，不再出现「页面上允许、视频里还挡着」的不一致。
    val protectVaultScreen = isVaultPlayback && vaultConfig.blockCapture
    DisposableEffect(protectVaultScreen, isVaultPlayback) {
        val window = activity?.window
        if (protectVaultScreen) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else if (isVaultPlayback) {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else if (!isVaultPlayback) {
            // 仅在进入非保险箱视频时撤掉，避免误清 VaultScreen 仍在的保护标记
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (protectVaultScreen) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // 保险箱的自动上锁（前台闲置 5 分钟 / 切后台）会把内存里的数据密钥清掉。
    // 正在播放的密文要靠这把钥匙才能读下去，锁了就必须停 —— 否则「自动上锁」
    // 对正在播放的私密视频等于没生效。
    val vaultUnlocked by Graph.vault.unlocked.collectAsStateWithLifecycle()
    LaunchedEffect(isVaultPlayback, vaultUnlocked) {
        if (isVaultPlayback && !vaultUnlocked) {
            Playback.pause()
            navController.popBackStack()
        }
    }

    /**
     * 退出播放页前的准备：记录进度，但不马上暂停、不马上恢复系统栏布局。
     *
     * 淡出的 200ms 里画面继续播放，底下那层先把系统栏/顶栏的位置占好；
     * 等播放器淡没了，用户看到的是已经稳定的列表页，而不是"淡出结束才啪地跳一下"。
     * 真正暂停仍由 DisposableEffect.onDispose 兜底，不会漏掉后台声音。
     */
    fun preparePlayerExit() {
        Playback.onScreenLeave(pause = false)
        val window = exitView.context.findActivity()?.window ?: return
        WindowCompat.getInsetsController(window, exitView)
            ?.show(WindowInsetsCompat.Type.systemBars())
    }

    // 退出承接画面：SurfaceView 是独立硬件层，整页做缩放/位移时它不跟随，
    // 于是退出只能淡出、淡出结束还容易在合成器里留半帧。做法是退出前把最后
    // 一帧抓成位图盖在画面上、再把画面层藏起来，整页转场就变成纯位图动画了。
    var exitSnapshot by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var exiting by remember { mutableStateOf(false) }
    val exitScope = rememberCoroutineScope()
    // 面板里写设置用的协程作用域（DataStore 的写入是挂起函数）
    val uiScope = rememberCoroutineScope()

    fun exitPlayer() {
        if (exiting) return
        exiting = true
        preparePlayerExit()
        var done = false
        fun finish(bitmap: android.graphics.Bitmap?) {
            if (done) {
                bitmap?.recycle()
                return
            }
            done = true
            if (bitmap != null) {
                exitSnapshot = bitmap
                Playback.hideVideoForExit()
            }
            navController.popBackStack()
            // 收尾统一放在 DisposableEffect.onDispose：侧滑返回不经过这里，
            // 只有那样才能避免退出后停在首帧暂停态
        }
        Playback.captureExitFrame { finish(it) }
        // 兜底：抓帧回调迟迟不来（Surface 正在重建、设备不支持 PixelCopy）时
        // 也不能让返回像卡住一样 —— 宁可退回原来的淡出，也不能不响应。
        // 130ms 是"一帧抓取 + 一次编排"的保守上限：再长用户会觉得按了没反应。
        exitScope.launch {
            delay(130L)
            finish(null)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            exitSnapshot?.let { runCatching { it.recycle() } }
            exitSnapshot = null
            SeekFrameLoader.release()
            // 本次播放的字幕临时调整到此结束：下次进入仍按设置页的默认值
            Playback.clearSessionOverrides()
        }
    }

    var controlsVisible by remember { mutableStateOf(true) }
    // 控制条上任意一次按下都让它 +1，用来重启自动隐藏倒计时。
    // 只把 (controlsVisible / playing / locked) 当 key 是不够的：控制条显示期间
    // 点多少次按钮都不会重启倒计时，于是「点完退出、想再点下一个」的那一刻，
    // 控制条正好按最初显示的时刻收起——用户原话「经常点击按钮退出还想点下一个时就关闭了」。
    var controlsTick by remember { mutableIntStateOf(0) }
    var locked by remember { mutableStateOf(false) }
    var showTracks by remember { mutableStateOf(false) }
    var trackTab by remember { mutableStateOf(0) } // 0 字幕 / 1 音轨
    var showQueue by remember { mutableStateOf(false) }
    // 播放顺序独立按钮：只改当前队列，不写全局设置，也不再塞进播放列表面板
    var showQueuePlayMode by remember { mutableStateOf(false) }
    var showSpeed by remember { mutableStateOf(false) }
    var showCast by remember { mutableStateOf(false) }
    var showDecode by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    // 上栏的「更多」浮层
    var showBarMore by remember { mutableStateOf(false) }
    // 控制栏自定义面板
    var showBarEditor by remember { mutableStateOf(false) }
    // 两栏实际平铺出来的动作：由带宽度约束的布局在里面回写。
    // 「更多」据此算出哪些动作还没上栏 —— 下栏没有独立的「更多」入口，
    // 底栏被宽度挤出去的动作必须靠这份差集在上栏「更多」里找得到。
    var shownTopActions by remember { mutableStateOf<List<PlayerAction>>(emptyList()) }
    var shownBottomActions by remember { mutableStateOf<List<PlayerAction>>(emptyList()) }
    var showNetSubs by remember { mutableStateOf(false) }
    var showLocalSubs by remember { mutableStateOf(false) }
    // 任一浮层（底部面板 / 侧栏 / 对话框）打开时为 true。
    // 页面中央的提示在这种情况下会被整个盖住，没有显示意义，统一据此判断。
    val modalOpen = showTracks || showQueue || showQueuePlayMode || showSpeed || showCast ||
        showDecode || showInfo || showBarMore || showBarEditor || showNetSubs || showLocalSubs
    /**
     * 用户手动指定的朝向（旋转按钮 / 双指）。
     *
     * **必须跟着视频走**。原来是一个裸 `remember`，整个播放页存活期间都不重置 ——
     * 于是在竖屏视频上点了一次「旋转横屏」，之后换到别的视频、甚至退出再进来，
     * 它仍然是 LANDSCAPE：新视频明明该竖着放，却被强制横屏。用户看到的正是
     * 「强制横屏，切换了也会回弹」。
     *
     * key 用「即将播的这一条」而不是 `state.item`：点击到起播之间有异步窗口，
     * 那时 state 还停在上一条，用它做 key 会把刚设的手动朝向在新视频上丢掉。
     */
    /**
     * 手动朝向不再由界面自己记。
     *
     * 它存在 [Playback] 的播放器状态里（`orientationLock`），理由见那里的注释：
     * 手动朝向属于「这一条视频」，换集必须回自动，而换集发生在 `Playback.startAt`
     * —— 界面层的局部状态根本收不到这个事件。实机表现就是「竖屏视频被上一条的
     * 手动横屏锁住、切换了也不恢复」。
     */
    val rotationMode: RotationMode? = when (state.orientationLock) {
        1 -> RotationMode.LANDSCAPE
        2 -> RotationMode.PORTRAIT
        else -> null
    }

    /**
     * 页面版式跟随「视频朝向」，不跟随「当前窗口朝向」。
     *
     * 系统旋转有一段 200~300ms 的窗口动画。之前按 `LocalConfiguration` 布版，那段动画里
     * 页面画的仍是竖屏版式，等配置真正变成横向才重排 —— 用户看到的就是
     * 「点开视频先竖着出现一屏，再转成横屏」。改成按目标朝向布版后，第一帧就是横屏版式，
     * 只剩下系统那一下旋转动画，不再有「竖屏内容」这个中间态。
     *
     * 大屏（sw≥600dp）例外：方向请求被系统忽略，页面只能跟着窗口走。
     */
    val landscape = when {
        configuration.smallestScreenWidthDp >= 600 -> isWindowLandscape()

        rotationMode == RotationMode.LANDSCAPE -> true
        rotationMode == RotationMode.PORTRAIT -> false
        // 关掉「跟随视频方向自动转屏」：版式不能再按视频宽高比提前布成横屏 ——
        // 那会让页面在竖屏窗口里画横屏布局（大约 30ms），而画面层正是按这个版式
        // 建的；等方向请求被撤掉回到竖屏，画面就缩成竖屏宽度比例，看起来就是
        // 「关了开关，还是跟着视频方向转了一下又回来」。这里直接跟窗口实际朝向走。
        !appSettings.followVideoOrientation -> isWindowLandscape()

        else -> {
            val w = if (state.videoWidth > 0) state.videoWidth else state.item?.width ?: 0
            val h = if (state.videoHeight > 0) state.videoHeight else state.item?.height ?: 0
            if (w > 0 && h > 0 && w != h) w > h
            else isWindowLandscape()
        }
    }
    /**
     * **控制栏布局专用的朝向**：直接取窗口实际朝向，不用推算出的 [landscape]。
     *
     * 用户反馈（2026-12-15，第三次）：「控制栏重叠问题没有解决」。
     *
     * 前两次都错在同一个点上：拿 [landscape]（按视频比例 / 手动旋转目标**提前**算出）
     * 去摆控制栏。旋转过程中窗口还没转完，控制栏却已经按目标朝向排好了 ——
     * 播放组被摆到"横屏该在的中间"，而此时窗口仍是竖屏、宽度只有一半，
     * 摆动后的播放组正好压在工具按钮上，就是用户看到的重叠。
     *
     * 加多少时间窗都没用：问题不是"显示得太早"，而是**布局依据本身超前于窗口**。
     *
     * 这里另给一个只给控制栏用的朝向量，直接读 [configuration]：
     * 窗口是竖的它就按竖屏排，窗口转过来它才按横屏排。它与系统旋转动画同一时刻变化，
     * 因此在任何一帧里，控制栏的布局都与容器尺寸一致，物理上不可能重叠。
     *
     * 内容区（画面、侧边面板）继续用 [landscape]：那里提前按目标朝向布版是对的，
     * 能让第一帧就是正确比例，避免"先竖一屏再转横"。
     */
    // **窗口实际朝向**（与系统旋转动画同一时刻变化），控制栏布局只用它
    val windowOrientationIsLandscape = isWindowLandscape()
    val barLandscape = windowOrientationIsLandscape
    // 竖屏时「默认布局」会收起一部分动作（后台播放、解码、比例、小窗）。
    // 用户自己排过序之后这个开关不参与计算 —— 尊重用户显式的选择。
    val portraitDefault = !landscape
    /**
     * 竖屏下上下两栏**按钮总数**的统一上限（含顶栏那个「更多」）。
     *
     * 用户原话（2026-12-15）：「顶部底部按钮数量相同是包括了更多按钮，
     * 所以不用去除底部按钮」。即：
     * - 顶栏显示的是 `平铺动作 + 1（更多）`，那个「更多」也是栏上一个实实在在的按钮，
     *   必须计入数量；
     * - 底栏没有自己的「更多」（溢出统一进口那个），显示的是 `平铺动作` 本身。
     *
     * 所以两边要相等的是**可见按钮的个数**：
     *   顶栏动作数 + 1  ==  底栏动作数
     *
     * 上一版的错误：把「顶栏动作数」和「底栏动作数」直接拉平，于是顶栏视觉上永远比
     * 底栏多一个「更多」；为了迁就这一点又把底栏动作砍掉一个 ——
     * 用户要的恰恰是**不要砍底栏**。
     *
     * 现在按上面的等式反推：底栏能放几个由宽度决定；顶栏则最多放
     * `底栏数量 - 1` 个动作（剩下的自动进「更多」，那个「更多」正好补齐差值）。
     */
    val portraitBarCap: Int = run {
        val w = configuration.screenWidthDp
        val bar = (w - 2 * 8).dp  // 两侧 BarSideInset
        // 底栏：播放组实际占用（含播放键 padding）+ 两侧安全间距，能放几个动作
        val playBtn = if (w < 500) 48.dp else 52.dp
        val playGroupReal = 48.dp + 4.dp + playBtn + 8.dp + 4.dp + 48.dp
        val bottomSlots = ((bar - playGroupReal - 8.dp) / (BarActionSize + 2.dp)).toInt()
        // 顶栏：返回 44 + 标题 84 + 「更多」44 之后，还能放几个动作
        val topSlots = ((bar - BarActionSize * 2 - 84.dp) / (BarActionSize + 2.dp)).toInt()
        // 两栏按钮总数取小：底栏受宽度限制更紧，所以以 bottomSlots 为准。
        // 顶栏最多平铺 bottomSlots - 1 个（第 bottomSlots 个由「更多」占位），
        // 但不能超过它自身宽度允许的 topSlots。
        minOf(bottomSlots, topSlots + 1).coerceAtLeast(1)
    }
    val scrubbingState = remember { mutableStateOf<Float?>(null) }
    var scrubbing by scrubbingState
    // 时间码显示口径：默认已播时长，点一下切成「剩余」
    var showRemaining by remember { mutableStateOf(false) }
    var seekHint by remember { mutableStateOf<String?>(null) }
    // 用一个独立的 State 承载手势提示：写入不触发整页重组，
    // 读取只发生在 GestureHudView 内部，拖动时才不会掉帧
    val hudState = remember { mutableStateOf<GestureHud?>(null) }
    var hud by hudState

    // 双指缩放状态：[0]=倍数、[1]/[2]=平移。用普通数组而不是 Compose State：
    // 捏合时每帧都在变，走快照会让整页每帧重组一次，白白掉帧。
    val zoomState = remember { floatArrayOf(1f, 0f, 0f) }
    // 换片（连播下一集）时把上一次的缩放清掉：Playback 内部已经复位画面，
    // 这里的数组不同步的话，下次捏合会从旧倍数开始跳一下。
    LaunchedEffect(state.item?.id) {
        zoomState[0] = 1f
        zoomState[1] = 0f
        zoomState[2] = 0f
        Playback.resetUserTransform()
    }

    // 长按状态：任意位置长按都是 2× 倍速，松手恢复原倍速
    var pressing by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var longHeld by remember { mutableStateOf(false) }
    // 双击分区：0 = 左 1/4（−10s），1 = 中 1/2（暂停/继续），2 = 右 1/4（+10s）
    var pressZone by remember { mutableIntStateOf(1) }
    val rateBeforeHold = remember { mutableFloatStateOf(1f) }

    // 单击 / 双击判定：第一次抬手先挂起 300ms，期间来了第二次就按双击处理
    val lastTapAt = remember { longArrayOf(0L) }
    var tapToken by remember { mutableIntStateOf(0) }
    var doubleTapFired by remember { mutableStateOf(false) }

    // 本地字幕改在播放页内的浮层里挑：系统 SAF 目录选择器是独立 Activity，
    // 会被系统按竖屏拉起，横屏播放页 → 竖屏文件页 → 横屏播放页，屏幕来回转两次。
    val dlnaDevices by Playback.dlnaDevices.collectAsStateWithLifecycle()

    fun toggleBackgroundAudio() {
        if (state.backgroundAudio) {
            Playback.setBackgroundAudio(false)
            // 关闭后台音频时把播放界面带回来，不用用户再从桌面点图标
            Playback.requestOpenPlayer()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            com.yaoahos.mypureplayer.MainActivity.requestPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) { granted ->
                if (granted) Playback.setBackgroundAudio(true)
                else seekHint = "需要通知权限才能在后台继续播放"
            }
        } else {
            Playback.setBackgroundAudio(true)
            seekHint = "后台音频已开启，点击通知恢复画面"
        }
    }

    fun enterPictureInPicture() {
        // 保险箱视频禁止小窗：一进小窗，内容就挂在系统桌面之上，
        // 谁路过都能看；而且小窗状态下 FLAG_SECURE 的表现因机型而异，不能赌。
        if (isVaultPlayback) {
            seekHint = "保险箱视频不支持小窗播放"
            return
        }
        // 投屏控制页没有本机视频画面，进小窗只会把投屏控制界面缩在桌面角上
        if (castUiActive) {
            seekHint = "投屏中不支持小窗播放"
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            seekHint = "当前系统版本不支持小窗播放"
            return
        }
        if (state.backgroundAudio) {
            seekHint = "请先关闭后台音频"
            return
        }
        // 进入小窗前先把任务停在播放页，退出小窗时系统会回到这里而不是桌面
        Playback.requestOpenPlayer()
        val ratio = if (state.videoWidth > 0 && state.videoHeight > 0) {
            Rational(state.videoWidth, state.videoHeight)
        } else {
            Rational(16, 9)
        }
        // 用系统 RemoteAction 提供可点击的播放/暂停与全屏按钮；小窗里自绘按钮会被系统拦截为展开。
        // 参数必须在版本判断**之内**构造：RemoteAction / PictureInPictureParams 是 API 26 的类，
        // 在 24/25 上提前构造会直接 NoClassDefFoundError，用户点一下就闪退。
        val entered = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val params = (activity as? com.yaoahos.mypureplayer.MainActivity)?.buildPipParams(ratio)
                    ?: PictureInPictureParams.Builder().setAspectRatio(ratio).build()
                activity?.enterPictureInPictureMode(params) == true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!entered) seekHint = "无法进入小窗播放"
    }

    fun openCast() {
        // 复用正在进行的发现；若已结束则重新搜一轮（打开面板不打断在跑的 8 秒窗口）
        Playback.startDlnaDiscovery()
        showCast = true
    }

    fun switchDecode(hardware: Boolean) {
        if (state.hardwareDecode != hardware) {
            // **不在点击瞬间弹「已切换成功」**（2026-12-14 用户感知统一）。
            // 切换到底成不成，要等解码器真正出首帧（成功）或报错回退（失败）才知道。
            // Playback 统一通过 decodeFallbackNote 弹两种结果文案：
            //   成功「已切换为 X 解码」/ 失败「X 解码切换失败」。
            // 当前文件 748 行那段 LaunchedEffect 会把 decodeFallbackNote 转成顶部卡。
            Playback.toggleHardwareDecode()
        }
    }

    fun cycleScale() {
        Playback.cycleScale()
        seekHint = "画面比例：${Playback.scaleLabel((state.scaleMode + 1) % 3)}"
    }

    fun rotateScreen() {
        // **必须按「当前屏幕方向」切档，不能按 `landscape`**（2026-12-07 修）。
        //
        // `landscape` 是**视频自身的朝向**（见上面的定义：页面版式跟随视频朝向），
        // 竖屏视频它恒为 false。原实现 `if (landscape) 2 else 1` 于是对竖屏视频
        // 永远设成横屏 —— 用户点旋转按钮想转竖屏，结果还是横屏，
        // 再点一次才靠 `rotationMode` 分支翻回竖屏。这就是「第一次旋转不生效」。
        //
        // 用配置里的实际窗口宽高判断：当前竖屏 → 设横屏，当前横屏 → 设竖屏。
        val screenIsLandscape = isWindowLandscape()
        val target = if (screenIsLandscape) 2 else 1
        Playback.setOrientationLock(target)
        seekHint = if (screenIsLandscape) "旋转：竖屏" else "旋转：横屏"
    }

    /** A-B 循环：一次设 A、再次设 B、第三次取消（与 MX 的点击顺序一致） */
    fun toggleAbRepeat() {
        when (Playback.setAbPoint()) {
            Playback.AB_SET_A ->
                seekHint = "已设 A 点 ${Formats.formatDuration(Playback.positionMs.value)}，再次点击设置 B 点"
            Playback.AB_SET_B -> {
                val range = Playback.abRepeat.value
                seekHint = if (range != null) {
                    "A-B 循环 ${Formats.formatDuration(range.first)} - ${Formats.formatDuration(range.second)}"
                } else {
                    "已取消 A-B 循环"
                }
            }
            else -> seekHint = "已取消 A-B 循环"
        }
    }

    /**
     * 控制栏动作的统一入口。
     *
     * 顶栏、底栏、两栏的「更多」面板以及自定义面板都调这一处 —— 动作列表是可配置的，
     * 任何一处漏接都会出现「同一个按钮从这里点有用、从那里点没用」。
     */
    fun performAction(action: PlayerAction) {
        when (action) {
            PlayerAction.CAST -> openCast()
            PlayerAction.AUDIO -> toggleBackgroundAudio()
            PlayerAction.MUTE -> Playback.toggleMute()
            PlayerAction.SUBTITLE -> {
                trackTab = 0
                showTracks = true
            }
            PlayerAction.INFO -> showInfo = true
            PlayerAction.QUEUE -> showQueue = true
            PlayerAction.PLAY_MODE -> showQueuePlayMode = true
            PlayerAction.SPEED -> showSpeed = true
            PlayerAction.PIP -> enterPictureInPicture()
            PlayerAction.DECODE -> showDecode = true
            PlayerAction.SCALE -> cycleScale()
            PlayerAction.AB -> toggleAbRepeat()
            PlayerAction.ROTATE -> rotateScreen()
            PlayerAction.MIRROR -> {
                val next = !state.mirrored
                Playback.setMirrored(next)
                // 画面中央那块浮层是「暂停 / 播放」提示区，镜像提示画在那儿会和它叠成一团；
                // 改走顶部提示条 —— 位置固定、不抢画面中心。切换镜像会重开当前媒体，
                // 「已播放完毕」由 Playback 那边一并压掉，不会连着弹两条。
                com.yaoahos.mypureplayer.ui.components.Notice.info(
                    if (next) "镜像画面：开" else "镜像画面：关",
                )
            }
        }
    }

    /** 按钮是否该亮起强调色（投屏中 / 后台音频 / A-B 已设置 / 已镜像） */
    fun actionActive(action: PlayerAction): Boolean = when (action) {
        PlayerAction.CAST -> castUiActive
        PlayerAction.AUDIO -> state.backgroundAudio
        PlayerAction.MUTE -> state.muted
        PlayerAction.AB -> abRange != null
        PlayerAction.MIRROR -> state.mirrored
        else -> false
    }


    /**
     * 编辑面板的落盘入口：三栏一起写，避免先后到达导致中间态丢条目。
     *
     * 拖动只在草稿上改顺序，松手才走这里 —— 每滑过一行写一次 DataStore 会卡。
     */
    fun saveBarLayout(
        top: List<PlayerAction>,
        bottom: List<PlayerAction>,
        hidden: List<PlayerAction>,
    ) {
        uiScope.launch {
            Graph.settings.setPlayerTopActions(PlayerAction.encode(top))
            Graph.settings.setPlayerBottomActions(PlayerAction.encode(bottom))
            // 「更多」存的是普通逗号串：空串 = 没拖过、按枚举顺序
            Graph.settings.setPlayerHiddenActions(hidden.joinToString(",") { it.key })
        }
    }

    // 进入播放页就预热 DLNA 发现，打开投屏面板时通常已经有设备了
    LaunchedEffect(Unit) {
        Playback.startDlnaDiscovery()
        // 不经过 openPlayer 的入口（通知栏点回、画中画展开）在这里兜一次：
        // 播放器停在 IDLE 就按上次位置重新起播，别让页面停在黑屏上。
        Playback.ensurePlayableOnEnter()
    }

    // 播完自动退出走与手动返回同一条「抓最后一帧 → 滑出」路径。
    // 原来由 AppNav 直接 popBackStack：退出转场里 SurfaceView 不跟随淡出，
    // 画面先变成一块黑底再淡掉，用户看到的就是退出瞬间整屏闪黑。
    val autoExitSignal by Playback.exitPlayerSignal.collectAsStateWithLifecycle()
    LaunchedEffect(autoExitSignal) {
        if (autoExitSignal <= 0) return@LaunchedEffect
        Playback.consumeExitPlayer()
        exitPlayer()
    }

    // 小窗里播放状态/队列位置变化后刷新系统控制条：图标（播放/暂停）与
    // 「上一个/下一个」的置灰都要跟着变，所以把 queueIndex/queueSize 一起作为 key。
    LaunchedEffect(pipActive, state.playing, state.queueIndex, state.queueSize) {
        activity?.let { com.yaoahos.mypureplayer.MainActivity.refreshPipActions(it) }
    }

    // Android 12+ 的系统自动小窗：参数必须在用户离开**之前**写好。
    // 只靠 refreshPipActions（进小窗后才调）时，系统按 Home 读到的仍是默认
    // 参数（autoEnter=false），结果回桌面只暂停、不进小窗。
    // 具体开不开由 syncAutoEnterPip 按「播放页在前台 + 真在播」判断：
    // 播完/暂停/退回列表都会立刻把 autoEnter 关掉，不会再从别的页面误进小窗。
    LaunchedEffect(state.item?.id, state.playing, state.videoWidth, state.videoHeight, pipOnHome, pipActive) {
        com.yaoahos.mypureplayer.MainActivity.syncAutoEnterPip(activity)
    }

    ImmersiveFullScreen()
    KeepScreenOn()
    RestoreBrightnessOnExit()

    // 按视频真实宽高比自动决定横屏 / 竖屏；手动按钮可以覆盖自动结果。
    //
    // 尺寸优先级：解码器报的真实尺寸 > 列表项带的尺寸（本地扫描时就有了）> 默认横屏。
    // 最后这一档很关键：网络视频要等首帧解码才知道尺寸（SMB 常常 1~3 秒），
    // 之前尺寸未知时给 UNSPECIFIED，于是从竖屏列表点进来会先在竖屏转圈，
    // 解码出尺寸后再转成横屏 —— 用户看到的就是「竖屏加载一会才进入横屏」。
    // 方向判定要用「即将播的这一条」，而不是 [state] 里的 item —— 点开视频到真正起播
    // 之间有异步窗口，state 里的 item 还是上一条，按它判方向会先转错一次再转回来。
    val pending by Playback.pendingItem.collectAsStateWithLifecycle()
    // pending 是「点击时记下的目标」，而且不会自动清空：换集后它还停在上一条。
    // 只有 pending 与当前条目是同一条时才用它（那时它带着起播前从文件读到的校正宽高）；
    // 否则以 state 里的当前条目为准。以前无条件 `pending ?: state.item`，换集时会
    // 按上一条的方向先摆一次 —— 用户看到的就是「先进横屏、再转竖屏」。
    val orientationItem = when {
        pending == null -> state.item
        state.item == null -> pending
        pending?.id == state.item?.id -> pending
        else -> state.item
    }
    // 尺寸优先级：当前条目的解码器尺寸 > 条目自身尺寸（本地起播前已按文件旋转角校正）
    // > 媒体库同 id 条目的尺寸 > 0（未知，不猜方向）。
    //
    // 媒体库那一档只能垫底：它是扫描结果，部分 ROM 的 MediaStore.ORIENTATION 缺失或
    // 恒为 0，扫出来仍是编码尺寸（竖屏视频记成 1920×1080）。上一版把媒体库排在
    // 校正值前面，于是「扫描已经修过、仍然先横一下」—— 校正值被旧扫描值盖掉了。
    val liveLocal = orientationItem
        ?.takeIf { it.source == MediaSource.LOCAL }
        ?.let { item -> Graph.local.videos.value.firstOrNull { it.id == item.id } }
    // state 里的尺寸只属于 state.item；两者不是同一条时那是上一条的残留，不能拿来判方向。
    val stateIsCurrent = state.item != null && state.item?.id == orientationItem?.id
    val itemWidth = orientationItem?.width ?: 0
    val itemHeight = orientationItem?.height ?: 0
    val orientedWidth = when {
        stateIsCurrent && state.videoWidth > 0 -> state.videoWidth
        itemWidth > 0 -> itemWidth
        liveLocal != null && liveLocal.width > 0 -> liveLocal.width
        else -> 0
    }
    val orientedHeight = when {
        stateIsCurrent && state.videoHeight > 0 -> state.videoHeight
        itemHeight > 0 -> itemHeight
        liveLocal != null && liveLocal.height > 0 -> liveLocal.height
        else -> 0
    }
    // 这一条已经应用过的「方向类别」：0 未知 / 1 横屏 / 2 竖屏。
    //
    // 进入播放页时，方向会连续被算好几次：列表项带宽高 → 播放器状态落地 → 解码器报真实尺寸
    // → 设置（landscapeFlip / 手动朝向）从 DataStore 回流。同一类别的重复写入在部分 ROM
    // 上会再放一遍旋转动画（值没变也走一次 window 转场），用户看到的就是「转了两次、
    // 中间还有一次方向不对」。所以只有「类别真的变了」才再请求一次。
    // key 用「即将播的这一条」而不是 state.item：点下去到起播之间，state 还停在
    // 上一条，用它做 key 会让记账跟着上一条重置，新一集反而被当成「类别没变」跳过。
    var appliedOrientationClass by remember(orientationItem?.id) { mutableStateOf(-1) }
    // 记录本片最后一次请求的方向：从后台回来时若系统把方向放回竖屏，重新锁回去
    var lastRequestedOrientation by remember(orientationItem?.id) {
        mutableIntStateOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
    }
    LaunchedEffect(
        orientationItem?.id,
        orientedWidth,
        orientedHeight,
        rotationMode,
        pipActive,
        appSettings.landscapeFlip,
        appSettings.followVideoOrientation,
    ) {
        // 小窗由系统决定尺寸，不再改 Activity 方向，否则退出小窗时很容易停在错误朝向
        if (pipActive) return@LaunchedEffect
        // 用户关掉「跟随视频方向自动转屏」：不根据视频宽高比写 requestedOrientation，
        // 保持进入播放页时的方向；下面看门狗与 ON_RESUME 校正也必须一起停，
        // 否则它们会在 1 秒内把方向又锁回去。点旋转按钮产生的 rotationMode 仍照办。
        if (rotationMode == null && !appSettings.followVideoOrientation) {
            lastRequestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            appliedOrientationClass = -1
            // 关闭开关时把之前自动加的锁交还系统，否则画面会停在上一部的横/竖屏上不动
            activity?.let { act ->
                if (act.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            return@LaunchedEffect
        }
        val requested = when (rotationMode) {
            null -> when {
                // 横屏视频是否跟随设备翻转 180°（2026-12-15 修正：设置开了却不生效）。
                //
                // **原来的判断依赖系统自动旋转开关**：
                //   if (landscapeFlip && autoRotate) USER_LANDSCAPE else LANDSCAPE
                // 系统开关关掉时（大量用户常年锁着自动旋转）就永远走 LANDSCAPE ——
                // 强制横屏、画面钉死在一个方向，App 里那个「横屏时允许翻转」开关
                // 开了也完全没反应。用户在 App 内显式开的选项，不该被系统开关否决。
                //
                // 改为 `SENSOR_LANDSCAPE`：它只允许横屏的两个方向（不会翻成竖屏），
                // 并跟随重力在正向/反向之间切换，正是这个开关的含义。
                // 至于「倾斜会被误判成反向」——那是 `FULL_SENSOR` 才会有的问题，
                // SENSOR_LANDSCAPE 限定在横向姿态内，稳定得多。
                // 关掉开关时仍用 LANDSCAPE：钉死正向，躺床上看不会倒过来。
                orientedWidth > orientedHeight -> {
                    if (appSettings.landscapeFlip) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                }
                orientedHeight > orientedWidth -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                // 尺寸未知：**什么都不写**，保持进入时的朝向，等第一帧报出真实尺寸再定。
                //
                // 以前这里按横屏兜底（"库里绝大多数是横屏"），代价是竖屏的网络视频
                // 先被硬掰成横屏、拿到尺寸再掰回来 —— 用户看到的就是"方向不对、转了两次"。
                // 宁可不猜：竖屏点进来就维持竖屏，横屏视频也只是在首帧前多等一瞬，
                // 转的那一次是必须的、且只有一次。
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            // 手动横屏同样尊重「横屏时允许翻转」：用户手动横屏后，躺床上/插着线时
            // 仍应能翻转 180°；关闭该开关时才钉死正向。手动竖屏不参与翻转。
            RotationMode.LANDSCAPE -> if (appSettings.landscapeFlip) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            RotationMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        lastRequestedOrientation = requested
        // 用户仍在播放页、方向刚被重新确认：取消退出时的「交还方向」标记，
        // 让看门狗继续守着这个朝向（换集、旋转按钮都会走到这里）。
        Playback.orientationReleaseRequested = false
        val cls = when {
            orientedWidth <= 0 || orientedHeight <= 0 || orientedWidth == orientedHeight -> 0
            orientedWidth > orientedHeight -> 1
            else -> 2
        }
        // 手动朝向每次都照办（用户明确的意图）；自动朝向只在「类别变了」或
        // 「Activity 上的朝向已经不是我们想要的那个」时才再写一次
        // 未知尺寸又不手动指定：不写 requestedOrientation（UNSPECIFIED 会把方向交回系统，
        // 在锁横屏的设备上等于立刻翻一次），直接等尺寸。
        if (rotationMode == null && cls == 0) return@LaunchedEffect
        // 拿不到 Activity 就**不要记账**：这里以前是先 `appliedOrientationClass = cls`
        // 再取 activity，activity 为空时这一次白算，后面的重组又因为「类别没变」直接 return，
        // 方向就永远停在进页时的样子 —— 用户看到的是「有时候不转屏，横屏视频在竖屏里看」。
        val act = activity ?: return@LaunchedEffect
        // 提前返回只在「这一条视频的目标朝向已经写进 Activity」时成立。
        //
        // 换集时 `cls` 往往和上一集相同（都是横屏视频），但 Activity 此刻可能仍被
        // **上一条的手动朝向**锁着（例如上一集用户点了"锁横屏"、这一集是竖屏）。
        // 只看 `cls == appliedOrientationClass` 会直接 return，Activity 就永远停在
        // 那个横屏上 —— 用户看到的就是「换集后强制横屏、怎么点都不恢复」。
        // 所以必须同时比 `act.requestedOrientation`，它才是"系统那边现在是什么"。
        if (rotationMode == null && cls == appliedOrientationClass &&
            act.requestedOrientation == requested
        ) {
            return@LaunchedEffect
        }
        appliedOrientationClass = cls
        // 值相同就别再写：部分 ROM 对同一个 requestedOrientation 的重复设置
        // 也会重放一次旋转转场
        android.util.Log.i(
            "MPPplay",
            "方向请求 requested=$requested cls=$cls mode=$rotationMode " +
                "cur=${act.requestedOrientation} lock=${state.orientationLock}",
        )
        if (act.requestedOrientation != requested) {
            act.requestedOrientation = requested
        }
    }

    // 从后台/锁屏回来、或 MIUI 在播放中途自行放开方向锁时，都会把横屏视频掰回竖屏。
    // 播放页存活期间每秒校正一次；用户点旋转按钮会先更新 lastRequestedOrientation，
    // 看门狗只认最新值，不会和手动选择打架。
    // 看门狗只在「自动朝向」时守。用户点过旋转按钮（rotationMode != null）之后，
    // 系统那边方向已经是用户要的，再按 lastRequestedOrientation 每秒纠一次
    // 等于把用户的选择当成了错误 —— 表现就是「切了又回弹」。
    //
    // 另外它还必须在**页面销毁时立刻停**：LaunchedEffect 的 while(true) 里 delay 期间
    // 页面被销毁时协程会被取消，但如果这一秒内正好跑过一轮，就会对已经离开播放页的
    // Activity 再写一次横屏 —— 这正是「退出播放页时列表页先横一下」的来源之一。
    LaunchedEffect(activity, pipActive, rotationMode, orientationItem?.id, appSettings.followVideoOrientation) {
        if (rotationMode != null || !appSettings.followVideoOrientation) return@LaunchedEffect
        while (true) {
            delay(1_000L)
            val desired = lastRequestedOrientation
            if (!Playback.playerScreenVisible || pipActive ||
                Playback.orientationReleaseRequested ||
                desired == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            ) continue
            if (activity?.requestedOrientation != desired) {
                activity?.requestedOrientation = desired
            }
        }
    }
    // 从后台/锁屏回来时立刻校正一次，不必等下一秒
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(activity, lifecycleOwner, orientationItem?.id, appSettings.followVideoOrientation) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME &&
                !Playback.orientationReleaseRequested &&
                rotationMode == null &&
                appSettings.followVideoOrientation &&
                Playback.playerScreenVisible &&
                lastRequestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED &&
                activity?.requestedOrientation != lastRequestedOrientation
            ) {
                activity?.requestedOrientation = lastRequestedOrientation
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 标记「播放页正在前台」，并负责离开时收回自动小窗许可。
    // 顺序很重要：先把可见标记置 false，再同步参数，否则 syncAutoEnterPip 读到的还是旧的 true。
    DisposableEffect(Unit) {
        Playback.playerScreenVisible = true
        onDispose {
            Playback.playerScreenVisible = false
            com.yaoahos.mypureplayer.MainActivity.syncAutoEnterPip(activity)
            // 方向**只在 AppNav 的 route 变化里放开**，这里不再重复下发。
            //
            // 两处都写会造成同一件事做两遍，而且时机不同：
            // AppNav 那一步在 route 刚离开播放页时立刻放开（让系统尽早开始转竖，
            // 用户看不到横屏中间态）；这里的 onDispose 却发生在转场进行中，
            // 如果也写一次，就变成"先放开→系统开始转→再写一次同样的值"，
            // 部分 ROM 会因此重放一次旋转 —— 表现为退出时又抖一下。
            //
            // 只保留标记：万一 AppNav 那条路径没走到（比如进程内直接 pop），
            // 看门狗也会因为标记而停手，不会把方向再纠回横屏。
            Playback.orientationReleaseRequested = true
            Playback.stopDlnaDiscovery()
        }
    }

    // 返回键优先级：只要有任何弹层展开，
    // 返回就先关最上层弹层，绝不能直接退出播放页。
    //
    // 这里必须把所有浮层都列进来：右侧面板、短菜单（showBarMore / showDecode /
    // showSpeed）都是自绘的，没有系统返回处理；网络/本地字幕选择器（showNetSubs /
    // showLocalSubs）虽是 Dialog，但把它们一并计入 anyOverlay 后，退出用的
    // BackHandler 才会被禁用，避免出现「弹窗还开着就退出视频」。
    // 竖屏时顶栏「更多」弹出的短菜单尤其容易被漏掉，之前就会直接退出播放。
    val anyOverlay = showInfo || showCast || showDecode || showSpeed || showQueue ||
        showQueuePlayMode || showTracks || showBarMore || showBarEditor ||
        showNetSubs || showLocalSubs
    BackHandler(enabled = anyOverlay) {
        when {
            showQueuePlayMode -> showQueuePlayMode = false
            showNetSubs -> showNetSubs = false
            showLocalSubs -> showLocalSubs = false
            showBarEditor -> showBarEditor = false
            showBarMore -> showBarMore = false
            showInfo -> showInfo = false
            showCast -> {
                showCast = false
                Playback.stopDlnaDiscovery()
            }
            showDecode -> showDecode = false
            showSpeed -> showSpeed = false
            showQueue -> showQueue = false
            showTracks -> showTracks = false
        }
    }
    BackHandler(enabled = !anyOverlay && !locked) {
        exitPlayer()
    }
    // 锁定态不能让返回键直接退出 —— 锁定本来就是为了防误触。
    // 第一次按返回只给提示，3 秒内再次按返回才真正退出。
    // 加 !anyOverlay：它注册在最后，若不排除弹层态，锁定 + 弹层同时存在时
    // 它会抢在关闭弹层之前响应，违背「返回先关弹层」的优先级。
    var lastLockedBackAt by remember { mutableLongStateOf(0L) }
    BackHandler(enabled = locked && !anyOverlay) {
        val now = System.currentTimeMillis()
        if (now - lastLockedBackAt < 3_000L) {
            exitPlayer()
        } else {
            lastLockedBackAt = now
            seekHint = "已锁定：再按一次返回退出播放"
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            // 侧滑 / 手势返回不经过 exitPlayer()，这里统一收尾：
            // 先恢复系统栏，再把播放器打到 IDLE，避免退回列表时先闪一帧首帧暂停画面
            activity?.window?.let { w ->
                WindowCompat.getInsetsController(w, exitView)
                    ?.show(WindowInsetsCompat.Type.systemBars())
            }
            Playback.onScreenLeave()
            Playback.stopAfterExit()
            // 保险箱视频是解密到缓存目录的临时文件，离开播放页就清掉，避免明文残留；
            // 同时把这一条从队列里摘掉，否则再点播放会指向已经删除的临时文件。
            val current = Playback.state.value.item
            if (current?.id?.startsWith("vault:") == true) {
                com.yaoahos.mypureplayer.data.Graph.vault.clearPlayCache()
                current.localPath?.let { Playback.dropDeletedFromQueue(it) }
            }
        }
    }

    LaunchedEffect(controlsVisible, state.playing, locked, controlsTick) {
        // 投屏页内视图自己常驻显示设备名/进度/按钮，不再套普通控制条的自动隐藏，
        // 否则投屏播放时顶栏底栏 4 秒消失、暂停又出现，看起来一闪一闪
        if (controlsVisible && state.playing && !locked && !castUiActive) {
            delay(CONTROLS_AUTO_HIDE_MS)
            controlsVisible = false
        }
    }
    // **播放结束 / 暂停时自动展开控制栏**（2026-12-15 用户要求：
    // 「播完暂停时应该自动展开控制栏而不是隐藏」）。
    //
    // 原来只有「播放中且显示 → 超时隐藏」这一条单向规则：
    // 播完时 `state.playing` 变 false，计时器停了，但控制栏**不会自己回来** ——
    // 它在播放中被自动隐藏过，播完就停在这个隐藏状态，用户看着画面结束却没有任何
    // 可点的控件，必须手动点一下屏幕才唤出。对「播完了」这个需要用户做决定的时刻，
    // 这是最不该隐藏的时候：他要选下一集、要重播、要退出。
    //
    // 所以补一条反向规则：一旦不在播放（播完、暂停、出错），只要没有手动收起，就展开。
    LaunchedEffect(state.playing, state.ended, locked) {
        if (!state.playing && !locked && !modalOpen && !castUiActive) {
            controlsVisible = true
        }
    }

    LaunchedEffect(seekHint) {
        if (seekHint != null) {
            delay(900)
            seekHint = null
        }
    }

    // 单击判定：300ms 内没有第二次抬手才切换控件显隐
    LaunchedEffect(tapToken) {
        if (tapToken == 0) return@LaunchedEffect
        delay(300)
        if (!doubleTapFired) controlsVisible = !controlsVisible
        doubleTapFired = false
    }

    // 全局长按 2× 倍速：静置达到系统长按时长就加速，松手恢复原倍速
    val longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
    LaunchedEffect(pressing, dragging) {
        if (pressing && !dragging && !locked && !castUiActive) {
            delay(longPressMs + 12L)
            if (pressing && !dragging && !castUiActive) {
                rateBeforeHold.floatValue = state.playbackRate
                longHeld = true
                Playback.setRate(2f)
                hud = GestureHud.Speed
            }
        } else if (!pressing && longHeld) {
            Playback.setRate(rateBeforeHold.floatValue)
            longHeld = false
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { rootWindowSize = it }
            .background(Color.Black),
    ) {
        // 画面宿主：**窗口尺寸（含朝向）一变就换一个新宿主**，连 SurfaceView 一起重建。
        //
        // 为什么是"换宿主"而不是"错了再重建"：
        // SurfaceView 的画面是独立硬件图层，SurfaceControl 的矩形与变换只在 Surface
        // 创建那一刻按当时的窗口算出来；之后窗口转了、比例框换了，它都不会跟着改。
        // 而这件事在 View 层根本查不出来（view 的宽高、holder.surfaceFrame 报的都是对的），
        // 所以任何"检测到不对再补救"的做法都只是在猜时机 —— 之前就在起播、转屏、
        // 首帧前、首帧后各补了一次，仍然漏掉最常走的那条路：从竖屏列表点开横屏视频，
        // 页面先在竖屏窗口里把 Surface 建好，系统随后才转屏，画面只剩左半边。
        //
        // 现在改成正向约束：把窗口尺寸当作宿主的 key。窗口一变，旧宿主被摘掉
        // （SurfaceControl 随之销毁），新宿主在新窗口里重新挂上来 —— Surface 必然是按
        // 新窗口创建的，不依赖任何时机判断，也就没有"漏掉的时机"这回事。
        //
        // 进出画中画**不再换宿主**：换宿主会把 PlayerView 从旧的 AndroidView 上摘下来
        // 再挂到新的上面，中间 Surface 被销毁重建，而小窗里没有「首帧回调」再把它点亮 ——
        // 真机上小窗就是一块纯黑、只有标题条。宿主保持不动，窗口尺寸变化由
        // [Playback] 的 attachedLayoutListener 负责重建内层 SurfaceControl。
        val hostKey = "player"
        key(hostKey) {
            AndroidView(
                factory = { ctx ->
                    FrameLayout(ctx).also { Playback.attach(it) }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { host -> Playback.detach(host) },
            )
        }

        // 退出时用抓到的最后一帧顶替画面层：位图是普通图层，整页缩放/淡出都能带动它，
        // 而 SurfaceView 不跟随这些变换。
        //
        // 必须是 Fit 不能是 FillBounds：抓到的是**画面层自己的尺寸**（比例框把 SurfaceView
        // 裁成了视频比例，四周黑边不在位图里），而这里铺的是整页。FillBounds 会把
        // 16:9 的位图硬拉成整页比例 —— 横屏返回时窗口正在转竖屏，那一下就把画面
        // 拉长了，用户原话「横屏播放返回时画面会拉长一下」。Fit 保持视频比例居中，
        // 和播放时比例框的摆法一致。
        exitSnapshot?.let { snapshot ->
            Image(
                bitmap = snapshot.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        }
        // ---------------------------------------------------------------- 手势层
        // 与系统侧滑返回分区共存：左右屏幕边缘各 48dp 是系统返回手势的起手区，
        // 横滑从这里起手一律让给系统（下面 pointerInput 里主动放弃）；
        // 中间区域起手的横滑才是快进快退。两者生效区不重叠，因此不需要
        // systemGestureExclusion 去排除系统手势——那等于把侧滑返回砍掉。
        // 参照 MX Player：左半屏上下滑调亮度、右半屏上下滑调音量、横向滑动快进快退、
        // 长按临时 2 倍速、双击左右两侧快退/快进 10 秒、双击中间暂停/继续。
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(locked || castUiActive) {
                    awaitEachGesture {
                        // 投屏中由 CastingView 接管整块屏幕（进度拖动、±10s、断开），
                        // 底层手势层不再响应，避免双击/横滑同时改投屏进度
                        if (castUiActive) return@awaitEachGesture
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // 长按判定交给独立的 LaunchedEffect：手指完全不动时不会有后续指针事件，
                        // 若把超时判断写在事件循环里，静置长按永远触发不了。
                        pressing = true
                        val width = size.width.toFloat()
                        val height = size.height.toFloat()
                        // 双击分区：左右各 1/4、中间 1/2；长按不分区，全局统一 2× 倍速
                        pressZone = when {
                            down.position.x < width / 4f -> 0
                            down.position.x > width * 3f / 4f -> 2
                            else -> 1
                        }
                        // 系统侧滑返回的起手区：左右边缘各 64dp（比常见判定带略宽，
                        // 确保 MIUI 等 ROM 的边缘横滑不会既返回又 seek）。
                        // 从这里起手的横滑让给系统；竖滑（亮度/音量）系统不接管，照常生效。
                        val backEdgePx = 64.dp.toPx()
                        val startX = down.position.x
                        val startY = down.position.y
                        // 本次手势已让位给系统返回：抬手时不能再判单击/双击。
                        var handedToSystem = false
                        // 本次手势中途变成双指：交给缩放层，且不能再判点击、不能提交 seek
                        var handedToZoom = false

                        // 0 未定性 / 1 亮度 / 2 音量 / 3 快进快退
                        var mode = 0
                        var baseDy = 0f
                        var baseBrightness = 0f
                        var baseVolume = 0
                        var maxVolume = 1
                        // 手势开始时已经生效的软件增强（0..2）以及本次滑动最终的增强值
                        var baseBoost = 0f
                        var appliedBoost = 0f
                        var basePosition = 0L
                        var seekTarget = 0L
                        var seekValid = false

                        while (true) {
                            val event = awaitPointerEvent()
                            // 第二根手指按下 = 双指缩放。本层立刻退出且不提交任何结果，
                            // 否则会一边缩放一边把进度跳到别处。
                            if (event.changes.size > 1) {
                                handedToZoom = true
                                seekValid = false
                                break
                            }
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                break
                            }
                            val dx = change.position.x - startX
                            val dy = change.position.y - startY

                            if (mode == 0) {
                                val slop = viewConfiguration.touchSlop
                                if (locked) {
                                    // 锁屏后只有单击有效果，避免误触改亮度/进度
                                    if (abs(dx) > slop * 2 || abs(dy) > slop * 2) {
                                        change.consume()
                                    }
                                } else if (abs(dx) > slop || abs(dy) > slop) {
                                    // 边缘起手的横滑让给系统侧滑返回：本层不消费、不判定，
                                    // 系统收到完整的手势序列才能完成返回。中间区域才判快进快退。
                                    if (abs(dx) >= abs(dy) &&
                                        (startX < backEdgePx || startX > width - backEdgePx)
                                    ) {
                                        handedToSystem = true
                                        break
                                    }
                                    dragging = true
                                    mode = when {
                                        abs(dx) >= abs(dy) -> 3
                                        startX < width * 0.42f -> 1
                                        startX > width * 0.58f -> 2
                                        else -> 0
                                    }
                                    baseDy = dy
                                    when (mode) {
                                        1 -> baseBrightness = activity.currentBrightness()
                                        2 -> {
                                            maxVolume = (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15)
                                                .coerceAtLeast(1)
                                            baseVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                                            // 直接读播放器当前快照而不是捕获的 appSettings：
                                            // pointerInput 只在 locked 变化时重建，闭包里的 appSettings 会过期
                                            baseBoost = Playback.effectiveVolumeBoost()
                                            appliedBoost = baseBoost
                                        }

                                        3 -> basePosition = Playback.positionMs.value
                                    }
                                    change.consume()
                                }
                            }

                            if (mode != 0) {
                                change.consume()
                                when (mode) {
                                    1 -> {
                                        val delta = (baseDy - dy) / height
                                        val value = (baseBrightness + delta).coerceIn(BRIGHTNESS_MIN, 1f)
                                        activity.applyBrightness(value)
                                        hud = GestureHud.Brightness((value * 100).roundToInt())
                                    }

                                    2 -> {
                                        // 一条手势接两段：系统媒体音量（占屏高 55%）+ 软件增强
                                        // （45% 对应 0..200%），上滑先补音量再补增强，下滑相反。
                                        // 用 [volumeGestureLevel] 从 (起手音量, 起手增强) 连续推进，
                                        // 不用「单一 progress 反解两段」—— 硬件音量键把系统音量降下来后
                                        // 起手可能出现「音量未满但增强 >0」，单一 progress 会在第一帧跳变。
                                        val travel = (baseDy - dy) / height
                                        // 静音是播放器音量 0，系统音量手势照常改 STREAM_MUSIC 却听不到；
                                        // 往上调音量即表示想出声，顺手解除静音，避免「数字在动但没声」。
                                        if (travel > 0f && Playback.state.value.muted) {
                                            Playback.setMuted(false)
                                        }
                                        val level = volumeGestureLevel(baseVolume, maxVolume, baseBoost, travel)
                                        runCatching {
                                            audioManager?.setStreamVolume(
                                                AudioManager.STREAM_MUSIC, level.volume, 0,
                                            )
                                        }
                                        Playback.previewVolumeBoost(level.boost)
                                        appliedBoost = level.boost
                                        hud = GestureHud.Volume(
                                            (level.volume * 100f / maxVolume).roundToInt(),
                                            (level.boost * 100).roundToInt(),
                                        )
                                    }

                                    3 -> {
                                        val duration = Playback.state.value.durationMs
                                        if (duration > 0L) {
                                            // 手感固定：横向滑满整屏 = 120 秒。
                                            // 若按「整屏 = 全片时长」换算，两小时的片子滑一点就跳十几分钟，
                                            // 数字乱跳、跟手感很差。
                                            val deltaMs = (dx / width * SEEK_SPAN_MS).toLong()
                                            seekTarget = (basePosition + deltaMs).coerceIn(0L, duration)
                                            seekValid = true
                                            hud = GestureHud.Seek(seekTarget, deltaMs, duration)
                                        }
                                    }
                                }
                            }
                        }

                        // 抬手
                        pressing = false
                        dragging = false
                        if (mode == 3 && seekValid) {
                            Playback.seekTo(seekTarget)
                        }
                        // 增强值按当前目录保存（拖动中已经实时应用），不写全局设置；
                        // 设置页的全局播放设置保持默认，不影响其它目录
                        if (mode == 2) {
                            Playback.setSessionVolumeBoost(appliedBoost)
                        }

                        if (!handedToSystem && !handedToZoom && mode == 0 && !longHeld && !locked) {
                            val now = SystemClock.uptimeMillis()
                            if (now - lastTapAt[0] in 1..300) {
                                lastTapAt[0] = 0
                                doubleTapFired = true
                                // 三分区双击（与 MX Player / VLC 一致）：左 −10s、右 +10s、中暂停/继续
                                when (pressZone) {
                                    0, 2 -> {
                                        val delta = if (pressZone == 2) 10_000L else -10_000L
                                        val duration = Playback.state.value.durationMs
                                        val target = (Playback.positionMs.value + delta)
                                            .coerceIn(0L, duration.coerceAtLeast(0L))
                                        Playback.seekTo(target)
                                        hud = GestureHud.Seek(target, delta, duration)
                                    }
                                    else -> Playback.togglePlay()
                                }
                            } else {
                                lastTapAt[0] = now
                                tapToken++
                            }
                        }
                    }
                }
                // 双指缩放 / 平移画面。
                //
                // 单指手势层在多指时已经主动退出，这一层只处理两指及以上，
                // 两者不会同时改状态。缩放直接写到 PlayerView 的 scale/translation：
                // SurfaceView 不跟 Compose 图层变换，但会跟 View 自身的变换
                // （ViewRootImpl 会把它同步到 SurfaceControl）。
                .pointerInput(locked || castUiActive) {
                    if (locked || castUiActive) return@pointerInput
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        while (true) {
                            val event = awaitPointerEvent()
                            if (!event.changes.any { it.pressed }) break
                            if (event.changes.size < 2) continue
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val scale = (zoomState[0] * zoomChange).coerceIn(1f, 3f)
                            // 放大后画面才有可平移的余量；1 倍时不留偏移，避免露出黑边
                            val maxX = size.width * (scale - 1f) / 2f
                            val maxY = size.height * (scale - 1f) / 2f
                            val dx = if (scale <= 1.001f) 0f else (zoomState[1] + panChange.x).coerceIn(-maxX, maxX)
                            val dy = if (scale <= 1.001f) 0f else (zoomState[2] + panChange.y).coerceIn(-maxY, maxY)
                            if (scale != zoomState[0] || dx != zoomState[1] || dy != zoomState[2]) {
                                zoomState[0] = scale
                                zoomState[1] = dx
                                zoomState[2] = dy
                                Playback.applyUserTransform(scale, dx, dy)
                            }
                            event.changes.forEach { it.consume() }
                        }
                        // 松手时几乎回到原大小就吸附复位：停在 1.03 倍会裁掉一圈边，
                        // 用户看着"没放大"却少了内容，还找不回原因。
                        if (zoomState[0] > 1f && zoomState[0] <= 1.06f) {
                            zoomState[0] = 1f
                            zoomState[1] = 0f
                            zoomState[2] = 0f
                            Playback.resetUserTransform()
                        }
                    }
                },
        )

        // 投屏中（VLC / BubbleUPnP 的成熟做法）：不退出播放页、不加全局控制条，
        // 画面层直接换成投屏状态与遥控界面，播放/进度/断开都转发给电视。
        if (castUiActive) {
            val castPosition by Playback.positionMs.collectAsStateWithLifecycle()
            val connecting = state.castConnecting.isNotBlank()
            CastingView(
                deviceName = state.rendererName.ifBlank { state.castConnecting },
                title = shownItem?.title ?: "未在播放",
                connecting = connecting,
                playing = state.playing,
                positionMs = castPosition,
                durationMs = state.durationMs,
                onTogglePlay = { Playback.togglePlay() },
                onSeek = { Playback.seekTo(it) },
                onSeekBy = { Playback.seekBy(it) },
                onBack = { exitPlayer() },
                onDisconnect = {
                    // 从电视当前进度切回本机，而不是退回投屏前的旧位置；连接中则是取消连接
                    Playback.switchToLocalPlayback()
                },
            )
        }

        // 起播/缓冲等待层：任何需要用户等待的时刻都要有明确提示。
        // preparing 覆盖「点击 → setMediaItem 的 IDLE 空档 → prepare → 首帧」整个等待期，
        // buffering 覆盖播放中的重新缓冲（seek、网络抖动），两者任一为真都显示。
        //
        // 但**不是立刻显示**，也不能所有来源用一个阈值：
        // 本地视频从磁盘读，正式包首帧实测 240~320ms；网络视频要建连、读 moov、等首包，
        // 慢一个数量级。统一 350ms 的结果是本地「每次都闪一下圈」，统一 800ms 又让网络片
        // 等半天没有提示。这里按来源分档：本地 800ms（正常秒开全程看不到圈），
        // 网络 300ms（真在等就尽快给提示）。
        val waiting = (state.preparing || state.buffering) && state.error == null
        val spinnerDelayMs = if (state.item?.source == MediaSource.LOCAL) 800L else 300L
        var spinnerVisible by remember { mutableStateOf(false) }
        // 圈是什么时候画出来的。撤圈时用它判断"是否短到需要补足 320ms"。
        var spinnerShownAt by remember { mutableStateOf(0L) }
        LaunchedEffect(waiting, spinnerDelayMs) {
            if (waiting) {
                delay(spinnerDelayMs)
                spinnerVisible = true
                spinnerShownAt = SystemClock.elapsedRealtime()
            } else {
                // 已经画出来的圈至少留 320ms：等了 820ms 只闪 40ms 的圈，
                // 比不显示更像「画面抽了一下」。
                //
                // 但**只在它确实还"新鲜"时才留**。首帧一到就该撤圈，用户这时候
                // 已经能看见画面了；以前不管画了多久都再等 320ms，抓到的那一帧
                // 正是「恐龙在动、圈还压在中央」—— 用户说的「已经在播，圈还在转」。
                if (spinnerVisible) {
                    val shownFor = SystemClock.elapsedRealtime() - spinnerShownAt
                    if (shownFor < SPINNER_MIN_VISIBLE_MS) delay(SPINNER_MIN_VISIBLE_MS - shownFor)
                }
                spinnerVisible = false
            }
        }
        // 只保留一个加载圈：不再叠封面遮罩、圆底和「正在加载…」文字——
        // 黑色蒙版在画面上很突兀，文字与图标表达的是同一件事，重复且抢画面。
        // 快进/快退提示条本身就代表「正在等这个位置出画面」，此时再叠一个加载圈
        // 等于同一个等待说了两遍，而且两个浮层都在画面中央偏下，看起来像叠在一起。
        // derivedStateOf：只在「是不是快进浮层」翻转时重组，拖动过程中 hud 每帧变化不会拖着整页重画
        val seekingHud by remember { derivedStateOf { hudState.value is GestureHud.Seek } }
        // 暂停态的中央播放键：明确告诉用户"现在是暂停"，点一下继续。
        // 只在静止、可交互时显示；加载圈、错误、手势提示、面板都不和它抢画面中央。
        // key 上 castUiActive：derivedStateOf 闭包只记布尔值，不读快照状态；
        // 不重建的话投屏时仍沿用「投屏前」的 false，电视一暂停就冒出本机的大三角播放键
        val centerPlayVisible by remember(castUiActive) {
            derivedStateOf {
                !state.playing &&
                    !castUiActive &&
                    state.error == null &&
                    !state.preparing &&
                    !state.buffering &&
                    !seekingHud &&
                    hudState.value == null &&
                    controlsVisible &&
                    !locked &&
                    !pipActive &&
                    !modalOpen
            }
        }
        AnimatedVisibility(
            visible = spinnerVisible && state.error == null && !seekingHud && !castUiActive,
            enter = fadeIn(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeIn),
            exit = fadeOut(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeOut),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                // 只留加载圈本身：白色弧线 + 一圈很淡的轨道。
                // 有轨道才一眼看出这是「转圈」而不是画面上的残影；
                // 背景保持完全透明，不再盖黑底蒙版。
                CircularProgressIndicator(
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.16f),
                    strokeWidth = 4.dp,
                    modifier = Modifier.size(56.dp),
                )
            }
        }

        // 面板/对话框打开时，页面中央被整个盖住，画在这儿的提示用户根本看不见。
        // 这种情况下提示交给浮层内部显示（例如信息面板里「已复制到剪贴板」），这里不再画。
        if (!modalOpen) {
            seekHint?.let { hint ->
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(18.dp))
                        .padding(horizontal = 22.dp, vertical = 14.dp),
                ) {
                    Text(hint, color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        GestureHudView(hudState)

        // 拖动进度条时的画面预览：贴在控制条上方，不挤压控制条本身的高度。
        // 只在拖动期间存在，松手立刻消失；网络视频没有可抽的本地帧，退回列表封面。
        val previewDuration = state.durationMs.takeIf { it > 0L }
            ?: state.item?.let { com.yaoahos.mypureplayer.media.Thumbnails.displayDuration(it) }
            ?: 0L
        val scrubFraction = scrubbing
        if (scrubFraction != null && previewDuration > 0L && !pipActive) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (landscape) 104.dp else 152.dp),
            ) {
                SeekPreviewCard(
                    item = state.item,
                    positionMs = (scrubFraction.coerceIn(0f, 1f) * previewDuration).toLong(),
                    durationMs = previewDuration,
                )
            }
        }

        AnimatedVisibility(
            visible = centerPlayVisible,
            enter = fadeIn(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeIn),
            exit = fadeOut(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeOut),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                PlayerIconButton(
                    onClick = { Playback.togglePlay() },
                    modifier = Modifier
                        .size(72.dp)
                        .background(Color.Black.copy(alpha = 0.42f), CircleShape),
                ) {
                    Icon(
                        Icons.Rounded.PlayArrow,
                        contentDescription = "继续播放",
                        tint = Color.White,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
        }

        state.error?.let { message ->
            // 错误卡背景与播放页操作弹窗同一套玻璃材质（panelBrush + panelSheen +
            // 上下高光描边），不再是另一块不透明黑底。播放页玻璃永远是深色底，
            // 主题浅色模式下的 error（#BA1A1A）压在深底上偏暗，统一按深底可读亮度提亮。
            val glass = playerGlass()
            val errorColor = readableErrorOnDarkGlass(MaterialTheme.colorScheme.error)
            val errorShape = RoundedCornerShape(26.dp)
            Column(
                Modifier
                    .align(Alignment.Center)
                    .padding(32.dp)
                    .background(glass.panelBrush, errorShape)
                    .background(glass.panelSheen, errorShape)
                    .border(
                        1.dp,
                        Brush.verticalGradient(listOf(glass.edgeTop, glass.edgeBottom)),
                        errorShape,
                    )
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    message,
                    color = errorColor,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                // 「重试」对投屏失败是重试投屏（同一设备、当前进度），不是切回本机播放；
                // 切换设备由顶栏投屏按钮负责，提示卡里不另放按钮。
                // 文案统一「重试」，字号与上方提示一致（titleMedium）。
                Box(
                    Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .glassPressable(radius = 10.dp, fillOverride = PlayerPressFill) {
                            Playback.retryCastOrPlay()
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "重试",
                        color = errorColor,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // 小窗的控制按钮由系统 RemoteAction 提供（播放/暂停 + 全屏），
        // 这里不再自绘 —— PiP 窗口会拦截触摸当作「展开」，自绘按钮点不到。

        // 锁定按钮固定在右侧中间；锁定后同一个位置变成解锁，其余控件全部隐藏
        // 面板打开时锁定按钮也收起：它是控制条的一部分，留着会浮在玻璃面板里
        if (!locked && controlsVisible && !pipActive && !modalOpen && !castUiActive) {
            PlayerIconButton(
                onClick = {
                    locked = true
                    controlsVisible = false
                    seekHint = "控制已锁定，点击右侧按钮解锁"
                },
                // 不加圆形底：用户明确要求锁定按钮不要带「圆圈阴影」，与顶栏图标保持一致
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 10.dp)
                    .size(48.dp),
            ) {
                Icon(Icons.Rounded.LockOpen, contentDescription = "锁定屏幕", tint = Color.White)
            }
        }
        if (locked) {
            PlayerIconButton(
                onClick = { locked = false; controlsVisible = true },
                // 不加圆形底：用户明确要求锁定按钮不要带「圆圈阴影」，与顶栏图标保持一致
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 10.dp)
                    .size(48.dp),
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = "解锁控制", tint = Color.White)
            }
        }

        // ---------------------------------------------------------------- 顶部栏
        // 顶栏贴屏幕边缘，不跟随系统栏做避让 —— 与 MX Player 同一取舍。
        // 原因：播放页由 ImmersiveFullScreen() 隐藏了 systemBars，隐藏态的 statusBars inset
        // 恒为 0（真实高度要 getInsetsIgnoringVisibility 才有），跟着它算 padding 永远是 0；
        // 而手势唤出的临时系统栏按设计就不改变布局，所以「下拉时让位」这个信号根本不存在。
        // 状态栏短暂出现时由顶栏的渐变背景垫着，遮挡只发生在用户主动唤出系统 UI 的那一刻。
        // 不要再用 statusBarsPadding() / 定时器 + animateDpAsState 去「跟随」，那只会
        // 在入场首帧（系统栏尚未隐藏）把顶栏压下来再弹回去，也就是之前那个「跳一下」。
        // 面板打开时连同控制条一起淡出：面板贴右上左下三边，控制条的图标会透过玻璃
        // 隐约浮在面板里，看起来像脏点。面板关掉后控制条自动回来。
        AnimatedVisibility(
            visible = controlsVisible && !locked && !pipActive && !modalOpen &&
                !castUiActive,
            enter = fadeIn(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeIn),
            exit = fadeOut(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeOut),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            // 顶栏：返回 + 标题 + 本栏动作 + 「更多」。
            // 「更多」是全页唯一的溢出入口：下栏被宽度挤出去的动作也在这里出现，
            // 所以它必须始终可见，没有收起项时它同时是「编辑控制栏」的入口。
            BoxWithConstraints(
                Modifier
                    .fillMaxWidth()
                    .controlBarTouch { controlsTick++ }
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                    // 直接贴顶：沉浸式下状态栏已经隐藏，挖孔也不参与布局。
                    .padding(horizontal = BarSideInset, vertical = 6.dp),
            ) {
                val topActions = remember(appSettings.playerTopActions, portraitDefault) {
                    PlayerAction.parse(appSettings.playerTopActions, BarSlot.TOP, portraitDefault)
                }
                // 返回键、标题、每个动作、「更多」各占一格；标题至少留 84dp 不参与分配。
                // 间距与排布里的 2dp horizontalArrangement 对齐，否则最后一位会被挤出屏幕
                val fit = ((maxWidth - BarActionSize * 2 - 84.dp) / (BarActionSize + 2.dp))
                    .toInt().coerceAtLeast(0)
                // 竖屏：两栏**可见按钮总数**对齐（见 portraitBarCap）。
                // 顶栏这一行除了动作还要摆「更多」，所以动作只能放 cap-1 个 ——
                // 加上「更多」正好等于底栏的 cap 个。上一版把动作数直接拉平，
                // 结果顶栏视觉上永远比底栏多一个「更多」，还把底栏动作砍掉一个，
                // 用户明确说了「不要去除底部按钮」。
                // 横屏两栏都宽裕，按各自实际宽度。
                val cap = if (portraitDefault) {
                    minOf(fit, (portraitBarCap - 1).coerceAtLeast(0))
                } else {
                    fit
                }
                // **竖屏唯一的一处特殊处理**：把字幕与音轨从平铺里摘掉，让它落进「更多」。
                // 除此之外一律按原始逻辑走 —— 顺序原样保留
                // （2026-12-15 用户明确：只让隐藏顶栏字幕，其它不用动）。
                val list = if (portraitDefault) {
                    topActions.filter { it != PlayerAction.SUBTITLE }
                } else {
                    topActions
                }
                val visibleActions = list.take(cap)
                // 同值写入会被 Snapshot 跳过，不会引起额外重组
                SideEffect { shownTopActions = visibleActions }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayerIconButton(
                        onClick = { exitPlayer() },
                        modifier = Modifier.size(BarActionSize),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White,
                            modifier = Modifier.size(BarActionIcon),
                        )
                    }
                    // 标题下方原本还有一行「文件夹 · 1/3 · 字幕：xxx」，信息密度过高且
                    // 与右上角按钮抢空间，这里只保留文件名本身。
                    Column(Modifier.weight(1f)) {
                        Text(
                            // 用 shownItem：换片窗口内保持上一条的标题，等首帧出来再换
                            // （理由见 shownItem 的声明处）
                            shownItem?.title ?: "未在播放",
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        visibleActions.forEach { action ->
                            PlayerActionButton(
                                action = action,
                                state = state,
                                active = actionActive(action),
                                onClick = { performAction(action) },
                            )
                        }
                        // 名称与图标回到最初的三点「更多」：上下折叠箭头是上一版为区分
                        // 上栏/下栏两处「更多」才加的，现在只剩一处，没有区分的必要了。
                        PlayerIconButton(
                            onClick = { showBarMore = true },
                            modifier = Modifier.size(BarActionSize),
                        ) {
                            Icon(
                                Icons.Rounded.MoreVert,
                                contentDescription = "更多",
                                tint = Color.White,
                                modifier = Modifier.size(BarActionIcon),
                            )
                        }
                    }
                }
            }
        }

        // ---------------------------------------------------------------- 底部控制条
        AnimatedVisibility(
            visible = controlsVisible && !locked && !pipActive && !modalOpen &&
                !castUiActive,
            enter = fadeIn(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeIn),
            exit = fadeOut(animationSpec = com.yaoahos.mypureplayer.ui.PageMotion.PlayerControlFadeOut),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            // 时长三路兜底：内核已解析 → 列表项自带 → 抽帧时落盘的缓存。
            // 网络视频起播时内核还没解析出容器长度（SMB 首包要等），后面两路能先把
            // 总时长填上，用户就不会在"正在加载"的那几秒里一直看到 --:--。
            //
            // durationMs 用 shownDuration（跟随画面就绪切换）：换集时若立刻换成新片的
            // 长度，分母变了、分子还是旧片的位置，进度条会先跳一下再回来。
            val duration = shownDuration.takeIf { it > 0L }
                ?: shownItem?.let { com.yaoahos.mypureplayer.media.Thumbnails.displayDuration(it) }
                ?: 0L
            val durationReady = duration > 0L
            val glass = playerGlass()
            // 横竖屏统一用透明渐变溶进画面：竖屏原来那一块带圆角的实色玻璃底
            // （panel 0.55 → panelSolid 0.94）会在画面下方形成一条明显的阴影带，
            // 用户反馈「什么时候加了阴影区域，应该跟横屏一样透明的」。
            // 两支控制条用同一套背景，只按朝向微调渐变末端浓度：竖屏控制条更高、
            // 按钮更多，末端略深一点保证文字可读，但不再是一块不透明的实心面板。
            // 顺带去掉 .clip：玻璃面板/卡片禁止用 clip 做圆角（每个节点一个离屏
            // RenderNode，实测约 7ms/层），透明渐变本来就不需要圆角。
            val bottomBackground = Modifier.background(
                Brush.verticalGradient(
                    listOf(
                        Color.Transparent,
                        Color.Black.copy(alpha = if (barLandscape) 0.80f else 0.72f),
                    ),
                ),
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .controlBarTouch { controlsTick++ }
                    .then(bottomBackground)
                    // **不用 navigationBarsPadding**：播放页是沉浸全屏，进入的那一刻
                    // 系统栏刚从"可见"切成"隐藏"，inset 会从导航栏高度跳到 0，
                    // 于是控制条整体下沉一截 —— 用户看到的就是「底部进度条会下沉一下」。
                    // 这里改成固定安全底距，位置一次算定，不随系统栏显隐跳动。
                    //
                    // **左右内缩拆到各自的行走**（2026-12-15 用户要求）：
                    // 时间/进度这一行要贴到屏幕边缘，按钮行要留住 8dp 与顶栏对齐，
                    // 两行诉求不同，不能再共用一个 padding。
                    .padding(
                        // 顶部内边距 8dp：整行（时间 + 轨道 + 圆点）一起下移，
                        // 这是「进度条往下一点」的实现方式 —— 只动内部对齐会让
                        // 轨道和圆点错开（上一版就是这么坏的），整行下移则保持整体。
                        top = 8.dp,
                        // 控制条贴到屏幕底边（2026-12-15 用户反馈「离底部还有空隙」）。
                        // 按钮本身在 56dp 行内垂直居中，最下缘仍留一截可点区域，
                        // 不会把触摸目标直接压在手势条上。
                        bottom = 0.dp,
                    ),
            ) {
            // 时间 + 进度条单独成子组合：200ms 的进度更新只重组这一行，
            // 不再带动整个 PlayerScreen（SurfaceView 层、手势层、顶栏、弹窗等）
            PlayerTimeRow(
                playbackPosition = playbackPosition,
                switching = switching,
                frozenPosition = frozenPosition,
                scrubbingState = scrubbingState,
                duration = duration,
                durationReady = durationReady,
                barLandscape = barLandscape,
                showRemaining = showRemaining,
                onToggleRemaining = { showRemaining = !showRemaining },
                accent = glass.accent,
            )

                // ------------------------------------------------ 播放控制 + 工具
                // 行高从 56dp 收到 52dp（2026-12-15 用户反馈「进度条与底部控制栏之间
                // 留白太多」）：按钮本身是 48/52dp，56dp 行在上下又各多出 2~4dp，
                // 叠加进度条行原先 44dp 的余量就是一大段空。52dp 时与最高的播放键齐平，
                // 按钮仍完整可点，整条控制栏也贴近屏幕底边。
                //
                // **结构已还原为改动前的原始设计**（2026-12-15 用户明确要求）：
                // 竖屏播放组靠左（与顶栏返回键、标题同一起点），横屏播放组居中；
                // 工具组贴右端，右端留 BarSideInset，与顶栏「更多」右端严格对齐 ——
                // 上一版自作主张改成「居中 + 左右两段分包」是错的，已撤回。
                //
                // 右端内缩必须显式加在这一行：控制栏外层已经去掉了左右 padding
                // （时间行要贴屏幕边缘），不加就贴到物理右边缘，横屏时最右侧
                // 那块就成了「凭空多出来的空白」且与顶栏错位。
                BoxWithConstraints(
                    Modifier.fillMaxWidth().padding(end = BarSideInset, start = BarSideInset),
                ) {
                    val narrow = maxWidth < 500.dp
                    // Box 内部拿不到 BoxWithConstraints 的隐式接收者，先在这里取好
                    val barWidth = maxWidth
                    Box(Modifier.fillMaxWidth().height(56.dp)) {
                        Row(
                            // 横屏居中、竖屏左起：横屏左右原本各有一组工具，播放控制落在正中
                            // 读起来最稳；竖屏控制条窄，居中会和右侧工具挤在一起，仍靠左。
                            Modifier.align(if (barLandscape) Alignment.Center else Alignment.CenterStart),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 随机模式按实际走过的历史判断「上一个」，顺序模式才按队列下标
                            val hasPrevious = if (state.playMode == PlayModes.SHUFFLE) {
                                state.shuffleHasPrevious
                            } else {
                                state.queueIndex > 0
                            }
                            PlayerIconButton(
                                onClick = { Playback.previous() },
                                enabled = hasPrevious,
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.SkipPrevious,
                                    contentDescription = "上一个",
                                    tint = if (hasPrevious) Color.White else Color.White.copy(alpha = 0.32f),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            PlayerIconButton(
                                onClick = { Playback.togglePlay() },
                                modifier = Modifier
                                    .padding(horizontal = 4.dp)
                                    .size(if (narrow) 48.dp else 52.dp),
                            ) {
                                Icon(
                                    imageVector = if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (state.playing) "暂停" else "播放",
                                    tint = Color.White,
                                    modifier = Modifier.size(if (narrow) 28.dp else 30.dp),
                                )
                            }
                            // 随机模式按「本轮还剩多少集」判断，最后一集播完后按钮置灰；
                            // 其余模式仍按队列顺序判断，末尾不提供空转的下一集按钮
                            val hasNext = if (state.playMode == PlayModes.SHUFFLE) {
                                state.shuffleHasNext
                            } else {
                                state.queueIndex >= 0 && state.queueIndex < state.queueSize - 1
                            }
                            PlayerIconButton(
                                onClick = { Playback.next() },
                                enabled = hasNext,
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.SkipNext,
                                    contentDescription = "下一个",
                                    tint = if (hasNext) Color.White else Color.White.copy(alpha = 0.32f),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }

                        // 右下角工具：与顶栏同一套按钮尺寸，也同一套「可配置 + 按宽度自动收起」。
                        // 下栏不再有自己的「更多」：被挤出去的动作统一进上栏那个「更多」。
                        val bottomActions = remember(appSettings.playerBottomActions, portraitDefault) {
                            PlayerAction.parse(appSettings.playerBottomActions, BarSlot.BOTTOM, portraitDefault)
                        }
                        // 播放组**实际**占用（2026-12-15 修正：以前只扣 156dp，漏算了播放键
                        // 自身的 horizontal padding(4dp)×2）。
                        // 上一个 48 + 间距 4 + 播放键(48/52 + padding 8) + 间距 4 + 下一个 48。
                        val playGroupReal = 48.dp + 4.dp +
                            (if (narrow) 48.dp else 52.dp) + 8.dp + 4.dp + 48.dp
                        // **避让策略**（2026-12-15 用户明确要求，之前根本没做避让）：
                        // 工具按钮先占播放组右侧；右侧排满后**继续往左排**，
                        // 用上播放组左侧那一段（竖屏播放组贴左，左段为 0；横屏居中，左右都有）；
                        // 两侧都排满才把剩下的送进顶栏「更多」。
                        // 这样按钮再多也不会压到播放组，而是「先向左让，再进更多」。
                        val rightSpace = (if (barLandscape) {
                            // 横屏：播放组居中，右段 = 半宽 - 半个播放组
                            (barWidth - playGroupReal) / 2f
                        } else {
                            // 竖屏：播放组贴左，右段 = 全宽 - 播放组
                            barWidth - playGroupReal
                        }).coerceAtLeast(0.dp)
                        val leftSpace = (if (barLandscape) {
                            (barWidth - playGroupReal) / 2f
                        } else {
                            0.dp
                        }).coerceAtLeast(0.dp)
                        // 两段各能放几个（各留 8dp 与播放组隔开，避免视觉上贴在一起）
                        val rightSlots = ((rightSpace - 8.dp) / (BarActionSize + 2.dp))
                            .toInt().coerceAtLeast(0)
                        val leftSlots = ((leftSpace - 8.dp) / (BarActionSize + 2.dp))
                            .toInt().coerceAtLeast(0)
                        // 总数 = 右段 + 左段，而不是只看右段。
                        val bottomFit = rightSlots + leftSlots
                        // 竖屏两栏可见按钮总数对齐（见 portraitBarCap）：底栏就是 cap 个。
                        val fitCap = if (portraitDefault) minOf(bottomFit, portraitBarCap) else bottomFit
                        // 宽度不够时按顺序截断，但「旋转屏幕」必须留在栏上。
                        //
                        // 竖屏控制条比横屏窄一大截（左右还要让给播放/进度），
                        // 按顺序取前 N 个时排在末尾的旋转最容易被挤出去 ——
                        // 而竖屏恰恰是最需要它的场景（视频是横的、手机是竖的）。
                        // 所以截断后如果旋转掉出去了，就用它顶掉当前最靠后的那一个。
                        val visibleBottom = remember(bottomActions, fitCap) {
                            val slots = fitCap.coerceAtLeast(if (bottomActions.isEmpty()) 0 else 1)
                            val fitted = bottomActions.take(slots).toMutableList()
                            val rotate = PlayerAction.ROTATE
                            if (fitted.isNotEmpty() &&
                                rotate in bottomActions && rotate !in fitted
                            ) {
                                fitted[fitted.lastIndex] = rotate
                            }
                            fitted.toList()
                        }
                        SideEffect { shownBottomActions = visibleBottom }
                        // 工具按钮分两段渲染（2026-12-15 用户要求「先避让到最左侧，
                        // 再避让到更多」）：
                        // - rightActions 贴右端，紧接播放组右侧；
                        // - 右侧放不下的部分转到 leftActions，贴屏幕左端（横屏播放组居中时
                        //   左侧本来就有一段空位，正好用上）；
                        // - 还放不下的已经不在 visibleBottom 里，自动落进顶栏「更多」。
                        // 两段之间不会互相覆盖：界面上播放组居左/居中，两段各自贴边，
                        // 中间隔着播放组，不可能重叠。
                        val rightActions = remember(visibleBottom, rightSlots) {
                            visibleBottom.take(rightSlots)
                        }
                        val leftActions = remember(visibleBottom, rightSlots, leftSlots) {
                            visibleBottom.drop(rightSlots).take(leftSlots)
                        }
                        // 右段：贴右端（与顶栏「更多」右端对齐）
                        Row(
                            Modifier.align(Alignment.CenterEnd),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            rightActions.forEach { action ->
                                PlayerActionButton(
                                    action = action,
                                    state = state,
                                    active = actionActive(action),
                                    onClick = { performAction(action) },
                                )
                            }
                        }
                        // 左段：贴左端，出现在播放组左侧
                        if (leftActions.isNotEmpty()) {
                            Row(
                                Modifier.align(Alignment.CenterStart),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                leftActions.forEach { action ->
                                    PlayerActionButton(
                                        action = action,
                                        state = state,
                                        active = actionActive(action),
                                        onClick = { performAction(action) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 右侧短菜单
    // 解码 / 播放速度 / 竖屏「更多」都改成右侧弹出的小卡片：与侧栏同一个滑入方向、
    // 同一套玻璃底与强调色，只是高度跟着内容走，几张选择不值得铺一整屏侧栏。
    PlayerPopupCard(visible = showDecode, onDismiss = { showDecode = false }) {
        // 短菜单与长面板共用同一个标题组件（compact 只收窄留白，字号不变），
        // 这样「解码方式」和「播放列表」的标题读起来是同一个东西
        GlassPanelHeader("解码方式", compact = true, inset = 12.dp)
        Spacer(Modifier.height(8.dp))
        listOf(true to "硬件解码", false to "软件解码").forEach { (hardware, label) ->
            GlassRow(
                title = label,
                selected = state.hardwareDecode == hardware,
                onClick = {
                    showDecode = false
                    switchDecode(hardware)
                },
            )
        }
    }

    // ---------------------------------------------------------------- 「更多」
    // 全页唯一的溢出入口（下栏不再有自己的「更多」）。内容 = 所有还没平铺到
    // 上下两栏上的动作，一个不落 —— 包括底栏被宽度挤出去的那些，否则它们就点不到了。
    //
    // 顺序由 hiddenDraft 决定：打开面板时从设置里取，拖完立刻落盘。面板关掉后
    // 这份草稿会被 remember 的 key 重置，下次打开读到的就是刚落盘的值。
    var moreOrder by remember(showBarMore) {
        mutableStateOf(
            PlayerAction.hiddenOf(shownTopActions, shownBottomActions, appSettings.playerHiddenActions),
        )
    }
    PlayerPopupCard(visible = showBarMore, onDismiss = { showBarMore = false }, width = 252.dp) {
        GlassPanelHeader(
            title = "更多",
            // 面板里就是控制条放不下的按钮，操作方式一看便知，不再写副标题说明。
            subtitle = null,
            compact = true,
            // 与下方 MoreActionRow 的 10dp 左内边距对齐：标题与图标落在同一条竖线上
            inset = 10.dp,
        )
        Spacer(Modifier.height(8.dp))
        ReorderableActionRows(
            items = moreOrder,
            rowHeight = MoreRowHeight,
            onCommit = { from, to ->
                val next = moreOrder.toMutableList().apply { add(to, removeAt(from)) }
                moreOrder = next
                uiScope.launch {
                    Graph.settings.setPlayerHiddenActions(next.joinToString(",") { it.key })
                }
            },
        ) { action, dragging ->
            MoreActionRow(
                icon = action.iconFor(state),
                // AB 用字母显示（与 VLC 一致），其余仍用矢量图标
                iconText = if (action == PlayerAction.AB) "AB" else null,
                title = actionRowTitle(action, state, abRange, landscape),
                active = actionActive(action),
                dragging = dragging,
                onClick = {
                    showBarMore = false
                    performAction(action)
                },
            )
        }
        if (moreOrder.isEmpty()) {
            Text(
                "所有按钮都已在控制条上。",
                style = MaterialTheme.typography.labelSmall,
                color = playerGlass().onGlassSecondary,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        // 与上面的动作行同构：图标 18dp、左缩进 10dp、标题 bodyMedium，行高同为
        // MoreRowHeight，中间也不垫额外间距，整列行距才是同一个节奏。
        // 之前它借用 GlassRow，图标更大、缩进更深、字号不同；换成 MoreActionRow 后
        // 又没给固定高度，两行文字按内容挤在一起（用户一眼看出「行距不一样」）。
        Box(
            Modifier
                .fillMaxWidth()
                .height(MoreRowHeight),
        ) {
            MoreActionRow(
                icon = Icons.Rounded.Tune,
                title = "编辑控制栏",
                subtitle = "拖动排序，每行可切换栏位",
                active = false,
                dragging = false,
                onClick = {
                    showBarMore = false
                    showBarEditor = true
                },
            )
        }
        Spacer(Modifier.height(6.dp))
    }

    // 控制栏自定义：上栏 / 下栏 / 收起三段，每段可滚动、可长按拖动排序。
    // 改动先落在草稿上，松手/点按钮才写 DataStore —— 拖动中每滑过一行就写一次盘，
    // 手感会直接卡成幻灯片。
    PlayerPopupCard(visible = showBarEditor, onDismiss = { showBarEditor = false }, width = 300.dp) {
        GlassPanelHeader(
            title = "编辑控制栏",
            // 拖动/切换的操作说明一律不写：按钮长什么样就能看出怎么用。
            subtitle = null,
            compact = true,
            inset = 10.dp,
        )
        Spacer(Modifier.height(8.dp))
        var topDraft by remember(showBarEditor) {
            mutableStateOf(PlayerAction.parse(appSettings.playerTopActions, BarSlot.TOP, portraitDefault))
        }
        var bottomDraft by remember(showBarEditor) {
            mutableStateOf(PlayerAction.parse(appSettings.playerBottomActions, BarSlot.BOTTOM, portraitDefault))
        }
        var hiddenDraft by remember(showBarEditor) {
            mutableStateOf(PlayerAction.hiddenOf(topDraft, bottomDraft, appSettings.playerHiddenActions))
        }

        /** 三个草稿一起提交：先刷草稿再落盘，界面立刻跟手 */
        fun commit(
            top: List<PlayerAction> = topDraft,
            bottom: List<PlayerAction> = bottomDraft,
            hidden: List<PlayerAction> = hiddenDraft,
        ) {
            topDraft = top
            bottomDraft = bottom
            hiddenDraft = hidden
            saveBarLayout(top, bottom, hidden)
        }

        /** 把某个动作挪到指定栏的末尾；已经在那一栏里就什么都不做 */
        fun moveTo(action: PlayerAction, slot: BarSlot) {
            if (action in topDraft && slot == BarSlot.TOP) return
            if (action in bottomDraft && slot == BarSlot.BOTTOM) return
            if (action in hiddenDraft && slot == BarSlot.HIDDEN) return
            commit(
                top = topDraft.filter { it != action } + if (slot == BarSlot.TOP) listOf(action) else emptyList(),
                bottom = bottomDraft.filter { it != action } +
                    if (slot == BarSlot.BOTTOM) listOf(action) else emptyList(),
                hidden = hiddenDraft.filter { it != action } +
                    if (slot == BarSlot.HIDDEN) listOf(action) else emptyList(),
            )
        }

        // 三段从上往下排，滚动由面板容器统一承担（内容超长时整体滚动）
        Column(Modifier.fillMaxWidth()) {
            BarEditorSection(
                title = "上栏",
                hint = "顶栏，左起排列",
                items = topDraft,
                state = state,
                onReorder = { from, to ->
                    commit(top = topDraft.toMutableList().apply { add(to, removeAt(from)) })
                },
                onMove = ::moveTo,
            )
            BarEditorSection(
                title = "下栏",
                // 两栏都是左起排列（之前这里写的是「右起排列」，与实际渲染正好相反）
                hint = "底栏，左起排列",
                items = bottomDraft,
                state = state,
                onReorder = { from, to ->
                    commit(bottom = bottomDraft.toMutableList().apply { add(to, removeAt(from)) })
                },
                onMove = ::moveTo,
            )
            BarEditorSection(
                title = "收起",
                hint = "只在「更多」里",
                items = hiddenDraft,
                state = state,
                onReorder = { from, to ->
                    commit(hidden = hiddenDraft.toMutableList().apply { add(to, removeAt(from)) })
                },
                onMove = ::moveTo,
            )
            Spacer(Modifier.height(6.dp))
            // 与播放页其它按钮同一套 glassPressable 亮片（M3 TextButton 自带波纹，
            // 与全局圆角淡片不是一种反馈）；48dp 整块触控区。
            Box(
                Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .glassPressable(radius = 10.dp, fillOverride = PlayerPressFill) {
                        // 恢复默认：三段草稿都要跟着回到默认，否则界面上还是旧排列，
                        // 只有磁盘被改了 —— 这正是上一版「点了没反应」的原因。
                        // 落盘写空串（自动布局），这样横竖屏各自按默认规则收起。
                        val top = PlayerAction.defaults(BarSlot.TOP, portrait = false)
                        val bottom = PlayerAction.defaults(BarSlot.BOTTOM, portrait = false)
                        val hidden = PlayerAction.entries.filter { it !in top && it !in bottom }
                        topDraft = top
                        bottomDraft = bottom
                        hiddenDraft = hidden
                        uiScope.launch {
                            Graph.settings.setPlayerTopActions("")
                            Graph.settings.setPlayerBottomActions("")
                            Graph.settings.setPlayerHiddenActions("")
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("恢复默认布局", color = playerGlass().accent)
            }
            Spacer(Modifier.height(4.dp))
        }
    }

    PlayerPopupCard(visible = showSpeed, onDismiss = { showSpeed = false }) {
        GlassPanelHeader("播放速度", compact = true, inset = 12.dp)
        Spacer(Modifier.height(8.dp))
        listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { rate ->
            GlassRow(
                title = if (rate == 1f) "1.0×（原速）" else "${rate}×",
                selected = state.playbackRate == rate,
                onClick = {
                    showSpeed = false
                    Playback.setRate(rate)
                },
            )
        }
    }

    // 播放列表：横竖屏统一从右侧滑入，同一个动效、同一套玻璃外观
    PlayerSidePanel(visible = showQueue, landscape = landscape, onDismiss = { showQueue = false }) {
        QueueSheet(
            queueItems = queue,
            currentIndex = state.queueIndex,
            fillHeight = true,
            onSelect = { index ->
                // 点当前正在播的这一条只收起列表：再走 playAt 会重新起播（重载播放器、
                // 重置进度），对已在播的内容毫无意义。
                if (index != state.queueIndex) Playback.playAt(index)
                showQueue = false
            },
            onDismiss = { showQueue = false },
        )
    }

    // 播放顺序独立按钮的浮层：与播放速度 / 解码方式 / 更多共用 PlayerPopupCard，
    // 从右侧滑入，不再是一张居中的通用选择框。改动只作用当前队列。
    PlayerPopupCard(
        visible = showQueuePlayMode,
        onDismiss = { showQueuePlayMode = false },
        width = 268.dp,
    ) {
        GlassPanelHeader(
            title = "播放顺序",
            subtitle = "仅当前列表生效，不影响设置页",
            compact = true,
            inset = 12.dp,
        )
        Spacer(Modifier.height(8.dp))
        listOf(
            PlayModes.NO_AUTO to Icons.Rounded.Pause,
            PlayModes.SEQUENCE to Icons.AutoMirrored.Rounded.Sort,
            PlayModes.LOOP_ALL to Icons.Rounded.Repeat,
            PlayModes.LOOP_ONE to Icons.Rounded.RepeatOne,
            PlayModes.SHUFFLE to Icons.Rounded.Shuffle,
        ).forEach { (mode, icon) ->
            // 说明并进行内：两者同属一块玻璃，行距固定 2dp，选中时标题与说明一起变色
            GlassRow(
                title = PlayModes.label(mode),
                subtitle = PlayModes.description(mode),
                icon = icon,
                selected = state.playMode == mode,
                onClick = {
                    showQueuePlayMode = false
                    if (state.playMode != mode) Playback.setSessionPlayMode(mode)
                },
            )
            Spacer(Modifier.height(4.dp))
        }
    }

    // 字幕音轨：横竖屏统一从右侧滑入浮层，与播放列表等面板保持同一套位置与材质。
    // TrackSheet 内含 LazyColumn，不能放进 DropdownMenu（同向嵌套滚动会崩溃）。
    val isSmbSource = state.item?.source == MediaSource.SMB
    // 只有外挂的文本字幕能整体平移：内嵌轨道与图片型字幕没有可改写的时间轴
    // 外挂文本字幕按扩展名判断；内嵌字幕也能从容器文字轨提取时间表，
    // 所以只要有可用字幕轨就允许点，提取失败时 Playback 会给明确提示。
    val canShiftSubtitle = state.hasSubtitles && (
        state.autoSubtitleName?.let { SubtitleShift.supports(it) } == true ||
            state.autoSubtitleName == null
        )
    // 去重：外挂字幕被合并成一条文本轨后，轨道名就是文件名，而同目录扫描又把它列进
    // subtitleFiles，于是同一字幕展示两条（一条轨道、一条文件）。以 subtitleFiles 为
    // 真值源，凡轨道名与候选文件名归一后相同，就从轨道列表剔除，只留可点击的文件项。
    val subtitleFileNames = remember(subtitleFiles) {
        subtitleFiles.map { it.name.substringBeforeLast('.').lowercase() }.toSet()
    }
    // 远程字幕会先下载到 cache/subs/remote_<sha1>.<ext> 再挂载，轨道名就是这份缓存副本的
    // 文件名。它与 subtitleFiles 中同内容的真实字幕是同一条，必须单独识别并剔除。
    val cachedSubtitleCopy = remember {
        Regex("""(?:^|[\\/])remote_[0-9a-f]{40}\.[a-z0-9]{1,8}$""")
    }
    val trackSheetContent: @Composable () -> Unit = {
        TrackSheet(
            tab = trackTab,
            onTabChange = { trackTab = it },
            subtitleTracks = tracks
                .filterNot { track ->
                    // 内嵌轨道的名字由 Playback 拼成「字幕 N · 语言」，正常不会出现无名的
                    // 占位行；这里只去掉明确的关闭项，别再把真实轨道连同名字一起滤掉。
                    val n = track.name.trim()
                    track.id < 0 ||
                        n.equals("Disable", ignoreCase = true) || n == "禁用" ||
                        Regex("""^Track\s*\d+$""", RegexOption.IGNORE_CASE).matches(n)
                }
                .filterNot { track ->
                    // 轨道名可能是完整文件名、也可能是 Playback 加的「字幕 N · 文件名」。
                    // 先剥前缀，再取 basename 与候选字幕文件比对；远程字幕的缓存副本
                    // （cache/subs/remote_<sha1>.<ext>）也一并剔除。
                    val bare = track.name.trim().lowercase()
                        .replaceFirst(Regex("""^字幕\s*\d+\s*·\s*"""), "")
                    val fileName = bare.substringAfterLast('/').substringAfterLast('\\')
                    val stem = fileName.substringBeforeLast('.')
                    val cacheCopy = cachedSubtitleCopy.matches(bare) ||
                        bare.contains("cache/subs/") || bare.contains("cache\\subs\\")
                    cacheCopy || (stem.isNotBlank() && stem in subtitleFileNames)
                },

            activeSubtitleId = state.activeSubtitleId,
            subtitleFiles = subtitleFiles,
            autoLoaded = state.autoSubtitleName,
            isSmb = isSmbSource,
            audioTracksList = audioTracks,
            onSelectSubtitleTrack = { Playback.selectSubtitleTrack(it) },
            onDisableSubtitles = { Playback.disableSubtitles() },
            onSelectSubtitleFile = { Playback.selectSubtitleFile(it) },
            onBrowseLocalFolder = {
                showTracks = false
                // 就在播放页之上翻目录，不跳系统文件页（那个页面一定是竖屏）
                showLocalSubs = true
            },
            onBrowseNetwork = {
                showTracks = false
                val serverId = state.item?.serverId ?: 0L
                if (serverId > 0L) {
                    // 就在播放页之上翻开目录：不再跳独立路由，
                    // 否则横屏播放页 → 竖屏选择页 → 横屏播放页，屏幕要来回转两次。
                    showNetSubs = true
                } else {
                    seekHint = "当前视频不是网络视频，请从设备选择字幕"
                }
            },
            onSelectAudioTrack = { Playback.selectAudioTrack(it) },
            onDisableAudio = { Playback.disableAudio() },
            // 有会话覆盖就显示覆盖值，否则显示全局默认 —— 读数与画面必须一致，
            // 否则用户看到的是「设置里是 18，画面上却是 27」
            subtitleSize = captionOverride?.size ?: appSettings.subtitleSize,
            subtitleColor = captionOverride?.color ?: appSettings.subtitleColor,
            subtitleEdge = captionOverride?.edge ?: appSettings.subtitleEdge,
            subtitleLiftPct = captionOverride?.liftPct ?: appSettings.subtitleLiftPct,
            subtitleBrightness = captionOverride?.brightness ?: appSettings.subtitleBitmapBrightness,
            // 只有「当前确实挂着一条字幕」时才展示外观与延迟：没有字幕或者选了「关闭字幕」，
            // 这两组控件调了也看不到效果，留着只是让人怀疑「我调的位置怎么没用」
            subtitleActive = state.activeSubtitleId >= 0 || state.autoSubtitleName != null,
            // 图形字幕（PGS 等）的样式烘焙在像素里，字号/颜色/描边对它无效：置灰并说明原因；
            // 位置走整体平移，仍然可调
            subtitleAdjustable = state.subtitleAdjustable,
            // 描边单独判：ASS/SSA 的字号、颜色能调，描边由字幕文件自带样式决定，
            // 跟着 adjustable 一起放开只会得到「能点、没效果」。
            subtitleEdgeAdjustable = state.subtitleEdgeAdjustable,
            subtitleShiftMs = subtitleShift,
            canShiftSubtitle = canShiftSubtitle,
            // 字幕外观按当前视频所在目录保存（见 Playback.setSessionCaption）：
            // 同目录视频共享、退出重进保持，但不写全局、不影响历史里其它位置的视频。
            onSubtitleSize = { Playback.setSessionCaption(size = it) },
            onSubtitleColor = { Playback.setSessionCaption(color = it) },
            onSubtitleEdge = { Playback.setSessionCaption(edge = it) },
            onSubtitleOffset = { Playback.setSessionCaption(liftPct = it) },
            onSubtitleBrightness = { Playback.setSessionCaption(brightness = it) },
            onShiftSubtitle = { delta ->
                if (!Playback.shiftSubtitle(delta)) seekHint = "当前字幕不支持整体平移"
            },
        )
    }
    PlayerSidePanel(visible = showTracks, landscape = landscape, onDismiss = { showTracks = false }) {
        trackSheetContent()
    }

    // 手动刷新反馈：点击后先转圈，设备列表一更新就立刻撤圈（发现早收敛通常 1~2s）；
    // 一台设备都没发现时最多转满 8.2s 的发现窗口，避免空转或连点。
    var castRefreshing by remember { mutableStateOf(false) }
    LaunchedEffect(castRefreshing) {
        if (!castRefreshing) return@LaunchedEffect
        val initial = Playback.dlnaDevices.value
        var waited = 0L
        while (waited < 8_200L) {
            if (Playback.dlnaDevices.value !== initial) break
            delay(150L)
            waited += 150L
        }
        castRefreshing = false
    }
    PlayerSidePanel(
        visible = showCast,
        landscape = landscape,
        onDismiss = {
            showCast = false
            Playback.stopDlnaDiscovery()
        },
    ) {
        val glass = playerGlass()
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(top = 8.dp, bottom = 18.dp),
        ) {
            GlassPanelHeader(
                title = "投屏到局域网设备",
                // 原来这段说明有三行，标题栏统一后说明只保留一行关键信息，
                // 详细条件放到列表下方的空状态提示里，避免标题区被拉得过高
                subtitle = "同一 Wi-Fi 下的 DLNA / UPnP 电视与盒子",
                // 手动刷新入口：设备开机晚、刚连上 Wi-Fi 时不必关掉面板重开
                actions = {
                    GlassIconButton(
                        onClick = {
                            castRefreshing = true
                            Playback.refreshDlnaDevices()
                        },
                        fillOverride = PlayerPressFill,
                    ) {
                        if (castRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = glass.accent,
                            )
                        } else {
                            Icon(
                                Icons.Rounded.Refresh,
                                contentDescription = "刷新设备列表",
                                tint = glass.onGlass,
                            )
                        }
                    }
                },
            )
            Spacer(Modifier.height(10.dp))
            GlassRow(
                // 当前播放设备由各行的主题色选中态表达，不再在本机行后括号重复
                title = "本机播放",
                selected = !castUiActive,
                onClick = {
                    // 投屏中/连接中点「本机播放」：断开并从电视当前进度续播（连接中则取消连接）
                    if (Playback.isCastingOrConnecting()) Playback.switchToLocalPlayback()
                    showCast = false
                    Playback.stopDlnaDiscovery()
                },
            )
            if (dlnaDevices.isEmpty()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    "没发现设备，请确认电视与手机在同一网络。",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.onGlassSecondary,
                )
            } else {
                Spacer(Modifier.height(6.dp))
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(dlnaDevices, key = { "dlna-${it.controlUrl}" }) { device ->
                        GlassRow(
                            title = device.name,
                            selected = device.name == state.rendererName ||
                                device.name == state.castConnecting,
                            onClick = {
                                // 点选即进入投屏控制页的「正在连接」态，不再提前提示「已投屏到…」
                                Playback.selectDlna(device)
                                showCast = false
                                Playback.stopDlnaDiscovery()
                            },
                        )
                    }
                }
            }
        }
    }

    // 信息面板与其它侧栏一样常驻组合、由 visible 驱动。
    // 原来是 `if (showInfo) { PlayerSidePanel(visible = true) }`：首次组合时
    // AnimatedVisibility 的初始值就是「已可见」，滑入动画一次都不播；关闭时整块从
    // 组合里移除，滑出同样不播 —— 手感就是"啪地出现、啪地消失"，
    // 与播放列表 / 字幕音轨 / 投屏 / 解码的右侧滑入对不上。
    PlayerInfoSheet(
        visible = showInfo,
        item = state.item,
        landscape = landscape,
        dynamicRange = state.dynamicRange,
        videoDecode = state.videoDecode,
        audioOutput = state.audioOutput,
        onDismiss = { showInfo = false },
    )

    // 网络字幕目录：作为播放页之上的浮层，不换路由、不改屏幕方向
    if (showNetSubs) {
        val serverId = state.item?.serverId ?: 0L
        val startPath = state.item?.folderKey.orEmpty()
        NetworkSubtitlePickerDialog(
            serverId = serverId,
            initialPath = startPath,
            onDismiss = { showNetSubs = false },
        )
    }

    // 本地字幕目录：同样用浮层，普通视频从当前视频所在目录开始翻；
    // 保险箱（vault:）与回收站（trash:）视频不默认打开实际位置 —— 前者指向解密缓存、
    // 后者指向 .trash 存储目录，都会暴露文件的真实位置，统一从「内部存储」起。
    if (showLocalSubs) {
        val startDir = remember(state.item?.id) {
            val item = state.item
            if (item == null || item.id.startsWith("vault:") || item.id.startsWith("trash:")) {
                android.os.Environment.getExternalStorageDirectory()
            } else {
                item.localPath?.let { File(it).parentFile }
                    ?: android.os.Environment.getExternalStorageDirectory()
            }
        }
        LocalSubtitlePickerDialog(
            startDir = startDir,
            onDismiss = { showLocalSubs = false },
            onPick = { file ->
                showLocalSubs = false
                Playback.selectSubtitleFile(
                    SubtitleFile(
                        name = file.name,
                        uri = Uri.fromFile(file).toString(),
                        sizeBytes = runCatching { file.length() }.getOrDefault(0L),
                    ),
                )
                // 与切软字幕一致：只靠字幕面板里对应行选中表达，不再在播放界面弹提示
            },
        )
    }
}

/**
 * 深色玻璃上的错误色可读化：播放页玻璃始终是深色底，浅色主题的语义 error 色
 * （#BA1A1A）亮度只有约 0.15，压上去偏暗。这里只对亮度不足的颜色往白里提，
 * 提到相对亮度 0.55 为止；深色主题的 error 本身够亮，保持原色。
 */
private fun readableErrorOnDarkGlass(base: androidx.compose.ui.graphics.Color): androidx.compose.ui.graphics.Color {
    val l = base.luminance()
    if (l >= 0.55f) return base
    val t = ((0.55f - l) / (1f - l + 0.0001f)).coerceIn(0f, 1f)
    return androidx.compose.ui.graphics.lerp(base, androidx.compose.ui.graphics.Color.White, t)
}

/** 串流地址：去掉 smb://user:pass@ 里的账号密码，避免信息面板泄露凭证 */
private fun safeStreamUrl(item: VideoItem): String {
    val raw = when (item.source) {
        MediaSource.SMB -> item.uri
        MediaSource.STREAM -> item.uri
        MediaSource.LOCAL -> item.localPath ?: item.uri
    }
    return raw.replace(Regex("^(smb://)[^/@]+@"), "$1")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerInfoSheet(
    visible: Boolean,
    item: VideoItem?,
    landscape: Boolean,
    dynamicRange: String,
    videoDecode: String,
    audioOutput: String,
    onDismiss: () -> Unit,
) {
    // 横竖屏统一右侧滑入，不再一处底部面板、一处右侧侧栏
    PlayerSidePanel(visible = visible, landscape = landscape, onDismiss = onDismiss) {
        // 滑出动画还在播时 item 依然是这一条，内容不会先变空再滑走。
        item?.let { InfoSheetBody(it, dynamicRange, videoDecode, audioOutput, onDismiss) }
    }
}

@Composable
private fun InfoSheetBody(
    item: VideoItem,
    dynamicRange: String,
    videoDecode: String,
    audioOutput: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // 复制反馈就地显示：这个面板会盖住播放页中央，往页面发提示等于没发
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1_800)
            copied = false
        }
    }
    val duration = Thumbnails.displayDuration(item).let {
        if (it > 0L) it else item.durationMs
    }
    val streamUrl = safeStreamUrl(item)
    // 本地视频展示的是设备上的文件路径，不该叫「串流地址」；
    // SMB 是网络共享文件、不是「串流」功能里可添加的地址（串流只收 http/https/rtsp/rtspt），
    // 叫「串流地址」会让用户以为可以把这条 smb:// 填进串流列表。
    val addressLabel = when (item.source) {
        MediaSource.LOCAL -> "文件地址"
        MediaSource.SMB -> "共享地址"
        MediaSource.STREAM -> "串流地址"
    }
    val sourceText = when (item.source) {
        MediaSource.LOCAL -> "本地文件"
        MediaSource.SMB -> "网络共享 (SMB)"
        MediaSource.STREAM -> "网络串流"
    }
    val glass = playerGlass()
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 18.dp)
            .padding(top = 8.dp, bottom = 24.dp),
    ) {
        GlassPanelHeader(title = "视频详情")
        Spacer(Modifier.height(8.dp))

        // 标题本来就由文件名推导而来，两行都写会显得重复，信息面板只保留文件名
        InfoItem("文件名", item.fileName.ifBlank { item.title })
        InfoItem("来源", sourceText)
        if (item.folderName.isNotBlank() && item.source == MediaSource.LOCAL) {
            InfoItem("所在文件夹", item.folderName)
        }
        if (item.sizeBytes > 0L) InfoItem("大小", Formats.formatSize(item.sizeBytes))
        if (duration > 0L) InfoItem("时长", Formats.formatDuration(duration))
        // 分辨率与时长一样属于元数据：关闭缩略图时不能跟着一起消失。
        // 条目自带 → Thumbnails 缓存 → 当场探测（网络读 256KB 容器头，IO 线程）。
        val context = androidx.compose.ui.platform.LocalContext.current
        var size by remember(item.id, item.uri) {
            mutableStateOf(
                if (item.width > 0 && item.height > 0) item.width to item.height
                else com.yaoahos.mypureplayer.media.Thumbnails.cachedSize(context, item),
            )
        }
        LaunchedEffect(item.id, item.uri) {
            if (size == null) {
                size = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.yaoahos.mypureplayer.media.Thumbnails.probeSize(
                        context,
                        item,
                        allowMmrFallback = true,
                    )
                }
            }
        }
        size?.let { (w, h) -> InfoItem("分辨率", "$w × $h") }
        // 动态范围与声音输出方式来自实时解析出的 Format，不是列表项缓存：
        // 起播后才会有值，解析不出来时整行不显示，不猜 SDR。
        if (dynamicRange.isNotBlank()) InfoItem("画面", dynamicRange)
        // 写实际解码路径（硬件解码 / 软件解码），不只写用户选的偏好。
        if (videoDecode.isNotBlank()) InfoItem("视频解码", videoDecode)
        if (audioOutput.isNotBlank()) InfoItem("声音", audioOutput)

        Spacer(Modifier.height(18.dp))
        Text(
            addressLabel,
            style = MaterialTheme.typography.labelMedium,
            color = glass.onGlassSecondary,
        )
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .background(Color.White.copy(alpha = 0.07f), RoundedCornerShape(12.dp))
                .border(1.dp, glass.divider, RoundedCornerShape(12.dp))
                .pointerInput(streamUrl) {
                    detectTapGestures {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText(addressLabel, streamUrl))
                        copied = true
                    }
                }
                .padding(12.dp),
        ) {
            Text(
                text = wrapText(streamUrl.ifBlank { "—" }),
                style = MaterialTheme.typography.bodySmall.copy(lineBreak = WrapLineBreak),
                color = glass.onGlass,
            )
        }
        // 只留复制后的反馈；「点击地址可复制」这类操作说明一律不写，点一下就知道。
        if (copied) {
            Spacer(Modifier.height(6.dp))
            Text(
                "已复制到剪贴板",
                style = MaterialTheme.typography.labelSmall,
                color = glass.accent,
            )
        }
    }
}

/**
 * 控制条触摸壳：顶栏 / 底栏自己吃掉点击，同时让任意一次按下都重启自动隐藏倒计时。
 *
 * 两件事必须一起做，少一件就会互相抵消：
 *  1) 用 Initial pass 旁路观察按下（不消费）——按钮、滑块照常工作，但每一次按下
 *     都会把 controlsTick 推一格，倒计时重新开始；
 *  2) 用 clickable 吃掉**没有被内层消费**的点击。此前底栏只是一个普通 Column，
 *     点在进度条上下那一条空白处时事件一路穿到下面覆盖全屏的手势层，被判成
 *     「单击画面」，控制条立刻收起 —— 这就是「点进度条附近很容易误触」的根因，
 *     并不是点了下面那排按钮。
 */
@Composable
private fun Modifier.controlBarTouch(onTouch: () -> Unit): Modifier {
    return this
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                onTouch()
            }
        }
        // 用 detectTapGestures 而不是 clickable：只负责吞掉点击，不额外造一个
        // "可点击按钮"的无障碍节点（整条控制条被读成一个按钮没有意义）。
        .pointerInput(Unit) {
            detectTapGestures { }
        }
}

@Composable
private fun InfoItem(label: String, value: String) {
    if (value.isBlank()) return
    val glass = playerGlass()
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = glass.onGlassSecondary,
            modifier = Modifier.width(72.dp),
        )
        Text(
            // 换行规则见 TextWrap.kt：路径、长文件名一律按可用宽度自然折行
            text = wrapText(value),
            style = MaterialTheme.typography.bodyMedium.copy(lineBreak = WrapLineBreak),
            color = glass.onGlass,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * 拖动进度条时的画面预览。
 *
 * 抽帧只对本地文件做（见 [SeekFrameLoader]）；网络视频拿不到可随机访问的数据源，
 * 退回列表封面 —— 至少能确认拖到的是哪一部，而不是拖着一根没有反馈的进度条。
 */
@Composable
private fun SeekPreviewCard(
    item: VideoItem?,
    positionMs: Long,
    durationMs: Long,
) {
    val context = LocalContext.current
    var frame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }

    // 拖动时位置每帧都在变，按 400ms 分桶触发抽帧：一次拖动最多十几次解码，
    // 预览也不会长时间停在旧画面上。
    val bucket = positionMs / 400L
    LaunchedEffect(item?.id, bucket) {
        val target = item ?: return@LaunchedEffect
        val shot = withContext(kotlinx.coroutines.Dispatchers.IO) {
            SeekFrameLoader.load(context, target, positionMs)
                ?: Thumbnails.cached(context, target)
        }
        if (shot != null) frame = shot
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .width(196.dp)
                .height(110.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                .then(frame?.let { Modifier.roundedBitmap(it, 10.dp) } ?: Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (frame == null) {
                Text(
                    "预览准备中",
                    color = Color.White.copy(alpha = 0.66f),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "${Formats.formatDuration(positionMs)} / ${Formats.formatDuration(durationMs)}",
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/**
 * 播放页内的投屏状态视图（参考 BubbleUPnP / UPnPCast 的接收端控制页）：
 * 投屏期间让它独占整屏，普通顶栏/底栏全部收起，避免两套控制条交替闪烁。
 * 顶部返回只退出播放页（供流服务继续保活），右上角图标明确断开投屏并切回本机。
 */
@Composable
private fun CastingView(
    deviceName: String,
    title: String,
    connecting: Boolean,
    playing: Boolean,
    positionMs: Long,
    durationMs: Long,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onBack: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val glass = playerGlass()
    // 两次同步之间用本地外推让进度条连续前进。
    //
    // 只有一个锚点：上次真实位置 + 该位置写入时刻。tick 只推动读数，绝不参与锚点计算 ——
    // 旧实现同时用 positionMs/playing/tick 派生两个 remember，tick 每次变化都会让
    // 「同步时刻」跟着重算，外推基准被来回重置，进度条就会一顿一顿/往回跳。
    val anchor = remember(positionMs, playing) {
        SystemClock.elapsedRealtime() to positionMs
    }
    var nowTick by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(playing, durationMs) {
        while (playing) {
            nowTick = SystemClock.elapsedRealtime()
            delay(100L)
        }
        nowTick = SystemClock.elapsedRealtime()
    }
    val estimated = if (playing && durationMs > 0L) {
        anchor.second + (nowTick - anchor.first).coerceIn(0L, 1_500L)
    } else positionMs
    val shownPosition = if (durationMs > 0L) {
        estimated.coerceIn(0L, durationMs)
    } else estimated.coerceAtLeast(0L)
    val statusText = when {
        connecting -> "正在连接…"
        playing -> "电视正在播放"
        else -> "电视已暂停"
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { /* 吞掉点击，不触发底下的手势与控件；本页控件常驻显示 */ },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                // 与普通播放页顶栏完全同位：沉浸式下系统栏已隐藏，这里若再加
                // statusBarsPadding/displayCutoutPadding 会把整行顶下来一大截，
                // 左上角留出明显空缺；两侧也统一用 BarSideInset 而非 10.dp。
                .padding(horizontal = BarSideInset, vertical = 6.dp),
        ) {
            // 顶部：返回（退出播放页并结束投屏）+ 视频文件名（与普通播放页顶栏一致）+ 关机图标（断开投屏）
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent))),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerIconButton(
                    onClick = onBack,
                    modifier = Modifier.size(BarActionSize),
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回",
                        tint = Color.White,
                        modifier = Modifier.size(BarActionIcon),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                PlayerIconButton(
                    onClick = onDisconnect,
                    modifier = Modifier.size(BarActionSize),
                ) {
                    Icon(
                        Icons.Rounded.PowerSettingsNew,
                        contentDescription = if (connecting) "取消投屏，回到本机播放" else "断开投屏，回到本机播放",
                        tint = glass.accent,
                        modifier = Modifier.size(BarActionIcon),
                    )
                }
            }

            // 中央：设备状态 + 进度条 + 快退10s / 播放暂停 / 快进10s
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Rounded.Cast,
                    contentDescription = null,
                    tint = glass.accent,
                    modifier = Modifier.size(52.dp),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    deviceName,
                    style = MaterialTheme.typography.titleMedium,
                    color = glass.onGlass,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = glass.onGlassSecondary,
                )
                Spacer(Modifier.height(18.dp))

                var scrubbing by remember { mutableFloatStateOf(-1f) }
                val durationReady = durationMs > 0L && !connecting
                val fraction = if (durationReady) {
                    (scrubbing.takeIf { it >= 0f }
                        ?: (shownPosition.toFloat() / durationMs.toFloat()))
                        .coerceIn(0f, 1f)
                } else 0f
                Column(
                    Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth(),
                ) {
                    // 投屏页也用播放页同一套白色波纹配置，不用 M3 默认主题色波纹
                    PlayerGlassPress {
                        Slider(
                            value = fraction,
                            onValueChange = { if (!connecting) scrubbing = it },
                            onValueChangeFinished = {
                                if (!connecting && durationReady && scrubbing >= 0f) {
                                    onSeek((scrubbing * durationMs).toLong())
                                }
                                scrubbing = -1f
                            },
                            enabled = durationReady,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val shownMs = if (scrubbing >= 0f && durationReady) {
                            (scrubbing * durationMs).toLong()
                        } else shownPosition
                        Text(
                            Formats.formatDuration(shownMs.coerceAtLeast(0L)),
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.onGlassSecondary,
                        )
                        Text(
                            Formats.formatDuration(durationMs.coerceAtLeast(0L)),
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.onGlassSecondary,
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    val controlTint = if (connecting) glass.onGlass.copy(alpha = 0.38f) else glass.onGlass
                    GlassIconButton(
                        onClick = { if (!connecting) onSeekBy(-10_000L) },
                        fillOverride = PlayerPressFill,
                    ) {
                        Icon(
                            Icons.Rounded.Replay10,
                            contentDescription = "快退 10 秒",
                            tint = controlTint,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    GlassIconButton(
                        onClick = { if (!connecting) onTogglePlay() },
                        fillOverride = PlayerPressFill,
                    ) {
                        Icon(
                            if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = when {
                                connecting -> "正在连接"
                                playing -> "暂停投屏"
                                else -> "继续投屏"
                            },
                            tint = controlTint,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    GlassIconButton(
                        onClick = { if (!connecting) onSeekBy(10_000L) },
                        fillOverride = PlayerPressFill,
                    ) {
                        Icon(
                            Icons.Rounded.Forward10,
                            contentDescription = "快进 10 秒",
                            tint = controlTint,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GestureHudView(state: MutableState<GestureHud?>) {
    // 只在这个浮层里读 hud：拖动时重组范围被限制在这里，
    // 视频画面与控制栏不跟着重画，滑动才不掉帧
    val hud by state
    val current = hud ?: return

    LaunchedEffect(current) {
        delay(900)
        state.value = null
    }

    val alignment = when (current) {
        is GestureHud.Brightness -> Alignment.CenterStart
        is GestureHud.Volume -> Alignment.CenterEnd
        // 快进/快退提示条居中显示。
        // 不用担心和加载圈叠在一起：HUD 还在的这 900ms 里 seekingHud 为 true，
        // 上面的加载圈被这个条件挡住（visible 里有 !seekingHud），两者不会同屏。
        is GestureHud.Seek -> Alignment.Center
        else -> Alignment.Center
    }

    Box(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 22.dp),
        contentAlignment = alignment,
    ) {
        when (current) {
            is GestureHud.Brightness -> LevelHud(
                icon = Icons.Rounded.Brightness6,
                fraction = current.percent / 100f,
            )

            is GestureHud.Volume -> LevelHud(
                icon = Icons.AutoMirrored.Rounded.VolumeUp,
                fraction = current.percent / 100f,
                caption = if (current.boostPct > 0) "增强 +${current.boostPct}%" else null,
            )

            is GestureHud.Seek -> SeekHud(current)
            GestureHud.Speed -> SpeedHud()
        }
    }
}

/**
 * 亮度 / 音量浮层：上方百分比、中间竖向条、下方图标。
 *
 * **不套玻璃面板，也不加任何暗晕 / 文字投影**。此前为了亮画面可读性画了一层径向暗晕，
 * 但那在视频上就是一块圆形阴影，用户明确要求去掉；现在和快进提示条保持同一种干净画法。
 */
@Composable
private fun LevelHud(icon: ImageVector, fraction: Float, caption: String? = null) {
    val glass = playerGlass()
    val value = fraction.coerceIn(0f, 1f)
    Column(
        // 宽度固定，不随百分比位数（1/2/3 位）或增强小字出现而变：
        // 原先 Column 宽度由文字决定，手势每跨过 10% 就左右晃一下。
        modifier = Modifier
            .width(144.dp)
            .padding(horizontal = 26.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "${(value * 100).roundToInt()}%",
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth(),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        // 音量推满后继续上滑进入增强段：条已经满格，用一行小字说明"多出来的是什么"
        if (caption != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                caption,
                color = glass.accent,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.fillMaxWidth(),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .width(10.dp)
                .height(160.dp)
                .background(Color.White.copy(alpha = 0.26f), RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(value)
                    .background(glass.accent, RoundedCornerShape(5.dp)),
            )
        }
        Spacer(Modifier.height(10.dp))
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** 快进快退浮层：仍然是横向条，因为这里必须能读出目标时间。
 * 不加投影、不加暗晕：用户明确要求快进提示条保持干净，不要阴影。 */
@Composable
private fun SeekHud(seek: GestureHud.Seek) {
    val sign = if (seek.deltaMs >= 0) "+" else "\u2212"
    Column(
        modifier = Modifier
            // 与 LevelHud 同理：整块定宽，时间位数变化（0:05 ↔ 1:23:45）时左右不晃。
            .width(232.dp)
            .padding(horizontal = 26.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                Formats.formatDuration(seek.targetMs),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "$sign${Formats.formatDuration(abs(seek.deltaMs))}",
                color = Color.White.copy(alpha = 0.82f),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        Spacer(Modifier.height(9.dp))
        val fraction = if (seek.durationMs > 0L) {
            seek.targetMs.toFloat() / seek.durationMs.toFloat()
        } else {
            0f
        }
        HudBar(fraction.coerceIn(0f, 1f), barWidth = 180.dp)
    }
}

@Composable
private fun SpeedHud() {
    Text(
        "2\u00d7 倍速",
        color = Color.White,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = 26.dp, vertical = 18.dp),
    )
}

/** 快进浮层里的进度条：加厚的轨道 + 主题色渐变填充 + 末端高光 */
@Composable
private fun HudBar(fraction: Float, barWidth: Dp = 148.dp) {
    val glass = playerGlass()
    val value = fraction.coerceIn(0f, 1f)
    val trackShape = RoundedCornerShape(5.dp)
    Box(
        Modifier
            .width(barWidth)
            .height(9.dp)
            .background(Color.White.copy(alpha = 0.16f), trackShape)
            .border(1.dp, Color.White.copy(alpha = 0.10f), trackShape),
    ) {
        if (value > 0.005f) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .width((barWidth - 2.dp) * value)
                    .background(
                        Brush.horizontalGradient(
                            listOf(glass.accent.copy(alpha = 0.62f), glass.accent),
                        ),
                        trackShape,
                    ),
            ) {
                // 末端一小段白色高光，拖动时能一眼看到进度头停在哪
                Box(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .width(3.dp)
                        .background(Color.White.copy(alpha = 0.9f)),
                )
            }
        }
    }
}

/** 字幕 + 音轨共用一个面板，用顶部两个标签切换 */
@Composable
private fun TrackSheet(
    tab: Int,
    onTabChange: (Int) -> Unit,
    subtitleTracks: List<SubtitleTrack>,
    activeSubtitleId: Int,
    subtitleFiles: List<SubtitleFile>,
    autoLoaded: String?,
    isSmb: Boolean,
    audioTracksList: List<SubtitleTrack>,
    onSelectSubtitleTrack: (Int) -> Unit,
    onDisableSubtitles: () -> Unit,
    onSelectSubtitleFile: (SubtitleFile) -> Unit,
    onBrowseLocalFolder: () -> Unit,
    onBrowseNetwork: () -> Unit,
    onSelectAudioTrack: (Int) -> Unit,
    onDisableAudio: () -> Unit,
    subtitleSize: Int,
    subtitleColor: Int,
    subtitleEdge: Int,
    subtitleLiftPct: Float,
    /** 图形字幕亮度增强档位（0..100），仅对位图字幕显示与生效 */
    subtitleBrightness: Int,
    /** 当前是否挂着一条字幕：没有就整段隐藏外观/延迟设置 */
    subtitleActive: Boolean,
    /** 当前这条字幕能否调整字号/颜色/描边；图形字幕为 false，位置不受此项影响 */
    subtitleAdjustable: Boolean,
    /** 描边这一项能否调整；ASS/SSA 字号颜色可调、描边不可调，所以单独一个开关 */
    subtitleEdgeAdjustable: Boolean,
    subtitleShiftMs: Long,
    canShiftSubtitle: Boolean,
    onSubtitleSize: (Int) -> Unit,
    onSubtitleColor: (Int) -> Unit,
    onSubtitleEdge: (Int) -> Unit,
    onSubtitleOffset: (Float) -> Unit,
    onSubtitleBrightness: (Int) -> Unit,
    onShiftSubtitle: (Long) -> Unit,
) {
    val glass = playerGlass()
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            // 外层 12dp + 各行/标题自己的 4dp = 16dp，面板内容的统一左缘。
            // 之前外层 10dp（合计 14dp）视觉上偏贴边；只改外层这一处，
            // 所有行会一起平移，之前修好的对齐不会散。
            .padding(horizontal = 12.dp)
            .padding(top = 8.dp, bottom = 22.dp),
    ) {
        GlassPanelHeader(title = "字幕与音轨", subtitle = "选择字幕轨道或配音音轨", inset = 4.dp)
        // 全站播放弹窗的「标题栏 → 第一块内容」统一 8dp（标题栏自身已留 10dp），
        // 之前各面板分别写 2/4/12dp，切着看行距忽紧忽松。
        Spacer(Modifier.height(8.dp))
        Row(
            // 与标题、各行文字统一 16dp 左缘（外层 12 + 这里 4）
            modifier = Modifier.padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 选中态只用一个淡主题色底 + 主题色文字：同一时刻只强调一次。
            // 按压反馈走全站 glassPressable（PlayerPressFill 亮片），不再用 M3 FilterChip 的默认波纹。
            listOf("字幕", "音轨").forEachIndexed { index, label ->
                GlassOptionChip(
                    text = label,
                    selected = tab == index,
                    unselectedColor = glass.onGlassSecondary,
                    onClick = { onTabChange(index) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))

        if (tab == 0) {
            // 已加载的字幕在下面列表里就是勾选态，不用再单独提示"已自动加载"
            // 关闭字幕与关闭音轨使用同一行样式：纯文字行，不带图标
            SheetRow(
                title = "关闭字幕",
                selected = activeSubtitleId < 0,
                onClick = onDisableSubtitles,
            )
            subtitleTracks.forEach { track ->
                SheetRow(
                    title = if (track.supported) track.name else "${track.name}（播不了）",
                    selected = track.id == activeSubtitleId,
                    enabled = track.supported,
                    onClick = { onSelectSubtitleTrack(track.id) },
                )
            }
            if (subtitleFiles.isNotEmpty()) {
                // 与「字幕设置」分组同一节奏：分组前 12dp、标题后 6dp，
                // 不再出现「外挂字幕」与上方关闭字幕行挤在一起、与下方文件行又疏密不一。
                Spacer(Modifier.height(12.dp))
                // 不直说「同文件夹同名字幕」：直接标成「外挂字幕」，用户看文件列表即可
                SubtitleSectionLabel("外挂字幕")
                Spacer(Modifier.height(6.dp))
                // 用普通 Column 而不是 LazyColumn：外层已经有 verticalScroll，
                // 同向嵌套滚动会导致IllegalArgumentException 崩溃；同时让字幕多时
                // 下方的目录按钮也跟着整体滚动，而不是字幕单独滚、按钮固定。
                subtitleFiles.forEach { file ->
                    SheetRow(
                        title = file.name,
                        selected = autoLoaded == file.name ||
                            (autoLoaded == null && activeSubtitleId >= 0 && subtitleFiles.size == 1),
                        icon = Icons.Rounded.FolderOpen,
                        iconAtEnd = true,
                        onClick = { onSelectSubtitleFile(file) },
                    )
                }
            }
            if (subtitleActive) {
                Spacer(Modifier.height(12.dp))
                // 字幕设置：外观与延迟合并成一组。
                //
                // 原来「字幕外观」「字幕延迟」各占一个分类标题，两段之间还空一大截，
                // 面板被撑得很高；它们调的本来就是同一条字幕，没有分成两组的理由。
                // 现在只有一个「字幕设置」，延迟作为最后一行，和「位置」同一套加减号交互。
                //
                // 可调范围：文本字幕（SRT / ASS / SSA / WebVTT）由播放器排版，四项全部生效；
                // 图形字幕（PGS / VobSub / DVB）是一张张图片，字号/颜色/描边已烘焙进像素，
                // 这三项置灰并说明原因；位置走 SubtitleView 整体平移，仍然可调。
                SubtitleSectionLabel("字幕设置")
                Spacer(Modifier.height(6.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SubtitleStyleRow(
                        "字号", listOf("小", "标准", "大", "特大"),
                        subtitleSize, onSubtitleSize, enabled = subtitleAdjustable,
                    )
                    SubtitleStyleRow(
                        "颜色", listOf("白", "黄", "青", "绿"),
                        subtitleColor, onSubtitleColor, enabled = subtitleAdjustable,
                    )
                    SubtitleStyleRow(
                        // 描边**类型**（无 / 描边 / 阴影）只对真正的文本字幕有效：
                        // SRT / WebVTT 由 Media3 的 CaptionStyleCompat 渲染，切换立刻可见
                        // （「隐秘的角落」就是这一类）。
                        // ASS / SSA 即使在 CUES 模式下让文字由我们排版、字号颜色能调，
                        // 描边仍来自 cue 自带的 SsaStyle，切了画面不变 —— 单独置灰，
                        // 不再让它「能点但没效果」。宽度在这次之外：
                        // SubtitlePainter 把描边宽度写死成 2dp，本来就没有宽度可调。
                        "描边", listOf("无", "描边", "阴影"),
                        subtitleEdge, onSubtitleEdge, enabled = subtitleEdgeAdjustable,
                    )
                    // 位置是 SubtitleView 整体平移，文本与图形字幕同样生效，不受
                    // subtitleAdjustable（只管字号/颜色/描边）限制
                    SubtitleOffsetRow(subtitleLiftPct, onSubtitleOffset)
                    // 位图字幕的「亮度」：百分比 0~100% 步进，白色像素已到 8-bit 上限，
                    // 这里仅用颜色矩阵提亮偏灰像素，不加描边或光晕；文本字幕有颜色可调，不显示此项
                    if (!subtitleAdjustable) {
                        SubtitleBrightnessRow(subtitleBrightness, onSubtitleBrightness)
                    }
                    // 延迟：步长 0.5 秒，点读数归零。内嵌轨道不支持整片平移，按钮置灰表达
                    SubtitleDelayRow(subtitleShiftMs, canShiftSubtitle, onShiftSubtitle)
                }
                if (!subtitleAdjustable) {
                    // 位图字幕（PGS / VobSub / DVB）样式已烘焙在像素里，字号/颜色/描边无效；
                    // 位置靠 SubtitleView 整体平移，亮度靠纯颜色矩阵提亮，仍可调节。
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "当前字幕按片源样式渲染成图像（如内嵌 ASS / SSA，或 PGS / VobSub 图形字幕），" +
                            "字号、颜色、描边无法调整，位置与亮度仍可调节",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.onGlassSecondary,
                    )
                } else if (!subtitleEdgeAdjustable) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "当前字幕自带描边样式，这一项无法调整",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.onGlassSecondary,
                    )
                } else {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "描边宽度由内核固定，只能切换有无与阴影",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.onGlassSecondary,
                    )
                }
                Spacer(Modifier.height(6.dp))
            } else {
                // 没挂字幕时整段收起：调了也看不到效果，留着只会让人以为设置失效
                Spacer(Modifier.height(12.dp))
                Text(
                    "打开字幕后可调整外观",
                    style = MaterialTheme.typography.labelSmall,
                    color = glass.onGlassSecondary,
                )
            }

            Spacer(Modifier.height(12.dp))
            // 与「关闭字幕」、外挂字幕文件行完全同一个 SheetRow：字号、行高、内边距、
            // 左缘 16dp、亮片与圆角全部一致；文件夹图标放行尾且用主前景色，不再置灰。
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SheetRow(
                    title = "打开本地字幕文件夹",
                    selected = false,
                    icon = Icons.Rounded.FolderOpen,
                    iconAtEnd = true,
                    iconTint = glass.onGlass,
                    onClick = onBrowseLocalFolder,
                )
                // 本地视频没有网络目录，不显示这一项，避免点了只得到一句「当前不是网络视频」
                if (isSmb) {
                    SheetRow(
                        title = "打开网络字幕文件夹",
                        selected = false,
                        icon = Icons.Rounded.FolderOpen,
                        iconAtEnd = true,
                        iconTint = glass.onGlass,
                        onClick = onBrowseNetwork,
                    )
                }
            }
        } else {
            if (audioTracksList.isEmpty()) {
                Text(
                    "这个视频没有可切换的音轨。",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.onGlassSecondary,
                )
            } else {
                // 与「关闭字幕」对称：关掉音轨后画面照常、只留静音
                SheetRow(
                    title = "关闭音轨",
                    selected = audioTracksList.none { it.selected },
                    onClick = onDisableAudio,
                )
                audioTracksList.forEach { track ->
                    SheetRow(
                        title = if (track.supported) track.name else "${track.name}（播不了）",
                        selected = track.selected,
                        enabled = track.supported,
                        onClick = { onSelectAudioTrack(track.id) },
                    )
                }
            }
        }
    }
}

/**
 * 面板里的分类小标题（字幕设置 / 同目录字幕）。
 *
 * 只靠**字重**区分层级，不用主题色：同一面板里选中态 chip、加减号已经在用强调色，
 * 分类标题再抢一次色，整块就没有「哪里可点、哪里是当前值」的落点了。
 * 字号与「字号 / 颜色 / 描边 / 位置」这些行首标签一致，看起来是同一套排版。
 */
@Composable
private fun SubtitleSectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
        color = playerGlass().onGlass,
        // 与 SheetRow 文字对齐：外层 12dp + 这里 4dp = 16dp（见 SheetRow 的注释）
        modifier = Modifier.padding(start = 4.dp),
    )
}

/**
 * 字幕面板每行行首的配置标签（字号 / 颜色 / 描边 / 位置）。
 *
 * 与分类标题（[SubtitleSectionLabel]，主题色 + 粗体）和右侧 chip 的文字
 * （labelSmall + 次要色）区分开：这里用**主文字色 + 半粗**。原来是 labelMedium + 次要色，
 * 和 chip 里未选中项的灰几乎一样，一列看下去标签像是虚的（用户反馈「名称应该加粗或加亮」）。
 */
@Composable
private fun SubtitleRowLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
        // 行首标签**不跟随置灰**：它说明这一行调的是什么，置灰的只有右边不可点的选项。
        // 标签一起压暗，整块会读成「这一节都不存在」，用户反而找不到自己在哪一行。
        color = playerGlass().onGlass,
        maxLines = 1,
        // 与 SheetRow / 分类标题的文字左边缘对齐（外层 12dp + 4dp = 16dp）。
        // width 从 46 减到 42，保证 padding+width 总占位不变、右侧 chip 起点不动。
        modifier = Modifier.padding(start = 4.dp).width(42.dp),
    )
}

@Composable
private fun SubtitleStyleRow(
    label: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    enabled: Boolean = true,
) {
    val glass = playerGlass()
    // 右侧也补 4dp：外层 12 + 这里 4 = 16dp，与左侧文字边缘对称。
    // 否则 chip 横滚到底时会贴到外层 12dp，比左侧 16dp 还靠边，看着左紧右松。
    Row(Modifier.padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        SubtitleRowLabel(label)
        // 侧栏在横屏只占 1/3 屏宽，四个档位的 chip 有可能放不下；
        // 允许横向滑动，比压缩成看不清的小片更可用。
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
            options.forEachIndexed { index, text ->
                GlassOptionChip(
                    text = text,
                    selected = index == selected,
                    enabled = enabled,
                    // 未选中值从 onGlassSecondary（62% 白）提到接近主色：
                    // 62% 白在深色玻璃上偏灰，一眼扫过去参数像是不可用的。
                    unselectedColor = glass.onGlass.copy(alpha = 0.92f),
                    onClick = { onSelect(index) },
                )
            }
        }
    }
}

/**
 * 播放弹窗里的选项片：视觉与原 FilterChip 完全一致（淡底 + 主题色选中），
 * 但按压反馈统一走 [glassPressable] / [PlayerPressFill]，不再用 M3 默认波纹。
 * 波纹在深色玻璃上会铺出一块生硬的圆形水纹，与全站圆角亮片不是同一套反馈。
 */
@Composable
private fun GlassOptionChip(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    unselectedColor: Color = playerGlass().onGlass.copy(alpha = 0.92f),
    onClick: () -> Unit,
) {
    val glass = playerGlass()
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = 32.dp)
            .background(
                when {
                    !enabled -> Color.White.copy(alpha = 0.04f)
                    selected -> glass.accent.copy(alpha = 0.22f)
                    else -> Color.White.copy(alpha = 0.07f)
                },
                shape,
            )
            .glassPressable(
                enabled = enabled,
                radius = 8.dp,
                fillOverride = PlayerPressFill,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = when {
                !enabled -> glass.onGlass.copy(alpha = 0.32f)
                selected -> glass.accent
                else -> unselectedColor
            },
        )
    }
}

/**
 * 字幕延迟：与「位置」同一套读数方式 —— 左边减号、右边加号、中间是当前偏移。
 *
 * 读数写成「+0.5s / -5s / 0s」，不再写「延后 0.5 秒」：一行里已经有加减号，
 * 再加文字说明会把这一行撑得比上面几行高；带正负号的秒数也更容易一眼扫到。
 * 点读数归零，调歪了不用一路按减号。
 *
 * 步长固定 0.5 秒：对不上口型通常差半秒到两秒，0.1 秒要点十下，1 秒又调不准。
 * 这一行**不做长按连发**（[SubtitleStepButton] 的 repeat=false）：每次调整都要
 * 重新写一份字幕文件并重挂，55ms 连发会在一秒内重建十几次，反而卡住。
 */
@Composable
private fun SubtitleDelayRow(valueMs: Long, enabled: Boolean, onChange: (Long) -> Unit) {
    val glass = playerGlass()
    val stepMs = SUBTITLE_SHIFT_STEP_MS
    val limitMs = SUBTITLE_SHIFT_LIMIT_MS
    // 行内自持即时值：写入后要经过渲染层重挂字幕才回流，跟着 flow 走会在连点时读旧值
    var local by remember { mutableStateOf(valueMs) }
    LaunchedEffect(valueMs) { if (valueMs != local) local = valueMs }
    val current = (local / stepMs * stepMs).coerceIn(-limitMs, limitMs)
    Row(Modifier.padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        SubtitleRowLabel("延迟")
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SubtitleStepButton(
                "−",
                enabled = enabled && current > -limitMs,
                repeat = false,
            ) {
                // onChange 收的是**增量**（Playback.shiftSubtitle 在现有偏移上累加），
                // 不是目标值 —— 传目标值会变成 0.5 → 1.5 → 3.5 的翻倍跳跃。
                val next = (current - stepMs).coerceAtLeast(-limitMs)
                if (next != current) {
                    local = next
                    onChange(-stepMs)
                }
            }
            // 归零点击区补到 44dp 高：原先只有 56×字高，点在读数上下空白处没反应
            Box(
                modifier = Modifier
                    .widthIn(min = 56.dp)
                    .heightIn(min = 44.dp)
                    .glassPressable(radius = 8.dp, fillOverride = PlayerPressFill) {
                        if (current != 0L) {
                            local = 0L
                            onChange(-current)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    formatSubtitleShift(current),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge,
                    // 归零读数也用接近主色的亮度：原来 62% 白的「0s」在深色玻璃上
                    // 像灰色占位，用户以为这一行没配好。非零时用主题色已足够区分。
                    color = if (current == 0L) glass.onGlass.copy(alpha = 0.92f) else glass.onGlass,
                )
            }
            SubtitleStepButton(
                "＋",
                enabled = enabled && current < limitMs,
                repeat = false,
            ) {
                val next = (current + stepMs).coerceAtMost(limitMs)
                if (next != current) {
                    local = next
                    onChange(stepMs)
                }
            }
        }
    }
}

/** 延迟读数：正数带 +，负数自带 -，整数秒不显示小数点（+0.5s / -5s / 0s） */
private fun formatSubtitleShift(ms: Long): String {
    if (ms == 0L) return "0s"
    val seconds = ms / 1000f
    val text = if (seconds % 1f == 0f) {
        seconds.toInt().toString()
    } else {
        String.format(java.util.Locale.US, "%.1f", seconds)
    }
    return "${if (ms > 0) "+" else ""}${text}s"
}

/** 字幕延迟步长：0.5 秒一档 */
private const val SUBTITLE_SHIFT_STEP_MS = 500L

/** 字幕延迟上下限：与 Playback.shiftSubtitle 的夹取范围一致 */
private const val SUBTITLE_SHIFT_LIMIT_MS = 60_000L

/**
 * 字幕位置：以默认位置为 0 点的位移，**用画面高度的百分比表示**。
 *
 * 读数形如 `+2%` / `-1%` / `0%`：上是正、下是负，0 就是默认位置。点一下读数回到 0，不用按几十下减号。
 * 用户明确要求保留百分号（`+2%` 比 `+2` 一眼能看出是比例而不是像素）。
 *
 * 为什么不用 px：px 是屏幕像素，同一档位移在不同分辨率、不同屏占比的手机上含义完全不同，
 * 用户也没法凭「+88 px」判断字幕到底在画面哪儿；百分比是相对画面高度的量，换台手机读数不变，
 * 而且和「不能越过顶栏/底栏」这条约束是同一个坐标系。单位写在读数里，不再另占一行。
 *
 * 上下界由渲染层按当前字幕的真实排版几何（文字实测行高 / 位图 cue 定位）实时给出，
 * 随换句与容器尺寸变化更新：字幕上边可贴到屏幕顶沿、下边可贴到屏幕底沿，到界即置灰，
 * 两段共用同一步长，长按速度一致。
 */
@Composable
private fun SubtitleOffsetRow(value: Float, onChange: (Float) -> Unit, enabled: Boolean = true) {
    val glass = playerGlass()
    // 上下界由渲染层按当前字幕的真实排版几何实时给出：上界贴到屏幕顶沿、
    // 下界贴到屏幕底沿，换句/转屏都会重算，读数到界即停。
    // 两段用**同一个步长**，所以读数走一档的位移相同，长按往上和往下速度一致。
    val range by Playback.captionLiftRangeFlow.collectAsStateWithLifecycle()
    val maxUpPct = range.last
    val minDownPct = range.first
    // 行内自持一份即时值：真正落盘要经过 DataStore 写盘 + Flow 回流才回到界面，
    // 长按连发时后一档往往还读到前一档写的旧值，两步互相覆盖 —— 表现就是
    // 长按只前进一档。这里让读数与夹取都走本地状态，落盘只负责持久化与渲染层预览。
    var local by remember { mutableStateOf(value) }
    val currentPct = local.roundToInt().coerceIn(minDownPct, maxUpPct)
    Row(Modifier.padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        SubtitleRowLabel("位置")
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SubtitleStepButton(
                "−",
                enabled = enabled && currentPct > minDownPct,
                onStep = {
                    // 从 local 现读现算：连发时每档都基于上一档的结果，不受重组时序影响
                    val next = (currentPct - 1).coerceAtLeast(minDownPct).toFloat()
                    if (next != local) {
                        local = next
                        onChange(next)
                    }
                },
            )
            // 归零点击区补到 44dp 高：原先只有 56×字高
            Box(
                modifier = Modifier
                    .widthIn(min = 56.dp)
                    .heightIn(min = 44.dp)
                    // 点读数回到默认位置：调歪了不用一路按减号
                    .glassPressable(
                        enabled = enabled,
                        radius = 8.dp,
                        fillOverride = PlayerPressFill,
                    ) { if (currentPct != 0) { local = 0f; onChange(0f) } },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    when {
                        currentPct > 0 -> "+$currentPct%"
                        currentPct < 0 -> "$currentPct%"
                        else -> "0%"
                    },
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge,
                    color = when {
                        !enabled -> glass.onGlass.copy(alpha = 0.38f)
                        currentPct == 0 -> glass.onGlass.copy(alpha = 0.92f)
                        else -> glass.onGlass
                    },
                )
            }
            SubtitleStepButton(
                "＋",
                enabled = enabled && currentPct < maxUpPct,
                onStep = {
                    val next = (currentPct + 1).coerceAtMost(maxUpPct).toFloat()
                    if (next != local) {
                        local = next
                        onChange(next)
                    }
                },
            )
        }
    }
}

/**
 * 图形字幕亮度：0~100% 百分比步进（每档 5%），单击一档、长按连发。
 * 点读数恢复默认亮度 50%（不是 0%：0 是保持片源原样，默认给了一档基础提亮）。
 * 与 [SubtitleOffsetRow] 共用同一套加减号交互，读数与夹取都走本地状态，
 * 不依赖 DataStore 回流。外部值变化（换片/恢复配置）时同步本地读数。
 */
@Composable
private fun SubtitleBrightnessRow(value: Int, onChange: (Int) -> Unit) {
    val glass = playerGlass()
    val resetValue = com.yaoahos.mypureplayer.data.SubtitleDefaults.BITMAP_BRIGHTNESS
    var local by remember { mutableStateOf(value) }
    LaunchedEffect(value) { if (value != local) local = value }
    val current = local.coerceIn(0, 100)
    Row(Modifier.padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        SubtitleRowLabel("亮度")
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SubtitleStepButton(
                "−",
                enabled = current > 0,
                onStep = {
                    val next = (current - 5).coerceAtLeast(0)
                    if (next != local) {
                        local = next
                        onChange(next)
                    }
                },
            )
            // 恢复默认点击区补到 44dp 高：原先只有 56×字高
            Box(
                modifier = Modifier
                    .widthIn(min = 56.dp)
                    .heightIn(min = 44.dp)
                    .glassPressable(radius = 8.dp, fillOverride = PlayerPressFill) {
                        if (current != resetValue) { local = resetValue; onChange(resetValue) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "$current%",
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge,
                    color = glass.onGlass,
                )
            }
            SubtitleStepButton(
                "＋",
                enabled = current < 100,
                onStep = {
                    val next = (current + 5).coerceAtMost(100)
                    if (next != local) {
                        local = next
                        onChange(next)
                    }
                },
            )
        }
    }
}

/**
 * 字幕位置的加减号：单击走一档，**长按连续走**。
 *
 * 从默认位置挪到画面顶部有一千多像素，一次 2dp 要点几十下，肉眼调准基本不可能。
 * 长按进入连续模式后每 55ms 走一档，一秒能挪三十多档，既快又停得住。
 * 实现上不自己算长按：按下先跳一档，再过系统长按时长开始重复 ——
 * 手快点一下就松，效果仍然是「只走一档」，不会误触成一段加速。
 *
 * 两个坑都在这里踩过：
 * - 连发循环要用**最新**的 onStep，否则闭包停在按下那一刻，重复调用只是把同一个
 *   值反复写回去（长按只前进一档）；
 * - `pointerInput` 不能以 enabled 为 key：走到边界时 enabled 翻假会让它重启，
 *   把 `tryAwaitRelease` 取消掉，`pressed` 就永远停在 true，连发循环退不出去，
 *   一直每 55ms 写一次设置、把整行点死。所以改成按下时判断 enabled，
 *   并在到边界（或按钮失效）时自己把 pressed 复位。
 */
@Composable
private fun SubtitleStepButton(
    text: String,
    enabled: Boolean,
    /** 长按是否连发。字幕延迟每次都要重挂字幕，不能连发，传 false */
    repeat: Boolean = true,
    onStep: () -> Unit,
) {
    val glass = playerGlass()
    val longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
    var pressed by remember { mutableStateOf(false) }
    val step by rememberUpdatedState(onStep)
    val liveEnabled by rememberUpdatedState(enabled)
    // 每次进入连发都重新起一轮：pressed 变 false 时这个协程会被直接取消
    LaunchedEffect(pressed) {
        if (!pressed) return@LaunchedEffect
        step()
        if (!repeat) {
            pressed = false
            return@LaunchedEffect
        }
        delay(longPressMs)
        while (liveEnabled) {
            step()
            delay(55L)
        }
        // 已经调到头：把状态收回来，别留一个永不退出的循环
        pressed = false
    }
    // 触控目标补到 44dp：原先只有字形+12/8dp 内边距（约 38×36dp），
    // 点在加减号四周的空白处没反应。用 Box 让字形在固定触控区内居中。
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
            // 与全站玻璃亮片同一节奏：单击、长按连发期间都亮着同一层按压色
            .background(
                PlayerPressFill.copy(alpha = PlayerPressFill.alpha * glassPressLevel(pressed, enabled)),
                RoundedCornerShape(8.dp),
            )
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        if (!liveEnabled) return@detectTapGestures
                        pressed = true
                        // finally：手势被取消（页面关闭、父层抢走事件）也要复位，
                        // 否则 pressed 卡在 true，连发循环就再也不停了
                        try {
                            tryAwaitRelease()
                        } finally {
                            pressed = false
                        }
                    },
                )
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) glass.accent else glass.onGlassSecondary,
        )
    }
}

@Composable
private fun SheetRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    enabled: Boolean = true,
    /** 图标放行尾而不是行首：避免带图标的行把文字推右、和其它行对不齐 */
    iconAtEnd: Boolean = false,
    /** 覆盖图标颜色：次级导航动作（打开字幕文件夹）需要主前景色，不置灰 */
    iconTint: Color? = null,
) {
    // 面板统一是深色玻璃底。选中态同样不再"底色 + 文字 + 勾"三处同色：
    // 底色给一层很淡的强调色，文字保持高对比的白，只有图标与勾用强调色。
    // 三处同色时整行会糊成一块，反而看不出"这一行被选中了"的边界。
    val glass = playerGlass()
    // 本机不支持的轨道仍然列出（否则用户会以为片源没有这条音轨），但降一档灰且不可点。
    val contentColor = if (enabled) glass.onGlass else glass.onGlassSecondary
    Row(
        Modifier
            .fillMaxWidth()
            .background(
                if (selected) glass.selectedFill else Color.Transparent,
                RoundedCornerShape(14.dp),
            )
            .glassPressable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = if (selected) "取消选择" else "选择",
                fillOverride = PlayerPressFill,
            ) { onClick() }
            // 外层 TrackSheet 已给 12dp，这里再留 4dp 让选中背景包住文字；
            // 合计 16dp，与标题/分类标签/行首标签的 16dp 落在同一条竖线。
            // 之前这里给 12dp（合计 22dp）导致轨道文字比"字幕设置"标题明显靠右。
            .padding(horizontal = 4.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null && !iconAtEnd) {
            Icon(
                icon,
                contentDescription = null,
                tint = iconTint ?: if (selected) glass.accent else glass.onGlassSecondary,
            )
            Spacer(Modifier.size(10.dp))
        }
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            color = contentColor,
            modifier = Modifier.weight(1f),
        )
        if (icon != null && iconAtEnd) {
            Icon(
                icon,
                contentDescription = null,
                tint = iconTint ?: if (selected) glass.accent else glass.onGlassSecondary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(8.dp))
        }
        if (selected) {
            Icon(
                Icons.Rounded.Check,
                contentDescription = "当前选中",
                tint = glass.accent,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * 播放中的队列面板：参考 PiliPlus 的「稍后再看 / 分P」面板，
 * 顶栏固定、下方是带缩略图的紧凑列表，当前项用主色强调。
 */
@Composable
private fun QueueSheet(
    queueItems: List<VideoItem>,
    currentIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
    fillHeight: Boolean = false,
) {
    val glass = playerGlass()
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (fillHeight) Modifier.fillMaxHeight() else Modifier.heightIn(max = 560.dp))
            .statusBarsPadding()
            .padding(horizontal = 8.dp)
            .padding(top = 8.dp, bottom = 18.dp),
    ) {
        // 标题样式与其余浮层完全一致（GlassPanelHeader），不再各写各的
        GlassPanelHeader(
            title = "播放列表",
            subtitle = "共 ${queueItems.size} 个视频",
            inset = 8.dp,
        )
        Spacer(Modifier.height(8.dp))
        // 播放顺序已独立到控制条按钮，播放列表只负责列视频，两者互不嵌套。
        //
        // **打开时滚到正在播的那一条**：面板固定从第 0 项开始渲染，一集连着一集看时
        // 当前条目可能在几十项之后，用户得手动翻半天才找得到（他说的「打开播放列表
        // 不在正在播放的视频位置，还需要手动去翻」）。这里在首次组合时就定位过去，
        // 并且不带动画 —— 面板刚滑进来，列表同时滚动看起来像两段动画打架。
        val listState = rememberLazyListState()
        LaunchedEffect(queueItems.size, currentIndex) {
            if (currentIndex >= 0 && currentIndex < queueItems.size) {
                // 往上留两条：选中项贴着面板顶边时看不出上下文
                listState.scrollToItem((currentIndex - 2).coerceAtLeast(0))
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(queueItems.size, key = { queueItems[it].id }) { index ->
                val item = queueItems[index]
                val selected = index == currentIndex
                val tint = if (selected) glass.accent else glass.onGlass
                // 长按展开完整文件名挂在整行上（配合 glassPressable 的 combinedClickable）。
                // 过去给标题 Text 单独做 pointerInput(detectTapGestures(onLongPress=...))，
                // 它会消费掉普通点击事件，导致手机竖屏时只有缩略图那一块能点、整行文字点不动；
                // 平板因为布局宽度不同用户容易点到图位，所以没暴露。改为整行统一处理。
                var titleExpanded by remember(item.id) { mutableStateOf(false) }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(
                            if (selected) glass.selectedFill
                            else Color.Transparent,
                            RoundedCornerShape(16.dp),
                        )
                        .glassPressable(
                            role = Role.Button,
                            radius = 16.dp,
                            onClickLabel = "播放",
                            fillOverride = PlayerPressFill,
                            onLongClick = { titleExpanded = !titleExpanded },
                        ) { onSelect(index) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 缩略图从 104×60 收到 88×50：面板只有 310dp 上下，
                    // 原来一张图就吃掉三分之一，右边的文件名被挤成
                    // "VID_20220814_145 / 152" 这种从中间断开的碎片，
                    // 序号也贴着文字没有呼吸。缩小预览图把宽度还给标题。
                    Box(Modifier.size(width = 84.dp, height = 48.dp)) {
                        VideoThumb(item, Modifier.fillMaxSize(), cornerRadius = 9.dp)
                        val duration = Thumbnails.displayDuration(item)
                        if (duration > 0L) {
                            DurationBadge(
                                Formats.formatDuration(duration),
                                Modifier.align(Alignment.BottomEnd).padding(2.dp),
                            )
                        }
                    }
                    Spacer(Modifier.size(9.dp))
                    Column(Modifier.weight(1f)) {
                        // 长文件名两行放不下：长按整行显示完整名称（触屏可靠）
                        Text(
                            item.title,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tint,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = if (titleExpanded) 8 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // 只在选中项显示状态标识
                        if (selected) {
                            Spacer(Modifier.height(3.dp))
                            Text(
                                "正在播放",
                                style = MaterialTheme.typography.labelSmall,
                                color = glass.accent.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.size(6.dp))
                    // 序号右对齐并给一个最小宽度：三位数（105）和一位数（3）
                    // 都在同一条竖线上收尾，不会随条目不同左右跳
                    Text(
                        "${index + 1}",
                        style = MaterialTheme.typography.labelSmall,
                        color = tint.copy(alpha = 0.75f),
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(min = 18.dp),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 音量手势映射

/** 右侧竖滑一次手势解出的目标状态：系统媒体音量档位 + 软件增强刻度（0..2，每 1 = +6 dB） */
internal data class VolumeGestureLevel(val volume: Int, val boost: Float)

/**
 * 从起手状态沿竖向滑动量 [travel]（上滑为正，单位=屏高）连续推算音量与增强。
 *
 * 上滑先补系统音量余量（0.55 屏高），再补软件增强余量（0.45 屏高）；下滑顺序相反。
 * 系统音量与增强是两个独立自由度，硬件音量键可以把系统音量降下来而不动目录里的增强，
 * 因此必须双向从各自当前值推进，保证 travel=0 时结果恰等于起手值、全程单调无跳变。
 */
internal fun volumeGestureLevel(
    baseVolume: Int,
    maxVolume: Int,
    baseBoost: Float,
    travel: Float,
): VolumeGestureLevel {
    val max = maxVolume.coerceAtLeast(1)
    val volumeSpan = 0.55f
    val boostSpan = 0.45f
    var volume = baseVolume.coerceIn(0, max).toFloat()
    var boost = baseBoost.coerceIn(0f, 2f)
    if (travel >= 0f) {
        var rest = travel
        val volumeRoom = (1f - volume / max) * volumeSpan
        val useVolume = minOf(rest, volumeRoom)
        volume += useVolume / volumeSpan * max
        rest -= useVolume
        val boostRoom = (1f - boost / 2f) * boostSpan
        boost += minOf(rest, boostRoom) / boostSpan * 2f
    } else {
        var rest = -travel
        val boostRoom = (boost / 2f) * boostSpan
        val useBoost = minOf(rest, boostRoom)
        boost -= useBoost / boostSpan * 2f
        rest -= useBoost
        val volumeRoom = (volume / max) * volumeSpan
        volume -= minOf(rest, volumeRoom) / volumeSpan * max
    }
    return VolumeGestureLevel(
        volume.roundToInt().coerceIn(0, max),
        boost.coerceIn(0f, 2f),
    )
}

// ---------------------------------------------------------------- 亮度与窗口

/**
 * 手势起手亮度（0.02..1）。
 *
 * 优先沿用窗口已有覆盖；跟随系统时，手动模式读系统亮度作起点；
 * 自动亮度下公开 API 拿不到当前实际背光（DisplayManager.getBrightness 是 @hide 且要
 * CONTROL_DISPLAY_BRIGHTNESS 权限），取 0.5 作为中性起点，由窗口覆盖接管后续调节。
 */
private fun Activity?.currentBrightness(): Float {
    val activity = this ?: return 0.5f
    val override = activity.window.attributes.screenBrightness
    if (override >= 0f) return override.coerceIn(BRIGHTNESS_MIN, 1f)
    val auto = runCatching {
        Settings.System.getInt(
            activity.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
        ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    }.getOrDefault(false)
    if (auto) return 0.5f
    return runCatching {
        Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
    }.getOrDefault(0.5f).coerceIn(BRIGHTNESS_MIN, 1f)
}

/** 窗口亮度下限：1%，与 VLC Android `changeBrightness` 一致；0% 会让窗口里 HUD 也全黑，无法盲滑找回 */
private const val BRIGHTNESS_MIN = 0.01f

/**
 * 写窗口亮度覆盖（0.01..1），不申请 WRITE_SETTINGS、不改系统亮度、不用黑色遮罩。
 *
 * 黑色遮罩只能减光，无法把亮度推过系统自动亮度当前值，HUD 百分比也不是真实背光；
 * AOSP PowerManagerService 在收到有效窗口覆盖时会让自动亮度暂时让位，因此
 * 1%~100% 双向可调。Just Player / VLC / mpv-android / Next Player 均采用此做法。
 */
private fun Activity?.applyBrightness(value: Float) {
    val window = this?.window ?: return
    val params = window.attributes
    params.screenBrightness = value.coerceIn(BRIGHTNESS_MIN, 1f)
    window.attributes = params
}

/** 退出播放页必须还原为「跟随系统」，否则窗口亮度会污染应用里其它页面 */
private fun Activity?.resetWindowBrightness() {
    val window = this?.window ?: return
    val params = window.attributes
    if (params.screenBrightness < 0f) return
    params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    window.attributes = params
}

@Composable
private fun RestoreBrightnessOnExit() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        onDispose { view.context.findActivity().resetWindowBrightness() }
    }
}

@Composable
private fun ImmersiveFullScreen() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        val activity = view.context.findActivity()
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = view.context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

private fun Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/**
 * 播放页底部「时间 + 进度条」行：唯一订阅 200ms 进度流的地方。
 *
 * 拆成独立子组合后，进度更新只重组这一行（几个 Text 与一条 Canvas），
 * 不再每 200ms 重组整个 PlayerScreen 的控件树与 LaunchedEffect。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerTimeRow(
    playbackPosition: androidx.compose.runtime.State<Long>,
    switching: Boolean,
    frozenPosition: Long,
    scrubbingState: androidx.compose.runtime.MutableState<Float?>,
    duration: Long,
    durationReady: Boolean,
    barLandscape: Boolean,
    showRemaining: Boolean,
    onToggleRemaining: () -> Unit,
    accent: Color,
) {
    val scrubbing = scrubbingState.value
    val livePosition = playbackPosition.value
    val currentPosition = if (switching) frozenPosition else livePosition
    val fraction = scrubbing ?: if (durationReady) (currentPosition.toFloat() / duration) else 0f
    val shownPosition = scrubbing?.let { (it * duration).toLong() } ?: currentPosition
                // ------------------------------------------------ 时间 + 进度条
                // 这一行不参与刘海避让：两种朝向都用 TimeRowInset 贴边，
                // 左侧「已播」与右侧「总时长」在屏幕上的左右留白才一样宽。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TimeRowInset),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        // 左侧固定显示已播时长。切换成「剩余」的开关移到右侧总时长上：
                        // 这两个读数本来就在一起，点右边换口径比点左边更顺手
                        Formats.formatDuration(shownPosition),
                        color = Color.White,
                        // 固定列宽 + **文字居中**：列内余白平分到两侧，
                        // 两段空隙因此恒等（见 [TimeColumnWidth] 的推导）；
                        // 列宽固定则切换「剩余」时进度条一点都不动。
                        modifier = Modifier.width(TimeColumnWidth),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        style = if (barLandscape) {
                            MaterialTheme.typography.labelSmall
                        } else {
                            MaterialTheme.typography.labelMedium
                        },
                    )
                    BoxWithConstraints(
                        // 时间、轨道、圆点必须在同一条水平线上（2026-12-15 用户反馈：
                        // 「进度条与两端时间还有显示圆点是一个整体」）。
                        // 上一版把 contentAlignment 改成 BottomCenter 让轨道贴底，
                        // 而圆点仍垂直居中 —— 那个悬在轨道上方的白点就是这么来的。
                        // 现在改回 Center：三者共用同一条中线，也与两侧时间对齐。
                        // 「往下一点」由外层整行统一下移实现，相对关系不变。
                        Modifier
                            .weight(1f)
                            .height(32.dp)
                            .padding(horizontal = TimeBarGap),
                        contentAlignment = Alignment.Center,
                    ) {
                        // 轨道与进度自己画，不再用 LinearProgressIndicator。
                        //
                        // 它的圆头端帽在进度为 0（加载中、刚起播）时会画成一枚实心圆点：
                        // 「零长度线段 + Round cap」在 Skia 里就是一个直径等于线宽的圆。
                        // 用户看到的「进度条上莫名其妙有个圆点」就是它 —— 位置在左端时像
                        // 起点多一颗点，进度到 100% 时又像终点多一颗点。
                        // 自绘之后进度为 0 就真的什么都不画。
                        Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                            val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f)
                            drawRoundRect(
                                color = Color.White.copy(alpha = 0.22f),
                                cornerRadius = radius,
                                size = size,
                            )
                            val w = size.width * fraction.coerceIn(0f, 1f)
                            if (w > 0.6f) {
                                drawRoundRect(
                                    color = accent,
                                    cornerRadius = radius,
                                    size = androidx.compose.ui.geometry.Size(w, size.height),
                                )
                            }
                        }
                        // 滑块头改成自己摆位，不再交给 Slider 的 thumb 槽。
                        //
                        // 之前把 12dp 的圆放在 thumb 槽里：M3 按自己那套 20dp 拇指尺寸
                        // 计算摆放偏移（槽位高度、轨道内缩都按 20dp 算），12dp 的圆被
                        // 顶到轨道上面，于是"圆点和进度条不居中"。用户连续两轮都能看出来。
                        // 现在圆点的位置由 fraction 直接算：轨道两端各让半个圆点，
                        // 100% 时圆心正好落在轨道右端，0% 落在左端，垂直方向与 6dp 轨道同心。
                        //
                        // 只在知道总时长后才画：长度未知时这一枚点既拖不动也说明不了位置，
                        // 只会被当成"进度条上多余的圆点"（用户："进度条终点为什么有个圆点"）。
                        if (durationReady) {
                            val travel = (maxWidth - 12.dp).coerceAtLeast(0.dp)
                            Box(
                                Modifier
                                    .align(Alignment.CenterStart)
                                    .offset(x = travel * fraction.coerceIn(0f, 1f))
                                    .size(12.dp)
                                    .background(Color.White, CircleShape),
                            )
                        }
                        PlayerGlassPress {
                            Slider(
                                value = fraction.coerceIn(0f, 1f),
                                onValueChange = { scrubbingState.value = it },
                                onValueChangeFinished = {
                                    // 必须读实时 State 而不是参数快照：点击轨道时 onValueChange 与
                                    // onValueChangeFinished 在同一帧内连续触发，参数尚未重组，
                                    // 读参数会得到 null，表现为「进度条点不动」
                                    scrubbingState.value?.let {
                                        if (durationReady) Playback.seekTo((it * duration).toLong())
                                    }
                                    scrubbingState.value = null
                                },
                                // 长度未知时不让拖：拖了也只能定位到 0
                                enabled = durationReady,
                                // 拇指只负责手势，视觉由上面那枚自绘圆点承担
                                thumb = {},
                                colors = SliderDefaults.colors(
                                    thumbColor = Color.Transparent,
                                    activeTrackColor = Color.Transparent,
                                    inactiveTrackColor = Color.Transparent,
                                ),
                                modifier = Modifier.matchParentSize(),
                            )
                        }
                    }
                    // 右侧总时长点击区补成一整格（50dp 宽 × 32dp 高，与进度条同高）：
                    // 原先 clickable 挂在 Text 上，可点区只有文字本身那一条（约 18dp 高），
                    // 点在字上方/下方没反应。高度取 32dp 与同行进度条一致，不撑高底栏。
                    Box(
                        modifier = Modifier
                            // 与左列同一套规则：固定列宽 + 文字居中，两段空隙恒等。
                            .width(TimeColumnWidth)
                            .height(32.dp)
                            .glassPressable(radius = 8.dp, fillOverride = PlayerPressFill) {
                                if (durationReady) onToggleRemaining()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            // 右侧在「总时长」与「剩余」之间切换：点一下变 -12:34，
                            // 长片拖进度时更好判断还剩多少；再点回到总时长
                            when {
                                !durationReady -> "--:--"
                                showRemaining ->
                                    "-" + Formats.formatDuration((duration - shownPosition).coerceAtLeast(0L))
                                else -> Formats.formatDuration(duration)
                            },
                            color = if (durationReady) Color.White else Color.White.copy(alpha = 0.6f),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            style = if (barLandscape) {
                                MaterialTheme.typography.labelSmall
                            } else {
                                MaterialTheme.typography.labelMedium
                            },
                        )
                    }
                }

}
