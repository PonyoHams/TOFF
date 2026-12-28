package com.amlouwu7.toff.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log

/**
 * Fallback funcional siempre disponible: AudioTrack estándar.
 *
 * - Preserva sample rate y profundidad de bits de origen cuando AudioTrack
 *   los soporta nativamente (16-bit, 24-bit packed, float); convierte solo
 *   como último recurso.
 * - Si hay un DAC USB conectado, lo usa como dispositivo preferido
 *   ([AudioTrack.setPreferredDevice]) aunque el audio pase por el mixer del
 *   sistema (modo [OutputMode.STANDARD]).
 *
 * Anti-cortes (Fase 1.1):
 * - Buffer grande: máx(6x getMinBufferSize, ~300 ms de PCM) para que el
 *   decodificador pueda ir por delante sin vaciar el buffer de hardware.
 * - [AudioTrack.PERFORMANCE_MODE_NONE] explícito (nunca LOW_LATENCY en música:
 *   reduce el buffer y provoca underruns).
 * - Escritura WRITE_BLOCKING en bucle hasta volcar todos los bytes del chunk.
 * - [diagnostics] expone underruns de hardware y buffer real para depuración.
 */
class AudioTrackBackend(private val context: Context) : AudioOutputBackend {

    companion object {
        private const val TAG = "AudioTrackBackend"

        /** Intervalo entre chequeos del watchdog de playbackHeadPosition (ms). */
        private const val WATCHDOG_INTERVAL_MS = 500L

        /** Congelación de la cabeza (ms) que dispara el safeguard tras
         *  [BP] ON->OFF con release USB reciente. */
        private const val WATCHDOG_STALL_MS = 3000L
    }

    override val mode: OutputMode = OutputMode.STANDARD

    override var detail: String = "AudioTrack → salida del sistema"
        private set

    /**
     * true = este open() sigue a un [BP] ON->OFF con release USB reciente
     * (lo arma [com.amlouwu7.toff.engine.PlaybackEngine] vía
     * armPostUsbCloseWatchdog). Habilita el watchdog de
     * playbackHeadPosition: si el HAL MediaTek conserva un
     * AudioALSAPlaybackHandlerUsb muerto, el track queda en
     * PLAYSTATE_PLAYING sin avanzar la cabeza (o getPresentationPosition
     * falla) y el silencio es permanente; el watchdog lo registra con claridad
     * y reintenta stop/flush/play UNA vez para no quedarse colgado.
     */
    @Volatile
    var postUsbCloseWatchdog: Boolean = false

    /** Bytes volcados desde open() (el watchdog sólo vigila la cabeza tras el
     *  primer write: antes no hay nada que deba avanzar). */
    @Volatile
    private var framesWritten: Long = 0L

    @Volatile
    private var watchdogThread: Thread? = null

    /** Diagnóstico del ruteo USB en el último open() (visible en diagnostics()
     *  y en logcat): dispositivo elegido y si setPreferredDevice lo aceptó.
     *  Tras un re-acople de snd-usb-audio, un AudioDeviceInfo obsoleto hace
     *  que setPreferredDevice falle o que el track suene en el sitio equivocado. */
    private var usbDeviceNote: String = "sin abrir"
    private var preferredDeviceApplied: Boolean? = null

    private var track: AudioTrack? = null
    private var sourceEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var targetEncoding: Int? = null // no-null = conversión necesaria
    private var playedEncoding: Int = AudioFormat.ENCODING_PCM_16BIT

    // Guardados para diagnostics()
    private var bufferBytes: Int = 0
    private var bytesPerSecond: Long = 1
    private var diagChannels: Int = 0
    private var diagSampleRate: Int = 0

    override fun isAvailable(): Boolean = true

