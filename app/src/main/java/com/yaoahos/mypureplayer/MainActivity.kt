package com.yaoahos.mypureplayer

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Rational
import android.view.KeyEvent
import androidx.core.app.ActivityCompat
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.yaoahos.mypureplayer.core.Formats
import com.yaoahos.mypureplayer.data.AppSettings
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.MediaSource
import com.yaoahos.mypureplayer.data.SmbInput
import com.yaoahos.mypureplayer.data.SmbServer
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.data.VideoItem
import com.yaoahos.mypureplayer.playback.Playback
import com.yaoahos.mypureplayer.R
import com.yaoahos.mypureplayer.ui.AppRoot
import com.yaoahos.mypureplayer.ui.components.AlertHost
import com.yaoahos.mypureplayer.ui.components.NoticeOverlay
import com.yaoahos.mypureplayer.ui.components.UpdatePromptHost
import com.yaoahos.mypureplayer.ui.theme.MyPurePlayerTheme
import com.yaoahos.mypureplayer.ui.theme.ThemePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 用 FragmentActivity 而不是 ComponentActivity：保险箱的指纹解锁依赖
 * androidx.biometric 的 BiometricPrompt，它要求宿主是 FragmentActivity。
 */
class MainActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Graph.init(applicationContext)
        // 首帧的主题必须是对的：`initialValue` 只是兜底，实际值要等 DataStore
        // 第一次读盘回来（几十毫秒），那期间界面已按默认配色画过一帧 ——
        // 用户选的是绿主题，会看到冷启动时先闪一下蓝。
        // 这里等一次，但给上限：读不出来（极慢盘/异常）就按默认配色走，绝不拖住启动。
        runBlocking { withTimeoutOrNull(150L) { Graph.settings.warmUp() } }
        enableEdgeToEdge()

        setContent {
            val settings by Graph.settings.settings
                .collectAsStateWithLifecycle(initialValue = Graph.settings.currentOrNull() ?: AppSettings())
            // **缩略图总开关要在启动时就同步给媒体层**（2026-12-12）。
            // [Thumbnails.thumbsEnabled] 是内存标记、默认 true；用户上次关掉后重启，
            // 若不在这里灌一次，它会按 true 跑起来，一进目录就开始抽帧 ——
            // 与用户明确关掉此开关的意图相反，而且会白烧流量。
            // 用 SideEffect 而不是 LaunchedEffect：它要求「本次组合一定同步执行」，
            // 避免在首屏卡片发起 load 之后才生效。
            androidx.compose.runtime.SideEffect {
                Thumbnails.setEnabled(settings.thumbnails)
            }
            val dark = when (settings.darkMode) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            MyPurePlayerTheme(
                darkTheme = dark,
                palette = ThemePalette.fromKey(settings.themePalette),
                dynamicColor = settings.dynamicColor,
                accentAdjustEnabled = settings.accentAdjustEnabled,
                accentSaturation = settings.accentSaturation,
                accentBrightness = settings.accentBrightness,
            ) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize()) {
                        AppRoot()
                        // 更新提示放在根部：冷启动检查完更新时，无论停在哪一页都能弹出来
                        UpdatePromptHost()
                        // 全局提示浮层：叠在所有页面之上，不占位、不打断操作
                        NoticeOverlay()
                        // 错误弹窗：操作被拒绝时就地弹出，不依赖用户恰好看到顶部提示条
                        AlertHost()
                    }
                }
            }
        }

        registerPipReceiver()
        handleOpenPlayer(intent)
        handleViewIntent(intent)
        handleInstallIntent(intent)
    }

    /**
     * 静音是播放器内部音量 0，不跟随系统媒体音量；用户按硬件「音量+」显然是想出声，
     * 顺手解除静音（只在播放器打开时），否则会出现「按了音量键却一直没声」。
     * 不消费按键，系统媒体音量照常增大。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP &&
            Playback.state.value.item != null && Playback.state.value.muted
        ) {
            Playback.setMuted(false)
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStart() {
        super.onStart()
        // 只靠 Application.onCreate 检查的话，常驻后台的应用永远等不到第二次；
        // 这里回到前台时补一次（按 6 小时节流，不会每次切回来都请求）
        (application as? App)?.checkUpdateOnForeground()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(pipReceiver) }
        // 小窗被划掉时系统直接销毁 Activity，onStop 里那段「稍后再确认」的检查
        // 会随 decorView 一起被丢掉；这里是最后一道兜底。
        // 旋转等配置变化不算离场（播放页本来就在转方向），靠 isChangingConfigurations 排除。
        // 退出应用（返回键退出 / 从最近任务划掉）就把播放停掉并收起系统播放栏：
        // 只暂停的话，通知会挂在系统里继续显示一个已经没人看的视频。
        if (isFinishing && !isChangingConfigurations) {
            Playback.stopAfterExit()
            Playback.onScreenLeave()
        }
        super.onDestroy()
    }

    /** 小窗里的按钮用系统 RemoteAction 实现：系统控件区可点击，应用自绘按钮在小窗里点不到 */
    private fun registerPipReceiver() {
        val filter = IntentFilter().apply {
            addAction(PIP_TOGGLE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            // 老系统动态注册默认导出：挂上自定义签名权限后，只有本应用（签名一致）
            // 能给这个 receiver 发广播，第三方应用伪造 PIP_TOGGLE 播放/暂停被拦下
            registerReceiver(pipReceiver, filter, PIP_PERMISSION, null)
        }
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                PIP_TOGGLE -> Playback.togglePlay()
            }
        }
    }

    /**
     * 构造画中画参数。调用方需自行保证已在 API 26+。
     *
     * [autoEnter] 只给 `syncAutoEnterPip` 用：手动点「小窗播放」进的也传 false，
     * 否则本次进小窗后参数会一直留着自动进入的许可，之后从任意页面按 Home
     * 系统都会把小窗拉出来。
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    fun buildPipParams(ratio: Rational, autoEnter: Boolean = false): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .setActions(pipActions(this))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOpenPlayer(intent)
        handleViewIntent(intent)
        handleInstallIntent(intent)
    }

    /**
     * 点「更新已下载」通知进来：直接进安装确认。
     *
     * 通知里的路径只由本应用写出（UpdateChecker 下载到自己的 cacheDir），
     * 这里仍做一次存在性检查；安装前 UpdateChecker.install 会走 FileProvider，
     * 不会把裸 file:// 暴露给安装器。
     */
    private fun handleInstallIntent(intent: Intent?) {
        val path = intent?.getStringExtra(com.yaoahos.mypureplayer.data.UpdateNotifications.EXTRA_INSTALL_APK)
            ?: return
        intent.removeExtra(com.yaoahos.mypureplayer.data.UpdateNotifications.EXTRA_INSTALL_APK)
        val apk = java.io.File(path)
        if (!apk.exists()) return
        if (!com.yaoahos.mypureplayer.data.UpdateChecker.install(this, apk)) {
            com.yaoahos.mypureplayer.ui.components.Notice.error("无法唤起安装界面，请到发布页手动下载")
        }
    }

    /** 从系统媒体栏 / 通知点进来：直接回到播放页 */
    private fun handleOpenPlayer(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) != true) return
        intent.removeExtra(EXTRA_OPEN_PLAYER)
        Playback.requestOpenPlayer()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        permissionCallback?.invoke(granted)
        permissionCallback = null
    }

    companion object {
        /** 通知 / 媒体栏点开时带回的标记：进入后自动跳到播放页 */
        const val EXTRA_OPEN_PLAYER = "com.yaoahos.mypureplayer.extra.OPEN_PLAYER"
        private const val REQ_PERMISSION = 1001
        private const val PIP_TOGGLE = "com.yaoahos.mypureplayer.pip.TOGGLE"

        /**
         * onStop 之后等这么久再判定「是否真的离场」。
         *
         * 取值只覆盖一个目的：给 onPictureInPictureModeChanged 留出到达时间。
         * 实测部分机型（MIUI）这个回调比 onStop 晚 100~300ms；400ms 足够，
         * 又不会让「按 Home 后音频还在响」拖得太久。
         */
        private const val PIP_SETTLE_MS = 400L

        /** 保护 PIP 广播的自定义签名权限（见 AndroidManifest.xml） */
        private const val PIP_PERMISSION = "${BuildConfig.APPLICATION_ID}.permission.PIP_CONTROL"
        private var permissionCallback: ((Boolean) -> Unit)? = null

        /**
         * 小窗控制条：只保留播放/暂停。
         * 进入小窗与状态刷新共用这一份，避免两处按钮数量或图标不一致。
         * 用户要求小窗只保留最基本操作：上一个、下一个、放大都回到全屏播放页使用。
         */
        @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
        private fun pipActions(activity: Activity): List<RemoteAction> {
            val state = Playback.state.value
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            fun pi(action: String, requestCode: Int) =
                PendingIntent.getBroadcast(activity, requestCode, Intent(action).setPackage(activity.packageName), flags)

            val playing = state.playing
            val toggle = RemoteAction(
                Icon.createWithResource(activity, if (playing) R.drawable.ic_pip_pause else R.drawable.ic_pip_play),
                if (playing) "暂停" else "播放",
                if (playing) "暂停播放" else "继续播放",
                pi(PIP_TOGGLE, 1),
            )
            return listOf(toggle)
        }

        /** 让小窗里的图标与置灰状态随播放状态刷新（播放状态变化时在 PlayerScreen 调用） */
        fun refreshPipActions(activity: Activity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val state = Playback.state.value
            if (!Playback.pictureInPicture || state.item == null) return
            val ratio = if (state.videoWidth > 0 && state.videoHeight > 0) {
                Rational(state.videoWidth, state.videoHeight)
            } else {
                Rational(16, 9)
            }
            val params = (activity as? MainActivity)?.buildPipParams(ratio)
                ?: PictureInPictureParams.Builder().setAspectRatio(ratio).build()
            runCatching { activity.setPictureInPictureParams(params) }
        }

        /**
         * 按当前真实状态写入「是否允许系统自动进小窗」。
         *
         * 必须四个条件同时成立：设置里允许、播放页正显示在前台、视频真的在播、
         * 既不是后台音频也不已经在小窗里。其余情况一律写 false。
         *
         * 参数是持久生效的：之前只要起播过一次就把 autoEnter 写成 true 再没人改，
         * 于是退回列表、暂停、甚至换到设置页之后按 Home，系统照样进小窗，
         * 小窗里显示的甚至是列表页 —— 就是用户说的「软件内也会画中画」。
         */
        fun syncAutoEnterPip(activity: Activity?) {
            val main = activity as? MainActivity ?: return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val state = Playback.state.value
            val armed = Playback.settings.pipOnHome &&
                Playback.playerScreenVisible &&
                state.item != null &&
                // 保险箱视频不进小窗：内容会直接挂在桌面之上，且小窗里的 FLAG_SECURE
                // 表现因机型而异，不能指望它挡住画面
                state.item.id.startsWith("vault:") != true &&
                // 投屏控制页不进小窗：手机端没有本机视频画面（电视已在播放），
                // 退到后台由投屏前台服务保活，回控制页走投屏通知
                !Playback.isCastingOrConnecting() &&
                state.playing &&
                !state.backgroundAudio &&
                !Playback.pictureInPicture
            val ratio = if (state.videoWidth > 0 && state.videoHeight > 0) {
                Rational(state.videoWidth, state.videoHeight)
            } else {
                Rational(16, 9)
            }
            runCatching { main.setPictureInPictureParams(main.buildPipParams(ratio, armed)) }
        }

        /**
         * 不用 Activity Result API 申请权限：activity-compose 生成的是 16 位以上的请求码，
         * FragmentActivity 的 RequestPermissionsRequestCodeValidator 会直接抛
         * "Can only use lower 16 bits for requestCode"，新装应用第一次申请权限必崩。
         */
        fun requestPermission(context: Context, permission: String, callback: (Boolean) -> Unit) {
            val activity = context as? Activity ?: run { callback(false); return }
            permissionCallback = callback
            ActivityCompat.requestPermissions(activity, arrayOf(permission), REQ_PERMISSION)
        }
    }

    override fun onStop() {
        super.onStop()
        // 切到后台就把保险箱收回：从最近任务切回来不该直接看到隐藏内容。
        // 旋转屏幕（isChangingConfigurations）不算离场，否则转一下屏就要重输密码。
        if (!isChangingConfigurations) Graph.vault.lock()
        // 进小窗、出小窗、真正切后台都会走到 onStop，但只有最后一种该暂停播放。
        //
        // 原先这里是「等 150ms 后直接 onScreenLeave」，靠 onScreenLeave 内部读 PiP 标志兜底。
        // 但标志由 onPictureInPictureModeChanged 写入，部分机型（MIUI 尤其明显）这个回调
        // 会晚于 onStop 几百毫秒才到：150ms 到点时标志还是 false，于是刚进小窗就被暂停，
        // 用户再把小窗展开回全屏，播放仍然停着 —— 就是「切回应用只会停止播放」。
        //
        // 现在到点后不改播放状态，只核对两个权威值：是否真在小窗、Activity 是否已回前台。
        // 两者任一成立都不算离场；只有都不成立（屏幕确实被别的东西盖住）才暂停。
        window.decorView.postDelayed({
            if (isInPictureInPictureMode) return@postDelayed
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@postDelayed
            Playback.onScreenLeave()
        }, PIP_SETTLE_MS)
    }

    /**
     * Android 12+ 用系统 auto-enter：只有真正切到桌面/其它应用才会进小窗，
     * 播放页上叠其它软件的弹窗、权限框、悬浮层不会误触发（入口在 buildPipParams）。
     * 旧系统没有 auto-enter，才在这里按 Home/切任务进小窗。
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        ) return
        val state = Playback.state.value
        if (!Playback.settings.pipOnHome) return
        if (Playback.isCastingOrConnecting()) return
        if (state.item?.id?.startsWith("vault:") == true) return
        if (state.item == null || !state.playing || state.backgroundAudio || Playback.pictureInPicture) return
        val ratio = if (state.videoWidth > 0 && state.videoHeight > 0) {
            Rational(state.videoWidth, state.videoHeight)
        } else {
            Rational(16, 9)
        }
        runCatching { enterPictureInPictureMode(buildPipParams(ratio)) }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // 退出小窗的时序因系统而异：onStop 可能先于本回调到达。先把状态置好，
        // 避免 onScreenLeave 在小窗里误判为「离开播放页」而暂停视频。
        Playback.setPictureInPicture(isInPictureInPictureMode)
        if (isInPictureInPictureMode) {
            // 进小窗：窗口从整屏一下缩到几百像素，而画面层的 SurfaceControl 还按
            // 「进小窗前那一份窗口」在合成 —— 真机上表现为小窗里整块纯黑、只有标题条，
            // 声音正常。这里等小窗布局稳定后强制按新尺寸重建一次画面层。
            window.decorView.postDelayed({
                if (isInPictureInPictureMode) Playback.forceVideoRelayout()
            }, 300L)
            // 小窗入场动画比 300ms 长：动画结束时窗口还会再报一次尺寸。
            // 再来一次，避免停在「300ms 那一版矩形」上。
            window.decorView.postDelayed({
                if (isInPictureInPictureMode) Playback.forceVideoRelayout()
            }, 900L)
            return
        }
        if (!isInPictureInPictureMode) {
            // 退出小窗有两种去向：展开回全屏、或把小窗划掉。
            // 前者 Activity 马上回到前台，播放应当原样继续；后者不会回前台，要按离场暂停。
            // 不能在这里立刻判断（状态还没转换完），推到下一轮消息再做。
            window.decorView.post {
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    Playback.onScreenLeave()
                } else {
                    // 展回全屏：画面层可能还按小窗那几百像素的矩形合成，
                    // 表现出来就是「画面缩在左上角、右下大片黑」。
                    Playback.forceVideoRelayout()
                }
            }
        }
    }

    /** 从文件管理器「用其它应用打开」进来的视频 */
    private fun handleViewIntent(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_VIEW) return
        val data: Uri = intent.data ?: return
        val scheme = data.scheme?.lowercase().orEmpty()
        val name = when (scheme) {
            // smb:// 不能走 ContentResolver.query（没有 content provider），
            // 直接取路径最后一段并解码，否则中文/空格文件名会变成 %xx。
            "smb", "cifs" -> Uri.decode(data.lastPathSegment.orEmpty()).ifBlank { "视频" }
            else -> queryName(data) ?: Uri.decode(data.lastPathSegment.orEmpty()).ifBlank { "视频" }
        }
        lifecycleScope.launch {
            // 外部视频的条目是现造的，没有 MediaStore 扫描快照，又是临时播放不写历史，
            // 若不在这里播种时长，播放页一开始就没有分母：右侧一直 --:--、进度条
            // 即使位置在走也算不出比例。MediaStore 查询/文件头都在 IO 线程做，
            // 并设 800ms 上限，慢 provider 不会拖住进播放页。
            val externalDuration = when (scheme) {
                "smb", "cifs", "http", "https", "ftp" -> 0L
                else -> withTimeoutOrNull(800L) {
                    withContext(Dispatchers.IO) { queryVideoDuration(data) }
                } ?: 0L
            }
            val item = when (scheme) {
                "smb", "cifs" -> buildSmbIntentItem(data, name)
                "http", "https", "ftp" -> VideoItem(
                    id = data.toString(),
                    title = Formats.stripExtension(name),
                    fileName = name,
                    uri = data.toString(),
                    source = MediaSource.STREAM,
                )
                else -> VideoItem(
                    id = data.toString(),
                    title = Formats.stripExtension(name),
                    fileName = name,
                    uri = data.toString(),
                    source = MediaSource.LOCAL,
                    durationMs = externalDuration,
                    // file:// 入口必须带真实路径，否则同目录外挂字幕探测会落空
                    localPath = if (scheme == "file") data.path else null,
                )
            }
            // 外部应用发起的播放：**临时播放**，不写「正在播放」、也不留历史记录。
            //
            // 用户从文件管理器点一个视频「用本软件打开」，本意是"这一次看看"，
            // 不是"把它加进我的媒体库"。留下记录会污染正在播放列表与历史（尤其
            // 从别的应用反复预览几个片段后，历史里多出一串陌生文件）。
            // ephemeral 在 Playback 里还有第二个作用：`persistQueue` 直接返回，
            // 队列也不会落盘。
            //
            // 同时置标记让导航层先清内层页（见 AppNav 对 openPlayerSignal 的处理）：
            // 否则「保险箱页 → 切到别的应用（上锁）→ 那边点视频播放」会把播放页
            // 叠在仍在栈顶的保险箱页上，那页的锁定验证面板会和播放页抢屏幕。
            Playback.markOpenFromExternal()
            Playback.playChecked(listOf(item), 0, ephemeral = true)
        }
    }

    /**
     * 外部 smb:// 链接还原成可播条目。
     *
     * 两个关键点：
     * 1. 必须标成 [MediaSource.SMB]，否则 Playback 的本地预检会把 smb:// 判成「视频文件不存在」；
     * 2. 必须找到服务器凭据（已保存的配置，或 URL 里 user:pass@ 带来的临时配置），否则
     *    SmbDataSource 起播时会报「SMB 会话已失效」。
     *
     * folderKey 填服务器自己的 rootPath：文件管理器看到的是整个共享，不受应用内网络页
     * 设置的根目录限制；归属校验仍由 host/share 保证，不会连到别的机器。
     */
    private suspend fun buildSmbIntentItem(data: Uri, name: String): VideoItem {
        val raw = data.toString()
        // 服务器列表由 Graph.init 异步读盘，刚冷启动就收到 VIEW 时可能还没回来。
        withTimeoutOrNull(2_000L) { Graph.servers.servers.first { it.isNotEmpty() } }

        val authority = data.authority.orEmpty()
        val hostPart = if ('@' in authority) authority.substringAfterLast('@') else authority
        val clean = data.buildUpon().encodedAuthority(hostPart).build().toString()
        val parsed = SmbInput.parse(clean)
        var server = Graph.servers.forSmbItem(0L, clean)

        // smb://user:pass@host/share/x.mkv —— MX 与部分文件管理器会带这种 URL。
        // 没有已保存配置时，把凭据落进服务器库；下次同一个共享就不用再带口令。
        if (server == null && '@' in authority) {
            val userinfo = authority.substringBeforeLast('@')
            val user = Uri.decode(userinfo.substringBefore(':'))
            val pass = Uri.decode(userinfo.substringAfter(':', ""))
            if (user.isNotBlank()) {
                server = Graph.servers.upsert(
                    SmbServer(
                        id = System.currentTimeMillis(),
                        name = Graph.servers.uniqueName(parsed.host),
                        host = parsed.host,
                        username = user,
                        password = pass,
                        share = parsed.share.substringBefore('/'),
                    ),
                )
            }
        }
        val folder = server?.rootPath ?: parsed.share.substringBeforeLast('/', "")
        return VideoItem(
            id = clean,
            title = Formats.stripExtension(name),
            fileName = name,
            uri = clean,
            source = MediaSource.SMB,
            serverId = server?.id ?: 0L,
            folderKey = folder,
            folderName = parsed.share.substringAfterLast('/', parsed.share),
        )
    }

    /**
     * 外部条目起播前能拿到的时长：先查 MediaStore（纯数据库，最快），
     * 再退到文件头解析。file:// 走真实路径；content:// 通过 ContentResolver，
     * 兼容文件管理器等不暴露 MediaStore.DURATION 的 provider。
     * 只用于填控制条分母，读不到就返回 0，由播放器的 Timeline 回调补上。
     */
    private fun queryVideoDuration(uri: Uri): Long {
        val fromStore = runCatching {
            contentResolver.query(
                uri,
                arrayOf(MediaStore.Video.Media.DURATION),
                null,
                null,
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getLong(idx) else 0L
            } ?: 0L
        }.getOrDefault(0L)
        if (fromStore > 0L) return fromStore

        return when (uri.scheme?.lowercase().orEmpty()) {
            "file" -> {
                val path = uri.path
                if (path.isNullOrBlank()) 0L
                else retrieverDuration { it.setDataSource(path) }
            }
            "content" -> retrieverDuration { it.setDataSource(this@MainActivity, uri) }
            else -> 0L
        }
    }

    private fun retrieverDuration(setup: (MediaMetadataRetriever) -> Unit): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            setup(retriever)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun queryName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }.getOrNull()
}
