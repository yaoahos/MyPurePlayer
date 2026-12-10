package com.yaoahos.mypureplayer.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.yaoahos.mypureplayer.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 启动阶段需要给用户看的更新提示：检查到服务器上有新版本时弹出，带下载入口。
 *
 * 放在 StateFlow 里而不是直接弹对话框：Application 没有窗口，
 * 只能把结果交给界面根部（[com.yaoahos.mypureplayer.ui.components.UpdatePromptHost]）统一展示。
 */
data class UpdatePromptData(
    val kind: Kind,
    val version: String,
    val current: String,
    val publishedAt: String = "",
    /** 纯文本更新日志，可能很长，弹窗侧会截断并给出「查看更多」 */
    val notes: String,
    val pageUrl: String = "",
    val apkUrl: String? = null,
    /** 安装包大小（字节），0 表示未知 */
    val size: Long = 0L,
) {
    enum class Kind { NEW_VERSION }
}

object UpdatePrompt {

    private val _state = MutableStateFlow<UpdatePromptData?>(null)
    val state: StateFlow<UpdatePromptData?> = _state.asStateFlow()

    fun dismiss() {
        _state.value = null
    }

    // ---------------------------------------------------------------- 下载

    /**
     * 下载状态。
     *
     * 放在 object 里而不是弹窗的 remember 里，是因为下载必须能**脱离弹窗存活**：
     * 之前进度只画在对话框内、下载中还不允许关闭，用户切到别的应用就什么都看不到，
     * 回来时对话框又因为作用域销毁而中断。现在下载挂在进程级作用域上，关掉弹窗照常下，
     * 进度同步到通知栏（对照 SafePassword 的做法）。
     */
    data class Download(
        val progress: Int = 0,
        val running: Boolean = true,
        val apkPath: String? = null,
        val error: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _download = MutableStateFlow<Download?>(null)
    val download: StateFlow<Download?> = _download.asStateFlow()

    /**
     * 开始下载。[info] 为空时用当前全局提示里那一版（启动检查的路径）；
     * 关于页主动检查时直接把自己的 [UpdateResult.latest] 传进来，
     * 两处共用同一套下载、通知与"已下载"流程。
     */
    fun startDownload(context: Context, info: UpdateInfo? = null) {
        val data = _state.value
        val target = info ?: data?.let {
            UpdateInfo(
                version = it.version,
                notes = it.notes,
                pageUrl = it.pageUrl,
                apkUrl = it.apkUrl,
                publishedAt = it.publishedAt,
                size = it.size,
            )
        } ?: return
        val apkUrl = target.apkUrl ?: return
        if (_download.value?.running == true) return

        // 下载进度与完成提醒都靠通知栏。Android 13+ 必须运行时授权，
        // 而更新这条路径以前从没申请过，notify() 抛的 SecurityException 被
        // UpdateNotifications 里的 runCatching 吞掉，表现为"下载时通知栏毫无动静"。
        // 这里补一次申请；不阻断下载——用户拒绝也照常下，只是没有通知，
        // 弹窗内的进度和"已下载"提示仍然可用。
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            val appForNotify = context.applicationContext
            runCatching {
                MainActivity.requestPermission(context, Manifest.permission.POST_NOTIFICATIONS) { granted ->
                    if (!granted) return@requestPermission
                    // 小包在用户点"允许"之前可能已经下完，那次 completed() 的通知因无权限被吞。
                    // 授权生效后按当前状态补发一次，避免通知栏始终空着。
                    val current = _download.value ?: return@requestPermission
                    val path = current.apkPath
                    when {
                        path != null -> UpdateNotifications.completed(appForNotify, target.version, path)
                        current.running -> UpdateNotifications.progress(appForNotify, current.progress)
                    }
                }
            }
        }

        // 启动检查这条路径：用户可能在下到一半时把弹窗关了。下载完成后要能把
        // "已下载，是否安装"重新弹回来，否则只剩通知栏一个入口。
        val restoreOnDone = info == null
        val snapshot = data
        _download.value = Download(progress = 0, running = true)
        val app = context.applicationContext
        UpdateNotifications.progress(app, 0)
        scope.launch {
            UpdateChecker.download(app, target) { percent ->
                _download.value = Download(progress = percent, running = true)
                UpdateNotifications.progress(app, percent)
            }.fold(
                onSuccess = { apk ->
                    _download.value = Download(progress = 100, running = false, apkPath = apk.absolutePath)
                    UpdateNotifications.completed(app, target.version, apk.absolutePath)
                    // 关过弹窗就把提示恢复回来，Host 会据此弹"是否安装"
                    if (restoreOnDone && _state.value == null && snapshot != null) {
                        _state.value = snapshot
                    }
                },
                onFailure = { error ->
                    // **不要把原始异常消息直接摆到界面上**（2026-12-09 用户截图反馈）。
                    //
                    // 原来写的是 `error.message ?: "下载安装包失败"`，于是用户看到的是
                    // `unexpected end of stream on com.android.okhttp.Address@433c13f0`
                    // —— 一句带内部类名和对象哈希的英文，既看不懂也帮不上忙。
                    // 这是全项目一类系统性问题的又一个漏网点（见 `IssueText.reason`），
                    // 统一走那套映射：网络断/超时/没空间/没权限各给一句中文，
                    // 认不出的一律回落到「下载失败」。
                    _download.value = Download(
                        running = false,
                        error = com.yaoahos.mypureplayer.data.IssueText.reason(error, "下载失败，请检查网络后重试"),
                    )
                    UpdateNotifications.clear(app)
                },
            )
        }
    }

    /** 用户确认安装（或点了通知回到 App） */
    fun installDownloaded(context: Context): Boolean {
        val path = _download.value?.apkPath ?: return false
        val ok = UpdateChecker.install(context, java.io.File(path))
        if (ok) {
            _download.value = null
            _state.value = null
        }
        return ok
    }

    /** 关掉"已下载"提示但保留文件与通知：用户随时可以从通知栏安装 */
    fun dismissDownload() {
        _download.value = null
    }

    /** 检查到新版本：弹窗里放发布说明，允许直接下载 */
    fun showNewVersion(result: UpdateResult, fallbackNotes: List<ReleaseNote> = emptyList()) {
        val notes = result.latest.notes.ifBlank {
            fallbackNotes.firstOrNull { it.version == result.latest.version }
                ?.notes?.joinToString("\n") { "· $it" }
                .orEmpty()
        }
        // 已有弹窗在展示时不覆盖，避免两次检查同时回来互相打断
        if (_state.value != null) return
        _state.value = UpdatePromptData(
            kind = UpdatePromptData.Kind.NEW_VERSION,
            version = result.latest.version,
            current = result.current,
            publishedAt = result.latest.publishedAt,
            notes = notes,
            pageUrl = result.latest.pageUrl,
            apkUrl = result.latest.apkUrl,
            size = result.latest.size,
        )
    }

}
