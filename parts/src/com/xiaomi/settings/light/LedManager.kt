/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.light

import android.graphics.Color
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.xiaomi.settings.utils.FileUtils
import java.io.FileOutputStream
import kotlin.math.exp
import kotlin.math.pow

/**
 * Driver for the AW21024 RGB LED (back light effects).
 *
 * Nodes: hwen / run / repeat / period / brightness / rgbcolor / gradient.
 * runMode 1 = always-on. The pulsing effects are computed in software, see
 * setEffect.
 *
 * Gradient ("rainbow") is a software hue sweep, not the driver mode:
 * the driver's built-in gradient neither cycles the full wheel nor
 * honors speed, and rgbcolor writes only land while run is active
 * (driver validates run/timer state at write time). The sweep ticks on
 * its own thread at [gradientSpeed] rate through runMode 1.
 * Idempotent: repeat calls with identical parameters are no-ops so the
 * 2s state poller and preference listeners never re-trigger the hardware.
 * Thread-safe: every entry point synchronizes on the instance because the
 * sweep thread, the LED handler thread and the visualizer thread all
 * drive the same nodes/state.
 */
object LedManager {

    private const val TAG = "LedManager"

    private const val LED_PATH = "/sys/class/leds/aw21024_led"
    private const val HWEN_NODE = "$LED_PATH/hwen"
    private const val RUN_NODE = "$LED_PATH/run"
    private const val REPEAT_NODE = "$LED_PATH/repeat"
    private const val PERIOD_NODE = "$LED_PATH/period"
    private const val BRIGHTNESS_NODE = "$LED_PATH/brightness"
    private const val RGBCOLOR_NODE = "$LED_PATH/rgbcolor"
    private const val GRADIENT_NODE = "$LED_PATH/gradient"

    private const val BASE_BRIGHTNESS = 80

    /**
     * Rhythmic mode gets the driver's full range instead of [BASE_BRIGHTNESS].
     *
     * The strip's max_brightness is 255, but capping beat pulses at 80
     * squeezes the whole animation into the bottom third of the response
     * curve, where perceptual steps are largest - so beats read as a harsh
     * on/off snap instead of a breath. Only setVisualizerBrightness uses
     * this; static colors keep [BASE_BRIGHTNESS] so their
     * brightness and power draw are unchanged.
     */
    private const val VISUALIZER_MAX_BRIGHTNESS = 255

    /**
     * Peak of the software effects. They are at the peak only for a moment,
     * so it can be higher than [BASE_BRIGHTNESS] without drawing more power.
     */
    private const val EFFECT_MAX_BRIGHTNESS = 160

    /**
     * White-point trim: full 0xFFFFFF renders pinkish on this strip
     * (hot red channel), so white is pulled toward cyan. First
     * calibration; adjust if still off.
     */
    private const val WHITE_CAL = "e0ffff"
    private fun normalize(hex: String): String =
        if (hex.equals("ffffff", ignoreCase = true)) WHITE_CAL else hex

    /** 0.1..1.0, driven by the light_brightness preference. */
    @Volatile
    var brightnessScale: Float = 1f
    @Volatile
    var gradientSpeed: Int = 50

    private fun effectBrightness(): Int =
        (EFFECT_MAX_BRIGHTNESS * brightnessScale).toInt().coerceIn(1, EFFECT_MAX_BRIGHTNESS)

    private fun scaledBrightness(): Int = (BASE_BRIGHTNESS * brightnessScale).toInt().coerceIn(1, BASE_BRIGHTNESS)

    /**
     * Minimal writer for the hot paths (sweep tick, visualizer).
     *
     * FileUtils.writeLine builds a BufferedWriter per call, which allocates
     * an 8 KiB char buffer every time. At ~30 Hz across two channels that
     * is steady GC churn on the sweep thread, which is exactly what makes
     * an animation look choppy. A raw FileOutputStream keeps it to one
     * small byte array per write.
     */
    private fun writeFast(node: String, value: String) {
        runCatching { FileOutputStream(node).use { it.write(value.toByteArray()) } }
            .onFailure { Log.w(TAG, "write $node failed: ${it.message}") }
    }