    override fun open(format: PcmFormat): Boolean {
        close()
        // Fase [audioTrackOpen] de la transición [BP] ON->OFF: duración REAL
        // de la apertura (incluye los reintentos de re-enumeración USB) para
        // el logcat. El engine además registra el t+ desde el release USB.
        val openStartMs = SystemClock.elapsedRealtime()
        return try {
            val native = PcmFormats.nativeEncodingFor(format.pcmEncoding)
            val encoding: Int
            if (native != null) {
                // 8/16/24-packed/float: AudioTrack lo soporta nativo → sin conversión.
                encoding = native
                targetEncoding = null
            } else {
                // Alta precisión no nativa (p. ej. 32-bit int): convertir a FLOAT
                // (preserva >=24-bit de mantisa) en vez de truncar a 16-bit.
                encoding = AudioFormat.ENCODING_PCM_FLOAT
                targetEncoding = encoding
            }
            sourceEncoding = format.pcmEncoding
            playedEncoding = encoding

            val mask = PcmFormats.channelMaskFor(format.channelCount)
            val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, mask, encoding)
            if (minBuf <= 0) return false

            // Buffer anti-underrun con el encoding que SUENA en AudioTrack.
            val frameBytes = maxOf(1, format.channelCount * PcmFormats.bytesPerSample(encoding))
            bytesPerSecond = format.sampleRate.toLong() * frameBytes
            val ms300 = (bytesPerSecond * 300L / 1000L).toInt()
            bufferBytes = maxOf(minBuf * 6, ms300)
            diagChannels = format.channelCount
            diagSampleRate = format.sampleRate

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(encoding)
                .setSampleRate(format.sampleRate)
                .setChannelMask(mask)
                .build()

            val built = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                // NONE explícito: el modo por defecto para música. LOW_LATENCY
                // acorta el buffer y causa cortes; nunca usarlo aquí.
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .build()

            // Tras un re-acople de snd-usb-audio, AudioManager puede tardar
            // cientos de ms en volver a listar la salida USB ("listAudioPorts
            // failed"): reintentar hasta 3 veces (150 ms cada uno) antes de
            // caer a la salida del sistema, donde el DAC quedaría en silencio
            // aparente. Los reintentos NO reconstruyen el AudioTrack (el
            // dispositivo preferente se fija tras construirlo, vía
            // setPreferredDevice).
            var usb = UsbAudioDevices.findUsbOutput(context)
            var usbRetry = 0
            while (usb == null && usbRetry < 3) {
                usbRetry++
                Log.i(TAG, "AudioTrack open: sin salida USB en AudioManager; reintento $usbRetry/3 en 150 ms")
                try {
                    Thread.sleep(150)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                usb = UsbAudioDevices.findUsbOutput(context)
            }
            if (usb != null) {
                // setPreferredDevice devuelve false si el dispositivo no es
                // compatible/ya no existe (p.ej. AudioDeviceInfo obsoleto tras
                // un re-acople de snd-usb-audio): dejar traza clara, porque el
                // track se abrirá pero NO quedará roteado al DAC (silencio
                // aparente).
                val prefOk = try {
                    built.setPreferredDevice(usb)
                } catch (t: Throwable) {
                    Log.w(TAG, "setPreferredDevice(id=${usb.id}) excepción", t)
                    false
                }
                preferredDeviceApplied = prefOk
                usbDeviceNote = "id=${usb.id} type=${usb.type} " +
                    "product=${usb.productName} pref=$prefOk"
                Log.i(TAG, "AudioTrack open: USB elegida -> $usbDeviceNote")
                if (!prefOk) {
                    Log.w(
                        TAG,
                        "setPreferredDevice devolvió false para " +
                            UsbAudioDevices.describeDevice(usb) +
                            " — AudioTrack NO garantizará ruteo al DAC " +
                            "(¿re-acople reciente / dispositivo obsoleto?)"
                    )
                }
                detail = "AudioTrack → USB (${UsbAudioDevices.describeDevice(usb)})" +
                    (if (prefOk) "" else " (preferred device NO aplicado)")
            } else {
                preferredDeviceApplied = null
                usbDeviceNote = "sin salida USB en AudioManager"
                Log.w(
                    TAG,
                    "AudioTrack open: no hay salida USB en AudioManager " +
                        "(¿DAC re-acoplado aún no re-enumerado?) -> salida del sistema"
                )
                detail = "AudioTrack → salida del sistema"
            }

            track = built.apply { play() }
            framesWritten = 0L
            if (postUsbCloseWatchdog) startHeadWatchdog()
            Log.i(
                TAG,
                "AudioTrack transition [audioTrackOpen] OK " +
                    "en ${SystemClock.elapsedRealtime() - openStartMs} ms | $detail"
            )
            true
        } catch (t: Throwable) {
            Log.w(
                TAG,
                "AudioTrack open falló tras ${SystemClock.elapsedRealtime() - openStartMs} ms: " +
                    "${t.javaClass.simpleName}: ${t.message} | usb=$usbDeviceNote"
            )
            track = null
            false
        }
    }

