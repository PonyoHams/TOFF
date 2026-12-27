package com.amlouwu7.toff

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.VolumeProviderCompat
import androidx.media.session.MediaButtonReceiver
import com.amlouwu7.toff.audio.AudioOutputBackend
import com.amlouwu7.toff.audio.OutputMode
import com.amlouwu7.toff.audio.PcmFormat
import com.amlouwu7.toff.engine.PlaybackEngine
import com.amlouwu7.toff.library.LibraryRepository
import com.amlouwu7.toff.library.Track
import com.amlouwu7.toff.media.AccentPalette
import com.amlouwu7.toff.media.CoverArtManager

/**
 * Servicio de reproducción (Fase 1, sin root).
 *
 * Conserva del diseño anterior: foreground service con tipo mediaPlayback,
 * MediaSession con seekbar, notificación MediaStyle con acciones, carátula
 * embebida y WakeLock.
 *
 * Elimina: comandos MPD por socket 127.0.0.1:6600, pollLoop de MPD,
 * readpicture/albumart vía MPD y cleanupAlsaEngine (su + pkill mpd +
 * start audioserver). Ahora todo pasa por [PlaybackEngine] nativo.
 * WakeLock renombrado de "TOFF::AlsaPlaybackLock" a "TOFF::ToffPlayback".
 */
class ToffPlaybackService : Service() {

    companion object {
        const val ACTION_TOGGLE = "com.amlouwu7.toff.action.TOGGLE"
        const val ACTION_NEXT = "com.amlouwu7.toff.action.NEXT"
        const val ACTION_PREV = "com.amlouwu7.toff.action.PREV"
        const val ACTION_STOP = "com.amlouwu7.toff.action.STOP"
        const val ACTION_TOGGLE_SHUFFLE = "com.amlouwu7.toff.action.TOGGLE_SHUFFLE"
        const val ACTION_TOGGLE_BP = "com.amlouwu7.toff.action.TOGGLE_BP"
        const val ACTION_RESYNC_LIBRARY = "com.amlouwu7.toff.action.RESYNC_LIBRARY"
        const val ACTION_VOL_DOWN = "com.amlouwu7.toff.action.VOL_DOWN"
        const val ACTION_VOL_UP = "com.amlouwu7.toff.action.VOL_UP"
        const val ACTION_VOL_RESET = "com.amlouwu7.toff.action.VOL_RESET"

        private const val TAG = "ToffPlaybackService"
        private const val MEDIA_KEY_DEBOUNCE_MS = 250L

        /** Ventana (ms) durante la cual el usuario está ajustando activamente
         *  el volumen: se evitan refreshNotification(force=true) redundantes y
         *  setCurrentVolume() con valores obsoletos en ese lapso. */
        private const val USER_VOLUME_SETTLE_MS = 1500L
        private const val CUSTOM_ACTION_SHUFFLE = "com.amlouwu7.toff.custom.SHUFFLE"
        const val CUSTOM_ACTION_BP = "com.amlouwu7.toff.custom.BP"
    }

    private val channelId = "toff_playback"
    private val notifId = 1301
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var engine: PlaybackEngine
    private lateinit var repository: LibraryRepository
    private lateinit var coverManager: CoverArtManager
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var mediaSession: MediaSessionCompat

    private var cachedArt: Bitmap? = null

    /**
     * Icono grande de respaldo de la notificación multimedia: emblema blanco
     * sobre fondo negro ([R.drawable.ic_toff_launcher]). Se genera una sola
     * vez y se cachea para no rasterizar el vector en cada refresco.
     */
    private var fallbackLargeIcon: Bitmap? = null
    private var durationOverrideMs = 0L
    private var lastKey = ""
    private var lastMetaTrack: Track? = null
    private var lastStateStr = "stop"

    private val mediaKeyLock = Any()
    private var lastMediaKeyCode = KeyEvent.KEYCODE_UNKNOWN
    private var lastMediaKeyAt = 0L

