package com.pocketscope.data

/**
 * Thread-safe fixed-capacity ring buffer for scalar [Double] samples.
 */
class DoubleRingBuffer(val capacity: Int) {
    init {
        require(capacity >= 1) { "capacity must be >= 1, was $capacity" }
    }

    private val data = DoubleArray(capacity)
    private var writeIndex = 0
    private var count = 0

    @get:Synchronized
    val size: Int
        get() = count

    @get:Synchronized
    val isFull: Boolean
        get() = count == capacity

    @Synchronized
    fun push(value: Double) {
        data[writeIndex] = value
        writeIndex = (writeIndex + 1) % capacity
        if (count < capacity) {
            count++
        }
    }

    @Synchronized
    fun clear() {
        writeIndex = 0
        count = 0
    }

    /**
     * Returns all stored samples ordered from oldest to newest.
     */
    @Synchronized
    fun snapshot(): DoubleArray = snapshotLast(count)

    /**
     * Returns up to the latest [requestedCount] samples ordered from oldest to newest.
     */
    @Synchronized
    fun snapshotLast(requestedCount: Int): DoubleArray {
        require(requestedCount >= 0) { "requestedCount must be >= 0, was $requestedCount" }
        val n = minOf(requestedCount, count)
        if (n == 0) return DoubleArray(0)

        val result = DoubleArray(n)
        val start = (writeIndex - n + capacity) % capacity
        val firstPart = minOf(n, capacity - start)
        data.copyInto(result, destinationOffset = 0, startIndex = start, endIndex = start + firstPart)
        if (firstPart < n) {
            data.copyInto(result, destinationOffset = firstPart, startIndex = 0, endIndex = n - firstPart)
        }
        return result
    }
}

/**
 * Immutable snapshot of synchronized timestamped raw and filtered samples.
 */
class SampleSnapshot(
    val timestampsMs: LongArray,
    val raw: DoubleArray,
    val filtered: DoubleArray,
    val endSequence: Long = 0L
) {
    val size: Int get() = raw.size
    val isEmpty: Boolean get() = raw.isEmpty()

    /**
     * Sequence number of sample at [index] (`0 until size`), where the oldest sample in the
     * snapshot is `endSequence - size + 1` and the newest sample is `endSequence`.
     */
    fun sequenceAt(index: Int): Long = endSequence - (size - 1 - index)

    companion object {
        val EMPTY = SampleSnapshot(LongArray(0), DoubleArray(0), DoubleArray(0), 0L)
    }
}

/**
 * Thread-safe primitive-backed ring buffer storing synchronized `(timestampMs, raw, filtered)` points
 * with zero per-sample object allocation on the hot sensor path.
 */
class SampleRingBuffer(val capacity: Int) {
    init {
        require(capacity >= 1) { "capacity must be >= 1, was $capacity" }
    }

    private val timestamps = LongArray(capacity)
    private val rawValues = DoubleArray(capacity)
    private val filteredValues = DoubleArray(capacity)
    private var writeIndex = 0
    private var count = 0
    private var totalPushed = 0L

    @get:Synchronized
    val size: Int
        get() = count

    @get:Synchronized
    val totalPushedCount: Long
        get() = totalPushed

    @Synchronized
    fun push(timestampMs: Long, raw: Double, filtered: Double) {
        timestamps[writeIndex] = timestampMs
        rawValues[writeIndex] = raw
        filteredValues[writeIndex] = filtered
        writeIndex = (writeIndex + 1) % capacity
        if (count < capacity) {
            count++
        }
        totalPushed++
    }

    @Synchronized
    fun clear() {
        writeIndex = 0
        count = 0
        totalPushed = 0L
    }

    @Synchronized
    fun snapshot(maxCount: Int = count): SampleSnapshot {
        require(maxCount >= 0) { "maxCount must be >= 0, was $maxCount" }
        val n = minOf(maxCount, count)
        if (n == 0) return SampleSnapshot.EMPTY

        val outTs = LongArray(n)
        val outRaw = DoubleArray(n)
        val outFiltered = DoubleArray(n)

        val start = (writeIndex - n + capacity) % capacity
        val firstPart = minOf(n, capacity - start)

        timestamps.copyInto(outTs, 0, start, start + firstPart)
        rawValues.copyInto(outRaw, 0, start, start + firstPart)
        filteredValues.copyInto(outFiltered, 0, start, start + firstPart)

        if (firstPart < n) {
            val remaining = n - firstPart
            timestamps.copyInto(outTs, firstPart, 0, remaining)
            rawValues.copyInto(outRaw, firstPart, 0, remaining)
            filteredValues.copyInto(outFiltered, firstPart, 0, remaining)
        }

        return SampleSnapshot(outTs, outRaw, outFiltered, totalPushed)
    }
}
