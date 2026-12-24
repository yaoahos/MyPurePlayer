package com.yaoahos.mypureplayer.playback

import java.net.ConnectException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 投屏失败提示必须是用户能读懂的短句，不能把 SOAP / XML / 状态码直接展示出来 */
class DlnaErrorsTest {

    @Test
    fun receiverForegroundLocked_returnsFriendlyMessage() {
        val t = SoapHttpError(
            action = "SetAVTransportURI",
            httpCode = 500,
            upnpCode = 501,
            upnpDescription = "BT is not in the foreground or is locked",
            responseXml = """<?xml version="1.0"?><s:Envelope><errorCode>501</errorCode></s:Envelope>""",
        )
        val msg = DlnaErrors.userMessage("SetAVTransportURI", t)
        assertEquals("接收端当前不可用，请先将接收端切回主界面", msg)
        assertNoTechnicalLeak(msg)
    }

    @Test
    fun upnpCodes_mapToStableWording() {
        assertEquals(
            "接收端不支持当前视频",
            DlnaErrors.userMessage("SetAVTransportURI", soap(714, "Illegal MIME-type")),
        )
        assertEquals(
            "接收端找不到媒体资源",
            DlnaErrors.userMessage("Play", soap(716, "Resource not found")),
        )
        assertEquals(
            "接收端正在忙碌，请稍后重试",
            DlnaErrors.userMessage("Play", soap(715, "Content busy")),
        )
        assertEquals(
            "接收端操作失败，请稍后重试",
            DlnaErrors.userMessage("SetAVTransportURI", soap(501, "Action failed")),
        )
    }

    @Test
    fun httpFallback_doesNotExposeStatusCodes() {
        val msg = DlnaErrors.userMessage("Play", SoapHttpError("Play", 404, null, "", "<xml/>"))
        assertNoTechnicalLeak(msg)
        assertEquals("接收端拒绝了投屏请求", msg)
    }

    @Test
    fun transportFailures_areTranslated() {
        assertEquals(
            "接收端响应超时",
            DlnaErrors.userMessage("Play", SocketTimeoutException("timeout")),
        )
        assertEquals(
            "无法连接到接收端",
            DlnaErrors.userMessage("Play", ConnectException("Connection refused")),
        )
    }

    private fun soap(code: Int, desc: String) =
        SoapHttpError("Play", 500, code, desc, "<s:Envelope/>")

    private fun assertNoTechnicalLeak(msg: String) {
        for (bad in listOf("SOAP", "UPnP", "<", ">", "500", "501", "xml", "Envelope", "foreground")) {
            assertFalse("用户提示不应包含技术细节: $bad -> $msg", msg.contains(bad, ignoreCase = true))
        }
    }
}
