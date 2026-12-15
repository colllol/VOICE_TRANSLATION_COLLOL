package com.livevoice.app

import org.junit.Assert.*
import org.junit.Test

class PcmStreamTest {
    @Test fun orderedEndAndRestart() {
        val order = PcmOrder()
        assertTrue(order.accept("in-1", 0, false))
        assertTrue(order.accept("out-1", 0, false))
        assertFalse(order.accept("in-1", 0, false))
        assertTrue(order.accept("in-1", 1, true))
        assertFalse(order.accept("in-1", 1, true))
        assertTrue(order.accept("out-1", 1, true))
        assertTrue(order.accept("in-2", 0, true))
    }

    @Test fun missingAudioNeverSplicesTail() {
        val order = PcmOrder()
        assertFalse(order.accept("in-1", 1, false))
        assertTrue(order.accept("in-2", 0, false))
        assertFalse(order.accept("in-2", 2, false))
        assertFalse(order.accept("in-2", 3, true))
        assertTrue(order.accept("in-3", 0, true))
    }
}