    private var isActive = false
    private var visualizerSteady = false
    private var lastVizBrightness = -1
    private var lastRunMode = -1
    private var lastColorHex = ""
    private var lastGradientSpeed = -1
    private var lastOffTimeMs = 0L

    /**
     * Brightness scale folded into the static dedupe key: the
     * node write happens inside those paths, so a brightness-slider
     * change with an otherwise identical effect must not early-return
     * or the new scale would never reach the hardware.
     */
    private var lastScale = -1f

    @Synchronized
    private fun powerOnIfNeeded(runMode: Int) {
        if (!isActive) {
            val now = System.currentTimeMillis()
            val elapsed = now - lastOffTimeMs
            if (elapsed < 15) {
                Thread.sleep(15 - elapsed)
            }
            Log.i(TAG, "powerOnIfNeeded: Turning ON with runMode=$runMode")
            FileUtils.writeLine(HWEN_NODE, "1")
            isActive = true
            FileUtils.writeLine(RUN_NODE, runMode.toString())
            lastRunMode = runMode
            writeFast(BRIGHTNESS_NODE, scaledBrightness().toString())
        } else if (lastRunMode != runMode) {
            Log.i(TAG, "powerOnIfNeeded: Changing runMode from $lastRunMode to $runMode")
            FileUtils.writeLine(RUN_NODE, "0")
            FileUtils.writeLine(HWEN_NODE, "0")
            Thread.sleep(15) // Settle time
            FileUtils.writeLine(HWEN_NODE, "1")
            FileUtils.writeLine(RUN_NODE, runMode.toString())
            lastRunMode = runMode
            writeFast(BRIGHTNESS_NODE, scaledBrightness().toString())
        }
    }

    private val dynamicColors = arrayOf("ff0000", "ff7f00", "ffff00", "00ff00", "00ffff", "0000ff", "800080", "ff00ff")

    /** Two different random colors, for the top and the bottom half. */
    fun randomColorPair(): Pair<String, String> {
        val (top, bottom) = dynamicColors.toList().shuffled()
        return top to bottom
    }

    // Software effects (see LedEffect). The driver's own breathing pattern
    // restarts from scratch at every change and cannot move the halves
    // separately, so every frame is computed here and written through
    // rgbcolor: scaling the color gives 8 bits per channel, more than the
    // few global current steps below the peak brightness.
    private const val EFFECT_TICK_MS = 16L
    private const val EFFECT_GAMMA = 2.2f

    /** Low-pass on the output: hides every jump (new effect, color or end). */
    private const val EFFECT_SMOOTH_MS = 50f

    private var effect: LedEffect? = null
    private var effectOwner = ""
    private var effectTop = ""
    private var effectBottom = ""
    private var effectPhase = 0f
    private var effectHue = 0f
    private var effectTickMs = EFFECT_TICK_MS
    private var effectLastMs = 0L
    private var effectLastScale = -1f
    private var effectFinishing = false
    private var effectFading = false
    private var effectDone: (() -> Unit)? = null
    private val effectOut = FloatArray(6)
    private val effectTarget = FloatArray(6)
    private val effectWritten = intArrayOf(-1, -1)

    private val effectTick =
        object : Runnable {
            override fun run() {
                val done = synchronized(LedManager) { if (effectFrame(this)) effectDone else null }
                // Outside the lock: the callback ends up in the service.
                done?.invoke()
            }
        }

    /** One frame. Returns true once a finishing effect has faded out. */
    private fun effectFrame(tick: Runnable): Boolean {
        val fx = effect ?: return false
        val now = android.os.SystemClock.uptimeMillis()
        val delta =
            if (effectLastMs == 0L) effectTickMs
            else (now - effectLastMs).coerceIn(1L, effectTickMs * 4)
        effectLastMs = now

        effectPhase += delta.toFloat() / fx.periodMs
        if (effectPhase >= 1f) {
            effectPhase %= 1f
            if (effectFinishing) effectFading = true
        }
        effectHue = (effectHue + 360f * delta / sweepCycleMs()) % 360f

        if (effectFading) {
            effectTarget.fill(0f)
        } else {
            effectColor(effectTop, fx.top(effectPhase), 0)
            effectColor(effectBottom, fx.bottom(effectPhase), 3)
        }
        val k = 1f - exp(-delta / EFFECT_SMOOTH_MS)
        for (i in effectOut.indices) effectOut[i] += (effectTarget[i] - effectOut[i]) * k

        if (effectLastScale != brightnessScale) {
            effectLastScale = brightnessScale
            writeFast(BRIGHTNESS_NODE, effectBrightness().toString())
        }
        writeZone(0, "0x03")
        writeZone(1, "0x04")

        if (effectFading && effectOut.all { it < 0.5f }) {
            effect = null
            return true
        }
        // A frame that was waiting for the lock while the effect was replaced
        // must not start a second chain.
        sweepHandler.removeCallbacks(tick)
        // From the start of this frame: the I2C writes take several ms.
        sweepHandler.postAtTime(tick, now + effectTickMs)
        return false
    }

