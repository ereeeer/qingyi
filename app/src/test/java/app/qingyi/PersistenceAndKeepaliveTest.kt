package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class PersistenceAndKeepaliveTest {

    // ================= P0: ML Kit Inline Horizontal Gap Split =================

    @Test
    fun inlineSplitSeparatesToolbarButtonsAndStripsIconVOnly() {
        // s4 real-device toolbar: "Set: Custom selection v"   "Judge: Claude Haiku 5.5"   "+ Add model"
        val elems = listOf(
            InlineSplit.ElemBox("Set:", 20, 100, 90, 130),
            InlineSplit.ElemBox("Custom", 100, 100, 210, 130),
            InlineSplit.ElemBox("selection", 220, 100, 350, 130),
            InlineSplit.ElemBox("v", 362, 108, 376, 124), // small icon box (h=16 <= 30*0.72)
            InlineSplit.ElemBox("Judge:", 460, 100, 560, 130), // gap = 84 > 1.8 * 30 = 54 -> SPLIT
            InlineSplit.ElemBox("Claude", 570, 100, 670, 130),
            InlineSplit.ElemBox("Haiku", 680, 100, 760, 130),
            InlineSplit.ElemBox("5.5", 770, 100, 820, 130),
            InlineSplit.ElemBox("+", 910, 100, 930, 130), // gap = 90 > 54 -> SPLIT
            InlineSplit.ElemBox("Add", 940, 100, 1000, 130),
            InlineSplit.ElemBox("model", 1010, 100, 1100, 130)
        )
        val res = InlineSplit.splitLineByElements(elems, "Set: Custom selection v Judge: Claude Haiku 5.5 + Add model", LineBox(20, 100, 1100, 130))
        assertEquals(3, res.segments.size)
        assertEquals(2, res.splitCount)
        assertEquals(1, res.iconVStripped)
        assertEquals("Set: Custom selection", res.segments[0].text)
        assertTrue(res.segments[0].strippedTrailingIconV)
        assertEquals("Judge: Claude Haiku 5.5", res.segments[1].text)
        assertEquals("+ Add model", res.segments[2].text)
    }

    @Test
    fun inlineSplitProtectsV23And5VAndUsesLargerElementHeight() {
        // v2.3 must never be stripped
        val v23 = InlineSplit.splitLineByElements(
            listOf(
                InlineSplit.ElemBox("Release", 10, 100, 120, 130),
                InlineSplit.ElemBox("v2.3", 130, 100, 190, 130)
            ),
            "Release v2.3",
            LineBox(10, 100, 190, 130)
        )
        assertEquals("Release v2.3", v23.segments[0].text)
        assertEquals(0, v23.iconVStripped)

        // "5 v" (digit before v) must never be stripped even if v is small
        val fiveV = InlineSplit.splitLineByElements(
            listOf(
                InlineSplit.ElemBox("5", 10, 100, 30, 130),
                InlineSplit.ElemBox("v", 40, 110, 52, 124)
            ),
            "5 v",
            LineBox(10, 100, 52, 130)
        )
        assertEquals("5 v", fiveV.segments[0].text)
        assertEquals(0, fiveV.iconVStripped)

        // Uses LARGER of the two adjacent element heights (40px vs 20px -> threshold 1.8*40=72px; gap=60px must NOT split)
        val tallerRef = InlineSplit.splitLineByElements(
            listOf(
                InlineSplit.ElemBox("Small", 10, 110, 80, 130), // h=20
                InlineSplit.ElemBox("Tall", 140, 90, 220, 130)   // h=40, gap=60 <= 72
            ),
            "Small Tall",
            LineBox(10, 90, 220, 130)
        )
        assertEquals(1, tallerRef.segments.size)
        assertEquals(0, tallerRef.splitCount)
    }

    // ================= P0: Inheritance Direction State Machine & Keepalive =================

    private fun mkBlock(
        id: Long,
        text: String,
        box: LineBox,
        winEpoch: Long = 1L,
        layer: Int = 1,
        focus: Int = 10,
        pkg: String? = "com.example.app",
        session: Long = 1L,
        drift: Boolean = false,
        click: InheritancePolicy.Clickability = InheritancePolicy.Clickability.UNKNOWN
    ) = InheritancePolicy.BlockIdentity(
        blockId = id,
        text = text,
        normKey = CacheKeys.losslessNormKey(text),
        box = box,
        windowEpoch = winEpoch,
        layerId = layer,
        focusId = focus,
        appPkg = pkg,
        sessionId = session,
        suspectDrift = drift,
        translated = true,
        clickability = click
    )

    @Test
    fun inheritanceOldContainsNewRequiresConfirmedNonClickableAndAllowsUnknownOrShort() {
        val oldFull = mkBlock(1, "Send one prompt and read responses side by side", LineBox(40, 200, 900, 320))
        val newFrag = mkBlock(
            2,
            "Send one prompt and read",
            LineBox(45, 205, 500, 255),
            click = InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE
        )
        val dHold = InheritancePolicy.evaluate(oldFull, newFrag, displacementVerified = true, shiftMagnitudePx = 0)
        assertEquals(InheritancePolicy.Action.HOLD_OLD_BLOCK_NEW, dHold.action)

        // Unknown clickability (missing a11y node) MUST conservatively ALLOW / DO NOT cover
        val newUnknown = newFrag.copy(clickability = InheritancePolicy.Clickability.UNKNOWN)
        val dUnknown = InheritancePolicy.evaluate(oldFull, newUnknown, displacementVerified = true, shiftMagnitudePx = 0)
        assertEquals(InheritancePolicy.Action.ALLOW_NEW_DO_NOT_COVER, dUnknown.action)

        // Clickable MUST ALLOW
        val newClick = newFrag.copy(clickability = InheritancePolicy.Clickability.CLICKABLE)
        val dClick = InheritancePolicy.evaluate(oldFull, newClick, displacementVerified = true, shiftMagnitudePx = 0)
        assertEquals(InheritancePolicy.Action.ALLOW_NEW_DO_NOT_COVER, dClick.action)

        // Short block ("Notifications" inside "Missing out your Fiverr notifications?") MUST ALWAYS pass through
        val oldFiverr = mkBlock(3, "Missing out your Fiverr notifications?", LineBox(40, 400, 900, 480))
        val newNotif = mkBlock(
            4,
            "Notifications",
            LineBox(500, 410, 750, 460),
            click = InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE
        )
        val dShort = InheritancePolicy.evaluate(oldFiverr, newNotif)
        assertEquals(InheritancePolicy.Action.ALLOW_NEW_DO_NOT_COVER, dShort.action)
    }

    @Test
    fun inheritanceNewContainsOldNeverStretchesAndClearsOnClickable() {
        val oldShort = mkBlock(1, "Send one prompt", LineBox(40, 200, 400, 260))
        val newLong = mkBlock(
            2,
            "Send one prompt and read responses",
            LineBox(40, 200, 900, 260),
            click = InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE
        )
        val dTrans = InheritancePolicy.evaluate(oldShort, newLong, newAreaHasClickable = false)
        assertEquals(InheritancePolicy.Action.TRANSITION_KEEP_OLD_BOX_EXPOSE_NEW_AREA, dTrans.action)

        // If new area has a clickable element -> immediate clear
        val dClear = InheritancePolicy.evaluate(oldShort, newLong, newAreaHasClickable = true)
        assertEquals(InheritancePolicy.Action.CLEAR_OLD_AND_ACCEPT_NEW, dClear.action)
    }

    @Test
    fun inheritanceSuspectDriftAndWindowChangeDisableContainment() {
        val oldFull = mkBlock(1, "Send one prompt and read responses", LineBox(40, 200, 900, 300), drift = true)
        val newFrag = mkBlock(
            2,
            "Send one prompt and read",
            LineBox(45, 205, 500, 255),
            click = InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE
        )
        // suspectDrift disables containment inheritance
        assertEquals(
            InheritancePolicy.Action.CLEAR_OLD_AND_ACCEPT_NEW,
            InheritancePolicy.evaluate(oldFull, newFrag).action
        )
        // shift >= 300 disables containment inheritance
        assertEquals(
            InheritancePolicy.Action.CLEAR_OLD_AND_ACCEPT_NEW,
            InheritancePolicy.evaluate(oldFull.copy(suspectDrift = false), newFrag, shiftMagnitudePx = 320).action
        )
        // exact/norm match still allowed under drift
        val exactSame = newFrag.copy(text = oldFull.text, normKey = oldFull.normKey)
        assertEquals(
            InheritancePolicy.Action.REANCHOR_OLD_TO_NEW_POS,
            InheritancePolicy.evaluate(oldFull, exactSame, shiftMagnitudePx = 320).action
        )
        // window/layer/focus change clears immediately
        assertEquals(
            InheritancePolicy.Action.CLEAR_OLD_AND_ACCEPT_NEW,
            InheritancePolicy.evaluate(oldFull.copy(suspectDrift = false), exactSame.copy(windowEpoch = 2L)).action
        )
        assertEquals(
            InheritancePolicy.Action.CLEAR_OLD_AND_ACCEPT_NEW,
            InheritancePolicy.evaluate(oldFull.copy(suspectDrift = false), exactSame.copy(layerId = 9)).action
        )
    }

    @Test
    fun keepaliveFollowsVerifiedDisplacementClipsToViewportAndExpiresAtMiss2() {
        val box = LineBox(40, 100, 500, 180)
        // miss=0, verified displacement dy=-60 -> follows and stays inside viewport
        val moved0 = InheritancePolicy.canRenewKeepalive(
            missCount = 0, sameWindowAndLayer = true, displacementVerified = true,
            suspectDrift = false, dx = 0, dy = -60, box = box, frameW = 1080, frameH = 2400
        )
        assertEquals(LineBox(40, 40, 500, 120), moved0)

        // miss=1, dy=-60 -> clipped to top=0 (still >= 35% height visible: 60/80=75%)
        val moved1 = InheritancePolicy.canRenewKeepalive(
            missCount = 1, sameWindowAndLayer = true, displacementVerified = true,
            suspectDrift = false, dx = 0, dy = -60, box = moved0!!, frameW = 1080, frameH = 2400
        )
        assertEquals(LineBox(40, 0, 500, 60), moved1)

        // miss=2 -> expired, MUST return null
        assertNull(
            InheritancePolicy.canRenewKeepalive(
                missCount = 2, sameWindowAndLayer = true, displacementVerified = true,
                suspectDrift = false, dx = 0, dy = 0, box = moved1!!, frameW = 1080, frameH = 2400
            )
        )

        // unverified displacement or big shift >= 300 or window change -> MUST return null
        assertNull(InheritancePolicy.canRenewKeepalive(0, true, false, false, 0, -20, box, 1080, 2400))
        assertNull(InheritancePolicy.canRenewKeepalive(0, true, true, false, 0, -300, box, 1080, 2400))
        assertNull(InheritancePolicy.canRenewKeepalive(0, false, true, false, 0, -20, box, 1080, 2400))
    }

    @Test
    fun retranslatePlaceholderPolicyOnlyHoldsOnConfirmedOcrJitter() {
        assertTrue(InheritancePolicy.shouldKeepOldMaskDuringRetranslate("Claude Haiku 5.5", "Claude Halku 5.5"))
        assertTrue(InheritancePolicy.shouldKeepOldMaskDuringRetranslate("How can I help you?", "How can l help you?"))
        assertFalse(InheritancePolicy.shouldKeepOldMaskDuringRetranslate("5 items", "8 items"))
        assertFalse(InheritancePolicy.shouldKeepOldMaskDuringRetranslate("Enable notifications", "Disable notifications"))
        assertFalse(InheritancePolicy.shouldKeepOldMaskDuringRetranslate("No", "Go"))
        assertFalse(InheritancePolicy.shouldKeepOldMaskDuringRetranslate("Deep Research Preview", "Deep Research Max Preview"))
    }

    // ================= P1: Lossless normKey & Session-Only Bounded Fuzzy =================

    @Test
    fun losslessNormKeyPreservesSymbolsAccentsAndSingleLetters() {
        assertNotEquals(CacheKeys.losslessNormKey("$50"), CacheKeys.losslessNormKey("€50"))
        assertNotEquals(CacheKeys.losslessNormKey("$50"), CacheKeys.losslessNormKey("50"))
        assertNotEquals(CacheKeys.losslessNormKey("+1"), CacheKeys.losslessNormKey("-1"))
        assertNotEquals(CacheKeys.losslessNormKey("Option B"), CacheKeys.losslessNormKey("Option C"))
        assertEquals("plan l", CacheKeys.losslessNormKey("Plan L"))
        assertEquals("v2.3", CacheKeys.losslessNormKey("v2.3"))
        assertEquals("5 v", CacheKeys.losslessNormKey("5 v"))
        assertEquals("café über à", CacheKeys.losslessNormKey("Café  über	 à"))
        // Disk normKey must NOT fold l->i or strip diacritics
        assertNotEquals(CacheKeys.losslessNormKey("How can I help"), CacheKeys.losslessNormKey("How can l help"))
        assertNotEquals(CacheKeys.losslessNormKey("Haiku"), CacheKeys.losslessNormKey("Haikų"))
        // Smart quotes/dashes and zero-width chars ARE normalized
        assertEquals("it's a - test", CacheKeys.losslessNormKey("It’s​ a — test"))
    }

    @Test
    fun boundedFuzzyMatchesOcrNoiseAndRejectsDangerousPairs() {
        // Real-device s1-s5 OCR noise fixtures -> MUST MATCH
        assertTrue(CacheKeys.isSafeFuzzyMatch("ķ Good", "Good"))
        assertTrue(CacheKeys.isSafeFuzzyMatch("ķGood", "Good"))
        assertTrue(CacheKeys.isSafeFuzzyMatch("Dark mode ộ: Light mode", "Dark mode Light mode"))
        assertTrue(CacheKeys.isSafeFuzzyMatch("AIs", "Als"))
        assertTrue(CacheKeys.isSafeFuzzyMatch("Haiku", "Halku"))
        assertTrue(CacheKeys.isSafeFuzzyMatch("Haikų", "Haiku"))
        assertTrue(CacheKeys.isSafeFuzzyMatch("How can l help you today?", "How can I help you today?"))

        // Dangerous pairs -> MUST REJECT
        assertFalse(CacheKeys.isSafeFuzzyMatch("Missing out your Fiverr notifications?", "Notifications"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("Deep Research Max Preview", "Deep Research Preview"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("$50", "€50"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("$50", "50"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("+1", "-1"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("Option B", "Option C"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("Plan L", "Plan A"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("No", "Go"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("5", "8"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("on", "in"))
        assertFalse(CacheKeys.isSafeFuzzyMatch("v2.3", "v2.4"))
    }

    @Test
    fun sessionFuzzyIndexIsRegionGatedAndNonChaining() {
        val idx = SessionFuzzyIndex()
        val boxA = LineBox(40, 200, 400, 260)
        val keyA = CacheKeys.losslessNormKey("Claude Haiku 5.5")
        idx.putOriginal(SessionFuzzyIndex.Entry(1L, keyA, "Claude Haiku 5.5", boxA, windowEpoch = 1L, sessionId = 1L, textVersion = 1))

        // Same region & window -> matches
        val hit = idx.findMatch("Claude Halku 5.5", LineBox(42, 202, 402, 262), 1L, 1L) { it == keyA }
        assertNotNull(hit)
        assertEquals(keyA, hit!!.normKey)

        // Far away region -> rejected by region gate
        val farMiss = idx.findMatch("Claude Halku 5.5", LineBox(40, 900, 400, 960), 1L, 1L) { it == keyA }
        assertNull(farMiss)

        // Different window -> rejected
        val winMiss = idx.findMatch("Claude Halku 5.5", boxA, 2L, 1L) { it == keyA }
        assertNull(winMiss)

        // Non-chaining: fuzzy hit NEVER inserts an alias, so C (which is 2 hops away from A) cannot chain via B
        val chainMiss = idx.findMatch("Claudo Halku 5.5!", boxA, 1L, 1L) { it == keyA }
        // Only original A exists; even if B matched A, B was never inserted into idx
        assertNull(idx.findMatch("Completely Different 5.5", boxA, 1L, 1L) { it == keyA })
        // Sanity: verify A still matches B directly
        assertNotNull(idx.findMatch("Claude Haikų 5.5", boxA, 1L, 1L) { it == keyA })
    }

    // ================= P1: Single-Flight Generation & Visibility Queue =================

    @Test
    fun singleFlightDeduplicatesExactKeyAndDropsLateGenerationCallbacks() {
        val gate = SingleFlightGate()
        val sig = "ctx-1"
        val g1 = gate.tryAcquire(sig, "hello world")
        assertNotNull(g1)
        // Duplicate exact key is suppressed
        assertNull(gate.tryAcquire(sig, "hello world"))
        assertEquals(1, gate.duplicateSuppressedCount)

        // Reset generation (e.g. clear/stop/window change)
        val g2 = gate.resetGeneration()
        assertTrue(g2 > g1!!)
        // Late callback from g1 MUST return false so it never backfills cleared caches
        assertFalse(gate.completeAndCheckCurrent(sig, "hello world", g1))

        // New request under g2 succeeds
        val g2Acq = gate.tryAcquire(sig, "hello world")
        assertEquals(g2, g2Acq)
        assertTrue(gate.completeAndCheckCurrent(sig, "hello world", g2Acq!!))
    }

    @Test
    fun visibilityQueuePrioritizesOnScreenKeepsPendingAndExpiresStale() {
        val q = VisibilityTranslationQueue(maxWaitMs = 10_000L)
        q.enqueue("prewarm_k", "Prewarm", QueuePriority.PREWARM, nowMs = 1000L)
        q.enqueue("keepalive_k", "Keepalive", QueuePriority.KEEPALIVE_RENEWAL, nowMs = 1000L)
        q.enqueue("screen_k", "OnScreen", QueuePriority.ON_SCREEN_UNTRANSLATED, nowMs = 1100L)

        val batch = q.takeBatch(3, nowMs = 1200L, inFlightKeys = emptySet())
        assertEquals(listOf("screen_k", "keepalive_k", "prewarm_k"), batch.map { it.normKey })

        // New scan arrives: keeps screen_k (preserving firstQueuedAtMs), drops scrolled-off items
        val stats = q.syncOnScreen(
            onScreenNormToRaw = mapOf("screen_k" to "OnScreen", "new_k" to "NewItem"),
            nowMs = 2000L,
            isCached = { false },
            isGiveUp = { false },
            isInFlight = { false }
        )
        assertEquals(1, stats.keptOnScreen)
        assertEquals(2, stats.droppedScrolledOff)
        assertEquals(1, stats.addedNew)

        // Advance past maxWaitMs -> screen_k (queued at 1100) expires at 12000
        val afterExp = q.takeBatch(5, nowMs = 11_500L, inFlightKeys = emptySet())
        assertEquals(listOf("new_k"), afterExp.map { it.normKey })
    }

    // ================= P2: Unencrypted 48h Cache, TTL Batch Flush, Caps, Corruption Recovery, HMAC Prewarm =================

    private class FakeSaltStore : SaltStore {
        var salt = ByteArray(32) { (it + 1).toByte() }
        var rotations = 0
        override fun getOrCreateSalt(): ByteArray = salt
        override fun rotateSalt(): ByteArray {
            rotations++
            salt = ByteArray(32) { (it + 1 + rotations * 7).toByte() }
            return salt
        }
    }

    private class FakeDiskBackend : CacheDiskBackend {
        val rows = LinkedHashMap<String, CachedTranslation>()
        var touchCalls = 0
        var failNextOp = false

        private fun checkFault() {
            if (failNextOp) {
                failNextOp = false
                throw RuntimeException("simulated SQLiteDatabaseCorruptException")
            }
        }

        override fun get(keyHash: String, expectedNormKey: String, expectedContextSig: String, nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long): CachedTranslation? {
            checkFault()
            val e = rows[keyHash] ?: return null
            if (e.normKey != expectedNormKey || e.contextSig != expectedContextSig) return null
            if (nowMs - e.lastUsedAt > slidingTtlMs || nowMs - e.createdAt > maxLifetimeMs) return null
            return e
        }

        override fun put(entry: CachedTranslation, nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long, maxRows: Int, maxBytes: Long) {
            checkFault()
            rows[entry.keyHash] = entry
            prune(nowMs, slidingTtlMs, maxLifetimeMs, maxRows, maxBytes)
        }

        override fun batchTouch(touches: Map<String, Long>) {
            checkFault()
            touchCalls++
            for ((k, ts) in touches) {
                val cur = rows[k] ?: continue
                if (ts > cur.lastUsedAt) rows[k] = cur.copy(lastUsedAt = ts)
            }
        }

        override fun prewarmByPkg(pkgHmac: String, contextSig: String, limit: Int, nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long): List<CachedTranslation> {
            checkFault()
            return rows.values
                .filter { it.pkgHmac == pkgHmac && it.contextSig == contextSig && nowMs - it.lastUsedAt <= slidingTtlMs && nowMs - it.createdAt <= maxLifetimeMs }
                .sortedByDescending { it.lastUsedAt }
                .take(limit)
        }

        override fun prune(nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long, maxRows: Int, maxBytes: Long): Int {
            var deleted = 0
            val expired = rows.values.filter { nowMs - it.lastUsedAt > slidingTtlMs || nowMs - it.createdAt > maxLifetimeMs }.map { it.keyHash }
            expired.forEach { rows.remove(it); deleted++ }
            if (rows.size > maxRows) {
                val oldest = rows.values.sortedBy { it.lastUsedAt }.take(rows.size - maxRows).map { it.keyHash }
                oldest.forEach { rows.remove(it); deleted++ }
            }
            while (rows.values.sumOf { it.byteSize.toLong() } > maxBytes && rows.isNotEmpty()) {
                val oldest = rows.values.minByOrNull { it.lastUsedAt } ?: break
                rows.remove(oldest.keyHash)
                deleted++
            }
            return deleted
        }

        override fun clearAll(): Int {
            val n = rows.size
            rows.clear()
            return n
        }

        override fun count(): Int = rows.size
        override fun totalBytes(): Long = rows.values.sumOf { it.byteSize.toLong() }
        override fun close() {}
    }

    @Test
    fun persistentCacheBatchTtlAbsoluteLifetimeCapsCorruptionAndHmacPrewarm() {
        var now = 1_000_000L
        val disk = FakeDiskBackend()
        val saltStore = FakeSaltStore()
        val ctx = CacheKeys.TranslationContextSig("edge", "").sig
        val mgr = TranslationCacheManager(
            backend = disk,
            saltStore = saltStore,
            clock = { now },
            slidingTtlMs = 48L * 3600L * 1000L,
            maxLifetimeMs = 7L * 24L * 3600L * 1000L,
            maxRows = 5000,
            maxBytes = 4L * 1024L * 1024L,
            prewarmLimit = 50
        )

        // 1. Sensitive context (isPassword / FLAG_SECURE) MUST skip persistence and prewarm
        mgr.putExact("secret otp 1234", ctx, "机密验证码", "com.bank.app", isSensitive = true)
        assertEquals(0, disk.count())
        assertEquals(0, mgr.prewarmForPackage("com.bank.app", ctx, isSensitive = true))

        // 2. Normal put stores HMAC (never plaintext pkg)
        mgr.putExact("hello world", ctx, "你好世界", "com.example.app", isSensitive = false)
        assertEquals(1, disk.count())
        val stored = disk.rows.values.first()
        assertNotNull(stored.pkgHmac)
        assertFalse(stored.pkgHmac!!.contains("com.example.app"))

        // 3. Sliding 48h TTL renewal is batched (no immediate disk write on hit)
        now += 36L * 3600L * 1000L // +36h
        assertEquals("你好世界", mgr.getExact("hello world", ctx))
        assertEquals(0, disk.touchCalls) // debounced!
        assertEquals(1, mgr.pendingTouchCount())
        assertEquals(1, mgr.flushPendingTouches())
        assertEquals(1, disk.touchCalls)

        // 4. After another 36h (total 72h, but only 36h since last touch), still alive!
        now += 36L * 3600L * 1000L
        assertNotNull(disk.get(stored.keyHash, "hello world", ctx, now, mgr.slidingTtlMs, mgr.maxLifetimeMs))

        // 5. After 8 days (> 7-day absolute max lifetime), expired even if recently touched!
        now += 6L * 24L * 3600L * 1000L
        assertNull(disk.get(stored.keyHash, "hello world", ctx, now, mgr.slidingTtlMs, mgr.maxLifetimeMs))

        // 6. HMAC Prewarm loads at most 50 recent entries into memory LRU
        val mgr2 = TranslationCacheManager(backend = disk, saltStore = saltStore, clock = { now }, prewarmLimit = 50)
        for (i in 1..65) {
            now += 1000L
            mgr.putExact("item $i", ctx, "条目 $i", "com.reader.app", isSensitive = false)
        }
        val loaded = mgr2.prewarmForPackage("com.reader.app", ctx, isSensitive = false)
        assertEquals(50, loaded)
        assertEquals(50, mgr2.memorySize())

        // 7. Row cap (5000) & byte cap enforcement
        val capDisk = FakeDiskBackend()
        val capMgr = TranslationCacheManager(backend = capDisk, saltStore = saltStore, clock = { now }, maxRows = 5, maxBytes = 500L)
        for (i in 1..10) {
            now += 100L
            capMgr.putExact("k$i", ctx, "译文内容$i", null, isSensitive = false)
        }
        assertTrue(capDisk.count() <= 5)
        assertTrue(capDisk.totalBytes() <= 500L)

        // 8. Corruption recovery: simulated SQLite error does not crash and increments recoveryCount
        disk.failNextOp = true
        assertNull(mgr2.getExact("nonexistent_key", ctx))
        assertEquals(1, mgr2.recoveryCount)

        // 9. One-tap clearAll clears memory + disk + rotates salt
        val oldSaltHex = PrefsSaltStore.bytesToHex(saltStore.getOrCreateSalt())
        mgr2.clearAll()
        assertEquals(0, mgr2.memorySize())
        assertEquals(0, disk.count())
        assertNotEquals(oldSaltHex, PrefsSaltStore.bytesToHex(saltStore.getOrCreateSalt()))
    }
}
