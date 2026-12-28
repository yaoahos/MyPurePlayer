package com.yaoahos.mypureplayer.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yaoahos.mypureplayer.data.AddVideosResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * 提示语义。只影响配色与停留时长，不改变任何业务逻辑。
 * 判定顺序「失败优先」，避免「已删除 0 项，操作失败」被误判为成功。
 *
 * [PROGRESS] 是唯一的常驻型：表示「正在做一件要等的事」，不会自动消失，
 * 由调用方在结束（成功或失败）时显式 [Notice.clearProgress] 撤掉。
 */
enum class NoticeTone { INFO, SUCCESS, WARN, ERROR, PROGRESS }

data class NoticeMessage(
    val id: Long,
    val text: String,
    val tone: NoticeTone,
)

/**
 * 全局提示出口。原先散落各处的 Toast 统一走这里：
 * 顶部浮层、不黑底、不占位、不打断操作，点一下也能立刻关掉。
 */
object Notice {

    private val counter = AtomicLong(0L)

    private val _message = MutableStateFlow<NoticeMessage?>(null)
    val message: StateFlow<NoticeMessage?> = _message.asStateFlow()

    /**
     * 同一条消息只交给一个 NoticeHost 渲染。
     *
     * 独立窗口 AlertDialog 内会另挂一个 NoticeHost（根部 NoticeOverlay 会被它盖住），
     * 两个宿主若各自订阅同一条消息，用户就会看到两条一模一样的顶部提示。
     * 由宿主按优先级认领：弹窗内 priority=1、根部 priority=0，
     * 高优先级宿主后组合时抢占，低优先级宿主自动隐藏。
     */
    data class RenderOwner(val messageId: Long, val hostId: Long, val priority: Int)

    private val _owner = MutableStateFlow<RenderOwner?>(null)
    val owner: StateFlow<RenderOwner?> = _owner.asStateFlow()
    private val hostSeq = AtomicLong(0L)
    fun nextHostId(): Long = hostSeq.incrementAndGet()

    @Synchronized
    fun claim(messageId: Long, hostId: Long, priority: Int): Boolean {
        val cur = _owner.value
        if (cur != null && cur.messageId == messageId && cur.priority > priority) return false
        _owner.value = RenderOwner(messageId, hostId, priority)
        return true
    }

    /**
     * 显式语气，不再靠中文文案关键词猜测（换语言/改文案都会导致语气错乱）。
     * 调用方用 info/success/warn/error 语义方法，或显式传入 tone。
     */
    /**
     * 同一句话在去重窗口内只弹一次。
     *
     * 连点、批量操作、多个页面同时刷新时，同一句「已加入 3 个视频」会在几秒内
     * 反复出现三四次，看起来像"每次都没生效"。这里按「文案 + 语气」做 1.2 秒去重：
     * 只是不重复显示，不影响业务本身。
     */
    private val lastShown = java.util.concurrent.atomic.AtomicReference<Pair<String, NoticeTone>?>(null)
    private val lastShownAt = java.util.concurrent.atomic.AtomicLong(0L)
    private const val DEDUPE_WINDOW_MS = 1_200L

