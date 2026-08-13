package com.bartixxx.oneplusarbchecker.utils

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.media.AudioAttributes
import android.util.Log

object HapticUtils {
    private const val TAG = "HapticUtils"

    private fun getVibrator(context: Context): Vibrator {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    /**
     * Plays a rich haptic effect using authentic OnePlus 15 waveform patterns.
     */
    fun playRichHaptic(context: Context, effectType: HapticEffect) {
        val vibrator = getVibrator(context)
        if (!vibrator.hasVibrator()) return

        Log.d(TAG, "Playing authentic OnePlus haptic: $effectType")

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val effect = when (effectType) {
            HapticEffect.SUCCESS -> {
                // fingerprint e156: 16 ms @254
                VibrationEffect.createWaveform(longArrayOf(16), intArrayOf(254), -1)
            }
            HapticEffect.FAILURE -> {
                // error e497 (fail crisp): 202–218, 330–346 @254; 573–837 @138; 1042–1058 @254
                val timings = longArrayOf(202, 16, 112, 16, 227, 264, 205, 16)
                val amplitudes = intArrayOf(0, 254, 0, 254, 0, 138, 0, 254)
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            }
            HapticEffect.HEARTBEAT -> {
                // heartbeat e6: 10 pulses "lub-dub" amp 138, dur 165/166, various gaps
                val timings = longArrayOf(165, 84, 165, 381, 165, 84, 165, 355, 165, 84, 165, 383, 165, 84, 165, 414, 165, 84, 165)
                val amplitudes = intArrayOf(138, 0, 138, 0, 138, 0, 138, 0, 138, 0, 138, 0, 138, 0, 138, 0, 138, 0, 138)
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            }
            HapticEffect.NOTIFICATION -> {
                // Symphonic e4: 0–204 @138 -> 301–317 @254 -> 600–616 @254 ...
                val timings = longArrayOf(204, 97, 16, 283, 16, 283, 204, 98, 16, 282, 16, 295, 203, 98, 16, 282, 16)
                val amplitudes = intArrayOf(138, 0, 254, 0, 254, 0, 138, 0, 254, 0, 254, 0, 138, 0, 254, 0, 254)
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            }
            HapticEffect.HEAVY_CLICK -> {
                VibrationEffect.createWaveform(longArrayOf(30), intArrayOf(254), -1)
            }
            HapticEffect.TICK -> {
                VibrationEffect.createWaveform(longArrayOf(8), intArrayOf(180), -1)
            }
            HapticEffect.SLIDE -> {
                // based on e407 (enroll): smooth rise and fall
                val timings = longArrayOf(0, 100, 50, 20)
                val amplitudes = intArrayOf(0, 120, 220, 100)
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            }
            else -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
                } else {
                    VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE)
                }
            }
        }

        vibrator.vibrate(effect, audioAttrs)
    }

    // Convenience methods
    fun vibrateSuccess(context: Context) = playRichHaptic(context, HapticEffect.SUCCESS)
    fun vibrateFailure(context: Context) = playRichHaptic(context, HapticEffect.FAILURE)
    fun vibrateError(context: Context) = playRichHaptic(context, HapticEffect.FAILURE)
    fun vibrateWarning(context: Context) = playRichHaptic(context, HapticEffect.NOTIFICATION)
    fun vibrateClick(context: Context) = playRichHaptic(context, HapticEffect.HEAVY_CLICK)
    fun vibrateTick(context: Context) = playRichHaptic(context, HapticEffect.TICK)
    fun vibrateHeartbeat(context: Context) = playRichHaptic(context, HapticEffect.HEARTBEAT)
    fun vibrateSlide(context: Context) = playRichHaptic(context, HapticEffect.SLIDE)

    enum class HapticEffect {
        SUCCESS,
        FAILURE,
        WARNING,
        HEAVY_CLICK,
        TICK,
        NOTIFICATION,
        HEARTBEAT,
        SLIDE
    }
}
