package com.yaoahos.mypureplayer.data

import android.util.Log
import com.hierynomus.mssmb2.SMBApiException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** 已经翻译成人话的 SMB 失败，message 可直接展示，technical 写进日志便于排查 */
class SmbFailure(
    message: String,
    val technical: String = "",
    cause: Throwable? = null,
    /**
     * 顶部提示用的短结论（不超过 8 个字），例如「445 端口不通」。
     *
     * [message] 是「原因 + 怎么办」的完整句子，放在错误页或测试面板里；
     * 顶部提示条只停留两三秒、宽度只有一行，必须再短一级。
     */
    val short: String = "",
) : Exception(message, cause)

/**
 * 连接失败时补一次分层探测，把「卡在哪一步」说清楚。
 *
 * 用户没法从一句 smbj 的英文状态里判断是地址写错、端口没开，还是账号不对。
 * 这里分三段：
 *   1. 主机能不能解析
 *   2. 445 端口能不能连上
 *   3. 真正的 SMB 会话错误（由 SmbErrors 翻译）
 */
object SmbDiagnostics {

    private const val TAG = "SmbDiag"
    private const val CONNECT_TIMEOUT_MS = 2500

    fun explain(server: SmbServer, error: Throwable): SmbFailure {
        // host 可能带自定义端口（192.168.3.6:1000）：解析和探测都要用拆出来的 host + port，
        // 否则 getByName("192.168.3.6:1000") 直接失败、探测又永远打 445。
        val target = SmbInput.parse(server.host)
        val resolved = runCatching { InetAddress.getByName(target.host) }.getOrNull()
        val ip = resolved?.hostAddress
        // 主流程失败已经给出了「连接超时 / 拒绝连接 / 无路由」或认证失败的结论时，
        // 不要再用一个新 socket 重试确认一遍：用户在测试面板等的时间会直接翻倍
        // （实测不可达地址 ~14 秒）。只有未知错误才做补充分层探测。
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        val knownDown = chain.any {
            it is java.net.ConnectException ||
                it is java.net.NoRouteToHostException ||
                it is java.net.SocketTimeoutException
        } || SmbErrors.isTimeout(error)
        val authIssue = SmbErrors.isAuthFailure(error)
        val tcpOk = when {
            ip == null -> false
            // 已是超时/拒绝连接/无路由：直接按「连不上」归因，不再新开 socket 复核
            knownDown -> false
            // 已经进入认证阶段说明 TCP 可达；另起连接补测纯属浪费
            authIssue -> true
            error is SmbFailure -> true
            else -> canConnect(ip, target.port)
        }

        val base = SmbErrors.describe(error)
        // 服务器只说「拒绝访问」时，分不清是没填账号、没填密码还是填错了。
        // 配置里哪一格是空的是一眼看得到的，这一层比猜服务器状态更准。
        val hint = when {
            server.host.isBlank() ->
                "还没填服务器地址"

            resolved == null ->
                "找不到「${server.host}」，请确认地址"

            !tcpOk ->
                "连不上 $ip，请确认对方已开启共享且在同一网络"

            authIssue && server.username.isBlank() ->
                "服务器不接受匿名或访客访问，请填写账号和密码"

            else -> base
        }
        // 顶部提示只要一句结论：分层探测已经把「卡在哪一步」分清楚了
        val short = when {
            server.host.isBlank() -> "地址为空"
            resolved == null -> "找不到设备"
            !tcpOk -> "连不上设备"
            authIssue && server.username.isBlank() -> IssueText.ANONYMOUS_DENIED
            else -> SmbErrors.headline(error)
        }

        val technical = buildString {
            appendLine("host=${server.host}")
            appendLine("ip=${ip ?: "-"}")
            appendLine("share=${server.share.ifBlank { "-" }}")
            appendLine("user=${server.username.ifBlank { "(anonymous)" }}")
            appendLine("domain=${server.domain.ifBlank { "-" }}")
            appendLine("tcp${target.port}=$tcpOk")
            appendLine("error=${error.javaClass.name}: ${error.message}")
            (error as? SMBApiException)?.let {
                appendLine("ntstatus=0x%08X".format(it.statusCode))
            }
            error.stackTrace.take(5).forEach { appendLine("  at $it") }
        }
        Log.w(TAG, technical)

        return SmbFailure(hint, technical, error, short)
    }

    private fun canConnect(host: String, port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        }
        true
    }.getOrDefault(false)
}
