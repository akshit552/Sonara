/*
 * Copyright (C) 2026 ozyern and contributors
 * Licensed under the GNU GPL v3. See LICENSE and NOTICE.
 */

package com.ozyern.exhale.desktop.player.mix

import com.ozyern.exhale.playback.smart.FilterTransitionVariant
import com.ozyern.exhale.playback.smart.TransitionPlan
import com.ozyern.exhale.playback.smart.TransitionStyle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/** Where a deck's filters stand: everything above [lowPass] and below [highPass] held back. */
internal data class Tone(val lowPass: Double, val highPass: Double) {
    companion object {
        const val OpenHz = 20_000.0
        const val OffHz = 20.0
        val Open = Tone(OpenHz, OffHz)
    }
}

/**
 * Nova Automix transition curves: aims the outgoing and incoming filters and gain faders
 * across a transition using [TransitionPlan] styles, variants, vocal clash separation,
 * and beat-quantized bass swaps.
 */
internal object MixRide {
    private const val FilterEntryHz = 7_000.0
    private const val FilterFloorHz = 300.0
    private const val FilterSweepShape = 0.75
    private const val EntryHighPassHz = 1_200.0
    private const val EntryOpenBy = 0.6
    private const val EntryShape = 0.35
    private const val VocalSeparationFloorHz = 1_600.0
    private const val VocalSeparationHighPassHz = 700.0
    private const val BassSwapHz = 200.0
    private const val BassSwapWidth = 0.10
    private const val BlendEntryHighPassHz = 520.0
    private const val BlendEntryOpenBy = 0.45
    private const val BlendEntryClashHighPassHz = 950.0
    private const val BlendEntryClashOpenBy = 0.7
    private const val BlendExitFrom = 0.3
    private const val BlendExitClashFrom = 0.12
    private const val BlendExitLowPassHz = 2_200.0
    private const val BlendExitClashLowPassHz = 1_100.0
    private const val FilterBassSwapAt = 0.5
    private const val FilterRiseShape = 0.8
    private const val FilterFallShape = 1.6
    private const val FallbackHandoffEntryHz = 900.0
    private const val FallbackHandoffFloorHz = 1_600.0
    private const val FallbackHandoffShape = 0.8
    private const val VocalSafeEntryHighPassHz = 2_400.0
    private const val VocalSafeEntryOpenBy = 0.78
    private const val VocalSafeExitShape = 0.55
    private const val SwapBeats = 0.5
    private const val VocalSafeRiseShape = 1.65
    private const val VocalSafeFallShape = 0.65

    fun outgoing(plan: TransitionPlan, progress: Double): Tone = when (plan.transitionStyle) {
        TransitionStyle.DJ_FILTER -> when (plan.filterVariant) {
            FilterTransitionVariant.BASS_HANDOFF -> fallbackBassHandoffOutgoing(plan, progress)
            FilterTransitionVariant.SWEEP,
            FilterTransitionVariant.ECHO_RIDE,
            -> filterSweepOutgoing(plan, progress)
        }
        TransitionStyle.DJ_BLEND -> if (plan.bassSwap) {
            bassSwapOutgoing(plan, progress)
        } else {
            vocalSeparationOutgoing(plan, progress)
        }
        TransitionStyle.GAPLESS -> Tone.Open
        TransitionStyle.EQUAL_POWER -> vocalSeparationOutgoing(plan, progress)
    }

    fun incoming(plan: TransitionPlan, progress: Double): Tone = when (plan.transitionStyle) {
        TransitionStyle.DJ_FILTER -> when (plan.filterVariant) {
            FilterTransitionVariant.BASS_HANDOFF -> fallbackBassHandoffIncoming(plan, progress)
            FilterTransitionVariant.SWEEP,
            FilterTransitionVariant.ECHO_RIDE,
            -> filterSweepIncoming(plan, progress)
        }
        TransitionStyle.DJ_BLEND -> if (plan.bassSwap) {
            bassSwapIncoming(plan, progress)
        } else {
            vocalSeparationIncoming(plan, progress)
        }
        TransitionStyle.GAPLESS -> Tone.Open
        TransitionStyle.EQUAL_POWER -> vocalSeparationIncoming(plan, progress)
    }

