package io.github.gcbond.openhc.bridge

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BridgeTouchGateTest {
    @Test fun retiredAndDelayedGesturesCannotResumeAfterReconnect() {
        val gate = BridgeTouchGate()
        repeat(10000) {
            val t = 3_000_000_000L + it * 1000L
            gate.reset(t)
            assertFalse(gate.accept(t-1, t, t, true, false))
            assertFalse(gate.accept(t, t, t+501, true, false))
            assertTrue(gate.accept(t, t, t, true, false))
            assertTrue(gate.accept(t, t+1, t+1, false, false))
            gate.reset(t+2)
            assertFalse(gate.accept(t, t+3, t+3, false, true))
            assertTrue(gate.accept(t+4, t+4, t+4, true, false))
            assertTrue(gate.accept(t+4, t+5, t+5, false, true))
            assertFalse(gate.accept(t+4, t+6, t+6, false, false))
        }
    }
}