    /**
     * VolumeProviderCompat que enruta el panel nativo de volumen de Android
     * (MediaSession) al volumen hardware del DAC cuando [BP] está ON y la
     * salida es USB Direct. Se adjunta/retira en updateMediaSession según el
     * modo activo.
     *
     * OJO: dentro del objeto NO se referencia la propiedad
     * dacVolumeProvider (estaría "must be initialized" al evaluarse su
     * propio initializer): el setCurrentVolume se invoca SIN calificar,
     * resuelto contra el propio objeto (método final heredado de
     * VolumeProviderCompat).
     *
     * NO se llama refreshNotification(force = true) por cada tick de
     * volumen: reconstruiría el MediaStyle completo y provocaría parpadeos;
     * setCurrentVolume(...) basta para sincronizar el slider del sistema.
     */
    private val dacVolumeProvider: VolumeProviderCompat = object : VolumeProviderCompat(
        VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE,
        100,
        100
    ) {
        override fun onSetVolumeTo(volume: Int) {
            markUserVolumeChange()
            engine.setHardwareVolume(volume)
            setCurrentVolume(engine.hardwareVolumePercent)
        }

        override fun onAdjustVolume(direction: Int) {
            // Manejo EXPLÍCITO de las direcciones de AudioManager: antes se
            // asumía "cualquier entero > 0 = +5%", lo que confundía
            // ADJUST_MUTE(-3)/ADJUST_UNMUTE(-2)/ADJUST_TOGGLE_MUTE(-4) con
            // bajar/subir el volumen.
            when (direction) {
                AudioManager.ADJUST_RAISE ->
                    engine.setHardwareVolume(engine.hardwareVolumePercent + 5)
                AudioManager.ADJUST_LOWER ->
                    engine.setHardwareVolume(engine.hardwareVolumePercent - 5)
                AudioManager.ADJUST_MUTE -> engine.setHardwareMuted(true)
                AudioManager.ADJUST_UNMUTE -> engine.setHardwareMuted(false)
                AudioManager.ADJUST_TOGGLE_MUTE -> engine.toggleHardwareMute()
                AudioManager.ADJUST_SAME -> { /* sin cambio: sólo re-sincroniza */ }
                else -> {
                    Log.w(TAG, "onAdjustVolume: dirección desconocida=$direction (se ignora)")
                    return
                }
            }
            markUserVolumeChange()
            setCurrentVolume(engine.hardwareVolumePercent)
        }
    }

    private var volumeProviderAttached = false

    /** elapsedRealtime del último cambio de volumen MANUAL (slider del
     *  sistema / teclas). Mientras esté "fresco" (<[USER_VOLUME_SETTLE_MS]),
     *  updateMediaSession() NO pisa dacVolumeProvider.setCurrentVolume() con
     *  un valor potencialmente viejo y el onStateChanged que dispara
     *  engine.setHardwareVolume no reconstruye la notificación con
     *  force=true (parpadeos en cada tick del slider). */
    private var lastUserVolumeChangeMs = 0L

    private fun markUserVolumeChange() {
        lastUserVolumeChangeMs = SystemClock.elapsedRealtime()
    }

    private fun userVolumeRecentlyChanged(): Boolean =
        SystemClock.elapsedRealtime() - lastUserVolumeChangeMs < USER_VOLUME_SETTLE_MS

    private val engineListener = object : PlaybackEngine.Listener {
        override fun onTrackStarted(track: Track, format: PcmFormat?, backend: AudioOutputBackend?) {
            // Already on main thread (engine dispatches there).
            durationOverrideMs = 0L
            cachedArt = null
            loadArtAsync(track)
            refreshNotification(force = true)
        }

        override fun onStateChanged(playing: Boolean) {
            // setHardwareVolume/setHardwareMuted también disparan
            // onStateChanged: mientras el usuario arrastra el slider, NO se
            // reconstruye la notificación con force=true en cada tick (la
            // clave no cambia; sólo evitaría parpadeos y trabajo inútil).
            refreshNotification(force = !userVolumeRecentlyChanged())
        }

        override fun onPosition(positionMs: Long, durationMs: Long) {
            refreshNotification(force = false)
        }

        override fun onQueueEnded() {
            refreshNotification(force = true)
        }

        override fun onError(message: String) {
            refreshNotification(force = true)
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): ToffPlaybackService = this@ToffPlaybackService
    }

