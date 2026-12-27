package com.lagradost.cloudstream3.ui.player.audio

import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.os.Build
import com.lagradost.api.Log
import com.lagradost.cloudstream3.AcraApplication

/**
 * Clean, lifecycle-safe audio DSP controller for ExoPlayer:
 * - [AudioPreset.OFF]: Untouched original audio.
 * - [AudioPreset.VOICE_BOOST]: Trims boomy sub-bass and boosts 1–4 kHz speech clarity with a gentle limiter.
 * - [AudioPreset.NIGHT_MODE]: Multi-band dynamic range compression + limiter + subtle vocal lift so
 *   whispers stay audible and explosions never blast speakers late at night.
 *
 * Uses Android's native [DynamicsProcessing] on API 28+ with an [Equalizer] fallback on older devices.
 * Never modifies `:library` and fails gracefully on passthrough (AC3/DTS) hardware audio HALs.
 */
class PlayerAudioEnhancer {

    enum class AudioPreset(val key: String, val label: String) {
        OFF("off", "Normal"),
        VOICE_BOOST("voice_boost", "Voice Boost"),
        NIGHT_MODE("night_mode", "Night Mode");

        companion object {
            fun fromKey(key: String?): AudioPreset =
                entries.firstOrNull { it.key == key } ?: OFF
        }
    }

    companion object {
        private const val TAG = "PlayerAudioEnhancer"
        private const val PREF_KEY = "player_audio_enhancer_preset"

        fun getSavedPreset(): AudioPreset {
            return try {
                AudioPreset.fromKey(AcraApplication.getKey<String>(PREF_KEY))
            } catch (_: Exception) {
                AudioPreset.OFF
            }
        }

        fun savePreset(preset: AudioPreset) {
            try {
                AcraApplication.setKey(PREF_KEY, preset.key)
            } catch (_: Exception) {
            }
        }
    }

    private var attachedSessionId: Int = AudioManager.ERROR
    private var currentPreset: AudioPreset = getSavedPreset()
    private var dynamicsProcessing: Any? = null // DynamicsProcessing on API 28+
    private var equalizer: Equalizer? = null

    fun getCurrentPreset(): AudioPreset = currentPreset

    fun attach(audioSessionId: Int) {
        if (audioSessionId <= 0 || audioSessionId == AudioManager.ERROR) return
        if (audioSessionId == attachedSessionId && (currentPreset == AudioPreset.OFF || dynamicsProcessing != null || equalizer != null)) {
            return
        }
        releaseEffectsOnly()
        attachedSessionId = audioSessionId
        applyCurrentEffect()
    }

    fun setPreset(preset: AudioPreset, audioSessionId: Int? = null) {
        currentPreset = preset
        savePreset(preset)
        if (audioSessionId != null && audioSessionId > 0 && audioSessionId != AudioManager.ERROR) {
            attachedSessionId = audioSessionId
        }
        releaseEffectsOnly()
        applyCurrentEffect()
    }

    fun release() {
        releaseEffectsOnly()
        attachedSessionId = AudioManager.ERROR
    }

