package com.yaoahos.mypureplayer.data

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import com.yaoahos.mypureplayer.media.Thumbnails
import java.io.File
import java.security.SecureRandom
import java.util.UUID

/**
 * 保险箱：按保存方式分两种落盘，进入都需要 4-20 位 PIN 或（已启用时）指纹。
 * - 加密保存：AES 密文放应用私有目录 `files/vault`，播放时落到 `cacheDir/vault_play` 临时文件；
 * - 隐藏保存：明文改名成 `<随机串>.vault`，放进**与源文件同卷**的
 *   `Android/media/<包名>/.vault`，旁边一份同名 `.meta`（Base64 包 JSON）记原路径与片名。
 *   与回收站 `.trash` + `.meta` 完全同一套：同卷 rename 瞬间完成，不复制、不占双倍空间，
 *   索引丢了也能靠 `.meta` 把条目原样认领回来。
 */
class VaultRepo(
    private val context: Context,
    /**
     * 内容被解密放回原目录后回调「哪一条 → 落到了哪个路径」。
     *
     * 用途是把 `vault:<id>` 的播放进度迁到原路径，并在历史里补回一条记录
     * （用户要求：移出保险箱后要重新记录历史）。回调在保险箱的锁之外执行，
     * 扫库与写 JSON 不会堵住其它保险箱操作。
     */
    private val onRestored: suspend (List<Pair<VaultEntry, String>>) -> Unit = {},
) {

    private val root: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "vault")

    private val playCache: File
        get() = File(context.cacheDir, "vault_play")

    /**
     * 隐藏保存的根目录：**必须与源文件同卷**。
     *
     * 原来隐藏保存把明文复制到应用私有的 `Android/data/<包名>/files/vault`，
     * 而公共媒体目录在另一个挂载点上，`rename` 只会返回 EXDEV，只能整份复制再删原文件 ——
     * 一个几 GB 的视频要几十秒，还要先腾出同等大小的空闲空间。
     *
     * 这里照回收站 `.trash` 的做法放到源文件所在卷的 `Android/media/<包名>/.vault`：
     * rename 命中即瞬间完成。点开头的目录默认不进文件管理器，` .nomedia` 再挡一次媒体库。
     */
    private fun hiddenRootFor(sourcePath: String): File? {
        val volume = volumeRootOf(sourcePath) ?: return null
        val dir = File(volume, "Android/media/${context.packageName}/$HIDDEN_DIR")
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val noMedia = File(dir, NOMEDIA)
        if (!noMedia.exists()) runCatching { noMedia.createNewFile() }
        return dir
    }

    /** 从绝对路径取所在存储卷的根：`/storage/emulated/0`、`/storage/XXXX-XXXX` */
    private fun volumeRootOf(path: String): File? {
        val segs = path.trim().split('/').filter { it.isNotEmpty() }
        if (segs.size < 3 || segs[0] != "storage") return null
        val volume = if (segs[1] == "emulated") {
            File("/storage/emulated/${segs[2]}")
        } else {
            File("/storage/${segs[1]}")
        }
        return volume.takeIf { it.isDirectory }
    }

    /** 扫得到的隐藏保存根目录；索引丢光时用来认领 `.vault` 里的孤儿 */
    private fun hiddenRoots(): List<File> {
        val out = linkedSetOf<File>()
        fun add(volumePath: String?) {
            if (!volumePath.isNullOrBlank()) {
                out += File(volumePath, "Android/media/${context.packageName}/$HIDDEN_DIR")
            }
        }
        // 不能靠列 /storage 找卷：Android 11+ 起应用只能看到自己那一个卷，
        // 直接 `File("/storage").listFiles()` 在这里返回 null/空，认领永远扫不到东西。
        // 从系统给的应用外部目录反推卷根：/storage/<卷>/Android/data/<包名>/files。
        runCatching {
            context.getExternalFilesDirs(null).filterNotNull().forEach { dir ->
                add(dir.absolutePath.substringBefore("/Android/"))
            }
        }
        // 主存储再兜一次（有的机型 getExternalFilesDirs 只给一条）
        runCatching {
            add(android.os.Environment.getExternalStorageDirectory().absolutePath)
        }
        // 其它卷作为补充：能列出就列，列不到也不影响上面的结果
        runCatching {
            File("/storage").listFiles()?.forEach { vol ->
                if (vol.isDirectory && vol.name != "emulated") add(vol.absolutePath)
            }
        }
        runCatching {
            File("/storage/emulated").listFiles()?.forEach { vol ->
                if (vol.isDirectory) add(vol.absolutePath)
            }
        }
        return out.filter { it.isDirectory }
    }

    private val metaJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    /** 12 位随机十六进制：数据文件名，不含片名也不含扩展名 */
    private fun randomBase(): String {
        val bytes = ByteArray(6)
        secureRandom.nextBytes(bytes)
        return buildString(12) {
            bytes.forEach { append((it.toInt() and 0xff).toString(16).padStart(2, '0')) }
        }
    }

    /** 在目录里取一个不与数据文件、meta 冲突的名字（后缀固定 `.vault`） */
    private fun newHiddenDataFile(dir: File): File {
        repeat(16) {
            val candidate = File(dir, "${randomBase()}.$HIDDEN_SUFFIX")
            if (!candidate.exists() && !metaOf(candidate).exists()) return candidate
        }
        return File(dir, "${UUID.randomUUID().toString().replace("-", "")}.$HIDDEN_SUFFIX")
    }

    /** 数据文件对应的 meta：同目录、同随机串、后缀换成 `.meta` */
    private fun metaOf(data: File): File =
        File(data.parentFile, "${data.nameWithoutExtension}.$META_SUFFIX")

    /** 这个文件名是不是隐藏保存的数据文件（含旧版 `h_` 前缀） */
    private fun isHiddenDataName(name: String): Boolean =
        name.endsWith(".$HIDDEN_SUFFIX") || name.startsWith(LEGACY_HIDDEN_PREFIX)

    /**
     * 把条目信息写到 `.vault` 旁边；写失败不影响移入流程，索引里的条目仍在。
     *
     * 内容是 Base64 包着的 JSON：数据文件名已经随机化了，meta 里再明写
     * `"fileName":"第一集.mp4"` 等于把刚藏起来的信息又摊开。这不是加密（能解 Base64
     * 就能读），只是不让文件管理器里随手一点就看到片名 —— 与回收站的 meta 同一个口径。
     */
    private fun writeHiddenMeta(entry: VaultEntry, data: File) {
        val file = metaOf(data)
        runCatching {
            file.parentFile?.mkdirs()
            val raw = metaJson.encodeToString(VaultEntry.serializer(), entry)
            file.writeText(Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        }.onFailure {
            android.util.Log.w("VaultRepo", "写 meta 失败：${file.absolutePath}", it)
        }
    }

    /** 读数据文件旁的 meta；没有或损坏返回 null，调用方退回占位条目 */
    private fun readHiddenMeta(data: File): VaultEntry? {
        val file = metaOf(data)
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText().trim()
            val raw = if (text.startsWith("{")) text
            else String(Base64.decode(text, Base64.NO_WRAP), Charsets.UTF_8)
            metaJson.decodeFromString(VaultEntry.serializer(), raw)
        }.getOrNull()
    }

    private val entryStore = JsonStore(
        File(context.filesDir, "vault.json"),
        ListSerializer(VaultEntry.serializer()),
    ) { emptyList() }

    private val configStore = JsonStore(
        File(context.filesDir, "vault_config.json"),
        VaultConfig.serializer(),
    ) { VaultConfig() }

    private val _entries = MutableStateFlow<List<VaultEntry>>(emptyList())
    val entries: StateFlow<List<VaultEntry>> = _entries.asStateFlow()

    private val _config = MutableStateFlow(VaultConfig())
    val config: StateFlow<VaultConfig> = _config.asStateFlow()

    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    /**
     * 配置文件损坏 / 丢失，但磁盘上还有加密文件。
     *
     * 这种状态下**不能**把「配置为空」当成「从未启用保险箱」：照向导重设一次密码
     * 就会生成新的数据密钥，旧密文从此永远解不开。界面据此显示错误页并禁止设置密码。
     */
    private val _configBroken = MutableStateFlow(false)
    val configBroken: StateFlow<Boolean> = _configBroken.asStateFlow()

    /** 保险箱目录里是否还有密文（判断配置丢失时是否会误伤已有文件） */
    private fun hasCiphertexts(): Boolean = runCatching {
        root.isDirectory && root.listFiles()
            ?.any { it.isFile && it.name.endsWith(".bin") } == true
    }.getOrDefault(false)

    private val mutex = Mutex()

    /**
     * 条目 id 的发号器：与 [TrashRepo] 同一套做法。
     *
     * 原来用 `System.currentTimeMillis() + index`：同一批次内 index 不同还安全，
     * 但跨批次（时钟被回拨、或两次添加落在同一毫秒）就会撞号。
     * 撞号的后果很实在：`items(key = { it.id })` 直接抛异常导致保险箱页打不开，
     * `deletePermanently` 按 id 过滤会把另一条一起删掉。
     */
    private val lastId = java.util.concurrent.atomic.AtomicLong(0)

    private val secureRandom = java.security.SecureRandom()

    /** 4 字节随机串（8 位十六进制）：让密文文件名不会因为批次/时钟而重名 */
    private fun randomHex(): String {
        val bytes = ByteArray(4)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private fun nextId(): Long {
        while (true) {
            val prev = lastId.get()
            val next = maxOf(System.currentTimeMillis(), prev + 1)
            if (lastId.compareAndSet(prev, next)) return next
        }
    }

    /**
     * 把历史数据里重复的 id 重新发号，并把基线抬到最大值之上。
     *
     * 注意一个代价：`vault:<id>` 是播放进度的键，改 id 的那一条会丢掉续播位置。
     * 但它本来就和别人共用一个键、进度也是串的，改掉比一直串着好。
     */
    private fun ensureUniqueIds(list: List<VaultEntry>): List<VaultEntry> {
        val maxExisting = list.maxOfOrNull { it.id } ?: 0L
        lastId.updateAndGet { prev -> maxOf(prev, maxExisting) }
        val seen = HashSet<Long>(list.size)
        var changed = false
        val out = list.map { entry ->
            if (seen.add(entry.id)) {
                entry
            } else {
                changed = true
                entry.copy(id = nextId())
            }
        }
        return if (changed) out else list
    }

    /** 目录所在卷的可用字节数；取不到时返回 [Long.MAX_VALUE]，宁可放行也不误伤 */
    private fun freeBytes(dir: File): Long = runCatching {
        android.os.StatFs(dir.absolutePath).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    /** 人类可读的体积，只用于错误提示 */
    private fun readSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.0f MB", bytes / (1L shl 20).toDouble())
        else -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
    }

    /**
     * 隐藏保存：原样复制一份明文到保险箱目录。
     *
     * 和加密一样多写一份、要留同等空闲空间，但没有任何密码学变换，所以快。
     * 进度按整数百分比回调：逐 buffer 通知会把界面的 progress 状态刷爆。
     */
    private fun copyPlain(source: File, target: File, onProgress: (Float) -> Unit): Boolean {
        val total = source.length()
        var copied = 0L
        var lastPct = -1
        return runCatching {
            source.inputStream().use { input ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        val pct = if (total > 0L) (copied * 100L / total).toInt() else 100
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress((pct / 100f).coerceIn(0f, 1f))
                        }
                    }
                    out.fd.sync()
                }
            }
            target.length() == total
        }.getOrDefault(false)
    }

    /**
     * 自动上锁：解锁后 5 分钟无操作就收回。
     *
     * 之前只有「离开保险箱页面立即上锁」一条规则，副作用是隐藏视频、从播放页
     * 返回这些正常操作都会撞上"再输一遍密码"，看起来就像功能坏了。现在改成
     * 会话式：页内跳转不打断，切后台（ON_STOP）立刻锁，前台闲置 5 分钟也锁。
     */
    private val autoLockScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
    )
    private var autoLockJob: kotlinx.coroutines.Job? = null

    /**
     * 移入保险箱时「把封面搬进去」的后台作用域。
     *
     * 封面只能在明文还在的时候取（密文再也抽不出画面），所以这一步必须在删明文之前
     * 完成；但它并不需要占用加密的时间窗。串行写在加密之后，进度条会停在同一格好几秒
     * ——与「移入回收站」那次是同一类问题（见 [TrashRepo.coverScope]）。改成与加密
     * 并行、删明文之前汇合，等待量从「加密 + 抽帧」变成两者取慢的那个。
     */
    private val coverScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() +
            Dispatchers.IO.limitedParallelism(2),
    )

    val hasPin: Boolean get() = _config.value.enabled

    /** 当前保存方式；只决定**新加入**的视频怎么写，已有条目按自己的文件名判断 */
    val storageMode: String get() = _config.value.mode
    val isHiddenMode: Boolean get() = storageMode == MODE_HIDDEN

    /**
     * 这一条存的是隐藏保存的明文，还是密文。
     *
     * 不读配置里的 mode：切换只在空箱时允许，所以两种文件不会混在一个箱子里；
     * 但配置万一丢了，按文件名判断仍能用正确方式播放和移出，不会把明文当密文解。
     */
    fun isPlainStored(entry: VaultEntry): Boolean = isHiddenDataName(entry.storedName)

    /**
     * 切换保存方式。保险箱必须为空 —— 已有视频的存放格式跟着切换走，
     * 会让整箱文件用错误方式读取（密文被当明文播、明文被当密文解）。
     *
     * 除了索引为空，还扫一遍目录：索引写失败时文件可能已经在目录里，
     * 这种"看起来空、实际有文件"的状态切过去同样会读不出来。
     */
    suspend fun setMode(mode: String): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (mode != MODE_ENCRYPT && mode != MODE_HIDDEN) {
                return@withLock Result.failure(IllegalStateException("未知的保存方式"))
            }
            // 以磁盘配置为准：从存储页直接进来时未必 load 过，内存可能还是默认值
            val stored = configStore.read()
            if (mode == stored.mode) {
                _config.value = stored
                return@withLock Result.success(Unit)
            }
            if (_entries.value.isNotEmpty() || entryStore.read().isNotEmpty()) {
                return@withLock Result.failure(
                    IllegalStateException("保险箱里还有视频，请先全部移出后再切换"),
                )
            }
            val residue = runCatching {
                root.listFiles()?.any { f ->
                    f.isFile && !f.name.endsWith(".tmp") && !f.name.endsWith(".del")
                }
            }.getOrDefault(false) == true ||
                hiddenRoots().any { dir ->
                    runCatching {
                        dir.listFiles()?.any { it.isFile && isHiddenDataName(it.name) }
                    }.getOrDefault(false) == true
                }
            if (residue) {
                return@withLock Result.failure(
                    IllegalStateException("保险箱文件夹里还有残留文件，请先清理后再切换"),
                )
            }
            val next = stored.copy(mode = mode)
            if (!writeConfig(next)) {
                return@withLock Result.failure(IllegalStateException("保存设置失败，请重试"))
            }
            _config.value = next
            Result.success(Unit)
        }
    }

    suspend fun load() {
        val stored = configStore.read()
        // 不在冷启动时解密钥：v3 密钥需要 PIN 才能解，必须等用户验证。
        // 旧格式（仅 Keystore 包裹）保持原样，解锁时会走对应的兼容解包路径。
        _config.value = stored
        // 两种「配置看起来是空」的情况都要当成损坏：文件解析失败（已留底备份），
        // 或文件直接没了但密文还在。后者多半是用户清了应用数据、或从没同步过备份。
        _configBroken.value = configStore.corruptBackupFile != null || (!stored.enabled && hasCiphertexts())
        // 播放缓存里是解密出来的明文，只在播放期间需要。进程被杀/崩溃时来不及清，
        // 启动时统一清一遍（正常退出也会清，这里是兜底）。
        withContext(Dispatchers.IO) {
            runCatching { playCache.listFiles()?.forEach { it.deleteRecursively() } }
        }
        val raw = entryStore.read()
        val sorted = raw.sortedByDescending { it.addedAt }
        val healed = ensureUniqueIds(sorted)
        // 把「密文在、索引里没有」的文件补回来（见 adoptOrphans）。放在 load 而不是
        // 只在进入保险箱时扫：隐藏失败的后果是文件对用户不可见，越早补回来越好。
        // 顺便把旧版 `h_…mp4` 改成 `.vault` + `.meta`，再按新名字扫孤儿。
        val (migrated, adopted) = withContext(Dispatchers.IO) {
            val m = migrateLegacyHidden(healed)
            m to (adoptOrphans(m) + adoptHiddenOrphans(m))
        }
        val all = (adopted + migrated).sortedByDescending { it.addedAt }
        _entries.value = all
        // 有认领或自愈结果就回写，失败由 writeEntries 兜住（下次启动还能再扫一遍）
        if (all != sorted) writeEntries(all)
    }

    /**
     * 认领「密文在、索引里没有」的文件。
     *
     * 隐藏的落盘顺序是「加密写完 → 删原文件 → 记索引」。最后一步失败（空间不足、
     * 目录不可写）时密文已经在 vault 里、原文件也删掉了，索引却不知道它 ——
     * 界面上完全看不到这个文件，磁盘却一直被占着，用户理解成「文件丢了」。
     * 索引写失败本身可以下次再写，但前提是文件找得回来，所以加载时扫一遍目录。
     *
     * 文件名里带着加密时刻（`v_<毫秒>_<序号>_<随机>.bin`），拿不到原名就按它生成
     * 一个可排序的占位名：至少能播、能删、能移出，而不是变成不可见的占用。
     * 加密中断留下的 `.tmp` 没有完整末尾、解不开，直接清掉。
     */
    private fun adoptOrphans(known: List<VaultEntry>): List<VaultEntry> {
        val dir = root
        if (!dir.isDirectory) return emptyList()
        val knownNames = known.mapTo(HashSet()) { it.storedName }
        val out = mutableListOf<VaultEntry>()
        dir.listFiles().orEmpty().forEach { f ->
            if (!f.isFile) return@forEach
            // .tmp 是加密/解密中断留下的半截文件，.del 是移出时删不掉的密文：
            // 两者都不能被认领，否则会变成一条永远解不开的占位记录。
            if (f.name.endsWith(".tmp") || f.name.endsWith(".del")) {
                runCatching { f.delete() }
                return@forEach
            }
            if (!f.name.endsWith(".bin") || f.name in knownNames) return@forEach
            val millis = ORPHAN_STAMP.find(f.name)?.groupValues?.get(1)?.toLongOrNull()
                ?: f.lastModified().takeIf { it > 0 }
                ?: System.currentTimeMillis()
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US)
                .format(java.util.Date(millis))
            val placeholder = "已加密视频_$stamp.mp4"
            out += VaultEntry(
                id = nextId(),
                title = "已加密视频_$stamp",
                fileName = placeholder,
                originalPath = "",
                sizeBytes = f.length(),
                addedAt = millis,
                storedName = f.name,
            )
        }
        return out
    }

    /**
     * 把旧版隐藏条目 `h_<毫秒>_<序号>_<随机>.<原扩展名>` 迁移成 `<随机>.vault` + `.meta`。
     *
     * 旧格式把原扩展名留在文件名里，文件管理器里一眼就能看出是视频；新格式统一 `.vault`。
     * 只做同目录改名（元数据操作，几 GB 也瞬间完成），不动内容：
     * - 改名失败：保持旧名，条目照旧能播、能移出；
     * - 改名成功但索引没写成：下次加载靠 `.meta` 原样认领，也不会丢。
     */
    private fun migrateLegacyHidden(known: List<VaultEntry>): List<VaultEntry> {
        if (known.none { it.storedName.startsWith(LEGACY_HIDDEN_PREFIX) }) return known
        return known.map { entry ->
            if (!entry.storedName.startsWith(LEGACY_HIDDEN_PREFIX)) return@map entry
            val data = fileOf(entry)
            val dir = data.parentFile
            if (dir == null || !data.isFile) return@map entry
            val target = newHiddenDataFile(dir)
            if (!runCatching { data.renameTo(target) }.getOrDefault(false)) return@map entry
            val next = entry.copy(storedName = target.name)
            writeHiddenMeta(next, target)
            // 缩略图的 key 是 storedName，跟着改名一起搬，否则列表里又变成默认图标
            runCatching { Thumbnails.moveVaultThumb(context, entry.storedName, target.name) }
            next
        }
    }

    /**
     * 认领隐藏保存的孤儿：`.vault` 存的是明文，后缀 `.vault` 即可判断是隐藏条目。
     *
     * 改名是「先动文件、后写索引」，索引写失败时文件还在 `.vault` 里却看不到。
     * 与回收站一致：优先读旁边的 `.meta`，原路径、片名、大小、时长都能原样拿回来；
     * meta 缺失（旧版 `h_` 条目、或 meta 没写成功）才退到占位名 ——
     * 给同卷 Movies 下的路径，[fileOf] 靠它定位同卷的 `.vault`，用户至少能播放、
     * 移出、彻底删除，而不是留下一份看不见的占用。
     */
    private fun adoptHiddenOrphans(known: List<VaultEntry>): List<VaultEntry> {
        val knownNames = known.mapTo(HashSet()) { it.storedName }
        val knownIds = known.mapTo(HashSet()) { it.id }
        val out = mutableListOf<VaultEntry>()
        hiddenRoots().forEach { dir ->
            val files = dir.listFiles().orEmpty()
            files.forEach { f ->
                if (!f.isFile) return@forEach
                // .tmp / .del 是中断留下的半截文件，先清掉再判断名字
                if (f.name.endsWith(".tmp") || f.name.endsWith(".del")) {
                    runCatching { f.delete() }
                    return@forEach
                }
                if (!isHiddenDataName(f.name) || f.name in knownNames) return@forEach
                val meta = readHiddenMeta(f)
                if (meta != null) {
                    // meta 里的 id 可能和索引里现存条目撞（索引回滚过），换一个再收录
                    val id = if (meta.id in knownIds) nextId() else meta.id
                    out += meta.copy(id = id, storedName = f.name)
                    return@forEach
                }
                val millis = HIDDEN_STAMP.find(f.name)?.groupValues?.get(1)?.toLongOrNull()
                    ?: f.lastModified().takeIf { it > 0 }
                    ?: System.currentTimeMillis()
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US)
                    .format(java.util.Date(millis))
                val fileName = "已隐藏视频_$stamp"
                // .vault → 包名 → media → Android → 卷根
                val volume = dir.parentFile?.parentFile?.parentFile?.parentFile
                val originalPath = if (volume != null) {
                    File(volume, "Movies/$fileName").absolutePath
                } else {
                    ""
                }
                out += VaultEntry(
                    id = nextId(),
                    title = fileName,
                    fileName = fileName,
                    originalPath = originalPath,
                    sizeBytes = f.length(),
                    addedAt = millis,
                    storedName = f.name,
                )
            }
            // 数据文件已经不在了的 meta 一并清掉：移出时删 meta 失败、或用户手动动过文件
            files.filter { it.isFile && it.name.endsWith(".$META_SUFFIX") }.forEach { m ->
                val data = File(dir, "${m.nameWithoutExtension}.$HIDDEN_SUFFIX")
                if (!data.exists()) runCatching { m.delete() }
            }
        }
        return out
    }

    /**
     * 按「原文件路径」查保险箱条目 id。
     *
     * 隐藏完成后紧接着要用它：视频进了保险箱，播放器那边拿到的 id 是 `vault:<id>`，
     * 隐藏前记在历史里的观看位置必须挂到这个键上，否则保险箱里从头开始播。
     * 内存里没有（冷启动后保险箱还没打开过）就直接读一次索引文件 ——
     * 这个方法都在 IO 协程里调用，读一次小 JSON 不影响界面。
     */
    suspend fun entryIdForOriginalPath(path: String): Long? {
        if (path.isBlank()) return null
        _entries.value.firstOrNull { it.originalPath == path }?.let { return it.id }
        return runCatching { entryStore.read() }
            .getOrNull()
            ?.firstOrNull { it.originalPath == path }
            ?.id
    }

    // ------------------------------------------------------------ 门禁

    /**
     * PIN 4~20 位，允许字母数字。
     *
     * 下限从 6 放到 4（第 19 轮用户要求）：四位数字是手机上最顺手的长度。
     * 真正保护内容的是「PBKDF2 派生 + Keystore 封装 + 5 次失败退避锁定」，
     * 而不是长度本身；4 位方便日常使用，愿意更长也随便输。
     */
    fun isPinValid(pin: String): Boolean =
        pin.length in MIN_PIN..MAX_PIN && pin.all { it.isLetterOrDigit() }

    /** 设置密码界面用它判断「刚好是下限」，好提示一声弱密码（只提示、不阻断）。 */
    fun minPinLength(): Int = MIN_PIN

    /**
     * 把输入规整成半角字母数字。
     *
     * 中文输入法在中文状态下会把数字打成全角（１２３４），全角字符同样
     * `isLetterOrDigit` 为 true，于是"能设进去、却怎么都解不开"——
     * 实测就是这样踩的。这里统一做 NFKC 归一（全角→半角）再过滤，
     * 任何键盘状态、粘贴进来的文本都落到同一套字符集。
     */
    fun normalizePin(raw: String): String =
        java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC)
            .filter { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }
            .take(MAX_PIN)

    /** 最近一次设置 PIN 失败的原因（供界面给出可行动的提示） */
    var lastSetPinError: String? = null
        private set

    /**
     * 首次设置或修改 PIN。
     *
     * [biometric] 只表示「用户希望在设置完成后开启指纹」，真正的封装必须等
     * BiometricPrompt 认证成功拿到 Cipher 之后再做（见 [setBiometricWithCipher]），
     * 否则 Keystore 会以 UserNotAuthenticatedException 拒绝，指纹永远开不起来。
     *
     * [currentPin] 只在「磁盘上已有一把包裹好的数据密钥、但内存里没有」时需要：
     * 用来就地解出原来的 DEK 再重包。**绝不能绕过它去新建密钥**——
     * 那会把已有密文的密钥换掉，文件从此永远解不开（见下）。
     */
    suspend fun setPin(
        rawPin: String,
        biometric: Boolean = false,
        currentPin: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        lastSetPinError = null
        val pin = normalizePin(rawPin)
        if (!isPinValid(pin)) {
            lastSetPinError = "密码需为 $MIN_PIN~$MAX_PIN 位字母或数字"
            return@withContext false
        }
        val cfg = _config.value

        // 配置丢了但密文还在：这里绝不能新建密钥。旧实现在这种状态下会直接生成一把
        // 新 DEK，用户以为「重置了密码」，其实保险箱里所有文件从此解不开。
        if (!cfg.enabled && hasCiphertexts()) {
            _configBroken.value = true
            lastSetPinError = "保险箱里还有加密文件，但配置已丢失或损坏。此时设置新密码会让这些文件永远打不开，请先恢复 vault_config.json 的备份。"
            return@withContext false
        }

        // 关键：改密码只换「包裹 DEK 的钥匙」，DEK 本身必须保持不变。
        //
        // 旧实现是 `cryptoKeyFromMemory() ?: 新建 DEK`：只要此刻内存里没有密钥
        // （冷启动、自动上锁、切过后台），设置/修改密码就会悄悄换一把新 DEK，
        // 而磁盘上的密文全是旧 DEK 加密的 —— 表现就是「保险箱里的视频打不开、
        // 移不出来、关闭保险箱后文件全没了」，且无法恢复。
        // 现在：内存没有就拿 [currentPin] 现解一次；解不出来且已经存在包裹密钥时，
        // 直接拒绝，绝不覆盖。
        var existingKey = cryptoKeyFromMemory()
        if (existingKey == null && cfg.wrappedKey.isNotBlank()) {
            val candidate = currentPin?.let { normalizePin(it).ifBlank { it } }
            if (candidate != null) {
                existingKey = runCatching {
                    Crypto.unlockWithPin(candidate, cfg.salt, cfg.pinHash, cfg.wrappedKey)
                }.getOrNull()
            }
            if (existingKey == null) {
                lastSetPinError = "保险箱里已有加密文件，请先用原密码解锁再改密码，否则文件会解不开"
                return@withContext false
            }
        }
        runCatching {
            val salt = Crypto.newSalt()
            val finalKey = existingKey ?: Crypto.newWrappedKey(pin, salt).second
            val newWrapped = Crypto.rewrapKey(finalKey, pin, salt)
            Crypto.installKey(finalKey)

            val next = _config.value.copy(
                pinHash = Crypto.sealPinHash(pin, salt),
                salt = salt,
                enabled = true,
                // 换 PIN 会换盐，旧的指纹密文已无法再包同一把 DEK，先清掉等待重新录入
                biometric = false,
                wrappedKey = newWrapped,
                bioWrappedKey = "",
                failedAttempts = 0,
                lockedUntil = 0L,
            )
            if (!writeConfig(next)) error("写入配置失败，请检查存储空间")
            _config.value = next
            _unlocked.value = true
            scheduleAutoLock()
            true
        }.onFailure {
            android.util.Log.e("VaultRepo", "setPin failed", it)
            lastSetPinError = "设置密码失败：${it.message ?: it.javaClass.simpleName}"
        }.getOrDefault(false)
    }

    /**
     * 单独开关指纹解锁，不改密码。
     * 关闭：清掉指纹密文（Keystore 里的生物密钥留着无害，下次开启会重新封装）。
     * 开启必须走 [setBiometricWithCipher]：需要 BiometricPrompt 认证过的 Cipher。
     */
    suspend fun setBiometric(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val cfg = _config.value
        if (!cfg.enabled) return@withContext false
        if (!enabled) {
            val next = cfg.copy(biometric = false, bioWrappedKey = "")
            if (!writeConfig(next)) return@withContext false
            _config.value = next
            return@withContext true
        }
        // 没有认证过的 Cipher 时无法开启：调用方应先用 beginBioEnrollCipher 弹指纹
        false
    }

    /** 修改「保险箱内禁止截屏」开关。无需验证：这是宽松方向的开关，打开/关闭都立即生效。 */
    suspend fun setBlockCapture(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val cfg = _config.value
        if (cfg.blockCapture == enabled) return@withContext true
        val next = cfg.copy(blockCapture = enabled)
        if (!writeConfig(next)) return@withContext false
        _config.value = next
        true
    }

    /** 开启指纹解锁用的加密 Cipher（交给 BiometricPrompt 作为 CryptoObject） */
    fun beginBioEnrollCipher(): javax.crypto.Cipher? = Crypto.beginBioWrapCipher()

    /**
     * 指纹认证成功后用它返回的 Cipher 封装当前数据密钥，正式开启指纹解锁。
     * 只有已解锁会话（内存里有 DEK）才能做，这也顺便保证「本人 + 已知密码」双条件。
     */
    suspend fun setBiometricWithCipher(cipher: javax.crypto.Cipher): Boolean =
        withContext(Dispatchers.IO) {
            val cfg = _config.value
            if (!cfg.enabled) return@withContext false
            val key = cryptoKeyFromMemory() ?: return@withContext false
            val bio = Crypto.wrapWithBioCipher(cipher, key) ?: return@withContext false
            val next = cfg.copy(biometric = true, bioWrappedKey = bio)
            if (!writeConfig(next)) return@withContext false
            _config.value = next
            true
        }

    /** 当前内存中的密钥（由 verifyPin / 解锁流程安装），用于改 PIN 时重包 */
    private fun cryptoKeyFromMemory(): javax.crypto.spec.SecretKeySpec? =
        Crypto.currentKeyOrNull()

    /** 剩余锁定时间（毫秒），0 表示未锁定 */
    fun lockRemainingMs(): Long =
        (_config.value.lockedUntil - System.currentTimeMillis()).coerceAtLeast(0L)

    /** PIN 输错的震动反馈（best-effort，无震动硬件的设备静默跳过） */
    fun vibrateWrongPin(context: android.content.Context) {
        runCatching {
            val vib = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val manager = context.getSystemService(android.content.Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(android.content.Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                vib?.vibrate(android.os.VibrationEffect.createOneShot(90, 160))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(90L)
            }
        }
    }

    /**
     * 「配置还在、但设备上的安全密钥已经没了」。
     *
     * 典型来源：卸载重装 / 清除应用数据 / 恢复出厂 / 换机从备份恢复 ——
     * AndroidKeyStore 密钥不参与备份，会整体消失。此时 PIN 永远验不过，
     * 但界面若只说「密码错误」，用户会误以为记错了密码、反复试到锁定。
     * 上层据此给出明确提示，避免误导。
     */
    fun sealKeyLost(): Boolean {
        val cfg = _config.value
        return cfg.enabled && cfg.salt.isNotBlank() && !Crypto.pinSealKeyExists()
    }

    /**
     * 校验 PIN 并解出数据密钥。
     *
     * 两点关键：
     *  - PBKDF2 在主线程跑会直接把界面冻住（旧版 60 万次 × 2 次要几秒），必须放到后台；
     *  - 校验与解包共用一次派生（[Crypto.unlockWithPin]），比原来快一倍。
     * 打开成功后顺手把旧格式（60 万次 / 旧包装）升级成当前格式，下次解锁更快。
     */
    suspend fun verifyPin(rawPin: String): Boolean {
        val pin = normalizePin(rawPin)
        val cfg = _config.value
        if (!cfg.enabled || cfg.salt.isBlank()) return false
        if (lockRemainingMs() > 0L) return false

        // 候选口令：先用归一化后的半角串；若不通过，再退回用户原样输入。
        // 旧版本（第 19 轮之前）把输入直接落进哈希，中文输入法打出的全角
        // 数字会原样存下来，升级后只认半角就会"密码明明没记错却解不开"。
        // 用原串兜底命中后立刻把摘要与包装改写到归一化串上，之后只需一次尝试。
        val candidates = buildList {
            add(pin)
            val raw = rawPin.trim()
            if (raw.isNotEmpty() && raw != pin) add(raw)
        }

        var key: javax.crypto.spec.SecretKeySpec? = null
        var used: String? = null
        for (candidate in candidates) {
            val k = withContext(Dispatchers.Default) {
                Crypto.unlockWithPin(candidate, cfg.salt, cfg.pinHash, cfg.wrappedKey)
            }
            if (k != null) { key = k; used = candidate; break }
        }

        if (key != null) {
            Crypto.installKey(key)
            _unlocked.value = true
            scheduleAutoLock()
            val canonical = pin.ifBlank { used ?: pin }
            var next = cfg.copy(failedAttempts = 0, lockedUntil = 0L)
            // 旧格式自动升级：重写摘要与包装，下次解锁只跑一次 10 万次派生；
            // 同时把用旧串命中的情况一并收敛到归一化串。
            if (used != canonical ||
                !cfg.pinHash.startsWith(KH2_PREFIX) ||
                (!cfg.wrappedKey.isNullOrBlank() && !cfg.wrappedKey.startsWith(V4_PREFIX))
            ) {
                runCatching {
                    val upgraded = next.copy(
                        pinHash = Crypto.sealPinHash(canonical, cfg.salt),
                        wrappedKey = Crypto.rewrapKey(key, canonical, cfg.salt),
                    )
                    configStore.write(upgraded)
                    next = upgraded
                }
            }
            _config.value = next
            return true
        }

        val attempts = cfg.failedAttempts + 1
        // 5 次后开始退避：5 次 30s，6 次 2min，之后每次翻倍，上限 24h
        val lockedUntil = if (attempts >= 5) {
            val minutes = 1L shl (attempts - 5)
            System.currentTimeMillis() + (minutes * 60_000L).coerceAtMost(24L * 3600_000L)
        } else 0L
        val next = cfg.copy(failedAttempts = attempts, lockedUntil = lockedUntil)
        // 计数只是节流用途，写失败不影响本次判定，更不能让解锁页闪退
        writeConfig(next)
        _config.value = next
        return false
    }

    companion object {
        /** 密码长度下限 / 上限：与设置页、解锁页的提示文案保持一致 */
        /** 前台闲置多久自动上锁 */
        const val AUTO_LOCK_MS = 5L * 60L * 1000L
        const val MIN_PIN = 4
        const val MAX_PIN = 20

        /** 保险箱保存方式，与 VaultConfig.mode 取值一致 */
        const val MODE_ENCRYPT = "encrypt"
        const val MODE_HIDDEN = "hidden"

        private const val KH2_PREFIX = "KH2:"
        private const val V4_PREFIX = "V4:"
        /** 隐藏保存的数据文件后缀：文件名是随机串，与回收站 `.trash` 同一个做法 */
        private const val HIDDEN_SUFFIX = "vault"

        /** 隐藏条目的信息文件后缀：Base64 包 JSON，与回收站同名 */
        private const val META_SUFFIX = "meta"

        /** 旧版隐藏条目的文件名前缀（`h_<毫秒>_<序号>_<随机>.<原扩展名>`），仍要能识别 */
        private const val LEGACY_HIDDEN_PREFIX = "h_"

        /** 隐藏保存目录：与回收站 `.trash` 同级，位于源文件所在卷 */
        private const val HIDDEN_DIR = ".vault"
        private const val NOMEDIA = ".nomedia"

        /** 旧版隐藏名里的移入时刻，认领孤儿时用来还原加入时间 */
        private val HIDDEN_STAMP = Regex("^h_(\\d{13})_")

        /** 密文名里的加密时刻：`v_<13 位毫秒>_<序号>_<随机串>.bin` */
        private val ORPHAN_STAMP = Regex("^v_(\\d{13})_")
    }

    /** 指纹认证成功后调用：解密器已由 BiometricPrompt 的 CryptoObject 解出密钥 */
    fun onBiometricUnlocked(cipher: javax.crypto.Cipher): Boolean {
        val ok = Crypto.unwrapWithBioCipher(cipher)
        if (ok) {
            _config.value = _config.value.copy(failedAttempts = 0, lockedUntil = 0L)
            _unlocked.value = true
            scheduleAutoLock()
        }
        return ok
    }

    /** 准备指纹解锁用的 Cipher（需在 BiometricPrompt 中作为 CryptoObject 使用） */
    fun bioCipher(): javax.crypto.Cipher? = Crypto.bioDecryptCipher(_config.value.bioWrappedKey)

    fun lock() {
        // 一并清掉内存中的数据密钥：锁定后内存里不应残留可解密的密钥材料。
        // 播放中的临时解密文件是独立明文副本，由播放器在退出时清理，不受影响。
        autoLockJob?.cancel()
        autoLockJob = null
        Crypto.clearKey()
        _unlocked.value = false
    }

    private fun scheduleAutoLock() {
        autoLockJob?.cancel()
        autoLockJob = autoLockScope.launch {
            kotlinx.coroutines.delay(AUTO_LOCK_MS)
            lock()
        }
    }

    /** 关闭保险箱的结果：移出成功数 / 失败数 / 给用户看的一句话 */
    data class DisableResult(val restored: Int, val failed: Int, val message: String)

    /**
     * 关闭保险箱：把内容全部解密回原目录，全部成功后才清除 PIN。
     *
     * 这里以前是无条件清门禁的，只要有一个文件没搬出去（原目录不可写、
     * 空间不足、文件已经被别处删掉），它就会留在加密目录里，而 PIN 已经被抹掉 ——
     * 文件还在，但**永远解不开了**，用户看到的就是「关闭保险箱后文件全丢了」。
     * 现在改成：只要还有没搬出去的，就保留门禁和密钥，并把原因说清楚，
     * 让他先修好权限/空间再关一次。
     */
    suspend fun disable(
        onProgress: (Int, Int, Float) -> Unit = { _, _, _ -> },
    ): DisableResult {
        val restoredOut = mutableListOf<Pair<VaultEntry, String>>()
        val result = withContext(Dispatchers.IO) {
            mutex.withLock {
                val list = _entries.value
                val needKey = list.any { !isPlainStored(it) }
                if (!_unlocked.value || (needKey && Crypto.currentKeyOrNull() == null)) {
                    return@withLock DisableResult(
                        0,
                        list.size,
                        "保险箱已锁定，请先解锁再关闭",
                    )
                }
                var restored = 0
                var failed = 0
                var firstError: String? = null
                list.forEachIndexed { index, entry ->
                    if (restoreInternal(
                            entry = entry,
                            restoredOut = restoredOut,
                            onProgress = { p -> onProgress(index, list.size, p) },
                            deferScan = true,
                        ) != null
                    ) {
                        restored++
                    } else {
                        failed++
                        if (firstError == null) firstError = lastRestoreError
                    }
                }
                // 统一扫一次：restoredOut 里就是这次真的落回原处的路径。
                // 逐条 deferScan 攒下来，在这里一次交给 MediaScanner。
                if (restoredOut.isNotEmpty()) {
                    runCatching {
                        FileOps.scan(context, *restoredOut.map { it.second }.toTypedArray())
                    }
                }
                if (failed > 0) {
                    return@withLock DisableResult(
                        restored,
                        failed,
                        "有 $failed 个视频没能移出（${firstError ?: "原因未知"}），" +
                            "保险箱已保留，避免文件再也取不出来",
                    )
                }
                // 内容已全部解密移出，此时清门禁才是安全的。
                // 写不进去就保持原状：视频都已经在原处了，用户下次还能再关一次；
                // 反过来只清内存不清盘，重启后门禁还在、密文却空了，更难解释。
                // 关闭保险箱只清门禁，保留用户选过的保存方式：
                // 下次重新开启时不必再选一次，否则会误以为"切换没记住"。
                val blank = VaultConfig(mode = storageMode)
                if (!writeConfig(blank)) {
                    return@withLock DisableResult(
                        restored,
                        0,
                        "视频已全部移出，但关闭保险箱失败，请重试",
                    )
                }
                _config.value = blank
                autoLockJob?.cancel()
                autoLockJob = null
                Crypto.clearKey()
                _unlocked.value = false
                // 存放目录里只剩空壳时一并清掉，避免占用空间、也让下次是干净状态
                runCatching { if (root.listFiles()?.isEmpty() != false) root.deleteRecursively() }
                hiddenRoots().forEach { dir ->
                    runCatching {
                        // 先把「数据文件已经不在」的 meta 清掉；只要还剩一条隐藏数据，
                        // 整个目录就保持原样（移出失败时条目仍在，不能动它的 meta）
                        dir.listFiles().orEmpty()
                            .filter { it.isFile && it.name.endsWith(".$META_SUFFIX") }
                            .forEach { m ->
                                val data = File(dir, "${m.nameWithoutExtension}.$HIDDEN_SUFFIX")
                                if (!data.exists()) m.delete()
                            }
                        val left = dir.listFiles().orEmpty()
                        if (left.none { isHiddenDataName(it.name) }) {
                            left.forEach { if (it.isFile) it.delete() }
                            dir.delete()
                        }
                    }
                }
                // 逐条移出时已经把图搬回本地；这里兜底清一次，防止有孤儿条目留下明文封面
                runCatching { Thumbnails.dropAllVaultThumbs(context) }
                DisableResult(restored, 0, "已移出 $restored 个视频，保险箱已关闭")
            }
        }
        if (restoredOut.isNotEmpty()) onRestored(restoredOut)
        return result
    }

    // ------------------------------------------------------------ 内容

    /**
     * 条目的实际存放位置。明文按原路径所在卷找 `.vault`；老索引里没有卷信息时
     * 回落到应用私有目录，避免直接抛空指针（[adoptHiddenOrphans] 会补回卷信息）。
     */
    fun fileOf(entry: VaultEntry): File {
        if (!isPlainStored(entry)) return File(root, entry.storedName)
        val hidden = hiddenRootFor(entry.originalPath)?.let { File(it, entry.storedName) }
        if (hidden?.exists() == true) return hidden
        // 旧版隐藏保存放在应用私有目录：已经在那里的条目必须继续能播放、移出
        val legacy = File(root, entry.storedName)
        return if (legacy.exists() || hidden == null) legacy else hidden
    }

    /**
     * 这个条目能不能直接交给播放器（不需要先落一份明文副本）。
     *
     * 隐藏保存本来就是明文；MV4 密文能边读边解；MV3 整体 CBC 才需要先整体解密。
     * 判断只看文件名后缀和文件头 magic，不做任何解密。
     */
    fun isRandomAccessible(entry: VaultEntry): Boolean =
        isPlainStored(entry) || Crypto.probe(fileOf(entry)) is Crypto.FileFormat.Mv4

    fun totalSize(): Long = _entries.value.sumOf { it.sizeBytes }

    /** 把一批视频加密移入保险箱 */
    suspend fun add(
        items: List<VideoItem>,
        onProgress: (Int, Int, Float) -> Unit = { _, _, _ -> },
    ): Result<Int> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!hasPin) return@withLock Result.failure(IllegalStateException("请先设置保险箱密码"))
            if (!_unlocked.value) {
                return@withLock Result.failure(IllegalStateException("保险箱已锁定，请先解锁后再隐藏"))
            }
            // 冷启动后数据密钥不在内存里（设计如此：必须由 PIN / 指纹解出来）。
            // 之前这里直接往下走，Crypto.encrypt 拿不到 key 抛异常 → 每条都跳过，
            // 最后返回 success(0)，界面显示"已将 0 个视频移入保险箱"。
            // 隐藏保存写的是明文，不需要密钥，但仍要过上面的解锁门禁。
            val hiddenMode = isHiddenMode
            if (!hiddenMode && Crypto.currentKeyOrNull() == null) {
                return@withLock Result.failure(IllegalStateException("保险箱已锁定，请先解锁后再隐藏"))
            }
            if (!hiddenMode) root.mkdirs()
            // 加密要写出一份与明文等大的密文，峰值新增就是这些「明文大小」之和。
            // 不预检的话会加密到一半才失败：已完成的那些已经删了明文、也写了索引，
            // 剩下的留在原地，用户看到的是「隐藏了一部分，还有一部分没动」外加一条空间不足的报错。
            // 隐藏保存走同卷 rename，原地改名不增加占用，不需要预检。
            val need = if (hiddenMode) 0L else items.sumOf { it.sizeBytes }
            if (need > 0L) {
                val free = freeBytes(root)
                if (need > free) {
                    return@withLock Result.failure(
                        IllegalStateException(
                            "存储空间不足：需要 ${readSize(need)}，当前可用 ${readSize(free)}",
                        ),
                    )
                }
            }
            var done = 0
            var lastError: String? = null
            val added = mutableListOf<VaultEntry>()
            // 整目录隐藏时，记下这些视频所在的目录：全部搬完之后如果它们已经空了，
            // 把空目录收掉（只删空目录，不做递归删除，绝不碰里面的非视频文件）。
            val touchedDirs = linkedSetOf<File>()
            // 待扫描的原路径：整批移入结束后一次性交给 MediaScanner。
            // 逐个扫描是「移入多个文件夹时卡住」的主因（见下面循环里的说明）。
            val scannedForVault = mutableListOf<String>()

            items.forEachIndexed { index, item ->
                val path = item.localPath
                if (path == null) {
                    lastError = "这个视频没有真实文件路径"
                    return@forEachIndexed
                }
                val source = File(path)
                if (!source.exists()) {
                    lastError = "文件已不存在：${item.fileName}"
                    return@forEachIndexed
                }

                // 文件名带一段随机串：只用「毫秒 + 批次序号」时，两次添加若落在同一毫秒
                // 就会重名，后写的会覆盖前一个，两条索引指向同一个文件。
                val stamp = System.currentTimeMillis()
                // 隐藏保存放进与源文件同卷的 `.vault`：rename 是元数据操作，几 GB 也瞬间完成。
                // 只有取不到卷信息（不是 /storage 下的普通文件）才退回应用私有目录的复制路径。
                val hiddenRoot = if (hiddenMode) hiddenRootFor(path) else null
                val targetDir = hiddenRoot ?: root
                if (hiddenMode && hiddenRoot == null) targetDir.mkdirs()
                // 隐藏保存照回收站：数据文件名是随机串、后缀 `.vault`，原片名只写进旁边的
                // `.meta`。不再保留原扩展名 —— 后缀本身就是一条内容线索，播放靠内容嗅探。
                val stored = if (hiddenMode) {
                    newHiddenDataFile(targetDir).name
                } else {
                    "v_${stamp}_${index}_${randomHex()}.bin"
                }
                val target = File(targetDir, stored)
                // 缩略图跟着条目一起进保险箱：此刻明文还在，缓存里也多半已经有图。
                // 不做解密抽帧（既慢，也违背「内容只在播放时解密」），也不共用普通
                // 缓存目录（那里的图按 LRU 淘汰，淘汰后密文再也补不回来）。
                //
                // 与加密并行跑：抽帧在系统缩略图缺失时要解码，单文件就是几秒；
                // 串行放在加密之后，用户看到的是进度条停在这一格不动。
                // mtime 必须在删明文**之前**读：加密完成后 source.delete() 一执行，
                // 按原路径就读不到时间了（和回收站那边同一个坑），条目会永远记 0。
                val originalMtime = runCatching { source.lastModified() }.getOrDefault(0L)
                val cover = coverScope.async {
                    runCatching { Thumbnails.carryIntoVault(context, item, stored) }
                }
                val renamed = hiddenRoot != null &&
                    runCatching { source.renameTo(target) }.getOrDefault(false)
                val ok = when {
                    renamed -> {
                        onProgress(index, items.size, 1f)
                        true
                    }
                    hiddenMode -> copyPlain(source, target) { p -> onProgress(index, items.size, p) }
                    else -> Crypto.encrypt(source, target) { p -> onProgress(index, items.size, p) }
                }
                if (!ok) {
                    android.util.Log.e(
                        "VaultRepo",
                        "${if (hiddenMode) "hide" else "encrypt"} failed for ${item.fileName}",
                    )
                    // 解码是阻塞调用，取消拦不住已经在跑的那一次：等它自己收尾再删图，
                    // 否则会留下一张指向已删除密文的孤儿封面
                    cover.invokeOnCompletion {
                        runCatching { Thumbnails.dropVaultThumb(context, stored) }
                    }
                    cover.cancel()
                    runCatching { target.delete() }
                    lastError = if (hiddenMode) "隐藏失败：${item.fileName}（原文件夹不可写或空间不足）"
                    else "加密失败：${item.fileName}（可能空间不足）"
                    return@forEachIndexed
                }
                // 封面必须在删明文之前落盘，这里才汇合
                runCatching { cover.await() }
                // **加密模式的明文处置：先改名、再摘索引、最后删**（2026-12-15 修正）。
                //
                // 用户实测到的问题：
                //  · 加密保存被提示「没有文件所有权」，文件**直接被放进系统相册的回收站**；
                //  · 相册里和本应用回收站里各有一份，恢复时互不影响。
                //
                // 成因是 [FileOps.forgetInMediaStore] 首选按 `content://` 调
                // `ContentResolver.delete()` —— 在小米这类 ROM 上这不是「抹索引」，
                // 而是「标记为已回收 + 文件移进相册回收站」。它对文件没有所有权时
                // 会报「没有文件所有权」，然后照样把条目收进相册回收站。
                //
                // 正确顺序（与隐藏模式的 `renameTo` 殊途同归）：
                //  1. 把明文**改名**成一个媒体库不认的名字（点号开头，不匹配媒体扫描）；
                //  2. 此时原路径上已经没有媒体文件，再摘索引 —— MediaProvider 看不到
                //     「删除一个存在的文件」这个动作，就不会把它收进相册回收站；
                //  3. 最后删掉那个点号临时文件。
                //
                // 隐藏模式本来就 `renameTo` 走了，`renamed == true` 时 1、3 都不需要。
                val pendingDelete: File? = if (renamed) {
                    null
                } else {
                    // `.<原名>.vvaulttmp`：点号开头 + 非媒体后缀，媒体扫描不会认领
                    val staging = File(source.parentFile, ".${source.name}.vvaulttmp")
                    if (runCatching { source.renameTo(staging) }.getOrDefault(false)) {
                        staging
                    } else {
                        // 改名失败（只读挂载等罕见情况）就退回直接删，
                        // 此时即使被相册收进回收站，至少数据没有丢
                        source
                    }
                }
                if (pendingDelete != null) {
                    // 文件此刻已不在 path 上（已被改名），可以安全摘索引
                    FileOps.forgetInMediaStoreQuiet(context, path, item.uri)
                    val deleted = runCatching { pendingDelete.delete() }.getOrDefault(false)
                    if (!deleted) {
                        android.util.Log.e("VaultRepo", "delete plaintext failed: $path")
                        runCatching { target.delete() }
                        cover.invokeOnCompletion {
                            runCatching { Thumbnails.dropVaultThumb(context, stored) }
                        }
                        lastError = "无法删除原文件：${item.fileName}（请检查「所有文件访问权限」）"
                        return@forEachIndexed
                    }
                } else {
                    // 隐藏模式：renameTo 已经把文件移走，只需摘索引
                    FileOps.forgetInMediaStoreQuiet(context, path, item.uri)
                }
                // 媒体库索引已在文件离开原路径之后摘除（见上面的三段式说明）。
                // 不在这里逐个扫描：MediaScanner 每调用一次都要排队进系统媒体库，
                // 一次移入几十个文件就是几十次往返，用户看到的是「移入时卡住不动」。
                // 全部搬完在循环外统一扫一次（见文件末尾的 scannedForVault）。
                scannedForVault += path
                source.parentFile?.let { touchedDirs += it }

                val entry = VaultEntry(
                    id = nextId(),
                    title = item.title,
                    fileName = item.fileName,
                    originalPath = path,
                    // 保险箱一律按视频平铺；只保留原文件夹名供详情查看，
                    // groupKey 留空（旧条目里非空的分组键会被忽略，兼容老数据）。
                    originalFolderName = item.folderName.orEmpty(),
                    groupKey = "",
                    sizeBytes = item.sizeBytes,
                    durationMs = item.durationMs,
                    width = item.width,
                    height = item.height,
                    addedAt = System.currentTimeMillis(),
                    // 加密会写出全新的密文文件，mtime 必然是「现在」；上面已经记下源文件的，
                    // 移出时再写回，保证「加密→还原」不改文件日期。
                    originalModified = originalMtime,
                    // 内容本身的创建时间一起存下来：文件被改名加密后，媒体库已经查不到它，
                    // 不记的话保险箱详情里就永远只剩「加入时间」。
                    originalTaken = item.dateTaken,
                    storedName = stored,
                )
                // 先落 meta 再写索引：索引写失败（写到一半被杀/空间满）时，
                // 下次加载能靠 meta 把原路径、片名、时长原样认领回来，而不是一条占位记录
                if (hiddenMode) writeHiddenMeta(entry, target)
                added += entry
                done++
                // 每加密成功一个就把索引写一次盘。
                //
                // 之前是整批结束才写一次：批量隐藏到一半（手机被杀、空间满、权限异常）
                // 时，已经加密的文件在目录里、索引里却没有它们 —— 界面上既看不到、
                // 也永远解不开，等于"文件丢了"。逐条落盘后，最坏情况也只是少藏几个。
                runCatching { writeEntries(_entries.value + entry) }
                    .onFailure { android.util.Log.e("VaultRepo", "写入保险箱索引失败", it) }
            }
            if (done == 0) {
                Result.failure(IllegalStateException(lastError ?: "没有可移入的视频"))
            } else {
                // 只搬视频、不搬目录：目录里通常还混着字幕、封面等非视频文件，
                // 那些东西必须原地留下。等视频都进保险箱之后，目录若已经空了才收掉。
                touchedDirs.forEach { d ->
                    runCatching {
                        val left = d.listFiles()
                        if (left != null && left.isEmpty()) d.delete()
                    }
                }
                // **不再对已删除的原路径发起 MediaScanner 扫描**（2026-12-15 修正）。
                //
                // 用户报的现象：「软件内删除视频时相册里会消失，但隐藏视频时相册里
                // 仍然看得到、只是打不开」。差别就在这里。
                //
                // 原路径上的文件此刻已经不存在（rename 走了 / 明文删了），而媒体库里
                // 那一行也已经在上面用 forgetInMediaStore 精确删掉。再对一个
                // **既没有文件、也没有索引记录**的路径调 scanFile，部分 ROM 的
                // MediaProvider 会建出一条指向该路径的空记录 —— 相册里因此继续
                // 显示这个视频（封面用历史缩略图），点开因为文件不存在而失败。
                //
                // 需要的只是「让媒体库知道原路径失效」，而这已经由 forgetInMediaStore
                // 完成（它既删了 content:// 那一行，又按 _DATA 兜底删一次）。
                // 真正需要重扫的是**目录本身**（文件数变了），但那个由上面删除空目录
                // 与列表刷新覆盖，不需要扫单个文件路径。
                //
                // `scannedForVault` 因此只剩「记录哪些路径被摘过」的诊断价值，
                // 这里改为 DEBUG 日志，不再触发任何扫描。
                if (scannedForVault.isNotEmpty()) {
                    android.util.Log.d(
                        "VaultRepo",
                        "moved ${scannedForVault.size} files out of media store (no rescan)",
                    )
                }
                Result.success(done)
            }
        }
    }

    /** 移出保险箱：解密回原目录 */
    suspend fun restore(
        entry: VaultEntry,
        onProgress: (Float) -> Unit = {},
        /**
         * 是否推迟媒体库扫描（批量移出时传 true）。
         * 逐条扫会卡：每条一次 MediaScanner IPC，还要和缩略图解码抢 IO；
         * 调用方在循环后统一扫一次即可。
         */
        deferScan: Boolean = false,
    ): Result<String> {
        val restoredOut = mutableListOf<Pair<VaultEntry, String>>()
        // 与回收站同一条原则：对外只返回 Result，不抛异常。
        // 移出是「先解密落盘、再删密文、最后写索引」，前两步成功时文件已经在原处了，
        // 这时把索引写入异常抛给页面协程，用户看到的就是「移出成功但应用闪退」。
        val result = try {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    val path = restoreInternal(entry, restoredOut, onProgress, deferScan = deferScan)
                    if (path != null) Result.success(path)
                    else Result.failure(
                        IllegalStateException("移出失败：${lastRestoreError ?: "请检查存储空间与权限"}"),
                    )
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            android.util.Log.e("VaultRepo", "移出失败：${entry.fileName}", t)
            Result.failure(IllegalStateException(IssueText.reason(t, "移出失败，请重试"), t))
        }
        if (restoredOut.isNotEmpty()) {
            // 文件已还原，历史写失败不该反向报错，更不能让异常逃到页面
            try {
                onRestored(restoredOut)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                android.util.Log.w("VaultRepo", "移出后回写历史失败", t)
            }
        }
        return result
    }

    /** 最近一次移出失败的原因，供界面/关闭保险箱时给出可行动的提示 */
    var lastRestoreError: String? = null
        private set

    private suspend fun restoreInternal(
        entry: VaultEntry,
        restoredOut: MutableList<Pair<VaultEntry, String>>,
        onProgress: (Float) -> Unit = {},
        /**
         * 是否推迟媒体库扫描。批量移出时逐条扫会卡：MediaScanner 每次都要排队一次
         * IPC，几十条就是几十次，中间还会和缩略图解码抢 IO。批量调用方传 true，
         * 循环结束后统一扫一次。
         */
        deferScan: Boolean = false,
    ): String? {
        lastRestoreError = null
        val plain = isPlainStored(entry)
        // 没解锁就没有数据密钥：这时候说"解密失败"会让人以为文件坏了，
        // 实际只要输一次密码。隐藏保存虽然不依赖密钥，同样要过解锁门禁。
        if (!_unlocked.value || (!plain && Crypto.currentKeyOrNull() == null)) {
            lastRestoreError = "保险箱已锁定，请先解锁再移出"
            return null
        }
        val source = fileOf(entry)
        if (!source.exists()) {
            lastRestoreError = "保险箱里的文件已丢失"
            return null
        }

        // 认领回来的孤儿没有原路径（索引丢过、文件名也被随机化）：回落到公共 Movies，
        // 至少把内容放回用户能看见的地方。留空会得到 File("") → parent 为 null →
        // 解密结果落进保险箱自己的目录，等于把明文塞进加密目录，比直接失败更糟。
        val original = if (entry.originalPath.isBlank()) {
            @Suppress("DEPRECATION")
            File(
                android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_MOVIES,
                ),
                entry.fileName.ifBlank { entry.storedName },
            )
        } else {
            File(entry.originalPath)
        }
        val parent = original.parentFile
        val dir = if (parent != null && (parent.exists() || parent.mkdirs())) parent else root
        if (!dir.canWrite()) {
            // 安卓 11 起写其它应用的媒体目录需要「所有文件访问权限」，
            // 没有这个权限时解密会在写入阶段失败 —— 之前只说"移出失败"，用户无从下手
            lastRestoreError = "原文件夹不可写（缺少「所有文件访问权限」）"
            return null
        }
        val target = if (original.exists()) FileOps.uniqueTarget(dir, entry.fileName)
        else File(dir, entry.fileName)

        // 隐藏保存的明文在原路径同卷的 `.vault` 里，移回原目录同样是同卷 rename。
        // 原路径换了卷（换卡 / 历史条目）时 rename 会失败，才退回复制 —— 那种情况本来就跨卷。
        val renamed = plain && runCatching { source.renameTo(target) }.getOrDefault(false)
        val moved = when {
            renamed -> {
                onProgress(1f)
                true
            }
            plain -> copyPlain(source, target, onProgress)
            else -> Crypto.decrypt(source, target, onProgress)
        }
        if (!moved) {
            lastRestoreError = if (plain) "移出失败：写入原文件夹失败，请检查空间与权限"
            else "解密失败：密钥与这个文件不匹配，或文件已损坏"
            runCatching { if (target.length() == 0L) target.delete() }
            return null
        }
        // 密文删不掉（被占用/只读）时改名成 `.del`：条目已经索引里删掉了，
        // 若这个 `.bin` 留在原地，下次加载的 adoptOrphans 会把它当孤儿认领回来，
        // 用户看到的就是「移出的视频又变成一条打不开的占位记录」。`.del` 由加载时清扫。
        if (!renamed && !source.delete()) {
            runCatching { source.renameTo(File(source.parentFile, source.name + ".del")) }
        }
        // 隐藏保存的数据文件已经改名回原目录，旁边的 `.meta` 一并删掉：
        // 留着它下次加载会被当成「数据已丢失的 meta」清掉，这里主动删更干净。
        if (plain) {
            val meta = metaOf(source)
            if (!meta.delete()) {
                runCatching { meta.renameTo(File(meta.parentFile, meta.name + ".del")) }
            }
        }
        // 解密写出的是新文件，mtime 是刚才那一刻；把加密前记录的时间写回去。
        // 必须放在 FileOps.scan 之前：媒体库会按文件 mtime 记 DATE_MODIFIED。
        if (entry.originalModified > 0L) {
            runCatching { target.setLastModified(entry.originalModified) }
        }
        // 图跟着回来：移入时是从本地缓存搬过去的，移出就搬回本地路径的 key，
        // 否则用户刚恢复出来的视频在列表里又是一枚默认图标。
        runCatching { Thumbnails.carryOutOfVault(context, entry.storedName, target.absolutePath) }

        val next = _entries.value.filterNot { it.id == entry.id && it.storedName == entry.storedName }
        writeEntries(next)
        if (!deferScan) FileOps.scan(context, target.absolutePath)
        restoredOut += entry to target.absolutePath
        return target.absolutePath
    }

    /**
     * 保险箱索引落盘 + 更新内存状态；**写失败不抛**。
     *
     * 与回收站同一条理由：移出/删除都是「先动密文文件、后记索引」，走到这里文件已经
     * 处理完了，索引只是一份可重建的缓存。把它写成致命异常，用户看到的就是
     * 「文件移出成功，然后应用闪退」。
     */
    private suspend fun writeEntries(next: List<VaultEntry>) {
        runCatching { entryStore.write(next) }.onFailure {
            android.util.Log.w("VaultRepo", "写入保险箱索引失败", it)
        }
        _entries.value = next
    }

    /**
     * 门禁配置落盘；返回是否写成功，不抛异常。
     *
     * 与索引不同，门禁写失败**必须让用户知道**（密码没存住，下次就解不开保险箱），
     * 但同样不能抛给页面协程 —— 那是闪退。所以统一改成布尔返回值，由调用方决定
     * 是提示「保存失败」还是整体失败。
     */
    private suspend fun writeConfig(next: VaultConfig): Boolean =
        runCatching { configStore.write(next) }.onFailure {
            android.util.Log.e("VaultRepo", "写入保险箱配置失败", it)
        }.isSuccess

    /** 彻底删除（不可恢复） */
    suspend fun deletePermanently(entry: VaultEntry) = deletePermanently(listOf(entry))

    /** 多选彻底删除：同一把锁内完成删除与一次落盘 */
    suspend fun deletePermanently(entries: Collection<VaultEntry>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            // 「id + 密文名」双条件：历史数据里可能有重复 id（1.0.4 及以前按毫秒发号），
            // 只按 id 过滤会把另一条不相干的记录一起从索引里抹掉。
            val keys = entries.mapTo(HashSet()) { it.id to it.storedName }
            entries.forEach {
                val file = fileOf(it)
                runCatching { file.delete() }
                // 隐藏保存的条目连 meta 一起抹掉，否则下次加载会认领出一个空壳
                if (isPlainStored(it)) runCatching { metaOf(file).delete() }
                // 图是明文，条目没了必须一起清；否则「彻底删除」之后本地还留着一张画面
                runCatching { Thumbnails.dropVaultThumb(context, it.storedName) }
            }
            val next = _entries.value.filterNot { (it.id to it.storedName) in keys }
            writeEntries(next)
        }
    }

    /**
     * 解密到缓存目录用于播放，返回可直接交给播放器的本地文件。
     * 失败原因写进 [lastPlaybackError]，界面据此给不同的提示
     * （"文件没了" 和 "密钥不对/文件损坏" 对用户来说是两种完全不同的处境）。
     */
    var lastPlaybackError: String? = null
        private set

    suspend fun preparePlayback(entry: VaultEntry, onProgress: (Float) -> Unit = {}): File? =
        withContext(Dispatchers.IO) {
            lastPlaybackError = null
            val source = fileOf(entry)
            // 隐藏保存存的就是可直接播放的明文，不经过解密与临时副本。
            // 文件名是随机串 + `.vault`：播放器按文件头嗅探容器，不认扩展名；
            // 原片名与真实扩展名只存在旁边的 `.meta` 与索引里。
            if (isPlainStored(entry)) {
                if (!source.exists()) {
                    lastPlaybackError = "保险箱里的文件已丢失（${entry.fileName}）"
                    return@withContext null
                }
                return@withContext source
            }
            if (Crypto.currentKeyOrNull() == null) {
                lastPlaybackError = "保险箱已锁定，请先解锁再播放"
                return@withContext null
            }
            if (!source.exists()) {
                lastPlaybackError = "保险箱里的文件已丢失（${entry.fileName}）"
                return@withContext null
            }
            playCache.mkdirs()
            // 清掉上一次的临时文件，避免缓存无限增长
            runCatching { playCache.listFiles()?.forEach { it.delete() } }
            val free = freeBytes(playCache)
            if (entry.sizeBytes > 0L && entry.sizeBytes > free) {
                lastPlaybackError =
                    "存储空间不足：解密播放需要 ${readSize(entry.sizeBytes)}，可用 ${readSize(free)}"
                return@withContext null
            }
            // 临时文件名不带原片名：这里虽然位于应用私有缓存，但清理工具、adb、
            // 「文件管理」类应用都可能看到，原片名本身就是一条信息。
            // 扩展名保留：部分解码器与字幕匹配仍会参考后缀。
            val ext = entry.fileName.substringAfterLast('.', "")
                .takeIf { it.isNotBlank() && it.length <= 5 && it.all { c -> c.isLetterOrDigit() } }
            val target = File(
                playCache,
                "v_${randomHex()}${randomHex()}" + if (ext != null) ".$ext" else "",
            )
            if (Crypto.decrypt(source, target, onProgress)) {
                target
            } else {
                lastPlaybackError =
                    "解密失败：密钥与这个文件不匹配，或文件已损坏。" +
                        "若它是更早版本加密的，只能彻底删除后重新加入"
                null
            }
        }

    fun clearPlayCache() {
        runCatching { playCache.listFiles()?.forEach { it.delete() } }
    }

    fun entryToVideoItem(entry: VaultEntry, localFile: File): VideoItem = VideoItem(
        id = "vault:${entry.id}",
        title = entry.title,
        fileName = entry.fileName,
        uri = localFile.toURI().toString(),
        source = MediaSource.LOCAL,
        durationMs = entry.durationMs,
        sizeBytes = entry.sizeBytes,
        // 优先用加密前的文件时间；旧条目没有记录时才退回加入保险箱的时间
        dateModified = entry.originalModified.takeIf { it > 0L } ?: entry.addedAt,
        // 内容本身的创建时间。移出后详情页显示的是「创建时间」，缺了这一项就会退回
        // 上面那个 mtime（移出时被重写成原值，看着没问题），但**加入时间**那行会
        // 变成「刚移出的时间」——用户说的「移出保险箱还是显示加入时间」就是这么来的。
        dateTaken = entry.originalTaken.takeIf { it > 0L } ?: 0L,
        folderName = entry.originalFolderName,
        folderKey = "vault",
        width = entry.width,
        height = entry.height,
        localPath = localFile.absolutePath,
        // 隐藏保存是明文，必须按普通文件播；只有加密保存才走 vault:// 解密数据源
        vaultEncrypted = !isPlainStored(entry),
    )
}
