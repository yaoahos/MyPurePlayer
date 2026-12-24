package com.yaoahos.mypureplayer.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 全局错误弹窗。
 *
 * 顶部提示条（[Notice]）适合「做成了」这类一眼就过的事；但**操作被拒绝**时不行：
 * 提示条 1.8 秒就消失、位置在屏幕顶部，用户正在看列表中部，很容易整个错过，
 * 然后以为按钮坏了。用户明确要求这类错误「在操作时就弹窗」。
 *
 * 挂在 Activity 根部（与 NoticeOverlay 同级），所以页面跳转 / 退回都不会把它带走 ——
 * 起播失败时可以先退回列表再弹，用户看到的是列表 + 弹窗，而不是黑屏 + 重试。
 *
 * 全站提示的分工（同一类操作必须走同一条）：
 *  - **字段校验**：点操作时才提示 —— 复用 [Notice] 的顶部圆角卡片列出缺哪些必填项，
 *    并把对应的输入框标红（[GlassTextField] 的 `isError`）；打开表单时框是正常色、
 *    按钮可点。这是用户 2026-12-09 定的口径：不预先吓人、也不把按钮置灰挡住点击。
 *    格式错误仍留原地红框，不另起一行文字挤进滚动区。
 *  - [Notice]：动作已完成、用户可继续操作的轻量结果，顶部一闪而过
 *    （SMB 面板里的「测试连接」结果也走这条，它与网络位置预检同类）；
 *  - [Alerts]：操作被阻断、当前页无法继续的失败，居中弹窗；确认破坏性操作用 ConfirmDialog。
 */
object Alerts {

    /**
     * 全站只准用这几个标题。
     *
     * 以前每处调用各写各的（「打不开这个视频」「打不开「xxx」」「文件不存在」……），
     * 同一类失败在不同页面说法不同，读起来像口语吐槽而不是产品提示。标题按**问题类别**
     * 固定，正文只补一句具体事实，用户扫一眼标题就知道该做什么。
     */
    object Title {
        const val PLAYBACK = "视频无法播放"
        const val FILE = "文件不可用"
        const val NETWORK = "网络连接不可用"
        const val LOCATION = "网络位置无法访问"
        const val OPERATION = "操作无法完成"
        const val REQUIRED = "请填写必填项"
    }

    data class Message(
        val title: String,
        val text: String,
        val confirmText: String = "知道了",
    )

    private val _current = MutableStateFlow<Message?>(null)
    val current: StateFlow<Message?> = _current.asStateFlow()

    fun show(title: String, text: String, confirmText: String = "知道了") {
        _current.value = Message(title, text, confirmText)
    }

    /**
     * 操作没有完成。标题统一，正文只写一句结论 —— 与全站错误文案的口径一致，
     * 不在弹窗里重复「请检查网络后重试」这种用户无从下手的句子。
     */
    fun error(text: String, title: String = Title.OPERATION) {
        show(title, text)
    }

    fun dismiss() {
        _current.value = null
    }
}

/** 全局错误弹窗宿主：放在根部，任何页面都能弹，切页不打断 */
@Composable
fun AlertHost() {
    val message by Alerts.current.collectAsStateWithLifecycle()
    val m = message ?: return
    AlertDialog(
        shape = RoundedCornerShape(PageMetrics.PanelRadius),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        tonalElevation = 0.dp,
        modifier = Modifier.alertDialogGlassSurface(),
        onDismissRequest = { Alerts.dismiss() },
        title = { Text(m.title, style = MaterialTheme.typography.headlineSmall) },
        text = {
            // 错误正文以前用 onSurfaceVariant（深色主题 v=0.78 的灰白色），
            // 压在深色玻璃上对比不足，用户要调高亮度才看清。改用语义错误色并加重字重。
            Text(
                m.text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
            )
        },
        confirmButton = {
            GlassButton(text = m.confirmText, onClick = { Alerts.dismiss() })
        },
    )
}
