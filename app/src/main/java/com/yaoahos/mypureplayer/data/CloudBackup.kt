package com.yaoahos.mypureplayer.data

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * 云端备份：一设备一份 + 定时上传。
 *
 * 文件名由 [DeviceProfile] 生成（设备名 + 4 位短码），上传只覆盖自己那一份，
 * 同型号的两台设备也不会互相盖掉。恢复时先列目录，由用户挑要恢复哪台设备的那份。
 *
 * 后台定时只做「上传」这一件事：后台没有界面可以确认，一旦云端是旧配置，
 * 静默覆盖本机就是不可撤销的破坏。下载恢复一律由用户手动触发。
 */
object CloudBackup {

    /** 云端的一份设备配置，供恢复时列表选择。 */
    data class RemoteFile(
        val fileName: String,
        val deviceName: String,
        val deviceId: String,
        val sizeBytes: Long,
        val modified: Long,
        val isLocal: Boolean = false,
        val legacy: Boolean = false,
    ) {}

    data class UploadResult(val at: Long, val fileName: String)

    /**
     * 上传本机配置。覆盖前先把云端现有文件留成 `.prev`：任何一次误覆盖都还能捞回上一版，
     * 而配置本身只有几十 KB，多留一份几乎没有成本。
     */
    suspend fun upload(
        context: Context,
        config: WebDavConfig,
        password: String,
        deviceId: String,
    ): UploadResult {
        require(config.configured) { "请先填写 WebDAV 地址" }
        require(password.length >= BackupCrypto.MIN_PASSWORD) {
            "备份密码至少 ${BackupCrypto.MIN_PASSWORD} 位"
        }
        val base = ConfigBackup.baseUrl(config.url, config.port)
        val fileName = DeviceProfile.fileName(config.deviceName, deviceId)

        return withContext(Dispatchers.IO) {
            val bytes = BackupCrypto.encrypt(ConfigBackup.export(), password)
                .toByteArray(Charsets.UTF_8)
            WebDavClient.ensureFolder(base, config.folder, config.username, config.password)

            val url = ConfigBackup.remoteUrl(base, config.folder, fileName)
            val previous = WebDavClient.getOrNull(url, config.username, config.password)
            if (previous != null && previous.isNotEmpty()) {
                runCatching {
                    WebDavClient.put("$url.prev", config.username, config.password, previous)
                }
            }
            WebDavClient.put(url, config.username, config.password, bytes)

            // 改过设备名时旧文件名已经没人认领：顺手删掉，免得云端堆一串幽灵设备。
            // 删不掉也不影响本次上传结果（下次改名还会再试）。
            val stale = BackupPrefs.lastFileName(context)
            if (stale.isNotBlank() && stale != fileName) {
                runCatching {
                    WebDavClient.delete(
                        ConfigBackup.remoteUrl(base, config.folder, stale),
                        config.username,
                        config.password,
                    )
                    WebDavClient.delete(
                        ConfigBackup.remoteUrl(base, config.folder, "$stale.prev"),
                        config.username,
                        config.password,
                    )
                }
            }

            val now = System.currentTimeMillis()
            BackupPrefs.markFileName(context, fileName)
            BackupPrefs.markSync(context, now, "已上传")
            UploadResult(now, fileName)
        }
    }

    /**
     * 列出云端所有设备的配置。本机那份排最前（恢复时默认选它），其余按修改时间倒序——
     * 用户通常想找「另一台设备最近上传的那份」。
     */
    suspend fun list(
        context: Context,
        config: WebDavConfig,
        deviceId: String,
    ): List<RemoteFile> {
        require(config.configured) { "请先填写 WebDAV 地址" }
        val base = ConfigBackup.baseUrl(config.url, config.port)
        return withContext(Dispatchers.IO) {
            val entries = WebDavClient.list(
                ConfigBackup.remoteDir(base, config.folder),
                config.username,
                config.password,
            )
            entries.mapNotNull { entry ->
                if (entry.isDir || entry.name.endsWith(".prev")) return@mapNotNull null
                val parsed = DeviceProfile.parse(entry.name)
                when {
                    parsed != null -> RemoteFile(
                        fileName = entry.name,
                        deviceName = parsed.first,
                        deviceId = parsed.second,
                        sizeBytes = entry.size,
                        modified = entry.modified,
                        // 认「是不是本机」只看 4 位短码，不看整个文件名：
                        // 用户改过设备名之后，云端旧文件的名字还带着旧设备名，
                        // 按整名比对会认不出来，恢复列表里就永远没有「本机」标记。
                        // 短码首次生成后改名不变，是这台设备的稳定身份。
                        isLocal = parsed.second == deviceId,
                    )
                    // 旧版单文件：升级后仍能找回自己的配置
                    entry.name == ConfigBackup.REMOTE_FILE -> RemoteFile(
                        fileName = entry.name,
                        deviceName = "旧版备份",
                        deviceId = "",
                        sizeBytes = entry.size,
                        modified = entry.modified,
                        legacy = true,
                    )
                    else -> null
                }
            }.sortedWith(
                compareByDescending<RemoteFile> { it.isLocal }
                    .thenByDescending { it.modified },
            )
        }
    }

