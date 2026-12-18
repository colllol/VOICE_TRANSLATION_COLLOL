package com.livevoice.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WsHandshakeWatchdogTest {
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    @After fun shutdown() {
        scheduler.shutdownNow()
        SessionBus.reset()
    }

    @Test fun unansweredHandshakeTimesOutOnce() {
        val count = AtomicInteger()
        val fired = CountDownLatch(1)
        val watchdog = SessionHandshakeWatchdog(scheduler, 60) {
            count.incrementAndGet()
            fired.countDown()
        }

        watchdog.start()
        assertTrue(fired.await(2, TimeUnit.SECONDS))
        assertFalse(watchdog.ready())
        assertEquals(1, count.get())
    }

    @Test fun readyHandshakeCancelsDeadline() {
        val count = AtomicInteger()
        val watchdog = SessionHandshakeWatchdog(scheduler, 100) { count.incrementAndGet() }

        watchdog.start()
        assertTrue(watchdog.ready())
        assertFalse(watchdog.ready())
        Thread.sleep(250)
        assertEquals(0, count.get())
    }

    @Test fun cancelledHandshakeCannotFailLater() {
        val count = AtomicInteger()
        val watchdog = SessionHandshakeWatchdog(scheduler, 100) { count.incrementAndGet() }

        watchdog.start()
        watchdog.cancel()
        assertFalse(watchdog.ready())
        Thread.sleep(250)
        assertEquals(0, count.get())
    }

    @Test fun cannotStartWithInvalidDeadline() {
        val watchdog = SessionHandshakeWatchdog(scheduler, 0) {
            throw AssertionError("A zero deadline must not be scheduled")
        }
        assertFalse(watchdog.start())
        assertFalse(watchdog.ready())
    }

    @Test fun readyOnlyOpensCurrentSessionOnce() {
        SessionBus.setConn(ConnState.CONNECTING)
        val watchdog = SessionHandshakeWatchdog(scheduler, 5_000) { }
        assertFalse(watchdog.ready())
        assertTrue(watchdog.start())
        assertFalse(watchdog.start())
        fun receive(raw: String) = handleServerMessage(raw, SessionBus) { id ->
            id == "current" && watchdog.ready()
        }
        receive("""{"type":"session.ready","sessionId":"other"}""")
        receive("""{"type":"session.ready"}""")
        assertEquals(ConnState.CONNECTING, SessionBus.state.value.conn)
        receive("""{"type":"session.ready","sessionId":"current"}""")
        assertEquals(ConnState.READY, SessionBus.state.value.conn)
        receive("""{"type":"asr.final","utteranceId":"in-1","text":"Now"}""")
        receive("""{"type":"session.ready","sessionId":"current"}""")
        assertEquals("Now", SessionBus.state.value.hud.sourceText)
    }
}
