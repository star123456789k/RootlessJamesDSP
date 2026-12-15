package me.timschneeberger.rootlessjamesdsp.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DirectAudioRingBufferTest {

    private val frameBytes = 8 // stereo float (2 * 4 bytes)

    @Test
    fun `write and read preserve float samples across wrap-around`() {
        val ring = DirectAudioRingBuffer(capacityFrames = 16, frameBytes = frameBytes, cushionFrames = 0)
        val src = ByteBuffer.allocateDirect(10 * frameBytes).order(ByteOrder.nativeOrder())
        val srcFloats = src.asFloatBuffer()
        val dst = ByteBuffer.allocateDirect(10 * frameBytes).order(ByteOrder.nativeOrder())
        val dstFloats = dst.asFloatBuffer()

        // Advance writePos/readPos to 10 frames so the next 10-frame write wraps around capacity 16
        for (i in 0 until 20) srcFloats.put(i, i.toFloat())
        assertEquals(10 * frameBytes, ring.write(src, 10 * frameBytes))
        assertEquals(10 * frameBytes, ring.readBlocking(dst, 10 * frameBytes, 100L))
        for (i in 0 until 20) assertEquals(i.toFloat(), dstFloats.get(i), 0f)

        // Second write wraps across the end of the 16-frame backing buffer
        for (i in 0 until 20) srcFloats.put(i, (100 + i).toFloat())
        assertEquals(10 * frameBytes, ring.write(src, 10 * frameBytes))
        assertEquals(10 * frameBytes, ring.readBlocking(dst, 10 * frameBytes, 100L))
        for (i in 0 until 20) assertEquals((100 + i).toFloat(), dstFloats.get(i), 0f)
        assertEquals(0, ring.availableFrames())
        assertEquals(0L, ring.droppedFrameCount())
    }

    @Test
    fun `overflow drops oldest whole frames without blocking`() {
        val ring = DirectAudioRingBuffer(capacityFrames = 8, frameBytes = frameBytes, cushionFrames = 0)
        val src = ByteBuffer.allocateDirect(6 * frameBytes).order(ByteOrder.nativeOrder())
        val srcFloats = src.asFloatBuffer()
        val dst = ByteBuffer.allocateDirect(8 * frameBytes).order(ByteOrder.nativeOrder())
        val dstFloats = dst.asFloatBuffer()

        // Write frames 0..5
        for (f in 0 until 6) {
            srcFloats.put(f * 2, f.toFloat())
            srcFloats.put(f * 2 + 1, -f.toFloat())
        }
        ring.write(src, 6 * frameBytes)

        // Write frames 6..11 -> total 12 > capacity 8, so oldest 4 frames (0..3) are dropped
        for (f in 0 until 6) {
            srcFloats.put(f * 2, (6 + f).toFloat())
            srcFloats.put(f * 2 + 1, -(6 + f).toFloat())
        }
        ring.write(src, 6 * frameBytes)

        assertEquals(8, ring.availableFrames())
        assertEquals(4L, ring.droppedFrameCount())
        assertEquals(8 * frameBytes, ring.readBlocking(dst, 8 * frameBytes, 100L))
        for (f in 0 until 8) {
            assertEquals((4 + f).toFloat(), dstFloats.get(f * 2), 0f)
            assertEquals(-(4 + f).toFloat(), dstFloats.get(f * 2 + 1), 0f)
        }
    }

    @Test
    fun `priming cushion waits until threshold then drains normally`() {
        val ring = DirectAudioRingBuffer(capacityFrames = 16, frameBytes = frameBytes, cushionFrames = 8)
        val src = ByteBuffer.allocateDirect(4 * frameBytes).order(ByteOrder.nativeOrder())
        val dst = ByteBuffer.allocateDirect(4 * frameBytes).order(ByteOrder.nativeOrder())

        // 4 frames < 8-frame priming cushion -> readBlocking times out with 0
        ring.write(src, 4 * frameBytes)
        assertEquals(0, ring.readBlocking(dst, 4 * frameBytes, 20L))

        // Add 4 more frames -> 8 frames >= cushion -> read succeeds and exits priming
        ring.write(src, 4 * frameBytes)
        assertEquals(4 * frameBytes, ring.readBlocking(dst, 4 * frameBytes, 50L))
        // Now unprimed: remaining 4 frames can be read immediately even though < 8
        assertEquals(4 * frameBytes, ring.readBlocking(dst, 4 * frameBytes, 50L))
    }

    @Test
    fun `close wakes blocked consumer and returns -1`() {
        val ring = DirectAudioRingBuffer(capacityFrames = 16, frameBytes = frameBytes, cushionFrames = 4)
        val dst = ByteBuffer.allocateDirect(4 * frameBytes).order(ByteOrder.nativeOrder())
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicInteger(99)

        val reader = Thread {
            started.countDown()
            result.set(ring.readBlocking(dst, 4 * frameBytes, 5_000L))
            finished.countDown()
        }
        reader.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(30)
        ring.close()
        assertTrue(finished.await(1, TimeUnit.SECONDS))
        assertEquals(-1, result.get())
    }
}
