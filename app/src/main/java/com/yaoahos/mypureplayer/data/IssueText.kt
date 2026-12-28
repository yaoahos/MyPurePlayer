package com.yaoahos.mypureplayer.data

/**
 * 网络与文件不可用时的**唯一文案来源**。
 *
 * 为什么要有这一处：以前同一件事在不同入口各写一句 ——
 *  - 没网：播放页「未连接 Wi-Fi」、网络页「当前未连接局域网，无法访问网络共享」、
 *    历史页「未连接 Wi-Fi」、错误页「当前没有连接局域网」；
 *  - 文件没了：历史「原文件已不存在」、播放「文件已不存在」、目录「已不在该目录」；
 *  - 网段不对：一处「不在同一局域网」，另一处「当前网络不在「Media」所在的局域网，请连接它所在的 Wi-Fi」。
 * 用户看到的是「同一个错误，四个地方四种说法」，分不清是不是同一件事，也不知道该信哪个。
 *
 * 规范（改文案时按这三条来）：
 *  1. **文件级**原因带文件名 —— 批量操作时用户要知道是哪一条出问题。
 *     句式固定为「〈文件名〉已删除」，不再用「不存在 / 已不在该目录 / 原文件已不存在」。
 *  2. **网络级**原因不带文件名 —— 它属于整台服务器 / 整个网络，逐条重复文件名只是噪音。
 *  3. **短句与整句分工**：顶部提示条只停两秒、宽度一行，用 [headline] 那一档（≤8 字）；
 *     弹窗与错误页有空间，用带「怎么办」的整句。同一个事实两处措辞必须能一眼看出是同一件事。
 */
object IssueText {

    // ---------------------------------------------------------------- 网络

    /** 顶部提示用：确定没有局域网承载。 */
    const val NO_LAN_SHORT = "未连接 Wi-Fi"

    /** 弹窗用：没有局域网承载，且能说清是哪台服务器打不开。 */
    fun noLan(serverName: CharSequence?) =
        if (serverName.isNullOrBlank()) "未连接 Wi-Fi" else "未连接 Wi-Fi，无法访问「$serverName」"

    /** 顶部提示用：连了网络，但目标不在这个网段。 */
    const val NOT_IN_LAN_SHORT = "不在同一局域网"

    /**
     * 弹窗用：连了网络但不在服务器所在网段。
     *
     * 与「没连 Wi-Fi」必须分开：一个让人去开 Wi-Fi，一个让人换回正确的网络，
     * 两者给的动作完全不同，合并成「网络不可用」等于什么都没说。
     */
    fun notInLan(serverName: CharSequence) = "当前网络不在「$serverName」所在的局域网"

    /** 顶部提示用。 */
    const val TIMEOUT_SHORT = "连接超时"

    /** 弹窗用：预检超时，需要用户去查网络或服务器。 */
    fun connectTimeout(serverName: CharSequence) = "连接「$serverName」超时，请检查网络或服务器状态"

    /** 顶部提示用。 */
    const val UNREACHABLE_SHORT = "无法连接"

    /** 弹窗用。 */
    const val UNREACHABLE = "无法连接，对方可能没开机或没开共享"

    /** 顶部提示用。 */
    const val NO_ROUTE_SHORT = "网络不通"

    /** 弹窗用。 */
    const val NO_ROUTE = "网络不通，请检查当前连接"

    /** 顶部提示用。 */
    const val BAD_HOST_SHORT = "找不到设备"

    /** 弹窗用。 */
    const val BAD_HOST = "找不到设备，请确认地址"

    /**
     * 网络整体不可用时的短结论（网络位置页 / 目录页顶部）。
     *
     * 不带服务器名：这一句出现在「还没选定哪一台」的位置。
     */
    const val NETWORK_UNAVAILABLE = "网络不可用"

    // ---------------------------------------------------------------- 文件

    /**
     * 顶部提示用：只说事实，不带文件名。
     *
     * 「已删除」而不是「不存在」：用户看到「不存在」的第一反应是
     * 「不存在和删除了是不是两回事」，还得再确认一次。结论就是没了。
     */
    const val GONE_SHORT = "文件已删除"

    /** 弹窗用：带文件名，句式为「〈文件名〉已删除」。 */
    fun gone(fileName: CharSequence) = "$fileName 已删除"

    /** 弹窗用：本地条目缺少目录归属，无法定位。 */
    fun noFolder(fileName: CharSequence) = "$fileName 缺少所在文件夹的信息"

    // ---------------------------------------------------------------- 网络位置

    /** 弹窗用：这条记录指向的网络位置已从配置里移除。 */
    fun serverRemoved(fileName: CharSequence) = "$fileName 所属网络位置已移除"

    /** 弹窗用：缺共享名或路径，无法拼出地址。 */
    fun noDirInfo(fileName: CharSequence) = "$fileName 没有可用的文件夹信息"

    /** 弹窗用：位置被限制到子目录后，旧条目落到了配置之外。 */
    fun outsideRoot(fileName: CharSequence) = "$fileName 已不在当前共享文件夹内"

    /** 弹窗用：账号密码验证没过（重新保存配置后自动恢复）。 */
    fun authRejected(fileName: CharSequence) = "$fileName 的网络凭据未通过验证"