    private val binder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TOFF::ToffPlayback").apply {
            setReferenceCounted(false)
            acquire()
        }

        repository = LibraryRepository(this)
        // Singleton compartido con MainActivity: una sola caché LRU de
        // Bitmaps en RAM (antes cada componente duplicaba los bitmaps).
        coverManager = CoverArtManager.getInstance(this)
        engine = PlaybackEngine(this)
        // [BP] Bit-Perfect: lee "bit_perfect_enabled" (default true) de
        // toff_prefs y lo aplica al motor recién creado. El toggle en runtime
        // lo hace engine.toggleBitPerfect(), que persiste el valor y reabre la
        // sesión conservando la posición.
        engine.setBitPerfectEnabled(
            getSharedPreferences("toff_prefs", Context.MODE_PRIVATE)
                .getBoolean("bit_perfect_enabled", true)
        )
        engine.addListener(engineListener)

        mediaSession = MediaSessionCompat(this, "TOFF").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent?): Boolean {
                    val keyEvent = extractKeyEvent(mediaButtonIntent)
                    Log.d(
                        TAG,
                        "onMediaButtonEvent action=${mediaButtonIntent?.action} " +
                            "key=${keyEvent?.keyCode} keyAction=${keyEvent?.action} " +
                            "repeat=${keyEvent?.repeatCount}"
                    )
                    if (keyEvent != null && isMediaControlKey(keyEvent.keyCode)) {
                        if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                            handleMediaKey(keyEvent.keyCode, "mediaSession")
                        }
                        // Consumir también ACTION_UP para evitar doble disparo.
                        return true
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }

                override fun onPlay() {
                    if (engine.state == PlaybackEngine.State.IDLE ||
                        engine.state == PlaybackEngine.State.STOPPED
                    ) {
                        resyncLibraryThenPlay()
                    } else {
                        engine.playPause()
                    }
                }

                override fun onPause() {
                    if (engine.state == PlaybackEngine.State.PLAYING) engine.playPause()
                }

                override fun onSkipToNext() = engine.next()

                override fun onSkipToPrevious() = engine.previous()

                override fun onStop() = engine.stopPlayback()

                override fun onSeekTo(pos: Long) {
                    val targetMs = pos.coerceAtLeast(0L)
                    engine.seekTo(targetMs)
                    // Posición optimista para el seekbar hasta que el engine confirme.
                    refreshNotification(force = false)
                }

                override fun onCustomAction(action: String?, extras: Bundle?) {
                    when (action) {
                        CUSTOM_ACTION_SHUFFLE -> {
                            engine.toggleShuffle()
                            refreshNotification(force = true)
                        }
                        CUSTOM_ACTION_BP -> {
                            engine.toggleBitPerfect()
                            refreshNotification(force = true)
                        }
                        else -> super.onCustomAction(action, extras)
                    }
                }
            })
            isActive = true
            MediaButtonReceiver.buildMediaButtonPendingIntent(
                this@ToffPlaybackService,
                PlaybackStateCompat.ACTION_PLAY_PAUSE
            )?.let { setMediaButtonReceiver(it) }
        }

        createChannel()
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else 0
        ServiceCompat.startForeground(
            this,
            notifId,
            buildNotification("TOFF", "Motor de reproducción nativo", "", "stop", null),
            fgType
        )
        Thread({ resyncLibrary() }, "ToffLibraryScan").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (::mediaSession.isInitialized && !mediaSession.isActive) {
            mediaSession.isActive = true
        }
        when (intent?.action) {
            Intent.ACTION_MEDIA_BUTTON -> {
                val keyEvent = MediaButtonReceiver.handleIntent(mediaSession, intent)
                Log.d(
                    TAG,
                    "onStartCommand ACTION_MEDIA_BUTTON key=${keyEvent?.keyCode} " +
                        "action=${keyEvent?.action} repeat=${keyEvent?.repeatCount}"
                )
                if (keyEvent != null && isMediaControlKey(keyEvent.keyCode) &&
                    keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0
                ) {
                    // handleIntent suele entregarlo ya por MediaSession; el
                    // debounce de handleMediaKey evita el doble disparo si no.
                    handleMediaKey(keyEvent.keyCode, "serviceIntent")
                }
            }
            ACTION_TOGGLE -> engine.playPause()
            ACTION_NEXT -> engine.next()
            ACTION_PREV -> engine.previous()
            ACTION_TOGGLE_SHUFFLE -> {
                engine.toggleShuffle()
                refreshNotification(force = true)
            }
            ACTION_TOGGLE_BP -> {
                engine.toggleBitPerfect()
                refreshNotification(force = true)
            }
            ACTION_STOP -> {
                engine.stopPlayback()
                stopSelf()
            }
            ACTION_RESYNC_LIBRARY -> resyncLibrary()
            ACTION_VOL_DOWN -> {
                markUserVolumeChange()
                engine.adjustHardwareVolume(-5)
                dacVolumeProvider.setCurrentVolume(engine.hardwareVolumePercent)
            }
            ACTION_VOL_UP -> {
                markUserVolumeChange()
                engine.adjustHardwareVolume(5)
                dacVolumeProvider.setCurrentVolume(engine.hardwareVolumePercent)
            }
            ACTION_VOL_RESET -> {
                markUserVolumeChange()
                engine.setHardwareVolume(50)
                dacVolumeProvider.setCurrentVolume(engine.hardwareVolumePercent)
            }
        }
        return START_NOT_STICKY
    }

    /** Punto de entrada para teclas multimedia capturadas por MainActivity. */
    fun handleMediaKeyEvent(keyCode: Int): Boolean = handleMediaKey(keyCode, "activity")

    @Suppress("DEPRECATION")
    private fun extractKeyEvent(intent: Intent?): KeyEvent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
    }

    private fun isMediaControlKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE -> true
        else -> false
    }

    private fun handleMediaKey(keyCode: Int, source: String): Boolean {
        if (!isMediaControlKey(keyCode)) return false
        val now = SystemClock.elapsedRealtime()
        synchronized(mediaKeyLock) {
            if (keyCode == lastMediaKeyCode && now - lastMediaKeyAt < MEDIA_KEY_DEBOUNCE_MS) {
                Log.d(
                    TAG,
                    "mediaKey debounce: key=$keyCode source=$source " +
                        "dt=${now - lastMediaKeyAt}ms"
                )
                return true
            }
            lastMediaKeyCode = keyCode
            lastMediaKeyAt = now
        }
        Log.d(
            TAG,
            "mediaKey: key=$keyCode source=$source state=${engine.state} " +
                "track=${engine.currentTrack?.title ?: "—"}"
        )
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> engine.next()
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> engine.previous()
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> engine.playPause()
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (engine.state != PlaybackEngine.State.PLAYING) engine.playPause()
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (engine.state == PlaybackEngine.State.PLAYING) engine.playPause()
            }
        }
        return true
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // --- API for bound clients (MainActivity) ---

    fun playbackEngine(): PlaybackEngine = engine

    /** Recarga la carátula de la pista actual (p. ej. tras un lote de carátulas). */
    fun refreshArtworkForCurrent() {
        val track = engine.currentTrack ?: return
        coverManager.invalidate(track)
        loadArtAsync(track, force = true)
    }

    fun playFrom(list: List<Track>, index: Int) {
        engine.setQueue(list)
        engine.playAt(index)
    }

    fun playPause() = engine.playPause()

    fun rescanLibrary() = resyncLibrary()

    // --- Internals ---

    private fun resyncLibraryThenPlay() {
        Thread {
            val list = repository.scanMediaStore()
            mainHandler.post {
                engine.setQueue(list)
                engine.playFirst()
            }
        }.start()
    }

    private fun resyncLibrary() {
        val list = repository.scanMediaStore()
        mainHandler.post {
            engine.setQueue(list)
            refreshNotification(force = true)
        }
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            channelId,
            "TOFF Reproducción Bit-Perfect",
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun effectiveDurationMs(): Long {
        val trackDur = engine.currentTrack?.durationMs ?: 0L
        return maxOf(trackDur, durationOverrideMs)
    }

    /** "24-bit / 96 kHz • Bit-Perfect" (o AudioTrack) para la notificación. */
    private fun audioBadge(): String {
        val src = engine.currentSourceFormat ?: engine.currentFormat
        val bits = src?.bitsPerSample ?: 0
        val rate = src?.sampleRate ?: 0
        val bitStr = if (bits > 0) "$bits-bit" else "—"
        val rateStr = when {
            rate <= 0 -> "— kHz"
            rate % 1000 == 0 -> "${rate / 1000} kHz"
            else -> String.format("%.1f", rate / 1000.0) + " kHz"
        }
        val modeStr = when (engine.activeBackend?.mode) {
            OutputMode.USB_BIT_PERFECT -> "Bit-Perfect"
            OutputMode.ANDROID14_BIT_PERFECT -> "Bit-Perfect"
            OutputMode.STANDARD -> "AudioTrack"
            null -> "—"
        }
        return "$bitStr / $rateStr • $modeStr"
    }

    private fun refreshNotification(force: Boolean) {
        val track = engine.currentTrack
        val stateStr = when (engine.state) {
            PlaybackEngine.State.PLAYING -> "play"
            PlaybackEngine.State.PAUSED -> "pause"
            else -> "stop"
        }
        lastStateStr = stateStr

        val baseTitle = track?.title?.takeIf { it.isNotBlank() }
            ?: track?.displayName?.substringBeforeLast('.')
            ?: "TOFF"
        val title = when (stateStr) {
            "play" -> baseTitle
            "pause" -> "$baseTitle (Pausa)"
            else -> if (track == null) "TOFF" else "TOFF Detenido"
        }
        val artist = track?.artist?.takeIf { it.isNotBlank() } ?: "TOFF"
        val album = track?.album.orEmpty()
        val badge = audioBadge()
        // Formato de la captura toff_4: "Artista • 24-bit / 96 kHz • Bit-Perfect".
        val sub = if (track == null) badge else "$artist • $badge"

        val durationMs = effectiveDurationMs()
        val elapsedMs = engine.positionMs

        // Sin tiempos en la clave: mientras no cambien estado/pista/shuffle/[BP],
        // NO se reconstruye la notificación (nm.notify) cada segundo.
        val key = buildString {
            append(stateStr).append('|')
            append(track?.uri).append('|')
            append(title).append('|')
            append(sub).append('|')
            append(durationMs).append('|')
            append(engine.shuffleEnabled).append('|')
            append(engine.bitPerfectEnabled)
        }
        // La metadata solo se regenera al cambiar de pista o cuando se fuerza
        // (play/pause, shuffle, arte…), nunca por el paso de los segundos.
        val metaChanged = force || track !== lastMetaTrack
        if (force || key != lastKey) {
            lastKey = key
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(
                notifId,
                buildNotification(title, sub, album, stateStr, cachedArt)
            )
        }
        updateMediaSession(
            title,
            artist,
            sub,
            album,
            stateStr,
            durationMs,
            elapsedMs,
            cachedArt,
            metaChanged
        )
    }

    private fun updateMediaSession(
        title: String,
        mediaArtist: String,
        sub: String,
        album: String,
        state: String,
        durationMs: Long,
        elapsedMs: Long,
        art: Bitmap?,
        refreshMeta: Boolean
    ) {
        val track = engine.currentTrack
        if (!mediaSession.isActive) mediaSession.isActive = true
        if (refreshMeta) {
            lastMetaTrack = track
            val mb = MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, mediaArtist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, sub)
            if (durationMs > 0L) {
                mb.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
            }
            if (art != null) {
                mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                mb.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, art)
            }
            mediaSession.setMetadata(mb.build())
        }

        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP or
            (if (durationMs > 0L) PlaybackStateCompat.ACTION_SEEK_TO else 0L)

        val pbState = when (state) {
            "play" -> PlaybackStateCompat.STATE_PLAYING
            "pause" -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_STOPPED
        }

        val safePos = if (durationMs > 0L) {
            elapsedMs.coerceIn(0L, durationMs)
        } else {
            PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN
        }
        val shuffleLabel = if (engine.shuffleEnabled) "Aleatorio: ON" else "Aleatorio"
        val shuffleIcon = if (engine.shuffleEnabled) {
            R.drawable.ic_shuffle_on
        } else {
            R.drawable.ic_shuffle_off
        }
        val shuffleAction = PlaybackStateCompat.CustomAction.Builder(
            CUSTOM_ACTION_SHUFFLE,
            shuffleLabel,
            shuffleIcon
        ).build()
        val bpOn = engine.bitPerfectEnabled
        val bpLabel = if (bpOn) "Bit-Perfect: ON" else "Bit-Perfect"
        val bpIcon = if (bpOn) R.drawable.ic_bp_on else R.drawable.ic_bp_off
        val bpAction = PlaybackStateCompat.CustomAction.Builder(
            CUSTOM_ACTION_BP,
            bpLabel,
            bpIcon
        ).build()
        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .addCustomAction(shuffleAction)
                .addCustomAction(bpAction)
                .setState(
                    pbState,
                    safePos,
                    if (state == "play") 1.0f else 0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
        )

        // [BP] + USB Direct: el panel nativo de volumen de Android enruta al
        // hardware del DAC (slider remoto de la sesión). En cualquier otro
        // modo vuelve al stream local del sistema.
        val wantRemoteVolume = engine.bitPerfectEnabled &&
            engine.activeBackend?.mode == OutputMode.USB_BIT_PERFECT
        if (wantRemoteVolume != volumeProviderAttached) {
            volumeProviderAttached = wantRemoteVolume
            try {
                if (wantRemoteVolume) {
                    dacVolumeProvider.setCurrentVolume(engine.hardwareVolumePercent)
                    mediaSession.setPlaybackToRemote(dacVolumeProvider)
                } else {
                    mediaSession.setPlaybackToLocal(AudioManager.STREAM_MUSIC)
                }
            } catch (t: Throwable) {
                Log.w(
                    TAG,
                    "setPlaybackTo${if (wantRemoteVolume) "Remote" else "Local"} falló " +
                        "(BP=${engine.bitPerfectEnabled} usb=${engine.activeBackend?.mode})",
                    t
                )
            }
        } else if (wantRemoteVolume && !userVolumeRecentlyChanged()) {
            // El slider del sistema sólo se resincroniza aquí cuando el
            // usuario NO está ajustando activamente: si lo estuviera, un
            // valor potencialmente viejo pisaría su gesto a mitad del arrastre.
            dacVolumeProvider.setCurrentVolume(engine.hardwareVolumePercent)
        }
    }

    private fun actionServiceIntent(action: String, req: Int): PendingIntent =
        PendingIntent.getService(
            this,
            req,
            Intent(this, ToffPlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(
        title: String,
        sub: String,
        album: String,
        state: String,
        art: Bitmap?
    ): Notification {
        val playing = (state == "play")
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val shuffleEnabled = engine.shuffleEnabled
        val shuffleIcon = if (shuffleEnabled) R.drawable.ic_shuffle_on else R.drawable.ic_shuffle_off
        val shuffleLabel = if (shuffleEnabled) "Aleatorio: ON" else "Aleatorio"
        val bpOn = engine.bitPerfectEnabled
        val bpIcon = if (bpOn) R.drawable.ic_bp_on else R.drawable.ic_bp_off
        val bpLabel = if (bpOn) "Bit-Perfect: ON" else "Bit-Perfect"
        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_toff_notif)
            .setContentTitle(title)
            .setContentText(sub)
            .setContentIntent(openIntent)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Anterior", actionServiceIntent(ACTION_PREV, 1))
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pausar" else "Reproducir",
                actionServiceIntent(ACTION_TOGGLE, 2)
            )
            .addAction(android.R.drawable.ic_media_next, "Siguiente", actionServiceIntent(ACTION_NEXT, 3))
            .addAction(shuffleIcon, shuffleLabel, actionServiceIntent(ACTION_TOGGLE_SHUFFLE, 5))
            // [BP] junto a anterior/play/siguiente/aleatorio. MediaStyle admite
            // 5 acciones: [BP] ocupa el hueco de "Cerrar" (STOP sigue
            // disponible desde la app y el servicio se detiene solo al
            // terminarse el proceso).
            .addAction(bpIcon, bpLabel, actionServiceIntent(ACTION_TOGGLE_BP, 6))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        if (art != null) {
            builder.setLargeIcon(art)
            builder.setColor(AccentPalette.fromBitmap(art).primary)
        } else {
            // Sin carátula: emblema TOFF (blanco sobre negro) como icono grande.
            fallbackLargeIconBitmap()?.let { builder.setLargeIcon(it) }
        }
        return builder.build()
    }

    /** Bitmap cacheado del drawable [R.drawable.ic_toff_launcher] (emblema blanco sobre fondo negro). */
    private fun fallbackLargeIconBitmap(): Bitmap? {
        fallbackLargeIcon?.let { return it }
        return try {
            val d = ContextCompat.getDrawable(this, R.drawable.ic_toff_launcher) ?: return null
            val size = (64 * resources.displayMetrics.density)
                .toInt().coerceIn(1, 512)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, size, size)
            d.draw(canvas)
            fallbackLargeIcon = bmp
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    private fun loadArtAsync(track: Track, force: Boolean = false) {
        if (force) cachedArt = null
        coverManager.load(track, force = force) { t, bmp ->
            if (engine.currentTrack?.uri == t.uri) {
                cachedArt = bmp
                if (t.durationMs > 0L) durationOverrideMs = t.durationMs
                refreshNotification(force = true)
            }
        }
    }

    /**
     * Presión de memoria del sistema: libera la caché LRU de carátulas
     * (compartida con MainActivity) para no crecer sin límite.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::coverManager.isInitialized) coverManager.trimMemory(level)
    }

    override fun onDestroy() {
        engine.removeListener(engineListener)
        engine.release()
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