    private fun effectColor(hex: String, level: Float, offset: Int) {
        val color =
            if (hex == LedColorPreference.VALUE_GRADIENT) {
                Color.HSVToColor(floatArrayOf(effectHue, 1f, 1f))
            } else {
                normalize(hex).toInt(16)
            }
        val gain = level.coerceIn(0f, 1f).pow(EFFECT_GAMMA)
        effectTarget[offset] = (color shr 16 and 0xff) * gain
        effectTarget[offset + 1] = (color shr 8 and 0xff) * gain
        effectTarget[offset + 2] = (color and 0xff) * gain
    }

    private fun writeZone(zone: Int, index: String) {
        var rgb = 0
        for (i in 0..2) rgb = (rgb shl 8) or (effectOut[zone * 3 + i] + 0.5f).toInt().coerceIn(0, 255)
        if (rgb == effectWritten[zone]) return
        effectWritten[zone] = rgb
        writeFast(RGBCOLOR_NODE, "$index 0x${Integer.toHexString(rgb).padStart(6, '0')}")
    }

    /**
     * Run [fx] until another effect replaces it or [finishEffect] ends it.
     *
     * Asking again for what is already running keeps it going without a
     * restart, and a new color fades in, so notifications that arrive close
     * together are shown as one continuous light.
     */
    @Synchronized
    fun setEffect(owner: String, fx: LedEffect, top: String, bottom: String = top, tickMs: Long = EFFECT_TICK_MS) {
        val running = effect != null
        val same = running && effect == fx && effectOwner == owner
        // A state refresh during the fade-out must not revive the effect,
        // only resumeEffect does.
        if (!running || effectOwner != owner) clearFinish()
        effectOwner = owner
        effectTop = top
        effectBottom = bottom
        effectTickMs = tickMs
        if (same) return

        Log.i(TAG, "setEffect: $owner ${fx.value}")
        effect = fx
        effectPhase = 0f
        if (running) return

        cancelSweep(keepEffect = true)
        effectOut.fill(0f)
        effectWritten.fill(-1)
        effectLastMs = 0L
        if (!isActive || lastRunMode != 1) {
            // run=1 lights the strip with the driver's last color and
            // current: lower the current first, or it starts with a flash.
            if (isActive) turnOffHardware()
            val elapsed = System.currentTimeMillis() - lastOffTimeMs
            if (elapsed in 0 until 15) Thread.sleep(15 - elapsed)
            FileUtils.writeLine(HWEN_NODE, "1")
            writeFast(BRIGHTNESS_NODE, "1")
            Thread.sleep(5) // the driver applies brightness from a work item
            FileUtils.writeLine(RUN_NODE, "1")
            isActive = true
            lastRunMode = 1
        }
        FileUtils.writeLine(GRADIENT_NODE, "0")
        writeZone(0, "0x03")
        writeZone(1, "0x04")
        effectLastScale = -1f
        lastColorHex = "effect"
        sweepHandler.removeCallbacks(effectTick)
        sweepHandler.post(effectTick)
    }

    private fun clearFinish() {
        effectFinishing = false
        effectFading = false
        effectDone = null
    }

    /** Keep the effect of [owner] going if it was about to end. */
    @Synchronized
    fun resumeEffect(owner: String) {
        if (effectOwner == owner) clearFinish()
    }

