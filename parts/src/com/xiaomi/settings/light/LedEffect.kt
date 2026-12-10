/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.light

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp

/**
 * Software light effects for the two halves of the ring.
 *
 * [top] and [bottom] map the position in the cycle (0..1) to a perceived
 * intensity (0..1). They must be continuous over the cycle boundary, so
 * that repeating an effect never shows a step.
 */
enum class LedEffect(
    val value: String,
    val periodMs: Long,
    val top: (Float) -> Float,
    val bottom: (Float) -> Float,
) {
    /** Both halves breathe together. */
    BREATHE("breathe", 2600L, ::breath, ::breath),

    /** Two close beats, then a pause. */
    HEARTBEAT("heartbeat", 1500L, ::heartbeat, ::heartbeat),

    /** The light travels from one half to the other. */
    WAVE("wave", 2200L, ::breath, { breath(it - 0.25f) }),

    /** The halves cross-fade into each other. */
    ALTERNATE("alternate", 1800L, ::breath, { breath(it - 0.5f) }),

    /** Quick flash of light that slowly fades away, the bottom follows. */
    RIPPLE("ripple", 2000L, ::ripple, { ripple(it - 0.12f) });

    companion object {
        fun of(value: String?): LedEffect = entries.firstOrNull { it.value == value } ?: BREATHE
    }
}

private fun wrap(p: Float): Float = ((p % 1f) + 1f) % 1f

private fun breath(p: Float): Float = 0.5f - 0.5f * cos(2f * PI.toFloat() * p)

private fun bump(p: Float, center: Float, width: Float): Float {
    val d = (p - center) / width
    return exp(-d * d)
}

private fun heartbeat(p: Float): Float =
    (bump(p, 0.18f, 0.07f) + 0.7f * bump(p, 0.42f, 0.09f)).coerceAtMost(1f)

private fun ripple(p: Float): Float {
    val x = wrap(p)
    if (x < RIPPLE_RISE) return 0.5f - 0.5f * cos(PI.toFloat() * x / RIPPLE_RISE)
    val fall = (x - RIPPLE_RISE) / (1f - RIPPLE_RISE)
    return (1f - fall) * exp(-1.5f * fall)
}

private const val RIPPLE_RISE = 0.15f
