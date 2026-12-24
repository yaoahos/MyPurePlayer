package com.yaoahos.mypureplayer.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Locale

private const val TAG = "Dlna"
private const val CONNECTION_MANAGER_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1"

/** 通过 SSDP 发现的 DLNA/UPnP MediaRenderer */
data class DlnaDevice(
    val name: String,
    val location: String,
    val controlUrl: String,
    val host: String,
    /** 从设备描述读到的真实 AVTransport serviceType，保证 SOAPACTION 与 body 命名空间一致 */
    val serviceType: String = "urn:schemas-upnp-org:service:AVTransport:1",
)

/** 一次轮询得到的接收端状态；位置/时长/传输态都可能为 null（设备未上报） */
data class DlnaStatus(
    val transportState: String?,
    val positionMs: Long?,
    val durationMs: Long?,
)

/**
 * DLNA 投屏控制点：SSDP 发现 MediaRenderer + 标准 UPnP AVTransport 控制。
 *
 * 控制动作集与 UPnPCast / Cling / BubbleUPnP 等主流控制点一致：
 * SetAVTransportURI、Play、Pause、Stop、Seek(ABS_TIME)、GetTransportInfo、GetPositionInfo。
 * 协议状态机依据 ISO/IEC 29341-17-12：SetAVTransportURI 后设备进入 STOPPED，先 Play
 * 进入 PLAYING 再发 Seek，才符合 Seek 的合法状态。
 */
object DlnaRenderer {

    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val ST = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private const val AV_TRANSPORT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"

    @Volatile
    private var appContext: Context? = null

    /** 由 Playback.init 注入，按 Wi-Fi / 以太网传输类型挑物理网卡 */
    fun setContext(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * SSDP 发现：M-SEARCH + NOTIFY ssdp:alive 双通道，多网卡逐个发包。
     *
     * 关键约束：发包与接收**必须用同一个已 joinGroup 的 MulticastSocket**。
     * 曾把发包拆到「未加入组播组的短命 socket」上，HyperOS 上会直接丢包或
     * 发出去却因接收 socket 在另一个接口而收不到应答，表现为「发现不了设备」。
     *
     * 其余改进（对照 LeanCast / UPnPCast）：
     *  · 不再用 `text.contains("MediaRenderer")` 过滤应答 —— 只回 rootdevice 或
     *    AVTransport 服务通知的接收端会被误杀，真正的筛选在 [parseDevice] 的 XML 校验；
     *  · 同时收 NOTIFY ssdp:alive，UDP 丢一个 M-SEARCH 应答还有第二条发现路径；
     *  · 三轮 M-SEARCH 间隔 250ms，并逐个切换局域网网卡发包；
     *  · 拿到 LOCATION 后仍强制私网校验，不跟随 3xx 跳转。
     */
    suspend fun discover(timeoutMs: Int = 8_000): List<DlnaDevice> = withContext(Dispatchers.IO) {
        val group = InetAddress.getByName(SSDP_ADDR)
        val locations = LinkedHashSet<String>()
        val nics = usableInterfaces(appContext)
        val primary = nics.firstOrNull()
        var sent = 0
        var received = 0
        MulticastSocket().use { socket ->
            socket.soTimeout = 500
            // 固定在首选物理网卡入组收包，不在每轮之间反复 leaveGroup/joinGroup 抖动
            if (primary != null) runCatching { socket.networkInterface = primary }
            runCatching { socket.joinGroup(group) }

        val deadline = System.currentTimeMillis() + timeoutMs
        val buffer = ByteArray(8192)
        var round = 0
        var nextSendAt = 0L
        /** 收到第一条 LOCATION 的时刻：用于早收敛，不必每条都等满 8 秒 */
        var firstLocationAt = 0L
            while (System.currentTimeMillis() < deadline) {
                // 协程被取消（离开播放页/关闭投屏面板）时尽快退出：socket.receive 最长
                // 阻塞 500ms，每轮检查一次即可；否则一次发现会空转满 8 秒并不断重发组播，
                // 反复进出播放页还会叠出多条并发发现循环，拖慢界面。
                if (!coroutineContext.isActive) break
                // 贯穿整个窗口周期性补发（Cling / UPnPCast 的通行做法）：
                // UDP 应答丢包或设备刚开机，都能在后续轮次补上。
                val now = System.currentTimeMillis()
                if (now >= nextSendAt) {
                    val st = if (round == 0) ST else "ssdp:all"
                    val request = buildString {
                        append("M-SEARCH * HTTP/1.1\r\n")
                        append("HOST: $SSDP_ADDR:$SSDP_PORT\r\n")
                        append("MAN: \"ssdp:discover\"\r\n")
                        append("MX: 2\r\n")
                        append("ST: $st\r\n")
                        append("CONNECTION: close\r\n\r\n")
                    }
                    val bytes = request.toByteArray(Charsets.US_ASCII)
                    if (nics.isEmpty()) {
                        runCatching {
                            socket.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT))
                            sent++
                        }.onFailure { Log.w(TAG, "SSDP 发包失败", it) }
                    } else {
                        for (ni in nics) {
                            runCatching {
                                if (nics.size > 1 && ni !== primary) {
                                    runCatching { socket.leaveGroup(group) }
                                    socket.networkInterface = ni
                                    runCatching { socket.joinGroup(group) }
                                }
                                socket.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT))
                                sent++
                            }.onFailure { Log.w(TAG, "SSDP 发包失败(${ni.name})", it) }
                        }
                        if (nics.size > 1 && primary != null) {
                            runCatching {
                                socket.leaveGroup(group)
                                socket.networkInterface = primary
                                socket.joinGroup(group)
                            }
                        }
                    }
                    round++
                    // 首轮精确匹配后 250ms 补一发 ssdp:all，之后每 1.5s 再补
                    nextSendAt = System.currentTimeMillis() + if (round == 1) 250L else 1_500L
                }

