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

    /**
     * 把解析结果还原成可写回配置/拼地址的「主机」形式：
     * 默认 445 只写主机；自定义端口（如 1445）必须带 `:端口`，否则下次打开会丢端口。
     */
    fun address(parsed: Parsed): String =
        if (parsed.port == DEFAULT_PORT) parsed.host else "${parsed.host}:${parsed.port}"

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

    // 注意：尾段首字符**不能是数字或冒号**。写成 [A-Za-z0-9...] 时正则会在
    // `192.168.1.100:1445` 上回溯，把最后一位 `2` 归进「共享名」，误拆成
    // host=192.168.1.10、share="0:1445"。这里只接受字母/下划线/中文开头的尾段。
    private val IP_WITH_TAIL = Regex("""^(\d{1,3}(?:\.\d{1,3}){3})([A-Za-z_\-\u4e00-\u9fa5].*)$""")

    /** 上一版 repair 的误伤形态：host 末段被剪掉一位数，共享目录变成 `一位数字:端口` */
    private val BROKEN_PORT_SHARE = Regex("""^(\d)(?::(\d{1,5}))$""")

    private fun validIPv4(ip: String): Boolean =
        ip.split('.').let { parts ->
            parts.size == 4 && parts.all { p ->
                val n = p.toIntOrNull()
                n != null && n in 0..255
            }
        }

    /**
     * 修复历史坏数据：早期版本把「地址」和「共享目录」直接字符串相加，落库成
     * `192.168.1.5Backup`，共享目录却是空，连接时只会报「找不到这台设备」。
     *
     * 合法主机名里 IP 后面不可能紧跟字母，所以命中这个形态就按 IP + 名称拆回去。
     * 返回 null 表示无需修复。
     */
    fun repair(host: String, share: String): Parsed? {
        val h = host.trim()
        // 已经带冒号的地址（合法 host:port / IPv6）一律不动：此前正是这里把
        // 192.168.1.100:1445 拆坏。旧版本真正的坏数据只有「IP 后紧跟字母」形态。
        if (h.contains(':')) {
            // 唯一例外：上一版误拆后的 3 段式 IP + 共享目录 `一位数字:端口`，
            // 例如 host=192.168.1.10、share=0:1445 —— 还原为 192.168.1.100 / 1445。
            val broken = BROKEN_PORT_SHARE.find(share.trim()) ?: return null
            val ip = h + broken.groupValues[1]
            val parts = h.split('.')
            if (parts.size == 4 && parts[3].length in 1..2 && validIPv4(ip)) {
                val port = broken.groupValues[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_PORT
                return Parsed(ip, "", port)
            }
            return null
        }
        // 共享目录非空但正是上一版误拆的产物（带 :端口）：同样还原
        if (share.isNotBlank()) {
            val broken = BROKEN_PORT_SHARE.find(share.trim()) ?: return null
            val parts = h.split('.')
            if (parts.size == 4 && validIPv4(h)) {
                val ip = h + broken.groupValues[1]
                if (!validIPv4(ip)) return null
                val port = broken.groupValues[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_PORT
                return Parsed(ip, "", port)
            }
            return null
        }
        val hit = IP_WITH_TAIL.find(h) ?: return null
        val ip = hit.groupValues[1]
        if (!validIPv4(ip)) return null
        val tail = hit.groupValues[2].trim().trim('/')
        if (tail.isBlank()) return null
        return Parsed(ip, tail, DEFAULT_PORT)
    }
}
