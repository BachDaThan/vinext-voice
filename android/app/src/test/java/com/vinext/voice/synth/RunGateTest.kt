package com.vinext.voice.synth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Field regression (Galaxy A71 logcat): `Long monitor contention ...
 * at OrtSession.run() ... in cancelRequests() for 728ms`. The cancel
 * path used to synchronize on the same monitor the rendering thread
 * holds for the whole inference, so stopping/chapter-switching waited
 * for the in-flight run. [ActiveRunGate] publishes the terminate action
 * atomically; [OrtSupport.Session.terminateActive] no longer takes the
 * run monitor at all.
 *
 * The fake "run" below reproduces Session.run's shape faithfully: a
 * synchronized region (the monitor) with a long blocking call inside.
 */
class RunGateTest {

    @Test(timeout = 30_000)
    fun terminateNowDoesNotWaitForTheRunMonitor() {
        val gate = ActiveRunGate()
        val terminated = AtomicBoolean(false)
        val runMonitor = Any()
        val runEntered = CountDownLatch(1)
        val releaseRun = CountDownLatch(1)

        val runner = Thread({
            synchronized(runMonitor) {
                gate.begin { terminated.set(true) }
                runEntered.countDown()
                releaseRun.await(10, TimeUnit.SECONDS)
                gate.end { terminated.set(true) }
            }
        }, "vinext-render").apply { isDaemon = true; start() }
        assertTrue(runEntered.await(5, TimeUnit.SECONDS))

        // The cancel path (Binder thread) fires terminate while the run
        // still holds its monitor: it must return immediately.
        val canceller = Thread({ gate.terminateNow() }, "binder-cancel")
            .apply { isDaemon = true; start() }
        canceller.join(2_000)
        assertFalse("terminateNow blocked on the run monitor", canceller.isAlive)
        assertTrue("terminate action must have fired", terminated.get())

        releaseRun.countDown()
        runner.join(5_000)
        assertFalse(runner.isAlive)
    }

    @Test
    fun terminateWithNoActiveRunIsNoOp() {
        val gate = ActiveRunGate()
        gate.terminateNow() // must not throw
        gate.terminateNow()
    }

    @Test
    fun endedActionIsNotInvokedAgain() {
        val gate = ActiveRunGate()
        val calls = AtomicBoolean(false)
        val action: () -> Unit = { calls.set(true) }
        gate.begin(action)
        gate.end(action)
        gate.terminateNow()
        assertFalse(calls.get())
    }

    @Test
    fun endDoesNotWithdrawANewerRun() {
        val gate = ActiveRunGate()
        val first = AtomicBoolean(false)
        val second = AtomicBoolean(false)
        val firstAction: () -> Unit = { first.set(true) }
        val secondAction: () -> Unit = { second.set(true) }
        gate.begin(firstAction)
        gate.begin(secondAction)
        // The first run finishes late; its end() must not clear run two.
        gate.end(firstAction)
        gate.terminateNow()
        assertFalse(first.get())
        assertTrue(second.get())
    }

    @Test
    fun gateSurvivesManySequentialRuns() {
        val gate = ActiveRunGate()
        var invocations = 0
        repeat(100) { iteration ->
            val action: () -> Unit = { invocations++ }
            gate.begin(action)
            if (iteration % 2 == 0) gate.terminateNow()
            gate.end(action)
        }
        assertEquals(50, invocations)
        gate.terminateNow()
        assertEquals(50, invocations)
    }
}
