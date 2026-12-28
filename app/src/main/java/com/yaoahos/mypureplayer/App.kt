package com.yaoahos.mypureplayer

import android.app.Activity
import android.app.Application
import android.app.WallpaperManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import android.util.Log
import com.yaoahos.mypureplayer.data.BackupPrefs
import com.yaoahos.mypureplayer.data.CloudBackupScheduler
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.UpdateChannel
import com.yaoahos.mypureplayer.data.UpdateChecker
import com.yaoahos.mypureplayer.data.UpdateLog
import com.yaoahos.mypureplayer.data.UpdatePrompt
import com.yaoahos.mypureplayer.media.Thumbnails
import com.yaoahos.mypureplayer.ui.theme.WallpaperColorBus
import com.yaoahos.mypureplayer.ui.theme.isSystemWallpaperChange
import com.yaoahos.mypureplayer.ui.theme.wallpaperColorSupported
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

class App : Application() {

    private val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 自动检查更新的互斥锁：冷启动与回到前台可能同时触发 */
    private val updateCheckGate = Mutex()

    /** 回到前台补查的最小间隔；冷启动不受它限制 */
    private val checkIntervalMs = 6L * 60 * 60 * 1000

    /** 处于 started 状态（可见）的 Activity 个数；归零表示整个应用退到后台 */
    private var foregroundCount = 0

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
        if (BuildConfig.DEBUG) installStrictMode()
        Graph.init(this)
        registerActivityWindowTracking()
        attachWallpaperWatcher()
        prepareCloudBackup()
        autoCheckUpdate()
    }

    /**
     * 动态取色的种子来源：应用进程存活期间常驻监听桌面壁纸色变化。
     *
     * 之前把监听放在 Composable 里，换壁纸发生在系统设置页时本应用退到后台，
     * MIUI/HyperOS 不保证回调能投给后台组合；回到前台再重算也仍读的是 SystemUI
     * 卡在旧值的 accent overlay。这里与 MyFileBox / MySafePass 同构：Application
     * 收到系统回调就把新种子推给 [WallpaperColorBus]，主题层订阅后前后台都重算。
     *
     * 只认 FLAG_SYSTEM（桌面壁纸）；单独换锁屏壁纸不该改主色。监听跟随进程生命周期，
     * 进程回收即消失，无轮询、无后台唤醒。
     */
    private fun attachWallpaperWatcher() {
        if (!wallpaperColorSupported()) return
        val app = this
        val listener = WallpaperManager.OnColorsChangedListener { colors, which ->
            if (!isSystemWallpaperChange(which)) return@OnColorsChangedListener
            WallpaperColorBus.publish(app, colors)
        }
        runCatching {
            WallpaperManager.getInstance(app)
                .addOnColorsChangedListener(listener, Handler(Looper.getMainLooper()))
        }.onFailure {
            Log.w("MPP-THEME", "壁纸色监听注册失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * 记录当前在前台的 Activity，供「跳转播放页前预设屏幕方向」使用。
     *
     * 播放跳转散落在 9 个入口（本地/历史/网络/播放列表/保险箱…），逐个往下传 Context
     * 既啰嗦又容易漏，这里统一登记一次。只存弱引用，Activity 销毁不会被这里绊住。
     */
    private fun registerActivityWindowTracking() {
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    com.yaoahos.mypureplayer.ui.PlayerEntryActivity.onResumed(activity)
                }

                override fun onActivityPaused(activity: Activity) {
                    com.yaoahos.mypureplayer.ui.PlayerEntryActivity.onPaused(activity)
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

                // **用 started 计数判前后台，而不是 resumed/paused**（2026-12-16）。
                //
                // paused 在**转场、弹权限框、开播放页**时都会触发：用 paused 判后台，
                // 用户从列表点进播放页的那一瞬间就会被当成「进后台」，
                // 出图队列随即挂起，再恢复时又得重新排 —— 白折腾一轮。
                //
                // started 的语义是「这个 Activity 可见」，只有**所有** Activity 都
                // stopped 了才算整个应用退到后台，转场期间计数始终 >= 1。
                override fun onActivityStarted(activity: Activity) {
                    foregroundCount += 1
                    if (foregroundCount == 1) {
                        // 从 0 → 1：回到前台（含首次冷启动）
                        com.yaoahos.mypureplayer.media.Thumbnails.onAppForeground()
                        // 云端备份改为「打开应用时补同步」：不再让 WorkManager 在后台
                        // 拉起进程（MIUI 记为「自启动」并可拒绝），到期才在这里传一次。
                        // 内部有互斥 + 时间戳判定，冷启动与回前台重叠也只跑一次。
                        bootScope.launch {
                            runCatching { CloudBackupScheduler.syncIfDue(this@App) }
                        }
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    foregroundCount = (foregroundCount - 1).coerceAtLeast(0)
                    if (foregroundCount == 0) {
                        // 归零：整个应用进入后台
                        com.yaoahos.mypureplayer.media.Thumbnails.onAppBackground()
                    }
                }
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }

    /**
     * 把未捕获异常写到 `files/logs/crash.log`，再交回系统默认处理。
     *
     * 「偶发闪退」最难受的地方是没有现场：logcat 会被系统滚动冲掉，用户也说不清
     * 点的是哪一步。这里只做记录、不改变崩溃行为（该退出仍然退出）——
     * 把崩溃悄悄吞掉会变成"什么都没发生"，反而更难查。
     *
     * 只留最近一次崩溃 + 一份上一份，文件超限就轮转，避免反复崩溃把存储写满。
     */
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { recordCrash(thread, error) }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    private fun recordCrash(thread: Thread, error: Throwable) {
        val dir = java.io.File(filesDir, "logs").apply { mkdirs() }
        val file = java.io.File(dir, "crash.log")
        // 256KB 足够放十几次完整栈；超了就留一份上一次的，其余丢弃
        if (file.length() > 256 * 1024) {
            val previous = java.io.File(dir, "crash.prev.log")
            runCatching { previous.delete() }
            runCatching { file.renameTo(previous) }
        }
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        file.appendText(
            buildString {
                appendLine("===== $stamp  thread=${thread.name} =====")
                appendLine(android.util.Log.getStackTraceString(error))
                appendLine()
            },
        )
    }

    /**
     * 备份相关的启动准备：预热配置缓存 + 撤销历史版本遗留的后台周期任务。
     *
     * 2026-12-17 起自动备份不再用 WorkManager 周期任务——那会由系统按点拉起进程，
     * MIUI 记为「自启动」并可拒绝（用户截图两次「自启动 | 拒绝」）。真正的同步
     * 挪到 onActivityStarted 回前台时按周期判定补一次。这里仍需读一次配置：
     * 备份页首帧要 [BackupPrefs.cachedConfig] 才能不跳标签；同时顺手 cancel 旧任务。
     */
    private fun prepareCloudBackup() {
        bootScope.launch {
            runCatching {
                BackupPrefs.get(this@App)
                CloudBackupScheduler.cancelLegacy(this@App)
            }
        }
    }

    /**
     * 系统低内存回调：缩略图内存缓存（24MB LRU + 封面字节）跟着裁剪，
     * 避免应用在后台时因缓存占着内存被系统加狠杀伤。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Thumbnails.trimMemory(level)
    }

    /**
     * 仅 debug 构建启用：主线程有磁盘读写或网络时在 logcat 打一条栈。
     *
     * 体检时靠人工 grep 找主线程 IO 有盲区（比如某条冷偏的路径只在特定操作下才走到），
     * StrictMode 会把调用栈直接打出来。用 penaltyLog 而不是 penaltyDeath，
     * 免得一个可忽略的读把调试打断；release 构建里这段代码被 R8 连同 BuildConfig.DEBUG 常量一起裁掉。
     */
    private fun installStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectCustomSlowCalls()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectLeakedRegistrationObjects()
                .penaltyLog()
                .build(),
        )
    }

    /**
     * 冷启动自动检查更新。
     *
     * 开关打开就问一次 GitHub，有新版本就弹窗带上发布说明。
     * 只在请求成功后写回时间：网络失败不占用节流窗口，下次启动会重试，
     * 避免发布当天老用户因为一次超时要等满 24 小时才收到提示。
     * 升级后的「本次更新内容」不再弹窗，版本说明统一放在关于页的更新日志里。
     *
     * 检查本身全在后台线程，失败静默，不打扰使用。
     */
    private fun autoCheckUpdate() {
        bootScope.launch {
            // 等首帧渲染完再联网，避免和媒体扫描、libVLC 初始化抢资源
            delay(2_000L)
            // 冷启动每次都查，不受节流限制：应用一直挂着、只在窗口内开关几次的用户，
            // 否则会一直错过发布提示（表现为「从来不会自动检查更新」）。
            checkUpdate(force = true)
        }
    }

    /**
     * 回到前台时补一次检查。
     *
     * 只在冷启动查的话，把应用留在后台一整天的人永远等不到第二次 ——
     * 这条路径按 6 小时节流，避免每次切回来都发一次请求。
     */
    fun checkUpdateOnForeground() {
        bootScope.launch { checkUpdate(force = false) }
    }

    /** 冷启动与回到前台共用一份逻辑；[force] 为 false 时受节流窗口约束 */
    private suspend fun checkUpdate(force: Boolean) {
        // 调试包是另一个应用，在线更新装的是正式包（等于在旁边多装一个），
        // 自动检查只会带来一个点了也装不了的弹窗
        if (BuildConfig.DEBUG) return
        // 两条路径可能同时到达（冷启动后立刻回到前台），只放行一个请求
        if (!updateCheckGate.tryLock()) return
        try {
            val settings = runCatching { Graph.settings.settings.first() }.getOrNull() ?: return
            if (!settings.autoCheckUpdate) return
            val now = System.currentTimeMillis()
            if (!force && now - settings.lastUpdateCheck < checkIntervalMs) return

            val channel = UpdateChannel.fromKey(settings.updateChannel)
            val result = UpdateChecker.check(channel, BuildConfig.VERSION_NAME)
                .getOrNull() ?: return
            // 请求成功才写回；失败保留原时间戳，下次进来重试
            runCatching { Graph.settings.setLastUpdateCheck(now) }
            if (result.hasUpdate) {
                UpdatePrompt.showNewVersion(result, UpdateLog.load(this))
            }
        } finally {
            updateCheckGate.unlock()
        }
    }
}
