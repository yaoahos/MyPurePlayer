package com.yaoahos.mypureplayer.ui.player

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.ui.graphics.vector.ImageVector
import com.yaoahos.mypureplayer.data.PlayModes
import com.yaoahos.mypureplayer.data.PlayerUiState

/** 按钮归属哪一栏。HIDDEN 表示不在任何一栏的默认排序里 */
enum class BarSlot { TOP, BOTTOM, HIDDEN }

/**
 * 播放页控制栏上的一个动作。
 *
 * 每栏默认只平铺几个高频动作，其余进「更多」，用户还能在「编辑控制栏」里自己排序、
 * 自己决定某个动作放上栏还是下栏。
 *
 * [key] 是持久化用的稳定标识，改动会丢用户的自定义布局，不要重命名。
 *
 * 三个「默认」标志要分清楚：
 * - [defaultBar]：没被用户改过时，它排在哪一栏的序里（也决定它进哪个「更多」）；
 * - [defaultHidden]：默认就不平铺（A-B、镜像这类偶尔改一次的）；
 * - [hiddenInPortrait]：只在竖屏默认收起 —— 竖屏控制条本来就窄，这些不是竖屏高频操作。
 *   用户手动排过序之后，「默认」不再参与计算，尊重用户的选择。
 */
enum class PlayerAction(
    val key: String,
    val label: String,
    val defaultBar: BarSlot,
    val defaultHidden: Boolean = false,
    val hiddenInPortrait: Boolean = false,
) {
    CAST("cast", "投屏到电视", BarSlot.TOP),
    AUDIO("audio", "后台播放音频", BarSlot.TOP, hiddenInPortrait = true),
    // 静音占了解码方式原来的顶栏位置；解码方式收进「更多」，默认不再平铺。
    MUTE("mute", "静音", BarSlot.TOP),
    DECODE("decode", "解码方式", BarSlot.HIDDEN),
    // 竖屏顶栏默认收起字幕：竖屏只有 4 个高频位，字幕与音轨进「更多」即可
    SUBTITLE("subtitle", "字幕与音轨", BarSlot.TOP, hiddenInPortrait = true),
    INFO("info", "视频详情", BarSlot.TOP),

    QUEUE("queue", "播放列表", BarSlot.BOTTOM),
    PLAY_MODE("playmode", "播放顺序", BarSlot.BOTTOM),
    SPEED("speed", "播放速度", BarSlot.BOTTOM),
    SCALE("scale", "画面比例", BarSlot.BOTTOM, hiddenInPortrait = true),
    AB("ab", "A-B 循环", BarSlot.BOTTOM, defaultHidden = true),
    // 镜像紧跟在 A-B 之后：两者都是「画面内容层面的开关」，在「更多」里挨着排，
    // 用户把它挪到栏上时也自然落在 A-B 右边
    MIRROR("mirror", "镜像画面", BarSlot.BOTTOM, defaultHidden = true),
    PIP("pip", "小窗播放", BarSlot.BOTTOM, hiddenInPortrait = true),
    ROTATE("rotate", "旋转屏幕", BarSlot.BOTTOM),
    ;

    companion object {
        fun of(key: String): PlayerAction? = entries.firstOrNull { it.key == key }

        /** 某一栏在「默认布局」下要平铺的动作，随屏幕方向变化 */
        fun defaults(slot: BarSlot, portrait: Boolean): List<PlayerAction> = entries.filter {
            it.defaultBar == slot &&
                !it.defaultHidden &&
                !(portrait && it.hiddenInPortrait)
        }

        /** 用户把某一栏清空时写这个哨兵：空串的语义是「从没用过默认布局」，两者不能混 */
        const val NONE = "none"

        /**
         * 解析设置里存的逗号串。
         *
         * 空串 = 用默认布局（并按可用宽度自动收起）；解析不出任何有效项也回落默认，
         * 这样即使以后删掉某个动作，用户的旧配置也不会把整栏清空。
         */
        fun parse(raw: String, slot: BarSlot, portrait: Boolean = false): List<PlayerAction> {
            if (raw.isBlank()) return defaults(slot, portrait)
            if (raw == NONE) return emptyList()
            var list = raw.split(',').mapNotNull { of(it.trim()) }
            // 老用户存过的顶栏布局里还写着 decode：静音就是来占这个位置的，
            // 原位替换，既不丢用户排好的顺序，也不用让用户手动去编辑控制栏。
            // decode 本身已改到 HIDDEN，会自动出现在「更多」里。
            if (slot == BarSlot.TOP && MUTE !in list) {
                list = if (DECODE in list) {
                    list.map { if (it == DECODE) MUTE else it }
                } else {
                    // 更老的自定义布局连 decode 都没有：插在音频后面（没有音频就放最前）。
                    // 静音是这次新增的高频动作，不能因为用户存过布局就永远见不到。
                    val at = list.indexOf(AUDIO)
                    list.toMutableList().apply { add(if (at >= 0) at + 1 else 0, MUTE) }
                }
            }
            return if (list.isEmpty()) defaults(slot, portrait) else list.distinct()
        }

        fun encode(list: List<PlayerAction>): String =
            if (list.isEmpty()) NONE else list.joinToString(",") { it.key }

        /**
         * 「更多」里该出现什么：**所有还没有平铺到栏上的动作**。
         *
         * 两条硬要求决定的：
         * 1. 下栏不再有独立的「更多」，底栏被挤出去的动作必须有地方点，否则等于功能消失；
         * 2. 用户明确要求「更多里显示的按钮要全，不能隐藏」。
         * 所以这里只排除当前上下栏已经画出来的那些，剩下的全列，一个不落。
         */
        fun overflowOf(shown: Collection<PlayerAction>): List<PlayerAction> =
            entries.filter { it !in shown }

        /**
         * 「更多」的排序：用户在「更多」里拖过的按存下来的来。
         *
         * 存的串只当偏好、不当唯一真相：已经被挪到栏上的动作剔除，以后新增的动作
         * 自动补在末尾 —— 否则升级后新按钮不会出现在「更多」里。
         */
        fun hiddenOf(
            top: Collection<PlayerAction>,
            bottom: Collection<PlayerAction>,
            raw: String,
        ): List<PlayerAction> {
            val rest = entries.filter { it !in top && it !in bottom }
            if (raw.isBlank()) return rest
            val saved = raw.split(',').mapNotNull { of(it.trim()) }.filter { it in rest }.distinct()
            return saved + rest.filter { it !in saved }
        }
    }
}

