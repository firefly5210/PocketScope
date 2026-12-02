package com.pocketscope.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RingBufferTest {

    @Test
    fun doubleRingBuffer_preservesOrderBeforeAndAfterWrapAround() {
        val buf = DoubleRingBuffer(capacity = 4)
        assertEquals(0, buf.size)
        assertFalse(buf.isFull)

        buf.push(1.0)
        buf.push(2.0)
        assertArrayEquals(doubleArrayOf(1.0, 2.0), buf.snapshot(), 1e-9)

        buf.push(3.0)
        buf.push(4.0)
        assertTrue(buf.isFull)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0, 4.0), buf.snapshot(), 1e-9)

        // Wrap around
        buf.push(5.0)
        buf.push(6.0)
        assertEquals(4, buf.size)
        assertArrayEquals(doubleArrayOf(3.0, 4.0, 5.0, 6.0), buf.snapshot(), 1e-9)
        assertArrayEquals(doubleArrayOf(5.0, 6.0), buf.snapshotLast(2), 1e-9)

        buf.clear()
        assertEquals(0, buf.size)
        assertEquals(0, buf.snapshot().size)
    }

    @Test
    fun sampleRingBuffer_synchronizesTimestampsRawAndFilteredAcrossWrap() {
        val buf = SampleRingBuffer(capacity = 3)
        buf.push(1000L, 1.0, 1.0)
        buf.push(1010L, 2.0, 1.5)
        buf.push(1020L, 3.0, 2.0)
        buf.push(1030L, 4.0, 3.0)
        buf.push(1040L, 5.0, 4.0)

        val snap = buf.snapshot()
        assertEquals(3, snap.size)
        assertArrayEquals(longArrayOf(1020L, 1030L, 1040L), snap.timestampsMs)
        assertArrayEquals(doubleArrayOf(3.0, 4.0, 5.0), snap.raw, 1e-9)
        assertArrayEquals(doubleArrayOf(2.0, 3.0, 4.0), snap.filtered, 1e-9)

        val lastTwo = buf.snapshot(2)
        assertArrayEquals(longArrayOf(1030L, 1040L), lastTwo.timestampsMs)
        assertArrayEquals(doubleArrayOf(4.0, 5.0), lastTwo.raw, 1e-9)
    }
}
