package io.github.gcbond.openhc.bridge

import android.view.KeyEvent
import io.github.gcbond.openhc.audio.convertVehiclePcm
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HyperCarBridgeTest {
    @Test fun mapsCarControlsWithoutInventingUnknownPhoneCommands() {
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, hyperCarKey(0x30007))
        assertEquals(KeyEvent.KEYCODE_BACK, hyperCarKey(0x30001))
        assertEquals(KeyEvent.KEYCODE_CALL, hyperCarKey(0xb0020))
        assertEquals(KeyEvent.KEYCODE_MEDIA_STOP, hyperCarKey(0xb7))
        assertNull(hyperCarKey(0x31001))
    }

    @Test fun convertsCarPlayMonoPcmForTheNegotiatedMicStream() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(pcm, convertVehiclePcm(pcm, 16_000, 16_000, 1))
        assertArrayEquals(byteArrayOf(1, 2, 1, 2, 3, 4, 3, 4), convertVehiclePcm(pcm, 16_000, 16_000, 2))
        assertArrayEquals(byteArrayOf(1, 2), convertVehiclePcm(pcm, 16_000, 8_000, 1))
    }
}
