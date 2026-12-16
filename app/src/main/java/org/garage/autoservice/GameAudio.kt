package org.garage.autoservice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Весь звук синтезируется на устройстве: внешних ассетов нет.
 * Музыка — бодрый гаражный чиптюн, столкновение — удар металла,
 * сирена ГАИ — двухтональный «у-у» с доплеровским подъездом.
 */
class GameAudio(context: Context) {

    companion object {
        private const val SR = 22050
        private const val LOOP_SECONDS = 16.0
    }

    private val prefs = context.getSharedPreferences("autoservice", Context.MODE_PRIVATE)

    @Volatile
    var muted: Boolean = prefs.getBoolean("muted", false)
        private set

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_GAME)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private var musicTrack: AudioTrack? = null
    private var sirenTrack: AudioTrack? = null
    private var crashPool: MutableList<AudioTrack> = mutableListOf()
    private var collectPool: MutableList<AudioTrack> = mutableListOf()
    private var uiPool: MutableList<AudioTrack> = mutableListOf()

    private var musicData: ShortArray? = null
    private var sirenData: ShortArray? = null
    private var crashData: ShortArray? = null
    private var collectData: ShortArray? = null
    private var uiData: ShortArray? = null

    private var released = false

    // ---------- Публичное API ----------

    fun toggleMute(): Boolean {
        muted = !muted
        prefs.edit().putBoolean("muted", muted).apply()
        applyVolumes()
        return muted
    }

    /** Фоновая мелодия: включается по умолчанию, зациклена без щелчков. */
    fun startMusic() {
        if (released) return
        val data = musicData ?: buildMusic().also { musicData = it }
        val track = musicTrack ?: createLoopTrack(data).also { musicTrack = it }
        applyVolumes()
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            runCatching { track.play() }
        }
    }

    fun pauseMusic() {
        runCatching { musicTrack?.pause() }
    }

    fun resumeMusic() {
        if (released) return
        val t = musicTrack ?: return
        applyVolumes()
        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) runCatching { t.play() }
    }

    /** Удар при аварии. */
    fun playCrash() {
        if (released || muted) return
        val data = crashData ?: buildCrash().also { crashData = it }
        playOnce(crashPool, data, 1.0f)
    }

    /** Короткий приятный «дзынь» при заезде на подъёмник. */
    fun playCollect() {
        if (released || muted) return
        val data = collectData ?: buildCollect().also { collectData = it }
        playOnce(collectPool, data, 0.55f)
    }

    /** Щелчок кнопки нижней панели. */
    fun playClick() {
        if (released || muted) return
        val data = uiData ?: buildClick().also { uiData = it }
        playOnce(uiPool, data, 0.4f)
    }

    /**
     * Сирена ГАИ: доплеровский подъезд справа, затем ровное мигание.
     * [approachMs] — время выезда патруля, после него ещё 3 секунды.
     */
    fun startSiren(approachMs: Int) {
        if (released) return
        stopSiren()
        val approach = (approachMs.coerceIn(300, 6000) / 1000.0)
        val data = buildSiren(approach)
        sirenData = data
        val track = createLoopTrack(data)
        sirenTrack = track
        applyVolumes()
        runCatching { track.play() }
    }

    fun stopSiren() {
        val t = sirenTrack ?: return
        sirenTrack = null
        runCatching { t.pause(); t.flush(); t.stop(); t.release() }
    }

    fun release() {
        released = true
        stopSiren()
        releaseTrack(musicTrack); musicTrack = null
        crashPool.forEach { releaseTrack(it) }; crashPool.clear()
        collectPool.forEach { releaseTrack(it) }; collectPool.clear()
        uiPool.forEach { releaseTrack(it) }; uiPool.clear()
        musicData = null; sirenData = null; crashData = null; collectData = null; uiData = null
    }

    // ---------- Инфраструктура ----------

    private fun applyVolumes() {
        val mv = if (muted) 0f else 0.34f
        val sv = if (muted) 0f else 0.62f
        runCatching { musicTrack?.setVolume(mv) }
        runCatching { sirenTrack?.setVolume(sv) }
    }

    private fun createLoopTrack(data: ShortArray): AudioTrack {
        val bytes = data.size * 2
        val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(bytes)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                AudioManager.STREAM_MUSIC, SR, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, bytes, AudioTrack.MODE_STATIC
            )
        }
        track.write(data, 0, data.size)
        track.setLoopPoints(0, data.size, -1)
        return track
    }

    private fun playOnce(pool: MutableList<AudioTrack>, data: ShortArray, volume: Float) {
        val track = pool.firstOrNull { it.playState != AudioTrack.PLAYSTATE_PLAYING }
            ?: run {
                if (pool.size >= 4) return
                createLoopTrack(data).also {
                    it.setLoopPoints(0, data.size, 0)
                    pool.add(it)
                }
            }
        runCatching {
            track.setVolume(if (muted) 0f else volume)
            track.stop()
            track.reloadStaticData()
            track.play()
        }
    }

    private fun releaseTrack(t: AudioTrack?) {
        if (t == null) return
        runCatching { t.pause(); t.flush(); t.stop(); t.release() }
    }

    private fun toPcm(buf: FloatArray): ShortArray {
        var peak = 0f
        for (v in buf) peak = max(peak, abs(v))
        val norm = if (peak > 0.92f) 0.92f / peak else 1f
        return ShortArray(buf.size) { i ->
            (buf[i] * norm * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun midi(n: Int): Float = (440.0 * Math.pow(2.0, (n - 69) / 12.0)).toFloat()

    // ---------- Синтез мелодии ----------

    private fun buildMusic(): ShortArray {
        val total = (SR * LOOP_SECONDS).toInt()
        val buf = FloatArray(total)
        val bpm = 126.0
        val beat = 60.0 / bpm
        val step = beat / 2.0            // восьмая
        val barLen = beat * 4.0
        val bars = (LOOP_SECONDS / barLen).toInt()

        // Am – F – C – G: драйвовый «ночной гараж»
        val roots = intArrayOf(45, 41, 48, 43)
        val chords = arrayOf(
            intArrayOf(69, 72, 76),
            intArrayOf(65, 69, 72),
            intArrayOf(67, 72, 76),
            intArrayOf(67, 71, 74)
        )
        val melody = arrayOf(
            intArrayOf(76, -1, 79, -1, 81, -1, 76, 72),
            intArrayOf(72, -1, 74, -1, 77, -1, 74, 69),
            intArrayOf(76, -1, 79, 84, -1, 79, 76, -1),
            intArrayOf(74, -1, 71, -1, 74, 76, 74, -1)
        )
        val bassPat = intArrayOf(0, 0, 12, 0, 0, 7, 0, 12)

        fun add(start: Double, dur: Double, freq: Float, amp: Float, kind: Int, decay: Double) {
            val s = (start * SR).toInt()
            val n = (dur * SR).toInt()
            if (s >= total) return
            var phase = 0.0
            val inc = 2.0 * PI * freq / SR
            for (i in 0 until n) {
                val idx = s + i
                if (idx >= total) break
                val t = i.toDouble() / SR
                val env = exp(-t / decay) * min(1.0, t / 0.006)
                phase += inc
                if (phase > 2 * PI) phase -= 2 * PI
                val raw = when (kind) {
                    0 -> if (phase < PI) 1.0 else -1.0                       // square lead
                    1 -> 2.0 * (phase / (2 * PI)) - 1.0                      // saw bass
                    2 -> sin(phase) + 0.35 * sin(2 * phase)                  // pluck arp
                    else -> sin(phase)
                }
                buf[idx] += (raw * env * amp).toFloat()
            }
        }

        var rng = 1234567L
        fun noise(): Float {
            rng = rng * 6364136223846793005L + 1442695040888963407L
            return ((rng ushr 33).toInt() / 2147483647f) * 2f - 1f
        }

        fun perc(start: Double, dur: Double, amp: Float, kick: Boolean) {
            val s = (start * SR).toInt()
            val n = (dur * SR).toInt()
            var lp = 0f
            var phase = 0.0
            for (i in 0 until n) {
                val idx = s + i
                if (idx >= total) break
                val t = i.toDouble() / SR
                val env = exp(-t / if (kick) 0.075 else 0.022)
                val v = if (kick) {
                    val f = 110.0 * exp(-t / 0.045) + 46.0
                    phase += 2 * PI * f / SR
                    sin(phase) * 1.1
                } else {
                    val w = noise()
                    lp += 0.45f * (w - lp)
                    (w - lp).toDouble()
                }
                buf[idx] += (v * env * amp).toFloat()
            }
        }

        for (bar in 0 until bars) {
            val t0 = bar * barLen
            val ci = bar % 4
            val root = roots[ci]
            val chord = chords[ci]
            val mel = melody[ci]

            for (s in 0 until 8) {
                val ts = t0 + s * step
                // бас
                add(ts, step * 0.92, midi(root + bassPat[s]), 0.30f, 1, 0.16)
                // хэты
                perc(ts, 0.05, if (s % 2 == 0) 0.10f else 0.16f, false)
                // арпеджио на офф-бите
                if (s % 2 == 1) {
                    add(ts, step * 0.8, midi(chord[(s / 2) % chord.size] + 12), 0.10f, 2, 0.10)
                }
                // мелодия
                val mn = mel[s]
                if (mn > 0) add(ts, step * 1.6, midi(mn), 0.20f, 0, 0.20)
            }
            // бочка
            perc(t0, 0.20, 0.55f, true)
            perc(t0 + beat * 2, 0.20, 0.50f, true)
            perc(t0 + beat * 3.5, 0.16, 0.32f, true)
            // «снейр»
            perc(t0 + beat, 0.14, 0.26f, false)
            perc(t0 + beat * 3, 0.14, 0.26f, false)
        }

        // мягкий кроссфейд стыка петли
        val fade = (SR * 0.02).toInt()
        for (i in 0 until fade) {
            val k = i.toFloat() / fade
            buf[i] *= k
            buf[total - 1 - i] *= k
        }
        return toPcm(buf)
    }

    // ---------- Столкновение ----------

    private fun buildCrash(): ShortArray {
        val dur = 1.15
        val n = (SR * dur).toInt()
        val buf = FloatArray(n)
        var rng = 987654321L
        fun noise(): Float {
            rng = rng * 6364136223846793005L + 1442695040888963407L
            return ((rng ushr 33).toInt() / 2147483647f) * 2f - 1f
        }
        var lp = 0f
        var bp = 0f
        var p1 = 0.0; var p2 = 0.0; var p3 = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SR
            val w = noise()
            lp += 0.18f * (w - lp)
            bp += 0.55f * ((w - lp) - bp)

            val body = exp(-t / 0.16)
            val scrape = exp(-t / 0.42)
            val clang = exp(-t / 0.30)

            p1 += 2 * PI * (72.0 + 40.0 * exp(-t / 0.05)) / SR
            p2 += 2 * PI * 1730.0 / SR
            p3 += 2 * PI * 2480.0 / SR

            var v = lp * body * 1.5
            v += sin(p1) * body * 0.9
            v += bp * scrape * 0.55
            v += (sin(p2) + 0.7 * sin(p3)) * clang * 0.20
            // первичный треск
            if (t < 0.012) v += w * (1.0 - t / 0.012) * 1.1
            buf[i] = v.toFloat()
        }
        return toPcm(buf)
    }

    private fun buildCollect(): ShortArray {
        val dur = 0.26
        val n = (SR * dur).toInt()
        val buf = FloatArray(n)
        var p1 = 0.0; var p2 = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SR
            val f1 = if (t < 0.08) 880.0 else 1320.0
            p1 += 2 * PI * f1 / SR
            p2 += 2 * PI * (f1 * 2) / SR
            val env = exp(-t / 0.07) * min(1.0, t / 0.004)
            buf[i] = ((sin(p1) + 0.3 * sin(p2)) * env * 0.8).toFloat()
        }
        return toPcm(buf)
    }

    private fun buildClick(): ShortArray {
        val dur = 0.05
        val n = (SR * dur).toInt()
        val buf = FloatArray(n)
        var p = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SR
            p += 2 * PI * 1250.0 / SR
            buf[i] = (sin(p) * exp(-t / 0.012) * 0.7).toFloat()
        }
        return toPcm(buf)
    }

    // ---------- Сирена ГАИ ----------

    private fun buildSiren(approachSec: Double): ShortArray {
        val tail = 3.0
        val total = approachSec + tail
        val n = (SR * total).toInt()
        val buf = FloatArray(n)

        var ph = 0.0
        var ph2 = 0.0
        var lp = 0f
        var rng = 555L
        for (i in 0 until n) {
            val t = i.toDouble() / SR
            val approaching = t < approachSec
            val k = if (approaching) (t / approachSec).toFloat() else 1f

            // доплер: подъезжая, тон чуть выше и громче
            val doppler = if (approaching) 1.0 + 0.055 * (1.0 - k) else 1.0
            // двухтональный «у-у»: 660 / 890 Гц, период 0.9 c
            val cycle = (t % 0.9) / 0.9
            val base = if (cycle < 0.5) 660.0 else 890.0
            val f = base * doppler

            ph += 2 * PI * f / SR
            ph2 += 2 * PI * (f * 2) / SR
            if (ph > 2 * PI) ph -= 2 * PI
            if (ph2 > 2 * PI) ph2 -= 2 * PI

            var v = sin(ph) + 0.34 * sin(ph2) + 0.14 * sin(ph * 3)
            // лёгкая «хрипотца» рупора
            rng = rng * 6364136223846793005L + 1442695040888963407L
            val w = ((rng ushr 33).toInt() / 2147483647f) * 2f - 1f
            lp += 0.25f * (w - lp)
            v += lp * 0.10

            val attack = min(1.0, t / 0.08)
            val gain = if (approaching) (0.35 + 0.65 * k) else 1.0
            // последние 0.45 c плавно гасим
            val release = if (t > total - 0.45) max(0.0, (total - t) / 0.45) else 1.0
            buf[i] = (v * attack * gain * release * 0.55).toFloat()
        }
        return toPcm(buf)
    }
}
