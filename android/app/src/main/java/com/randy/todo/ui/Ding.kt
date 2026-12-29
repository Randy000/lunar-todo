package com.randy.todo.ui

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin

/** 勾完成「叮」一声：跟网页一样现合成（基音 + 一个不成整数倍的高泛音，小铃铛的味道）。走系统提示音，手机静音就不响，也不打断正在放的音乐 */
object Ding {
    private const val RATE = 44100
    private val pcm: ShortArray by lazy {
        val n = (RATE * .84).toInt()
        fun part(i: Int, freq: Double, peak: Double, len: Double): Double {
            val t = i.toDouble() / RATE
            if (t > len) return 0.0
            val amp = if (t < .006) 1e-4 * exp(ln(peak / 1e-4) * t / .006) else peak * exp(ln(1e-4 / peak) * (t - .006) / (len - .006))
            return amp * sin(2 * PI * freq * t)
        }
        ShortArray(n) { i -> (min(1.0, (part(i, 1318.5, .25, .8) + part(i, 3640.0, .07, .25)) * 2.2) * 32767).toInt().toShort() }
    }
    private var track: AudioTrack? = null

    /** 在后台线程调 */
    @Synchronized fun play() {
        try {
            val t = track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED } ?: AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().also { it.write(pcm, 0, pcm.size); track = it }
            if (t.playState != AudioTrack.PLAYSTATE_STOPPED) t.stop()
            t.reloadStaticData()
            t.play()
        } catch (_: Exception) { /* 放不出来就算了，不耽误勾选 */ }
    }
}
