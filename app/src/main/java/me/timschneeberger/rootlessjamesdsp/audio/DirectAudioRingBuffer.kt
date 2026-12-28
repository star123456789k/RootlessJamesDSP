package me.timschneeberger.rootlessjamesdsp.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock

/**
 * Off-heap direct-memory SPSC audio ring buffer decoupling capture I/O from
 * DSP processing and AudioTrack playback.
 *
 * - Producer ([write]) never blocks waiting for the consumer: if full, oldest
 *   whole frames are dropped cleanly so Android's r_submix AudioRecord FIFO
 *   never stalls or overruns on backpressure.
 * - Consumer ([readBlocking]) waits until [cushionFrames] have accumulated on
 *   startup/resume (priming cushion) before draining steady blocks, absorbing
 *   app-switch CPU/GC bursts and Bluetooth A2DP jitter.
 * - Uses two pre-allocated [ByteBuffer.duplicate] views so hot-path reads and
 *   writes perform zero Java heap allocations.
 */
class DirectAudioRingBuffer(
    val capacityFrames: Int,
    val frameBytes: Int,
    cushionFrames: Int = 0,
) {
    init {
        require(capacityFrames > 0) { "capacityFrames must be positive" }
        require(frameBytes > 0) { "frameBytes must be positive" }
    }

    val capacityBytes: Int = capacityFrames * frameBytes
    val cushionBytes: Int = cushionFrames.coerceIn(0, capacityFrames) * frameBytes

    private val backingBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(capacityBytes).order(ByteOrder.nativeOrder())
    private val writerView: ByteBuffer =
        backingBuffer.duplicate().order(ByteOrder.nativeOrder())
    private val readerView: ByteBuffer =
        backingBuffer.duplicate().order(ByteOrder.nativeOrder())

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()

    private var readPos = 0
    private var writePos = 0
    private var availableBytes = 0
    private var priming = cushionBytes > 0
    private var closed = false
    private var waitingThresholdBytes = 0
    private var droppedFrames = 0L

    fun availableFrames(): Int {
        lock.lock()
        try {
            return availableBytes / frameBytes
        } finally {
            lock.unlock()
        }
    }

    fun droppedFrameCount(): Long {
        lock.lock()
        try {
            return droppedFrames
        } finally {
            lock.unlock()
        }
    }

    /**
     * Copies up to [byteCount] bytes (truncated to whole frames) from `src[0..byteCount)`
     * into the ring buffer without blocking. Returns bytes written, or -1 if closed.
     */
    fun write(src: ByteBuffer, byteCount: Int): Int {
        val aligned = (byteCount.coerceAtMost(src.capacity()) / frameBytes) * frameBytes
        if (aligned <= 0) return 0

        val srcStart: Int
        val copyBytes: Int
        val skippedFrames: Long
        if (aligned > capacityBytes) {
            srcStart = aligned - capacityBytes
            copyBytes = capacityBytes
            skippedFrames = (srcStart / frameBytes).toLong()
        } else {
            srcStart = 0
            copyBytes = aligned
            skippedFrames = 0L
        }

        lock.lock()
        try {
            if (closed) return -1
            if (skippedFrames > 0L) {
                droppedFrames += skippedFrames
            }
            if (availableBytes + copyBytes > capacityBytes) {
                val overflow = availableBytes + copyBytes - capacityBytes
                var nextReadPos = readPos + overflow
                if (nextReadPos >= capacityBytes) nextReadPos -= capacityBytes
                readPos = nextReadPos
                availableBytes -= overflow
                droppedFrames += (overflow / frameBytes).toLong()
            }

            val firstPart = minOf(copyBytes, capacityBytes - writePos)
            src.limit(srcStart + firstPart)
            src.position(srcStart)
            writerView.limit(writePos + firstPart)
            writerView.position(writePos)
            writerView.put(src)

            if (firstPart < copyBytes) {
                val secondPart = copyBytes - firstPart
                src.limit(srcStart + copyBytes)
                src.position(srcStart + firstPart)
                writerView.limit(secondPart)
                writerView.position(0)
                writerView.put(src)
            }

            var nextWritePos = writePos + copyBytes
            if (nextWritePos >= capacityBytes) nextWritePos -= capacityBytes
            writePos = nextWritePos
            availableBytes += copyBytes

            if (waitingThresholdBytes > 0 && availableBytes >= waitingThresholdBytes) {
                notEmpty.signal()
            }
            return copyBytes
        } finally {
            lock.unlock()
        }
    }

    /**
     * Blocks until [requestedBytes] (and [cushionBytes] while priming) are available,
     * [timeoutMs] elapses, or [close] is called.
     *
     * On success, copies into `dst[0..alignedReq)`, sets `dst.position(0)` and
     * `dst.limit(alignedReq)`, and returns `alignedReq`.
     * Returns `0` on timeout, or `-1` when closed/interrupted.
     */
    fun readBlocking(dst: ByteBuffer, requestedBytes: Int, timeoutMs: Long): Int {
        val alignedReq = (requestedBytes / frameBytes) * frameBytes
        if (alignedReq <= 0 || alignedReq > capacityBytes || alignedReq > dst.capacity()) {
            return 0
        }

        lock.lock()
        try {
            val targetBytes = if (priming) maxOf(alignedReq, cushionBytes) else alignedReq
            var remainingNs = timeoutMs.coerceAtLeast(1L) * 1_000_000L
            waitingThresholdBytes = targetBytes
            try {
                while (!closed && availableBytes < targetBytes) {
                    if (remainingNs <= 0L) {
                        return 0
                    }
                    remainingNs = try {
                        notEmpty.awaitNanos(remainingNs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return -1
                    }
                }
            } finally {
                waitingThresholdBytes = 0
            }

            if (closed) return -1
            priming = false

            val firstPart = minOf(alignedReq, capacityBytes - readPos)
            dst.limit(alignedReq)
            dst.position(0)
            readerView.limit(readPos + firstPart)
            readerView.position(readPos)
            dst.put(readerView)

            if (firstPart < alignedReq) {
                val secondPart = alignedReq - firstPart
                readerView.limit(secondPart)
                readerView.position(0)
                dst.put(readerView)
            }

            var nextReadPos = readPos + alignedReq
            if (nextReadPos >= capacityBytes) nextReadPos -= capacityBytes
            readPos = nextReadPos
            availableBytes -= alignedReq
            dst.position(0)
            dst.limit(alignedReq)
            return alignedReq
        } finally {
            lock.unlock()
        }
    }

    fun clear() {
        lock.lock()
        try {
            readPos = 0
            writePos = 0
            availableBytes = 0
            priming = cushionBytes > 0
        } finally {
            lock.unlock()
        }
    }

    fun close() {
        lock.lock()
        try {
            closed = true
            notEmpty.signalAll()
        } finally {
            lock.unlock()
        }
    }
}
