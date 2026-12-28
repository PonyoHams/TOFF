package com.amlouwu7.toff.audio

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Salida USB audio DIRECTA (estilo UAPP) para DACs UAC1/UAC2 (p. ej. Moondrop
 * FreeDSP), by-passando AudioFlinger/MediaCodec para lograr bit-perfect real.
 *
 * Cómo funciona:
 *  1. [isAvailable]: ¿hay un DAC USB de audio conectado Y con permiso concedido?
 *     (chequeo rápido y sin UI; el selector de backends lo usa por pista).
 *  2. [open]: obtiene [UsbDeviceConnection], hace claim de las interfaces de
 *     audio (desacopla snd-usb-audio), lee el blob de descriptores de
 *     configuración y arranca el motor nativo ([nativeStart]) con el fd + los
 *     descriptores + el formato (sampleRate/canales/bitDepth de origen). El
 *     motor fija la tasa (SET_CUR al Clock Source/endpoint), selecciona el
 *     alternate setting y lanza transferencias ISÓCRONAS.
 *  3. [write]: vuelca el PCM int32 (left-aligned, de FlacNativeDecoder) al ring
 *     buffer nativo ([nativeWrite]); el hilo isócrono lo empaqueta al formato
 *     exacto del DAC (S16_LE/S24_3LE/S32_LE) sin truncar.
 *  4. [close]: [nativeStop] (hace join del hilo iso y cierra el fd dup), libera
 *     las interfaces y cierra la conexión.
 *
 * El permiso USB se pide desde la UI (ver [requestPermission]); [open] sólo
 * informa si falta (devuelve false -> el motor cae a AudioTrackBackend).
 *
 * Clase JNI: com.amlouwu7.toff.audio.UsbDirectBackend
 */
class UsbDirectBackend(private val context: Context) : AudioOutputBackend {

    override val mode: OutputMode = OutputMode.USB_BIT_PERFECT

    @Volatile
    override var detail: String = "USB Direct (DAC no conectado)"
        private set

    /**
     * Profundidad de bits REAL de origen (p. ej. 24 para un FLAC 24-bit). La
     * fija [com.amlouwu7.toff.engine.PlaybackEngine] desde sourceFormat antes
     * de [open]; el motor nativo la usa para elegir el alternate setting sin
     * degradar a 16-bit.
     */
    @Volatile
    var sourceBitDepth: Int = 16

    /** Volumen deseado (0..100). 100 = bit-perfect (sin atenuación). */
    @Volatile
    var volumePercent: Int = 100

    /** true mientras el Feature Unit del DAC está muteado por hardware
     *  ([setHardwareMuted], MediaSession ADJUST_MUTE/TOGGLE_MUTE). */
    @Volatile
    var hardwareMuted: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private var device: UsbDevice? = null
    private var connection: UsbDeviceConnection? = null
    private val claimedIfaces = ArrayList<UsbInterface>()
    @Volatile
    private var handle: Long = 0L
    private val handleLock = Any()
    private var descBlob: ByteArray? = null

    // --- Diagóstico de lectura del descriptor de configuración (open/infoDump) ---

    /** Origen del blob de configuración del último intento: "EP0(idx=N)",
     *  "rawDescriptors" o "—" (se muestra en «Info USB»). */
    @Volatile private var lastConfigDescSource: String = "—"

    /** Motivo detallado del último fallo de [fetchConfigDescriptor]: códigos
     *  EP0 por intento (r/r2 + wValue) y estado de rawDescriptors. Lo consume
     *  failOpen() para que el motivo real llegue a «Info USB». */
    @Volatile private var lastConfigDescFailure: String = "—"

    /** Códigos r/r2 del último intento de [readConfigWith] (telemetría EP0). */
    @Volatile private var lastConfigCodes: String = "—"

    /** Motivo por el que [readConfigFromRawDescriptors] no pudo aportar el blob. */
    @Volatile private var lastRawDescFailure: String = "—"

    // Sesión abierta: se usa para decidir si se puede reutilizar entre pistas
    // (misma tasa/canales/altSetting sin pasar por nativeStop/alt=0/open).
    @Volatile private var openedSampleRate: Int = 0
    @Volatile private var openedChannels: Int = 0
    @Volatile private var activeAltSetting: Int = -1

    // --- JNI (com.amlouwu7.toff.audio.UsbDirectBackend) ---
    private external fun nativeStart(
        fd: Int, descBlob: ByteArray,
        sampleRate: Int, channels: Int, bitDepthSrc: Int
    ): Long
    private external fun nativeWrite(
        handle: Long, pcm: ByteArray, offset: Int, length: Int, seekGen: Long
    ): Int
    private external fun nativeGetUnderruns(handle: Long): Long
    private external fun nativeGetFramesSent(handle: Long): Long
    private external fun nativeGetUrbErrors(handle: Long): Long
    private external fun nativeGetClockRate(handle: Long): Int
    private external fun nativeGetDetail(handle: Long): String
    private external fun nativeGetLastStartError(): String
    private external fun nativeSetVolume(handle: Long, percent: Float): Boolean
    private external fun nativeSetMute(handle: Long, mute: Boolean): Boolean
    private external fun nativeStop(handle: Long)
    private external fun nativeFlush(handle: Long, seekGen: Long)
    private external fun nativeGetAltSetting(handle: Long): Int
    private external fun nativePickAlt(
        descBlob: ByteArray, sampleRate: Int, channels: Int, bitDepthSrc: Int
    ): Int
    private external fun nativeAttachKernelDriver(fd: Int, ifaceNumber: Int): Int
    private external fun nativeSetPaused(handle: Long, paused: Boolean)
    private external fun nativeUsbReset(fd: Int): Int

