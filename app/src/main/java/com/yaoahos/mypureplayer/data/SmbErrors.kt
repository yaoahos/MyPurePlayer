package com.yaoahos.mypureplayer.data

import com.hierynomus.mssmb2.SMBApiException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 「文件已经不在共享里了」——由起播前的存在性校验直接抛出。
 *
 * 不用 SMBApiException 是因为这个结论来自 `QUERY_INFO` 的返回，而不是某次 READ 的失败；
 * 上层需要它和真正的 IO 故障区分开：前者不该重试（重试还是同一个结果），
 * 后者才值得重建句柄再来一次。
 */
class SmbFileGoneException(message: String = "视频文件不存在，可能已被删除或移动") : IOException(message)

/**
 * 把 smbj 抛出的底层异常翻译成用户能照着改的中文说明。
 *
 * 界面不能直接贴 `STATUS_ACCESS_DENIED (0xc0000022)` 这类原始状态码 ——
 * 用户看不出是账号问题还是共享名写错，也没法据此操作。
 */
object SmbErrors {

    // 常用 NTSTATUS
    private const val ACCESS_DENIED = 0xC0000022L
    private const val BAD_NETWORK_NAME = 0xC00000CCL
    private const val LOGON_FAILURE = 0xC000006DL
    private const val WRONG_PASSWORD = 0xC000006AL
    private const val NO_SUCH_USER = 0xC0000064L
    private const val ACCOUNT_DISABLED = 0xC0000072L
    private const val ACCOUNT_LOCKED_OUT = 0xC0000234L
    private const val OBJECT_NAME_NOT_FOUND = 0xC0000034L
    private const val OBJECT_PATH_NOT_FOUND = 0xC000003AL
    private const val NETWORK_NAME_DELETED = 0xC00000C9L
    private const val NOT_SUPPORTED = 0xC00000BBL
    private const val NETWORK_ACCESS_DENIED = 0xC00000CAL
    private const val INVALID_PARAMETER = 0xC000000DL

    /**
     * 是不是「服务器不接受这个 READ 长度」。只有这种情况才该把块长从 1MB 降到 512KB；
     * 网络断连、权限错误等也降级只会多一次注定失败的往返，并永久损失一半吞吐。
     */
    fun isInvalidParameter(t: Throwable): Boolean =
        flatten(t).filterIsInstance<SMBApiException>().any { it.statusCode == INVALID_PARAMETER }

    /** 是否为超时类失败（含 smbj 包装的 TimeoutException / SocketTimeoutException） */
    fun isTimeout(t: Throwable): Boolean {
        val chain = flatten(t)
        if (chain.any { it is SocketTimeoutException }) return true
        return chain.any {
            it is java.util.concurrent.TimeoutException ||
                it.message?.contains("timed out", ignoreCase = true) == true ||
                it.message?.contains("timeout", ignoreCase = true) == true
        }
    }

    /**
     * 目标文件或目录在共享里不存在（被删除、改名、移走）。
     *
     * 历史记录 / 播放列表里的条目常常是「共享还在、文件没了」：这时不该再让用户
     * 去检查目录名与大小写，也不能把这次失败当瞬时故障重试一遍。
     */
    fun isNotFound(t: Throwable): Boolean {
        val chain = flatten(t)
        // 起播前校验已经得出「文件没了」的结论，别再重试一遍
        if (chain.any { it is SmbFileGoneException }) return true
        if (chain.filterIsInstance<SMBApiException>().any {
                it.statusCode == OBJECT_NAME_NOT_FOUND || it.statusCode == OBJECT_PATH_NOT_FOUND
            }
        ) {
            return true
        }
        val text = chain.mapNotNull { it.message }.joinToString(" ").lowercase()
        return "cannot find the file" in text ||
            "object name not found" in text ||
            "object path not found" in text
    }

