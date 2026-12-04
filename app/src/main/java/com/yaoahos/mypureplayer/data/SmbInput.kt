package com.yaoahos.mypureplayer.data

/**
 * 把用户填进「服务器地址」的各种写法统一成传输层能直接用的 host + share。
 *
 * 常见的粘贴形式：
 *   192.168.1.5
 *   192.168.1.5:445
 *   smb://192.168.1.5/media/
 *   \\192.168.1.5\media
 *   smb://user:pass@192.168.1.5/share/子目录
 *
 * 传输层只认 `host` 与 `共享名` 两段，多一个冒号或反斜杠都会解析失败，
 * 所以在落库前就拆干净，避免「明明地址能 ping 通，却报路径不存在」。
 */
object SmbInput {

    const val DEFAULT_PORT = 445

    /** [port] 未填写时是 SMB 默认的 445；填了 `host:1000` 就用 1000。 */
    data class Parsed(val host: String, val share: String, val port: Int = DEFAULT_PORT)

    fun parse(raw: String): Parsed {
        var s = raw.trim().replace('\u3000', ' ').trim().trim('"', '\'').trim()
        if (s.isEmpty()) return Parsed("", "", DEFAULT_PORT)

        // 协议前缀（大小写都认）
        val lower = s.lowercase()
        s = when {
            lower.startsWith("smb://") -> s.substring(6)
            lower.startsWith("cifs://") -> s.substring(7)
            lower.startsWith("smb:") -> s.substring(4)
            else -> s
        }

        // Windows UNC：\\host\share
        if (s.startsWith("\\\\")) s = s.substring(2)
        else if (s.startsWith("//")) s = s.substring(2)

        // 反斜杠统一成斜杠
        s = s.replace('\\', '/')

        // 内嵌凭据 user:pass@host —— 只可能出现在 authority 段（host 之前）。
        //
        // 不能在整串里找 '@'：路径里的 '@' 属于文件名（发布组标记很常见，
        // 如 `...DV-DIY@HDSWEB.mkv`、`[7³ACG@OurBits]`）。整串切会把 host 与共享名
        // 一起丢掉，解析结果变成 host="HDSWEB.mkv"、共享名为空，于是这条视频被
        // 判成「网络位置已移除」—— 同一个目录里只有带 '@' 的那几集播不了。
        val slash = s.indexOf('/')
        val authority = if (slash >= 0) s.substring(0, slash) else s
        val rest = if (slash >= 0) s.substring(slash) else ""
        val at = authority.lastIndexOf('@')
        if (at >= 0) s = authority.substring(at + 1) + rest

        s = s.trim('/')
        if (s.isEmpty()) return Parsed("", "", DEFAULT_PORT)

        val parts = s.split('/').filter { it.isNotBlank() }
        // authority 段可能带端口：host:1000 / [fe80::1]:1000。
        // 不填端口就按 445，填了就按填的走 —— 不能像以前那样直接切掉。
        // IPv6 裸地址本身含冒号（fe80::1），只有两段以上才当 host:port 拆。
        val hostPart = parts.firstOrNull().orEmpty().trim()
        var host = hostPart
        var port = DEFAULT_PORT
        if (hostPart.startsWith("[")) {
            // [fe80::1]:1000 或 [fe80::1]
            host = hostPart.substringAfter('[').substringBefore(']')
            val after = hostPart.substringAfter(']', "")
            if (after.startsWith(":")) {
                port = after.drop(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_PORT
            }
        } else if (hostPart.count { it == ':' } == 1) {
            val h = hostPart.substringBefore(':')
            val p = hostPart.substringAfter(':').toIntOrNull()
            if (p != null && p in 1..65535) {
                host = h
                port = p
            }
        }
        host = host.trim()
        val share = parts.drop(1).joinToString("/").trim()
        return Parsed(host, share, port)
    }

    private val IP_WITH_TAIL = Regex("""^(\d{1,3}(?:\.\d{1,3}){3})([A-Za-z0-9_\-\u4e00-\u9fa5].*)$""")

    /**
     * 修复历史坏数据：早期版本把「地址」和「共享目录」直接字符串相加，落库成
     * `192.168.1.5Backup`，共享目录却是空，连接时只会报「找不到这台设备」。
     *
     * 合法主机名里 IP 后面不可能紧跟字母，所以命中这个形态就按 IP + 名称拆回去。
     * 返回 null 表示无需修复。
     */
    fun repair(host: String, share: String): Parsed? {
        if (share.isNotBlank()) return null
        val hit = IP_WITH_TAIL.find(host.trim()) ?: return null
        val ip = hit.groupValues[1]
        val tail = hit.groupValues[2].trim().trim('/')
        if (tail.isBlank()) return null
        return Parsed(ip, tail, DEFAULT_PORT)
    }
}
