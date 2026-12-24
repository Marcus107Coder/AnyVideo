package com.example.nordplayer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** Keeps playback alive in the background and provides the system media controls. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    companion object {
        var player: Player? = null
            private set
        private var running: PlaybackService? = null

        // Always point the service at the newest screen's player
        fun attach(context: Context, p: Player) {
            player = p
            running?.bind(p)
            context.startService(Intent(context, PlaybackService::class.java))
        }

        fun shutdown() {
            running?.releaseSession()
            player = null
        }
    }

    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        player?.let { bind(it) } ?: stopSelf()
    }

    private fun bind(p: Player) {
        session?.let {
            it.player = p
            return
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaSession.Builder(this, p).setSessionActivity(open).build()
            .also { addSession(it) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Never let Android resurrect a zombie service after the user swipes the app away
        return START_NOT_STICKY
    }

    // Swiping the app away from Recents stops playback, disconnects active PC sessions, and removes notification
    override fun onTaskRemoved(rootIntent: Intent?) {
        player?.pause()
        PcBridgeClient(applicationContext).disconnectAllBlocking(350L)
        stopForeground(STOP_FOREGROUND_REMOVE)
        pauseAllPlayersAndStopSelf()
    }

    private fun releaseSession() {
        session?.let {
            removeSession(it)
            it.release()
        }
        session = null
    }

    override fun onDestroy() {
        releaseSession()
        running = null
        super.onDestroy()
    }
}