    /**
     * WRITE_BLOCKING en bucle hasta volcar todos los bytes (el overload de 3
     * args es bloqueante por definición). No se descarta ningún byte parcial.
     */
    override fun write(pcm: ByteArray, size: Int): Boolean {
        val t = track ?: return false
        if (size <= 0) return true
        // Sin conversión se vuelca `pcm` TAL CUAL pero sólo `size` bytes: el
        // buffer puede ser más grande que el chunk real (p.ej. pool/ByteArray
        // reutilizado) y escribir data.size mandaría bytes de más al AudioTrack.
        val data: ByteArray
        val len: Int
        if (targetEncoding != null) {
            data = PcmConverter.convert(pcm, size, sourceEncoding, targetEncoding!!)
            len = data.size
        } else {
            data = pcm
            len = size
        }
        return try {
            var off = 0
            while (off < len) {
                val w = t.write(data, off, len - off) // WRITE_BLOCKING
                if (w <= 0) {
                    // ERROR_DEAD_OBJECT / invalid op / dispositivo muerto tras
                    // re-acople: traza con el estado real del track y el ruteo.
                    val st = try {
                        t.state
                    } catch (_: Throwable) {
                        -1
                    }
                    Log.w(
                        TAG,
                        "AudioTrack.write -> $w (state=$st) usb=$usbDeviceNote" +
                            if (postUsbCloseWatchdog) " [BP]->OFF post-release USB" else ""
                    )
                    AudioOutputDiagnostics.append("AudioTrack.write -> $w (state=$st)")
                    return false
                }
                off += w
                framesWritten += w.toLong()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onPausedChanged(paused: Boolean) {
        try {
            val t = track ?: return
            if (paused) t.pause() else t.play()
        } catch (_: Throwable) {
        }
    }

    /** Descarta el buffer de AudioTrack en pausa y reanuda (seek). */
    override fun flush() {
        val t = track ?: return
        try {
            t.pause()
            t.flush()
            t.play()
        } catch (_: Throwable) {
        }
    }

    override fun diagnostics(): String {
        val t = track
        val bufMs = if (bytesPerSecond > 0) bufferBytes * 1000L / bytesPerSecond else 0L
        val underruns = try {
            t?.underrunCount
        } catch (_: Throwable) {
            -1
        }
        val playedName = encodingName(playedEncoding)
        val convNote = if (targetEncoding != null) " conv<-${encodingName(sourceEncoding)}" else ""
        val stateNote = try {
            t?.let { " state=${it.state}" } ?: ""
        } catch (_: Throwable) {
            ""
        }
        val prefNote = when (preferredDeviceApplied) {
            true -> ""
            false -> " | setPreferredDevice FALSE (¿DAC obsoleto tras re-acople?)"
            null -> ""
        }
        return "ch=$diagChannels ${diagSampleRate}Hz $playedName$convNote " +
            "buf=${bufMs}ms underruns=$underruns$stateNote | usb=$usbDeviceNote$prefNote"
    }

    private fun encodingName(enc: Int): String = when (enc) {
        AudioFormat.ENCODING_PCM_16BIT -> "16bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "float"
        AudioFormat.ENCODING_PCM_8BIT -> "8bit"
        AudioFormat.ENCODING_PCM_32BIT -> "32bit"
        else -> "enc$enc"
    }

    /**
     * Watchdog de la ruta [BP] ON->OFF: cada [WATCHDOG_INTERVAL_MS] comprueba
     * que playbackHeadPosition avance mientras el track esté en
     * PLAYSTATE_PLAYING y ya se haya escrito algo. Una congelación de
     * [WATCHDOG_STALL_MS] o más delata un AudioALSAPlaybackHandlerUsb muerto
     * en el HAL MediaTek ("write(), mPcm is NULL!", "getPresentationPosition
     * Failed"): registra Log.w + AudioOutputDiagnostics con claridad y
     * reintenta stop/flush/play UNA vez (destraba un write bloqueado y obliga
     * al HAL a re-preparar el stream) para no quedarse colgado en silencio.
     * Hilo daemon: muere solo al close() o al liberarse el track.
     */
    private fun startHeadWatchdog() {
        stopHeadWatchdog()
        val th = Thread({
            // playbackHeadPosition devuelve int (frames): toda la medición de
            // la cabeza es Int; stallMs (ms acumulados) es Long.
            var lastHead = -2
            var stallMs = 0L
            var warned = false
            var recovered = false
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(WATCHDOG_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                val tr = track ?: return@Thread
                val st = try {
                    tr.state
                } catch (_: Throwable) {
                    -1
                }
                if (st != AudioTrack.PLAYSTATE_PLAYING) {
                    // Pausa/stop: la cabeza no debe avanzar; se reinicia la medición.
                    lastHead = -2
                    stallMs = 0L
                    continue
                }
                if (framesWritten <= 0L) continue // aún no se escribe nada: no es congelación
                val head = try {
                    tr.playbackHeadPosition
                } catch (_: Throwable) {
                    // getPresentationPosition fallando: sospechoso en sí mismo.
                    -1
                }
                if (head >= 0 && head == lastHead) {
                    stallMs += WATCHDOG_INTERVAL_MS
                    if (stallMs >= WATCHDOG_STALL_MS && !warned) {
                        warned = true
                        Log.w(
                            TAG,
                            "Safeguard [BP]->OFF: AudioTrack en PLAYSTATE_PLAYING pero " +
                                "playbackHeadPosition lleva ${stallMs} ms sin avanzar " +
                                "(¿handle muerto del HAL MediaTek? usb=$usbDeviceNote; " +
                                "getPresentationPosition puede fallar)"
                        )
                        AudioOutputDiagnostics.append(
                            "AudioTrack sin avanzar tras [BP] OFF " +
                                "(${stallMs} ms): ¿handle muerto del HAL?"
                        )
                        if (!recovered) {
                            recovered = true
                            Log.i(TAG, "Safeguard: reintentando stop/flush/play del AudioTrack (1 vez)")
                            try {
                                tr.stop()
                                tr.flush()
                                tr.play()
                            } catch (t: Throwable) {
                                Log.w(TAG, "Safeguard stop/flush/play falló", t)
                            }
                            lastHead = -2
                            stallMs = 0L
                        }
                    }
                } else {
                    if (warned) {
                        Log.i(TAG, "Safeguard: playbackHeadPosition avanza de nuevo (stall=${stallMs} ms)")
                    }
                    warned = false
                    stallMs = 0L
                }
                lastHead = head
            }
        }, "ToffAtWatchdog")
        th.isDaemon = true
        th.start()
        watchdogThread = th
    }

    private fun stopHeadWatchdog() {
        watchdogThread?.interrupt()
        watchdogThread = null
    }

    override fun close() {
        stopHeadWatchdog()
        try {
            track?.stop()
        } catch (_: Throwable) {
        }
        try {
            track?.release()
        } catch (_: Throwable) {
        }
        track = null
    }
}
