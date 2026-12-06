package io.github.kev1nweng.nothingkit.director

/**
 * What happened, in order: events in, jumps and seams, per-frame channel outputs (plan §2.1 rule
 * 2, §8.1). A ring of fixed-size records in primitive arrays: recording allocates nothing and
 * overwrites the oldest record when full. [writeTo] gives a compact text form and [parse] reads
 * it back, so a journal pulled from a phone replays on the JVM.
 *
 * A record is a kind, a motion time, an id (channel or event type), two longs and three doubles;
 * what they mean depends on the kind. Event payloads stay generic until the real event types
 * exist. Not thread-safe.
 */
class Journal(val capacity: Int) {
    init {
        require(capacity > 0)
    }

    private val kinds = ByteArray(capacity)
    private val times = LongArray(capacity)
    private val ids = IntArray(capacity)
    private val l0 = LongArray(capacity)
    private val l1 = LongArray(capacity)
    private val a = DoubleArray(capacity)
    private val b = DoubleArray(capacity)
    private val c = DoubleArray(capacity)

    /** Records ever written; the record with sequence number n is kept while n ≥ [first]. */
    var written = 0L
        private set

    val first get() = maxOf(0L, written - capacity)

    val size get() = (written - first).toInt()

    fun record(kind: Byte, t: Long, id: Int, l0: Long, l1: Long, a: Double, b: Double, c: Double) {
        val i = (written % capacity).toInt()
        kinds[i] = kind
        times[i] = t
        ids[i] = id
        this.l0[i] = l0
        this.l1[i] = l1
        this.a[i] = a
        this.b[i] = b
        this.c[i] = c
        written++
    }

    /** An input event of type [id] with its payload. */
    fun event(t: Long, id: Int, l0: Long = 0L, l1: Long = 0L, a: Double = 0.0, b: Double = 0.0, c: Double = 0.0) =
        record(EVENT, t, id, l0, l1, a, b, c)

    /** A frame: its motion time, the real time and the frame interval it was given. */
    fun frame(t: Long, realNanos: Long, frameIntervalNanos: Long) = record(FRAME, t, 0, realNanos, frameIntervalNanos, 0.0, 0.0, 0.0)

    /** A channel's output in the frame at [t]. */
    fun output(t: Long, channel: Int, value: Double, velocity: Double) = record(OUTPUT, t, channel, 0L, 0L, value, velocity, 0.0)

    /** A channel read outside a frame (plan §2.5). */
    fun evaluation(t: Long, channel: Int, value: Double, velocity: Double) = record(EVALUATION, t, channel, 0L, 0L, value, velocity, 0.0)

    /** A value break with its [Reason]. */
    fun jump(t: Long, channel: Int, reason: Int, from: Double, to: Double) = record(JUMP, t, channel, reason.toLong(), 0L, from, to, 0.0)

    /** A velocity break with its [Reason]; the value stayed continuous. */
    fun seam(t: Long, channel: Int, reason: Int, before: Double, after: Double) = record(SEAM, t, channel, reason.toLong(), 0L, before, after, 0.0)

    /** An inertialization: the offset after absorbing and the site's budget. */
    fun inertial(t: Long, channel: Int, offset: Double, budget: Double) = record(INERTIAL, t, channel, 0L, 0L, offset, budget, 0.0)

    /** The motion clock paid [paidNanos] of debt at once. */
    fun catchUp(t: Long, paidNanos: Long) = record(CATCH_UP, t, 0, paidNanos, 0L, 0.0, 0.0, 0.0)

    private fun index(sequence: Long): Int {
        if (sequence < first || sequence >= written) throw IndexOutOfBoundsException("record $sequence not in $first until $written")
        return (sequence % capacity).toInt()
    }

    fun kind(sequence: Long): Byte = kinds[index(sequence)]
    fun time(sequence: Long): Long = times[index(sequence)]
    fun id(sequence: Long): Int = ids[index(sequence)]
    fun long0(sequence: Long): Long = l0[index(sequence)]
    fun long1(sequence: Long): Long = l1[index(sequence)]
    fun double0(sequence: Long): Double = a[index(sequence)]
    fun double1(sequence: Long): Double = b[index(sequence)]
    fun double2(sequence: Long): Double = c[index(sequence)]

    /**
     * One header line (`nkj1 <first sequence> <count>`), then one line per record:
     * `<kind> <time> <id> <long0> <long1> <double0> <double1> <double2>`, trailing zero fields
     * left out. Doubles are written in their shortest exact form, so they read back bit for bit.
     */
    fun writeTo(out: Appendable) {
        out.append(MAGIC).append(' ').append(first.toString()).append(' ').append(size.toString()).append('\n')
        for (n in first until written) {
            val i = (n % capacity).toInt()
            // −0.0 is not a zero field: it must read back as −0.0.
            val fields = when {
                c[i].toRawBits() != 0L -> 8
                b[i].toRawBits() != 0L -> 7
                a[i].toRawBits() != 0L -> 6
                l1[i] != 0L -> 5
                l0[i] != 0L -> 4
                else -> 3
            }
            out.append(kinds[i].toInt().toChar()).append(' ').append(times[i].toString()).append(' ').append(ids[i].toString())
            if (fields > 3) out.append(' ').append(l0[i].toString())
            if (fields > 4) out.append(' ').append(l1[i].toString())
            if (fields > 5) out.append(' ').append(a[i].toString())
            if (fields > 6) out.append(' ').append(b[i].toString())
            if (fields > 7) out.append(' ').append(c[i].toString())
            out.append('\n')
        }
    }

    override fun toString(): String = StringBuilder().also { writeTo(it) }.toString()

    companion object {
        const val EVENT = 'E'.code.toByte()
        const val FRAME = 'F'.code.toByte()
        const val OUTPUT = 'O'.code.toByte()
        const val EVALUATION = 'V'.code.toByte()
        const val JUMP = 'J'.code.toByte()
        const val SEAM = 'S'.code.toByte()
        const val INERTIAL = 'I'.code.toByte()
        const val CATCH_UP = 'C'.code.toByte()

        private const val MAGIC = "nkj1"

        /** Reads [writeTo]'s text; sequence numbers are kept, so [first] is the recorded one. */
        fun parse(text: String): Journal {
            val lines = text.lineSequence().filter { it.isNotBlank() }.iterator()
            require(lines.hasNext()) { "empty journal" }
            val header = lines.next().trim().split(' ')
            require(header.size == 3 && header[0] == MAGIC) { "not a journal: ${header.joinToString(" ")}" }
            val first = header[1].toLong()
            val count = header[2].toInt()
            val journal = Journal(maxOf(count, 1))
            journal.written = first
            var read = 0
            for (line in lines) {
                val f = line.trim().split(' ')
                require(f.size in 3..8 && f[0].length == 1) { "bad journal line: $line" }
                journal.record(
                    f[0][0].code.toByte(), f[1].toLong(), f[2].toInt(),
                    if (f.size > 3) f[3].toLong() else 0L,
                    if (f.size > 4) f[4].toLong() else 0L,
                    if (f.size > 5) f[5].toDouble() else 0.0,
                    if (f.size > 6) f[6].toDouble() else 0.0,
                    if (f.size > 7) f[7].toDouble() else 0.0,
                )
                read++
            }
            require(read == count) { "journal says $count records, has $read" }
            return journal
        }
    }
}
