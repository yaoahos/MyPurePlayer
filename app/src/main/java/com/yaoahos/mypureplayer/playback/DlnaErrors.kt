package com.yaoahos.mypureplayer.playback

import java.io.IOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * SOAP 请求收到非 2xx 响应时抛出的内部异常。
 *
 * [responseXml] 与 UPnP 错误码只用于日志排查；界面文案一律经由 [DlnaErrors]
 * 翻译成一句书面提示，不直接展示 HTTP 状态码、UPnP 错误码或 XML 正文。
 */
internal class SoapHttpError(
    val action: String,
    val httpCode: Int,
    val upnpCode: Int?,
    val upnpDescription: String?,
    val responseXml: String,
) : Exception(
    "SOAP $action 返回 $httpCode UPnP错误=$upnpCode(${upnpDescription.orEmpty()}) " +
        responseXml.take(160),
)

/**
 * 把 DLNA / SOAP 的底层失败翻译成界面可展示的短句。
 *
 * 参考 SmbErrors 的口径：给用户的是「发生了什么、要不要重试」，不是协议诊断信息。
 * 原始错误仍完整写入 logcat（见 DlnaRenderer.soapCall），排查不受影响。
 */
internal object DlnaErrors {

    fun userMessage(action: String, error: Throwable): String {
        if (error is SoapHttpError) return fromSoap(error)
        val chain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        return when {
            chain.any { it is SocketTimeoutException } -> "接收端响应超时"
            chain.any { it is ConnectException || it is NoRouteToHostException } -> "无法连接到接收端"
            chain.any { it is UnknownHostException } -> "无法解析接收端地址"
            chain.any { it is MalformedURLException } -> "接收端地址无效"
            chain.any { it.message?.contains("拒绝向非局域网地址") == true } -> "接收端地址无效"
            chain.any { it is IOException } -> "与接收端的连接中断"
            else -> "接收端未能完成请求"
        }
    }

    /**
     * 按 UPnP AVTransport 标准错误码映射；[SoapHttpError.upnpCode] 缺失时退回
     * HTTP 状态码区间判断。`BT is not in the foreground or is locked` 这类接收端
     * 自定义描述只在 501 下补充更具体的提示，其它描述不直接展示给用户。
     */
    private fun fromSoap(e: SoapHttpError): String {
        val desc = e.upnpDescription.orEmpty().lowercase()
        if (e.upnpCode == 501 && ("foreground" in desc || "locked" in desc)) {
            return "接收端当前不可用，请先将接收端切回主界面"
        }
        return when (e.upnpCode) {
            401 -> "接收端拒绝访问"
            402 -> "接收端不接受当前投屏请求"
            501 -> "接收端操作失败，请稍后重试"
            701 -> "接收端当前状态无法执行该操作"
            702 -> "接收端没有可播放的内容"
            704, 714 -> "接收端不支持当前视频"
            705 -> "接收端媒体已被锁定"
            710, 711 -> "接收端不支持跳转进度"
            715 -> "接收端正在忙碌，请稍后重试"
            716 -> "接收端找不到媒体资源"
            718 -> "接收端未能识别当前播放"
            else -> when (e.httpCode) {
                401, 403 -> "接收端拒绝访问"
                in 400..499 -> "接收端拒绝了投屏请求"
                in 500..599 -> "接收端操作失败，请稍后重试"
                else -> "接收端未能完成请求"
            }
        }
    }
}
