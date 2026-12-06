package com.yaoahos.mypureplayer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.net.Inet4Address

/**
 * 局域网是否真的接上了（Wi-Fi / 以太网 / VPN 承载都算）。
 *
 * 为什么需要这个判断：SMB 走的都是局域网地址（192.168.x.x 之类），一旦 Wi-Fi 关掉，
 * 移动数据也给不出一条通往这个地址的路由，所有请求只能等 SYN 超时。
 * 用户看到的是「转圈几十秒，然后报连接超时」，而真正的原因在点击那一刻就已经确定了。
 *
 * 更重要的是**缓存**：进过的共享会对目录列表留 5 分钟缓存，断网后缓存照样命中，
 * 于是"能进去、点什么都打不开"——比直接说没网更让人困惑。
 *
 * 判定口径：只看有没有 Wi-Fi / 以太网 / VPN 承载。**不看 INTERNET 能力** ——
 * 很多家庭 NAS 所在网络本身没有外网出口（或只是没做连通性验证），要求 INTERNET
 * 会把正常可用的局域网判成不可用。
 */
object NetworkState {

    @Volatile
    private var app: Context? = null

    /**
     * 网络代次：Wi-Fi 切换、断网重连、VPN 上下线都会 +1。
     *
     * 为什么需要它：切 Wi-Fi 之后，旧 TCP 在本机仍是 `ESTABLISHED`（对端已经换了网段，
     * 但 socket 不知道自己死了），`SmbConnection.isAlive` 读的就是这个字段，于是照样
     * 返回 true。连接池把这条死连接交给调用方，一次读写要等满 60 秒读写超时 ——
     * 用户看到的是「切了 Wi-Fi 之后 SMB 进不去，也没有任何提示」。
     *
     * 有了代次，连接池只要发现「当前代次 ≠ 建连时的代次」就直接丢掉重建，
     * 不必等任何超时。判定是纯内存比较，可以放在每次取连接的开头。
     */
    @Volatile
    var generation: Int = 0
        private set

