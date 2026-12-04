package com.yaoahos.mypureplayer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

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

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** 有没有可用的局域网承载。未初始化（极早期）时保守放行，交给真实连接去试。 */
    fun hasLan(): Boolean {
        val ctx = app ?: return true
        val cm = runCatching {
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }
}

/** 断网时抛这个：调用方据此给出「没有连 Wi-Fi」而不是「对方没响应」 */
class NoLanException : java.io.IOException("没有可用的局域网连接")
