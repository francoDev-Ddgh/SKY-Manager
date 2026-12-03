package com.github.manager

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import java.io.File

object AudioPlayerState {
    var playlist by mutableStateOf<List<File>>(emptyList())
    var currentIndex by mutableIntStateOf(0)
    var isPlaying by mutableStateOf(false)
    var currentPos by mutableIntStateOf(0)
    var duration by mutableIntStateOf(0)
    var isActive by mutableStateOf(false)

    val currentFile: File?
        get() = playlist.getOrNull(currentIndex)
}

class AudioService : Service() {

    private var mediaPlayer: MediaPlayer? = null
    private lateinit var mediaSession: MediaSession
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var progressJob: Job? = null

    companion object {
        const val CHANNEL_ID = "sky_audio_channel"
        const val NOTIF_ID = 1001
        const val ACTION_PLAY_PAUSE = "com.github.manager.AUDIO_PLAY_PAUSE"
        const val ACTION_NEXT = "com.github.manager.AUDIO_NEXT"
        const val ACTION_PREV = "com.github.manager.AUDIO_PREV"
        const val ACTION_STOP = "com.github.manager.AUDIO_STOP"
        const val ACTION_SEEK = "com.github.manager.AUDIO_SEEK"
        const val EXTRA_SEEK_POS = "seek_pos"

        fun startPlaylist(context: Context, files: List<File>, startIndex: Int) {
            AudioPlayerState.playlist = files
            AudioPlayerState.currentIndex = startIndex.coerceIn(0, (files.size - 1).coerceAtLeast(0))
            AudioPlayerState.isActive = true
            val intent = Intent(context, AudioService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun sendAction(context: Context, action: String, seekPos: Int = -1) {
            val intent = Intent(context, AudioService::class.java).apply {
                this.action = action
                if (seekPos >= 0) putExtra(EXTRA_SEEK_POS, seekPos)
            }
            context.startService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        mediaSession = MediaSession(this, "SkyAudioSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { togglePlayPause(true) }
                override fun onPause() { togglePlayPause(false) }
                override fun onSkipToNext() { playNext() }
                override fun onSkipToPrevious() { playPrevious() }
                override fun onSeekTo(pos: Long) { seekTo(pos.toInt()) }
                override fun onStop() { stopPlayback() }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause(!AudioPlayerState.isPlaying)
            ACTION_NEXT -> playNext()
            ACTION_PREV -> playPrevious()
            ACTION_STOP -> stopPlayback()
            ACTION_SEEK -> {
                val pos = intent.getIntExtra(EXTRA_SEEK_POS, 0)
                seekTo(pos)
            }
            else -> playCurrentTrack()
        }
        return START_NOT_STICKY
    }

    private fun playCurrentTrack() {
        val file = AudioPlayerState.currentFile ?: return stopPlayback()
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                AudioPlayerState.duration = duration.coerceAtLeast(0)
                AudioPlayerState.currentPos = 0
                setOnCompletionListener { playNext() }
                start()
            }
            AudioPlayerState.isPlaying = true
            AudioPlayerState.isActive = true
            startProgressUpdater()
            updateNotificationAndSession()
        } catch (e: Exception) {
            e.printStackTrace()
            AudioPlayerState.isPlaying = false
            updateNotificationAndSession()
        }
    }

    private fun togglePlayPause(play: Boolean) {
        val mp = mediaPlayer ?: return
        try {
            if (play && !mp.isPlaying) {
                mp.start()
                AudioPlayerState.isPlaying = true
                startProgressUpdater()
            } else if (!play && mp.isPlaying) {
                mp.pause()
                AudioPlayerState.isPlaying = false
                progressJob?.cancel()
            }
            updateNotificationAndSession()
        } catch (_: Exception) {}
    }

    private fun playNext() {
        val list = AudioPlayerState.playlist
        if (list.isEmpty()) return
        AudioPlayerState.currentIndex = (AudioPlayerState.currentIndex + 1) % list.size
        playCurrentTrack()
    }

    private fun playPrevious() {
        val list = AudioPlayerState.playlist
        if (list.isEmpty()) return
        AudioPlayerState.currentIndex = if (AudioPlayerState.currentIndex > 0) {
            AudioPlayerState.currentIndex - 1
        } else {
            list.size - 1
        }
        playCurrentTrack()
    }

    private fun seekTo(pos: Int) {
        try {
            mediaPlayer?.seekTo(pos)
            AudioPlayerState.currentPos = pos
            updateNotificationAndSession()
        } catch (_: Exception) {}
    }

    private fun stopPlayback() {
        progressJob?.cancel()
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
        AudioPlayerState.isPlaying = false
        AudioPlayerState.isActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startProgressUpdater() {
        progressJob?.cancel()
        progressJob = serviceScope.launch {
            while (AudioPlayerState.isPlaying) {
                try {
                    AudioPlayerState.currentPos = mediaPlayer?.currentPosition ?: 0
                } catch (_: Exception) {}
                delay(300)
            }
        }
    }

    private fun updateNotificationAndSession() {
        val title = AudioPlayerState.currentFile?.name ?: "Audio"
        val state = if (AudioPlayerState.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED

        mediaSession.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "SKY Manager")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, AudioPlayerState.duration.toLong())
                .build()
        )
        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
                )
                .setState(state, AudioPlayerState.currentPos.toLong(), 1f)
                .build()
        )

        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevPending = actionPendingIntent(ACTION_PREV, 1)
        val playPausePending = actionPendingIntent(ACTION_PLAY_PAUSE, 2)
        val nextPending = actionPendingIntent(ACTION_NEXT, 3)
        val stopPending = actionPendingIntent(ACTION_STOP, 4)

        val playPauseIcon = if (AudioPlayerState.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseLabel = if (AudioPlayerState.isPlaying) "Pausar" else "Reproducir"

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("SKY Manager • ${AudioPlayerState.currentIndex + 1}/${AudioPlayerState.playlist.size.coerceAtLeast(1)}")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openAppIntent)
            .setOngoing(AudioPlayerState.isPlaying)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "Anterior", prevPending).build())
            .addAction(Notification.Action.Builder(playPauseIcon, playPauseLabel, playPausePending).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "Siguiente", nextPending).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Cerrar", stopPending).build())
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun actionPendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, AudioService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this, reqCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Reproductor de Audio",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Controles de reproducción en segundo plano"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onDestroy() {
        progressJob?.cancel()
        serviceScope.cancel()
        mediaPlayer?.release()
        mediaSession.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}