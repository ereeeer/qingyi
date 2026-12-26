package app.qingyi

import io.sentry.Breadcrumb
import io.sentry.SentryEvent
import io.sentry.protocol.Message
import io.sentry.protocol.Request
import io.sentry.protocol.SentryException
import io.sentry.protocol.User
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class TrackingAndSentryRegressionTest {

    private fun makeNoiseGrid(w: Int = 600, h: Int = 1000, seed: Int = 42): ShiftTrack.Grid {
        val r = Random(seed)
        val v = IntArray(w * h) { r.nextInt(256) }
        return ShiftTrack.Grid(w, h, v)
    }

    private fun shiftGrid(src: ShiftTrack.Grid, dxPx: Int, dyPx: Int): ShiftTrack.Grid {
        val dx = dxPx / ShiftTrack.STEP
        val dy = dyPx / ShiftTrack.STEP
        val v = IntArray(src.w * src.h) { 128 }
        for (y in 0 until src.h) {
            val sy = y - dy
            if (sy !in 0 until src.h) continue
            for (x in 0 until src.w) {
                val sx = x - dx
                if (sx !in 0 until src.w) continue
                v[y * src.w + x] = src.v[sy * src.w + sx]
            }
        }
        return ShiftTrack.Grid(src.w, src.h, v)
    }

    @Test
    fun verticalFastPathAndPredictionSpendZeroSearchBudget() {
        val a = makeNoiseGrid(seed = 101)
        val b = shiftGrid(a, 0, -180)
        val patch = ShiftTrack.extract(a, 120, 500, 760, 580)
        val budget = ShiftTrack.SearchBudget(maxSamples = 240_000)

        // 1) Pure vertical fast path with allow2D = false
        val mVert = ShiftTrack.track(
            b, patch, 120, 500, 760, 580,
            verticalDy = -180, hintDx = 0, hintDy = -180,
            maxSearch = 200, frameW = a.w * 2, frameH = a.h * 2,
            budget = budget, allow2D = false
        )
        assertTrue(mVert.ok)
        assertEquals(ShiftTrack.MatchStatus.VERIFIED, mVert.status)
        assertEquals(0, mVert.dx)
        assertEquals(-180, mVert.dy)
        assertEquals("Vertical fast path must spend 0 exploratory budget", 0, budget.usedSamples)

        // 2) Horizontal fling predicted by previous trusted frame (predDx = -240, predDy = 0)
        val c = shiftGrid(a, -240, 0)
        val mPred = ShiftTrack.track(
            c, patch, 320, 500, 960, 580,
            verticalDy = null, hintDx = 0, hintDy = 0,
            maxSearch = 260, frameW = a.w * 2, frameH = a.h * 2,
            budget = budget, allow2D = false, predDx = -240, predDy = 0
        )
        // Extract patch at 320..960 so shifting by -240 stays inside frame
        val p2 = ShiftTrack.extract(a, 320, 500, 960, 580)
        val mPred2 = ShiftTrack.track(
            c, p2, 320, 500, 960, 580,
            verticalDy = null, hintDx = 0, hintDy = 0,
            maxSearch = 260, frameW = a.w * 2, frameH = a.h * 2,
            budget = budget, allow2D = false, predDx = -240, predDy = 0
        )
        assertTrue("Previous-frame prediction should verify without 2D search", mPred2.ok)
        assertEquals(ShiftTrack.MatchStatus.VERIFIED, mPred2.status)
        assertEquals(-240, mPred2.dx)
        assertEquals(0, mPred2.dy)
        assertEquals("Prediction hit must spend 0 exploratory budget", 0, budget.usedSamples)
        assertFalse(mPred.ok) // sanity check mismatched patch
    }

    @Test
    fun highLag64BlocksFairBudgetAndTrustedLagGate() {
        // 64 blocks on lag=15: child budgets prevent early blocks from starving later blocks
        val globalBudget = ShiftTrack.SearchBudget(maxSamples = 240_000)
        val caps = ArrayList<Int>()
        for (i in 0 until 64) {
            val cap = ShiftTrack.perBlockBudget(
                globalRemaining = globalBudget.remainingSamples,
                remainingBlocks = 64 - i,
                floorSamples = 6_000,
                ceilingSamples = 16_000
            )
            caps.add(cap)
            val child = globalBudget.child(cap)
            // Simulate each block spending up to 3500 samples
            assertTrue("Block $i should not be starved", child.spend(minOf(3_500, cap)))
        }
        assertTrue("All 64 blocks received non-zero budget", caps.all { it >= 3_500 })
        assertTrue("Global budget stayed within 240k cap", globalBudget.usedSamples <= 240_000)

        // Trusted lag=15 chain accumulates exact delta
        val history = ShiftTrack.ShiftHistory(64)
        for (s in 1..15) {
            history.record(ShiftTrack.FrameShiftRecord(seq = s, timeNs = s * 16_000_000L, dx = -4, dy = -20, trusted = true, budgetExhausted = false, windowEpoch = 7L))
        }
        val acc = history.accumulateTrusted(fromSeq = 0, toSeq = 15, expectedWindowEpoch = 7L)
        assertEquals(-60 to -300, acc)

        // Single budget-exhausted or untrusted frame inside lag window poisons chain -> returns null
        val poisoned = ShiftTrack.ShiftHistory(64)
        for (s in 1..15) {
            poisoned.record(ShiftTrack.FrameShiftRecord(seq = s, timeNs = s * 16_000_000L, dx = 0, dy = -20, trusted = (s != 8), budgetExhausted = (s == 8), windowEpoch = 7L))
        }
        assertNull("Untrusted/exhausted mid-frame must reject late OCR chain", poisoned.accumulateTrusted(0, 15, 7L))

        // Window/session switch mid-lag -> returns null
        assertNull("Window epoch mismatch must drop late OCR", history.accumulateTrusted(0, 15, 8L))
    }

    @Test
    fun threeStateLifecycleEliminatesStaleHold() {
        val consensus = ShiftTrack.ConsensusShift(dx = -48, dy = 0, supportCount = 3, regionId = 1)

        // 1) VERIFIED -> opaque, predictedFrames = 0
        val v = ShiftTrack.resolveBlockLifecycle(
            ShiftTrack.Match(-48, 0, 4.0f, true, ShiftTrack.MatchStatus.VERIFIED),
            isFixed = false, prevPredictedFrames = 1, consensus = consensus
        )
        assertEquals(ShiftTrack.TrackState.VERIFIED, v.state)
        assertEquals(255, v.alpha)
        assertEquals(0, v.predictedFrames)

        // 2) BUDGET_EXHAUSTED with reliable consensus -> brief translucent PREDICTED (1 frame max)
        val p1 = ShiftTrack.resolveBlockLifecycle(
            ShiftTrack.Match(0, 0, 50f, false, ShiftTrack.MatchStatus.BUDGET_EXHAUSTED),
            isFixed = false, prevPredictedFrames = 0, consensus = consensus
        )
        assertEquals(ShiftTrack.TrackState.PREDICTED, p1.state)
        assertEquals(140, p1.alpha)
        assertEquals(1, p1.predictedFrames)
        assertEquals(-48, p1.dx)

        // 3) Second consecutive unverified frame -> LOST (no stale hold!)
        val p2 = ShiftTrack.resolveBlockLifecycle(
            ShiftTrack.Match(0, 0, 50f, false, ShiftTrack.MatchStatus.BUDGET_EXHAUSTED),
            isFixed = false, prevPredictedFrames = 1, consensus = consensus
        )
        assertEquals(ShiftTrack.TrackState.LOST, p2.state)
        assertEquals(0, p2.alpha)

        // 4) BUDGET_EXHAUSTED without reliable consensus -> LOST immediately (fade/hide, never hold stale coords)
        val noConsensus = ShiftTrack.resolveBlockLifecycle(
            ShiftTrack.Match(0, 0, 50f, false, ShiftTrack.MatchStatus.BUDGET_EXHAUSTED),
            isFixed = false, prevPredictedFrames = 0, consensus = null
        )
        assertEquals(ShiftTrack.TrackState.LOST, noConsensus.state)

        // 5) Fixed chrome block never inherits scrolling consensus shift
        val fixedLost = ShiftTrack.resolveBlockLifecycle(
            ShiftTrack.Match(0, 0, 50f, false, ShiftTrack.MatchStatus.MISMATCH),
            isFixed = true, prevPredictedFrames = 0, consensus = consensus
        )
        assertEquals(ShiftTrack.TrackState.LOST, fixedLost.state)

        // 6) Textureless FLAT patch: LOST when screen moved
        val flatMoved = ShiftTrack.resolveBlockLifecycle(
            ShiftTrack.Match(0, 0, 2f, true, ShiftTrack.MatchStatus.FLAT),
            isFixed = false, prevPredictedFrames = 0, consensus = consensus
        )
        assertEquals(ShiftTrack.TrackState.LOST, flatMoved.state)
    }

    @Test
    fun fixedChromeExclusionAndConsensusFiltering() {
        val obs = listOf(
            // Fixed top bar & bottom bar (must be excluded)
            ShiftTrack.BlockObservation(regionId = 0, isFixed = true, dx = 0, dy = 0, verified = true),
            ShiftTrack.BlockObservation(regionId = 1, isFixed = true, dx = 0, dy = 0, verified = true),
            // Different scroll region (must not mix into region 1)
            ShiftTrack.BlockObservation(regionId = 2, isFixed = false, dx = 120, dy = 0, verified = true),
            // 3 coherent horizontal blocks in region 1
            ShiftTrack.BlockObservation(regionId = 1, isFixed = false, dx = -60, dy = 0, verified = true),
            ShiftTrack.BlockObservation(regionId = 1, isFixed = false, dx = -56, dy = 2, verified = true),
            ShiftTrack.BlockObservation(regionId = 1, isFixed = false, dx = -64, dy = -2, verified = true),
            // 1 outlier block moving opposite direction
            ShiftTrack.BlockObservation(regionId = 1, isFixed = false, dx = 40, dy = 0, verified = true)
        )
        val c = ShiftTrack.computeConsensusShift(obs, regionId = 1, minSupport = 3, tolerancePx = 16)
        assertNotNull("3 coherent blocks should establish consensus", c)
        assertEquals(-60, c!!.dx)
        assertEquals(0, c.dy)
        assertEquals(3, c.supportCount)

        // Insufficient support (only 1 moving block) -> null
        val weak = ShiftTrack.computeConsensusShift(obs.take(4), regionId = 1, minSupport = 2)
        assertNull("Single moving block must not trigger shared shift", weak)
    }

    @Test
    fun blockerCoordinateTranslationTracksSharedShift() {
        val oldBlockers = listOf(intArrayOf(100, 400, 500, 480))
        val newOcrAtShiftedPos = intArrayOf(40, 400, 440, 480) // moved -60px horizontally
        val shiftedBlockers = ShiftTrack.translateRects(oldBlockers, dx = -60, dy = 0)
        assertEquals(40, shiftedBlockers[0][0])
        assertEquals(440, shiftedBlockers[0][2])
        assertTrue("Translated blocker must align with new OCR box", ShiftTrack.rectsIntersect(shiftedBlockers[0], newOcrAtShiftedPos))
    }

    @Test
    fun sentryBeforeSendAndBeforeBreadcrumbAllowlistScrubbing() {
        val event = SentryEvent().apply {
            user = User().apply { email = "secret@example.com"; ipAddress = "1.2.3.4" }
            request = Request().apply {
                url = "https://api.example.com/v1/translate?key=secret"
                headers = mapOf("Authorization" to "Bearer sk-secret-token")
            }
            serverName = "private-phone-host"
            message = Message().apply {
                message = "OCR原文: Hello secret banking code 123456"
                formatted = "OCR原文: Hello secret banking code 123456"
            }
            exceptions = mutableListOf(
                SentryException().apply {
                    type = "IllegalStateException"
                    value = "Failed at https://api.example.com/secret Authorization: Bearer abc"
                }
            )
            setTag("stage", "track_phase2")
            setTag("raw_ocr", "secret text must drop")
            setExtra("lag", 15)
            setExtra("blocks", 64)
            setExtra("used_samples", 239976)
            setExtra("budget_exhausted", true)
            setExtra("translated_text", "这是私密译文不能上传")
            setExtra("dx", "https://evil.example.com")
            contexts["custom_ocr"] = mapOf("text" to "private snippet")
            breadcrumbs = mutableListOf(
                Breadcrumb().apply {
                    category = "ui.click"
                    message = "Clicked secret button"
                    setData("label", "Transfer $500")
                },
                Breadcrumb().apply {
                    category = "tracking"
                    message = "frame_budget_hit"
                    setData("lag", 15)
                    setData("blocks", 64)
                    setData("raw_text", "leaked ocr text")
                }
            )
        }

        val scrubbed = SentryPrivacy.scrubEvent(event)
        assertNull(scrubbed.user)
        assertNull(scrubbed.request)
        assertNull(scrubbed.serverName)
        assertEquals("[redacted]", scrubbed.message?.formatted)
        assertEquals("[redacted]", scrubbed.exceptions?.firstOrNull()?.value)

        // Safe allowlisted tag & numeric extras survive
        assertEquals("track_phase2", scrubbed.getTag("stage"))
        assertNull(scrubbed.getTag("raw_ocr"))
        assertEquals(15, scrubbed.getExtra("lag"))
        assertEquals(64, scrubbed.getExtra("blocks"))
        assertEquals(239976, scrubbed.getExtra("used_samples"))
        assertEquals(true, scrubbed.getExtra("budget_exhausted"))
        assertNull(scrubbed.getExtra("translated_text"))
        assertNull(scrubbed.getExtra("dx")) // URL rejected even under allowlisted key
        assertFalse(scrubbed.contexts.containsKey("custom_ocr"))

        // Breadcrumb allowlist: ui.click dropped, tracking kept with only safe data keys
        assertEquals(1, scrubbed.breadcrumbs?.size)
        val bc = scrubbed.breadcrumbs!!.first()
        assertEquals("tracking", bc.category)
        assertEquals("frame_budget_hit", bc.message)
        assertEquals(15, bc.data["lag"])
        assertEquals(64, bc.data["blocks"])
        assertFalse(bc.data.containsKey("raw_text"))
    }

    @Test
    fun withTextDefaultsFalseAndDecoupledFromSentryWhenUnlocked() {
        val origDebug = L.debugBuildProvider
        val origUnlocked = L.localLogToggleUnlockedProvider
        val origPref = L.logTextPrefProvider
        try {
            // 1. Default in release: logText pref is false -> withText is false, L.preview redacts text
            L.debugBuildProvider = { false }
            L.localLogToggleUnlockedProvider = { true }
            L.logTextPrefProvider = { false }
            assertFalse("withText must default false in release builds", L.withText)
            val preview = L.preview("Confidential banking OTP 987654")
            assertFalse("L.preview must not leak raw text when off", preview.contains("Confidential"))
            assertFalse("L.preview must not leak digits when off", preview.contains("987654"))

            // 2. When lock is closed (non-pre-beta), release forces withText=false even if pref=true
            L.localLogToggleUnlockedProvider = { false }
            L.logTextPrefProvider = { true }
            assertFalse("withText must be forced false when local toggle is locked", L.withText)

            // 3. Pre-beta unlocked local toggle: user opt-in enables local L.withText, while Sentry remains strictly scrubbed
            L.localLogToggleUnlockedProvider = { true }
            L.logTextPrefProvider = { true }
            assertTrue("Pre-beta local logText toggle should work when user opts in", L.withText)
            val ev = SentryEvent().apply {
                message = Message().apply { formatted = "Confidential OCR 987654 => 机密译文" }
                setTag("raw_ocr", "Confidential OCR")
                setExtra("translated_text", "机密译文")
            }
            val scrubbed = SentryPrivacy.scrubEvent(ev)
            assertEquals("[redacted]", scrubbed.message?.formatted)
            assertNull(scrubbed.getTag("raw_ocr"))
            assertNull(scrubbed.getExtra("translated_text"))
        } finally {
            L.debugBuildProvider = origDebug
            L.localLogToggleUnlockedProvider = origUnlocked
            L.logTextPrefProvider = origPref
        }
    }
}
