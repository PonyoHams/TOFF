package com.amlouwu7.toff

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityManager
import androidx.appcompat.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.amlouwu7.toff.audio.AudioBackendSelector
import com.amlouwu7.toff.audio.AudioOutputDiagnostics
import com.amlouwu7.toff.audio.BitPerfectVolumeOverlay
import com.amlouwu7.toff.audio.PcmFormat
import com.amlouwu7.toff.audio.OutputMode
import com.amlouwu7.toff.audio.UsbDirectBackend
import com.amlouwu7.toff.engine.PlaybackEngine
import com.amlouwu7.toff.library.LibraryRepository
import com.amlouwu7.toff.library.MediaStoreAudioWriter
import com.amlouwu7.toff.library.Track
import com.amlouwu7.toff.media.AccentPalette
import com.amlouwu7.toff.media.CoverArtManager
import com.amlouwu7.toff.media.LyricsManager
import com.amlouwu7.toff.tidal.AuthOutcome
import com.amlouwu7.toff.tidal.TidalApiClient
import com.amlouwu7.toff.tidal.TidalAuthManager
import com.amlouwu7.toff.tidal.TidalDownloader
import com.amlouwu7.toff.tidal.TidalParsers

/**
 * UI nativa OLED Negro/Rojo (sin root, sin Python, 100 % Kotlin):
 *  - Tarjeta Now Playing (carátula real o placeholder terminal, título/artista/
 *    álbum, especificación de audio real y estado de cola).
 *  - Seekbar interactiva, botones terminal con corchetes ([Rnd] [Lop] [Let]
 *    [Sig] [/] y [BP] Bit-Perfect centrado), volumen hardware DAC en pasos de 5%.
 *  - Área inferior con Biblioteca / Letras sincronizadas / Siguientes / Filtro.
 *  - Utilidades no-root discretas en menú ≡: USB Direct, Info USB, ↻, 📁, TIDAL
 *    y descarga en lote de letras y carátulas.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val MAX_BATCH_LOG_LINES = 12
    }

    private enum class ContentMode { LIBRARY, LYRICS, UPCOMING }

    private var service: ToffPlaybackService? = null
    private var bound = false
    private var tracks: List<Track> = emptyList()
    private var filteredTracks: List<Track> = emptyList()
    private var scanning = false
    private var libraryInfo: String = ""
    private var libraryDetail: String = ""

    // --- Vistas principales ---
    private lateinit var tvScanStatus: TextView
    private lateinit var tvPlayState: TextView
    private lateinit var tvVolume: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvArtist: TextView
    private lateinit var tvAlbum: TextView
    private lateinit var tvAudioSpec: TextView
    private lateinit var tvCounts: TextView
    private lateinit var tvBrand: TextView
    private lateinit var ivBrandLogo: ImageView
    private lateinit var ivPlaceholderLogo: ImageView
    private lateinit var nowPlayingCard: View
    private lateinit var coverFrame: View
    private lateinit var tvPlaceholderOffline: TextView
    private lateinit var tvPlaceholderDots: TextView
    private lateinit var tvSearchLabel: TextView
    private lateinit var tvSearchClear: TextView
    private lateinit var coverImage: ImageView
    private lateinit var coverPlaceholder: View
    private lateinit var tvTimePos: TextView
    private lateinit var tvTimeDur: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlay: TextView
    private lateinit var btnShuffle: TextView
    private lateinit var btnLoop: TextView
    private lateinit var btnLyrics: TextView
    private lateinit var btnUpcoming: TextView
    private lateinit var btnSearch: TextView
    private lateinit var btnBitPerfect: TextView
    private lateinit var tvBatchLine: TextView

    // --- Controles de volumen hardware y modo bolsillo (fase 2) ---
    private lateinit var btnVolDown: TextView
    private lateinit var btnVolUp: TextView
    private lateinit var rowTerminalControls: View
    private lateinit var rowBitPerfectBar: View
    /** Micro-badge de ruta de audio (clicable → Info USB). */
    private lateinit var tvAudioBadge: TextView
    /** Botón ≡ del menú de utilidades (oculto en Modo Bolsillo). */
    private lateinit var btnMenu: View
    /** Modo "Solo Carátula / Bolsillo": oculta controles y menús (deja [BP]). */
    private var pocketMode = false
    // Estado de gestos unificados de coverFrame (tap/doble tap, swipe y long-press).
    private var coverDownTime = 0L
    private var coverDownX = 0f
    private var coverDownY = 0f
    private var lastCoverTapTime = 0L
    private var lastCoverTapX = 0f
    private var lastCoverTapY = 0f
    /** false cuando el movimiento superó el slop (ya no es tap/long-press). */
    private var coverGestureActive = false
    /** true cuando el long-press (Modo Bolsillo) ya se disparó. */
    private var coverLongPressFired = false
    private var coverLongPressRunnable: Runnable? = null
    // --- Temporizador [Zzz] ---
    private var sleepTimer: CountDownTimer? = null
    // --- Reconexión rápida del mismo DAC (< 10 s) tras desconexión ---
    private var lastDetachVid = -1
    private var lastDetachPid = -1
    private var lastDetachAt = 0L
    private var lastDetachWasPlaying = false

    // --- Vistas de contenido ---
    private lateinit var libraryView: View
    private lateinit var lyricsView: View
    private lateinit var upcomingView: View
    private lateinit var tvLibraryHeader: TextView
    private lateinit var tvLibraryCount: TextView
    private lateinit var searchRow: View
    private lateinit var etSearch: EditText
    private lateinit var listTracks: ListView
    private lateinit var lyricsScroll: ScrollView
    private lateinit var lyricsContainer: LinearLayout
    private lateinit var tvLyricsHeader: TextView
    private lateinit var tvLyricsEmpty: TextView
    private lateinit var tvUpcomingHeader: TextView
    private lateinit var listUpcoming: RecyclerView
    private lateinit var tvUpcomingEmpty: TextView

    // --- Descargas TIDAL (sección "Todas las descargas" + playlists) ---
    private lateinit var downloadsSection: View
    private lateinit var btnAllDownloads: TextView
    private lateinit var downloadsPlaylistsScroll: View
    private lateinit var downloadsPlaylistsRow: LinearLayout
    private val downloadedPlaylistsCache = ArrayList<LibraryRepository.DownloadedPlaylist>()

    /** Filtro activo por playlist descargada (nombres normalizados) o null. */
    private var downloadPlaylistFilter: Set<String>? = null
    private var downloadPlaylistTitle: String = ""

    // --- Modo Bolsillo (overlay estilo TIDAL con letras 3 líneas) ---
    private lateinit var pocketOverlay: View
    private lateinit var ivPocketCover: ImageView
    private lateinit var tvPocketTitle: TextView
    private lateinit var tvPocketArtist: TextView
    private lateinit var tvPocketLyricPrev: TextView
    private lateinit var tvPocketLyricCurr: TextView
    private lateinit var tvPocketLyricNext: TextView
    private lateinit var sbPocket: SeekBar
    private lateinit var tvPocketTimePos: TextView
    private lateinit var tvPocketTimeDur: TextView
    private lateinit var btnPocketShuffle: TextView
    private lateinit var btnPocketPrev: TextView
    private lateinit var btnPocketPlay: TextView
    private lateinit var btnPocketNext: TextView
    private lateinit var btnPocketLoop: TextView
    private lateinit var btnPocketBp: TextView
    private var isSeekingPocket = false

    // --- Barra de volumen BP in-app (fallback sin permiso de superposición) ---
    private var inAppVolBar: View? = null
    private var inAppVolBarHide: Runnable? = null

    private val trackAdapter = TrackAdapter()
    private val upcomingAdapter = UpcomingAdapter()

    /**
     * Drag & drop + swipe de la cola [Sig]:
     *  · Drag vertical (long-press o desde el handle ≡) → reordena vía
     *    [PlaybackEngine.moveUpcomingDisplayTo].
     *  · Swipe izquierda → removeQueueItem (fondo rojo sutil "Quitar").
     *  · Swipe derecha → insertNext (fondo currentPalette.primary "Siguiente").
     * La pista actual (queueIndex == currentIndex) queda bloqueada.
     */
    private val upcomingItemTouchHelper by lazy {
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        ) {
            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                val pos = viewHolder.bindingAdapterPosition
                val item = upcomingAdapter.items.getOrNull(pos)
                val eng = service?.playbackEngine()
                // La pista actual no se arrastra ni se desliza.
                if (item != null && eng != null && item.queueIndex == eng.currentIndex) {
                    return 0
                }
                return super.getMovementFlags(recyclerView, viewHolder)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from < 0 || to < 0 || from == to) return false
                if (upcomingDragFrom < 0) upcomingDragFrom = from
                upcomingDragTo = to
                upcomingAdapter.moveItem(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val pos = viewHolder.bindingAdapterPosition
                val item = upcomingAdapter.items.getOrNull(pos) ?: return
                val eng = service?.playbackEngine() ?: return
                if (item.queueIndex == eng.currentIndex) return
                when (direction) {
                    ItemTouchHelper.LEFT -> {
                        if (eng.removeQueueItem(item.queueIndex)) {
                            showBatchLine("Quitada de la cola: ${item.track.title}", 2000L)
                        } else {
                            showBatchLine("La pista actual no se puede quitar", 2000L)
                        }
                    }
                    ItemTouchHelper.RIGHT -> {
                        if (eng.insertNext(item.track)) {
                            showBatchLine(
                                "Reproducir a continuación: ${item.track.title}", 2000L
                            )
                        } else {
                            showBatchLine("Ya es la pista actual", 2000L)
                        }
                    }
                }
                updateUpcomingIfVisible()
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE) {
                    val itemView = viewHolder.itemView
                    val w = itemView.width.toFloat()
                    if (w > 0f) {
                        if (dX < 0f) {
                            // Swipe izquierda → Quitar (rojo sutil).
                            val areaLeft = itemView.right + dX
                            swipeBgPaint.color = 0xCC4A1518.toInt()
                            c.drawRect(
                                areaLeft, itemView.top.toFloat(),
                                itemView.right.toFloat(), itemView.bottom.toFloat(),
                                swipeBgPaint
                            )
                            drawSwipeLabel(
                                c, areaLeft, itemView.right.toFloat(),
                                itemView.top.toFloat(), itemView.bottom.toFloat(), "Quitar"
                            )
                        } else if (dX > 0f) {
                            // Swipe derecha → Siguiente (acento actual).
                            val areaRight = itemView.left + dX
                            swipeBgPaint.color = currentPalette.primary
                            c.drawRect(
                                itemView.left.toFloat(), itemView.top.toFloat(),
                                areaRight, itemView.bottom.toFloat(),
                                swipeBgPaint
                            )
                            drawSwipeLabel(
                                c, itemView.left.toFloat(), areaRight,
                                itemView.top.toFloat(), itemView.bottom.toFloat(), "Siguiente"
                            )
                        }
                    }
                }
                // super traslada la fila: el fondo queda en el área revelada.
                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                // Drag completado: comprometer el nuevo orden en el motor.
                val from = upcomingDragFrom
                val to = upcomingDragTo
                upcomingDragFrom = -1
                upcomingDragTo = -1
                if (from >= 0 && to >= 0 && from != to) {
                    val eng = service?.playbackEngine()
                    if (eng != null && !eng.moveUpcomingDisplayTo(from, to)) {
                        showBatchLine("No se puede mover ahí", 2000L)
                    }
                }
                // Recarga el orden real del motor (confirma o revierte el visual).
                updateUpcomingIfVisible()
            }
        })
    }

    // Posiciones del drag en curso (-1 = inactivo).
    private var upcomingDragFrom = -1
    private var upcomingDragTo = -1
    private val swipeBgPaint = Paint()
    private val swipeLabelPaint = Paint().apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }

    private var contentMode = ContentMode.LIBRARY
    private var searchActive = false
    private var searchQuery = ""
    private var isSeeking = false
    private var currentTrackKey = ""
    private var coverRequestKey = ""

    // --- Letras ---
    private lateinit var lyricsManager: LyricsManager
    private var currentLyrics: LyricsManager.Lyrics? = null
    private var lyricsForUri = ""
    private val lyricViews = ArrayList<TextView>()
    private var activeLyricIndex = -1
    private var currentLyricsOffsetMs: Long = 0

    // --- Carátulas ---
    private lateinit var coverManager: CoverArtManager

    // --- Paleta dinámica + animación de acento ---
    private var currentPalette: AccentPalette = AccentPalette.DEFAULT
    private var accentAnimator: ValueAnimator? = null
    private var accentAnimating = false
    private var animFrom: AccentPalette = AccentPalette.DEFAULT
    private var animTo: AccentPalette = AccentPalette.DEFAULT
    private var animProgress: Float = 1f
    private var animSoftness: Float = 0.30f
    private var lastPlaying = false
    private var nowCardBorderDrawable: SweepShapeDrawable? = null
    private var upcomingHeaderBgDrawable: SweepShapeDrawable? = null
    private var seekProgressFill: SweepShapeDrawable? = null
    private var seekSecondaryFill: SweepShapeDrawable? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var batchHideRunnable: Runnable? = null

    // --- TIDAL / preferencias ---
    private val prefs by lazy { getSharedPreferences("toff_prefs", Context.MODE_PRIVATE) }

    @Volatile
    private var tidalAuth: TidalAuthManager? = null

    @Volatile
    private var tidalApi: TidalApiClient? = null

    private val tidalMgrLock = Any()
    private var pendingTidalLogin: TidalAuthManager.PendingLogin? = null
    private val tidalQualityValues = listOf(
        TidalDownloader.Q_HIRESS, TidalDownloader.Q_LOSSLESS, TidalDownloader.Q_LOW
    )
    /** Enlace TIDAL recibido vía "Compartir → TOFF" (procesado al abrir ≡ → TIDAL). */
    private var sharedTidalLink: String? = null
    /**
     * Info de la playlist cuyo tracklist se está mostrando (título, creador,
     * nº de pistas y portada). Si se rellena, el lote "Descargar todas"
     * registra la playlist en downloaded_playlists.json con su portada; las
     * descargas sueltas NO crean entradas de playlist.
     */
    private var pendingPlaylistInfo: TidalApiClient.PlaylistInfo? = null
    private var tvTidalSession: TextView? = null
    private var tvTidalProgress: TextView? = null
    private var llTidalResults: LinearLayout? = null
    private var spTidalQuality: Spinner? = null
    private var tvTidalBatchSummary: TextView? = null
    private var pbTidalBatch: ProgressBar? = null
    private var tvTidalActiveHeader: TextView? = null
    private var llTidalActive: LinearLayout? = null

    /** Slot de vistas reutilizable por descarga activa simultánea (máx. 4). */
    private class TidalActiveSlot(
        val container: LinearLayout,
        val label: TextView,
        val bar: ProgressBar
    )

    private val tidalActiveSlots = ArrayList<TidalActiveSlot>()

    private val uiListener = object : PlaybackEngine.Listener {
        override fun onTrackStarted(track: Track, format: PcmFormat?, backend: com.amlouwu7.toff.audio.AudioOutputBackend?) {
            refreshStatus()
            handleTrackChanged(track)
        }

        override fun onStateChanged(playing: Boolean) {
            refreshStatus()
        }

        override fun onPosition(positionMs: Long, durationMs: Long) {
            updatePositionUi(positionMs, durationMs)
        }

        override fun onQueueEnded() {
            refreshStatus()
        }

        override fun onError(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? ToffPlaybackService.LocalBinder)?.getService()
            bound = service != null
            if (bound && service != null) {
                service!!.playbackEngine().addListener(uiListener)
                refreshStatus()
                val cur = service!!.playbackEngine().currentTrack
                if (cur != null) handleTrackChanged(cur)
                if (tracks.isEmpty() && hasAudioPermission()) scanLibrary()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (dev != null && hasAudioClass(dev)) {
                        runOnUiThread {
                            val eng = service?.playbackEngine()
                            if (eng != null) {
                                // 1) Restaura el perfil guardado de este VID:PID
                                //    (volumen seguro y [BP]). NO se sobrescribe el
                                //    perfil al conectar: el motor lo guarda sólo
                                //    cuando el usuario cambia volumen/[BP]
                                //    (persistProfileForConnectedDac).
                                val profile = eng.loadDacProfile(dev.vendorId, dev.productId)
                                if (profile != null) {
                                    eng.setHardwareVolume(profile.volumePercent)
                                    if (profile.bitPerfect != eng.bitPerfectEnabled) {
                                        eng.setBitPerfectEnabled(profile.bitPerfect)
                                    }
                                }
                                // 2) Reconexión rápida: mismo DAC en < 10 s y había
                                //    reproducción activa → ofrecer reanudar limpio.
                                val quickReconnect =
                                    dev.vendorId == lastDetachVid &&
                                    dev.productId == lastDetachPid &&
                                    lastDetachWasPlaying &&
                                    SystemClock.elapsedRealtime() - lastDetachAt < 10_000L
                                lastDetachVid = -1
                                lastDetachPid = -1
                                lastDetachWasPlaying = false
                                if (quickReconnect &&
                                    eng.currentTrack != null &&
                                    eng.state == PlaybackEngine.State.PAUSED
                                ) {
                                    offerCleanResume()
                                }
                            }
                            Toast.makeText(
                                this@MainActivity,
                                "DAC USB conectado — toca «USB Direct» si aún no tiene permiso",
                                Toast.LENGTH_LONG
                            ).show()
                            refreshStatus()
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    runOnUiThread {
                        // Pausa limpia inmediata sin enviar audio al altavoz del
                        // teléfono; recuerda el DAC para ofrecer reanudar si
                        // vuelve en < 10 s con reproducción activa.
                        service?.playbackEngine()?.let { eng ->
                            lastDetachWasPlaying =
                                eng.state == PlaybackEngine.State.PLAYING && eng.currentTrack != null
                            if (eng.state == PlaybackEngine.State.PLAYING) eng.playPause()
                        }
                        if (dev != null) {
                            lastDetachVid = dev.vendorId
                            lastDetachPid = dev.productId
                            lastDetachAt = SystemClock.elapsedRealtime()
                        }
                        refreshStatus()
                    }
                }
            }
        }
    }

    /** Ofrece reanudar la reproducción tras reconectar el mismo DAC en < 10 s. */
    private fun offerCleanResume() {
        showOledDialog(
            oledDialogBuilder()
                .setTitle("DAC reconectado")
                .setMessage("¿Reanudar la reproducción donde iba?")
                .setPositiveButton("Reanudar") { _, _ ->
                    val eng = service?.playbackEngine()
                    if (eng != null && eng.currentTrack != null) {
                        // Reapertura limpia: el writer cierra el backend USB viejo
                        // (muerto con el DAC) y reabre conservando la posición.
                        eng.reopenCurrentSession()
                        eng.playPause()
                    }
                    refreshStatus()
                }
                .setNegativeButton("Ahora no", null)
        )
    }

    private fun hasAudioClass(dev: UsbDevice): Boolean = try {
        (0 until dev.interfaceCount).any { i ->
            dev.getInterface(i)?.interfaceClass == UsbConstants.USB_CLASS_AUDIO
        }
    } catch (_: Throwable) {
        false
    }

    private val treePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri: Uri = result.data?.data ?: return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            prefs.edit().putString("saf_tree_uri", uri.toString()).apply()
            Toast.makeText(this, "Carpeta configurada (escaneo + descargas)", Toast.LENGTH_SHORT).show()
            scanSaFTree(uri)
        }
    }

    private val tidalImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val clientId = prefs.getString("tidal_client_id", TidalAuthManager.DEFAULT_CLIENT_ID)
            ?: TidalAuthManager.DEFAULT_CLIENT_ID
        Thread {
            val text = try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            } catch (_: Throwable) {
                null
            }
            val outcome = if (text != null) {
                tidalAuthMgr().importAuthJson(text, clientId)
            } else {
                AuthOutcome(null, "No se pudo leer el archivo seleccionado")
            }
            runOnUiThread {
                if (outcome.ok) {
                    Toast.makeText(this, "Sesión importada (auth.json)", Toast.LENGTH_SHORT).show()
                    tvTidalProgress?.text = ""
                    updateTidalSession()
                } else {
                    val reason = outcome.error ?: "error desconocido"
                    tvTidalProgress?.text = "Importar falló: $reason"
                    Toast.makeText(
                        this, "Importar falló: ${reason.take(140)}", Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_toff_native)

        lyricsManager = LyricsManager(this)
        // Singleton compartido con ToffPlaybackService: una sola caché LRU
        // de Bitmaps en RAM (antes cada componente duplicaba los bitmaps).
        coverManager = CoverArtManager.getInstance(this)
        // Progreso de las descargas TIDAL (servicio foreground dataSync).
        TidalDownloadService.progressListener = { snapshot -> renderTidalSnapshot(snapshot) }

        bindViews()
        applyAccentPalette(currentPalette)
        setupListeners()
        requestRuntimePermissions()
        startForegroundService(Intent(this, ToffPlaybackService::class.java))
        // Enlace TIDAL recibido en frío (Abrir con… / Compartir → TOFF).
        handleIncomingIntent(intent)
    }

    /**
     * Extrae un enlace TIDAL (track/playlist/álbum) de un intent SEND/VIEW y
     * lo deja pendiente para ≡ → TIDAL. Llamado desde onCreate (arranque en
     * frío) y onNewIntent (Activity ya viva).
     */
    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        val text = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.data?.toString()
            else -> null
        }
        if (text != null && isTidalLink(text)) {
            sharedTidalLink = text
            Toast.makeText(
                this, "Enlace TIDAL recibido — ábrelo en ≡ → TIDAL",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** ¿[text] contiene un enlace TIDAL de track, playlist o álbum? */
    private fun isTidalLink(text: String): Boolean =
        TidalParsers.extractTrackId(text) != null ||
            TidalParsers.extractPlaylistUuid(text) != null ||
            TidalParsers.extractAlbumId(text) != null

    private fun bindViews() {
        tvScanStatus = findViewById(R.id.tv_scan_status)
        tvPlayState = findViewById(R.id.tv_play_state)
        tvVolume = findViewById(R.id.tv_volume)
        btnMenu = findViewById(R.id.btn_menu)
        tvTitle = findViewById(R.id.tv_title)
        tvArtist = findViewById(R.id.tv_artist)
        tvAlbum = findViewById(R.id.tv_album)
        tvAudioSpec = findViewById(R.id.tv_audio_spec)
        tvCounts = findViewById(R.id.tv_counts)
        tvBrand = findViewById(R.id.tv_brand)
        ivBrandLogo = findViewById(R.id.iv_brand_logo)
        ivPlaceholderLogo = findViewById(R.id.iv_placeholder_logo)
        nowPlayingCard = findViewById(R.id.now_playing_card)
        coverFrame = findViewById(R.id.cover_frame)
        tvPlaceholderOffline = findViewById(R.id.tv_placeholder_offline)
        tvPlaceholderDots = findViewById(R.id.tv_placeholder_dots)
        tvSearchLabel = findViewById(R.id.tv_search_label)
        tvSearchClear = findViewById(R.id.tv_search_clear)
        coverImage = findViewById(R.id.cover_image)
        coverPlaceholder = findViewById(R.id.cover_placeholder)
        tvTimePos = findViewById(R.id.tv_time_pos)
        tvTimeDur = findViewById(R.id.tv_time_dur)
        seekBar = findViewById(R.id.seek_bar)
        btnPlay = findViewById(R.id.btn_play)
        btnShuffle = findViewById(R.id.btn_shuffle)
        btnLoop = findViewById(R.id.btn_loop)
        btnLyrics = findViewById(R.id.btn_lyrics)
        btnUpcoming = findViewById(R.id.btn_upcoming)
        btnSearch = findViewById(R.id.btn_search)
        btnBitPerfect = findViewById(R.id.btn_bit_perfect)
        tvBatchLine = findViewById(R.id.tv_batch_line)

        btnVolDown = findViewById(R.id.btn_vol_down)
        btnVolUp = findViewById(R.id.btn_vol_up)
        rowTerminalControls = findViewById(R.id.row_terminal_controls)
        rowBitPerfectBar = findViewById(R.id.row_bit_perfect_bar)
        tvAudioBadge = findViewById(R.id.tv_audio_spec)

        libraryView = findViewById(R.id.library_view)
        lyricsView = findViewById(R.id.lyrics_view)
        upcomingView = findViewById(R.id.upcoming_view)
        tvLibraryHeader = findViewById(R.id.tv_library_header)
        tvLibraryCount = findViewById(R.id.tv_library_count)
        searchRow = findViewById(R.id.search_row)
        etSearch = findViewById(R.id.et_search)
        listTracks = findViewById(R.id.list_tracks)
        lyricsScroll = findViewById(R.id.lyrics_scroll)
        lyricsContainer = findViewById(R.id.lyrics_container)
        tvLyricsHeader = findViewById(R.id.tv_lyrics_header)
        tvLyricsEmpty = findViewById(R.id.tv_lyrics_empty)
        tvUpcomingHeader = findViewById(R.id.tv_upcoming_header)
        listUpcoming = findViewById(R.id.list_upcoming)
        tvUpcomingEmpty = findViewById(R.id.tv_upcoming_empty)

        // --- Descargas TIDAL (sección superior de la biblioteca) ---
        downloadsSection = findViewById(R.id.downloads_section)
        btnAllDownloads = findViewById(R.id.btn_all_downloads)
        downloadsPlaylistsScroll = findViewById(R.id.downloads_playlists_scroll)
        downloadsPlaylistsRow = findViewById(R.id.downloads_playlists_row)

        // --- Modo Bolsillo (overlay estilo TIDAL) ---
        pocketOverlay = findViewById(R.id.pocket_overlay)
        ivPocketCover = findViewById(R.id.iv_pocket_cover)
        tvPocketTitle = findViewById(R.id.tv_pocket_title)
        tvPocketArtist = findViewById(R.id.tv_pocket_artist)
        tvPocketLyricPrev = findViewById(R.id.tv_pocket_lyric_prev)
        tvPocketLyricCurr = findViewById(R.id.tv_pocket_lyric_curr)
        tvPocketLyricNext = findViewById(R.id.tv_pocket_lyric_next)
        sbPocket = findViewById(R.id.sb_pocket)
        tvPocketTimePos = findViewById(R.id.tv_pocket_time_pos)
        tvPocketTimeDur = findViewById(R.id.tv_pocket_time_dur)
        btnPocketShuffle = findViewById(R.id.btn_pocket_shuffle)
        btnPocketPrev = findViewById(R.id.btn_pocket_prev)
        btnPocketPlay = findViewById(R.id.btn_pocket_play)
        btnPocketNext = findViewById(R.id.btn_pocket_next)
        btnPocketLoop = findViewById(R.id.btn_pocket_loop)
        btnPocketBp = findViewById(R.id.btn_pocket_bp)

        listTracks.adapter = trackAdapter
        listUpcoming.layoutManager = LinearLayoutManager(this)
        listUpcoming.adapter = upcomingAdapter
        upcomingItemTouchHelper.attachToRecyclerView(listUpcoming)
        setupDynamicSeekbar()
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btn_menu).setOnClickListener { showUtilitiesMenu() }
        findViewById<View>(R.id.btn_prev).setOnClickListener { service?.playbackEngine()?.previous() }
        btnPlay.setOnClickListener { service?.playPause() }
        findViewById<View>(R.id.btn_next).setOnClickListener { service?.playbackEngine()?.next() }
        findViewById<View>(R.id.btn_vol_down).setOnClickListener {
            service?.playbackEngine()?.adjustHardwareVolume(-5)
            refreshStatus()
        }
        findViewById<View>(R.id.btn_vol_up).setOnClickListener {
            service?.playbackEngine()?.adjustHardwareVolume(5)
            refreshStatus()
        }
        // Tocar el %/dB con [BP] ON → barra de volumen BP (u overlay opcional
        // si falta el permiso de superposición) + control fino del DAC.
        tvVolume.setOnClickListener {
            val eng = service?.playbackEngine()
            if (eng != null && eng.bitPerfectEnabled) {
                if (BitPerfectVolumeOverlay.canDrawOverlays(this)) {
                    showFineVolumeDialog()
                } else {
                    Toast.makeText(
                        this,
                        "Permite «Superposición» para la barra de volumen BP",
                        Toast.LENGTH_LONG
                    ).show()
                    requestOverlayPermission()
                }
            }
        }
        btnShuffle.setOnClickListener {
            service?.playbackEngine()?.toggleShuffle()
            refreshStatus()
        }
        btnLoop.setOnClickListener {
            service?.playbackEngine()?.cycleLoopMode()
            refreshStatus()
        }
        btnLyrics.setOnClickListener { toggleContent(ContentMode.LYRICS) }
        btnUpcoming.setOnClickListener { toggleContent(ContentMode.UPCOMING) }
        btnSearch.setOnClickListener { toggleSearch() }
        btnBitPerfect.setOnClickListener { toggleBitPerfectFromUi() }
        // Long-press en [BP] con [BP] ON → control fino de volumen hardware.
        btnBitPerfect.setOnLongClickListener {
            val eng = service?.playbackEngine()
            if (eng != null && eng.bitPerfectEnabled) {
                showFineVolumeDialog()
                true
            } else {
                // Con [BP] OFF el long-press no hace nada (y no dispara el click).
                true
            }
        }

    // Micro-badge de ruta de audio: clic abre el diálogo Info USB / diagnóstico.
    tvAudioBadge.setOnClickListener { onUsbInfoClicked() }

    // Gestos unificados sobre la carátula en UN solo OnTouchListener:
    //  doble toque = play/pausa, deslizar L/R = pista anterior/siguiente,
    //  deslizar arriba/abajo = ciclo Carátula → Letras → Cola y
    //  long-press = Modo Bolsillo. El long-press se detecta aquí con un
    //  Handler (ViewConfiguration.getLongPressTimeout) porque setOnLong-
    //  ClickListener nunca se dispara: este listener consume el ACTION_DOWN.
    //  Umbrales en px escalados por densidad (scaledTouchSlop); el long-press
    //  se cancela al mover, soltar o recibir ACTION_CANCEL.
    coverFrame.isClickable = true
    val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
    val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    val coverLongPress = Runnable {
        coverGestureActive = false
        coverLongPressFired = true
        togglePocketMode()
    }
    coverLongPressRunnable = coverLongPress
    coverFrame.setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                coverDownTime = SystemClock.uptimeMillis()
                coverDownX = event.x
                coverDownY = event.y
                coverGestureActive = true
                coverLongPressFired = false
                mainHandler.postDelayed(coverLongPress, longPressTimeout)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (coverGestureActive) {
                    val dx = event.x - coverDownX
                    val dy = event.y - coverDownY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        // Se movió más allá del slop: ya no es tap ni long-press.
                        mainHandler.removeCallbacks(coverLongPress)
                        coverGestureActive = false
                    }
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(coverLongPress)
                if (coverLongPressFired) {
                    coverLongPressFired = false
                    return@setOnTouchListener true
                }
                val upTime = SystemClock.uptimeMillis()
                val dx = event.x - coverDownX
                val dy = event.y - coverDownY
                val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                if (dist > touchSlop) {
                    // Swipe confirmado: horizontal = pista, vertical = contenido.
                    lastCoverTapTime = 0L
                    if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                        if (dx > 0f) service?.playbackEngine()?.next()
                        else service?.playbackEngine()?.previous()
                    } else {
                        cycleContent(dy > 0f)
                    }
                } else if (coverGestureActive && upTime - coverDownTime < 300L) {
                    // Tap corto: doble toque = play/pausa; simple = ancla.
                    if (upTime - lastCoverTapTime < 300L &&
                        kotlin.math.sqrt(
                            (event.x - lastCoverTapX) * (event.x - lastCoverTapX) +
                                (event.y - lastCoverTapY) * (event.y - lastCoverTapY)
                        ) < touchSlop * 2
                    ) {
                        service?.playPause()
                        lastCoverTapTime = 0L
                    } else {
                        lastCoverTapTime = upTime
                        lastCoverTapX = event.x
                        lastCoverTapY = event.y
                    }
                }
                coverGestureActive = false
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(coverLongPress)
                coverGestureActive = false
                true
            }
            else -> false
        }
    }

    listTracks.setOnItemClickListener { _, _, position, _ ->
            val tr = filteredTracks.getOrNull(position) ?: return@setOnItemClickListener
            service?.playFrom(tracks, tracks.indexOf(tr))
        }
        // Toque largo en una pista de los resultados [/]: opciones de cola.
        listTracks.setOnItemLongClickListener { _, _, position, _ ->
            val tr = filteredTracks.getOrNull(position) ?: return@setOnItemLongClickListener false
            showTrackQueueOptions(tr)
            true
        }
        // La cola [Sig] es ahora un RecyclerView: el tap reproduce la pista
        // (adapter) y el long-press/swipe/drag los gestiona ItemTouchHelper.

        // --- Descargas TIDAL: "Todas las descargas" ---
        btnAllDownloads.setOnClickListener { showAllDownloadsDialog() }

        // --- Modo Bolsillo: controles y salida por long-press ---
        btnPocketShuffle.setOnClickListener {
            service?.playbackEngine()?.toggleShuffle()
            refreshStatus()
        }
        btnPocketPrev.setOnClickListener { service?.playbackEngine()?.previous() }
        btnPocketPlay.setOnClickListener { service?.playPause() }
        btnPocketNext.setOnClickListener { service?.playbackEngine()?.next() }
        btnPocketLoop.setOnClickListener {
            service?.playbackEngine()?.cycleLoopMode()
            refreshStatus()
        }
        btnPocketBp.setOnClickListener { toggleBitPerfectFromUi() }
        btnPocketBp.setOnLongClickListener {
            if (pocketMode) togglePocketMode()
            true
        }
        ivPocketCover.setOnLongClickListener {
            if (pocketMode) togglePocketMode()
            true
        }
        sbPocket.max = 1000
        sbPocket.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val eng = service?.playbackEngine() ?: return
                val dur = eng.durationMs
                if (dur > 0) tvPocketTimePos.text = fmtTime(dur * progress / 1000L)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeekingPocket = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeekingPocket = false
                val eng = service?.playbackEngine() ?: return
                val dur = eng.durationMs
                val progress = sb?.progress ?: return
                if (dur > 0L) eng.seekTo(dur * progress / 1000L)
            }
        })
        findViewById<View>(R.id.tv_search_clear).setOnClickListener {
            etSearch.setText("")
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                updateFilteredTracks()
                updateButtonStates()
            }
        })
        etSearch.setOnEditorActionListener { _, _, _ ->
            hideKeyboard()
            true
        }

        seekBar.max = 1000
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val eng = service?.playbackEngine() ?: return
                val dur = eng.durationMs
                if (dur > 0) tvTimePos.text = fmtTime(dur * progress / 1000L)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeeking = false
                val eng = service?.playbackEngine() ?: return
                val dur = eng.durationMs
                val progress = sb?.progress ?: return
                if (dur > 0L) eng.seekTo(dur * progress / 1000L)
            }
        })
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, ToffPlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
        try {
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(usbReceiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Throwable) {
        }
        if (bound) {
            service?.playbackEngine()?.removeListener(uiListener)
            unbindService(connection)
            bound = false
            service = null
        }
    }

    /**
     * Presión de memoria del sistema: libera la caché LRU de carátulas
     * (compartida con ToffPlaybackService) para no crecer sin límite.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::coverManager.isInitialized) coverManager.trimMemory(level)
    }

    override fun onDestroy() {
        // El servicio de descargas sigue vivo si hay descargas activas; sólo
        // se despide el listener para no retener esta Activity.
        TidalDownloadService.progressListener = null
        // El temporizador [Zzz] muere con la Activity (evita pausas fantasma).
        sleepTimer?.cancel()
        sleepTimer = null
        disarmSleepTrackEnd()
        coverLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
        batchHideRunnable?.let { mainHandler.removeCallbacks(it) }
        // Barra de volumen BP in-app y overlay flotante (si hubiera).
        inAppVolBarHide?.let { mainHandler.removeCallbacks(it) }
        inAppVolBar = null
        inAppVolBarHide = null
        BitPerfectVolumeOverlay.hide()
        super.onDestroy()
    }

    /**
     * Teclas multimedia HID del DAC cuando la Activity está en primer plano.
     * Se delega al servicio para compartir el mismo debounce que MediaSession.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val svc = service
        if (svc != null && isMediaControlKey(keyCode)) {
            if (event == null || (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)) {
                Log.d(TAG, "onKeyDown media key=$keyCode")
                svc.handleMediaKeyEvent(keyCode)
            }
            return true
        }
        // [BP] ON: las teclas de volumen controlan el hardware del DAC
        // (sin super: la barra del sistema no debe pisar al DAC) y muestran
        // la barra flotante OLED con % y dB (auto-oculta a los 2.2 s).
        val eng = svc?.playbackEngine()
        if (eng != null && eng.bitPerfectEnabled &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event == null || event.action == KeyEvent.ACTION_DOWN) {
                eng.adjustHardwareVolume(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 5 else -5)
                showBpVolumeBar(eng.hardwareVolumePercent)
                refreshStatus()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (service != null && isMediaControlKey(keyCode)) {
            return true
        }
        // Consume el UP de las teclas de volumen interceptadas con [BP] ON.
        val eng = service?.playbackEngine()
        if (eng != null && eng.bitPerfectEnabled &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun isMediaControlKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE -> true
        else -> false
    }

    // ================= Utilidades / menú =================

    private fun showUtilitiesMenu() {
        val items = arrayOf(
            "USB Direct",
            "Info USB",
            "Estado de audio / diagnóstico",
            "↻ Reescanear biblioteca",
            "📁 Carpeta SAF",
            "TIDAL",
            "↓ Letras (lote)",
            "↓ Carátulas (lote)",
            "Animación de color",
            "Crossfade",
            "ReplayGain (sólo [BP] OFF)",
            "Temporizador [Zzz]",
            "Barra volumen BP (flotante)"
        )
        showOledDialog(
            oledDialogBuilder()
                .setTitle("Utilidades TOFF")
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> onUsbDirectClicked()
                        1 -> onUsbInfoClicked()
                        2 -> showAudioStatusDialog()
                        3 -> scanLibrary()
                        4 -> openFolderPicker()
                        5 -> showTidalDialog()
                        6 -> toggleBatchLyrics()
                        7 -> toggleBatchCovers()
                        8 -> showAccentAnimationDialog()
                        9 -> showCrossfadeDialog()
                        10 -> showReplayGainDialog()
                        11 -> showSleepTimerDialog()
                        12 -> onBpVolumeBarClicked()
                    }
                }
                .setNegativeButton("Cerrar", null)
        )
    }

    // ================= Cola editable y volumen fino =================

    /** Toque largo en resultados [/]: reproducir a continuación / añadir a la cola. */
    private fun showTrackQueueOptions(tr: Track) {
        val options = arrayOf("Reproducir a continuación", "Añadir a la cola")
        showOledDialog(
            oledDialogBuilder()
                .setTitle(tr.title.ifBlank { "Pista" })
                .setItems(options) { _, which ->
                    val eng = service?.playbackEngine() ?: return@setItems
                    val ok = if (which == 0) eng.insertNext(tr) else {
                        eng.addToQueue(tr)
                        true
                    }
                    showBatchLine(
                        if (!ok) "Ya es la pista actual"
                        else if (which == 0) "Reproducir a continuación: ${tr.title}"
                        else "Añadida a la cola: ${tr.title}",
                        2500L
                    )
                    if (contentMode == ContentMode.UPCOMING) updateUpcomingIfVisible()
                }
                .setNegativeButton("Cerrar", null)
        )
    }

    /**
     * Toggle [BP] compartido por el botón principal y el del Modo Bolsillo:
     * si hay DAC USB conectado SIN permiso, pide el permiso y al concederse
     * activa Bit-Perfect (o reabre la sesión en limpio) conservando la
     * posición; en otro caso hace el toggle normal del motor.
     */
    private fun toggleBitPerfectFromUi() {
        val eng = service?.playbackEngine() ?: return
        val mgr = getSystemService(Context.USB_SERVICE) as? UsbManager
        val dev = UsbDirectBackend.findAudioDevice(mgr)
        if (dev != null && UsbDirectBackend.nativeAvailable &&
            !UsbDirectBackend.hasPermission(mgr, dev)
        ) {
            UsbDirectBackend.requestPermission(this, dev) { granted ->
                runOnUiThread {
                    if (granted) {
                        if (!eng.bitPerfectEnabled) {
                            eng.setBitPerfectEnabled(true)
                        } else {
                            eng.reopenCurrentSession()
                        }
                        Toast.makeText(
                            this,
                            "Permiso USB concedido — Bit-Perfect activo",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(this, "Permiso USB denegado", Toast.LENGTH_SHORT).show()
                    }
                    refreshStatus()
                }
            }
        } else {
            val hadTrack = eng.currentTrack != null &&
                eng.state != PlaybackEngine.State.STOPPED &&
                eng.state != PlaybackEngine.State.IDLE
            val enabled = eng.toggleBitPerfect()
            val msg = when {
                enabled -> "Bit-Perfect: ON"
                hadTrack -> "Bit-Perfect: OFF — en pausa (Play para AudioTrack)"
                else -> "Bit-Perfect: OFF"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
    }

    // ================= Barra de volumen BP (flotante) =================

    /**
     * Pide el permiso opcional «Superposición» (SYSTEM_ALERT_WINDOW) para la
     * barra de volumen BP fuera de la app. No se fuerza nunca al inicio.
     */
    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            Toast.makeText(
                this, "No se pudo abrir los ajustes de superposición",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * Menú ≡ → "Barra volumen BP (flotante)": con [BP] ON y permiso de
     * superposición concedido, muestra la barra vertical lateral (auto-oculta
     * a los 2.5 s); si falta el permiso, lo pide.
     */
    private fun onBpVolumeBarClicked() {
        val eng = service?.playbackEngine()
        if (eng == null || !eng.bitPerfectEnabled) {
            showBatchLine("La barra BP requiere [BP] ON", 2500L)
            return
        }
        if (!BitPerfectVolumeOverlay.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Concede «Superposición» para la barra BP fuera de la app",
                Toast.LENGTH_LONG
            ).show()
            requestOverlayPermission()
            return
        }
        BitPerfectVolumeOverlay.show(
            context = applicationContext,
            initialPercent = eng.hardwareVolumePercent,
            accentColor = currentPalette.primary,
            durationMs = 2500L
        ) { pct ->
            service?.playbackEngine()?.setHardwareVolume(pct)
        }
    }

    /**
     * Barra flotante al pulsar las teclas de volumen con [BP] ON: usa el
     * overlay SYSTEM_ALERT_WINDOW si hay permiso (auto-oculta a los 2.2 s) y
     * si no, un fallback in-app equivalente.
     */
    private fun showBpVolumeBar(percent: Int) {
        if (BitPerfectVolumeOverlay.canDrawOverlays(this)) {
            BitPerfectVolumeOverlay.show(
                context = applicationContext,
                initialPercent = percent,
                accentColor = currentPalette.primary,
                durationMs = 2200L
            ) { pct ->
                service?.playbackEngine()?.setHardwareVolume(pct)
            }
        } else {
            showInAppVolumeBar(percent)
        }
    }

    /** Fallback in-app de la barra BP (sin permiso de superposición). */
    private fun showInAppVolumeBar(percent: Int) {
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        inAppVolBarHide?.let { mainHandler.removeCallbacks(it) }
        inAppVolBar?.let { content.removeView(it) }
        val v = percent.coerceIn(0, 100)
        val db = if (v >= 100) {
            "0.0 dB"
        } else {
            String.format("%.1f dB", 20.0 * kotlin.math.log10(v.coerceAtLeast(1) / 100.0))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(12f), dpInt(6f), dpInt(12f), dpInt(6f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(10f)
                setColor(0xF2000000.toInt())
                setStroke(dpInt(1f), currentPalette.primary)
            }
            addView(
                TextView(this@MainActivity).apply {
                    text = "Vol: $v% · $db"
                    typeface = Typeface.MONOSPACE
                    setTextSize(11f)
                    setTextColor(currentPalette.primary)
                }
            )
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        lp.bottomMargin = dpInt(56f)
        content.addView(bar, lp)
        inAppVolBar = bar
        val r = Runnable {
            content.removeView(bar)
            if (inAppVolBar === bar) inAppVolBar = null
        }
        inAppVolBarHide = r
        mainHandler.postDelayed(r, 2200L)
    }

    /**
     * Control fino de volumen hardware del DAC (pasos de 1 %): long-press en
     * [BP] o toque en el %/dB con [BP] ON. Muestra % y dB equivalentes
     * (20·log10(v/100); 100 % = 0 dB) y aplica en vivo.
     */
    private fun showFineVolumeDialog() {
        val eng = service?.playbackEngine() ?: return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(20f), dpInt(8f), dpInt(20f), dpInt(4f))
        }
        val tvLabel = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(12f)
            setTextColor(0xFFEEEEEE.toInt())
        }
        val sbVolume = SeekBar(this).apply {
            max = 100
            progress = eng.hardwareVolumePercent.coerceIn(0, 100)
            progressTintList = ColorStateList.valueOf(currentPalette.primary)
            thumbTintList = ColorStateList.valueOf(currentPalette.primary)
        }
        fun dbLabel(v: Int): String {
            if (v >= 100) return "0.0 dB"
            val db = 20.0 * kotlin.math.log10(v.coerceAtLeast(1) / 100.0)
            return String.format("%.1f dB", db)
        }
        fun updateLabel() {
            tvLabel.text = "Vol: ${sbVolume.progress}% · ${dbLabel(sbVolume.progress)}"
        }
        updateLabel()
        sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                updateLabel()
                if (fromUser) {
                    // setHardwareVolume aplica + persiste el perfil del DAC.
                    service?.playbackEngine()?.setHardwareVolume(progress)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        val tvNote = TextView(this).apply {
            text = "Ajuste fino 1 % (100 % = 0 dB bit-perfect). Se guarda en el " +
                "perfil del DAC (VID:PID)."
            typeface = Typeface.MONOSPACE
            setTextSize(10f)
            setTextColor(0xFF888888.toInt())
            setPadding(0, dpInt(6f), 0, 0)
        }
        root.addView(tvLabel)
        root.addView(sbVolume)
        root.addView(tvNote)
        showOledDialog(
            oledDialogBuilder()
                .setTitle("Volumen fino del DAC")
                .setView(root)
                .setPositiveButton("Cerrar", null)
        )
    }

    /** Toggle ReplayGain (menú ≡): sólo activo con [BP] OFF. */
    private fun showReplayGainDialog() {
        val eng = service?.playbackEngine()
        val enabled0 = eng?.replayGainEnabled ?: prefs.getBoolean("replay_gain_enabled", false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(20f), dpInt(8f), dpInt(20f), dpInt(4f))
        }
        val cbEnabled = CheckBox(this).apply {
            text = "Activar ReplayGain"
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEEEEEE.toInt())
            buttonTintList = ColorStateList.valueOf(currentPalette.primary)
            isChecked = enabled0
        }
        val tvNote = TextView(this).apply {
            text = "Sólo se aplica con [BP] OFF (ruta AudioTrack): normaliza la " +
                "sensación entre pistas usando los tags REPLAYGAIN_TRACK_GAIN / " +
                "REPLAYGAIN_ALBUM_GAIN del FLAC. Con [BP] ON se ignora por " +
                "completo para preservar el bit-perfect."
            typeface = Typeface.MONOSPACE
            setTextSize(10f)
            setTextColor(0xFF888888.toInt())
            setPadding(0, dpInt(6f), 0, 0)
        }
        val bpOn = eng?.bitPerfectEnabled == true
        if (bpOn) {
            val tvWarn = TextView(this).apply {
                text = "⚠ [BP] está ON: ReplayGain ignorado hasta que lo apagues."
                typeface = Typeface.MONOSPACE
                setTextSize(10f)
                setTextColor(currentPalette.primary)
            }
            root.addView(tvWarn)
        }
        root.addView(cbEnabled)
        root.addView(tvNote)
        cbEnabled.setOnCheckedChangeListener { _, checked ->
            service?.playbackEngine()?.setReplayGainEnabled(checked)
                ?: prefs.edit().putBoolean("replay_gain_enabled", checked).apply()
            showBatchLine(
                if (checked) "ReplayGain: ON (sólo con [BP] OFF)" else "ReplayGain: OFF",
                2500L
            )
        }
        showOledDialog(
            oledDialogBuilder()
                .setTitle("ReplayGain")
                .setView(root)
                .setPositiveButton("Cerrar", null)
        )
    }

    // ================= Paleta dinámica / animación de acento =================

    private fun dpPx(dp: Float): Float = dp * resources.displayMetrics.density
    private fun dpInt(dp: Float): Int = dpPx(dp).toInt().coerceAtLeast(1)

    private fun accentAnimEnabled(): Boolean =
        prefs.getBoolean("accent_anim_enabled", true)

    private fun accentAnimDurationMs(): Int =
        prefs.getInt("accent_anim_duration_ms", 600).coerceIn(0, 2000)

    private fun accentAnimSoftnessPercent(): Int =
        prefs.getInt("accent_anim_softness", 30).coerceIn(10, 80)

    private fun accentAnimSoftness(): Float = accentAnimSoftnessPercent() / 100f

    private fun localProgressFor(view: View, progress: Float, softness: Float): Float {
        if (view.width <= 0 || view.height <= 0) return progress.coerceIn(0f, 1f)
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val windowWidth = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val x = loc[0] + view.width / 2f
        val startNorm = (x / windowWidth).coerceIn(0f, 1f)
        val soft = softness.coerceAtLeast(0.01f)
        return ((progress * (1f + soft) - startNorm) / soft).coerceIn(0f, 1f)
    }

    private fun accentPrimaryFor(view: View): Int {
        if (!accentAnimating) return currentPalette.primary
        val t = localProgressFor(view, animProgress, animSoftness)
        return ColorUtils.blendARGB(animFrom.primary, animTo.primary, t)
    }

    private fun accentDimFor(view: View): Int {
        if (!accentAnimating) return currentPalette.dim
        val t = localProgressFor(view, animProgress, animSoftness)
        return ColorUtils.blendARGB(animFrom.dim, animTo.dim, t)
    }

    private fun accentSelectionFor(view: View): Int {
        if (!accentAnimating) return currentPalette.selectionBg
        val t = localProgressFor(view, animProgress, animSoftness)
        return ColorUtils.blendARGB(animFrom.selectionBg, animTo.selectionBg, t)
    }

    private fun buildSweepShader(
        view: View,
        fromColor: Int,
        toColor: Int,
        progress: Float,
        softness: Float
    ): LinearGradient? {
        val width = view.width
        if (width <= 0) return null
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val windowWidth = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val soft = softness.coerceIn(0.05f, 0.95f)
        val leftNorm = loc[0].toFloat() / windowWidth
        val widthNorm = (width.toFloat() / windowWidth).coerceAtLeast(0.0001f)

        fun colorAt(startNorm: Float): Int {
            val t = ((progress * (1f + soft) - startNorm) / soft).coerceIn(0f, 1f)
            return ColorUtils.blendARGB(fromColor, toColor, t)
        }

        val positions = ArrayList<Float>(4)
        val colors = ArrayList<Int>(4)
        fun addStop(pos: Float, color: Int) {
            val p = pos.coerceIn(0f, 1f)
            if (positions.isNotEmpty()) {
                val last = positions[positions.size - 1]
                if (p <= last + 0.0005f) {
                    if (kotlin.math.abs(p - last) <= 0.0005f) {
                        colors[colors.size - 1] = color
                    }
                    return
                }
            }
            positions.add(p)
            colors.add(color)
        }

        addStop(0f, colorAt(leftNorm))
        val newEdge = ((progress * (1f + soft) - soft) - leftNorm) / widthNorm
        val oldEdge = ((progress * (1f + soft)) - leftNorm) / widthNorm
        if (newEdge > 0f && newEdge < 1f) addStop(newEdge, toColor)
        if (oldEdge > 0f && oldEdge < 1f) addStop(oldEdge, fromColor)
        addStop(1f, colorAt(leftNorm + widthNorm))
        if (positions.size < 2) return null
        if (positions[positions.size - 1] < 1f &&
            1f - positions[positions.size - 1] <= 0.001f
        ) {
            positions[positions.size - 1] = 1f
        }
        return LinearGradient(
            0f, 0f, width.toFloat(), 0f,
            colors.toIntArray(), positions.toFloatArray(), Shader.TileMode.CLAMP
        )
    }

    private fun setSolidBackground(view: View, color: Int, radiusDp: Float = 0f) {
        val existing = view.background as? GradientDrawable
        val bg = existing?.mutate() as? GradientDrawable ?: GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
        }
        bg.cornerRadius = dpPx(radiusDp)
        bg.setColor(color)
        if (view.background !== bg) view.setBackground(bg)
    }

    private fun setRoundedStrokeBackground(
        view: View,
        fillColor: Int,
        strokeColor: Int,
        radiusDp: Float,
        strokeDp: Float = 1f
    ) {
        val existing = view.background as? GradientDrawable
        val bg = existing?.mutate() as? GradientDrawable ?: GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
        }
        bg.cornerRadius = dpPx(radiusDp)
        bg.setColor(fillColor)
        bg.setStroke(dpInt(strokeDp), strokeColor)
        if (view.background !== bg) view.setBackground(bg)
    }

    private fun setupDynamicSeekbar() {
        val track = SweepShapeDrawable(cornerRadius = dpPx(1f), fillColor = 0xFF2A2A2A.toInt())
        val progressFill = SweepShapeDrawable(
            cornerRadius = dpPx(1f), fillColor = currentPalette.primary
        )
        val secondaryFill = SweepShapeDrawable(
            cornerRadius = dpPx(1f), fillColor = currentPalette.dim
        )
        seekProgressFill = progressFill
        seekSecondaryFill = secondaryFill
        val secondaryClip = ClipDrawable(secondaryFill, Gravity.START, ClipDrawable.HORIZONTAL)
        val progressClip = ClipDrawable(progressFill, Gravity.START, ClipDrawable.HORIZONTAL)
        val layer = LayerDrawable(arrayOf<Drawable>(track, secondaryClip, progressClip))
        layer.setId(0, android.R.id.background)
        layer.setId(1, android.R.id.secondaryProgress)
        layer.setId(2, android.R.id.progress)
        for (i in 0 until 3) {
            layer.setLayerHeight(i, dpInt(2f))
            layer.setLayerGravity(i, Gravity.CENTER_VERTICAL)
        }
        seekBar.progressDrawable = layer
    }

    private fun applyToggleState(view: TextView, active: Boolean, primary: Int, selectionBg: Int) {
        if (active) {
            setSolidBackground(view, selectionBg, 3f)
            view.setTextColor(primary)
            view.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        } else {
            view.setBackgroundColor(Color.TRANSPARENT)
            view.setTextColor(0xFFEEEEEE.toInt())
            view.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
        }
    }

    private fun forEachToggle(action: (TextView, Boolean) -> Unit) {
        val eng = service?.playbackEngine()
        action(btnShuffle, eng?.shuffleEnabled == true)
        action(btnLoop, eng != null && eng.loopMode != PlaybackEngine.LoopMode.OFF)
        action(btnLyrics, contentMode == ContentMode.LYRICS)
        action(btnUpcoming, contentMode == ContentMode.UPCOMING)
        action(btnSearch, searchActive || searchQuery.isNotEmpty())
        action(btnBitPerfect, eng?.bitPerfectEnabled == true)
    }

    private fun updateButtonStates() {
        forEachToggle { view, active ->
            applyToggleState(
                view, active,
                accentPrimaryFor(view), accentSelectionFor(view)
            )
        }
    }

    private fun refreshActiveLyricPalette() {
        val lyr = currentLyrics ?: return
        if (lyr.status != LyricsManager.Status.READY || lyr.lines.isEmpty()) return
        if (lyr.mode != LyricsManager.Mode.SYNCED) return
        val idx = activeLyricIndex
        val view = lyricViews.getOrNull(idx) ?: return
        val line = lyr.lines.getOrNull(idx) ?: return
        view.setBackgroundColor(accentSelectionFor(view))
        view.text = styledLine("▸ ", accentPrimaryFor(view), line.text, 0xFFFFFFFF.toInt())
        view.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private fun applyAccentPalette(palette: AccentPalette) {
        val old = accentAnimator
        accentAnimator = null
        if (old != null) {
            try {
                old.cancel()
            } catch (_: Throwable) {
            }
        }
        accentAnimating = false
        currentPalette = palette
        animFrom = palette
        animTo = palette
        animProgress = 1f
        nowCardBorderDrawable = null
        upcomingHeaderBgDrawable = null

        tvBrand.setTextColor(palette.primary)
        ivBrandLogo.imageTintList = ColorStateList.valueOf(palette.primary)
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.BLACK)
            setStroke(dpInt(1f), palette.primary)
            cornerRadius = dpPx(10f)
        }
        nowPlayingCard.background = cardBg
        setRoundedStrokeBackground(coverFrame, Color.BLACK, palette.primary, 2f, 1f)
        setRoundedStrokeBackground(searchRow, Color.BLACK, palette.dim, 4f, 1f)
        tvPlaceholderOffline.setTextColor(palette.primary)
        tvPlaceholderDots.setTextColor(palette.primary)
        ivPlaceholderLogo.imageTintList = ColorStateList.valueOf(palette.primary)
        tvPlayState.setTextColor(if (lastPlaying) palette.primary else 0xFF888888.toInt())
        tvArtist.setTextColor(palette.primary)
        seekProgressFill?.setFillColor(palette.primary)
        seekSecondaryFill?.setFillColor(palette.dim)
        btnPlay.setTextColor(palette.primary)
        tvBatchLine.setTextColor(palette.primary)
        tvSearchLabel.setTextColor(palette.primary)
        tvSearchClear.setTextColor(palette.primary)
        tvLyricsHeader.paint.shader = null
        tvLyricsHeader.setTextColor(palette.primary)
        tvUpcomingHeader.paint.shader = null
        tvUpcomingHeader.setTextColor(palette.primary)
        setSolidBackground(tvUpcomingHeader, palette.selectionBg, 0f)
        tvLibraryHeader.paint.shader = null
        tvLibraryHeader.setTextColor(palette.primary)

        applyPocketBackground()
        updateButtonStates()
        refreshActiveLyricPalette()
        trackAdapter.notifyDataSetChanged()
        upcomingAdapter.notifyDataSetChanged()
    }

    private fun applyNowCardBorderSweep(
        fromColor: Int,
        toColor: Int,
        progress: Float,
        softness: Float
    ) {
        val border = nowCardBorderDrawable ?: SweepShapeDrawable(
            cornerRadius = dpPx(10f),
            fillColor = Color.BLACK,
            strokeWidth = dpPx(1f),
            strokeColor = fromColor
        ).also {
            nowCardBorderDrawable = it
            nowPlayingCard.background = it
        }
        val shader = buildSweepShader(nowPlayingCard, fromColor, toColor, progress, softness)
        if (shader != null) {
            border.setStrokeShader(shader)
        } else {
            border.setStrokeColor(
                ColorUtils.blendARGB(
                    fromColor, toColor, localProgressFor(nowPlayingCard, progress, softness)
                )
            )
        }
    }

    private fun applyTextSweep(
        view: TextView,
        fromColor: Int,
        toColor: Int,
        progress: Float,
        softness: Float
    ) {
        val shader = buildSweepShader(view, fromColor, toColor, progress, softness)
        if (shader != null) {
            view.paint.shader = shader
            view.invalidate()
        } else {
            view.paint.shader = null
            view.setTextColor(
                ColorUtils.blendARGB(
                    fromColor, toColor, localProgressFor(view, progress, softness)
                )
            )
        }
    }

    private fun applyUpcomingHeaderBgSweep(
        fromColor: Int,
        toColor: Int,
        progress: Float,
        softness: Float
    ) {
        val bg = upcomingHeaderBgDrawable ?: SweepShapeDrawable().also {
            upcomingHeaderBgDrawable = it
            tvUpcomingHeader.background = it
        }
        val shader = buildSweepShader(tvUpcomingHeader, fromColor, toColor, progress, softness)
        if (shader != null) {
            bg.setFillShader(shader)
        } else {
            bg.setFillColor(
                ColorUtils.blendARGB(
                    fromColor, toColor,
                    localProgressFor(tvUpcomingHeader, progress, softness)
                )
            )
        }
    }

    private fun applyAccentFrame(progress: Float) {
        animProgress = progress.coerceIn(0f, 1f)
        accentAnimating = true
        val p = animProgress
        val from = animFrom
        val to = animTo
        val soft = animSoftness

        tvBrand.setTextColor(accentPrimaryFor(tvBrand))
        ivBrandLogo.imageTintList = ColorStateList.valueOf(accentPrimaryFor(ivBrandLogo))
        tvPlaceholderOffline.setTextColor(accentPrimaryFor(tvPlaceholderOffline))
        tvPlaceholderDots.setTextColor(accentPrimaryFor(tvPlaceholderDots))
        ivPlaceholderLogo.imageTintList = ColorStateList.valueOf(accentPrimaryFor(ivPlaceholderLogo))
        tvPlayState.setTextColor(
            if (lastPlaying) accentPrimaryFor(tvPlayState) else 0xFF888888.toInt()
        )
        tvArtist.setTextColor(accentPrimaryFor(tvArtist))
        btnPlay.setTextColor(accentPrimaryFor(btnPlay))
        tvBatchLine.setTextColor(accentPrimaryFor(tvBatchLine))
        tvSearchLabel.setTextColor(accentPrimaryFor(tvSearchLabel))
        tvSearchClear.setTextColor(accentPrimaryFor(tvSearchClear))
        tvLyricsHeader.paint.shader = null
        tvLyricsHeader.setTextColor(accentPrimaryFor(tvLyricsHeader))

        setRoundedStrokeBackground(coverFrame, Color.BLACK, accentPrimaryFor(coverFrame), 2f, 1f)
        setRoundedStrokeBackground(searchRow, Color.BLACK, accentDimFor(searchRow), 4f, 1f)
        applyNowCardBorderSweep(from.primary, to.primary, p, soft)
        applyTextSweep(tvUpcomingHeader, from.primary, to.primary, p, soft)
        applyUpcomingHeaderBgSweep(from.selectionBg, to.selectionBg, p, soft)
        applyTextSweep(tvLibraryHeader, from.primary, to.primary, p, soft)

        val progressShader = buildSweepShader(seekBar, from.primary, to.primary, p, soft)
        if (progressShader != null) {
            seekProgressFill?.setFillShader(progressShader)
        } else {
            seekProgressFill?.setFillColor(accentPrimaryFor(seekBar))
        }
        val secondaryShader = buildSweepShader(seekBar, from.dim, to.dim, p, soft)
        if (secondaryShader != null) {
            seekSecondaryFill?.setFillShader(secondaryShader)
        } else {
            seekSecondaryFill?.setFillColor(accentDimFor(seekBar))
        }

        applyPocketBackground()
        updateButtonStates()
        refreshActiveLyricPalette()
        trackAdapter.notifyDataSetChanged()
        upcomingAdapter.notifyDataSetChanged()
    }

    private fun startAccentAnimation(
        from: AccentPalette,
        to: AccentPalette,
        finalPalette: AccentPalette,
        updateCurrent: Boolean,
        force: Boolean
    ) {
        val old = accentAnimator
        accentAnimator = null
        if (old != null) {
            try {
                old.cancel()
            } catch (_: Throwable) {
            }
        }
        if (updateCurrent) currentPalette = finalPalette
        val duration = accentAnimDurationMs()
        if (!force && (!accentAnimEnabled() || duration <= 0)) {
            applyAccentPalette(finalPalette)
            return
        }
        if (duration <= 0) {
            applyAccentPalette(finalPalette)
            return
        }
        animFrom = from
        animTo = to
        animSoftness = accentAnimSoftness()
        animProgress = 0f
        accentAnimating = true
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = duration.toLong()
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener { a ->
            if (accentAnimator === anim) {
                val value = (a.animatedValue as? Float) ?: 0f
                applyAccentFrame(value)
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (accentAnimator === anim) {
                    accentAnimator = null
                    applyAccentPalette(finalPalette)
                }
            }
        })
        accentAnimator = anim
        applyAccentFrame(0f)
        anim.start()
    }

    private fun lerpAccentPalette(
        from: AccentPalette,
        to: AccentPalette,
        progress: Float
    ): AccentPalette {
        val t = progress.coerceIn(0f, 1f)
        return AccentPalette(
            primary = ColorUtils.blendARGB(from.primary, to.primary, t),
            dim = ColorUtils.blendARGB(from.dim, to.dim, t),
            selectionBg = ColorUtils.blendARGB(from.selectionBg, to.selectionBg, t)
        )
    }

    private fun animateAccentTo(target: AccentPalette) {
        val running = accentAnimator?.isRunning == true
        val from = if (running) {
            lerpAccentPalette(animFrom, animTo, animProgress)
        } else {
            currentPalette
        }
        if (target == from && !running) {
            applyAccentPalette(target)
            return
        }
        if (!accentAnimEnabled() || accentAnimDurationMs() <= 0) {
            applyAccentPalette(target)
            return
        }
        startAccentAnimation(
            from = from,
            to = target,
            finalPalette = target,
            updateCurrent = true,
            force = false
        )
    }

    private fun previewAccentAnimation() {
        val actual = currentPalette
        if (accentAnimDurationMs() <= 0) return
        if (actual != AccentPalette.DEFAULT) {
            startAccentAnimation(
                from = AccentPalette.DEFAULT,
                to = actual,
                finalPalette = actual,
                updateCurrent = false,
                force = true
            )
        } else {
            val demo = AccentPalette(
                primary = 0xFF2F7DE1.toInt(),
                dim = 0xFF1A4A8A.toInt(),
                selectionBg = 0xFF0A1A30.toInt()
            )
            startAccentAnimation(
                from = AccentPalette.DEFAULT,
                to = demo,
                finalPalette = AccentPalette.DEFAULT,
                updateCurrent = false,
                force = true
            )
        }
    }

    // ================= Diálogos OLED =================

    private fun oledDialogBuilder(): AlertDialog.Builder =
        AlertDialog.Builder(this, R.style.Theme_TOFF_Dialog)

    private fun showOledDialog(builder: AlertDialog.Builder): AlertDialog {
        val dialog = builder.create()
        dialog.setOnShowListener {
            val strokePx = dpInt(1f)
            val window = dialog.window
            if (window != null) {
                val raw = window.decorView.background
                val gd = raw?.mutate() as? GradientDrawable
                if (gd != null) {
                    gd.setStroke(strokePx, currentPalette.primary)
                    if (window.decorView.background !== gd) {
                        window.setBackgroundDrawable(gd)
                    }
                    gd.invalidateSelf()
                } else {
                    val fallback = (ContextCompat.getDrawable(this, R.drawable.bg_dialog_oled)
                        ?.mutate() as? GradientDrawable) ?: GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dpPx(10f)
                        setColor(Color.BLACK)
                    }
                    fallback.setStroke(strokePx, currentPalette.primary)
                    window.setBackgroundDrawable(fallback)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(currentPalette.primary)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(currentPalette.primary)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(currentPalette.primary)
        }
        dialog.show()
        return dialog
    }

    private fun showAccentAnimationDialog() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(20f), dpInt(8f), dpInt(20f), dpInt(4f))
        }

        val cbEnabled = CheckBox(this).apply {
            text = "Activar animación de color"
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEEEEEE.toInt())
            buttonTintList = ColorStateList.valueOf(currentPalette.primary)
            isChecked = accentAnimEnabled()
        }

        val tvDuration = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(11f)
            setTextColor(0xFFCCCCCC.toInt())
        }
        val initialDuration = prefs.getInt("accent_anim_duration_ms", 600).coerceIn(150, 2000)
        val sbDuration = SeekBar(this).apply {
            max = 37 // 150..2000 ms en pasos de 50 ms
            progress = ((initialDuration - 150) / 50).coerceIn(0, 37)
            progressTintList = ColorStateList.valueOf(currentPalette.primary)
            thumbTintList = ColorStateList.valueOf(currentPalette.primary)
        }
        fun updateDurationLabel() {
            val ms = 150 + sbDuration.progress * 50
            tvDuration.text = "Duración del barrido: $ms ms"
        }
        updateDurationLabel()
        sbDuration.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateDurationLabel()
                if (fromUser) {
                    val ms = 150 + progress * 50
                    prefs.edit().putInt("accent_anim_duration_ms", ms).apply()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val tvSoftness = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(11f)
            setTextColor(0xFFCCCCCC.toInt())
        }
        val sbSoftness = SeekBar(this).apply {
            max = 70 // 10..80 %
            progress = (accentAnimSoftnessPercent() - 10).coerceIn(0, 70)
            progressTintList = ColorStateList.valueOf(currentPalette.primary)
            thumbTintList = ColorStateList.valueOf(currentPalette.primary)
        }
        fun updateSoftnessLabel() {
            tvSoftness.text = "Suavidad del degradado: ${10 + sbSoftness.progress}%"
        }
        updateSoftnessLabel()
        sbSoftness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSoftnessLabel()
                if (fromUser) {
                    prefs.edit().putInt("accent_anim_softness", 10 + progress).apply()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        cbEnabled.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("accent_anim_enabled", checked).apply()
        }

        val btnPreview = Button(this).apply {
            text = "Probar vista previa"
            typeface = Typeface.MONOSPACE
            isAllCaps = false
            setTextColor(currentPalette.primary)
            setBackgroundColor(currentPalette.selectionBg)
            setOnClickListener { previewAccentAnimation() }
        }

        root.addView(cbEnabled)
        root.addView(tvDuration)
        root.addView(sbDuration)
        root.addView(tvSoftness)
        root.addView(sbSoftness)
        root.addView(
            btnPreview,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpInt(10f) }
        )

        showOledDialog(
            oledDialogBuilder()
                .setTitle("Animación de color")
                .setView(root)
                .setPositiveButton("Cerrar", null)
        )
    }

    private fun showCrossfadeDialog() {
        val eng = service?.playbackEngine()
        val enabled0 = eng?.crossfadeEnabled ?: prefs.getBoolean("crossfade_enabled", false)
        val duration0 = (eng?.crossfadeDurationMs
            ?: prefs.getInt("crossfade_duration_ms", 3000)).coerceIn(1000, 12000)
        val allow0 = eng?.crossfadeAllowOnUsb
            ?: prefs.getBoolean("crossfade_allow_usb", false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(20f), dpInt(8f), dpInt(20f), dpInt(4f))
        }

        val cbEnabled = CheckBox(this).apply {
            text = "Activar crossfade entre pistas"
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEEEEEE.toInt())
            buttonTintList = ColorStateList.valueOf(currentPalette.primary)
            isChecked = enabled0
        }
        val tvDuration = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(11f)
            setTextColor(0xFFCCCCCC.toInt())
        }
        val sbDuration = SeekBar(this).apply {
            max = 12 // 0 s = desactivado; 1..12 s
            progress = (duration0 / 1000).coerceIn(1, 12)
            progressTintList = ColorStateList.valueOf(currentPalette.primary)
            thumbTintList = ColorStateList.valueOf(currentPalette.primary)
        }
        val cbAllowUsb = CheckBox(this).apply {
            text = "Permitir en USB Direct (desactiva bit-perfect)"
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEEEEEE.toInt())
            buttonTintList = ColorStateList.valueOf(currentPalette.primary)
            isChecked = allow0
        }
        val tvNote = TextView(this).apply {
            text = "Aviso: en USB Direct el crossfade aplica rampas de ganancia " +
                "al PCM y deja de ser bit-perfect. Desactivado por defecto para " +
                "preservar el motor USB bit-perfect."
            typeface = Typeface.MONOSPACE
            setTextSize(10f)
            setTextColor(0xFF888888.toInt())
            setPadding(0, 0, 0, dpInt(8f))
        }

        var suppress = false
        fun updateDurationLabel() {
            val sec = sbDuration.progress
            tvDuration.text = if (sec <= 0) {
                "Duración: 0 s (desactivado)"
            } else {
                "Duración: $sec s"
            }
        }
        fun applyCrossfadeFromUi() {
            if (suppress) return
            val sec = sbDuration.progress
            if (sec <= 0 && cbEnabled.isChecked) {
                suppress = true
                cbEnabled.isChecked = false
                suppress = false
            }
            val enabled = cbEnabled.isChecked && sec > 0
            val durationMs = if (sec <= 0) 1000 else (sec * 1000).coerceIn(1000, 12000)
            val allowUsb = cbAllowUsb.isChecked
            val engineNow = service?.playbackEngine()
            if (engineNow != null) {
                engineNow.setCrossfade(enabled, durationMs, allowUsb)
            } else {
                prefs.edit()
                    .putBoolean("crossfade_enabled", enabled)
                    .putInt("crossfade_duration_ms", durationMs)
                    .putBoolean("crossfade_allow_usb", allowUsb)
                    .apply()
            }
        }
        updateDurationLabel()

        sbDuration.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppress) return
                updateDurationLabel()
                if (fromUser) applyCrossfadeFromUi()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        cbEnabled.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            if (checked && sbDuration.progress == 0) {
                suppress = true
                sbDuration.progress = 1
                suppress = false
                updateDurationLabel()
            }
            applyCrossfadeFromUi()
        }
        cbAllowUsb.setOnCheckedChangeListener { _, _ -> applyCrossfadeFromUi() }

        root.addView(cbEnabled)
        root.addView(tvDuration)
        root.addView(sbDuration)
        root.addView(cbAllowUsb)
        root.addView(tvNote)

        showOledDialog(
            oledDialogBuilder()
                .setTitle("Crossfade")
                .setView(root)
                .setPositiveButton("Guardar") { _, _ -> applyCrossfadeFromUi() }
                .setNegativeButton("Cerrar", null)
        )
    }

    private fun showSleepTimerDialog() {
        // Abrir el diálogo NO cancela el temporizador activo: sólo se cancela
        // al elegir una opción nueva o "Cancelar temporizador".
        val options = arrayOf("15 m", "30 m", "60 m", "Fin de pista", "Cancelar temporizador")
        showOledDialog(
            oledDialogBuilder()
                .setTitle("Apagado [Zzz]")
                .setItems(options) { _, which ->
                    when (which) {
                        0, 1, 2 -> {
                            val mins = (which + 1) * 15
                            startSleepTimer(mins.toLong() * 60 * 1000)
                        }
                        3 -> startSleepTimerAtTrackEnd()
                        4 -> cancelSleepTimer("Temporizador [Zzz] cancelado")
                    }
                }
                .setNegativeButton("Cerrar", null)
        )
    }

    private fun startSleepTimer(ms: Long) {
        sleepTimer?.cancel()
        disarmSleepTrackEnd()
        val label = if (ms < 60_000L) {
            "Temporizador [Zzz]: ${ms / 1000} s"
        } else {
            "Temporizador [Zzz]: ${ms / 60_000} min"
        }
        showBatchLine(label, null)
        sleepTimer = object : CountDownTimer(ms, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                // Sin spam en tvBatchLine cada segundo: sólo refresca al
                // cambiar el minuto o en la cuenta atrás final (<= 10 s).
                val sec = millisUntilFinished / 1000
                if (sec % 60 == 0L || sec <= 10L) {
                    showBatchLine(
                        if (sec <= 10L) "Apagado en $sec s" else "Apagado en ${sec / 60} min",
                        null
                    )
                }
            }
            override fun onFinish() {
                sleepTimer = null
                showBatchLine("Apagado: pausa", 3000L)
                // Fade-out suave antes de pausar: software con [BP] OFF,
                // rampa de volumen hardware con [BP] ON + USB Direct (el PCM
                // bit-perfect nunca se toca).
                service?.playbackEngine()?.sleepFadeOutAndPause()
            }
        }.start()
    }

    /** "[Zzz] Fin de pista": el motor pausa en el fin REAL de la pista. */
    private fun startSleepTimerAtTrackEnd() {
        val eng = service?.playbackEngine()
        if (eng == null || eng.currentTrack == null) {
            Toast.makeText(this, "Sin pista reproduciéndose", Toast.LENGTH_SHORT).show()
            return
        }
        sleepTimer?.cancel()
        sleepTimer = null
        eng.setSleepPauseAtTrackEnd(true)
        showBatchLine("Temporizador [Zzz]: pausa al final de la pista", null)
    }

    private fun cancelSleepTimer(message: String) {
        sleepTimer?.cancel()
        sleepTimer = null
        disarmSleepTrackEnd()
        showBatchLine(message, 3000L)
    }

    private fun disarmSleepTrackEnd() {
        service?.playbackEngine()?.setSleepPauseAtTrackEnd(false)
    }

    private fun showAudioStatusDialog() {
        val svc = service
        if (svc == null) {
            Toast.makeText(this, "Servicio aún no conectado", Toast.LENGTH_SHORT).show()
            return
        }
        val dump = buildAudioStatusText(svc.playbackEngine())
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = dump
            typeface = Typeface.MONOSPACE
            setTextSize(11f)
            setTextColor(0xFFEEEEEE.toInt())
            setPadding(24, 24, 24, 24)
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        showOledDialog(
            oledDialogBuilder()
                .setTitle("Estado de audio")
                .setView(scroll)
                .setPositiveButton("Cerrar", null)
        )
    }

    private fun buildAudioStatusText(eng: PlaybackEngine): String {
        val track = eng.currentTrack
        val fmt = eng.currentFormat
        val src = eng.currentSourceFormat
        val backend = eng.activeBackend
        val sb = StringBuilder()
        sb.append("Estado: ").append(eng.state.name).append('\n')
        sb.append("Pista: ").append(track?.let { "${it.title} — ${it.artist}" } ?: "Sin pista").append('\n')
        sb.append("Álbum: ").append(track?.album?.ifBlank { "—" } ?: "—").append('\n')
        val formatoLine = if (src != null) {
            val pcmBits = fmt?.bitsPerSample ?: 0
            val trunc = if (pcmBits in 1 until src.bitsPerSample) " [truncado por codec]" else ""
            "Fuente: ${src.describe()} | PCM: ${fmt?.describe() ?: "—"}$trunc"
        } else {
            "PCM: ${fmt?.describe() ?: "—"}"
        }
        sb.append(formatoLine).append('\n')
        val salida = if (backend != null) {
            val base = AudioBackendSelector.modeLabel(backend.mode) + " — " + backend.detail
            if (backend.mode != OutputMode.USB_BIT_PERFECT) {
                val bp = AudioOutputDiagnostics.bitPerfectReport
                if (!bp.isNullOrBlank()) "$base | nota: $bp" else base
            } else base
        } else "—"
        sb.append("Salida: ").append(salida).append('\n')
        val diag = backend?.diagnostics()
        if (!diag.isNullOrBlank()) sb.append("Diag: ").append(diag).append('\n')
        sb.append("Posición: ").append(fmtTime(eng.positionMs)).append(" / ")
            .append(fmtTime(eng.durationMs)).append('\n')
        sb.append("Volumen HW: ").append(eng.hardwareVolumePercent).append("%\n")
        val loop = when (eng.loopMode) {
            PlaybackEngine.LoopMode.OFF -> "OFF"
            PlaybackEngine.LoopMode.ALL -> "ALL"
            PlaybackEngine.LoopMode.ONE -> "ONE"
        }
        sb.append("Cola: ").append(eng.queueSize())
            .append(" pistas | Rnd:").append(if (eng.shuffleEnabled) "ON" else "OFF")
            .append(" Loop:").append(loop).append('\n')
        if (libraryDetail.isNotBlank()) sb.append(libraryDetail).append('\n')
        return sb.toString()
    }

    // ================= USB Direct =================

    private fun onUsbDirectClicked() {
        val mgr = getSystemService(Context.USB_SERVICE) as? UsbManager
        val dev = UsbDirectBackend.findAudioDevice(mgr)
        if (dev == null) {
            Toast.makeText(this, "No hay DAC USB de audio conectado", Toast.LENGTH_SHORT).show()
            return
        }
        if (!UsbDirectBackend.nativeAvailable) {
            Toast.makeText(this, "Librería nativa USB no disponible (build sin NDK)", Toast.LENGTH_LONG).show()
            return
        }
        if (UsbDirectBackend.hasPermission(mgr, dev)) {
            Toast.makeText(
                this,
                "USB Direct listo — se usará automáticamente al reproducir FLAC (Bit-Perfect)",
                Toast.LENGTH_LONG
            ).show()
            refreshStatus()
        } else {
            UsbDirectBackend.requestPermission(this, dev) { granted ->
                runOnUiThread {
                    if (granted) {
                        Toast.makeText(
                            this,
                            "Permiso USB concedido — USB Direct activo para FLAC",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshStatus()
                    } else {
                        Toast.makeText(this, "Permiso USB denegado", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun onUsbInfoClicked() {
        val active = service?.playbackEngine()?.activeBackend
        val dump = if (active is UsbDirectBackend) {
            active.infoDump()
        } else {
            try {
                UsbDirectBackend(this).infoDump()
            } catch (_: Throwable) {
                "No se pudo leer la información USB"
            }
        }
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = dump
            typeface = Typeface.MONOSPACE
            setTextSize(11f)
            setTextColor(0xFFEEEEEE.toInt())
            setPadding(24, 24, 24, 24)
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        showOledDialog(
            oledDialogBuilder()
                .setTitle("Info USB")
                .setView(scroll)
                .setPositiveButton("Copiar") { _, _ ->
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("usb_info", dump))
                        Toast.makeText(this, "Copiado al portapapeles", Toast.LENGTH_SHORT).show()
                    } catch (_: Throwable) {
                        Toast.makeText(this, "No se pudo copiar", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cerrar", null)
        )
    }

    // ================= Permisos / biblioteca =================

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && hasAudioPermission()) scanLibrary()
    }

    private fun requestRuntimePermissions() {
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 100)
    }

    private fun hasAudioPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun openFolderPicker() {
        try {
            treePicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
        } catch (_: Throwable) {
            Toast.makeText(this, "Selector de carpetas no disponible", Toast.LENGTH_SHORT).show()
        }
    }

    private fun scanLibrary() {
        if (scanning) return
        if (!hasAudioPermission()) {
            libraryInfo = "Biblioteca: ✗ sin permiso de audio"
            libraryDetail = libraryInfo + " (READ_MEDIA_AUDIO en Android 13+ / " +
                "READ_EXTERNAL_STORAGE) — concédelo y toca ↻"
            updateScanStatus()
            requestRuntimePermissions()
            return
        }
        scanning = true
        libraryInfo = "Escaneando MediaStore…"
        updateScanStatus()
        Thread {
            val result = LibraryRepository(this).scanMediaStoreWithStats()
            runOnUiThread {
                scanning = false
                setTracks(result.tracks, "MediaStore", result.stats)
            }
        }.start()
    }

    private fun scanSaFTree(uri: Uri) {
        if (scanning) return
        scanning = true
        libraryInfo = "Escaneando carpeta (SAF)…"
        updateScanStatus()
        Thread {
            val list = LibraryRepository(this).scanDocumentTree(uri)
            runOnUiThread {
                scanning = false
                val merged = tracks + list.filter { t -> tracks.none { it.uri == t.uri } }
                setTracks(merged, "MediaStore + SAF")
            }
        }.start()
    }

    private fun setTracks(
        list: List<Track>,
        source: String,
        stats: LibraryRepository.ScanStats? = null
    ) {
        tracks = list
        libraryInfo = "$source: ${list.size} pistas"
        libraryDetail = buildString {
            append("Biblioteca ($source): ${list.size} pistas")
            if (stats != null) {
                append(" — filas=${stats.totalRows}, excluidasRuta=${stats.excludedByPath}, " +
                    "cortas=${stats.excludedShort}, erroresFila=${stats.rowErrors}")
                if (stats.queryError != null) append(" — error: ${stats.queryError}")
                if (list.isEmpty() && stats.totalRows == 0 && stats.queryError == null) {
                    append(" — MediaStore devolvió 0 filas: no hay audio indexado. " +
                        "Descarga con TIDAL o escanea una carpeta 📁")
                }
            } else if (list.isEmpty()) {
                append(" — sin pistas (descarga con TIDAL o escanea una carpeta 📁)")
            }
        }
        updateFilteredTracks()
        updateScanStatus()
        refreshStatus()
        updateDownloadsSection()
        tryResumeSaved()
    }

    /** Restaura la última pista, posición y aleatorio guardados (una sola vez)
     *  si la pista sigue en la biblioteca y NO hay sesión activa. No consume la
     *  reserva si la pista aún no está cargada (se reintentará en el próximo
     *  escaneo). La carga es EN PAUSA (preparePausedAt): no abre backend ni
     *  dispara audio inesperado al abrir la app en frío — evita la race
     *  playFrom()+seekTo() inmediata; el seek pendiente lo consume el decoder
     *  al pulsar Play. */
    private fun tryResumeSaved() {
        val eng = service?.playbackEngine() ?: return
        if (eng.currentTrack != null) return // no secuestrar una sesión activa
        val saved = eng.peekResume() ?: return
        val idx = tracks.indexOfFirst { it.uri.toString() == saved.uri }
        if (idx < 0) return
        eng.popResume() // consume: se usará esta única vez
        eng.setShuffleEnabled(saved.shuffle)
        eng.setQueue(tracks)
        eng.preparePausedAt(idx, saved.positionMs)
    }

    private fun updateScanStatus() {
        if (!::tvScanStatus.isInitialized) return
        tvScanStatus.text = when {
            scanning -> libraryInfo.ifBlank { "Escaneando…" }
            libraryInfo.isNotBlank() -> libraryInfo
            else -> ""
        }
    }

    private fun updateFilteredTracks() {
        val q = searchQuery.trim().lowercase()
        // Base: playlist descargada activa (si la hay) o biblioteca completa.
        val pf = downloadPlaylistFilter
        val base = if (pf != null) {
            tracks.filter { MediaStoreAudioWriter.normalizeName(it.displayName) in pf }
        } else {
            tracks
        }
        filteredTracks = if (q.isEmpty()) {
            base
        } else {
            base.filter { t ->
                t.title.lowercase().contains(q) ||
                    t.artist.lowercase().contains(q) ||
                    t.album.lowercase().contains(q) ||
                    t.displayName.lowercase().contains(q)
            }
        }
        trackAdapter.items = filteredTracks
        trackAdapter.notifyDataSetChanged()
        if (::tvLibraryHeader.isInitialized) {
            tvLibraryHeader.text = when {
                pf != null -> "PLAYLIST: ${downloadPlaylistTitle.ifBlank { "descargada" }}"
                searchActive || q.isNotEmpty() -> "FILTRO"
                else -> "BIBLIOTECA"
            }
            tvLibraryCount.text = if (q.isNotEmpty()) {
                "${filteredTracks.size}/${base.size}"
            } else {
                "${base.size}"
            }
        }
    }

    // ================= Descargas TIDAL (biblioteca) =================

    /**
     * Pistas consideradas "descargadas": las de Music/TOFF (destino de
     * MediaStoreAudioWriter, incluidas las sueltas de TIDAL) más las de
     * playlists registradas en downloaded_playlists.json.
     */
    private fun downloadedTracks(): List<Track> {
        val playlistNames = downloadedPlaylistsCache
            .flatMap { it.fileNames }
            .map { MediaStoreAudioWriter.normalizeName(it) }
            .toSet()
        return tracks.filter { t ->
            t.filePath.replace('\\', '/').contains("/Music/TOFF/", ignoreCase = true) ||
                MediaStoreAudioWriter.normalizeName(t.displayName) in playlistNames
        }
    }

    /**
     * Sección superior de descargas: acceso "Todas las descargas" +
     * cuadrícula horizontal de playlists descargadas (portada TIDAL, nombre
     * y nº de canciones). Se refresca tras cada escaneo/descarga.
     */
    private fun updateDownloadsSection() {
        if (!::downloadsSection.isInitialized) return
        Thread {
            val playlists = try {
                LibraryRepository(this).loadDownloadedPlaylists()
            } catch (_: Throwable) {
                emptyList()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                downloadedPlaylistsCache.clear()
                downloadedPlaylistsCache.addAll(playlists)
                val hasAny = downloadedTracks().isNotEmpty() || playlists.isNotEmpty()
                downloadsSection.visibility = if (hasAny) View.VISIBLE else View.GONE
                downloadsPlaylistsScroll.visibility =
                    if (playlists.isNotEmpty()) View.VISIBLE else View.GONE
                downloadsPlaylistsRow.removeAllViews()
                for (pl in playlists) {
                    downloadsPlaylistsRow.addView(buildDownloadedPlaylistCard(pl))
                }
            }
        }.start()
    }

    /** Tarjeta de playlist descargada: portada TIDAL + nombre + cantidad. */
    private fun buildDownloadedPlaylistCard(pl: LibraryRepository.DownloadedPlaylist): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dpInt(6f), dpInt(4f), dpInt(6f), dpInt(6f))
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpPx(6f)
                setColor(currentPalette.selectionBg)
                setStroke(dpInt(1f), currentPalette.dim)
            }
            setOnClickListener { applyDownloadedPlaylistFilter(pl) }
        }
        val cover = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpInt(64f), dpInt(64f))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF1A1A1A.toInt())
            contentDescription = pl.title
        }
        val path = pl.coverPath
        if (!path.isNullOrBlank()) {
            Thread {
                val bmp = try {
                    BitmapFactory.decodeFile(path)
                } catch (_: Throwable) {
                    null
                }
                if (bmp != null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) cover.setImageBitmap(bmp)
                    }
                }
            }.start()
        }
        val name = TextView(this).apply {
            text = pl.title.ifBlank { "Playlist" }
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEEEEEE.toInt())
            layoutParams = LinearLayout.LayoutParams(dpInt(84f), LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dpInt(3f) }
        }
        val count = TextView(this).apply {
            text = "${pl.count} canciones"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFF888888.toInt())
        }
        card.addView(cover)
        card.addView(name)
        card.addView(count)
        return card
    }

    /** Toca una playlist descargada: filtra sus canciones (o quita el filtro). */
    private fun applyDownloadedPlaylistFilter(pl: LibraryRepository.DownloadedPlaylist) {
        val names = pl.fileNames
            .map { MediaStoreAudioWriter.normalizeName(it) }
            .toSet()
        if (downloadPlaylistFilter == names) {
            downloadPlaylistFilter = null
            downloadPlaylistTitle = ""
            showBatchLine("Filtro de playlist quitado", 2000L)
        } else {
            downloadPlaylistFilter = names
            downloadPlaylistTitle = pl.title
            showBatchLine("Playlist: ${pl.title} (${names.size} canciones)", 2500L)
        }
        updateFilteredTracks()
    }

    /** "Todas las descargas": todas las canciones descargadas, incluidas las sueltas. */
    private fun showAllDownloadsDialog() {
        val dl = downloadedTracks()
        if (dl.isEmpty()) {
            showBatchLine("No hay descargas en la biblioteca", 2000L)
            return
        }
        val labels = dl.map { t ->
            val artist = t.artist.trim()
            if (artist.isEmpty()) t.title else "${t.title} - $artist"
        }.toTypedArray()
        showOledDialog(
            oledDialogBuilder()
                .setTitle("Todas las descargas (${dl.size})")
                .setItems(labels) { _, which ->
                    val t = dl.getOrNull(which) ?: return@setItems
                    val idx = tracks.indexOf(t)
                    if (idx >= 0) {
                        service?.playFrom(tracks, idx)
                        setContentMode(ContentMode.LIBRARY)
                    }
                }
                .setNegativeButton("Cerrar", null)
        )
    }

    // ================= Reproducción / estado UI =================

    private fun refreshStatus() {
        val svc = service ?: return
        val eng = svc.playbackEngine()
        val track = eng.currentTrack
        val state = eng.state
        val playing = state == PlaybackEngine.State.PLAYING
        val paused = state == PlaybackEngine.State.PAUSED
        lastPlaying = playing

        tvPlayState.text = when {
            playing -> "▸ PLAY"
            paused -> "‖ PAUSE"
            else -> "■ STOP"
        }
        tvPlayState.setTextColor(
            if (playing) currentPalette.primary else 0xFF888888.toInt()
        )
        tvVolume.text = "Vol: ${eng.hardwareVolumePercent}%"

        tvTitle.text = track?.title?.takeIf { it.isNotBlank() } ?: "Sin reproducción"
        tvArtist.text = if (track == null) {
            connectedDacName() ?: "Sin DAC USB"
        } else {
            track.artist.ifBlank { "—" }
        }
        tvArtist.setTextColor(currentPalette.primary)
        tvAlbum.text = if (track == null) "—" else track.album.ifBlank { "—" }
        tvAudioSpec.text = audioSpecLine(eng, track)
        val loopTxt = when (eng.loopMode) {
            PlaybackEngine.LoopMode.OFF -> "OFF"
            PlaybackEngine.LoopMode.ALL -> "ON"
            PlaybackEngine.LoopMode.ONE -> "ONE"
        }
        val totalTracks = maxOf(eng.queueSize(), tracks.size)
        tvCounts.text = "Pistas:$totalTracks | Rnd:${if (eng.shuffleEnabled) "ON" else "OFF"} " +
            "Loop:$loopTxt"

        updateButtonStates()
        // [V-]/[V+] solo visibles con [BP] ON; con [BP] OFF los botones físicos
        // del teléfono controlan el volumen y se ocultan estos controles.
        val volVisible = eng.bitPerfectEnabled
        btnVolDown.visibility = if (volVisible) View.VISIBLE else View.GONE
        btnVolUp.visibility = if (volVisible) View.VISIBLE else View.GONE
        // Modo "Solo Carátula / Bolsillo": oculta controles y menú ≡, pero
        // MANTIENE visible el estado [BP] (junto al título y la barra fina).
        rowTerminalControls.visibility = if (pocketMode) View.GONE else View.VISIBLE
        btnMenu.visibility = if (pocketMode) View.GONE else View.VISIBLE
        rowBitPerfectBar.visibility = View.VISIBLE
        updatePositionUi(eng.positionMs, eng.durationMs)
        handleTrackChanged(track)
        updatePocketUi(eng)
        if (contentMode == ContentMode.UPCOMING) updateUpcoming(eng)
        if (contentMode == ContentMode.LYRICS && track != null) {
            val uri = track.uri.toString()
            if (lyricsForUri != uri) loadLyrics(track)
        }
    }

    private fun connectedDacName(): String? {
        val mgr = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        val dev = UsbDirectBackend.findAudioDevice(mgr) ?: return null
        val product = try {
            dev.productName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val manufacturer = try {
            dev.manufacturerName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (product.isNotEmpty()) {
            return if (manufacturer.isNotEmpty() &&
                !product.startsWith(manufacturer, ignoreCase = true)
            ) {
                "$manufacturer $product"
            } else {
                product
            }
        }
        if (manufacturer.isNotEmpty()) return manufacturer
        return String.format("DAC USB %04x:%04x", dev.vendorId, dev.productId)
    }

    private fun audioSpecLine(eng: PlaybackEngine, track: Track?): String {
        val src = eng.currentSourceFormat ?: eng.currentFormat
        val bits = src?.bitsPerSample ?: 0
        val rate = src?.sampleRate ?: 0
        val backend = when (eng.activeBackend?.mode) {
            OutputMode.USB_BIT_PERFECT -> "USB DIRECT"
            OutputMode.ANDROID14_BIT_PERFECT -> "A14 BP"
            OutputMode.STANDARD -> "AUDIOTRACK"
            null -> "—"
        }
        val rateStr = if (rate > 0) {
            if (rate % 1000 == 0) "${rate / 1000}" else String.format("%.1f", rate / 1000.0)
        } else "—"
        val bitStr = if (bits > 0) "$bits" else "—"
        return "$bitStr/$rateStr k · $backend"
    }

    private fun formatRate(rate: Int): String {
        return if (rate % 1000 == 0) "${rate / 1000} kHz" else String.format("%.1f", rate / 1000.0) + " kHz"
    }

    private fun updatePositionUi(positionMs: Long, durationMs: Long) {
        if (!isSeeking) {
            tvTimePos.text = fmtTime(positionMs)
            tvTimeDur.text = fmtTime(durationMs)
            seekBar.progress = if (durationMs > 0L) {
                (positionMs.coerceIn(0L, durationMs) * 1000L / durationMs).toInt()
            } else 0
        }
        // Modo Bolsillo: seekbar + tiempos + letras 3 líneas en cada tick.
        if (pocketMode && !isSeekingPocket) {
            tvPocketTimePos.text = fmtTime(positionMs)
            tvPocketTimeDur.text = fmtTime(durationMs)
            sbPocket.progress = if (durationMs > 0L) {
                (positionMs.coerceIn(0L, durationMs) * 1000L / durationMs).toInt()
            } else 0
        }
        updateLyricsPosition(positionMs)
        updatePocketLyrics(positionMs)
    }

    private fun handleTrackChanged(track: Track?) {
        val key = track?.uri?.toString().orEmpty()
        if (key == currentTrackKey) return
        currentTrackKey = key
        coverRequestKey = key
        currentLyrics = null
        lyricsForUri = ""
        lyricViews.clear()
        lyricsContainer.removeAllViews()
        activeLyricIndex = -1

        if (track == null) {
            showCover(null, updateAccent = true)
            updateUpcomingIfVisible()
            return
        }
        val cached = coverManager.cached(track)
        if (cached != null) {
            showCover(cached, updateAccent = true)
        } else {
            // Mantén la paleta anterior mientras carga la carátula nueva; sólo
            // se reinicia al aplicar DEFAULT cuando realmente no hay imagen.
            showCover(null, updateAccent = false)
            coverManager.load(track) { t, bmp ->
                if (currentTrackKey == t.uri.toString()) {
                    showCover(bmp, updateAccent = true)
                }
            }
        }
        if (contentMode == ContentMode.LYRICS) loadLyrics(track)
        if (contentMode == ContentMode.UPCOMING) updateUpcomingIfVisible()
    }

    private fun showCover(bitmap: Bitmap?, updateAccent: Boolean = true) {
        if (bitmap != null) {
            coverImage.setImageBitmap(bitmap)
            coverImage.visibility = View.VISIBLE
            coverPlaceholder.visibility = View.GONE
            if (::ivPocketCover.isInitialized) {
                ivPocketCover.setImageBitmap(bitmap)
            }
            if (updateAccent) {
                animateAccentTo(AccentPalette.fromBitmap(bitmap))
            }
        } else {
            coverImage.setImageDrawable(null)
            coverImage.visibility = View.GONE
            coverPlaceholder.visibility = View.VISIBLE
            if (::ivPocketCover.isInitialized) {
                ivPocketCover.setImageDrawable(null)
            }
            if (updateAccent) {
                applyAccentPalette(AccentPalette.DEFAULT)
            }
        }
    }

    // ================= Letras =================

    private fun loadLyrics(track: Track) {
        val uri = track.uri.toString()
        lyricsForUri = uri
        val cached = lyricsManager.cached(track)
        if (cached != null && cached.status != LyricsManager.Status.LOADING) {
            renderLyrics(cached)
            // Si no hay letra y el usuario acaba de pedirla, se permite reintentar
            // sólo en la primera apertura; el manager ya cachea NONE.
            return
        }
        renderLyrics(LyricsManager.Lyrics(LyricsManager.Status.LOADING))
        lyricsManager.load(track) { t, lyr ->
            if (lyricsForUri == t.uri.toString()) renderLyrics(lyr)
        }
    }

    private fun retryLyricsIfNone(track: Track) {
        val cur = lyricsManager.cached(track)
        if (cur == null || cur.status == LyricsManager.Status.NONE) {
            val uri = track.uri.toString()
            lyricsForUri = uri
            renderLyrics(LyricsManager.Lyrics(LyricsManager.Status.LOADING))
            lyricsManager.load(track, force = true) { t, lyr ->
                if (lyricsForUri == t.uri.toString()) renderLyrics(lyr)
            }
        } else if (cur.status == LyricsManager.Status.READY) {
            lyricsForUri = track.uri.toString()
            renderLyrics(cur)
        }
    }

    private fun renderLyrics(lyr: LyricsManager.Lyrics) {
        currentLyrics = lyr
        lyricViews.clear()
        lyricsContainer.removeAllViews()
        activeLyricIndex = -1
        currentLyricsOffsetMs = lyricsManager.lyricsOffsetMs(lyricsForUri)

        if (lyr.status != LyricsManager.Status.READY) {
            tvLyricsHeader.text = if (lyr.status == LyricsManager.Status.LOADING) {
                "LETRA • buscando…"
            } else {
                "LETRA"
            }
            lyricsScroll.visibility = View.GONE
            tvLyricsEmpty.visibility = View.VISIBLE
            tvLyricsEmpty.text = if (lyr.status == LyricsManager.Status.LOADING) {
                "Buscando letra…"
            } else {
                "Sin letra disponible (pulsa [Let] de nuevo para reintentar)"
            }
            updatePocketLyrics(service?.playbackEngine()?.positionMs ?: 0L)
            return
        }
        if (lyr.lines.isEmpty()) {
            tvLyricsHeader.text = "LETRA"
            lyricsScroll.visibility = View.GONE
            tvLyricsEmpty.visibility = View.VISIBLE
            tvLyricsEmpty.text = "Sin letra disponible"
            updatePocketLyrics(service?.playbackEngine()?.positionMs ?: 0L)
            return
        }
        tvLyricsHeader.text = "LETRA • ${lyr.lines.size} líneas" +
            (if (lyr.source.isNotBlank()) " • ${lyr.source}" else "")
        lyricsScroll.visibility = View.VISIBLE
        tvLyricsEmpty.visibility = View.GONE

        // Desfase de letras (±0.5 s), persistido por pista en el caché local.
        // Padding y tamaño táctil en dp; tvOff se actualiza en cada pulsación.
        val offsetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dpInt(8f), 0, dpInt(8f), dpInt(4f))
        }
        val tvOff = TextView(this).apply {
            text = "Desfase: ${currentLyricsOffsetMs / 1000.0f} s"
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(0xFF888888.toInt())
            setPadding(dpInt(8f), 0, dpInt(8f), 0)
        }
        fun offBtn(text: String, delta: Long) = TextView(this).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(0xFFEEEEEE.toInt())
            setBackgroundColor(0xFF2A2A2A.toInt())
            gravity = Gravity.CENTER
            setPadding(dpInt(10f), dpInt(6f), dpInt(10f), dpInt(6f))
            minWidth = dpInt(44f)
            setOnClickListener {
                currentLyricsOffsetMs = (currentLyricsOffsetMs + delta).coerceIn(-5000, 5000)
                lyricsManager.setLyricsOffsetMs(lyricsForUri, currentLyricsOffsetMs)
                tvOff.text = "Desfase: ${currentLyricsOffsetMs / 1000.0f} s"
                val pos = service?.playbackEngine()?.positionMs ?: 0L
                updateLyricsPosition(pos, forceScroll = true)
                showBatchLine("Desfase letra ${currentLyricsOffsetMs / 1000.0f} s", 2000L)
            }
        }
        offsetRow.addView(offBtn("[-0.5 s]", -500))
        offsetRow.addView(offBtn("[+0.5 s]", 500))
        offsetRow.addView(tvOff)
        lyricsContainer.addView(offsetRow)

        val density = resources.displayMetrics.density
        for ((idx, line) in lyr.lines.withIndex()) {
            val tv = TextView(this).apply {
                typeface = Typeface.MONOSPACE
                textSize = 13f
                setLineSpacing(2f * density, 1f)
                setPadding((8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            if (lyr.mode == LyricsManager.Mode.SYNCED) {
                tv.setOnClickListener {
                    val pos = line.timeMs.coerceAtLeast(0L)
                    val eng = service?.playbackEngine()
                    eng?.seekTo(pos)
                    // Actualización optimista: la letra y el seekbar responden
                    // al instante sin esperar al siguiente onPosition (500 ms).
                    val dur = eng?.durationMs ?: 0L
                    if (dur > 0L) {
                        seekBar.progress = (pos.coerceIn(0L, dur) * 1000L / dur).toInt()
                    }
                    tvTimePos.text = fmtTime(pos)
                    updateLyricsPosition(pos, forceScroll = true)
                }
            }
            lyricsContainer.addView(tv)
            lyricViews.add(tv)
        }
        val pos = service?.playbackEngine()?.positionMs ?: 0L
        updateLyricsPosition(pos, forceScroll = true)
        updatePocketLyrics(pos)
    }

    private fun updateLyricsPosition(positionMs: Long, forceScroll: Boolean = false) {
        if (contentMode != ContentMode.LYRICS) return
        val lyr = currentLyrics ?: return
        if (lyr.status != LyricsManager.Status.READY || lyr.lines.isEmpty()) return
        val synced = lyr.mode == LyricsManager.Mode.SYNCED
        val newActive = if (synced) LyricsManager.activeIndex(lyr, positionMs, currentLyricsOffsetMs) else -1
        if (!forceScroll && newActive == activeLyricIndex) return
        activeLyricIndex = newActive
        for (i in lyricViews.indices) {
            val line = lyr.lines.getOrNull(i) ?: continue
            val view = lyricViews[i]
            if (synced) {
                val isActive = i == newActive
                val isPast = i < newActive
                val prim = accentPrimaryFor(view)
                val bg = if (isActive) accentSelectionFor(view) else Color.TRANSPARENT
                view.setBackgroundColor(bg)
                val prefix = if (isActive) "▸ " else "♪ "
                val prefixColor = if (isActive) prim else 0xFF888888.toInt()
                val textColor = when {
                    isActive -> 0xFFFFFFFF.toInt()
                    isPast -> 0xFF888888.toInt()
                    else -> 0xFFEEEEEE.toInt()
                }
                view.setTypeface(Typeface.MONOSPACE, if (isActive) Typeface.BOLD else Typeface.NORMAL)
                view.text = styledLine(prefix, prefixColor, line.text, textColor)
            } else {
                view.setBackgroundColor(Color.TRANSPARENT)
                view.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
                view.text = styledLine("♪ ", 0xFF888888.toInt(), line.text, 0xFFEEEEEE.toInt())
            }
        }
        if (synced && newActive in lyricViews.indices) {
            mainHandler.post {
                val v = lyricViews.getOrNull(newActive) ?: return@post
                val target = (v.top - lyricsScroll.height / 3).coerceAtLeast(0)
                lyricsScroll.smoothScrollTo(0, target)
            }
        }
    }

    private fun styledLine(
        prefix: String,
        prefixColor: Int,
        text: String,
        textColor: Int
    ): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(prefix)
        sb.setSpan(
            ForegroundColorSpan(prefixColor), 0, prefix.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append(text)
        sb.setSpan(
            ForegroundColorSpan(textColor), prefix.length, sb.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sb
    }

    // ================= Vistas intercambiables =================

    private fun toggleContent(target: ContentMode) {
        val next = if (contentMode == target) ContentMode.LIBRARY else target
        setContentMode(next)
    }

    private fun setContentMode(mode: ContentMode) {
        contentMode = mode
        libraryView.visibility = if (pocketMode || mode != ContentMode.LIBRARY) View.GONE else View.VISIBLE
        lyricsView.visibility = if (pocketMode || mode != ContentMode.LYRICS) View.GONE else View.VISIBLE
        upcomingView.visibility = if (pocketMode || mode != ContentMode.UPCOMING) View.GONE else View.VISIBLE
        if (mode == ContentMode.LYRICS) {
            val track = service?.playbackEngine()?.currentTrack
            if (track != null) loadLyricsOrRetry(track) else renderLyrics(
                LyricsManager.Lyrics(LyricsManager.Status.NONE)
            )
        } else if (mode == ContentMode.UPCOMING) {
            updateUpcomingIfVisible()
        }
        updateButtonStates()
    }

    private fun cycleContent(down: Boolean) {
        val next = when {
            down -> when (contentMode) {
                ContentMode.LIBRARY -> ContentMode.UPCOMING
                ContentMode.LYRICS -> ContentMode.LIBRARY
                ContentMode.UPCOMING -> ContentMode.LYRICS
            }
            else -> when (contentMode) {
                ContentMode.LIBRARY -> ContentMode.LYRICS
                ContentMode.LYRICS -> ContentMode.UPCOMING
                ContentMode.UPCOMING -> ContentMode.LIBRARY
            }
        }
        setContentMode(next)
    }

    /**
     * Entra/sale del Modo Bolsillo con transición animada (alpha + scale
     * suave, ~280 ms). Al entrar refresca el overlay (título/artista/
     * carátula/letras/controles) y pinta el degradado OLED derivado de la
     * paleta actual. Se sale con long-press en la carátula o en [BP].
     */
    private fun togglePocketMode() {
        pocketMode = !pocketMode
        setContentMode(contentMode)
        refreshStatus()
        if (pocketMode) {
            // Letras en el overlay: si la pista actual aún no tiene letras
            // cargadas, se piden en segundo plano (renderLyrics refresca las
            // 3 líneas del bolsillo al terminar).
            val track = service?.playbackEngine()?.currentTrack
            if (track != null && lyricsForUri != track.uri.toString()) {
                loadLyrics(track)
            }
            applyPocketBackground()
            pocketOverlay.visibility = View.VISIBLE
            pocketOverlay.alpha = 0f
            pocketOverlay.scaleX = 0.92f
            pocketOverlay.scaleY = 0.92f
            pocketOverlay.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(280L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            pocketOverlay.animate()
                .alpha(0f)
                .scaleX(0.92f)
                .scaleY(0.92f)
                .setDuration(280L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    pocketOverlay.visibility = View.GONE
                    pocketOverlay.alpha = 1f
                    pocketOverlay.scaleX = 1f
                    pocketOverlay.scaleY = 1f
                }
                .start()
        }
        Toast.makeText(
            this,
            if (pocketMode) "Bolsillo ON" else "Bolsillo OFF",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Fondo degradado del Modo Bolsillo derivado de [currentPalette]: negro
     * OLED con tinte cálido/acento muy oscurecido (evita quemar píxeles y
     * mantiene el texto legible).
     */
    private fun applyPocketBackground() {
        if (!::pocketOverlay.isInitialized) return
        val p = currentPalette
        val warmTop = ColorUtils.blendARGB(p.dim, Color.BLACK, 0.82f)
        val warmBottom = ColorUtils.blendARGB(p.primary, Color.BLACK, 0.72f)
        val gd = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            // La orientación es un enum anidado (no una constante int):
            // GradientDrawable.Orientation.TOP_BOTTOM.
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(Color.BLACK, warmTop, warmBottom, Color.BLACK)
        }
        pocketOverlay.background = gd
    }

    /** Refresca título/artista/estados de controles del overlay Bolsillo. */
    private fun updatePocketUi(eng: PlaybackEngine) {
        if (!::pocketOverlay.isInitialized || !pocketMode) return
        val track = eng.currentTrack
        tvPocketTitle.text = track?.title?.takeIf { it.isNotBlank() } ?: "Sin reproducción"
        tvPocketArtist.text = if (track == null) {
            connectedDacName() ?: "Sin DAC USB"
        } else {
            track.artist.ifBlank { "—" }
        }
        tvPocketArtist.setTextColor(currentPalette.primary)
        val playing = eng.state == PlaybackEngine.State.PLAYING
        btnPocketPlay.setTextColor(
            if (playing) currentPalette.primary else 0xFFEEEEEE.toInt()
        )
        applyToggleState(
            btnPocketShuffle, eng.shuffleEnabled,
            currentPalette.primary, currentPalette.selectionBg
        )
        applyToggleState(
            btnPocketLoop, eng.loopMode != PlaybackEngine.LoopMode.OFF,
            currentPalette.primary, currentPalette.selectionBg
        )
        applyToggleState(
            btnPocketBp, eng.bitPerfectEnabled,
            currentPalette.primary, currentPalette.selectionBg
        )
        updatePocketLyrics(eng.positionMs)
    }

    /**
     * Letras del Modo Bolsillo: 3 líneas (anterior / actual / siguiente) a
     * partir de [currentLyrics] + [currentLyricsOffsetMs]. La línea actual va
     * centrada, brillante y en negrita; las vecinas atenuadas. Sin letras
     * sincronizadas, las líneas vacías se ocultan limpiamente.
     */
    private fun updatePocketLyrics(positionMs: Long) {
        if (!::pocketOverlay.isInitialized || !pocketMode) return
        val lyr = currentLyrics
        if (lyr == null || lyr.status != LyricsManager.Status.READY ||
            lyr.mode != LyricsManager.Mode.SYNCED || lyr.lines.isEmpty()
        ) {
            // Sin letras sincronizadas: esconde las 3 líneas limpiamente.
            tvPocketLyricPrev.visibility = View.GONE
            tvPocketLyricCurr.visibility = View.GONE
            tvPocketLyricNext.visibility = View.GONE
            return
        }
        val idx = LyricsManager.activeIndex(lyr, positionMs, currentLyricsOffsetMs)
        setPocketLyricLine(tvPocketLyricPrev, lyr.lines.getOrNull(idx - 1)?.text)
        setPocketLyricLine(tvPocketLyricCurr, lyr.lines.getOrNull(idx)?.text)
        setPocketLyricLine(tvPocketLyricNext, lyr.lines.getOrNull(idx + 1)?.text)
    }

    private fun setPocketLyricLine(tv: TextView, text: String?) {
        if (text.isNullOrBlank()) {
            tv.visibility = View.GONE
            tv.text = ""
        } else {
            tv.visibility = View.VISIBLE
            tv.text = text
        }
    }

    private fun loadLyricsOrRetry(track: Track) {
        val cached = lyricsManager.cached(track)
        if (cached == null) {
            loadLyrics(track)
        } else if (cached.status == LyricsManager.Status.READY) {
            lyricsForUri = track.uri.toString()
            renderLyrics(cached)
        } else if (cached.status == LyricsManager.Status.NONE) {
            // Reintento explícito al abrir [Let] (por si antes no había red).
            retryLyricsIfNone(track)
        } else {
            renderLyrics(cached)
        }
    }

    private fun updateUpcomingIfVisible() {
        if (contentMode == ContentMode.UPCOMING) {
            val eng = service?.playbackEngine() ?: return
            updateUpcoming(eng)
        }
    }

    private fun updateUpcoming(eng: PlaybackEngine) {
        val items = eng.getUpcomingQueue()
        upcomingAdapter.items = items
        upcomingAdapter.notifyDataSetChanged()
        tvUpcomingHeader.text = "SIGUIENTES (${items.size}) | ≡ arrastra · swipe L/R"
        listUpcoming.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        tvUpcomingEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        tvUpcomingEmpty.text = if (eng.loopMode == PlaybackEngine.LoopMode.OFF) {
            "Fin de playlist (activa [Lop] para bucle)"
        } else {
            "Fin de playlist"
        }
    }

    // ================= Búsqueda =================

    private fun toggleSearch() {
        if (searchActive) {
            deactivateSearch()
        } else {
            searchActive = true
            setContentMode(ContentMode.LIBRARY)
            searchRow.visibility = View.VISIBLE
            updateFilteredTracks()
            updateButtonStates()
            etSearch.requestFocus()
            etSearch.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(etSearch, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun deactivateSearch() {
        searchActive = false
        searchQuery = ""
        if (etSearch.text.toString().isNotEmpty()) etSearch.setText("")
        searchRow.visibility = View.GONE
        hideKeyboard()
        updateFilteredTracks()
        updateButtonStates()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etSearch.windowToken, 0)
        etSearch.clearFocus()
    }

    // ================= Descargas en lote =================

    private fun showBatchLine(text: String, autoHideMs: Long? = null) {
        batchHideRunnable?.let { mainHandler.removeCallbacks(it) }
        tvBatchLine.visibility = View.VISIBLE
        tvBatchLine.text = text
        if (autoHideMs != null) {
            val r = Runnable {
                tvBatchLine.visibility = View.GONE
                tvBatchLine.text = ""
            }
            batchHideRunnable = r
            mainHandler.postDelayed(r, autoHideMs)
        }
    }

    private fun toggleBatchLyrics() {
        val list = tracks
        val started = lyricsManager.toggleBatch(list) { state ->
            showBatchLine(state.message, if (!state.running) 6000L else null)
            if (!state.running) {
                val cur = service?.playbackEngine()?.currentTrack
                if (cur != null && contentMode == ContentMode.LYRICS) {
                    val cached = lyricsManager.cached(cur)
                    if (cached != null && cached.status == LyricsManager.Status.READY) {
                        lyricsForUri = cur.uri.toString()
                        renderLyrics(cached)
                    }
                }
            }
        }
        if (!started && !lyricsManager.batchState.running) {
            showBatchLine(lyricsManager.batchState.message, 4000L)
        }
    }

    private fun toggleBatchCovers() {
        val list = tracks
        val started = coverManager.toggleBatch(list) { state ->
            showBatchLine(state.message, if (!state.running) 6000L else null)
            if (!state.running) {
                service?.refreshArtworkForCurrent()
                val cur = service?.playbackEngine()?.currentTrack
                if (cur != null) {
                    coverManager.load(cur, force = true) { t, bmp ->
                        if (currentTrackKey == t.uri.toString()) showCover(bmp)
                    }
                }
            }
        }
        if (!started && !coverManager.batchState.running) {
            showBatchLine(coverManager.batchState.message, 4000L)
        }
    }

    // ================= Adaptadores =================

    private inner class TrackAdapter : BaseAdapter() {
        var items: List<Track> = emptyList()

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_track, parent, false)
            val tr = items[position]
            val eng = service?.playbackEngine()
            val isCurrent = eng?.currentTrack?.uri == tr.uri
            val prim = accentPrimaryFor(view)
            val selBg = accentSelectionFor(view)
            view.setBackgroundColor(if (isCurrent) selBg else Color.TRANSPARENT)
            val prefix = view.findViewById<TextView>(R.id.tv_track_prefix)
            val title = view.findViewById<TextView>(R.id.tv_track_title)
            val dur = view.findViewById<TextView>(R.id.tv_track_duration)
            prefix.text = if (isCurrent) "▸" else " "
            prefix.setTextColor(prim)
            val artist = tr.artist.trim()
            title.text = if (artist.isEmpty()) tr.title else "${tr.title} - $artist"
            title.setTextColor(if (isCurrent) prim else 0xFFEEEEEE.toInt())
            title.setTypeface(Typeface.MONOSPACE, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
            dur.text = fmtTime(tr.durationMs)
            dur.setTextColor(0xFF888888.toInt())
            return view
        }
    }

    /**
     * Adapter de la cola [Sig] (RecyclerView): tap reproduce la pista; el
     * drag & drop y el swipe los gestiona [upcomingItemTouchHelper]
     * (la pista actual queda bloqueada).
     */
    private inner class UpcomingAdapter :
        RecyclerView.Adapter<UpcomingAdapter.UpcomingViewHolder>() {

        var items: List<PlaybackEngine.UpcomingItem> = emptyList()

        inner class UpcomingViewHolder(val rowView: View) :
            RecyclerView.ViewHolder(rowView) {
            val label: TextView = rowView.findViewById(R.id.tv_upcoming_label)
            val title: TextView = rowView.findViewById(R.id.tv_upcoming_title)
            val dur: TextView = rowView.findViewById(R.id.tv_upcoming_duration)
            val handle: TextView = rowView.findViewById(R.id.tv_upcoming_handle)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): UpcomingViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_upcoming, parent, false)
            val holder = UpcomingViewHolder(view)
            // Tap corto: reproducir esta pista.
            view.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                val item = items.getOrNull(pos) ?: return@setOnClickListener
                service?.playbackEngine()?.playAt(item.queueIndex)
                setContentMode(ContentMode.LIBRARY)
            }
            // Arrastre iniciado desde el handle ≡ (además del long-press
            // general que ya habilita ItemTouchHelper).
            holder.handle.setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val pos = holder.bindingAdapterPosition
                    val item = items.getOrNull(pos)
                    val eng = service?.playbackEngine()
                    if (item != null && (eng == null || item.queueIndex != eng.currentIndex)) {
                        val found = listUpcoming.findContainingViewHolder(v)
                        if (found != null) upcomingItemTouchHelper.startDrag(found)
                    }
                }
                false
            }
            return holder
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: UpcomingViewHolder, position: Int) {
            val item = items[position]
            val tr = item.track
            holder.label.text = "[${item.label}]"
            holder.label.setTextColor(
                when (item.label) {
                    "LOOP" -> accentPrimaryFor(holder.rowView)
                    "RND" -> accentDimFor(holder.rowView)
                    else -> 0xFF888888.toInt()
                }
            )
            holder.label.setTypeface(
                Typeface.MONOSPACE,
                if (item.label == "LOOP") Typeface.BOLD else Typeface.NORMAL
            )
            val artist = tr.artist.trim()
            holder.title.text = if (artist.isEmpty()) tr.title else "${tr.title} - $artist"
            holder.title.setTextColor(0xFFEEEEEE.toInt())
            holder.title.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            holder.dur.text = fmtTime(tr.durationMs)
            holder.dur.setTextColor(0xFF888888.toInt())
            holder.handle.setTextColor(0xFF888888.toInt())
            holder.handle.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
        }

        /** Reordena la lista local durante el arrastre (UI fluida). */
        fun moveItem(from: Int, to: Int) {
            if (from !in items.indices || to !in items.indices || from == to) return
            val mutable = items.toMutableList()
            val moved = mutable.removeAt(from)
            mutable.add(to, moved)
            items = mutable
            notifyItemMoved(from, to)
        }
    }

    /** Etiqueta centrada del fondo de swipe ("Quitar" / "Siguiente"). */
    private fun drawSwipeLabel(
        c: Canvas,
        areaLeft: Float,
        areaRight: Float,
        top: Float,
        bottom: Float,
        label: String
    ) {
        if (swipeLabelPaint.textSize <= 0f) {
            swipeLabelPaint.textSize = 11f * resources.displayMetrics.density
        }
        val cy = (top + bottom) / 2f - (swipeLabelPaint.descent() + swipeLabelPaint.ascent()) / 2f
        c.drawText(label, (areaLeft + areaRight) / 2f, cy, swipeLabelPaint)
    }

    private fun fmtTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        return "%02d:%02d".format(totalSec / 60, totalSec % 60)
    }

    // ================= TIDAL (cliente nativo + descargas) =================

    // Lazy thread-safe: los workers del pool concurrente pueden pedir el
    // downloader a la vez que la UI.
    private fun tidalAuthMgr(): TidalAuthManager =
        tidalAuth ?: synchronized(tidalMgrLock) {
            tidalAuth ?: TidalAuthManager(this).also { tidalAuth = it }
        }

    private fun tidalApiMgr(): TidalApiClient =
        tidalApi ?: synchronized(tidalMgrLock) {
            tidalApi ?: TidalApiClient().also { tidalApi = it }
        }

    private fun showTidalDialog() {
        val view = layoutInflater.inflate(R.layout.tidal_panel, null)
        tvTidalSession = view.findViewById(R.id.tv_tidal_session)
        tvTidalProgress = view.findViewById(R.id.tv_tidal_progress)
        llTidalResults = view.findViewById(R.id.ll_tidal_results)
        spTidalQuality = view.findViewById(R.id.sp_tidal_quality)
        tvTidalBatchSummary = view.findViewById(R.id.tv_tidal_batch_summary)
        pbTidalBatch = view.findViewById(R.id.pb_tidal_batch)
        tvTidalActiveHeader = view.findViewById(R.id.tv_tidal_active_header)
        llTidalActive = view.findViewById(R.id.ll_tidal_active)
        // El diálogo se re-infla en cada apertura: los slots anteriores apuntan
        // a vistas huérfanas del diálogo previo.
        tidalActiveSlots.clear()
        llTidalActive?.removeAllViews()
        tvTidalBatchSummary?.visibility = View.GONE
        pbTidalBatch?.visibility = View.GONE
        pbTidalBatch?.progress = 0
        tvTidalActiveHeader?.visibility = View.GONE
        llTidalActive?.visibility = View.GONE
        themeTidalProgressBars()
        val etClientId = view.findViewById<EditText>(R.id.et_tidal_client_id)
        val etSearch = view.findViewById<EditText>(R.id.et_tidal_search)
        // Enlace recibido vía "Compartir → TOFF": precargar en el buscador TIDAL.
        if (sharedTidalLink != null) {
            etSearch.setText(sharedTidalLink)
            sharedTidalLink = null
        } else {
            // Detección opcional del portapapeles al abrir ≡ → TIDAL. Va en
            // `else` (no en un segundo `if`) para que el portapapeles NO
            // sobrescriba el enlace compartido recién consumido.
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val txt = cm?.primaryClip?.getItemAt(0)?.text?.toString()
                if (txt != null && isTidalLink(txt)) {
                    etSearch.setText(txt)
                    Toast.makeText(
                        this, "Enlace TIDAL detectado en el portapapeles",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (_: Throwable) {}
        }
        val btnLogin = view.findViewById<Button>(R.id.btn_tidal_login)
        val btnImport = view.findViewById<Button>(R.id.btn_tidal_import)
        val btnLogout = view.findViewById<Button>(R.id.btn_tidal_logout)
        val btnSearch = view.findViewById<Button>(R.id.btn_tidal_search)
        val accent = currentPalette.primary
        val selectionBg = currentPalette.selectionBg
        listOf(btnLogin, btnImport, btnLogout, btnSearch).forEach { btn ->
            btn.setTextColor(accent)
            btn.setBackgroundColor(selectionBg)
        }
        tvTidalProgress?.setTextColor(accent)
        listOf(etClientId, etSearch).forEach { et ->
            et.setTextColor(0xFFEEEEEE.toInt())
            et.setHintTextColor(0xFF888888.toInt())
        }

        etClientId.setText(
            prefs.getString("tidal_client_id", TidalAuthManager.DEFAULT_CLIENT_ID)
                ?: TidalAuthManager.DEFAULT_CLIENT_ID
        )

        val qLabels = listOf("MAX (HI_RES_LOSSLESS)", "HIGH (LOSSLESS)", "LOW (AAC)")
        spTidalQuality?.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, qLabels)

        updateTidalSession()

        btnLogin.setOnClickListener {
            val cid = etClientId.text.toString().trim()
                .ifBlank { TidalAuthManager.DEFAULT_CLIENT_ID }
            prefs.edit().putString("tidal_client_id", cid).apply()
            startTidalLogin(cid)
        }
        btnImport.setOnClickListener {
            tidalImportLauncher.launch(arrayOf("*/*"))
        }
        btnLogout.setOnClickListener {
            tidalAuthMgr().clearSession()
            updateTidalSession()
        }
        btnSearch.setOnClickListener {
            doTidalSearch(etSearch.text.toString().trim())
        }

        showOledDialog(
            oledDialogBuilder()
                .setTitle("TOFF × TIDAL — descargas nativas")
                .setView(view)
                .setPositiveButton("Cerrar", null)
        )
    }

    private fun updateTidalSession() {
        val tv = tvTidalSession ?: return
        val outcome = tidalAuthMgr().loadSessionWithReason()
        tv.text = when {
            outcome.error != null ->
                "Sesión: ✗ error al leer la sesión cifrada — ${outcome.error}"
            outcome.session == null ->
                "Sesión: ✗ sin autenticar (Login PKCE o importar auth.json)"
            else -> {
                val s = outcome.session
                val exp = if (s.isExpired()) " (expirada; se refrescará al usar)" else ""
                "Sesión: ✓ user=${s.userId.ifBlank { "?" }} · país=${s.countryCode}" +
                    " · expira en ${s.expiresInSeconds() / 3600}h$exp"
            }
        }
    }

    private fun startTidalLogin(clientId: String) {
        val pending = tidalAuthMgr().beginPkceLogin(clientId)
        pendingTidalLogin = pending
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pending.authUrl)))
        } catch (_: Throwable) {
            Toast.makeText(this, "No se pudo abrir el navegador", Toast.LENGTH_SHORT).show()
        }
        val input = EditText(this).apply {
            hint = "URL con ?code=…"
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF888888.toInt())
        }
        showOledDialog(
            oledDialogBuilder()
                .setTitle("Pegar URL de redirección")
                .setMessage(
                    "1) Inicia sesión en TIDAL en el navegador.\n" +
                        "2) Al terminar, copia la URL completa de redirección " +
                        "(…?code=…)\n" +
                        "3) Pégala aquí para intercambiar el code por tokens (PKCE)."
                )
                .setView(input)
                .setPositiveButton("Intercambiar") { _, _ ->
                    val p = pendingTidalLogin ?: return@setPositiveButton
                    val text = input.text.toString().trim()
                    Thread {
                        val outcome = tidalAuthMgr().completePkceLogin(p, text, clientId)
                        runOnUiThread {
                            if (outcome.ok && outcome.session != null) {
                                Toast.makeText(this, "Sesión TIDAL OK", Toast.LENGTH_SHORT).show()
                                tvTidalProgress?.text = ""
                                updateTidalSession()
                            } else {
                                val reason = outcome.error ?: "error desconocido"
                                tvTidalProgress?.text = "Login fallido: $reason"
                                Toast.makeText(
                                    this, "Login fallido: ${reason.take(140)}", Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }.start()
                }
                .setNegativeButton("Cancelar", null)
        )
    }

    private fun doTidalSearch(query: String) {
        if (query.isEmpty()) return
        val session = tidalAuthMgr().validSession()
        if (session == null) {
            val authErr = tidalAuthMgr().lastSessionError
            tvTidalProgress?.text = "Sin sesión TIDAL válida." +
                (if (authErr != null) " Motivo: $authErr" else " Haz Login PKCE o importa auth.json.")
            return
        }
        val trackId = TidalParsers.extractTrackId(query)
        val playlistUuid = if (trackId == null) TidalParsers.extractPlaylistUuid(query) else null
        val albumId = if (trackId == null && playlistUuid == null) {
            TidalParsers.extractAlbumId(query)
        } else null
        tvTidalProgress?.text = when {
            trackId != null -> "Cargando track $trackId…"
            playlistUuid != null -> "Cargando playlist $playlistUuid…"
            albumId != null -> "Cargando álbum $albumId…"
            else -> "Buscando…"
        }
        llTidalResults?.removeAllViews()
        // Cada búsqueda nueva invalida la playlist pendiente: sólo el lote de
        // UNA playlist la registra al descargar (portada + downloaded_playlists).
        pendingPlaylistInfo = null
        val api = tidalApiMgr()
        Thread {
            var playlistInfo: TidalApiClient.PlaylistInfo? = null
            val results = when {
                trackId != null -> api.fetchTrackById(session, trackId.toLong())
                playlistUuid != null -> {
                    // Info de la playlist (título, creador, nº pistas, portada
                    // 640x640) para registrarla al descargar el lote completo.
                    playlistInfo = api.fetchPlaylistInfo(session, playlistUuid)
                    api.fetchPlaylistTracks(session, playlistUuid)
                }
                albumId != null -> api.fetchAlbumTracks(session, albumId)
                else -> api.searchTracks(session, query)
            }
            val sourceLabel = when {
                trackId != null -> "Track $trackId"
                playlistUuid != null -> "Playlist ${playlistInfo?.title ?: playlistUuid}"
                albumId != null -> "Álbum $albumId"
                else -> null
            }
            val info = playlistInfo
            runOnUiThread {
                pendingPlaylistInfo = info
                renderTidalResults(results, sourceLabel)
            }
        }.start()
    }

    private fun currentTidalQuality(): String =
        tidalQualityValues[spTidalQuality?.selectedItemPosition ?: 0]

    private fun renderTidalResults(
        results: List<TidalApiClient.SearchResult>,
        sourceLabel: String?
    ) {
        val container = llTidalResults ?: return
        val api = tidalApiMgr()
        container.removeAllViews()
        if (results.isEmpty()) {
            val base = sourceLabel?.let { "$it sin pistas" } ?: "Sin resultados"
            tvTidalProgress?.text = "$base. ${api.lastError ?: ""}"
            return
        }
        val label = when {
            sourceLabel != null && results.size == 1 -> "$sourceLabel: 1 pista lista para descargar"
            sourceLabel != null -> "$sourceLabel: ${results.size} pistas"
            results.size == 1 -> "1 resultado"
            else -> "${results.size} resultados"
        }
        tvTidalProgress?.text = "$label — toca ⬇ para descargar"

        if (results.size > 1) {
            val batchBtn = Button(this).apply {
                text = "⬇ Descargar todas (saltando existentes)"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(currentPalette.primary)
                setBackgroundColor(currentPalette.selectionBg)
                setOnClickListener { downloadTidalBatch(results, currentTidalQuality()) }
            }
            container.addView(batchBtn)
        }
        for (r in results) {
            container.addView(buildTidalResultRow(r))
        }
    }

    /** Tamaño legible (B / KB / MB) para los progresos de TIDAL. */
    private fun fmtBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format("%.0f KB", bytes / 1024.0)
        else -> String.format("%.1f MB", bytes / 1048576.0)
    }

    /**
     * progressDrawable horizontal con el tema dinámico aplicado: riel neutro,
     * secondary en [dim] y relleno en [primary] (misma receta que la seekbar
     * principal, para que las barras del panel TIDAL sigan la paleta actual).
     */
    private fun buildTidalProgressDrawable(primary: Int, dim: Int): LayerDrawable {
        val track = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpPx(1f)
            setColor(0xFF2A2A2A.toInt())
        }
        val secondary = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpPx(1f)
            setColor(dim)
        }
        val progress = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpPx(1f)
            setColor(primary)
        }
        val secondaryClip = ClipDrawable(secondary, Gravity.START, ClipDrawable.HORIZONTAL)
        val progressClip = ClipDrawable(progress, Gravity.START, ClipDrawable.HORIZONTAL)
        val layer = LayerDrawable(arrayOf<Drawable>(track, secondaryClip, progressClip))
        layer.setId(0, android.R.id.background)
        layer.setId(1, android.R.id.secondaryProgress)
        layer.setId(2, android.R.id.progress)
        for (i in 0 until 3) {
            layer.setLayerHeight(i, dpInt(2f))
            layer.setLayerGravity(i, Gravity.CENTER_VERTICAL)
        }
        return layer
    }

    /** Aplica currentPalette.primary/dim a pb_tidal_batch y a las barras activas. */
    private fun themeTidalProgressBars() {
        val primary = currentPalette.primary
        val dim = currentPalette.dim
        pbTidalBatch?.progressDrawable = buildTidalProgressDrawable(primary, dim)
        for (slot in tidalActiveSlots) {
            slot.bar.progressDrawable = buildTidalProgressDrawable(primary, dim)
        }
    }

    /** Crea (bajo demanda) y devuelve el slot [index] de barra activa. */
    private fun tidalActiveSlotAt(index: Int): TidalActiveSlot? {
        val ll = llTidalActive ?: return null
        while (tidalActiveSlots.size <= index) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dpInt(2f), 0, dpInt(2f))
            }
            val label = TextView(this).apply {
                setTextColor(0xFFEEEEEE.toInt())
                setTextSize(11f)
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dpInt(6f)
                ).apply { topMargin = dpInt(2f) }
                progressDrawable = buildTidalProgressDrawable(
                    currentPalette.primary, currentPalette.dim
                )
            }
            container.addView(label)
            container.addView(bar)
            ll.addView(container)
            tidalActiveSlots.add(TidalActiveSlot(container, label, bar))
        }
        return tidalActiveSlots[index]
    }

    /**
     * Pinta una barra horizontal real por cada descarga activa simultánea
     * (máx. 4 filas compactas, vistas reutilizadas por slot). Debe llamarse
     * en el hilo de UI.
     */
    private fun renderTidalActive(snapshot: List<TidalDownloadService.ActiveSlotSnapshot>) {
        val ll = llTidalActive ?: return
        val visible = snapshot.isNotEmpty()
        ll.visibility = if (visible) View.VISIBLE else View.GONE
        tvTidalActiveHeader?.visibility = if (visible) View.VISIBLE else View.GONE
        for ((slotIdx, a) in snapshot.withIndex()) {
            val slot = tidalActiveSlotAt(slotIdx) ?: continue
            val size = when {
                a.bytesTotal > 0L -> " (${fmtBytes(a.bytesDone)}/${fmtBytes(a.bytesTotal)})"
                a.bytesDone > 0L -> " (${fmtBytes(a.bytesDone)})"
                else -> ""
            }
            val pct = if (a.percent >= 0) " ${a.percent}%" else ""
            slot.label.text = "[${slotIdx + 1}] ${a.title} • ${a.phase}$pct$size"
            slot.bar.progress =
                if (a.percent >= 0) (a.percent * 10).coerceIn(0, 1000) else 0
            slot.container.visibility = View.VISIBLE
        }
        for (i in snapshot.size until tidalActiveSlots.size) {
            tidalActiveSlots[i].container.visibility = View.GONE
        }
    }

    /**
     * Refleja un [TidalDownloadService.ProgressSnapshot] (siempre en el hilo
     * principal) en el panel TIDAL. Al terminar con descargas OK refresca la
     * biblioteca, como hacía el hilo local anterior.
     */
    private fun renderTidalSnapshot(snapshot: TidalDownloadService.ProgressSnapshot) {
        tvTidalBatchSummary?.text = snapshot.summary
        pbTidalBatch?.progress = snapshot.batchPermille
        tvTidalProgress?.text = snapshot.logText
        renderTidalActive(snapshot.active)
        if (snapshot.finished) {
            if (snapshot.okCount > 0) {
                val msg = snapshot.finalMessage
                    ?: "TIDAL: ${snapshot.okCount} descargadas"
                Toast.makeText(this, msg.take(160), Toast.LENGTH_LONG).show()
                refreshLibraryAfterDownload()
            }
        }
    }

    /**
     * Descarga en lote delegada en [TidalDownloadService] (foreground
     * dataSync con WakeLock + WifiLock): sobrevive a llevar la app a
     * segundo plano o a matar la UI. El progreso llega por
     * [renderTidalSnapshot].
     */
    private fun downloadTidalBatch(
        results: List<TidalApiClient.SearchResult>,
        quality: String
    ) {
        if (TidalDownloadService.isBusy) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
            return
        }
        tvTidalBatchSummary?.visibility = View.VISIBLE
        pbTidalBatch?.visibility = View.VISIBLE
        pbTidalBatch?.progress = 0
        themeTidalProgressBars()
        // Si el lote procede de una playlist, se registra al terminar
        // (portada + downloaded_playlists.json); las pistas sueltas no.
        val playlist = pendingPlaylistInfo
        pendingPlaylistInfo = null
        if (!TidalDownloadService.startBatch(this, results, quality, playlist)) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildTidalResultRow(r: TidalApiClient.SearchResult): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val dur = if (r.durationSec > 0) {
            " (%d:%02d)".format(r.durationSec / 60, r.durationSec % 60)
        } else ""
        val info = TextView(this).apply {
            text = "${r.title} — ${r.artist}$dur\n${r.album}"
            setTextColor(0xFFEEEEEE.toInt())
            setTextSize(12f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val btn = Button(this).apply {
            text = "⬇"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(currentPalette.primary)
            setBackgroundColor(currentPalette.selectionBg)
            setOnClickListener { downloadTidalTrack(r, currentTidalQuality()) }
        }
        row.addView(info)
        row.addView(btn)
        return row
    }

    /** Descarga individual delegada en [TidalDownloadService] (foreground). */
    private fun downloadTidalTrack(r: TidalApiClient.SearchResult, quality: String) {
        if (TidalDownloadService.isBusy) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
            return
        }
        tvTidalProgress?.text = "Iniciando descarga ($quality)…"
        tvTidalBatchSummary?.visibility = View.VISIBLE
        tvTidalBatchSummary?.text = "Descarga: ${r.title}"
        pbTidalBatch?.visibility = View.VISIBLE
        pbTidalBatch?.progress = 0
        themeTidalProgressBars()
        if (!TidalDownloadService.startTrack(this, r, quality)) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshLibraryAfterDownload() {
        scanLibrary()
        val saf = prefs.getString("saf_tree_uri", null)
        mainHandler.postDelayed({
            if (saf != null) scanSaFTree(Uri.parse(saf)) else scanLibrary()
        }, 2000)
        // Refresca la sección de playlists descargadas (downloaded_playlists.json).
        mainHandler.postDelayed({ updateDownloadsSection() }, 2500)
    }
}