    /**
     * Let the effect of [owner] complete its cycle and fade out, then call
     * [done] on the LED thread. Returns false if it is not running.
     */
    @Synchronized
    fun finishEffect(owner: String, done: () -> Unit): Boolean {
        if (effect == null || effectOwner != owner) return false
        effectFinishing = true
        effectDone = done
        return true
    }

    @Synchronized
    private fun setDeviceColor(colorHex: String) {
        writeRgbPair(colorHex)
        FileUtils.writeLine(BRIGHTNESS_NODE, scaledBrightness().toString())
    }

    // Software hue sweep (see class doc): full 0-360 wheel at
    // [gradientSpeed] rate. Higher slider = shorter full cycle.
    private val sweepThread = HandlerThread("LedSweep").apply { start() }
    private val sweepHandler = Handler(sweepThread.looper)
    private var sweepActive = false
    private var sweepHue = 0f
    private var lastSweepTickMs = 0L
    /**
     * Brightness scale the hardware was last told about. The sweep writes
     * brightness only when this changes, not on every tick: brightness is
     * constant across a hue rotation, and re-writing it at tick rate both
     * wastes a sysfs write and stomps the music visualizer's beat-driven
     * brightness whenever the two overlap.
     */
    private var sweepLastScale = -1f
    private val sweepTick =
        object : Runnable {
            @Synchronized
            override fun run() {
                if (!sweepActive) return

                // Advance by real elapsed time, not the nominal tick, so a
                // busy CPU delays a frame instead of stretching the cycle.
                val now = android.os.SystemClock.uptimeMillis()
                val delta =
                    if (lastSweepTickMs == 0L) SWEEP_TICK_MS
                    else (now - lastSweepTickMs).coerceIn(1L, SWEEP_TICK_MS * 4)
                lastSweepTickMs = now

                sweepHue = (sweepHue + 360f * delta / sweepCycleMs()) % 360f
                val hex =
                    Integer.toHexString(
                        Color.HSVToColor(floatArrayOf(sweepHue, 1f, 1f)) and 0xFFFFFF,
                    ).padStart(6, '0')
                writeRgbPairSweep(hex)

                if (sweepLastScale != brightnessScale) {
                    sweepLastScale = brightnessScale
                    writeFast(BRIGHTNESS_NODE, scaledBrightness().toString())
                }

                sweepHandler.postDelayed(this, SWEEP_TICK_MS)
            }
        }

    private fun sweepCycleMs(): Long = ((105 - gradientSpeed.coerceIn(1, 100)) * 100L).coerceAtLeast(500L)

    /**
     * ~60Hz. Hue advances by real elapsed time, so a delayed frame does
     * not stretch the cycle. 16ms keeps the step between frames small
     * enough that the wheel reads as a continuous fade rather than
     * discrete hops; writes use the allocation-free fast path.
     */
    private const val SWEEP_TICK_MS = 16L

    @Synchronized
    private fun cancelSweep(keepEffect: Boolean = false) {
        sweepActive = false
        visualizerSteady = false
        sweepHandler.removeCallbacks(sweepTick)
        if (!keepEffect) {
            effect = null
            effectDone = null
            sweepHandler.removeCallbacks(effectTick)
        }
    }

    @Synchronized
    fun turnOff() {
        if (!isActive) return
        Log.i(TAG, "turnOff: Turning OFF LEDs")
        cancelSweep()
        turnOffHardware()
    }

    private fun turnOffHardware() {
        FileUtils.writeLine(RUN_NODE, "0")
        FileUtils.writeLine(GRADIENT_NODE, "0")
        FileUtils.writeLine(REPEAT_NODE, "0")
        FileUtils.writeLine(HWEN_NODE, "0")
        isActive = false
        lastRunMode = -1
        lastColorHex = ""
        lastVizBrightness = -1
        lastOffTimeMs = System.currentTimeMillis()
    }

    @Synchronized
    fun setVisualizerActive() {
        // Steady state: the FFT path calls this every tick (~10Hz);
        // only the transition does work.
        if (isActive && lastRunMode == 1 && visualizerSteady) return
        Log.i(TAG, "setVisualizerActive")
        cancelSweep()
        powerOnIfNeeded(1) // 1 = always-on (dynamic brightness)
        FileUtils.writeLine(GRADIENT_NODE, "0")
        lastVizBrightness = -1
        visualizerSteady = true
    }