    fun show(text: String, tone: NoticeTone) {
        if (text.isBlank()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val key = text to tone
        val prev = lastShown.get()
        // 错误提示窗口收紧：连续在不同表单点出同一句同名错误时，后一次也要看得到
        val window = if (tone == NoticeTone.ERROR) 400L else DEDUPE_WINDOW_MS
        if (prev == key && now - lastShownAt.get() < window) return
        lastShown.set(key)
        lastShownAt.set(now)
        _message.value = NoticeMessage(counter.incrementAndGet(), text, tone)
    }

    fun info(text: String) = show(text, NoticeTone.INFO)
    fun success(text: String) = show(text, NoticeTone.SUCCESS)
    fun warn(text: String) = show(text, NoticeTone.WARN)
    fun error(text: String) = show(text, NoticeTone.ERROR)

    /**
     * 常驻的「正在连接 / 正在处理」提示，不自动消失。
     *
     * 起播前的 SMB 预检最长会等两秒多（服务器关机、Wi-Fi 半死）。这段时间如果
     * 屏幕上什么都没有，用户看到的就是「点了没反应」，然后突然弹一个超时 ——
     * 等待是看不见的，提示又来得莫名其妙。这里给一个带转圈的顶部提示，
     * 由调用方在 [BUSY_SHOW_DELAY_MS] 之后才调用，秒连的场景不会闪一下。
     */
    fun progress(text: String) {
        if (text.isBlank()) return
        // 进度条与结果提示是两件事，不清掉去重记录会导致紧接着的结果提示被吞
        lastShown.set(null)
        _message.value = NoticeMessage(counter.incrementAndGet(), text, NoticeTone.PROGRESS)
    }

    /**
     * 撤掉 [progress]，但只撤进度条那一条。
     *
     * 不加判断会连刚弹出的成功 / 错误提示一起清掉：预检失败时流程是
     * 「先撤转圈、再弹错误」，顺序一换就看不到错误原因了。
     */
    fun clearProgress() {
        _message.value?.takeIf { it.tone == NoticeTone.PROGRESS }?.let { _message.value = null }
    }

    /**
     * 「加入播放列表」的统一反馈。
     *
     * 四个入口（本地、本地选择器、网络目录、历史记录、播放列表详情）共用这一处，
     * 避免同一个动作在不同页面给出不同说法。三种结果必须分开说：
     *  - 列表被删：「已不存在」，用户该重新选一个；
     *  - 全部重复：「已在列表中」，不是错误，别用红字吓人；
     *  - 部分重复：报新增数 + 跳过数，用户才知道为什么数量变少。
     */
    /** 「加入正在播放」的统一反馈：四个入口共用一句，避免各写各的、数量对不上。 */
    fun queueAdd(count: Int) {
        if (count <= 0) {
            warn("没有可加入的视频")
        } else {
            success("已加入「正在播放」$count 个视频")
        }
    }

    fun playlistAdd(name: String, result: AddVideosResult) {
        when {
            result.missing -> error("「$name」已不存在")
            result.added > 0 && result.duplicates == 0 ->
                success("已加入「$name」${result.added} 个视频")

            result.added > 0 ->
                success("已加入「$name」${result.added} 个，${result.duplicates} 个已在列表中")

            result.duplicates > 0 -> warn("所选视频已在「$name」中")
            else -> warn("没有可加入的视频")
        }
    }

    fun dismiss(id: Long) {
        // 只关掉「还在显示的那一条」，避免旧提示的超时把新提示顶掉
        _message.value?.takeIf { it.id == id }?.let { _message.value = null }
    }

    /**
     * 切换页面时撤掉当前提示：上一条消息说的是上一个页面里做的事，
     * 留到新页面会让人以为新页面也出了同样的问题（用户 2026-12-09 要求）。
     *
     * 同时清掉去重记录，保证新页面紧接着发的同文案提示不会被 1.2 秒窗口吞掉。
     */
    fun clear() {
        _message.value = null
        _owner.value = null
        lastShown.set(null)
        lastShownAt.set(0L)
    }
}

/**
 * 停留时长：够读完一遍就走，不占着顶部。
 *
 * 原先按 60ms/字叠加、外加最多 4 秒，长句能停到 6 秒 —— 它盖在标题栏和工具栏上方，
 * 停留过久会挡住正在看的按钮。中文阅读约 5 字/秒，按 40ms/字给余量即可，
 * 上限收到 1.2 秒，最长不超过 3.2 秒。错误提示多给 0.6 秒，因为需要看清原因。
 */
private fun NoticeTone.durationFor(length: Int): Long {
    // 进度条由调用方决定何时撤，不能被超时逻辑顺手清掉
    if (this == NoticeTone.PROGRESS) return Long.MAX_VALUE
    val base = if (this == NoticeTone.ERROR) 2_000L else 1_400L
    return base + (length * 40L).coerceAtMost(1_200L)
}

/**
 * 语义色分深浅两套：只给单色背景硬配一套色值在另一侧对比度不达标。
 *
 * INFO 不再写死蓝色，直接用当前主题的强调色 —— 换了青碧/松绿主题，
 * 普通提示却还是一条蓝边，那块提示就成了画面上唯一不属于这套配色的东西。
 */
@Composable
private fun NoticeTone.accent(): Color {
    val cs = MaterialTheme.colorScheme
    val dark = cs.isDarkScheme()
    return when (this) {
        NoticeTone.ERROR -> if (dark) Color(0xFFFF8A8A) else Color(0xFFD32F2F)
        NoticeTone.SUCCESS -> if (dark) Color(0xFF5FDC9E) else Color(0xFF12855B)
        NoticeTone.WARN -> if (dark) Color(0xFFFFC46B) else Color(0xFFB26A00)
        NoticeTone.INFO -> cs.accentColor(dark)
        // 等待不是「消息」，用主题强调色即可：它不该像错误 / 警告那样抢注意力
        NoticeTone.PROGRESS -> cs.accentColor(dark)
    }
}

/**
 * 顶部提示浮层：圆角卡片 + 语义色图标，宽度受限、自动消失、点一下也能关。
 * 它只是叠在内容上方的一小块，不整屏遮罩，所以不影响继续操作。
 *
 * 配色是三层叠出来的，缺一层都会"只是贴了张色纸"：
 *   1) 玻璃底（panelStrong）——与全站卡片同一种材质，浮在列表上是同一层东西；
 *   2) 语义色薄纱（上浓下淡 10% → 3%）——让卡片**本身**带上该提示类别的颜色，
 *      而不是只有一条边框在喊"我是错误"；
 *   3) 顶部一层白高光 + 上亮下暗的描边——这才是"玻璃片"的边缘，纯色边框没有厚度。
 * 阴影也用语义色而不是主题色：卡片底下的光晕和它的内容是一个颜色。
 */
@Composable
fun NoticeHost(modifier: Modifier = Modifier, priority: Int = 0) {
    val hostId = remember { Notice.nextHostId() }
    val incoming by Notice.message.collectAsStateWithLifecycle()
    val owner by Notice.owner.collectAsStateWithLifecycle()
    var shown by remember { mutableStateOf<NoticeMessage?>(null) }
    var visible by remember { mutableStateOf(false) }

    // 高优先级宿主（独立窗口弹窗内）抢占渲染权，根部宿主随即隐藏
    LaunchedEffect(incoming?.id) {
        val msg = incoming ?: return@LaunchedEffect
        Notice.claim(msg.id, hostId, priority)
    }
    LaunchedEffect(owner?.messageId, owner?.hostId, incoming?.id) {
        val owned = incoming?.takeIf {
            owner?.messageId == it.id && owner?.hostId == hostId
        }
        shown = owned
        visible = owned != null
    }

    LaunchedEffect(shown?.id) {
        val current = shown ?: return@LaunchedEffect
        // 进度条没有「停留时长」：撤不撤由业务决定，不能被超时顺手清掉
        if (current.tone == NoticeTone.PROGRESS) return@LaunchedEffect
        delay(current.tone.durationFor(current.text.length))
        Notice.dismiss(current.id)
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(150)) + slideInVertically(tween(200)) { -it / 2 },
        exit = fadeOut(tween(140)) + slideOutVertically(tween(160)) { -it / 2 },
        modifier = modifier,
    ) {
        val message = shown ?: return@AnimatedVisibility
        val accent = message.tone.accent()
        val glass = appGlass()
        val shape = RoundedCornerShape(16.dp)
        Box(
            Modifier
                .widthIn(max = 560.dp)
                .shadow(
                    elevation = if (glass.isDark) 8.dp else 10.dp,
                    shape = shape,
                    ambientColor = accent.copy(alpha = 0.22f),
                    spotColor = accent.copy(alpha = 0.30f),
                )
                // 每层显式带 shape：clip 建的离屏图层边界是方的，圆角外会漏直角
                .background(glass.panelStrong, shape)
                // 语义色薄纱：卡片自己是"带一点该类别颜色"的玻璃，不是一个白底贴上彩边
                .background(
                    Brush.verticalGradient(
                        listOf(
                            accent.copy(alpha = if (glass.isDark) 0.16f else 0.10f),
                            accent.copy(alpha = if (glass.isDark) 0.05f else 0.03f),
                        ),
                    ),
                    shape,
                )
                // 顶部高光：与卡片、输入框用**同一个衰减点**（30% 处归零），不再整片泛白。
                // 这里以前只给两种颜色、没给 stop，渐变会从卡片顶端一路抹到底部，
                // 短提示（如「已刷新」）看起来就是一块发灰的贴纸 —— 全站唯一一处
                // 光感方向不同的面。改成 30% 衰减后，它和列表卡片读作同一层材质。
                .background(
                    Brush.verticalGradient(
                        0f to Color.White.copy(alpha = if (glass.isDark) 0.10f else 0.16f),
                        GLASS_TOP_LIGHT_STOP to Color.Transparent,
                    ),
                    shape,
                )
                .border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(
                        listOf(
                            accent.copy(alpha = 0.46f),
                            accent.copy(alpha = 0.12f),
                        ),
                    ),
                    shape = shape,
                )
                .glassPressable(radius = 16.dp) { Notice.dismiss(message.id) }
                .padding(horizontal = 13.dp, vertical = 11.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(26.dp)
                        .background(accent.copy(alpha = 0.14f), CircleShape)
                        .border(1.dp, accent.copy(alpha = 0.28f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (message.tone == NoticeTone.PROGRESS) {
                        // 转圈代替图标：这一条表达的是「还在进行」，静态图标会让人以为已经结束
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = accent,
                        )
                    } else {
                        Icon(
                            when (message.tone) {
                                NoticeTone.ERROR -> Icons.Rounded.ErrorOutline
                                NoticeTone.SUCCESS -> Icons.Rounded.CheckCircle
                                NoticeTone.WARN -> Icons.Rounded.Info
                                else -> Icons.Rounded.Info
                            },
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Text(
                    text = message.text,
                    fontSize = MaterialTheme.typography.bodySmall.fontSize,
                    fontWeight = FontWeight.Medium,
                    lineHeight = MaterialTheme.typography.bodySmall.lineHeight,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
        }
    }
}

/**
 * 把提示浮层固定在屏幕顶部中央。
 *
 * **不能用 `statusBarsPadding()`**：它取的是「可见」inset，进入播放页隐藏系统栏后
 * 立刻变成 0，提示条就往上蹦一截 —— 这正是用户说的「进入播放界面的顶部续播提示
 * 还会上移一下」。续播提示恰好是在起播那一刻发出的，系统栏也正好在那一两百毫秒里
 * 收起，两个动画叠在一起，看起来就是提示条自己抖了一下。
 *
 * 改成**记住观测到过的最大 inset**：系统栏收起来时保留原来的高度，重新露出来时
 * 也不会再动。提示条是浮层，它贴着"状态栏应该在的位置"比真正贴着物理顶边更稳，
 * 而且在两种状态下位置一致 —— 不动的浮层比"精确贴边但会跳"的浮层更像系统 UI。
 */
@Composable
fun NoticeOverlay() {
    val rawTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    // 只增不减：系统栏隐藏时回落到 0，但这里继续用记下来的高度
    var stableTop by remember { mutableStateOf(rawTop) }
    LaunchedEffect(rawTop) {
        if (rawTop > stableTop) stableTop = rawTop
    }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = stableTop)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        NoticeHost()
    }
}
