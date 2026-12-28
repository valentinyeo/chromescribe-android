package org.crolab.chromescribe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Plays the queue with the screen off. [ListenState] changes only through
 * [dispatch] on the main thread; [render] then makes the player, focus, wake
 * lock and notification match it. Background threads only do I/O.
 */
class ListenService : Service() {

    inner class LocalBinder : Binder() {
        val service: ListenService get() = this@ListenService
    }

    private class Loaded(val id: String, val media: MediaPlayer) {
        var ready = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val fetching = HashSet<String>()
    private lateinit var io: ExecutorService
    private lateinit var cache: AudioCache
    private lateinit var heard: HeardStore
    private lateinit var session: MediaSession
    private lateinit var audio: AudioManager
    private lateinit var wake: PowerManager.WakeLock
    private var player: Loaded? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focused = false
    private var noisyRegistered = false
    private var foreground = false
    private var destroyed = false

    var state = ListenState()
        private set
    var listener: ((ListenState) -> Unit)? = null

    var speed = 1f
        private set

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                focused = true
                setVolume(1f)
                dispatch(ListenEvent.FocusGained)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> setVolume(0.2f)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focused = false
                dispatch(ListenEvent.FocusLost(transient = true))
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                focused = false
                dispatch(ListenEvent.FocusLost(transient = false))
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) dispatch(ListenEvent.Pause)
        }
    }

    override fun onCreate() {
        super.onCreate()
        io = Executors.newCachedThreadPool { r -> Thread(r, "chromescribe-listen").apply { isDaemon = true } }
        cache = AudioCache(File(cacheDir, "listen"))
        heard = HeardStore(File(filesDir, "listen"))
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "chromescribe:listen")
            .apply { setReferenceCounted(false) }
        speed = prefs().getFloat(PREF_SPEED, 1f).takeIf { it in SPEEDS } ?: 1f
        createChannel()
        session = MediaSession(this, "ChromeScribeListen").apply {
            @Suppress("DEPRECATION")
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = dispatch(ListenEvent.Play)
                override fun onPause() = dispatch(ListenEvent.Pause)
                override fun onSkipToNext() = dispatch(ListenEvent.Next)
                override fun onSkipToPrevious() = dispatch(ListenEvent.Previous)
                override fun onStop() = dispatch(ListenEvent.Stop)
                override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                    if (action == ACTION_CLOSE) dispatch(ListenEvent.Stop)
                }
            }, main)
        }
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_PREVIOUS -> dispatch(ListenEvent.Previous)
            ACTION_PLAY_PAUSE -> dispatch(ListenEvent.PlayPause)
            ACTION_NEXT -> dispatch(ListenEvent.Next)
            ACTION_CLOSE -> dispatch(ListenEvent.Stop)
        }
        if (isOver()) leaveForeground()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        listener = null
        main.removeCallbacksAndMessages(null)
        releasePlayer()
        letGo()
        watchHeadphones(false)
        abandonFocus()
        session.release()
        io.shutdownNow()
        super.onDestroy()
    }

    fun dispatch(event: ListenEvent) {
        val next = reduce(state, event)
        if (next == state) return
        state = next
        render()
        publish()
        listener?.invoke(state)
    }

    /** Fetch the list. No audio is requested until Play. */
    fun load() {
        if (state.awaitingList) return
        dispatch(ListenEvent.ListRequested)
        val app = applicationContext
        io.execute {
            val event = try {
                ListenEvent.ListLoaded(playable(Api.listTranscripts(app), heard.ids()))
            } catch (e: AuthRequiredException) {
                ListenEvent.ListFailed(FailReason.SIGNED_OUT)
            } catch (e: ApiException) {
                ListenEvent.ListFailed(FailReason.SERVER)
            } catch (e: IOException) {
                ListenEvent.ListFailed(FailReason.OFFLINE)
            } catch (e: Exception) {
                Log.e(TAG, "list failed", e)
                ListenEvent.ListFailed(FailReason.SERVER)
            }
            main.post { if (!destroyed) dispatch(event) }
        }
    }

    fun playPause() {
        if (state.current == null) load() else dispatch(ListenEvent.PlayPause)
    }

    fun cycleSpeed() {
        speed = nextSpeed(speed)
        prefs().edit().putFloat(PREF_SPEED, speed).apply()
        if (state.phase == Phase.Playing) applySpeed()
        publish()
        listener?.invoke(state)
    }

    private fun render() {
        val s = state
        val item = s.current
        if (player != null && player?.id != item?.id) releasePlayer()
        if (s.isActive) hold() else letGo()
        watchHeadphones(s.isActive || s.phase == Phase.Paused(transient = true))
        when (val phase = s.phase) {
            Phase.Loading -> if (item != null) load(item.id)
            Phase.Playing -> {
                start()
                s.next?.let { if (cache.cached(it.id) == null) fetch(it.id) }
            }
            is Phase.Paused -> {
                player?.takeIf { it.ready && it.media.isPlaying }?.media?.pause()
                if (!phase.transient) abandonFocus()
            }
            is Phase.Failed, Phase.Idle, Phase.Finished -> {
                releasePlayer()
                abandonFocus()
            }
        }
    }

    private fun load(id: String) {
        val loaded = player
        if (loaded != null && loaded.id == id) {
            if (loaded.ready) main.post { dispatch(ListenEvent.AudioReady(id)) }
            return
        }
        val file = cache.cached(id)
        if (file != null) prepare(id, file) else fetch(id)
    }

    private fun fetch(id: String) {
        if (!fetching.add(id)) return
        val app = applicationContext
        io.execute {
            val failure = try {
                cache.fetch(id) { Api.openSpeech(app, id) }
                null
            } catch (e: Exception) {
                Log.w(TAG, "audio for $id failed", e)
                failureOf(e)
            }
            main.post {
                fetching.remove(id)
                if (destroyed) return@post
                if (failure != null) dispatch(ListenEvent.LoadFailed(id, failure))
                else if (state.phase == Phase.Loading && state.current?.id == id) load(id)
            }
        }
    }

    private fun failureOf(e: Exception): FailReason = when (e) {
        is AudioException -> e.reason
        is ApiException -> FailReason.SERVER
        is IOException -> FailReason.OFFLINE
        else -> FailReason.SERVER
    }

    private fun prepare(id: String, file: File) {
        releasePlayer()
        val loaded = Loaded(id, MediaPlayer())
        player = loaded
        loaded.media.apply {
            setAudioAttributes(speechAttributes)
            setOnPreparedListener {
                if (player === loaded) {
                    loaded.ready = true
                    dispatch(ListenEvent.AudioReady(id))
                }
            }
            setOnCompletionListener {
                if (player === loaded && state.phase == Phase.Playing && state.current?.id == id) {
                    remember(id)
                    dispatch(ListenEvent.TrackEnded(id))
                }
            }
            setOnErrorListener { _, _, _ ->
                if (player === loaded) broken(id)
                true
            }
        }
        try {
            loaded.media.setDataSource(file.path)
            loaded.media.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "cannot open audio $id", e)
            main.post { if (player === loaded) broken(id) }
        }
    }

    private fun broken(id: String) {
        releasePlayer()
        cache.remove(id)
        dispatch(ListenEvent.LoadFailed(id, FailReason.PLAYBACK))
    }

    private fun remember(id: String) {
        try {
            heard.add(id)
        } catch (e: IOException) {
            Log.w(TAG, "cannot save heard id", e)
        }
    }

    private fun start() {
        val loaded = player?.takeIf { it.ready } ?: return
        setVolume(1f)
        loaded.media.start()
        applySpeed()
    }

    /** Setting playback params starts a paused MediaPlayer, so call only while playing. */
    private fun applySpeed() {
        val media = player?.takeIf { it.ready }?.media ?: return
        try {
            media.playbackParams = media.playbackParams.setSpeed(speed)
        } catch (e: Exception) {
            Log.w(TAG, "speed not supported", e)
        }
    }

    private fun setVolume(volume: Float) {
        player?.media?.setVolume(volume, volume)
    }

    private fun releasePlayer() {
        player?.media?.release()
        player = null
    }

    private fun hold() {
        wake.acquire(WAKE_LIMIT_MS)
        if (!focused) {
            focused = requestFocus()
            if (!focused) main.post { dispatch(ListenEvent.Pause) }
        }
    }

    private fun letGo() {
        if (wake.isHeld) wake.release()
    }

    /** Also while focus is borrowed, so unplugging then cannot resume on the speaker. */
    private fun watchHeadphones(on: Boolean) {
        if (on == noisyRegistered) return
        if (on) registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        else unregisterReceiver(noisyReceiver)
        noisyRegistered = on
    }

    private fun requestFocus(): Boolean {
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(speechAttributes)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(focusListener, main)
                .build()
                .also { focusRequest = it }
            audio.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focused = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audio.abandonAudioFocus(focusListener)
        }
    }

    private fun isOver(): Boolean =
        state.current == null || state.phase == Phase.Idle || state.phase == Phase.Finished

    private fun publish() {
        updateSession()
        if (state.isActive && !foreground) {
            val self = Intent(this, ListenService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(self) else startService(self)
            goForeground()
        } else if (foreground) {
            if (isOver()) leaveForeground() else goForeground()
        }
    }

    private fun goForeground() {
        val notification = notification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foreground = true
    }

    private fun leaveForeground() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    private fun updateSession() {
        val s = state
        val item = s.current
        val loaded = player?.takeIf { it.ready }
        val playback = when {
            isOver() -> PlaybackState.STATE_STOPPED
            s.phase == Phase.Loading -> PlaybackState.STATE_BUFFERING
            s.phase == Phase.Playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, item?.title.orEmpty())
                .putString(MediaMetadata.METADATA_KEY_ARTIST, item?.channel.orEmpty())
                .putString(MediaMetadata.METADATA_KEY_ALBUM, getString(R.string.app_name))
                .putLong(MediaMetadata.METADATA_KEY_DURATION, loaded?.media?.duration?.toLong() ?: -1L)
                .build()
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .addCustomAction(ACTION_CLOSE, getString(R.string.listen_close), R.drawable.ic_close)
                .setState(
                    playback,
                    loaded?.media?.currentPosition?.toLong() ?: 0L,
                    if (s.phase == Phase.Playing) speed else 0f,
                )
                .build()
        )
        session.isActive = !isOver()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL, getString(R.string.btn_listen), NotificationManager.IMPORTANCE_LOW)
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, ListenActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val playing = state.isActive
        return builder
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(state.current?.title ?: getString(R.string.app_name))
            .setContentText(state.current?.channel.orEmpty())
            .setSubText(listenStatus(this, state))
            .setContentIntent(open)
            .setDeleteIntent(command(ACTION_CLOSE))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(playing)
            .addAction(action(R.drawable.ic_previous, R.string.listen_previous, ACTION_PREVIOUS))
            .addAction(
                action(
                    if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                    if (playing) R.string.listen_pause else R.string.listen_play,
                    ACTION_PLAY_PAUSE,
                )
            )
            .addAction(action(R.drawable.ic_next, R.string.listen_next, ACTION_NEXT))
            .addAction(action(R.drawable.ic_close, R.string.listen_close, ACTION_CLOSE))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun action(icon: Int, label: Int, command: String): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(label), command(command)).build()

    private fun command(action: String): PendingIntent = PendingIntent.getService(
        this, 0, Intent(this, ListenService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun prefs() = getSharedPreferences("chromescribe", MODE_PRIVATE)

    private companion object {
        const val TAG = "listen"
        const val CHANNEL = "listen"
        const val NOTIFICATION_ID = 41
        const val PREF_SPEED = "listen_speed"
        const val WAKE_LIMIT_MS = 60L * 60 * 1000
        const val ACTION_PREVIOUS = "org.crolab.chromescribe.listen.PREVIOUS"
        const val ACTION_PLAY_PAUSE = "org.crolab.chromescribe.listen.PLAY_PAUSE"
        const val ACTION_NEXT = "org.crolab.chromescribe.listen.NEXT"
        const val ACTION_CLOSE = "org.crolab.chromescribe.listen.CLOSE"
    }
}

fun listenStatus(ctx: Context, s: ListenState): String = ctx.getString(
    when (val phase = s.phase) {
        Phase.Idle -> R.string.listen_idle
        Phase.Loading -> if (s.awaitingList) R.string.listen_loading_list else R.string.listen_preparing
        Phase.Playing -> R.string.listen_playing
        is Phase.Paused -> R.string.listen_paused
        Phase.Finished -> R.string.listen_caught_up
        is Phase.Failed -> when (phase.reason) {
            FailReason.SIGNED_OUT -> R.string.listen_signed_out
            FailReason.OFFLINE -> R.string.listen_offline
            FailReason.VOICE -> R.string.listen_voice_failed
            FailReason.PLAYBACK -> R.string.listen_playback_failed
            FailReason.SERVER, FailReason.UNAVAILABLE -> R.string.listen_server_error
        }
    }
)
