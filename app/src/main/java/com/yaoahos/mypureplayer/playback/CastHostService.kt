package com.yaoahos.mypureplayer.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yaoahos.mypureplayer.MainActivity
import com.yaoahos.mypureplayer.R

/**
 * 投屏供流保活服务。
 *
 * 投屏成功后本机退出播放界面、MediaSession 播放通知随之收起；但手机仍要替电视
 * 提供 HTTP 流（尤其 SMB 大文件），进程若被系统回收，投屏立刻中断。这里用独立
 * 前台服务维持供流，通知显示当前接收端并提供「停止投屏」。
 */
class CastHostService : Service() {

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Playback.stopCasting()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        // Android 14+ 要求动态注册接收器显式声明导出性，用 AndroidX 兼容层统一处理
        ContextCompat.registerReceiver(
            this,
            stopReceiver,
            IntentFilter(ACTION_STOP),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 进程被系统回收后按 START_STICKY 重启会拿到空 intent：此时投屏会话早已结束，
        // 不能留一条假的「正在投屏」通知在通知栏里
        if (intent == null || !Playback.isCasting()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        startForeground(NOTIFICATION_ID, buildNotification(name))
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { unregisterReceiver(stopReceiver) }
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_cast),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun buildNotification(name: String): Notification {
        // 点通知直接回播放页的投屏控制视图：和点系统媒体栏一致走 EXTRA_OPEN_PLAYER，
        // 由 MainActivity → Playback.requestOpenPlayer() → AppNav 进播放页；
        // 投屏态下播放页渲染的是 CastingView，而不再是普通本机控制条。
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getBroadcast(
            this, 1, Intent(ACTION_STOP).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle("正在投屏到 ${name.ifBlank { "DLNA 设备" }}")
            .setContentText("点击返回投屏控制页")
            .setContentIntent(open)
            .addAction(R.drawable.ic_notif_close, "停止投屏", stop)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "mypureplayer_cast"
        private const val NOTIFICATION_ID = 2028
        private const val ACTION_STOP = "com.yaoahos.mypureplayer.action.STOP_CAST"
        private const val EXTRA_NAME = "name"

        fun start(context: Context, name: String) {
            val intent = Intent(context, CastHostService::class.java).putExtra(EXTRA_NAME, name)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, CastHostService::class.java)) }
        }
    }
}
