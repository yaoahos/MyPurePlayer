package com.yaoahos.mypureplayer

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.StrictMode
import com.yaoahos.mypureplayer.data.BackupPrefs
import com.yaoahos.mypureplayer.data.CloudBackupScheduler
import com.yaoahos.mypureplayer.data.Graph
import com.yaoahos.mypureplayer.data.UpdateChecker
import com.yaoahos.mypureplayer.data.UpdateLog
import com.yaoahos.mypureplayer.data.UpdatePrompt
import com.yaoahos.mypureplayer.media.Thumbnails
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

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
        if (BuildConfig.DEBUG) installStrictMode()
        Graph.init(this)
        registerActivityWindowTracking()
        restoreCloudBackupSchedule()
        autoCheckUpdate()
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
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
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
     * 每次启动把自动备份的周期恢复回来。
     *
     * WorkManager 自己的周期任务在重启后会保留，但用户可能清过数据/系统清理过后台任务；
     * 这里用同一份唯一任务名重新登记。用 KEEP 而不是 UPDATE：已有任务保持原来的节奏，
     * 不会被这次启动重置、更不会当场跑一轮把刚配好的（还可能是空的）配置抢先传上去；
     * 只有任务真的丢了才会新建，新建同样推迟一个周期。
     */
    private fun restoreCloudBackupSchedule() {
        bootScope.launch {
            runCatching {
                val config = BackupPrefs.get(this@App)
                CloudBackupScheduler.ensure(
                    this@App,
                    if (config.autoBackupOn) config.autoHours else 0,
                )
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

            val result = UpdateChecker.check(UpdateChecker.DEFAULT_REPO, BuildConfig.VERSION_NAME)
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
