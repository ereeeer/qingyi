package app.qingyi

import java.util.concurrent.CompletableFuture
import org.junit.Assert.*
import org.junit.Test

class SentenceTimeout104RegressionTest {
    private data class Job(val key: String, val generation: Long, val result: CompletableFuture<String> = CompletableFuture())

    private fun queue() = GlobalSentenceQueue<Job>({ it.key }, { 1 }, { it.generation })

    @Test
    fun timedOutUnsentSentenceIsRemovedAndDoesNotCountAsFailure() {
        val jobs = queue()
        val tracker = SentenceGiveUpTracker()
        tracker.registerParent("paragraph", listOf("sentence"))

        repeat(4) {
            val job = Job("sentence", 1L)
            jobs.offer(job, it.toLong())
            val result = SentenceWait.await(job.result, 1L) {
                jobs.cancelIfSame(job.key, job)
                job.result.complete("wait_timeout")
                "wait_timeout"
            }
            assertEquals("wait_timeout", result)
            // The caller records only actually-called failures.
            tracker.record(job.key, SentenceGiveUpTracker.Kind.MISSING, false, it.toLong())
            assertTrue(job.result.isDone)
            assertFalse(SentenceDispatchGuard.shouldSend(1, 1, "sig", "sig", false, false,
                alreadyDone = job.result.isDone))
        }
        assertEquals(0, jobs.size())
        assertFalse(tracker.isGiveUp("paragraph", 1_000L))
    }

    @Test
    fun timeoutForOldGenerationCannotKillReplacementWithSameKey() {
        val jobs = queue()
        val old = Job("sentence", 1L)
        val replacement = Job("sentence", 2L)
        jobs.offer(old, 0L)
        jobs.offer(replacement, 10L)

        SentenceWait.await(old.result, 1L) {
            assertNull(jobs.cancelIfSame(old.key, old))
            old.result.complete("wait_timeout")
            "wait_timeout"
        }
        assertEquals(1, jobs.size())
        val dispatched = jobs.pollBatch(4, 11L).single().item
        assertSame(replacement, dispatched)
        assertTrue(SentenceDispatchGuard.shouldSend(dispatched.generation, 2L,
            "sig", "sig", false, false, alreadyDone = dispatched.result.isDone))
        dispatched.result.complete("已翻译")
        assertEquals("已翻译", SentenceWait.await(dispatched.result, 1L) { "wait_timeout" })
        jobs.completeBatch(1)
    }

    @Test
    fun completedSentenceBeforeDeadlineIsKept() {
        val ready = CompletableFuture.completedFuture("成功句")
        assertEquals("成功句", SentenceWait.await(ready, 1L) { "wait_timeout" })
    }
}
