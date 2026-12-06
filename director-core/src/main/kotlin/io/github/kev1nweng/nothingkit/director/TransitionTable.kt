package io.github.kev1nweng.nothingkit.director

/**
 * A total transition table built from pattern rows (plan §2.1 rule 7, §8.1): each row names the
 * states and events it covers and one action. [seal] expands the rows and refuses the table
 * unless every (state, event) cell is hit by exactly one row, so neither a forgotten case nor two
 * rules disagreeing can ship. The expanded table ([dump]) is what gets reviewed.
 */
class TransitionTable<S : Enum<S>, A : Enum<A>>(
    val name: String,
    private val states: Array<S>,
    private val events: Array<Ev>,
) {
    private class Row<S, A>(val states: Set<S>, val events: Set<Ev>, val action: A, val why: String)

    private val rows = ArrayList<Row<S, A>>()
    private var cells: Array<Any?>? = null
    private var cellRow = IntArray(0)

    /** [states] × [events] do [action], because of [why]. */
    fun row(states: Set<S>, events: Set<Ev>, action: A, why: String) {
        check(cells == null) { "$name is sealed" }
        require(states.isNotEmpty() && events.isNotEmpty()) { "$name: empty row ($why)" }
        rows += Row(states, events, action, why)
    }

    /** Expands the rows; throws with every cell hit by no row or by more than one. */
    fun seal(): TransitionTable<S, A> {
        val filled = arrayOfNulls<Any?>(states.size * events.size)
        val from = IntArray(filled.size) { -1 }
        val errors = ArrayList<String>()
        rows.forEachIndexed { r, row ->
            for (s in row.states) for (e in row.events) {
                val i = s.ordinal * events.size + e.ordinal
                if (from[i] >= 0) {
                    errors += "$s × $e: rows \"${rows[from[i]].why}\" and \"${row.why}\""
                } else {
                    from[i] = r
                    filled[i] = row.action
                }
            }
        }
        for (s in states) for (e in events) {
            if (from[s.ordinal * events.size + e.ordinal] < 0) errors += "$s × $e: no row"
        }
        if (errors.isNotEmpty()) {
            throw IllegalStateException("$name: ${errors.size} bad cells\n" + errors.take(40).joinToString("\n"))
        }
        cells = filled
        cellRow = from
        return this
    }

    @Suppress("UNCHECKED_CAST")
    fun action(state: S, event: Ev): A = cells!![state.ordinal * events.size + event.ordinal] as A

    val cellCount get() = states.size * events.size

    /** One line per cell: `state event action  # why`. */
    fun dump(out: Appendable) {
        for (s in states) for (e in events) {
            val i = s.ordinal * events.size + e.ordinal
            out.append(s.name).append(' ').append(e.name).append(' ').append(action(s, e).name)
                .append("  # ").append(rows[cellRow[i]].why).append('\n')
        }
    }
}