    /** Equal-power / DJ-styled fader pair `(outgoingGain, incomingGain)` for [progress] in `0..1`. */
    fun gains(plan: TransitionPlan, progress: Double): Pair<Double, Double> {
        val p = progress.coerceIn(0.0, 1.0)
        val plainIn = rise(p)
        val plainOut = fall(p)
        var styledOut = plainOut
        var styledIn = plainIn
        val clash = plan.vocalOverlap.coerceIn(0.0, 1.0)
        val hold = 1.0 - clash
        when (plan.transitionStyle) {
            TransitionStyle.DJ_BLEND -> if (plan.bassSwap) {
                val swap = onBeat(plan, plan.bassSwapFraction.coerceIn(0.05, 0.95))
                val grid = gridBeats(plan)
                val from = minOf(swap, 0.5, if (grid > 0) 1.0 - 4.0 / grid else 0.5).coerceAtLeast(0.0)
                val djIn = rise(p / swap)
                val djOut = if (p <= from) 1.0 else fall((p - from) / (1.0 - from).coerceAtLeast(1e-4))
                styledIn = plainIn + (djIn - plainIn) * hold
                styledOut = plainOut + (djOut - plainOut) * hold
            }
            TransitionStyle.DJ_FILTER -> {
                styledOut = fall(p.pow(FilterFallShape))
                styledIn = rise(p.pow(FilterRiseShape))
            }
            else -> Unit
        }
        val safeOut = fall(p.pow(VocalSafeFallShape))
        val safeIn = rise(p.pow(VocalSafeRiseShape))
        return (styledOut + (safeOut - styledOut) * clash) to (styledIn + (safeIn - styledIn) * clash)
    }

    /** Holds combined overlap gain below clipping headroom during a crossfade. */
    fun headroom(outgoingGain: Double, incomingGain: Double): Double =
        1.0 / sqrt((outgoingGain + incomingGain).coerceAtLeast(1.0))

    private fun fallbackBassHandoffOutgoing(plan: TransitionPlan, progress: Double): Tone {
        val clash = plan.vocalOverlap.coerceIn(0.0, 1.0)
        val swap = filterSwapAt(plan)
        val width = swapWidth(plan)
        val handover = ((progress - (swap - width)) / width).coerceIn(0.0, 1.0)
        val exitAmount = ((progress - swap) / (1.0 - swap).coerceAtLeast(1e-4)).coerceIn(0.0, 1.0)
        val handoffTone = glide(Tone.OpenHz, FallbackHandoffFloorHz, exitAmount.pow(FallbackHandoffShape))
        val vocalTone = glide(Tone.OpenHz, VocalSeparationFloorHz, clash * progress.coerceIn(0.0, 1.0).pow(VocalSafeExitShape))
        return Tone(minOf(handoffTone, vocalTone), bassCutoff(handover))
    }

    private fun fallbackBassHandoffIncoming(plan: TransitionPlan, progress: Double): Tone {
        val clash = plan.vocalOverlap.coerceIn(0.0, 1.0)
        val swap = filterSwapAt(plan)
        val width = swapWidth(plan)
        val handover = ((progress - (swap - width)) / width).coerceIn(0.0, 1.0)
        val opening = entryHighPass(
            progress,
            1.0,
            glide(FallbackHandoffEntryHz, VocalSafeEntryHighPassHz, clash),
            vocalEntryOpenBy(plan, EntryOpenBy, clash),
        )
        return Tone(Tone.OpenHz, maxOf(bassCutoff(1.0 - handover), opening))
    }

    private fun filterSweepOutgoing(plan: TransitionPlan, progress: Double): Tone {
        val sweep = plan.filterSweep.coerceIn(0.0, 1.0)
        if (sweep <= 0.0) return Tone.Open
        val entry = glide(Tone.OpenHz, FilterEntryHz, sweep)
        val floor = glide(Tone.OpenHz, FilterFloorHz, sweep)
        val cutoff = glide(entry, floor, progress.coerceIn(0.0, 1.0).pow(FilterSweepShape))
        val swap = filterSwapAt(plan)
        val width = swapWidth(plan)
        val handover = ((progress - (swap - width)) / width).coerceIn(0.0, 1.0)
        return Tone(cutoff, bassCutoff(handover))
    }

    private fun filterSweepIncoming(plan: TransitionPlan, progress: Double): Tone {
        val sweep = plan.filterSweep.coerceIn(0.0, 1.0)
        if (sweep <= 0.0) return Tone.Open
        val clash = plan.vocalOverlap.coerceIn(0.0, 1.0)
        val swap = filterSwapAt(plan)
        val width = swapWidth(plan)
        val handover = ((progress - (swap - width)) / width).coerceIn(0.0, 1.0)
        val opening = entryHighPass(
            progress,
            sweep,
            glide(EntryHighPassHz, VocalSafeEntryHighPassHz, clash),
            vocalEntryOpenBy(plan, EntryOpenBy, clash),
        )
        return Tone(Tone.OpenHz, maxOf(bassCutoff(1.0 - handover), opening))
    }

    private fun bassSwapOutgoing(plan: TransitionPlan, progress: Double): Tone {
        val swapAt = onBeat(plan, plan.bassSwapFraction.coerceIn(0.05, 0.95))
        val width = swapWidth(plan)
        val from = if (gridBeats(plan) > 0) swapAt - width else swapAt - BassSwapWidth
        val handover = ((progress - from) / width).coerceIn(0.0, 1.0)
        val clash = plan.vocalOverlap.coerceIn(0.0, 1.0)
        val exitFrom = onBar(plan, BlendExitFrom + (BlendExitClashFrom - BlendExitFrom) * clash)
        val amount = ((progress - exitFrom) / (1.0 - exitFrom).coerceAtLeast(1e-4)).coerceIn(0.0, 1.0)
        val floor = glide(BlendExitLowPassHz, BlendExitClashLowPassHz, clash)
        return Tone(glide(Tone.OpenHz, floor, amount), bassCutoff(handover))
    }

