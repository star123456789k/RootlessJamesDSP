package me.timschneeberger.rootlessjamesdsp.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Lock-free off-heap direct-memory SPSC audio ring buffer decoupling capture I/O
 * from DSP processing and AudioTrack playback.
 *
 * - Producer ([write]) is wait-free and never blocks on a mutex: on normal writes
 *   it writes disjoint memory and publishes [writeTotalBytes] with release semantics;
 *   if full, oldest whole frames are dropped atomically via a seqlock-guarded
 *   [readTotalBytes] advance so Android's r_submix AudioRecord FIFO never stalls.
 * - Consumer ([readBlocking]) copies without holding any lock and validates against
 *   overflow/clear via [overwriteSeq] + CAS on [readTotalBytes], guaranteeing zero
 *   torn frames even under extreme overflow. Parks with [LockSupport.parkNanos] only
 *   when insufficient data is available (including startup/resume [cushionFrames]).
 * - Uses two pre-allocated [ByteBuffer.duplicate] views so hot-path reads and writes
 *   perform zero Java heap allocations.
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

    private val writeTotalBytes = AtomicLong(0L)
    private val readTotalBytes = AtomicLong(0L)
    private val overwriteSeq = AtomicLong(0L)
    private val droppedFrames = AtomicLong(0L)

    private val priming = AtomicBoolean(cushionBytes > 0)
    private val closed = AtomicBoolean(false)

    private val consumerThread = AtomicReference<Thread?>(null)
    private val waitingThresholdBytes = AtomicInteger(0)

    fun availableFrames(): Int {
        val avail = (writeTotalBytes.get() - readTotalBytes.get())
            .coerceIn(0L, capacityBytes.toLong())
        return (avail / frameBytes).toInt()
    }

    fun droppedFrameCount(): Long = droppedFrames.get()

    /**
     * Copies up to [byteCount] bytes (truncated to whole frames) from `src[0..byteCount)`
     * into the ring buffer without blocking. Returns bytes written, or -1 if closed.
     */
    fun write(src: ByteBuffer, byteCount: Int): Int {
        val aligned = (byteCount.coerceAtMost(src.capacity()) / frameBytes) * frameBytes
        if (aligned <= 0) return 0
        if (closed.get()) return -1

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

        if (skippedFrames > 0L) {
            droppedFrames.addAndGet(skippedFrames)
        }

        val w = writeTotalBytes.get()
        val neededRead = (w + copyBytes) - capacityBytes
        val overflow = neededRead > readTotalBytes.get()
        if (overflow) {
            // Odd sequence signals consumer that an overflow overwrite is in progress.
            overwriteSeq.incrementAndGet()
            while (true) {
                val curRead = readTotalBytes.get()
                if (curRead >= neededRead) break
                if (readTotalBytes.compareAndSet(curRead, neededRead)) {
                    droppedFrames.addAndGet((neededRead - curRead) / frameBytes)
                    break
                }
            }
        }

        val writePos = (w % capacityBytes).toInt()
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

        val newW = w + copyBytes
        writeTotalBytes.set(newW)
        if (overflow) {
            // Even sequence completes the overflow section.
            overwriteSeq.incrementAndGet()
        }

        // Order matches consumer: consumer publishes consumerThread then waitingThresholdBytes;
        // producer publishes writeTotalBytes then reads waitingThresholdBytes then consumerThread.
        val threshold = waitingThresholdBytes.get()
        if (threshold > 0 && newW - readTotalBytes.get() >= threshold) {
            consumerThread.get()?.let { LockSupport.unpark(it) }
        }
        return copyBytes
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

        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        val currentThread = Thread.currentThread()

        while (true) {
            if (closed.get()) return -1

            val targetBytes = if (priming.get()) maxOf(alignedReq, cushionBytes) else alignedReq
            val avail = writeTotalBytes.get() - readTotalBytes.get()
            if (avail < targetBytes) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) return 0

                consumerThread.set(currentThread)
                waitingThresholdBytes.set(targetBytes)
                try {
                    if (closed.get()) return -1
                    val recheckTarget = if (priming.get()) maxOf(alignedReq, cushionBytes) else alignedReq
                    if (recheckTarget != targetBytes) {
                        waitingThresholdBytes.set(recheckTarget)
                    }
                    if (writeTotalBytes.get() - readTotalBytes.get() < recheckTarget) {
                        val parkNs = deadlineNs - System.nanoTime()
                        if (parkNs <= 0L) return 0
                        LockSupport.parkNanos(parkNs)
                        if (currentThread.isInterrupted) return -1
                    }
                } finally {
                    waitingThresholdBytes.set(0)
                    consumerThread.set(null)
                }
                continue
            }

            val seq1 = overwriteSeq.get()
            if ((seq1 and 1L) != 0L) {
                Thread.yield()
                continue
            }

            val r = readTotalBytes.get()
            val w = writeTotalBytes.get()
            val currentTarget = if (priming.get()) maxOf(alignedReq, cushionBytes) else alignedReq
            if (w - r < currentTarget) {
                continue
            }

            val readPos = (r % capacityBytes).toInt()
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

            // Skip CAS if producer overflowed/cleared during our copy; otherwise the full-barrier
            // CAS proves readTotalBytes stayed at `r` across the entire copy window, guaranteeing
            // disjoint memory and zero torn frames.
            if (overwriteSeq.get() != seq1 || !readTotalBytes.compareAndSet(r, r + alignedReq)) {
                continue
            }

            priming.set(false)
            dst.position(0)
            dst.limit(alignedReq)
            return alignedReq
        }
    }

    fun clear() {
        overwriteSeq.incrementAndGet()
        priming.set(cushionBytes > 0)
        val w = writeTotalBytes.get()
        while (true) {
            val curRead = readTotalBytes.get()
            if (curRead >= w) break
            if (readTotalBytes.compareAndSet(curRead, w)) break
        }
        overwriteSeq.incrementAndGet()
    }

    fun close() {
        closed.set(true)
        consumerThread.get()?.let { LockSupport.unpark(it) }
    }
}