    /**
     * 是不是「账号/密码这一关没过」。
     *
     * 只用来判断一个前提：服务器已经明确拒绝了认证。这时如果配置里的账号或密码是空的，
     * 结论就比服务器返回的状态码更准确——服务器只会笼统说「拒绝访问」，
     * 分不清是没填、填错还是没权限，而配置缺什么一眼能看出来。
     *
     * 不能把「ACCESS_DENIED」之外的网络类错误算进来：对方关机时密码填没填都连不上。
     */
    fun isAuthFailure(t: Throwable): Boolean {
        if (t is SmbFailure) {
            // 诊断层已经把网络层（解析、445）排除过了，剩下拒登就是认证问题
            return t.short in AUTH_SHORTS
        }
        val chain = flatten(t)
        if (chain.filterIsInstance<SMBApiException>().any { it.statusCode in AUTH_STATUSES }) {
            return true
        }
        val text = chain.mapNotNull { it.message }.joinToString(" ").lowercase()
        return AUTH_PHRASES.any { it in text }
    }

    private val AUTH_STATUSES = setOf(
        ACCESS_DENIED,
        NETWORK_ACCESS_DENIED,
        LOGON_FAILURE,
        WRONG_PASSWORD,
        NO_SUCH_USER,
        ACCOUNT_DISABLED,
        ACCOUNT_LOCKED_OUT,
    )

    private val AUTH_SHORTS = setOf(
        IssueText.BAD_PASSWORD_SHORT, IssueText.UNKNOWN_USER_SHORT, IssueText.ACCOUNT_DISABLED_SHORT, IssueText.ACCOUNT_LOCKED_SHORT, IssueText.BAD_CREDENTIALS_SHORT, IssueText.ACCESS_DENIED_SHORT,
    )

    private val AUTH_PHRASES = listOf(
        "logon failure", "wrong password", "unknown user name", "access is denied",
        "access denied", "session setup failed", "account is disabled", "account is locked",
    )

    /**
     * 顶部提示：先核对「账号 / 密码有没有填」，再翻译底层异常。
     *
     * 只给 [Throwable] 的版本只能看到服务器返回的「拒绝访问」，于是「没填账号」
     * 「没填密码」「密码填错了」全都被显示成同一句——用户改了半天也不知道改哪一格。
     * 这里带上服务器配置，缺哪一格直接说哪一格。
     */
    fun headline(server: SmbServer, t: Throwable): String {
        if (isAuthFailure(t)) {
            // 用户名留空不是「漏填」：已自动尝试匿名与 Guest，是被服务器拒绝。
            // 填了用户名仍被拒时统一报「账号或密码错误」：服务器分不清是账号不存在
            // 还是密码为空/错误，只说「密码为空」会误导填错了用户名的情形。
            if (server.username.isBlank()) return IssueText.ANONYMOUS_DENIED
        }
        return headline(t)
    }

