package com.chartune.walk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the process (GPS feed + libctune audio) alive while walking
 * with the screen off, per docs/architecture.md §4.3 background/lock-screen playback.
 * The engine itself lives in WalkViewModel; this service only holds
 * the foreground state and its notification.
 */
class WalkForegroundService : Service() {
    private var sceneTitle = "chartune 径音"
    private var walkPaused = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra(EXTRA_TITLE)?.let { sceneTitle = it }
        when (intent?.action) {
            ACTION_PAUSE -> walkPaused = true
            ACTION_RESUME -> walkPaused = false
        }
        val notification = buildNotification(sceneTitle, walkPaused)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(title: String, paused: Boolean): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "行走播放",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "空间音乐行走播放进行中"
                }
            )
        }
        val openApp = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleAction = if (paused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = if (paused) "继续行走" else "暂停行走"
        val toggleIntent = PendingIntent.getActivity(
            this,
            REQUEST_TOGGLE,
            Intent(this, MainActivity::class.java)
                .setAction(ACTION_NOTIFICATION_CONTROL)
                .putExtra(EXTRA_WALK_ACTION, toggleAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle(title)
            .setContentText(if (paused) "行走已暂停 · 计时继续，导出保留静音" else "请收起手机，把眼睛留给风景")
            .addAction(0, toggleLabel, toggleIntent)
            .setOngoing(true)
            .setContentIntent(openApp)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "chartune_walk"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_TITLE = "extra_title"
        private const val REQUEST_OPEN = 0
        private const val REQUEST_TOGGLE = 1
        const val ACTION_NOTIFICATION_CONTROL = "com.chartune.walk.NOTIFICATION_CONTROL"
        const val EXTRA_WALK_ACTION = "walk_action"
        const val ACTION_PAUSE = "com.chartune.walk.PAUSE"
        const val ACTION_RESUME = "com.chartune.walk.RESUME"

        fun start(context: Context, sceneTitle: String) {
            val intent = Intent(context, WalkForegroundService::class.java)
                .putExtra(EXTRA_TITLE, sceneTitle)
            ContextCompat.startForegroundService(context, intent)
        }

        fun setPaused(context: Context, sceneTitle: String, paused: Boolean) {
            val intent = Intent(context, WalkForegroundService::class.java)
                .putExtra(EXTRA_TITLE, sceneTitle)
                .setAction(if (paused) ACTION_PAUSE else ACTION_RESUME)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WalkForegroundService::class.java))
        }
    }
}