    companion object {
        private const val TAG = "UsbDirectBackend"
        const val ACTION_USB_PERMISSION = "com.amlouwu7.toff.USB_PERMISSION"

        /** Intentos de GET_DESCRIPTOR(config) por wValue antes de pasar al
         *  siguiente índice / fallback (EP0 puede estar mudo unos ms tras un
         *  USBDEVFS_RESET o un re-acople de snd-usb-audio). */
        private const val CONFIG_DESC_ATTEMPTS = 3

        /** Pausa corta entre reintentos de GET_DESCRIPTOR(config). */
        private const val CONFIG_DESC_RETRY_PAUSE_MS = 100L

        /** ¿Está cargada la librería nativa? (false -> nunca se elige USB). */
        @Volatile
        var nativeAvailable: Boolean = false
            private set

        /** Instante EXACTO (SystemClock.elapsedRealtime) en que terminaron el
         *  último releaseInterface + attachKernelDriver del DAC USB (marcado
         *  justo al concluir el re-acople, dentro de usbTransitionLock). Permite
         *  a PlaybackEngine esperar la re-enumeración por AudioFlinger y el
         *  enfriamiento del HAL MediaTek (~2.1 s de standby que destruye un
         *  AudioALSAPlaybackHandlerUsb zombi con mPcm == NULL) antes de abrir
         *  AudioTrack al pasar a AudioTrack. */
        @Volatile
        var lastReleaseElapsedMs: Long = 0L
            private set

        // --- Telemetría GLOBAL (companion): sobrevive a la instancia. El motor
        // recrea UsbDirectBackend en cada pista y, tras un fallback a otro
        // backend, la instancia anterior ya no existe; «Info USB» imprime estos
        // espejos aunque handle == 0 para saber por qué falló o se cerró. ---

        /** Último error de CUALQUIER instancia (sticky: no se limpia al reintentar). */
        @Volatile
        var lastOpenError: String? = null

        /** Último nativeGetDetail() capturado (open OK, estado FINAL en close(),
         *  o detalle de nativeStart si falló al arrancar). */
        @Volatile
        var lastNativeDetail: String = "—"

        /** Resultado del último open()/close()/fallback: "open OK …",
         *  "open falló: …", "write falló: …", "close(): …", "USB Direct no activo: …". */
        @Volatile
        var lastOpenEvent: String = "—"

        /** Snapshot del resumen de [AudioOutputDiagnostics] en el último evento
         *  USB (fallo/apertura): el fallback puede sobrescribir el global
         *  compartido, pero «Info USB» conserva el estado real del USB. */
        @Volatile
        var lastDiagnostics: String = "—"

        /**
         * Lock GLOBAL que serializa las transiciones USB (open/close/re-acople
         * snd-usb-audio) entre instancias e hilos: el motor recrea
         * [UsbDirectBackend] por pista y el servicio puede reiniciarse mientras
         * el writer anterior aún está cerrando. Evita dos cierres/aperturas
         * solapados sobre el mismo DAC USB (causa de re-acoples fallidos y
         * silencio al repetir el ciclo [BP] ON->OFF).
         */
        private val usbTransitionLock = Any()

        /** true mientras hay una transición USB (open/close/re-acople) en curso. */
        @Volatile
        var usbTransitionActive: Boolean = false
            private set

        /** Informe del último cierre USB: resultado por interfaz de
         *  releaseInterface()/nativeAttachKernelDriver() y URBs en vuelo.
         *  Visible en «Info USB» (telemetría global). */
        @Volatile
        var lastUsbCloseReport: String = "—"
            private set

        /**
         * Registra un fallo ocurrido FUERA de [open] (p. ej. FlacNativeDecoder
         * no pudo preparar un FLAC) para que «Info USB» muestre el motivo real
         * aunque el backend activo sea el fallback.
         */
        fun noteExternalFailure(reason: String) {
            lastOpenError = reason
            lastOpenEvent = "USB Direct no activo: $reason"
            AudioOutputDiagnostics.note(reason)
            lastDiagnostics = AudioOutputDiagnostics.summary()
        }

        init {
            nativeAvailable = try {
                System.loadLibrary("toff_usb_audio")
                true
            } catch (_: Throwable) {
                false
            }
        }

        /** Primer dispositivo USB con alguna interfaz de clase Audio. */
        fun findAudioDevice(mgr: UsbManager?): UsbDevice? {
            mgr ?: return null
            return try {
                mgr.deviceList.values.firstOrNull { dev ->
                    (0 until dev.interfaceCount).any { i ->
                        try {
                            dev.getInterface(i)?.interfaceClass == UsbConstants.USB_CLASS_AUDIO
                        } catch (_: Throwable) {
                            false
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }

        fun hasPermission(mgr: UsbManager?, device: UsbDevice?): Boolean {
            if (mgr == null || device == null) return false
            return try {
                mgr.hasPermission(device)
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Fallback ACOTADO de último recurso: [USBDEVFS_RESET] sobre el DAC
         * (re-enumeración equivalente a una desconexión física). Lo decide
         * [com.amlouwu7.toff.engine.PlaybackEngine] sólo cuando, tras
         * releaseInterface + attachKernelDriver, el DAC sigue presente en
         * UsbManager pero NO se re-enumeró en AudioService/AudioManager, y lo
         * limita a UNA vez por release (el engine lo marca con
         * lastUsbResetForRelease: sin bucles de desconexión).
         *
         * Abre una conexión TEMPORAL dedicada: tras el ioctl el dispositivo se
         * resetea y ese fd queda inservible (se cierra de inmediato). El
         * permiso USB es por VID:PID y sobrevive al reset; el engine vuelve a
         * buscar el dispositivo con [findAudioDevice] tras re-enumerar.
         * Devuelve un resultado legible para el logcat (nunca lanza).
         *
         * [nativeUsbReset] es un external fun de INSTANCIA (mismo patrón JNI
         * ya probado del resto de la clase: se enlaza por thiz), así que se
         * invoca desde una instancia desechable de [UsbDirectBackend] (su
         * constructor sólo guarda el Context y obtiene el UsbManager: sin
         * efectos secundarios ni recursos que liberar).
         *
         * openDevice + USBDEVFS_RESET + close del fd temporal corren dentro de
         * [usbTransitionLock] (con [usbTransitionActive] = true en try/finally):
         * nunca se solapan con open()/releaseConnectionResources() de otra
         * instancia — un reset durante un claim deja el EP0 mudo y el siguiente
         * GET_DESCRIPTOR(config) falla.
         */
        fun resetDevice(context: Context?, mgr: UsbManager?, dev: UsbDevice?): String {
            if (context == null || mgr == null || dev == null) {
                return "sin context/manager/dispositivo"
            }
            if (!nativeAvailable) return "librería nativa no disponible"
            var conn: UsbDeviceConnection? = null
            var result = "—"
            synchronized(usbTransitionLock) {
                usbTransitionActive = true
                try {
                    // val local inmutable: `conn` es un var capturado por el
                    // closure de synchronized(usbTransitionLock) y Kotlin no
                    // permite smart cast sobre él (error de compilación).
                    val opened = mgr.openDevice(dev)
                    conn = opened
                    if (opened == null) {
                        result = "openDevice devolvió null"
                    } else {
                        val fd = try {
                            opened.fileDescriptor
                        } catch (_: Throwable) {
                            -1
                        }
                        if (fd < 0) {
                            result = "fileDescriptor inválido"
                        } else {
                            val rc = UsbDirectBackend(context).callUsbReset(fd)
                            result = if (rc == 0) {
                                "USBDEVFS_RESET ok (re-enumeración en curso)"
                            } else {
                                "USBDEVFS_RESET rc=$rc"
                            }
                        }
                    }
                } catch (t: Throwable) {
                    result = "excepción: ${t.javaClass.simpleName}: ${t.message}"
                } finally {
                    try {
                        conn?.close()
                    } catch (_: Throwable) {
                    }
                    usbTransitionActive = false
                }
            }
            return result
        }

        /**
         * Pide permiso USB para [device] mostrando el diálogo del sistema. El
         * resultado llega por un BroadcastReceiver de un solo uso (registered
         * con RECEIVER_NOT_EXPORTED en Android 13+) usando un PendingIntent
         * FLAG_MUTABLE en Android 12+ (el sistema añade EXTRA_PERMISSION_GRANTED).
         */
        fun requestPermission(
            context: Context,
            device: UsbDevice,
            onResult: ((Boolean) -> Unit)? = null
        ) {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            if (mgr == null) {
                onResult?.invoke(false)
                return
            }
            if (mgr.hasPermission(device)) {
                onResult?.invoke(true)
                return
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_IMMUTABLE
            }
            val pi = PendingIntent.getBroadcast(
                context, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                piFlags
            )
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    try {
                        ctx.unregisterReceiver(this)
                    } catch (_: Throwable) {
                    }
                    val granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false
                    )
                    onResult?.invoke(granted)
                }
            }
            val filter = IntentFilter(ACTION_USB_PERMISSION)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "registerReceiver(usb permission)", t)
                onResult?.invoke(false)
                return
            }
            try {
                mgr.requestPermission(device, pi)
            } catch (se: SecurityException) {
                Log.w(TAG, "requestPermission SecurityException", se)
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: Throwable) {
                }
                onResult?.invoke(false)
            } catch (t: Throwable) {
                Log.w(TAG, "requestPermission", t)
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: Throwable) {
                }
                onResult?.invoke(false)
            }
        }
    }

    override fun isAvailable(): Boolean {
        if (!nativeAvailable) return false
        val mgr = usbManager ?: return false
        val dev = findAudioDevice(mgr) ?: return false
        return hasPermission(mgr, dev)
    }

    /**
     * Registra un fallo de [open]: espeja el error a la telemetría GLOBAL del
     * companion (visible en «Info USB» incluso tras el fallback a otro backend)
     * y lo anota en [AudioOutputDiagnostics]. Devuelve false para usarlo como
     * `return` directo en cada ruta de fallo.
     */
    private fun failOpen(reason: String): Boolean {
        lastError = reason
        lastOpenError = reason
        lastOpenEvent = "open falló: $reason"
        AudioOutputDiagnostics.note(reason)
        lastDiagnostics = AudioOutputDiagnostics.summary()
        return false
    }

    /** Puente de instancia hacia el external [nativeUsbReset] (USBDEVFS_RESET,
     *  fallback acotado de re-enumeración): lo usa [resetDevice] del companion
     *  desde una instancia desechable. Mantiene el patrón JNI de INSTANCIA
     *  (enlace por thiz) idéntico al resto de external funs de la clase. */
    private fun callUsbReset(fd: Int): Int = nativeUsbReset(fd)

    /**
     * Libera handle nativo, claims y conexión USB sin tocar la telemetría
     * (para limpiar fallos dentro de open() sin pisar lastOpenEvent). Con
     * [captureDetail]/[markClosed] replica la telemetría de [close].
     */
    private fun releaseConnectionResources(
        captureDetail: Boolean = false,
        markClosed: Boolean = false
    ) {
        // Fase [release]: marca temporal para el log de la transición
        // (releaseInterface + attachKernelDriver encadenados SIN pausa). Esta
        // liberación corre en el hilo dedicado ToffWriter (nunca en el hilo de
        // UI) y está serializada por usbTransitionLock: el toque del sistema/
        // UI que dispara createAudioPatch en flags 4 (T_FAST) no puede solapar
        // dos cierres, sólo correr en paralelo (lo gestiona el margen de
        // asentamiento del HAL en PlaybackEngine antes de abrir AudioTrack).
        val releaseStartMs = SystemClock.elapsedRealtime()
        val h = synchronized(handleLock) {
            val cur = handle
            if (cur != 0L && captureDetail) {
                try {
                    lastNativeDetail = nativeGetDetail(cur)
                } catch (_: Throwable) {
                }
            }
            handle = 0L
            cur
        }
        if (h != 0L) {
            try {
                nativeStop(h) // join hilo iso + mute/alt0 + close fd dup
            } catch (_: Throwable) {
            }
            if (markClosed) lastOpenEvent = "close(): sesión USB activa cerrada"
        }
        // URBs en vuelo al parar (del detalle FINAL capturado EN ESTA llamada
        // antes de nativeStop: campo "urbSubmitted=<urbActive>/<total>"). >0 en
        // cierres repetidos = el motor salió sin drenar (sospechoso del bug;
        // nativeStop lo precisa en logcat). Si no hubo handle ni captura, "?".
        val urbsInFlight = if (h != 0L && captureDetail) {
            Regex("urbSubmitted=(\\d+)/")
                .find(lastNativeDetail)?.groupValues?.getOrNull(1) ?: "?"
        } else {
            "?"
        }
        val conn = connection
        connection = null
        val ifaces = ArrayList(claimedIfaces)
        claimedIfaces.clear()
        if (conn != null) {
            val report = StringBuilder()
            // Lock GLOBAL: este cierre (release + USBDEVFS_CONNECT) nunca se
            // solapa con otra open/close sobre el mismo DAC.
            synchronized(usbTransitionLock) {
                usbTransitionActive = true
                try {
                    // 1) Liberar TODAS las interfaces — AudioStreaming OUT
                    //    (subclass 0x02) primero y AudioControl (0x01) después
                    //    — antes de pedir USBDEVFS_CONNECT: si AS siguiera
                    //    reclamada cuando snd-usb-audio haga probe en AC,
                    //    fallaría con EBUSY. Orden explícito por subclass (no
                    //    sólo por orden de claim) para DACs compuestos.
                    val releaseOrder = ifaces.sortedWith(
                        compareBy({ if (it.interfaceSubclass == 0x02) 0 else 1 }, { it.id })
                    )
                    for (intf in releaseOrder) {
                        val relOk = try {
                            conn.releaseInterface(intf)
                        } catch (t: Throwable) {
                            Log.w(TAG, "releaseInterface(id=${intf.id}) error", t)
                            false
                        }
                        report.append(if (relOk) "R${intf.id}:ok " else "R${intf.id}:FAIL ")
                        Log.i(
                            TAG,
                            "USB: releaseInterface(id=${intf.id} sub=${intf.interfaceSubclass}" +
                                " alt=${intf.alternateSetting}) ok=$relOk"
                        )
                    }
                    if (releaseOrder.isNotEmpty()) {
                        // SIN pausa entre releaseInterface y el re-acople: el HAL
                        // MediaTek (FIIO QX13) dispara createOrUpdatePatch/flag 4
                        // ~22-26 ms antes de que termine releaseInterface(iface=1);
                        // cualquier pausa alarga la ventana en que la interfaz
                        // sigue reclamada y provoca "proxy_prepare fail, ret -22"
                        // con mPcm == NULL (AudioALSAPlaybackHandlerUsb zombi
                        // hasta el standby ~2.1 s). Se encadena lo más rápido posible.
                        // 2) Re-acoplar el driver del kernel (snd-usb-audio)
                        //    antes de cerrar conn.fileDescriptor para que
                        //    Android/AudioFlinger recupere el DAC sin
                        //    desconectarlo físicamente. AudioControl (0x01)
                        //    primero: enlaza todo el card de una vez.
                        val connectOrder = ifaces.sortedBy {
                            if (it.interfaceSubclass == 0x01) 0 else 1
                        }
                        val fd = try {
                            conn.fileDescriptor
                        } catch (_: Throwable) {
                            -1
                        }
                        if (nativeAvailable && fd >= 0) {
                            val reattachedIds = HashSet<Int>()
                            for (intf in connectOrder) {
                                if (!reattachedIds.add(intf.id)) continue
                                val rc = try {
                                    nativeAttachKernelDriver(fd, intf.id)
                                } catch (t: Throwable) {
                                    Log.w(TAG, "attachKernelDriver(id=${intf.id}) error", t)
                                    -1
                                }
                                report.append(
                                    when {
                                        rc > 0 -> "C${intf.id}:bound "
                                        rc == 0 -> "C${intf.id}:nodrv "
                                        else -> "C${intf.id}:err$rc "
                                    }
                                )
                                Log.i(
                                    TAG,
                                    "USB: attachKernelDriver(iface=${intf.id}) rc=$rc " +
                                        "(1=acoplada 0=sin driver <0=-errno)"
                                )
                            }
                        } else {
                            report.append("C:sin-fd/native-no-disp ")
                            Log.w(TAG, "USB: re-acople omitido (nativeAvailable=$nativeAvailable fd=$fd)")
                        }
                    }
                    // Timestamp EXACTO de fin de releaseInterface +
                    // attachKernelDriver: se marca JUSTO al terminar el
                    // re-acople (dentro del usbTransitionLock, no antes ni
                    // después de conn.close()). PlaybackEngine lo usa como
                    // t=0 de la transición: margen de asentamiento del HAL
                    // MediaTek (standby ~2.1-2.3 s del flags 4 transitorio que
                    // dispara un toque de UI durante la liberación) antes de
                    // abrir AudioTrack / correr el force-reset HiFi.
                    if (ifaces.isNotEmpty()) {
                        lastReleaseElapsedMs = SystemClock.elapsedRealtime()
                        Log.i(
                            TAG,
                            "USB transition [release+attachKernelDriver] DONE " +
                                "total=${lastReleaseElapsedMs - releaseStartMs} ms " +
                                "(t=0 de la transición; UsbAlsaManager: alsaFileAdded " +
                                "se dispara tras este punto)"
                        )
                    }
                    // Sólo sobrescribir el informe REAL del último cierre cuando
                    // hubo cierre de verdad (markClosed) o interfaces reclamadas:
                    // una limpieza rápida tras un fallo de openLocked() (sin
                    // handle ni ifaces) no debe pisar el último informe con un
                    // "urbsEnVuelo=?" espurio.
                    if (markClosed || ifaces.isNotEmpty()) {
                        lastUsbCloseReport =
                            "urbsEnVuelo=$urbsInFlight ${report.toString().trim()}".trim()
                        Log.i(TAG, "USB close: $lastUsbCloseReport")
                    } else {
                        Log.i(
                            TAG,
                            "USB: limpieza rápida sin cierre real " +
                                "(markClosed=$markClosed ifaces=0); lastUsbCloseReport intacto"
                        )
                    }
                } finally {
                    usbTransitionActive = false
                }
                try {
                    conn.close()
                } catch (_: Throwable) {
                }
            }
            if (ifaces.isNotEmpty()) {
                if (markClosed && h != 0L) {
                    lastOpenEvent =
                        "close(): sesión USB cerrada y driver re-acoplado | $lastUsbCloseReport"
                }
            }
        }
        device = null
        descBlob = null
        openedSampleRate = 0
        openedChannels = 0
        activeAltSetting = -1
    }

    override fun open(format: PcmFormat): Boolean {
        close() // limpia estado previo (handle/conexión)
        // Serialización GLOBAL de la transición USB: claim/nativeStart de esta
        // apertura nunca se solapan con el close/re-acople de otra instancia
        // (motor por pista, servicio reiniciado, [BP] alternado dos veces).
        var result = false
        synchronized(usbTransitionLock) {
            usbTransitionActive = true
            try {
                result = openLocked(format)
            } finally {
                usbTransitionActive = false
            }
        }
        return result
    }

    private fun openLocked(format: PcmFormat): Boolean {
        lastError = null
        if (!nativeAvailable) return failOpen("librería nativa toff_usb_audio no disponible")
        val mgr = usbManager ?: return failOpen("UsbManager no disponible")
        val dev = findAudioDevice(mgr) ?: return failOpen("no hay DAC USB de audio conectado")
        if (!hasPermission(mgr, dev)) {
            return failOpen("falta permiso USB — toca «USB Direct» para concederlo")
        }
        device = dev
        return try {
            val conn = mgr.openDevice(dev)
            if (conn == null) {
                releaseConnectionResources()
                return failOpen("openDevice devolvió null")
            }
            connection = conn
            val blob = fetchConfigDescriptor(conn, dev)
            if (blob == null || blob.isEmpty()) {
                // Detalle REAL del fallo (códigos EP0 por intento + estado de
                // rawDescriptors): justo tras un release/USBDEVFS_RESET el EP0
                // puede estar mudo y «GET_DESCRIPTOR(config) falló» a secas no
                // dice por qué fallaron EP0 ni el fallback TLV.
                val why = lastConfigDescFailure.takeIf { it.isNotBlank() && it != "—" }
                releaseConnectionResources()
                return failOpen(
                    if (why != null) "GET_DESCRIPTOR(config) falló — $why"
                    else "GET_DESCRIPTOR(config) falló (blob vacío)"
                )
            }
            descBlob = blob
            if (!claimAudioInterfaces(conn, dev)) {
                releaseConnectionResources()
                return failOpen("claimInterface falló (¿interfaz de micrófono / ocupada?)")
            }
            val fd = conn.fileDescriptor
            if (fd < 0) {
                releaseConnectionResources()
                return failOpen("fileDescriptor inválido ($fd)")
            }
            val h = nativeStart(fd, blob, format.sampleRate, format.channelCount, sourceBitDepth)
            if (h <= 0L) {
                val nativeErr = try {
                    nativeGetLastStartError()
                } catch (_: Throwable) {
                    null
                }
                if (!nativeErr.isNullOrBlank() && nativeErr != "—") {
                    lastNativeDetail = nativeErr
                }
                releaseConnectionResources()
                return failOpen("nativeStart err=$h (${nativeErr ?: "sin alternate setting para " +
                    "${format.sampleRate}Hz/${format.channelCount}ch/${sourceBitDepth}bit"})")
            }
            synchronized(handleLock) {
                handle = h
                openedSampleRate = format.sampleRate
                openedChannels = format.channelCount
                activeAltSetting = try {
                    nativeGetAltSetting(h)
                } catch (_: Throwable) {
                    -1
                }
            }
            // nativeStart ya muteó el FU, pasó por alt 0, aplicó el alt/rate
            // destino, esperó la estabilización (~25 ms) y arrancó los URBs:
            // recién ahora es seguro aplicar UNMUTE (Mute=0) + volumen HW.
            // 100% envía 0 dB (bit-perfect). En DACs sin Feature Unit devuelve
            // false de forma benigna (no hay volumen HW).
            val okVol = nativeSetVolume(h, volumePercent / 100f)
            val nd = nativeGetDetail(h)
            detail = "USB Direct (Bit-Perfect) — $nd • ${deviceName(dev)}"
            lastNativeDetail = nd
            lastOpenEvent =
                "open OK ${format.sampleRate}Hz/${format.channelCount}ch/${sourceBitDepth}bit"
            AudioOutputDiagnostics.note("USB Direct activo: $nd")
            if (!okVol) {
                // Distinguir "DAC sin Feature Unit" (benigno: no hay volumen HW)
                // de "FU presente pero ningún SET_CUR se aplicó": esto último
                // DEBE quedar como error real en la telemetría (si no, el
                // FreeDSP puede reproducir en silencio sin rastro).
                val hasHwFu = Regex("\\bfpu=(\\d+)").find(nd)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { it > 0 } == true
                if (volumePercent < 100 || hasHwFu) {
                    val msg = if (hasHwFu) {
                        "volumen/unmute HW no aplicado (${volumePercent}%): $nd"
                    } else {
                        "volumen HW no aplicado (${volumePercent}%): $nd"
                    }
                    lastError = msg
                    lastOpenError = msg
                    lastOpenEvent = "open parcial: $msg"
                    AudioOutputDiagnostics.append(msg)
                } else {
                    AudioOutputDiagnostics.append("sin Feature Unit / unmute HW no aplicable")
                }
            }
            lastDiagnostics = AudioOutputDiagnostics.summary()
            true
        } catch (se: SecurityException) {
            releaseConnectionResources()
            failOpen("SecurityException: ${se.message}")
        } catch (t: Throwable) {
            releaseConnectionResources()
            failOpen("open: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Vuelca el PCM int32 (little-endian, left-aligned) al ring nativo. Bloquea
     * (con tope) mientras el ring esté lleno: el hilo isócrono lo drena a tasa
     * real, lo que provee el pacing/anti-cortes. false = error o motor parado.
     */
    override fun write(pcm: ByteArray, size: Int): Boolean =
        writeInternal(pcm, size, -1L)

    /**
     * Escribe [pcm] etiquetado con la generación de seek [seekGen]. El motor
     * nativo aborta (-3) si llegó un flush más nuevo, incluso si el seek ya
     * se aplicó antes de entrar aquí.
     */
    fun writeForSeekGeneration(pcm: ByteArray, size: Int, seekGen: Long): Boolean =
        writeInternal(pcm, size, seekGen)

    private fun writeInternal(pcm: ByteArray, size: Int, seekGen: Long): Boolean {
        val h = handle
        if (h == 0L) {
            lastError = "USB Direct sin handle (motor cerrado)"
            lastOpenError = lastError
            lastOpenEvent = "write falló: $lastError"
            return false
        }
        if (size <= 0) return true
        var off = 0
        var idleSpins = 0
        while (off < size) {
            var exception: String? = null
            val w = try {
                nativeWrite(h, pcm, off, size - off, seekGen)
            } catch (t: Throwable) {
                exception = "${t.javaClass.simpleName}: ${t.message}"
                -1
            }
            if (w > 0) {
                off += w
                idleSpins = 0
                continue
            }
            if (w == -3) {
                // Flush nativo (seek/cambio de pista): no es un fallo del DAC.
                Log.d(TAG, "nativeWrite abortado por flush/seek")
                return false
            }
            if (w < 0) {
                lastError = when {
                    exception != null -> "nativeWrite excepción ($exception)"
                    w == -12 -> "nativeWrite err=-12 (sin memoria)"
                    else -> "nativeWrite err=$w (motor parado)"
                }
                lastOpenError = lastError
                lastOpenEvent = "write falló: $lastError"
                return false
            }
            // w == 0: ring lleno momentáneamente; espera a que el iso drene.
            idleSpins++
            if (idleSpins > 600) { // ~600 ms sin progreso
                lastError = "write timeout (ring lleno / DAC no drena)"
                lastOpenError = lastError
                lastOpenEvent = "write falló: $lastError"
                return false
            }
            try {
                Thread.sleep(1)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                lastError = "write interrumpido (hilo detenido)"
                lastOpenError = lastError
                lastOpenEvent = "write falló: $lastError"
                return false
            }
        }
        return true
    }

    override fun onPausedChanged(paused: Boolean) {
        // En pausa el decodificador deja de producir; el ring drena y los URBs
        // se quedan sin datos (silencio). No se paran los URBs para evitar clics.
        // Se avisa al motor nativo: en pausa (y durante la ventana de gracia
        // posterior al resume/flush-seek) el silencio del ring es INTENCIONAL
        // y iso_thread no debe contarlo como underrun real (antes: underruns=285
        // en una sesión con pausas/seek, sin urbErrors).
        synchronized(handleLock) {
            val h = handle
            if (h != 0L) {
                try {
                    nativeSetPaused(h, paused)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** ¿Hay una sesión USB nativa abierta y el DAC sigue presente/permiso? */
    fun isSessionActive(): Boolean {
        if (handle == 0L || connection == null || descBlob == null) return false
        return try {
            hasPermission(usbManager, device)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * ¿Se puede reutilizar la sesión abierta para [format] sin
     * nativeStop/close/open/alt=0? Requiere misma tasa, canales y que
     * toff_pick_alt elija el MISMO alternate setting para [bitDepth].
     * (En DACs como FreeDSP 16-bit y 24-bit comparten alt/subslot=4.)
     */
    fun canReuseFor(format: PcmFormat, bitDepth: Int): Boolean {
        val h = handle
        if (h == 0L || connection == null) return false
        val blob = descBlob ?: return false
        if (format.sampleRate != openedSampleRate ||
            format.channelCount != openedChannels
        ) return false
        val mgr = usbManager ?: return false
        val dev = device ?: return false
        if (!hasPermission(mgr, dev)) return false
        val stillConnected = try {
            mgr.deviceList.values.any {
                it.deviceId == dev.deviceId && it.deviceName == dev.deviceName
            }
        } catch (_: Throwable) {
            true
        }
        if (!stillConnected) return false
        val targetAlt = try {
            nativePickAlt(blob, format.sampleRate, format.channelCount, bitDepth)
        } catch (_: Throwable) {
            -1
        }
        if (targetAlt <= 0) return false
        val curAlt = activeAltSetting
        if (curAlt <= 0 || targetAlt != curAlt) return false
        return true
    }

    /**
     * Descarta el audio ya encolado en el ring nativo (seek / reutilización de
     * sesión). Seguro desde cualquier hilo: solo marca un flag atómico que el
     * hilo iso aplica en microsegundos y despierta cualquier nativeWrite.
     */
    override fun flush() {
        // Sincroniza con releaseConnectionResources/open: el handle no puede
        // liberarse (nativeStop/free del Engine) mientras nativeFlush lo usa.
        synchronized(handleLock) {
            val h = handle
            if (h == 0L) return
            try {
                nativeFlush(h, -1L)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Flush de seek: además de vaciar el ring (con mini fade), fija la
     * generación mínima [seekGen] para que cualquier write de una posición
     * anterior que entre después sea abortado por el motor nativo.
     */
    fun flushForSeek(seekGen: Long) {
        synchronized(handleLock) {
            val h = handle
            if (h == 0L) return
            try {
                nativeFlush(h, seekGen)
            } catch (_: Throwable) {
            }
        }
    }

    override fun diagnostics(): String {
        synchronized(handleLock) {
            val h = handle
            if (h == 0L) return lastError ?: "sin abrir"
            return buildString {
                append(nativeGetDetail(h))
                append(" | underruns=").append(nativeGetUnderruns(h))
                append(" frames=").append(nativeGetFramesSent(h))
                append(" urbErr=").append(nativeGetUrbErrors(h))
                append(" clock=").append(nativeGetClockRate(h)).append("Hz")
                if (volumePercent < 100) append(" | vol=${volumePercent}% (ya NO bit-perfect)")
                if (lastError != null) append(" | err=").append(lastError)
            }
        }
    }

    // --- Volumen hardware: serialización + coalescing "latest wins" ---
    //
    // fu_set_volume() nativo ejecuta hasta 6 USBDEVFS_CONTROL síncronos
    // (cada uno con timeout de 1 s): NUNCA debe correr en el hilo llamador
    // (main thread del servicio / callback Binder del MediaSession). Todo
    // pasa por [volumeExecutor] (hilo único dedicado, daemon): si llegan
    // varios valores mientras hay una transferencia en curso, los
    // intermedios se descartan y sólo se aplica el ÚLTIMO porcentaje
    // solicitado. El estado @Volatile [volumePercent] conserva siempre el
    // último valor pedido (open() lo reaplica al abrir la sesión).

    // corePoolSize=0 + keepAlive 30 s: el hilo muerto se libera cuando no hay
    // trabajo (el motor recrea UsbDirectBackend por pista: un core thread
    // fijo por instancia sería una fuga de hilos).
    private val volumeExecutor = ThreadPoolExecutor(
        0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        { r -> Thread(r, "ToffUsbVolume").apply { isDaemon = true } }
    )
    private val volumeLock = Any()

    /** Último porcentaje encolado para el hardware (-1 = nada pendiente). */
    @Volatile
    private var volumePendingPercent: Int = -1

    /** true mientras hay una tarea del worker encolada/ejecutándose: evita
     *  encolar dos veces (protegida por [volumeLock]). */
    private var volumeWorkerActive: Boolean = false

    /** Worker del executor: drena [volumePendingPercent] aplicando sólo el
     *  último valor (coalescing). Sale cuando no hay trabajo pendiente. */
    private val volumeWorker = Runnable {
        var lastSent = Int.MIN_VALUE
        while (true) {
            val target: Int = synchronized(volumeLock) {
                if (volumePendingPercent == lastSent) {
                    volumeWorkerActive = false
                    // Re-comprobación bajo el MISMO lock: si setVolume()
                    // encoló un valor nuevo entre soltar "active" y salir,
                    // hay trabajo que hacer.
                    if (volumePendingPercent == lastSent) {
                        return@Runnable
                    }
                }
                volumePendingPercent
            }
            applyVolumeToHardware(target)
            lastSent = target
        }
    }

    /** Ajusta el volumen por hardware (Feature Unit). 100 = bit-perfect.
     *  NO bloquea: encola al executor dedicado con coalescing "latest wins". */
    fun setVolume(percent: Int) {
        val v = percent.coerceIn(0, 100)
        volumePercent = v
        val shouldStart: Boolean = synchronized(volumeLock) {
            volumePendingPercent = v
            if (volumeWorkerActive) {
                false // el worker en curso recogerá este valor (latest wins)
            } else {
                volumeWorkerActive = true
                true
            }
        }
        if (shouldStart) volumeExecutor.execute(volumeWorker)
    }

    /** Ejecuta nativeSetVolume en el hilo del executor (nunca en el del
     *  llamador). Un false o una excepción se registran en Log.w y en
     *  [AudioOutputDiagnostics]: ya no se silencian. */
    private fun applyVolumeToHardware(percent: Int) {
        var ok = false
        var threw: Throwable? = null
        synchronized(handleLock) {
            val h = handle
            if (h == 0L) {
                // Sesión no abierta (o ya cerrada): el valor queda en
                // [volumePercent] y open() lo reaplica al abrir la sesión.
                return
            }
            try {
                ok = nativeSetVolume(h, percent / 100f)
            } catch (t: Throwable) {
                threw = t
            }
        }
        if (threw != null) {
            Log.w(TAG, "nativeSetVolume($percent%) lanzó excepción", threw)
            AudioOutputDiagnostics.append(
                "volumen HW ${percent}% excepción: ${threw!!.javaClass.simpleName}: ${threw!!.message}"
            )
            return
        }
        if (ok) return
        // false: distinguir "DAC sin Feature Unit" (benigno: no hay volumen HW)
        // de "FU presente pero ningún SET_CUR se aplicó" (error real que DEBE
        // quedar visible en la telemetría).
        val nd = try {
            synchronized(handleLock) {
                val h = handle
                if (h != 0L) nativeGetDetail(h) else "—"
            }
        } catch (_: Throwable) {
            "—"
        }
        val hasHwFu = Regex("\\bfpu=(\\d+)").find(nd)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { it > 0 } == true
        Log.w(TAG, "nativeSetVolume($percent%) devolvió false (fpu=${if (hasHwFu) "sí" else "no"})")
        if (hasHwFu || percent < 100) {
            AudioOutputDiagnostics.append("volumen HW ${percent}% no aplicado: $nd")
        }
    }

    /** Mute/unmute del Feature Unit (ADJUST_MUTE/UNMUTE/TOGGLE_MUTE del
     *  MediaSession). También encola al executor dedicado (serializado con
     *  el volumen) y registra el resultado en vez de silenciarlo. */
    fun setHardwareMuted(muted: Boolean) {
        hardwareMuted = muted
        volumeExecutor.execute {
            synchronized(handleLock) {
                val h = handle
                if (h == 0L) {
                    // Sin sesión: no hay FU que mute. El estado queda en
                    // [hardwareMuted]; open() no lo re-aplica (el motor
                    // arranca muteado y nativeSetVolume lo despeja).
                    Log.w(TAG, "setHardwareMuted($muted) sin sesión USB activa")
                    return@synchronized
                }
                try {
                    val ok = nativeSetMute(h, muted)
                    if (!ok) {
                        Log.w(TAG, "nativeSetMute($muted) devolvió false (¿sin Feature Unit?)")
                        AudioOutputDiagnostics.append("mute HW $muted no aplicado")
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "nativeSetMute($muted) lanzó excepción", t)
                    AudioOutputDiagnostics.append(
                        "mute HW $muted excepción: ${t.javaClass.simpleName}: ${t.message}"
                    )
                }
            }
        }
    }

    /**
     * Telemetría GLOBAL del companion (sobrevive a close()/fallback): por qué
     * falló o se cerró UsbDirectBackend la última vez, el último detalle del
     * motor nativo y el diagnóstico de salida compartido. Se imprime en
     * «Info USB» incluso con handle == 0.
     */
    private fun appendGlobalTelemetry(sb: StringBuilder) {
        sb.append("lastOpenError: ").append(lastOpenError ?: "—").append('\n')
        sb.append("lastOpen/close: ").append(lastOpenEvent).append('\n')
        sb.append("lastNativeDetail: ").append(lastNativeDetail).append('\n')
        sb.append("lastDiagnostics: ").append(lastDiagnostics).append('\n')
        sb.append("lastUsbClose: ").append(lastUsbCloseReport).append('\n')
        sb.append("usbTransitionActive: ").append(usbTransitionActive).append('\n')
        sb.append("diagnostics: ").append(AudioOutputDiagnostics.summary()).append('\n')
    }

    /**
     * Volcado para el botón «Info USB»: identificación, permiso, interfaces /
     * endpoints (API Java), detalle del motor nativo, último error y el blob de
     * descriptores de configuración en hex. Es autónomo: si no hay una sesión
     * USB activa, abre una conexión temporal sólo para leer el descriptor
     * (GET_DESCRIPTOR no requiere claimInterface) y la cierra.
     */
    fun infoDump(): String {
        val sb = StringBuilder()
        sb.append("=== INFO USB DIRECT ===\n")
        val mgr = usbManager
        sb.append("nativeAvailable: ").append(nativeAvailable).append('\n')
        val dev = device ?: findAudioDevice(mgr)
        if (dev == null) {
            sb.append("sin dispositivo USB de audio conectado\n")
            sb.append("lastError: ").append(lastError ?: lastOpenError ?: "—").append('\n')
            appendGlobalTelemetry(sb)
            return sb.toString()
        }
        sb.append("dispositivo: ").append(deviceName(dev)).append('\n')
        sb.append("VID:PID: ")
            .append(String.format("%04x", dev.vendorId))
            .append(':')
            .append(String.format("%04x", dev.productId)).append('\n')
        sb.append("permiso: ").append(hasPermission(mgr, dev)).append('\n')
        sb.append("interfaces: ").append(dev.interfaceCount).append('\n')
        for (i in 0 until dev.interfaceCount) {
            try {
                val intf = dev.getInterface(i) ?: continue
                sb.append("  iface[$i] class=").append(intf.interfaceClass)
                    .append(" subclass=").append(intf.interfaceSubclass)
                    .append(" proto=").append(intf.interfaceProtocol)
                    .append(" alt=").append(intf.alternateSetting)
                    .append(" eps=").append(intf.endpointCount).append('\n')
                for (j in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(j) ?: continue
                    sb.append("    ep addr=0x").append(String.format("%02x", ep.address))
                        .append(" attr=0x").append(String.format("%02x", ep.attributes))
                        .append(" maxPacket=").append(ep.maxPacketSize)
                        .append(" interval=").append(ep.interval).append('\n')
                }
            } catch (_: Throwable) {
            }
        }
        val nativeLine = synchronized(handleLock) {
            val h = handle
            if (h != 0L) {
                try {
                    nativeGetDetail(h)
                } catch (_: Throwable) {
                    "motor activo (sin detalle)"
                }
            } else {
                "motor parado"
            }
        }
        sb.append("native: ").append(nativeLine).append('\n')
        sb.append("lastError: ").append(lastError ?: lastOpenError ?: "—").append('\n')
        appendGlobalTelemetry(sb)
        // Blob de descriptores: caché de la sesión activa o lectura temporal.
        var blob = descBlob
        if (blob == null) {
            var tempConn: UsbDeviceConnection? = null
            try {
                tempConn = mgr?.openDevice(dev)
                if (tempConn != null) blob = fetchConfigDescriptor(tempConn, dev)
            } catch (_: Throwable) {
            }
            try {
                tempConn?.close()
            } catch (_: Throwable) {
            }
        }
        if (blob != null) {
            sb.append("config descriptor (").append(blob.size).append(" bytes, origen=")
                .append(lastConfigDescSource).append(") hex:\n")
            sb.append(hexDump(blob))
        } else {
            val why = lastConfigDescFailure.takeIf { it.isNotBlank() && it != "—" }
            sb.append("config descriptor: (no se pudo leer")
                .append(if (why != null) " — $why" else "")
                .append(")\n")
        }
        return sb.toString()
    }

    override fun close() {
        // Captura el estado FINAL del motor (frames/urbErr/urbSubmitted/
        // errSetIf/...) antes de pararlo: «Info USB» lo mostrará como
        // lastNativeDetail aunque la sesión ya no exista (fallback/cierre).
        // Sin handle no se toca lastOpenEvent: conserva el último "open falló"
        // (el fallback llama close() justo tras un open fallido).
        releaseConnectionResources(captureDetail = true, markClosed = true)
    }

    // --- internos ---

    /**
     * Reclama SÓLO las interfaces necesarias para la reproducción: AudioControl
     * (subclass 0x01, controles de clock/volumen) y AudioStreaming OUT
     * (subclass 0x02 con endpoint isócrono OUT). SALTA el AudioStreaming IN
     * (micrófono) para no desacoplar/estorbar la interfaz de captura, y
     * deduplica por [UsbInterface.getId] (nunca reclamar el mismo id dos veces).
     *
     * CLAVE: [UsbDevice.getInterface] expone TODOS los alternate settings; el
     * primer descriptor de una interfaz AS suele ser alt 0 (sin endpoints). El
     * id se marca como visto SÓLO cuando el descriptor sirve (AS con EP OUT),
     * para no saltarse alt 1/2/3 y dejar la interfaz AS OUT sin reclamar.
     */
    private fun claimAudioInterfaces(conn: UsbDeviceConnection, dev: UsbDevice): Boolean {
        var claimedAc = false
        var sawAsOut = false
        var claimedAsOut = false
        val seenIds = HashSet<Int>()
        for (i in 0 until dev.interfaceCount) {
            try {
                val intf = dev.getInterface(i) ?: continue
                if (intf.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
                val id = intf.id
                if (seenIds.contains(id)) continue
                val sub = intf.interfaceSubclass
                val want = when (sub) {
                    0x01 -> true // AudioControl: clock source + feature unit
                    0x02 -> hasOutEndpoint(intf) // AS: sólo con EP OUT (salida)
                    else -> false // MIDI/vendor: no tocar
                }
                if (!want) continue
                // Si este alt no sirve (p.ej. alt 0 sin EP OUT), NO se marca el
                // id: el siguiente alt de la misma interfaz sí podrá reclamarse.
                seenIds.add(id)
                if (sub == 0x02) sawAsOut = true
                // force=true: desacopla snd-usb-audio y deja la interfaz en
                // exclusive para usbdevfs (ioctls isócronos). Reintentos breves
                // por si snd-usb-audio/AudioFlinger aún está soltando el DAC
                // (p. ej. al reactivar [BP] justo tras usar AudioTrack).
                var ok = false
                for (attempt in 0 until 4) {
                    ok = conn.claimInterface(intf, true)
                    if (ok) break
                    if (attempt < 3) {
                        try {
                            Thread.sleep(50)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
                if (ok) {
                    claimedIfaces.add(intf)
                    if (sub == 0x01) claimedAc = true
                    if (sub == 0x02) claimedAsOut = true
                    Log.i(TAG, "USB: claimed iface id=$id sub=$sub alt=${intf.alternateSetting}")
                } else {
                    Log.w(TAG, "claimInterface(id=$id sub=$sub alt=${intf.alternateSetting}) falló")
                }
            } catch (se: SecurityException) {
                Log.w(TAG, "claimInterface SecurityException i=$i", se)
            } catch (t: Throwable) {
                Log.w(TAG, "claimInterface i=$i", t)
            }
        }
        return if (sawAsOut) claimedAsOut else claimedAc
    }

    /** ¿Tiene la interfaz algún endpoint OUT (dirección con bit7=0)? */
    private fun hasOutEndpoint(intf: UsbInterface): Boolean = try {
        (0 until intf.endpointCount).any { j ->
            val ep = intf.getEndpoint(j) ?: return@any false
            ep.direction != UsbConstants.USB_DIR_IN
        }
    } catch (_: Throwable) {
        false
    }

    /**
     * Lee el blob completo del descriptor de configuración. Orden de consulta:
     * índice 0 PRIMERO (USB 2.0: los índices de configuración son 0-BASED y
     * muchos DAC —p. ej. FreeDSP— sólo contestan al índice 0) y después el
     * valor real (dev.getConfiguration(0).id), deduplicado. Cada intento
     * revienta hasta 3 veces con pausa ~100 ms y log del código exacto
     * (r/r2 + wValue): tras un USBDEVFS_RESET el EP0 puede estar mudo unos
     * cientos de ms. Fallback obligatorio: si EP0 no contesta, se recorre el
     * blob TLV de [UsbDeviceConnection.getRawDescriptors] hasta el bloque
     * DT_CONFIG (type 0x02). GET_DESCRIPTOR no requiere claimInterface.
     */
    private fun fetchConfigDescriptor(conn: UsbDeviceConnection, dev: UsbDevice): ByteArray? {
        lastConfigDescSource = "—"
        lastConfigDescFailure = "—"
        return try {
            val configValue = try {
                if (dev.configurationCount > 0) dev.getConfiguration(0)?.id ?: 1 else 1
            } catch (_: Throwable) {
                1
            }
            // 0 primero (estándar USB 2.0, 0-based), luego configValue; el
            // LinkedHashSet deduplica cuando configValue == 0.
            val ep0Attempts = ArrayList<String>()
            for (idx in LinkedHashSet<Int>().apply { add(0); add(configValue) }) {
                val wValue = (0x02 shl 8) or (idx and 0xFF)
                val blob = readConfigWith(conn, wValue)
                if (blob != null) {
                    lastConfigDescSource = "EP0(idx=$idx)"
                    return blob
                }
                ep0Attempts.add("idx=$idx $lastConfigCodes")
            }
            // Fallback obligatorio: TLV de rawDescriptors (independiente de EP0).
            val rawBlob = readConfigFromRawDescriptors(conn)
            if (rawBlob != null) {
                lastConfigDescSource = "rawDescriptors"
                Log.i(
                    TAG,
                    "fetchConfigDescriptor: EP0 no contestó (${ep0Attempts.joinToString("; ")}); " +
                        "blob vía rawDescriptors (${rawBlob.size} bytes)"
                )
                return rawBlob
            }
            lastConfigDescSource = "falló (EP0+rawDescriptors)"
            lastConfigDescFailure =
                "EP0: ${ep0Attempts.joinToString("; ")}; rawDescriptors: $lastRawDescFailure"
            Log.w(TAG, "fetchConfigDescriptor: sin descriptor — $lastConfigDescFailure")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "fetchConfigDescriptor", t)
            lastConfigDescSource = "falló (excepción)"
            lastConfigDescFailure = "excepción: ${t.javaClass.simpleName}: ${t.message}"
            null
        }
    }

    /**
     * GET_DESCRIPTOR(CONFIGURATION, wValue): cabecera 9B -> wTotalLength ->
     * blob. Reintentos cortos (hasta [CONFIG_DESC_ATTEMPTS], pausa
     * [CONFIG_DESC_RETRY_PAUSE_MS]) si algún controlTransfer devuelve < 0:
     * cada intento fallido se registra con Log.w usando el código exacto
     * (r/r2) y el wValue, porque tras un USBDEVFS_RESET el EP0 puede tardar
     * unos ms en contestar (FreeDSP 35d8:1496). [lastConfigCodes] conserva
     * los códigos del último intento para la telemetría de open().
     */
    private fun readConfigWith(conn: UsbDeviceConnection, wValue: Int): ByteArray? {
        val wValueHex = String.format("0x%04x", wValue)
        var lastR = 0
        var lastR2 = 0
        repeat(CONFIG_DESC_ATTEMPTS) { attempt ->
            val header = ByteArray(9)
            val r = conn.controlTransfer(
                0x80, /* USB_DIR_IN | USB_TYPE_STANDARD */
                0x06, /* USB_REQ_GET_DESCRIPTOR */
                wValue, /* DT_CONFIG<<8 | configIndex */
                0, header, header.size, 1000
            )
            lastR = r
            if (r >= 9) {
                val totalLen = ((header[3].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
                if (totalLen > 9 && totalLen <= 4096) {
                    val blob = ByteArray(totalLen)
                    val r2 = conn.controlTransfer(0x80, 0x06, wValue, 0, blob, blob.size, 1000)
                    lastR2 = r2
                    if (r2 > 0) {
                        lastConfigCodes = "r=$r r2=$r2"
                        return if (r2 < totalLen) blob.copyOf(r2) else blob
                    }
                    Log.w(
                        TAG,
                        "readConfigWith: cuerpo corto wValue=$wValueHex intento=${attempt + 1} " +
                            "r=$r r2=$r2 (totalLen=$totalLen)"
                    )
                } else {
                    Log.w(
                        TAG,
                        "readConfigWith: wTotalLength=$totalLen inválido wValue=$wValueHex " +
                            "intento=${attempt + 1} r=$r"
                    )
                }
            } else {
                Log.w(
                    TAG,
                    "readConfigWith: cabecera falló wValue=$wValueHex intento=${attempt + 1} r=$r"
                )
            }
            if (attempt < CONFIG_DESC_ATTEMPTS - 1) {
                try {
                    Thread.sleep(CONFIG_DESC_RETRY_PAUSE_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        lastConfigCodes = "r=$lastR r2=$lastR2 (${CONFIG_DESC_ATTEMPTS} intentos)"
        Log.w(TAG, "readConfigWith: intentos agotados wValue=$wValueHex último r=$lastR r2=$lastR2")
        return null
    }

    /**
     * Fallback obligatorio cuando EP0 no contesta (típico justo tras un
     * USBDEVFS_RESET): recorre los bloques TLV del blob crudo
     * ([UsbDeviceConnection.getRawDescriptors]) — `len = raw[off] & 0xFF`,
     * `type = raw[off+1] & 0xFF` — hasta el descriptor de configuración
     * (type 0x02, DT_CONFIG) y devuelve `wTotalLength` bytes desde su inicio
     * (validando 9 < totalLen <= 4096 y que el bloque quepa en el blob).
     * [lastRawDescFailure] conserva el motivo si este origen no sirve.
     */
    private fun readConfigFromRawDescriptors(conn: UsbDeviceConnection): ByteArray? {
        val raw = try {
            conn.rawDescriptors
        } catch (t: Throwable) {
            lastRawDescFailure = "excepción: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "rawDescriptors lanzó excepción", t)
            return null
        }
        if (raw == null) {
            lastRawDescFailure = "rawDescriptors null"
            return null
        }
        if (raw.isEmpty()) {
            lastRawDescFailure = "rawDescriptors vacío"
            return null
        }
        var off = 0
        while (off + 1 < raw.size) {
            val len = raw[off].toInt() and 0xFF
            val type = raw[off + 1].toInt() and 0xFF
            if (len < 2) {
                lastRawDescFailure = "TLV corrupto (len=$len en off=$off)"
                Log.w(TAG, "readConfigFromRawDescriptors: ${lastRawDescFailure}")
                return null
            }
            if (type == 0x02) { // DT_CONFIG
                if (off + 9 > raw.size) {
                    lastRawDescFailure = "bloque DT_CONFIG truncado (off=$off, size=${raw.size})"
                    Log.w(TAG, "readConfigFromRawDescriptors: ${lastRawDescFailure}")
                    return null
                }
                val totalLen = (raw[off + 2].toInt() and 0xFF) or
                    ((raw[off + 3].toInt() and 0xFF) shl 8)
                if (totalLen <= 9 || totalLen > 4096 || off + totalLen > raw.size) {
                    lastRawDescFailure =
                        "wTotalLength=$totalLen inválido o truncado (off=$off, size=${raw.size})"
                    Log.w(TAG, "readConfigFromRawDescriptors: ${lastRawDescFailure}")
                    return null
                }
                lastRawDescFailure = "—"
                return raw.copyOfRange(off, off + totalLen)
            }
            off += len
        }
        lastRawDescFailure = "sin bloque DT_CONFIG (size=${raw.size})"
        Log.w(TAG, "readConfigFromRawDescriptors: ${lastRawDescFailure}")
        return null
    }

    private fun deviceName(dev: UsbDevice): String {
        // productName requiere el permiso; usamos fallback a nombre genérico.
        return try {
            dev.productName?.toString()?.ifBlank { "DAC USB" } ?: "DAC USB"
        } catch (_: Throwable) {
            "DAC USB"
        }
    }

    private fun hexDump(data: ByteArray): String {
        val sb = StringBuilder()
        var i = 0
        while (i < data.size) {
            val end = minOf(i + 16, data.size)
            sb.append(String.format("%04x", i)).append(": ")
            for (j in i until end) {
                sb.append(String.format("%02x ", data[j].toInt() and 0xFF))
            }
            sb.append('\n')
            i = end
        }
        return sb.toString()
    }
}