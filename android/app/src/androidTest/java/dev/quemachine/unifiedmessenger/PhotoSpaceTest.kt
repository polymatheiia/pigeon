package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoSpaceTest {
    @Test
    fun aBigPhotoIsReservedAtTheSizeItWillBeShownAt() {
        assertEquals(480 to 360, reservedPhotoSize(4000, 3000, 480))
        assertEquals(270 to 480, reservedPhotoSize(1080, 1920, 480))
    }

    @Test
    fun aSmallPhotoKeepsItsOwnSize() {
        assertEquals(100 to 50, reservedPhotoSize(100, 50, 480))
    }

    @Test
    fun noRoomIsKeptForAPhotoOfUnknownSize() {
        assertNull(reservedPhotoSize(0, 0, 480))
        assertNull(reservedPhotoSize(640, 0, 480))
        assertNull(reservedPhotoSize(640, 480, 0))
    }
}