    /** 返回一句「原因 + 该怎么办」，用于提示条与错误页。 */
    fun describe(t: Throwable): String {
        // 把完整异常链打到 logcat：Android 上的失败原因和 JVM 常常不同，
        // 只靠一句英文没法定位（tag: SmbErrors）
        android.util.Log.w("SmbErrors", "describe: " + t.javaClass.name, t)
        // 诊断层已经给过结论，别再翻一次
        if (t is SmbFailure) return t.message.orEmpty()

        val chain = flatten(t)

        // 断网是最确定的一类失败：请求根本发不出去，不必再按「对方没响应」去排查
        if (chain.any { it is NoLanException }) {
            return IssueText.NO_LAN_SHORT
        }
        // 连了 Wi-Fi，但网段里没有这台服务器（出门连了别的网络）。
        // 与「未连接 Wi-Fi」分开说：一个让人去开 Wi-Fi，一个让人换回正确的网络。
        chain.filterIsInstance<LanMismatchException>().firstOrNull()?.let {
            return IssueText.notInLan(it.serverName)
        }
        chain.filterIsInstance<UnknownHostException>().firstOrNull()?.let {
            return IssueText.BAD_HOST
        }
        chain.filterIsInstance<SocketTimeoutException>().firstOrNull()?.let {
            return IssueText.connectTimeout(serverName = "").substringBefore("，")
        }
        chain.filterIsInstance<NoRouteToHostException>().firstOrNull()?.let {
            return IssueText.NO_ROUTE
        }
        chain.filterIsInstance<ConnectException>().firstOrNull()?.let {
            return IssueText.UNREACHABLE
        }

        // smbj 把 NTSTATUS 放在 SMBApiException.statusCode 里（long，无符号）
        chain.filterIsInstance<SMBApiException>()
            .firstOrNull { it.statusCode != 0L }
            ?.let { return byStatus(it.statusCode, it.message.orEmpty()) }

        // 有时库里只把状态渲染成英文句子，没有带状态码，按措辞兜底翻译
        val message = chain.mapNotNull { it.message }.firstOrNull { it.isNotBlank() }.orEmpty()
        englishHint(message)?.let { return it }

        return when {
            message.isBlank() -> IssueText.CONNECT_FAILED_SHORT
            // 认证阶段失败通常只给这一句英文，实际九成是账号密码问题；
            // 但「拒绝访问」也可能是登录成功、共享没授权，措辞要留出这个余地
            message.contains("Session setup failed", ignoreCase = true) ->
                IssueText.BAD_CREDENTIALS_SHORT
            message.contains("Logon failure", ignoreCase = true) ->
                IssueText.BAD_CREDENTIALS_SHORT
            message.contains("device attached to the system is not functioning", ignoreCase = true) ->
                IssueText.UNREACHABLE_SHORT
            message.contains("STATUS_", ignoreCase = true) -> IssueText.CONNECT_FAILED_SHORT
            // 兜底不把 smbj 原始英文堆给用户；完整异常已写入 logcat 便于排查
            else -> IssueText.CONNECT_FAILED_SHORT
        }
    }

    /**
     * 页面内错误条用的整句：同样先核对凭证有没有填全，再翻译底层异常。
     *
     * 服务器拒登时只会给「拒绝访问」，用户看不出是自己少填了一格。
     */
    fun describe(server: SmbServer, t: Throwable): String {
        if (t !is SmbFailure && isAuthFailure(t)) {
            if (server.username.isBlank()) {
                return IssueText.ANONYMOUS_DENIED_FULL
            }
            if (server.password.isBlank()) {
                return IssueText.EMPTY_PASSWORD
            }
        }
        return describe(t)
    }

    /**
     * 播放页用的短提示：只说「是什么问题」，不再附带一整段怎么办。
     *
     * 播放页只是黑底上的一行字，写给"要不要换一条"看；排查细节留给网络页的
     * 连接测试与诊断（[describe]），完整异常链照旧写进 logcat。
     */
    fun brief(t: Throwable): String {
        if (isNotFound(t)) return IssueText.GONE_SHORT
        val chain = flatten(t)
        if (chain.any { it is NoLanException }) return IssueText.NO_LAN_SHORT
        if (chain.any { it is LanMismatchException }) return IssueText.NOT_IN_LAN_SHORT
        if (chain.any {
                it is UnknownHostException || it is ConnectException ||
                    it is NoRouteToHostException || it is SocketTimeoutException
            }
        ) {
            return IssueText.UNREACHABLE_SHORT
        }
        val status = chain.filterIsInstance<SMBApiException>()
            .firstOrNull { it.statusCode != 0L }?.statusCode
        return when (status) {
            ACCESS_DENIED, NETWORK_ACCESS_DENIED -> IssueText.ACCESS_DENIED_SHORT
            BAD_NETWORK_NAME, NETWORK_NAME_DELETED -> IssueText.SHARE_MISSING_SHORT
            WRONG_PASSWORD -> IssueText.BAD_PASSWORD_SHORT
            LOGON_FAILURE -> IssueText.BAD_CREDENTIALS_SHORT
            NO_SUCH_USER -> IssueText.UNKNOWN_USER_SHORT
            ACCOUNT_DISABLED -> IssueText.ACCOUNT_DISABLED_SHORT
            ACCOUNT_LOCKED_OUT -> IssueText.ACCOUNT_LOCKED_SHORT
            else -> {
                val text = chain.mapNotNull { it.message }.joinToString(" ").lowercase()
                when {
                    "access is denied" in text || "access denied" in text -> IssueText.ACCESS_DENIED_SHORT
                    "wrong password" in text -> IssueText.BAD_PASSWORD_SHORT
                    "unknown user name" in text -> IssueText.UNKNOWN_USER_SHORT
                    "logon failure" in text -> IssueText.BAD_CREDENTIALS_SHORT
                    "network name cannot be found" in text -> IssueText.SHARE_MISSING_SHORT
                    else -> IssueText.PLAYBACK_FAILED_SHORT
                }
            }
        }
    }