    @Synchronized
    fun setVisualizerBrightness(level: Int) {
        // Range is the driver's own 0..255, not BASE_BRIGHTNESS - see
        // VISUALIZER_MAX_BRIGHTNESS. Skip unchanged values: the visualizer
        // publishes at capture rate and most frames between beats repeat.
        val scaled = (level * brightnessScale).toInt().coerceIn(0, VISUALIZER_MAX_BRIGHTNESS)
        if (scaled == lastVizBrightness) return
        lastVizBrightness = scaled
        writeFast(BRIGHTNESS_NODE, scaled.toString())
    }

    @Synchronized
    fun setVisualizerColor(colorHex: String) {
        writeRgbPair(colorHex)
    }

    @Synchronized
    private fun writeRgbPair(colorHex: String) {
        val hex = normalize(colorHex)
        writeFast(RGBCOLOR_NODE, "0x04 0x$hex")
        writeFast(RGBCOLOR_NODE, "0x03 0x$hex")
    }

    /** Sweep-only colour write: no synchronization (already on the sweep thread). */
    private fun writeRgbPairSweep(colorHex: String) {
        val hex = normalize(colorHex)
        writeFast(RGBCOLOR_NODE, "0x04 0x$hex")
        writeFast(RGBCOLOR_NODE, "0x03 0x$hex")
    }

    @Synchronized
    fun setStaticColor(colorHex: String) {
        if (isActive && lastRunMode == 1 && lastColorHex == colorHex && lastScale == brightnessScale) {
            return
        }
        Log.i(TAG, "setStaticColor: color=$colorHex")
        cancelSweep()
        powerOnIfNeeded(1) // 1 = always-on
        setDeviceColor(colorHex)
        lastColorHex = colorHex
        lastScale = brightnessScale
    }

    /**
     * Re-publish brightness after [brightnessScale] changed, without
     * disturbing the running effect.
     *
     * Deliberately writes only the brightness node. Going through
     * setStaticColor to apply a scale change would also rewrite
     * rgbcolor/repeat/period, and a seekbar drag fires that ~60x/second -
     * which the strip reads as the pattern restarting over and over.
     */
    @Synchronized
    fun refreshBrightness() {
        lastScale = brightnessScale
        if (!isActive) return
        // The visualizer publishes its own 0..255 level on every FFT tick and
        // already multiplies in the scale, so leave it alone.
        if (visualizerSteady) return
        // The next effect frame publishes it.
        if (effect != null) return
        if (sweepActive) {
            // Let the next sweep tick publish it, so the write lands on the
            // sweep thread rather than racing it.
            sweepLastScale = -1f
        } else {
            writeFast(BRIGHTNESS_NODE, scaledBrightness().toString())
        }
    }

    @Synchronized
    fun setGradientSweep(enable: Boolean) {
        if (!enable) {
            turnOff()
            return
        }
        if (sweepActive) {
            // Already sweeping. The running tick re-reads gradientSpeed every
            // frame through sweepCycleMs(), so a speed change needs nothing
            // but the dedupe key - the ramp retunes live and stays smooth.
            //
            // Rebuilding here (the old path) cancelled the tick chain and zeroed
            // lastSweepTickMs on every call, so dragging the slider restarted the
            // hue ramp once per drag step and forced a brightness write on each
            // tick: the strip crawled in drag-rate steps and strobed.
            lastGradientSpeed = gradientSpeed
            return
        }
        Log.i(TAG, "setGradientSweep: speed=$gradientSpeed")
        cancelSweep()
        sweepActive = true
        // Force the first tick to publish brightness: sweepLastScale is
        // compared against it, so leaving it equal would skip the write
        // and the strip would stay at whatever the previous effect left.
        sweepLastScale = -1f
        lastSweepTickMs = 0L
        powerOnIfNeeded(1) // always-on base; hue steps do the sweep
        FileUtils.writeLine(GRADIENT_NODE, "0")
        FileUtils.writeLine(REPEAT_NODE, "0")
        lastGradientSpeed = gradientSpeed
        lastColorHex = "sweep"
        sweepHandler.post(sweepTick)
    }
}
