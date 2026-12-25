package app.musefit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    private val mb = 1_000_000L

    private fun video(seconds: Long, mbps: Long = 17, w: Int = 1920, h: Int = 1080, audio: Boolean = true) =
        VideoInfo(seconds * 1000, seconds * mbps * 125_000, w, h, audio)

    private fun EncodePlan.assertFits(limits: Limits, durationMs: Long) {
        assertEquals(0L, segments.first().startMs)
        assertEquals(durationMs, segments.last().endMs)
        segments.zipWithNext { a, b -> assertEquals(a.endMs, b.startMs) }
        for (s in segments) {
            val bytes = (videoBitrate.toLong() + audioBitrate) * s.durationMs / 8000
            assertTrue("$bytes > ${limits.maxBytes}", bytes <= limits.maxBytes)
            limits.maxDurationMs?.let { assertTrue(s.durationMs <= it) }
        }
    }

    @Test fun autoFitsAcrossManyInputs() {
        for (seconds in listOf(1L, 7L, 59L, 61L, 600L, 7200L))
            for (limitMb in listOf(8L, 25L, 50L, 100L, 1000L))
                for (maxSec in listOf(null, 15L, 30L, 60L))
                    for (q in Quality.entries) {
                        val limits = Limits(limitMb * mb, maxSec?.times(1000))
                        val v = video(seconds)
                        Planner.planAuto(v, limits, q).assertFits(limits, v.durationMs)
                    }
    }

    @Test fun autoKeepsOneFileWhenCompressionIsEnough() {
        val plan = Planner.planAuto(video(60), Limits(50 * mb, null), Quality.STANDARD)
        assertEquals(1, plan.segments.size)
        assertEquals(720, plan.shortSide)
    }

    @Test fun autoSplitsRatherThanDroppingBelowQualityFloor() {
        val plan = Planner.planAuto(video(600), Limits(50 * mb, null), Quality.STANDARD)
        assertEquals(4, plan.segments.size)
        assertTrue(plan.videoBitrate >= Planner.minVideoBitrate(720))
    }

    @Test fun portraitKeepsOrientationAndEvenSize() {
        val plan = Planner.planAuto(video(60, w = 1080, h = 2340), Limits(50 * mb, null), Quality.STANDARD)
        assertEquals(720, plan.outputWidth)
        assertEquals(1560, plan.outputHeight)
        val odd = Planner.planAuto(video(60, w = 853, h = 479), Limits(50 * mb, null), Quality.HIGH)
        assertEquals(0, odd.outputWidth % 2)
        assertEquals(0, odd.outputHeight % 2)
    }

    @Test fun neverUpscalesOrRaisesBitrate() {
        val v = video(600, mbps = 1, w = 640, h = 360)
        val plan = Planner.planAuto(v, Limits(50 * mb, null), Quality.HIGH)
        assertEquals(360, plan.shortSide)
        assertTrue(plan.videoBitrate <= v.totalBitrate)
    }

    @Test fun singleLowersResolutionForLongerVideos() {
        val limits = Limits(50 * mb, null)
        val short = Planner.planSingle(video(60), limits) as PlanResult.Ok
        val long = Planner.planSingle(video(600), limits) as PlanResult.Ok
        assertEquals(1080, short.plan.shortSide)
        assertEquals(360, long.plan.shortSide)
        long.plan.assertFits(limits, 600_000)
    }

    @Test fun singleReportsImpossibleCases() {
        assertEquals(PlanResult.QualityTooLow, Planner.planSingle(video(7200), Limits(50 * mb, null)))
        assertEquals(PlanResult.TooLongForSingleFile, Planner.planSingle(video(60), Limits(50 * mb, 30_000)))
    }

    @Test fun losslessPacksGopsWithinLimits() {
        val gops = (0L until 100L).map { Gop(it * 1_000_000, (it + 1) * 1_000_000, 2 * mb) }
        val bySize = Planner.planLossless(gops, Limits(50 * mb, null))
        assertNotNull(bySize)
        assertEquals(gops, bySize!!.flatten())
        assertTrue(bySize.all { p -> p.sumOf { it.bytes } <= 50 * mb })
        val byTime = Planner.planLossless(gops, Limits(50 * mb, 10_000))!!
        assertTrue(byTime.all { it.last().endUs - it.first().startUs <= 10_000_000 })
        assertEquals(10, byTime.size)
    }

    @Test fun losslessFailsWhenOneGopIsTooBig() {
        assertNull(Planner.planLossless(listOf(Gop(0, 1_000_000, 60 * mb)), Limits(50 * mb, null)))
        assertNull(Planner.planLossless(listOf(Gop(0, 40_000_000, mb)), Limits(50 * mb, 30_000)))
    }

    @Test fun retryLowersBitrateAndGivesUpEventually() {
        val next = Planner.retryBitrate(2_000_000, 60 * mb, 50 * mb)!!
        assertEquals(1_500_000, next)
        assertNull(Planner.retryBitrate(110_000, 60 * mb, 50 * mb))
    }

    @Test fun limitsAcceptOnlyWhenBothFit() {
        val v = video(10, mbps = 8)
        assertTrue(Limits(10 * mb, 10_000).accepts(v))
        assertFalse(Limits(9 * mb, null).accepts(v))
        assertFalse(Limits(50 * mb, 9_000).accepts(v))
    }
}
