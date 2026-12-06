package com.yaoahos.mypureplayer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 四个底栏页面共用的小标题栏。
 *
 * 它现在**只是一段标题文字**，不画底色、不画分隔线、不投阴影 —— 与页面同为一体。
 *
 * 早期版本把它做成一条玻璃栏：半透明底 + 内容侧双线 + 向下阴影。
 * 结果是页面顶部被横切出一条"带子"，无论那条带子多淡，都像是另一个控件贴在了页面上，
 * 用户原话是"顶栏与页面应该是一体的，现在很突兀"。
 *
 * 为什么可以完全透明：内容区（Scaffold body）在顶栏**下方**开始，不会滚动到标题底下，
 * 所以不需要不透明底去盖住内容。背景由 AppRoot 的常驻层统一绘制，
 * 顶栏透明之后，标题就直接落在同一张渐变背景上，天然是一页。
 *
 * 层次改由排版承担：标题 titleLarge、副标题 labelSmall + 次级色，
 * 与下方第一张卡片之间留 10dp，靠字号和留白区分区域，而不是靠一条色块。
 *
 * 为什么不再用 M3 的 [androidx.compose.material3.TopAppBar]：
 * 它的高度是写死的 64dp，标题槽放得再高也被裁掉。1 倍字号下两行（22sp + 11sp）
 * 刚好塞满，系统字号放到 1.5 倍以上时副标题直接被切掉半行 —— 用户看到的不是省略号，
 * 而是几个只剩上半截的字。这里改成自己排一行：正常字号仍是 64dp（样子完全不变），
 * 字号变大时整条跟着变高，两行都能完整显示。状态栏内边距仍按 TopAppBar 的默认值
 * （上 + 左右）加，页面看起来与改动前一致。
 */
@Composable
fun PageTopBar(
    title: String,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    onBack: (() -> Unit)? = null,
    // 多选态换成关闭图标：返回在这里的语义是「退出选择」而不是「退页」。
    backIcon: ImageVector? = null,
    backLabel: String = "返回",
) {
    Column(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(
                WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // 64dp 是 1 倍字号下的自然高度，也是设计里那条「标题栏」的高度；
                // 大字号时由内容决定实际高度，不再截断。
                .heightIn(min = 64.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(backIcon ?: Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = backLabel)
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    // 无返回按钮时靠左 16dp（与页面内容左边距一致）；有返回按钮时
                    // 图标自带内边距，标题紧贴其后，不再额外缩进。
                    .padding(start = if (onBack == null) Spacing.L else 0.dp, end = Spacing.S),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                actions()
            }
            // 右侧图标自带 12dp 视觉内边距（IconButton 的 48dp 触控区），
            // 与改动前 TopAppBar 的排列一致，这里不再补 padding。
        }
    }
}
