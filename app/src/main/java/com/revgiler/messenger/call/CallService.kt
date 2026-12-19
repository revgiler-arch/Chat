package com.revgiler.messenger.call

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.revgiler.messenger.R

/**
 * Служба идущего звонка. Пока она работает, Android считает звонок активным:
 * микрофон и камера не отключаются, когда приложение свёрнуто или экран погас.
 * В шторке висит «Идёт звонок» — нажатие возвращает в звонок, «Завершить» кладёт трубку.
 */
class CallService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HANGUP) {
            Handler(Looper.getMainLooper()).post { onHangUp?.invoke() }
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "U chat" }
        val video = intent?.getBooleanExtra(EXTRA_VIDEO, false) == true
        val screen = intent?.getStringExtra(EXTRA_SCREEN)?.let { runCatching { Class.forName(it) }.getOrNull() }
            ?: CallActivity::class.java

        ensureChannel(this)
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hangUp = PendingIntent.getService(
            this, 2, Intent(this, CallService::class.java).setAction(ACTION_HANGUP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_chat)
            .setContentTitle(title)
            .setContentText(if (video) "Идёт видеозвонок" else "Идёт звонок")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setContentIntent(open)
            .addAction(R.drawable.ic_stat_chat, "Завершить", hangUp)
            .build()

        var types = 0
        if (Build.VERSION.SDK_INT >= 30) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (video && has(Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        runCatching { ServiceCompat.startForeground(this, NOTIF_ID, n, types) }
            .onFailure { stopSelf() }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val CHANNEL = "ongoing_call"
        private const val NOTIF_ID = 7001
        private const val ACTION_HANGUP = "com.revgiler.messenger.HANGUP"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_VIDEO = "video"
        private const val EXTRA_SCREEN = "screen"

        /** Что делать по кнопке «Завершить» — задаёт экран звонка. */
        @Volatile var onHangUp: (() -> Unit)? = null

        /** Запускать, пока экран звонка открыт (Android разрешает это только из «переднего плана»). */
        fun start(ctx: Context, title: String, video: Boolean, screen: Class<*>, hangUp: () -> Unit) {
            onHangUp = hangUp
            val i = Intent(ctx, CallService::class.java)
                .putExtra(EXTRA_TITLE, title).putExtra(EXTRA_VIDEO, video).putExtra(EXTRA_SCREEN, screen.name)
            runCatching { ContextCompat.startForegroundService(ctx, i) }
        }

        fun stop(ctx: Context) {
            onHangUp = null
            runCatching { ctx.stopService(Intent(ctx, CallService::class.java)) }
        }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Текущий звонок", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Показывается, пока идёт звонок"
                        setSound(null, null)
                    },
                )
            }
        }
    }
}