    private fun releaseEffectsOnly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                (dynamicsProcessing as? DynamicsProcessing)?.apply {
                    enabled = false
                    release()
                }
            } catch (_: Throwable) {
            }
            dynamicsProcessing = null
        }
        try {
            equalizer?.apply {
                enabled = false
                release()
            }
        } catch (_: Throwable) {
        }
        equalizer = null
    }

    private fun applyCurrentEffect() {
        val sessionId = attachedSessionId
        if (currentPreset == AudioPreset.OFF || sessionId <= 0 || sessionId == AudioManager.ERROR) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (applyDynamicsProcessingApi28(sessionId, currentPreset)) return
        }
        applyEqualizerFallback(sessionId, currentPreset)
    }

    private fun applyDynamicsProcessingApi28(sessionId: Int, preset: AudioPreset): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        return try {
            val eqBandCount = 5
            val mbcBandCount = 3
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                false, 0, // preEq
                preset == AudioPreset.NIGHT_MODE, mbcBandCount, // multi-band compressor
                true, eqBandCount, // postEq
                true // output limiter
            ).build()

            val dp = DynamicsProcessing(0, sessionId, config)

            // 5-band Post-EQ cutoff frequencies: 100Hz, 400Hz, 1500Hz, 3500Hz, 12000Hz
            val cutoffs = floatArrayOf(100f, 400f, 1500f, 3500f, 12000f)
            val gains = when (preset) {
                AudioPreset.VOICE_BOOST -> floatArrayOf(-3.0f, -1.0f, 4.5f, 5.5f, 1.5f)
                AudioPreset.NIGHT_MODE -> floatArrayOf(-4.5f, -0.5f, 3.0f, 3.5f, -1.5f)
                AudioPreset.OFF -> floatArrayOf(0f, 0f, 0f, 0f, 0f)
            }

            val postEq = DynamicsProcessing.Eq(true, true, eqBandCount)
            for (i in 0 until eqBandCount) {
                postEq.setBand(i, DynamicsProcessing.EqBand(true, cutoffs[i], gains[i]))
            }
            dp.setPostEqAllChannelsTo(postEq)

            if (preset == AudioPreset.NIGHT_MODE) {
                // Multi-band dynamic range compressor: brings up quiet dialogue, tames loud effects
                val mbcCutoffs = floatArrayOf(250f, 3500f, 20000f)
                val mbc = DynamicsProcessing.Mbc(true, true, mbcBandCount)
                for (i in 0 until mbcBandCount) {
                    val band = DynamicsProcessing.MbcBand(
                        true,
                        mbcCutoffs[i],
                        10f,    // attackTime (ms)
                        140f,   // releaseTime (ms)
                        5.5f,   // ratio (5.5:1 compression)
                        -22f,   // threshold (dB)
                        6f,     // kneeWidth (dB)
                        -65f,   // noiseGateThreshold (dB)
                        1.0f,   // expanderRatio
                        0f,     // preGain (dB)
                        if (i == 1) 5.5f else 3.5f // postGain (dB) — extra lift on vocal band
                    )
                    mbc.setBand(i, band)
                }
                dp.setMbcAllChannelsTo(mbc)
            }

            // Output safety limiter so boosted audio never clips or distorts
            val limiter = DynamicsProcessing.Limiter(
                true,
                true,
                0,
                2f,     // attackTime (ms)
                60f,    // releaseTime (ms)
                10f,    // ratio
                if (preset == AudioPreset.NIGHT_MODE) -2.5f else -1.0f, // threshold (dB)
                0f      // postGain (dB)
            )
            dp.setLimiterAllChannelsTo(limiter)
            dp.enabled = true

            dynamicsProcessing = dp
            Log.d(TAG, "Applied DynamicsProcessing preset=${preset.key} on session=$sessionId")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "DynamicsProcessing unavailable on session=$sessionId: ${t.message}")
            false
        }
    }

    private fun applyEqualizerFallback(sessionId: Int, preset: AudioPreset) {
        try {
            val eq = Equalizer(0, sessionId)
            val bands = eq.numberOfBands.toInt()
            val maxLevel = eq.bandLevelRange[1].toInt()
            val minLevel = eq.bandLevelRange[0].toInt()
            for (b in 0 until bands) {
                val freqHz = eq.getCenterFreq(b.toShort()) / 1000
                val targetMb = when {
                    freqHz < 160 -> if (preset == AudioPreset.NIGHT_MODE) -350 else -200
                    freqHz in 900..4200 -> if (preset == AudioPreset.VOICE_BOOST) 450 else 300
                    else -> 0
                }.coerceIn(minLevel, maxLevel)
                eq.setBandLevel(b.toShort(), targetMb.toShort())
            }
            eq.enabled = true
            equalizer = eq
            Log.d(TAG, "Applied Equalizer fallback preset=${preset.key} on session=$sessionId")
        } catch (t: Throwable) {
            Log.w(TAG, "Equalizer fallback unavailable on session=$sessionId: ${t.message}")
        }
    }
}
