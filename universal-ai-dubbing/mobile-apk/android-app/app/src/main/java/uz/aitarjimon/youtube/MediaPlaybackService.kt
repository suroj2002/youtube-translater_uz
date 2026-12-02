package uz.aitarjimon.youtube

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

object DubAudioHolder {
    @Volatile var player: MediaPlayer? = null
    @Volatile var isPrepared: Boolean = false
    @Volatile var onTrackEnded: (() -> Unit)? = null

    @Synchronized
    fun playUrl(url: String, startOffsetMs: Int, speed: Float, onReady: () -> Unit, onError: (String) -> Unit) {
        stopInternal()
        try {
            val mp = MediaPlayer()
            player = mp
            isPrepared = false
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(url)
            mp.setOnPreparedListener { p ->
                if (player !== p) return@setOnPreparedListener
                isPrepared = true
                if (startOffsetMs > 0 && startOffsetMs < p.duration) {
                    p.seekTo(startOffsetMs)
                }
                p.start()
                if (kotlin.math.abs(speed - 1.0f) > 0.05f) {
                    try {
                        p.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2.0f))
                    } catch (_: Exception) {
                    }
                }
                onReady()
            }
            mp.setOnCompletionListener { p ->
                if (player === p && isPrepared) {
                    isPrepared = false
                    onTrackEnded?.invoke()
                }
            }
            mp.setOnErrorListener { p, what, extra ->
                if (player === p) {
                    isPrepared = false
                    onError("Audio xatosi ($what/$extra)")
                }
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            onError(e.message ?: "MediaPlayer xatosi")
        }
    }

    @Synchronized
    fun pause() {
        try {
            val p = player
            if (p != null && isPrepared && p.isPlaying) p.pause()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun resume(offsetMs: Int = -1, speed: Float = 1.0f) {
        try {
            val p = player ?: return
            if (!isPrepared) return
            if (offsetMs >= 0 && kotlin.math.abs(p.currentPosition - offsetMs) > 1200) {
                p.seekTo(offsetMs.coerceAtMost(p.duration))
            }
            try {
                p.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2.0f))
            } catch (_: Exception) {
            }
            if (!p.isPlaying) p.start()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun setSpeed(speed: Float) {
        try {
            val p = player ?: return
            if (isPrepared && p.isPlaying) {
                p.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2.0f))
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun currentPositionMs(): Int {
        return try {
            val p = player
            if (p != null && isPrepared) p.currentPosition else 0
        } catch (_: Exception) {
            0
        }
    }

    @Synchronized
    fun isPlaying(): Boolean {
        return try {
            val p = player
            p != null && isPrepared && p.isPlaying
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun stop() {
        stopInternal()
    }

    private fun stopInternal() {
        isPrepared = false
        val old = player
        player = null
        if (old != null) {
            try {
                old.setOnCompletionListener(null)
                old.setOnPreparedListener(null)
                old.setOnErrorListener(null)
                if (old.isPlaying) old.stop()
            } catch (_: Exception) {
            }
            try {
                old.release()
            } catch (_: Exception) {
            }
        }
    }
}

class MediaPlaybackService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YouTubeUZ::AudioWakeLock").apply {
            setReferenceCounted(false)
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(lockMode, "YouTubeUZ::WifiLock").apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                DubAudioHolder.stop()
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                DubAudioHolder.pause()
                return START_STICKY
            }
        }

        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "YouTube UZ — AI Dublyaj"
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "O'zbekcha dublyaj faol (ekran o'chiq)"

        if (wakeLock?.isHeld == false) wakeLock?.acquire(4 * 60 * 60 * 1000L)
        if (wifiLock?.isHeld == false) wifiLock?.acquire()

        val openIntent = Intent(this, MainActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MediaPlaybackService::class.java).apply { action = ACTION_STOP }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingOpen)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "To'xtatish", pendingStop)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        DubAudioHolder.stop()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "O'zbekcha Dublyaj Fon Audiosi",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "youtube_uz_dubbing_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "uz.aitarjimon.youtube.STOP"
        const val ACTION_PAUSE = "uz.aitarjimon.youtube.PAUSE"
        const val EXTRA_TITLE = "title"
        const val EXTRA_STATUS = "status"
    }
}