                val response = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(response)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (t: Throwable) {
                    if (!coroutineContext.isActive) break
                    Log.w(TAG, "SSDP 接收异常", t)
                    break
                }
                if (!coroutineContext.isActive) break
                received++
                val text = String(response.data, 0, response.length, Charsets.ISO_8859_1)
                if (!text.startsWith("HTTP/1.", ignoreCase = true) &&
                    !text.startsWith("NOTIFY", ignoreCase = true)
                ) continue
                Regex("""(?im)^LOCATION:\s*(.+)$""").find(text)
                    ?.groupValues?.get(1)?.trim()?.let { loc ->
                        if (locations.add(loc) && firstLocationAt == 0L) {
                            firstLocationAt = System.currentTimeMillis()
                        }
                        // 找到第一台设备后再留 1.2s 收集其余电视（多接口/慢应答仍来得及），
                        // 然后提前收敛：投屏面板不必等满 8 秒才列出设备。
                        if (System.currentTimeMillis() - firstLocationAt >= 1_200L) {
                            return@use
                        }
                    }
            }
        }
        Log.i(TAG, "SSDP 发现：发包=$sent 应答=$received 描述地址=${locations.size} 网卡=${nics.map { it.name }}")
        // 并发抓取设备描述：串行时 3 台设备最多要等 3×3s=9s
        return@withContext locations.map { loc -> async { parseDevice(loc) } }.awaitAll()
            .filterNotNull().distinctBy { it.controlUrl }
    }

    /**
     * 只选真实的 Wi-Fi / 以太网物理网卡（Cling Android / UPnPCast 的通行做法）。
     *
     * 真机实证：K20 Pro 同时有 `wlan0 (192.168.1.23)` 与 VPN 的
     * `tun0 (172.19.0.1)`，两者在 Java 里都是 isSiteLocalAddress。
     * 若把 tun0 也纳入并最后切到它上面接收组播，电视的 SSDP 应答永远收不到，
     * 表现为「投屏发现不了设备」。这里按 NetworkCapabilities 的 WIFI / ETHERNET
     * 传输类型过滤，并显式排除 tun/ppp/vpn/dummy 虚拟接口。
     */
    private fun usableInterfaces(context: Context?): List<NetworkInterface> {
        val cm = runCatching {
            context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull()
        val transportNames = cm?.let { manager ->
            runCatching {
                manager.allNetworks.mapNotNull { net ->
                    val caps = manager.getNetworkCapabilities(net) ?: return@mapNotNull null
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    ) {
                        manager.getLinkProperties(net)?.interfaceName
                    } else null
                }
            }.getOrDefault(emptyList())
        }.orEmpty()

        val candidates = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { ni ->
                ni.isUp && !ni.isLoopback &&
                    !ni.name.startsWith("tun", ignoreCase = true) &&
                    !ni.name.startsWith("ppp", ignoreCase = true) &&
                    !ni.name.startsWith("vpn", ignoreCase = true) &&
                    !ni.name.startsWith("dummy", ignoreCase = true) &&
                    ni.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
            }
        }.getOrDefault(emptyList())
        val physical = if (transportNames.isNotEmpty()) {
            candidates.filter { it.name in transportNames }
        } else emptyList()
        return physical.ifEmpty { candidates }
    }

    private suspend fun parseDevice(location: String): DlnaDevice? = withContext(Dispatchers.IO) {
        runCatching {
            // 先看目标地址再决定要不要连：SSDP 应答里的 LOCATION 是设备自报的，
            // 一条伪造应答就能把明文请求引到公网。局域网投屏只需要私有网段。
            val uri = URI(location)
            if (!isPrivateHost(uri.host.orEmpty())) {
                Log.w(TAG, "跳过非局域网设备描述：$location")
                return@runCatching null
            }
            val connection = URL(location).openConnection() as HttpURLConnection
            // 不跟随 3xx：LOCATION 已是设备自报地址，自动跳转会绕过上面的局域网校验
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            val xml = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val name = tag(xml, "friendlyName")?.ifBlank { null } ?: "DLNA 设备"
            val service = Regex("""(?is)<service\b[^>]*>(.*?)</service>""").findAll(xml)
                .map { it.groupValues[1] }
                .firstOrNull { it.contains("AVTransport", ignoreCase = true) }
                ?: return@runCatching null
            val serviceType = tag(service, "serviceType")?.takeIf { it.isNotBlank() }
                ?: AV_TRANSPORT_TYPE
            val controlPath = tag(service, "controlURL") ?: return@runCatching null
            val base = "${uri.scheme}://${uri.host}:${if (uri.port > 0) uri.port else 80}"
            DlnaDevice(
                name = name,
                location = location,
                controlUrl = resolveUrl(base, controlPath),
                host = uri.host.orEmpty(),
                serviceType = serviceType,
            ).also { Log.i(TAG, "DLNA 设备: $name -> ${it.controlUrl}") }
        }.onFailure {
            Log.w(TAG, "解析 DLNA 设备描述失败: $location", it)
        }.getOrNull()
    }

    /** 最近一次 SOAP 失败原因，供界面给出可诊断提示（不是调试日志） */
    @Volatile
    var lastError: String? = null
        private set

    /** ConnectionManager 控制地址缓存：每次投屏前不再重复拉设备描述 XML */
    private val cmControlUrls = java.util.concurrent.ConcurrentHashMap<String, String?>()

    /**
     * 参考 BubbleUPnP / Jellyfin DLNA 的能力预检：先查 ConnectionManager.GetProtocolInfo
     * 的 Sink 列表。只有接收端**明确**声明不接受该 MIME 时才提前拒绝，省去 10 秒以上的
     * SetURI/Play 空等；设备不实现、查询失败或声明通配符时一律放行（不能因规范实现不全
     * 而误杀，实测小米电视虽声明支持 MKV 但接收端仍可能播不了，所以这只是快筛而非保证）。
     */
    private suspend fun sinkAllowsMime(device: DlnaDevice, mime: String): Boolean {
        val cmUrl = cmControlUrls.getOrPut(device.location) {
            runCatching {
                val uri = URI(device.location)
                if (!isPrivateHost(uri.host.orEmpty())) return@runCatching null
                val xml = URL(device.location).openConnection().let { conn ->
                    (conn as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 3_000
                        readTimeout = 3_000
                    }.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                }
                val service = Regex("""(?is)<service\b[^>]*>(.*?)</service>""").findAll(xml)
                    .map { it.groupValues[1] }
                    .firstOrNull { it.contains("ConnectionManager", ignoreCase = true) }
                    ?: return@runCatching null
                val path = tag(service, "controlURL") ?: return@runCatching null
                val base = "${uri.scheme}://${uri.host}:${if (uri.port > 0) uri.port else 80}"
                resolveUrl(base, path)
            }.onFailure {
                Log.d(TAG, "ConnectionManager 描述不可用，跳过格式预检：${device.name}")
            }.getOrNull()
        } ?: return true
        val xml = soapCall(
            device.copy(controlUrl = cmUrl), "GetProtocolInfo", "<InstanceID>0</InstanceID>",
            recordError = false, serviceTypeOverride = CONNECTION_MANAGER_TYPE,
        ).getOrNull() ?: return true
        val sink = tag(xml, "Sink")?.trim().orEmpty()
        if (sink.isBlank() || sink.contains("*:*", ignoreCase = true)) return true
        val wanted = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        val ok = sink.split(',').any { entry ->
            val parts = entry.split(':')
            parts.size >= 3 && parts[0].equals("http-get", ignoreCase = true) &&
                parts[2].trim().equals(wanted, ignoreCase = true)
        }
        if (!ok) Log.i(TAG, "格式预检：接收端 Sink 未声明 $wanted，设备=${device.name}")
        return ok
    }

    /**
     * 把视频 URL 推给电视并开始播放；传入 [startPositionMs] 时从当前进度续播。
     *
     * 国产接收端（小柚投屏、部分电视盒子）对 SOAP 细节要求不一，按 Cling / UPnPCast
     * 的兼容口径逐级降级重试：完整 DIDL-Lite → 空元数据 → SOAPACTION 不带引号 →
     * charset 带引号；Play 先带 Speed 再退化到不带 Speed。任一级成功即继续。
     * Play 放在 SetAVTransportURI 后留 250ms 落状态；续播 Seek 放在 Play 之后
     * （UPnP 状态机要求 PLAYING/PAUSED_PLAYBACK 才能 Seek）。
     */
    suspend fun play(
        device: DlnaDevice,
        url: String,
        title: String,
        mime: String = "video/mp4",
        sizeBytes: Long = -1L,
        durationMs: Long = -1L,
        startPositionMs: Long = 0L,
        subtitleUrl: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        lastError = null
        // 同一 token 可能被上一次失败的投屏留下重读风暴标记，新一轮开始前先清掉
        runCatching { LocalStreamServer.resetHeadFlood(url) }
        if (!sinkAllowsMime(device, mime)) {
            lastError = "接收端不支持当前视频"
            Log.w(TAG, "格式预检未通过，中止投屏 设备=${device.name} mime=$mime")
            return@withContext false
        }
        val metadata = buildMetadata(url, title, mime, sizeBytes, durationMs, subtitleUrl)
        val setUriBody = buildString {
            append("<InstanceID>0</InstanceID>")
            append("<CurrentURI>${escape(url)}</CurrentURI>")
            append("<CurrentURIMetaData>${escape(metadata)}</CurrentURIMetaData>")
        }
        val setUriMinimal = buildString {
            append("<InstanceID>0</InstanceID>")
            append("<CurrentURI>${escape(url)}</CurrentURI>")
            append("<CurrentURIMetaData></CurrentURIMetaData>")
        }
        // 国产接收端（小柚投屏、部分电视盒子）对 SOAP 细节要求不一，按 Cling / UPnPCast
        // 的兼容口径逐级降级重试：完整 DIDL → 空元数据 → SOAPACTION 不带引号 →
        // charset 带引号；有些设备在旧媒体仍处 STOPPED/PLAYING 时拒绝 SetAVTransportURI，
        // 先发一次 Stop 再重试即可恢复。
        suspend fun setUri(): Boolean {
            if (soapCall(device, "SetAVTransportURI", setUriBody).isSuccess) {
                Log.i(TAG, "SetAVTransportURI 完整元数据成功 设备=${device.name}")
                return true
            }
            if (soapCall(device, "SetAVTransportURI", setUriMinimal).isSuccess) {
                Log.i(TAG, "SetAVTransportURI 降级空元数据成功 设备=${device.name}")
                return true
            }
            if (soapCall(device, "SetAVTransportURI", setUriMinimal, quotedAction = false).isSuccess) {
                Log.i(TAG, "SetAVTransportURI 降级无引号 SOAPACTION 成功 设备=${device.name}")
                return true
            }
            return soapCall(
                device, "SetAVTransportURI", setUriMinimal,
                quotedAction = false, charsetQuoted = true,
            ).isSuccess
        }

        val playFull = "<InstanceID>0</InstanceID><Speed>1</Speed>"
        val playSimple = "<InstanceID>0</InstanceID>"
        suspend fun sendPlay(): Boolean {
            val ok = soapCall(device, "Play", playFull).isSuccess ||
                soapCall(device, "Play", playSimple).isSuccess ||
                soapCall(device, "Play", playSimple, quotedAction = false).isSuccess
            if (ok) return true
            delay(400)
            return soapCall(device, "Play", playFull).isSuccess
        }

        /**
         * 一次完整「设地址 + 播」。
         *
         * 关键：SOAP 返回 200 只代表接收端收下了指令，不代表它真的开始拉流。
         * 小米电视等接收端在 SetAVTransportURI/Play 都回 200 后仍停在
         * STOPPED / NO_MEDIA_PRESENT，或长时间 TRANSITIONING（界面就是「一直接收中」）。
         * 参考 UPnPCast / BubbleUPnP 与社区实证（SOAP 200 不代表在播，需轮询
         * GetTransportInfo 确认），这里必须等传输态进入 PLAYING 才算成功。
         */
        suspend fun startOnce(): Boolean {
            var setOk = setUri()
            if (!setOk) {
                runCatching { soapCall(device, "Stop", "<InstanceID>0</InstanceID>", recordError = false) }
                delay(250)
                setOk = setUri()
            }
            if (!setOk) return false
            delay(250)
            return sendPlay()
        }

        var started = false
        var lastState: String? = null
        Log.i(
            TAG,
            "投屏起播 设备=${device.name} mime=$mime size=$sizeBytes duration=$durationMs " +
                "startPos=$startPositionMs 地址=${url.substringBefore("/v/")}",
        )
        // 参考 BubbleUPnP / UPnPCast：最多两轮（7s + 5s），失败就如实报错。
        // 过去三轮 17 秒的反复 Stop/SetURI/Play 不仅让用户空等，还会把部分电视的
        // DLNA 引擎打进持续 TRANSITIONING 的卡死态，后续连 MP4 也起不来。
        for (attempt in 0 until 2) {
            if (attempt > 0) {
                // 重推前先 Stop 清掉接收端残留状态，再重新 SetAVTransportURI + Play
                runCatching { soapCall(device, "Stop", "<InstanceID>0</InstanceID>", recordError = false) }
                delay(350)
            }
            if (!startOnce()) continue
            val waitMs = if (attempt == 0) 7_000L else 5_000L
            val waitStart = SystemClock.elapsedRealtime()
            val state = waitForPlaybackStarted(
                device, waitMs,
                abort = { LocalStreamServer.isHeadFlooding(url) },
                // 小柚实测起播约 5 秒才发出第一个 HTTP 请求，门限不能低于 6 秒；
                // 真不拉流的接收端（如空壳 LeanCast）6 秒即可快速失败，不用等满 12 秒
                noStream = {
                    SystemClock.elapsedRealtime() - waitStart >= 6_000L &&
                        !LocalStreamServer.hasLanStreamRequest(url)
                },
            )
            lastState = state
            Log.i(
                TAG,
                "接收端状态=$state 等待=${SystemClock.elapsedRealtime() - waitStart}ms " +
                    "第${attempt + 1}轮 设备=${device.name}",
            )
            if (state == "HEAD_FLOOD") {
                // 接收端在疯狂重读视频开头（实测小米电视遇 MKV 每秒几十次 bytes=0-，传输态永远
                // TRANSITIONING）：能确定它解析不了该封装，快速失败
                lastError = if (mime.contains("matroska", ignoreCase = true) || mime.contains("mkv", ignoreCase = true)) {
                    "接收端不支持 MKV 视频"
                } else {
                    "接收端无法播放当前视频"
                }
                Log.w(TAG, "接收端反复重读视频开头（疑似不支持该封装），中止投屏 设备=${device.name} mime=$mime")
                runCatching { soapCall(device, "Stop", "<InstanceID>0</InstanceID>", recordError = false) }
                break
            }
            if (state == "NO_STREAM") {
                lastError = "接收端未开始播放"
                Log.w(TAG, "接收端未发起 HTTP 拉流，中止投屏 设备=${device.name}")
                runCatching { soapCall(device, "Stop", "<InstanceID>0</InstanceID>", recordError = false) }
                break
            }
            when (state) {
                // 设备不实现 GetTransportInfo（查询一直失败）：不因此判失败
                null -> {
                    started = true
                    break
                }
                "PLAYING", "PAUSED_PLAYBACK" -> {
                    started = true
                    break
                }
                "STOPPED", "NO_MEDIA_PRESENT", "TRANSITIONING" -> {
                    Log.w(TAG, "接收端未进入播放态 state=$state attempt=${attempt + 1} 设备=${device.name}")
                    continue
                }
                else -> {
                    // 其它未识别状态（部分接收端自制状态串）：按已开始处理，后续由健康轮询校正
                    started = true
                    break
                }
            }
        }
        if (!started) {
            if (lastError == null) lastError = "接收端未能开始播放"
            Log.w(TAG, "投屏起播失败：$lastError 设备=${device.name}")
            return@withContext false
        }
        if (startPositionMs > 1_000L) {
            // 关键：不少电视在 Play 返回后仍处 TRANSITIONING / 尚未加载出时长，
            // 此刻立刻 Seek 会被忽略或直接回到 0。先等传输态进入 PLAYING/PAUSED，
            // 再按 ABS → REL → X_DLNA_REL_BYTE 逐级定位并用 GetPositionInfo 回读确认；
            // 回读仍停留在开头就换下一种单位重试（真机实测小柚、小米电视表现不同）。
            waitForPlaybackStarted(device, 5_000L)
            delay(180L)
            val ok = seekWithFallback(
                device, startPositionMs, sizeBytes, durationMs, verify = true,
            )
            if (!ok) {
                Log.w(TAG, "起播续播定位未确认成功，接收端可能从头播放 target=${startPositionMs}ms")
            }
        }
        lastError = null
        true
    }

    /** 等接收端进入可播放/可 Seek 的状态（PLAYING / PAUSED_PLAYBACK）；[abort] 命中返回 HEAD_FLOOD，[noStream] 命中返回 NO_STREAM */
    private suspend fun waitForPlaybackStarted(
        device: DlnaDevice,
        timeoutMs: Long,
        abort: () -> Boolean = { false },
        noStream: () -> Boolean = { false },
    ): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastKnown: String? = null
        var queried = false
        while (System.currentTimeMillis() < deadline) {
            val state = transportState(device)
            if (state != null) {
                queried = true
                lastKnown = state
                if (state == "PLAYING" || state == "PAUSED_PLAYBACK") return state
                if (state == "TRANSITIONING" && noStream()) return "NO_STREAM"
            }
            if (abort()) return "HEAD_FLOOD"
            delay(220L)
        }
        return if (queried) (lastKnown ?: "TIMEOUT") else null
    }

    /**
     * 续播定位：按 UPnP 规范逐级降级 ABS_TIME → REL_TIME → X_DLNA_REL_BYTE。
     *
     * 真机实证：小柚投屏对 ABS_TIME 返回 500 / 402 Invalid Args，改 REL_TIME 即可续播；
     * 部分只支持 DLNA 字节定位的盒子则需要 X_DLNA_REL_BYTE。
     *
     * 防「来回跳」：只有当 SOAP 直接失败、或回读位置证明接收端根本没动（仍停在
     * Seek 前的旧位置）时才换下一种单位。若 SOAP 成功且接收端位置已经离开旧位置
     * （正在缓冲/定位中），不再补发第二条 Seek —— 补发会让电视真正跳两次。
     */
    internal suspend fun seekWithFallback(
        device: DlnaDevice,
        positionMs: Long,
        sizeBytes: Long,
        durationMs: Long,
        verify: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        val targetMs = positionMs.coerceAtLeast(0L)
        val target = formatTime(targetMs)
        val tolerance = seekToleranceMs(targetMs, durationMs)

        val cacheKey = device.controlUrl
        val preferred = seekModes[cacheKey] ?: MODE_ABS
        val order = when (preferred) {
            MODE_REL -> intArrayOf(MODE_REL, MODE_ABS, MODE_BYTE)
            MODE_BYTE -> intArrayOf(MODE_BYTE, MODE_ABS, MODE_REL)
            else -> intArrayOf(MODE_ABS, MODE_REL, MODE_BYTE)
        }
        for (mode in order) {
            // 只支持 DLNA 字节定位的盒子需要 X_DLNA_REL_BYTE，换算不出字节则跳过
            if (mode == MODE_BYTE && (sizeBytes <= 0L || durationMs <= 0L)) continue
            val body = when (mode) {
                MODE_ABS -> "<InstanceID>0</InstanceID><Unit>ABS_TIME</Unit><Target>$target</Target>"
                MODE_REL -> "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$target</Target>"
                else -> {
                    val byteOffset =
                        (sizeBytes.toDouble() * (targetMs.toDouble() / durationMs.toDouble()))
                            .toLong().coerceIn(0L, sizeBytes - 1L)
                    "<InstanceID>0</InstanceID><Unit>X_DLNA_REL_BYTE</Unit><Target>$byteOffset</Target>"
                }
            }
            when (mode) {
                MODE_ABS -> "ABS_TIME"
                MODE_REL -> "REL_TIME"
                else -> "X_DLNA_REL_BYTE"
            }.let { Log.i(TAG, "投屏定位尝试 mode=$it target=${targetMs}ms 设备=${device.name}") }
            val beforePos = if (verify) positionMs(device) else null
            if (!soapCall(device, "Seek", body).isSuccess) continue
            if (!verify) {
                seekModes[cacheKey] = mode
                return@withContext true
            }
            when (verifySeekResult(device, targetMs, tolerance, beforePos)) {
                SEEK_CONFIRMED -> {
                    // 记住该设备实际生效的定位单位：遥控器连按快进/快退时不再每次都先
                    // 试一条无效的 ABS_TIME 再等 2.6s 回读超时（那正是遥控定位卡顿的来源）
                    seekModes[cacheKey] = mode
                    return@withContext true
                }
                SEEK_IGNORED -> continue
                SEEK_IN_PROGRESS -> {
                    // 位置已离开旧值但尚未到目标：给接收端更多时间缓冲，不补发第二条 Seek
                    if (waitSeekSettled(device, targetMs, tolerance, 2_000L)) {
                        seekModes[cacheKey] = mode
                        return@withContext true
                    }
                    seekModes[cacheKey] = mode
                    return@withContext true
                }
            }
        }
        Log.w(TAG, "投屏定位未确认成功 target=${targetMs}ms 容差=${tolerance}ms")
        false
    }

    private const val SEEK_CONFIRMED = 0
    private const val SEEK_IGNORED = 1
    private const val SEEK_IN_PROGRESS = 2

    /**
     * 回读判定一次 Seek 的结果：
     *  · 靠近目标 → 成功；
     *  · 没被接收 → 仍停在 Seek 前位置，或按原速从旧位置继续播（真机实测：部分电视对
     *    不支持的定位单位回 200 但直接忽略，播放中位置读数一路 +1s/s，旧实现把它当成
     *    「正在定位」，于是永不降级、续播永远从头开始）；
     *  · 已离开旧位置/旧播放线 → 正在缓冲/定位中，不能补发 Seek。
     */
    private suspend fun verifySeekResult(
        device: DlnaDevice,
        targetMs: Long,
        toleranceMs: Long,
        beforePos: Long?,
        timeoutMs: Long = 3_200L,
    ): Int {
        val startElapsed = SystemClock.elapsedRealtime()
        val deadline = startElapsed + timeoutMs
        var lastPos: Long? = null
        var stayedOnPlayLine = beforePos != null
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(300L)
            val pos = positionMs(device) ?: continue
            lastPos = pos
            if (kotlin.math.abs(pos - targetMs) <= toleranceMs) return SEEK_CONFIRMED
            if (beforePos != null) {
                // 若 Seek 被忽略，位置会从旧值按正常速度继续走：expected 就是这条线
                val elapsed = SystemClock.elapsedRealtime() - startElapsed
                val expected = beforePos + elapsed
                if (kotlin.math.abs(pos - expected) > 2_000L) stayedOnPlayLine = false
            }
        }
        val observed = lastPos
        if (beforePos == null || observed == null) return SEEK_CONFIRMED
        val elapsed = SystemClock.elapsedRealtime() - startElapsed
        // 一直沿着旧位置的正常播放线前进 → 接收端根本没执行这次 Seek
        if (stayedOnPlayLine &&
            kotlin.math.abs(targetMs - (beforePos + elapsed)) > toleranceMs
        ) {
            return SEEK_IGNORED
        }
        // 读数完全没动：可能是定位被忽略，也可能是接收端在切换/缓冲
        if (kotlin.math.abs(observed - beforePos) <= 2_000L) {
            val st = transportState(device)
            return if (st == "TRANSITIONING") SEEK_IN_PROGRESS else SEEK_IGNORED
        }
        return SEEK_IN_PROGRESS
    }

    private const val MODE_ABS = 0
    private const val MODE_REL = 1
    private const val MODE_BYTE = 2

    /** 每台接收端已验证可用的 Seek 单位，按 controlUrl 缓存 */
    private val seekModes = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun seekToleranceMs(targetMs: Long, durationMs: Long): Long {
        val fromDuration = if (durationMs > 0L) (durationMs * 0.0015).toLong() else 0L
        return maxOf(2_500L, minOf(6_000L, fromDuration))
    }

    /**
     * 回读确认 Seek 是否真的生效：有些电视对 ABS_TIME 回 200 却忽略定位，
     * 只回读一次不够，它在缓冲/跳转期间会短暂报旧位置。
     */
    private suspend fun waitSeekSettled(
        device: DlnaDevice,
        targetMs: Long,
        toleranceMs: Long,
        timeoutMs: Long = 2_600L,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(320L)
            val pos = positionMs(device) ?: continue
            if (kotlin.math.abs(pos - targetMs) <= toleranceMs) return true
        }
        return false
    }

    suspend fun pause(device: DlnaDevice): Boolean = withContext(Dispatchers.IO) {
        soapCall(device, "Pause", "<InstanceID>0</InstanceID>").isSuccess
    }

    suspend fun resume(device: DlnaDevice): Boolean = withContext(Dispatchers.IO) {
        soapCall(device, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>").isSuccess
    }

    suspend fun stop(device: DlnaDevice): Boolean = withContext(Dispatchers.IO) {
        soapCall(device, "Stop", "<InstanceID>0</InstanceID>").isSuccess
    }

    /** 绝对时间定位（UPnP ABS_TIME 格式为 HH:MM:SS） */
    suspend fun seek(device: DlnaDevice, positionMs: Long): Boolean = withContext(Dispatchers.IO) {
        val target = formatTime(positionMs.coerceAtLeast(0L))
        soapCall(
            device, "Seek",
            "<InstanceID>0</InstanceID><Unit>ABS_TIME</Unit><Target>$target</Target>",
        ).isSuccess
    }

    /** 读取接收端传输状态：PLAYING / PAUSED_PLAYBACK / STOPPED / NO_MEDIA_PRESENT */
    suspend fun transportState(device: DlnaDevice): String? = withContext(Dispatchers.IO) {
        soapCall(device, "GetTransportInfo", "<InstanceID>0</InstanceID>", recordError = false)
            .getOrNull()?.let { tag(it, "CurrentTransportState")?.trim()?.uppercase(Locale.ROOT) }
    }

    /** 读取接收端播放位置（毫秒），用于同步本机进度条与断开后的续播位置 */
    suspend fun positionMs(device: DlnaDevice): Long? = withContext(Dispatchers.IO) {
        soapCall(device, "GetPositionInfo", "<InstanceID>0</InstanceID>", recordError = false)
            .getOrNull()?.let { parseTime(tag(it, "RelTime")) }
    }

    /** 位置 + 时长一次读回（GetPositionInfo 同时带 RelTime / TrackDuration） */
    suspend fun positionAndDuration(device: DlnaDevice): Pair<Long, Long>? =
        withContext(Dispatchers.IO) {
            val xml = soapCall(device, "GetPositionInfo", "<InstanceID>0</InstanceID>", recordError = false)
                .getOrNull() ?: return@withContext null
            val pos = parseTime(tag(xml, "RelTime"))
            val dur = parseTime(tag(xml, "TrackDuration"))?.takeIf { it > 0L }
            if (pos == null && dur == null) null else (pos ?: -1L) to (dur ?: -1L)
        }

    /**
     * 并行读取传输态与位置/时长：投屏进度同步每 ~1 秒跑一次，
     * 串行两次 SOAP 会让手机端反映电视遥控器操作更迟钝。
     */
    suspend fun status(device: DlnaDevice): DlnaStatus = coroutineScope {
        val transport = async { transportState(device) }
        val posDur = async { positionAndDuration(device) }
        val pd = posDur.await()
        DlnaStatus(
            transportState = transport.await(),
            positionMs = pd?.first?.takeIf { it >= 0L },
            durationMs = pd?.second?.takeIf { it > 0L },
        )
    }

    private fun soapCall(
        device: DlnaDevice,
        action: String,
        body: String,
        quotedAction: Boolean = true,
        charsetQuoted: Boolean = false,
        /** 状态轮询/清理类调用失败时不要覆盖 [lastError]，否则界面提示会被后台探测结果顶掉 */
        recordError: Boolean = true,
        /** ConnectionManager 探测等跨服务调用需要指定自己的 serviceType */
        serviceTypeOverride: String? = null,
    ): Result<String> = runCatching {
        val target = URI(device.controlUrl).host.orEmpty()
        if (!isPrivateHost(target)) {
            error("拒绝向非局域网地址发送控制指令：${device.controlUrl}")
        }
        val serviceType = serviceTypeOverride ?: device.serviceType.ifBlank { AV_TRANSPORT_TYPE }
        val envelope = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:$action xmlns:u="$serviceType">
                  $body
                </u:$action>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        val connection = URL(device.controlUrl).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 3_000
        connection.readTimeout = 3_000
        connection.setRequestProperty(
            "Content-Type",
            if (charsetQuoted) "text/xml; charset=\"utf-8\"" else "text/xml; charset=utf-8",
        )
        val soapActionValue = "$serviceType#$action"
        connection.setRequestProperty(
            "SOAPACTION",
            if (quotedAction) "\"$soapActionValue\"" else soapActionValue,
        )
        connection.doOutput = true
        connection.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val responseXml = runCatching {
            (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull().orEmpty()
        if (code !in 200..299) {
            val errorCode = tag(responseXml, "errorCode")?.trim()
            val errorDesc = tag(responseXml, "errorDescription")?.trim().orEmpty()
            throw SoapHttpError(action, code, errorCode?.toIntOrNull(), errorDesc, responseXml)
        }
        responseXml
    }.onFailure {
        val technical = "${action}: ${it.message ?: it.javaClass.simpleName}"
        // 原始错误（含 HTTP 状态、UPnP 错误码、errorDescription、响应 XML）只进日志；
        // 界面要的是一句书面提示，不能把 SOAP/XML 直接甩给用户。
        if (recordError) lastError = DlnaErrors.userMessage(action, it)
        Log.w(TAG, "SOAP $action 失败: ${device.controlUrl} $technical", it)
    }

    /**
     * 明文 HTTP 只对局域网开口。
     *
     * `network_security_config` 里全局开了 `cleartextTrafficPermitted`——DLNA 的
     * 设备描述与 AVTransport SOAP 只能走明文，且电视的 IP 要到运行时才知道，
     * 没法用 `domain-config` 枚举。这条判断把「明文只对局域网」从注释变成代码约束：
     * 只允许回环、链路本地与 RFC1918 / IPv6 ULA 这些私有地址，任何公网目标都拒绝。
     */
    private fun isPrivateHost(host: String): Boolean {
        if (host.isBlank()) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isAnyLocalAddress
        ) {
            return true
        }
        // Java 的 isSiteLocalAddress 对 IPv6 只覆盖 fec0::/10，唯一本地地址 fc00::/7 要单独判断
        val bytes = address.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
    }

    private fun tag(xml: String, name: String): String? =
        Regex("""(?is)<$name\b[^>]*>(.*?)</$name>""").find(xml)?.groupValues?.get(1)?.trim()

    private fun resolveUrl(base: String, path: String): String = when {
        path.startsWith("http://", ignoreCase = true) || path.startsWith("https://", ignoreCase = true) -> path
        path.startsWith("/") -> "$base$path"
        else -> {
            val slash = base.lastIndexOf('/')
            if (slash >= 0) base.substring(0, slash + 1) + path else "$base/$path"
        }
    }

    private fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    /** UPnP 时间格式为 HH:MM:SS（可带小数秒） */
    internal fun formatTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0L)
        return String.format(
            Locale.ROOT, "%02d:%02d:%02d",
            total / 3600, (total % 3600) / 60, total % 60,
        )
    }

    internal fun parseTime(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        val parts = text.trim().split(':')
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val s = parts[2].toDoubleOrNull() ?: return null
        return ((h * 3600 + m * 60 + s) * 1000).toLong()
    }

    private fun buildMetadata(
        url: String,
        title: String,
        mime: String,
        sizeBytes: Long,
        durationMs: Long,
        subtitleUrl: String? = null,
    ): String {
        val attrs = buildString {
            if (sizeBytes > 0) append(" size=\"$sizeBytes\"")
            if (durationMs > 0) append(" duration=\"${formatTime(durationMs)}\"")
        }
        // 外挂字幕：标准 DLNA 没有字幕轨切换动作，这里补三星 CaptionInfoEx 扩展
        // （MediaTomb / Serviio / miniDLNA 的通行做法），同时兼容旧标签 CaptionInfo。
        // sec:type 不能省：部分接收端（三星系）缺少 type 属性就不加载字幕。
        val captionType = subtitleUrl
            ?.substringBefore('?')
            ?.substringAfterLast('.', "")
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it in setOf("srt", "smi", "sami", "txt", "vtt", "ass", "ssa") }
            ?: "srt"
        val caption = if (subtitleUrl.isNullOrBlank()) "" else
            """
            <sec:CaptionInfoEx sec:type="$captionType">${escape(subtitleUrl)}</sec:CaptionInfoEx>
            <sec:CaptionInfo sec:type="$captionType">${escape(subtitleUrl)}</sec:CaptionInfo>
            """.trimIndent()
        // DLNA.ORG_OP=01 声明支持字节 Range、CI=0 不转码、FLAGS 为 Streaming 传输；
        // 与 miniDLNA / Jellyfin 的直连流一致，小米等接收端会据此判断能否按流播放。
        return """
        <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:sec="http://www.sec.co.kr/">
          <item id="0" parentID="-1" restricted="false">
            <dc:title>${escape(title)}</dc:title>
            <upnp:class>object.item.videoItem</upnp:class>
            <res protocolInfo="http-get:*:$mime:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"$attrs>${escape(url)}</res>
            $caption
          </item>
        </DIDL-Lite>
    """.trimIndent()
    }
}