    private fun bassSwapIncoming(plan: TransitionPlan, progress: Double): Tone {
        val swapAt = onBeat(plan, plan.bassSwapFraction.coerceIn(0.05, 0.95))
        val width = swapWidth(plan)
        val from = if (gridBeats(plan) > 0) swapAt - width else swapAt - BassSwapWidth
        val handover = ((progress - from) / width).coerceIn(0.0, 1.0)
        val clash = plan.vocalOverlap.coerceIn(0.0, 1.0)
        val entry = maxOf(
            bassCutoff(1.0 - handover),
            entryHighPass(
                progress,
                1.0,
                glide(BlendEntryHighPassHz, BlendEntryClashHighPassHz, clash),
                onBar(plan, BlendEntryOpenBy + (BlendEntryClashOpenBy - BlendEntryOpenBy) * clash),
            ),
        )
        return Tone(Tone.OpenHz, entry)
    }

    private fun vocalSeparationOutgoing(plan: TransitionPlan, progress: Double): Tone {
        val amount = plan.vocalOverlap.coerceIn(0.0, 1.0)
        if (amount <= 0.0) return Tone.Open
        val floor = glide(Tone.OpenHz, VocalSeparationFloorHz, amount)
        return Tone(glide(Tone.OpenHz, floor, progress.coerceIn(0.0, 1.0).pow(FilterSweepShape)), Tone.OffHz)
    }

    private fun vocalSeparationIncoming(plan: TransitionPlan, progress: Double): Tone {
        val amount = plan.vocalOverlap.coerceIn(0.0, 1.0)
        if (amount <= 0.0) return Tone.Open
        return Tone(Tone.OpenHz, entryHighPass(progress, amount, VocalSeparationHighPassHz, EntryOpenBy))
    }

    private fun rise(progress: Double): Double = sin(progress.coerceIn(0.0, 1.0) * PI / 2.0)
    private fun fall(progress: Double): Double = cos(progress.coerceIn(0.0, 1.0) * PI / 2.0)

    private fun bassCutoff(amount: Double): Double = glide(Tone.OffHz, BassSwapHz, amount)

    private fun entryHighPass(progress: Double, amount: Double, topHz: Double, openBy: Double): Double {
        val remaining = (1.0 - progress / openBy.coerceAtLeast(1e-4)).coerceIn(0.0, 1.0)
        return glide(Tone.OffHz, topHz, amount * remaining.pow(EntryShape))
    }

    private fun filterSwapAt(plan: TransitionPlan): Double = onBar(
        plan,
        when (plan.filterVariant) {
            FilterTransitionVariant.SWEEP -> FilterBassSwapAt
            FilterTransitionVariant.BASS_HANDOFF -> 0.43
            FilterTransitionVariant.ECHO_RIDE -> 0.58
        },
    )

    private fun swapWidth(plan: TransitionPlan): Double =
        if (gridBeats(plan) > 0) SwapBeats / gridBeats(plan) else 2.0 * BassSwapWidth

    private fun vocalEntryOpenBy(plan: TransitionPlan, base: Double, clash: Double): Double {
        val entry = onBar(
            plan,
            when (plan.filterVariant) {
                FilterTransitionVariant.SWEEP -> base
                FilterTransitionVariant.BASS_HANDOFF -> 0.38
                FilterTransitionVariant.ECHO_RIDE -> 0.52
            },
        )
        return onBar(plan, entry + (VocalSafeEntryOpenBy - entry) * clash)
    }

    private fun gridBeats(plan: TransitionPlan): Double =
        (if (plan.beatSeconds > 0) plan.fadeSeconds / plan.beatSeconds else 0.0).takeIf { it >= 2.0 } ?: 0.0

    private fun onBeat(plan: TransitionPlan, fraction: Double): Double {
        val beats = gridBeats(plan)
        if (beats < 2.0) return fraction.coerceIn(0.05, 0.95)
        return (round(fraction * beats) / beats).coerceIn(1.0 / beats, 1.0 - 1.0 / beats)
    }

    private fun onBar(plan: TransitionPlan, fraction: Double): Double {
        val beats = gridBeats(plan)
        return if (beats >= 8.0) {
            (round(fraction * beats / 4.0) * 4.0 / beats).coerceIn(4.0 / beats, 1.0 - 4.0 / beats)
        } else {
            onBeat(plan, fraction)
        }
    }

    private fun glide(from: Double, to: Double, amount: Double): Double =
        from * (to / from).pow(amount.coerceIn(0.0, 1.0))
}