/**
 * 动作在当前状态下的图标。
 *
 * 播放顺序这类动作的图标随时间变化，所以不在 enum 里写死图标，
 * 由渲染处按 [state] 现算 —— 也避免 enum 反向依赖播放状态。
 */
fun PlayerAction.iconFor(state: PlayerUiState): ImageVector = when (this) {
    PlayerAction.CAST -> Icons.Rounded.Cast
    PlayerAction.AUDIO -> Icons.Rounded.Headphones
    PlayerAction.MUTE -> if (state.muted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp
    PlayerAction.SUBTITLE -> Icons.Rounded.Subtitles
    PlayerAction.INFO -> Icons.Rounded.Info
    PlayerAction.QUEUE -> Icons.AutoMirrored.Rounded.FormatListBulleted
    PlayerAction.PLAY_MODE -> when (state.playMode) {
        PlayModes.LOOP_ALL -> Icons.Rounded.Repeat
        PlayModes.LOOP_ONE -> Icons.Rounded.RepeatOne
        PlayModes.SHUFFLE -> Icons.Rounded.Shuffle
        PlayModes.NO_AUTO -> Icons.Rounded.Pause
        else -> Icons.AutoMirrored.Rounded.Sort
    }
    PlayerAction.SPEED -> Icons.Rounded.Speed
    PlayerAction.PIP -> Icons.Rounded.PictureInPictureAlt
    PlayerAction.DECODE -> Icons.Rounded.Memory
    PlayerAction.SCALE -> Icons.Rounded.AspectRatio
    // **A-B 不在这里给图标**（2026-12-16 用户要求「用 AB 字形图标，尺寸与其它图标一致」）。
    //
    // Material 里没有一个既语义正确又好看的 A-B 图标：
    //   · Abc 是小写「abc」，会被读成「文本/字体」，与区间循环无关；
    //   · Segment / CompareArrows / SwapHoriz / SyncAlt —— 表达区间或换向，
    //     放进播放器像裁剪、镜像，看不出是设 A 点 B 点；
    //   · Repeat / RepeatOne / RepeatOn / EventRepeat —— 已被「播放顺序」整组占用。
    //
    // 参考 VLC：它的 A-B 循环按钮**就是 A、B 两个字母本身**（首次点击 A 亮、再点 B 亮）。
    // 所以这里返回一个占位图标，实际显示由调用方用文字「AB」渲染
    // （控制条见 PlayerScreen 的 PlayerBarAction，面板见 MoreActionRow 的 iconText）。
    // 两处都复用各自的图标格（22dp / 18dp），尺寸与其它图标严格一致。
    PlayerAction.AB -> Icons.Rounded.BlurOn
    PlayerAction.ROTATE -> Icons.Rounded.ScreenRotation
    PlayerAction.MIRROR -> Icons.Rounded.Flip
}