    /**
     * 顶部提示用的短结论，不超过 8 个字。
     *
     * [describe] 是「原因 + 怎么办」的整句，留给错误页与测试面板；顶部提示条只停
     * 两三秒、宽度只有一行，整句一定被截断，用户既读不完也记不住。那里只要一个
     * 能被一眼归类的结论，外面再拼上服务器名。
     */
    fun headline(t: Throwable): String {
        // 诊断层已经分过层（地址为空 / 解析不到 / 445 不通），直接用它的短结论
        if (t is SmbFailure) return t.short.ifBlank { IssueText.CONNECT_FAILED_SHORT }
        val chain = flatten(t)
        when {
            chain.any { it is NoLanException } -> return IssueText.NO_LAN_SHORT
            chain.any { it is LanMismatchException } -> return IssueText.NOT_IN_LAN_SHORT
            chain.any { it is UnknownHostException } -> return IssueText.BAD_HOST_SHORT
            chain.any { it is SocketTimeoutException } -> return IssueText.TIMEOUT_SHORT
            chain.any { it is NoRouteToHostException } -> return IssueText.NO_ROUTE_SHORT
            chain.any { it is ConnectException } -> return IssueText.UNREACHABLE_SHORT
        }
        val status = chain.filterIsInstance<SMBApiException>()
            .firstOrNull { it.statusCode != 0L }?.statusCode
        when (status) {
            ACCESS_DENIED, NETWORK_ACCESS_DENIED -> return IssueText.ACCESS_DENIED_SHORT
            BAD_NETWORK_NAME, NETWORK_NAME_DELETED -> return IssueText.SHARE_MISSING_SHORT
            WRONG_PASSWORD -> return IssueText.BAD_PASSWORD_SHORT
            // 0xC000006D 只说「登录失败」，可能是密码错、也可能是账号不存在或被禁用，
            // 不能像 0xC000006A 那样断言是密码
            LOGON_FAILURE -> return IssueText.BAD_CREDENTIALS_SHORT
            NO_SUCH_USER -> return IssueText.UNKNOWN_USER_SHORT
            ACCOUNT_DISABLED -> return IssueText.ACCOUNT_DISABLED_SHORT
            ACCOUNT_LOCKED_OUT -> return IssueText.ACCOUNT_LOCKED_SHORT
            OBJECT_NAME_NOT_FOUND, OBJECT_PATH_NOT_FOUND -> return IssueText.PATH_MISSING_SHORT
            NOT_SUPPORTED -> return IssueText.CONNECT_FAILED_SHORT
        }
        val text = chain.mapNotNull { it.message }.joinToString(" ").lowercase()
        return when {
            "access is denied" in text || "access denied" in text -> IssueText.ACCESS_DENIED_SHORT
            "wrong password" in text -> IssueText.BAD_PASSWORD_SHORT
            "unknown user name" in text || "no such user" in text -> IssueText.UNKNOWN_USER_SHORT
            "logon failure" in text || "session setup failed" in text -> IssueText.BAD_CREDENTIALS_SHORT
            "account is disabled" in text -> IssueText.ACCOUNT_DISABLED_SHORT
            "account is locked" in text -> IssueText.ACCOUNT_LOCKED_SHORT
            "network name cannot be found" in text -> IssueText.SHARE_MISSING_SHORT
            "cannot find the file" in text -> IssueText.PATH_MISSING_SHORT
            "not supported" in text -> IssueText.CONNECT_FAILED_SHORT
            else -> IssueText.CONNECT_FAILED_SHORT
        }
    }