    // ---------------------------------------------------------------- 权限 / 认证

    const val ACCESS_DENIED_SHORT = "没有访问权限"
    const val NEED_CREDENTIALS = "这个共享需要账号和密码"
    const val EMPTY_PASSWORD = "密码为空"
    const val EMPTY_USERNAME = "账号为空"
    /** 用户名留空时已自动尝试匿名与 Guest，两者都被服务器拒绝。 */
    const val ANONYMOUS_DENIED = "匿名与访客访问被拒"
    /** 用户名留空且匿名/访客被拒时的完整说明：不是漏填必填项，而是服务器不接受匿名。 */
    const val ANONYMOUS_DENIED_FULL = "服务器不接受匿名或访客访问，请填写账号和密码"
    const val BAD_PASSWORD_SHORT = "密码错误"
    const val BAD_CREDENTIALS_SHORT = "账号或密码错误"
    const val UNKNOWN_USER_SHORT = "账号不存在"
    const val ACCOUNT_DISABLED_SHORT = "账号已禁用"
    const val ACCOUNT_LOCKED_SHORT = "账号已锁定"

    // ---------------------------------------------------------------- 兜底

    const val SHARE_MISSING_SHORT = "共享文件夹不存在"
    const val PATH_MISSING_SHORT = "路径不存在"
    const val CONNECT_FAILED_SHORT = "连接失败"

    /** 播放页错误态：只说是什么问题，不附带一整段「怎么办」。 */
    const val PLAYBACK_FAILED_SHORT = "无法打开网络文件"

    // ---------------------------------------------------------------- UI 兜底翻译

    /**
     * 把 [Throwable] 翻成一句能直接给用户看的话。
     *
     * ## 为什么需要它
     *
     * 全项目原先有 21 处 `onFailure = { it.message ?: "xxx失败" }` —— 这是一类
     * 系统性问题，不是个别遗漏：`it.message` 只兜住了「异常没有消息」这一种情况，
     * 而真正会让用户困惑的是**消息有内容但不可读**：
     *
     *  - `UnknownHostException` → `Unable to resolve host "api.github.com"`
     *  - `ConnectException` → `Failed to connect to /192.168.1.5:445`
     *  - `IOException` → `open failed: EACCES (Permission denied)`
     *  - `SecurityException` → `Permission Denial: opening provider ...`
     *  - `IllegalArgumentException` → 常常是一整段参数名与值
     *
     * 界面上的用户看到这些会以为是软件坏了，实际九成是「没网 / 没权限 / 文件没了」。
     *
     * ## 规则
     *
     * 1. **我们自己抛的已包装异常原样透出**：凡是在 `IllegalStateException` /
     *    `IllegalArgumentException` 里手写了中文整句的（`"复制失败，请检查存储空间"`
     *    之类），说明那句本来就是给用户看的，不要再翻一次 —— 翻反而会把具体信息
     *    磨成一句泛泛的"操作失败"。
     * 2. **系统/网络异常按类型翻译**，不看原文案。
     * 3. **认不出的一律回落到调用方给的 [fallback]**，绝不把原文拼上去。
     *    完整异常请调用方自行写 logcat（本函数不负责日志）。
     *
     * @param fallback 认不出时用的那句话，应该是这个动作的「失败」说法（如"重命名失败"）
     */
    fun reason(t: Throwable, fallback: String): String {
        // 先看链上有没有我们自己包的、已经写好中文的异常
        generateSequence(t) { it.cause }.take(6).forEach { e ->
            if (isCurated(e)) return e.message!!.trim()
        }

        generateSequence(t) { it.cause }.take(6).forEach { e ->
            when (e) {
                is java.net.UnknownHostException -> return BAD_HOST
                is java.net.ConnectException -> return UNREACHABLE_SHORT
                is java.net.SocketTimeoutException -> return TIMEOUT_SHORT
                is java.net.NoRouteToHostException -> return NO_ROUTE_SHORT
                is java.io.FileNotFoundException -> return FILE_GONE
                is SecurityException -> return ACCESS_DENIED_SHORT
                is java.io.IOException -> {
                    val m = e.message.orEmpty().lowercase()
                    return when {
                        "enospc" in m || "no space" in m -> NO_SPACE
                        "eacces" in m || "permission denied" in m -> ACCESS_DENIED_SHORT
                        "read-only" in m || "erofs" in m -> NO_WRITE
                        else -> IO_FAILED
                    }
                }
            }
        }
        return fallback
    }

    /**
     * 这条异常的消息是不是「我们自己写的、本来就给人看的中文整句」。
     *
     * 判据：消息里有中日韩统一表意文字，且长度不至于是一句日志。
     * 不用异常类型判断 —— 我们自己抛的统一是 `IllegalStateException`，
     * 但系统库里同类异常也可能带英文消息，靠类型分不开。
     */
    private fun isCurated(e: Throwable): Boolean {
        val m = e.message?.trim().orEmpty()
        if (m.isEmpty() || m.length > 120) return false
        return m.any { it in '\u4e00'..'\u9fff' }
    }

    const val FILE_GONE = "文件已不存在"
    const val NO_SPACE = "存储空间不足"
    const val NO_WRITE = "目标不可写"
    const val IO_FAILED = "读写失败，请重试"
}
