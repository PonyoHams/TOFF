package com.amlouwu7.toff.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log

/**
 * Recuperación/reinicio DETERMINISTA del HAL USB MediaTek tras [BP] ON->OFF.
 *
 * Problema (logcat MT6899 / FIIO QX13): cuando [UsbDirectBackend] reclama las
 * interfaces USB, el HAL deja [AudioALSAPlaybackHandlerUsb] con un handle PCM
 * muerto ("ret -110, cannot prepare channel: No such device"). Al apagar [BP],
 * esperar de forma pasiva un cooldown fijo (2800 ms) a que T_FAST (flags 4) y
 * T_DEEP (flags 8) entren en standby por su cuenta es FRÁGIL: si flags 4 se
 * reactiva (createAudioPatch/UI/toques), el HAL NO cierra
 * AudioALSAPlaybackHandlerUsb cuando flags 8 se cierra, y el AudioTrack que se
 * abre después se acopla al MISMO T_PRIMARY muerto -> silencio total
 * ("write(), mPcm is NULL!", "getPresentationPosition Failed"). Reproducir una
 * canción de 96 kHz lo repara porque Android usa el stream dinámico HiFi, que
 * dispara en el HAL AudioALSAStreamManager.setAllStreamHiFi() ->
 * standbyAllStreams(): close_l() + proxy_close() en flags 4 y flags 8.
 *
 * [forceStandby] reproduce ese disparador sólo con APIs públicas de Android:
 * abre brevemente un AudioTrack SILENCIOSO a tasa HiFi (96/192 kHz, estéreo,
 * 16-bit, USAGE_MEDIA, sin modo low-latency) dirigido al DAC USB, escribe un
 * bloque de ceros y lo stop()/release(). El llamador
 * ([com.amlouwu7.toff.engine.PlaybackEngine]) cae al cooldown pasivo sólo si
 * el DAC no declara tasa HiFi (dispositivos no-MediaTek o DACs sin
 * 96/192 kHz) o si el track no puede abrirse.
 */
object HalUsbHiFiReset {

    private const val TAG = "HalUsbHiFiReset"

    /** Tasa mínima considerada HiFi para el stream dinámico (MediaTek). */
    private const val HIFI_MIN_RATE = 88200

    /** Cuánto corre el track silencioso (ms): suficiente para que el HAL abra
     *  y ejecute el PCM en modo HiFi antes de stop()/release(). */
    private const val SILENCE_RUN_MS = 80L

    /**
     * Fuerza standbyAllStreams() en el HAL MediaTek abriendo un track
     * silencioso breve a tasa HiFi dirigido a [usb] (AudioDeviceInfo VIGENTE,
     * ya re-enumerado por AudioService tras el re-acople de snd-usb-audio).
     *
     * Devuelve true si el reset se ejecutó (el DAC haya respondido o no);
     * false si no hay tasa HiFi disponible o no se pudo abrir el track — el
     * llamador debe entonces caer al cooldown pasivo actual.
     */
    fun forceStandby(usb: AudioDeviceInfo): Boolean {
        val rates = try {
            usb.sampleRates
        } catch (_: Throwable) {
            IntArray(0)
        }
        if (rates.isEmpty()) {
            Log.i(TAG, "DAC sin sample rates declarados; sin reset HiFi (fallback cooldown)")
            return false
        }
        // Prefiere 96 kHz (la tasa HiFi más universal y la observada en el log
        // del FIIO QX13), luego 192 kHz, luego cualquier tasa >= 88.2 kHz
        // disponible (DACs 88.2/176.4 kHz). Sin ninguna: fallback seguro.
        val candidates = listOf(96000, 192000)
        val rate = candidates.firstOrNull { r -> rates.contains(r) }
            ?: rates.filter { it >= HIFI_MIN_RATE }.minOrNull()
        if (rate == null) {
            Log.i(
                TAG,
                "DAC sin tasa HiFi (>=${HIFI_MIN_RATE}Hz): rates=[" +
                    "${rates.joinToString(",")}]; sin reset HiFi (fallback cooldown)"
            )
            return false
        }
        val mask = AudioFormat.CHANNEL_OUT_STEREO
        val enc = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(rate, mask, enc)
        if (minBuf <= 0) {
            Log.w(TAG, "getMinBufferSize($rate)=$minBuf; sin reset HiFi (fallback cooldown)")
            return false
        }
        Log.i(
            TAG,
            "HiFi force reset: ${rate}Hz stereo 16-bit sobre " +
                "${UsbAudioDevices.describeDevice(usb)} " +
                "(rates=[${rates.joinToString(",")}])"
        )
        val t = try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(enc)
                .setSampleRate(rate)
                .setChannelMask(mask)
                .build()
            // PERFORMANCE_MODE_NONE explícito: NUNCA low-latency (el disparador
            // del HAL es la tasa HiFi, no la latencia). Buffer holgado para que
            // el primer write de ceros no bloquee.
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .build()
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        try {
                            setPreferredDevice(usb)
                        } catch (_: Throwable) {
                            // Dispositivo obsoleto: el track seguirá la ruta por
                            // defecto; el HAL igualmente ve la tasa HiFi.
                        }
                    }
                }
        } catch (t2: Throwable) {
            Log.w(
                TAG,
                "no se pudo abrir AudioTrack silencioso ${rate}Hz: " +
                    "${t2.javaClass.simpleName}: ${t2.message}; fallback cooldown"
            )
            return false
        }
        return try {
            t.play()
            // Bloque de ceros que cabe en el buffer (write inmediato, sin
            // bloquear): el HAL abre el PCM en modo HiFi ->
            // setAllStreamHiFi() -> standbyAllStreams() cierra de forma
            // definitiva los handlers de flags 4/flags 8 con handles muertos.
            val zeros = ByteArray(minBuf)
            var off = 0
            while (off < zeros.size) {
                // Overload de 3 args: WRITE_BLOCKING por definición (el buffer
                // es 2x minBuf, así que el primer write entra sin bloquear).
                val w = t.write(zeros, off, zeros.size - off)
                if (w <= 0) break
                off += w
            }
            try {
                Thread.sleep(SILENCE_RUN_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            t.stop()
            Log.i(TAG, "HiFi force reset ejecutado (track silencioso detenido/liberado)")
            true
        } catch (t2: Throwable) {
            Log.w(
                TAG,
                "fallo reproduciendo silencio: ${t2.javaClass.simpleName}: ${t2.message}"
            )
            false
        } finally {
            try {
                t.release()
            } catch (_: Throwable) {
            }
        }
    }
}