    fun init(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        val cm = runCatching {
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return
        // registerDefaultNetworkCallback（API 24+，与 minSdk 一致）：默认网络的任何变化
        // 都会回调。这里不关心新网络是什么，只要求「承载没变就不作废连接」。
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    generation++
                }

                override fun onLost(network: android.net.Network) {
                    generation++
                }

                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    capabilities: NetworkCapabilities,
                ) {
                    // 这个回调很密（带宽估计每几秒就变一次）。只在**承载类型**变化时才换代，
                    // 否则连着看片时每几秒就把 SMB 连接池清一次，播放直接断流。
                    val transport = listOf(
                        NetworkCapabilities.TRANSPORT_WIFI,
                        NetworkCapabilities.TRANSPORT_ETHERNET,
                        NetworkCapabilities.TRANSPORT_VPN,
                        NetworkCapabilities.TRANSPORT_CELLULAR,
                    ).filter { capabilities.hasTransport(it) }.toSet()
                    if (transport != lastTransport) {
                        lastTransport = transport
                        generation++
                    }
                }
            })
        }
    }

    @Volatile
    private var lastTransport: Set<Int>? = null

    /**
     * 有没有**能到达局域网**的承载（Wi-Fi / 以太网）。
     *
     * **VPN 不算**。这是上一版留下的坑：判断「有没有局域网」时把 `TRANSPORT_VPN` 也算进
     * 去了，理由是「VPN 可以把任意私有网段路由过来」。听起来成立，实际后果是：
     * 手机常开 Clash / 代理类 VPN（这类 VPN 只接管外网流量、完全不管局域网）时，
     * 切到移动数据后 `activeNetwork` 是 tun 接口，这一句照样返回 true，
     * 于是「断网」这一关形同不存在 —— 用户切了数据网络还能点进网络位置，
     * 一路到点开文件夹才报错。
     *
     * 现在的口径是「本机有没有一条物理的局域网链路」：Wi-Fi 或以太网。
     * 装了 VPN 也同时连着 Wi-Fi 时，allNetworks 里那条 Wi-Fi 仍然会被算进来，
     * 所以「家里开着代理照样能看 NAS」不受影响。
     *
     * 只有 VPN、没有 Wi-Fi/以太网的情况交给 [lanMismatch] 判断 —— 它会检查 VPN
     * 路由表里是否真的有到目标网段的路由，那才是「能不能过去」的真实依据。
     */
    fun hasLan(): Boolean {
        val ctx = app ?: return true
        val cm = runCatching {
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return true
        // 遍历所有网络：开着 VPN 时 activeNetwork 是 tun，物理链路在 allNetworks 里。
        return cm.allNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
    }

    /**
     * 当前有没有一条「能到这台服务器」的路。
     *
     * 这是给界面用的合并结论：先看有没有物理局域网链路，再看目标网段是否可达。
     * 两者都不成立时返回具体原因，让调用方直接给出提示，而不是等一次注定失败的连接。
     */
    fun unreachableReason(serverName: CharSequence?, host: String): String? {
        if (!hasLan()) return IssueText.noLan(serverName)
        if (lanMismatch(host)) return IssueText.notInLan(serverName ?: "")
        return null
    }

    /**
     * 服务器地址是私有 IPv4，而当前网络的网段里根本不含它 —— 这条连接不可能成功。
     *
     * 典型场景：人在外面（移动数据，或连了公司 / 酒店 Wi-Fi），从历史或播放列表里
     * 点开家里 NAS 上的一集。请求发出去只能等 SYN 超时再报「连接超时」，
     * 而结论在发出去之前就已经确定了。判定只读本机的 [LinkAddress]，不解析域名、
     * 不发包，耗时可忽略，所以可以放在点击的同一帧里。
     *
     * 以下情况一律放行（宁可让真实连接去试，也不能误杀）：
     *  - 地址不是 IPv4 字面量（主机名、DDNS 域名）—— 要解析才知道它指向哪里；
     *  - 地址不是私有网段（公网 SMB、端口映射到公网）；
     *  - 当前承载是 VPN —— VPN 可以把任意私有网段路由过来，本机地址看不出这层；
     *  - 取不到本机地址（极早期、权限异常）。
     */
    fun lanMismatch(host: String): Boolean {
        // host 可能带端口（192.168.3.6:1000）；这里只处理 IPv4 字面量，IPv6 放行
        val target = ipv4ToInt(host.trim().substringBefore(':')) ?: return false
        if (!isPrivateV4(target)) return false
        val ctx = app ?: return false
        val cm = runCatching {
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return false

        // 必须遍历**所有**网络，而不是只看 activeNetwork：
        // 开着 VPN 时 activeNetwork 是 tun 接口，真正承载 Wi-Fi 的那条在 allNetworks 里；
        // 只看 tun 的 172.19.0.1/30，会把「在家连着 NAS」也判成不可达。
        //
        // 可达的两种证据，任一成立即放行：
        //  1. 某条网络的接口地址与目标同子网（真正的直连）；
        //  2. 某条具体路由覆盖目标（VPN 把 10.0.0.0/8 路由过来，或路由器下挂网段）。
        var reachable = false
        cm.allNetworks.forEach { network ->
            val props = cm.getLinkProperties(network) ?: return@forEach
            val isVpn = cm.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            if (props.linkAddresses.any { it.address is Inet4Address && sameSubnet(it, target) }) {
                reachable = true
            }
            // VPN 的默认路由**不算证据**。
            //
            // 上一版把「VPN 路由表里有 0.0.0.0/0」当成「可能能到任何地址」而一律放行，
            // 结果是：常开代理类 VPN（只接管外网流量）的设备，在外面用移动数据时
            // 每一次 SMB 请求都能通过这层判定，然后等 SYN 超时 —— 用户看到的就是
            // 「断网了还能点进网络位置，点开文件夹才报错」。
            //
            // 代理类 VPN 不会为 192.168.x.x 配路由（它只管默认路由那一段），
            // 所以「VPN 上有没有到目标网段的具体路由」才是真证据：
            // 公司 VPN 把 10.0.0.0/8 路由过来时，这里能命中；
            // Clash 那种只抢默认路由的，这里不会命中，就不会误放行。
            if (props.routes.any { routeCovers(it, target) }) reachable = true
        }
        return !reachable
    }

    /** "192.168.1.10" → 32 位整数；不是合法 IPv4 字面量返回 null（不做 DNS 解析）。 */
    internal fun ipv4ToInt(value: String): Int? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        var out = 0
        parts.forEach { part ->
            val n = part.toIntOrNull() ?: return null
            if (n < 0 || n > 255) return null
            out = (out shl 8) or n
        }
        return out
    }

    /** 私有网段 + 链路本地（169.254/16：连不上 DHCP 时 Android 会给这种地址）。 */
    internal fun isPrivateV4(ip: Int): Boolean {
        val a = (ip ushr 24) and 0xFF
        val b = (ip ushr 16) and 0xFF
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
    }

    /**
     * 同网段判断的纯整数版本：给 JVM 单测直接覆盖用，Android 入口 [sameSubnet] 委托到这里。
     * 逻辑与原先完全一致（prefix=0 视为与任何地址同网段）。
     */
    internal fun sameSubnet(local: Int, prefixLength: Int, target: Int): Boolean {
        val prefix = prefixLength.coerceIn(0, 32)
        if (prefix == 0) return true
        val mask = -1 shl (32 - prefix)
        return (local and mask) == (target and mask)
    }

    private fun sameSubnet(link: LinkAddress, target: Int): Boolean {
        val local = ipv4ToInt(link.address.hostAddress.orEmpty()) ?: return false
        return sameSubnet(local, link.prefixLength, target)
    }

    private fun isIpv4DefaultRoute(route: RouteInfo): Boolean {
        val prefix = route.destination as? IpPrefix ?: return false
        return prefix.address is Inet4Address && prefix.prefixLength == 0
    }

    /**
     * 这条路由能否把包送到目标网段。
     *
     * **默认路由不算证据**：移动数据的 `0.0.0.0/0` 会"覆盖"任何地址，但把包交给
     * 运营商并不等于家里的 NAS 可达 —— 那正是外网连内网时白等 3 秒的原因。
     * 只认具体的前缀（/8 及更细），它们才代表"本机知道这个网段在哪条链路上"。
     *
     * 这里是纯整数版本（给 JVM 单测直接覆盖用）；Android 入口 [routeCovers] 委托到这里，
     * prefixLength <= 0（默认路由）一律不算证据，保持原语义。
     */
    internal fun routeCovers(base: Int, prefixLength: Int, target: Int): Boolean {
        if (prefixLength <= 0) return false
        val mask = -1 shl (32 - prefixLength)
        return (base and mask) == (target and mask)
    }

    private fun routeCovers(route: RouteInfo, target: Int): Boolean {
        val prefix = route.destination as? IpPrefix ?: return false
        val addr = prefix.address
        if (addr !is Inet4Address) return false
        val length = prefix.prefixLength
        if (length <= 0) return false
        val base = ipv4ToInt(addr.hostAddress.orEmpty()) ?: return false
        return routeCovers(base, length, target)
    }
}

/** 断网时抛这个：调用方据此给出「没有连 Wi-Fi」而不是「对方没响应」 */
class NoLanException : java.io.IOException("没有可用的局域网连接")

/**
 * 服务器不在当前网络的网段里时抛这个。
 *
 * 与 [NoLanException] 分开，是因为对用户是两件事：
 *  - 没连 Wi-Fi → 去连 Wi-Fi；
 *  - 连了 Wi-Fi 但不在那个网段 → 连错了网络（出门时连的是酒店 Wi-Fi）。
 * 两句提示给的动作完全不同，合并成一句「网络不可用」等于什么都没说。
 */
class LanMismatchException(val serverName: String) :
    java.io.IOException("当前网络不在「$serverName」所在的局域网")