    /** 下载指定文件的原始文本（加密态），解密与解析仍由调用方按用户输入的口令完成。 */
    suspend fun download(config: WebDavConfig, fileName: String): String =
        withContext(Dispatchers.IO) {
            val base = ConfigBackup.baseUrl(config.url, config.port)
            WebDavClient.get(
                ConfigBackup.remoteUrl(base, config.folder, fileName),
                config.username,
                config.password,
            ).toString(Charsets.UTF_8)
        }
}

/**
 * 旧版周期任务的迁移外壳（2026-12-17 起不再上传）。
 *
 * WorkManager 的任务记录存在它自己的数据库里：只要历史版本注册过周期任务，
 * 即便新版代码不再 enqueue，系统仍可能按旧记录拉起进程执行本 Worker。
 * MIUI 会把这种拉起记为「自启动」（用户截图里两次「自启动 | 拒绝」），
 * 这正是要消除的现象。因此本 Worker 被拉起时只做一件事——把那条旧任务清掉，
 * 不读配置、不联网、不上传。进程外的清理做不到，只能等用户下次打开应用时
 * 由 [CloudBackupScheduler.cancelLegacy] 兜底撤销。
 */
class CloudBackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        runCatching {
            WorkManager.getInstance(applicationContext)
                .cancelUniqueWork(CloudBackupScheduler.WORK_NAME)
        }
        return Result.success()
    }
}

/** 只认凭据 / 配置 / 路径这几类确定性问题；网络类一律按可重试处理。 */
internal fun isPermanentBackupFailure(message: String): Boolean =
    message.contains("密码") || message.contains("请先填写") ||
        message.contains("认证") || message.contains("权限") ||
        message.contains("HTTP 401") || message.contains("HTTP 403") ||
        message.contains("HTTP 404") || message.contains("HTTP 405")

/**
 * 自动备份调度：不再注册任何后台周期任务，改为「应用打开时补同步」。
 *
 * 原因（2026-12-17 用户实测）：后台 PeriodicWorkRequest 依赖系统按点拉起进程，
 * MIUI 记为「自启动」并可拒绝；用户要求应用关闭期间不产生同步，等打开后补。
 * 上传是覆盖同一份设备配置（一设备一份），所以隔几天也只补一条，不会堆积多条。
 */
object CloudBackupScheduler {

    internal const val WORK_NAME = "mypureplayer-cloud-backup"

    /** 冷启动与回前台可能同时到达，同一进程内只放行一次补同步。 */
    private val foregroundGate = Mutex()

    /** 撤销历史版本遗留的 WorkManager 周期任务；本版本起不再注册新任务。 */
    fun cancelLegacy(context: Context) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
    }

    /** 兼容旧调用点（保存连接 / 改周期 / 手动上传后）：只撤销旧任务，不重排。 */
    fun apply(context: Context, @Suppress("UNUSED_PARAMETER") autoHours: Int) = cancelLegacy(context)
    fun ensure(context: Context, @Suppress("UNUSED_PARAMETER") autoHours: Int) = cancelLegacy(context)

    /**
     * 回到前台时调用：距上次成功同步超过一个周期（或从未同步过）才补传一次。
     * 网络不可用直接跳过、不更新时间戳，下次打开再试——避免一次失败就吃掉一个周期。
     */
    suspend fun syncIfDue(context: Context) {
        if (!foregroundGate.tryLock()) return
        try {
            val config = runCatching { BackupPrefs.get(context) }.getOrNull() ?: return
            if (!config.autoBackupOn) return
            val now = System.currentTimeMillis()
            val interval = config.autoHours * 3_600_000L
            if (config.lastSyncAt > 0L && now - config.lastSyncAt < interval) return
            if (!networkAvailable(context)) return

            val deviceId = BackupPrefs.deviceId(context)
            try {
                val result = CloudBackup.upload(context, config, config.backupPassword, deviceId)
                BackupPrefs.markSync(context, result.at, "自动备份完成（补同步）")
            } catch (t: Throwable) {
                // 凭据 / 路径类确定性失败要记时间戳，否则每次打开都重试同一份坏配置；
                // 网络类失败也记时间戳，一个周期后再试，避免连续开合反复打服务器。
                val shown = IssueText.reason(t, "自动备份失败")
                BackupPrefs.markSync(context, now, shown)
            }
        } finally {
            foregroundGate.unlock()
        }
    }

    private fun networkAvailable(context: Context): Boolean {
        val manager = runCatching {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return false
        // 与旧 WorkManager 的 NetworkType.CONNECTED 同口径：只要求「有活跃网络」，
        // 不加 NET_CAPABILITY_VALIDATED。备份地址常在内网，设备没有外网时该项为 false，
        // 加上会把内网 WebDAV 的补同步直接跳过。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return manager.activeNetwork != null
        }
        @Suppress("DEPRECATION")
        return manager.activeNetworkInfo?.isConnected == true
    }
}