    /**
     * 展平异常链。
     *
     * smbj 的 SMBApiException 有标准 cause，不像 jcifs 需要额外读 rootCause 字段；
     * 但 TransportException 会把真实原因包在 cause 里，所以仍然要一路走到底。
     */
    private fun flatten(t: Throwable): List<Throwable> {
        val out = ArrayList<Throwable>()
        var current: Throwable? = t
        while (current != null && out.size < 12 && out.none { it === current }) {
            out += current
            current = current.cause
        }
        return out
    }

    private fun englishHint(message: String): String? {
        val text = message.lowercase()
        return when {
            // 措辞里带「密码」字样的先判，比笼统的 access denied 更具体
            "wrong password" in text ->
                IssueText.BAD_PASSWORD_SHORT

            "unknown user name" in text || "no such user" in text ->
                IssueText.UNKNOWN_USER_SHORT

            "logon failure" in text || "session setup failed" in text ->
                IssueText.BAD_CREDENTIALS_SHORT

            "account is disabled" in text -> IssueText.ACCOUNT_DISABLED_SHORT
            "account is locked" in text -> IssueText.ACCOUNT_LOCKED_SHORT

            "access is denied" in text || "access denied" in text ->
                IssueText.ACCESS_DENIED_SHORT

            "network name cannot be found" in text || "bad network name" in text ->
                IssueText.SHARE_MISSING_SHORT

            "cannot find the file" in text || "object name not found" in text ->
                IssueText.PATH_MISSING_SHORT

            "connection refused" in text || "failed to connect" in text ->
                "无法连接，对方可能没开机或未开启共享"

            "connection timed out" in text || "read timed out" in text ->
                "连接超时，对方没有响应"

            "not supported" in text -> IssueText.CONNECT_FAILED_SHORT
            "not_connected" in text || "not connected" in text ->
                "连接已断开"
            else -> null
        }
    }

    private fun byStatus(status: Long, message: String): String {
        // 少数服务器在协商阶段返回很小的状态码，按数值区间分开翻译
        if (status in 1L..0xFFFFL) return byDosCode(status)
        return when (status) {
            // 会话建立成功、但进这个共享被拒：账号密码本身可能是对的，缺的是共享授权
            ACCESS_DENIED ->
                IssueText.ACCESS_DENIED_SHORT

            NETWORK_ACCESS_DENIED ->
                IssueText.ACCESS_DENIED_SHORT

            BAD_NETWORK_NAME, NETWORK_NAME_DELETED ->
                IssueText.SHARE_MISSING_SHORT

            // 0xC000006A 是「密码错」，能确定；0xC000006D 只说「登录失败」，
            // 服务器没有透露更细的原因，措辞不能直接断言密码错
            WRONG_PASSWORD ->
                IssueText.BAD_PASSWORD_SHORT

            LOGON_FAILURE ->
                IssueText.BAD_CREDENTIALS_SHORT

            NO_SUCH_USER ->
                IssueText.UNKNOWN_USER_SHORT

            ACCOUNT_DISABLED ->
                IssueText.ACCOUNT_DISABLED_SHORT

            ACCOUNT_LOCKED_OUT ->
                IssueText.ACCOUNT_LOCKED_SHORT

            OBJECT_NAME_NOT_FOUND, OBJECT_PATH_NOT_FOUND ->
                IssueText.PATH_MISSING_SHORT

            NOT_SUPPORTED -> IssueText.CONNECT_FAILED_SHORT

            // 状态码没覆盖到：优先用英文措辞兜底，最后才贴状态名
            else -> englishHint(message) ?: "连接失败"
        }
    }

    private fun byDosCode(code: Long): String = when (code) {
        5L -> IssueText.ACCESS_DENIED_SHORT
        2L, 3L -> IssueText.PATH_MISSING_SHORT
        53L, 67L -> IssueText.PATH_MISSING_SHORT
        86L -> IssueText.BAD_PASSWORD_SHORT
        1326L -> IssueText.BAD_CREDENTIALS_SHORT
        1331L -> IssueText.ACCOUNT_DISABLED_SHORT
        1907L -> IssueText.BAD_PASSWORD_SHORT
        else -> IssueText.CONNECT_FAILED_SHORT
    }
}
