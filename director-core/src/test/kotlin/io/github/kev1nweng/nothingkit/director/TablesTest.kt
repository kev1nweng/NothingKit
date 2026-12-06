package io.github.kev1nweng.nothingkit.director

import java.io.File
import java.util.EnumSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TablesTest {
    @Test
    fun bothTablesAreTotal() {
        // Sealing happened when the object loaded: every cell has exactly one row.
        assertEquals(Gesture.values().size * Ev.values().size, Tables.gesture.cellCount)
        assertEquals(RecordState.values().size * Ev.values().size, Tables.record.cellCount)
    }

    @Test
    fun aCellHitByTwoRowsIsRefused() {
        val t = TransitionTable<Gesture, GestureAction>("t", Gesture.values(), Ev.values())
        t.row(EnumSet.allOf(Gesture::class.java), EnumSet.allOf(Ev::class.java), GestureAction.STAY, "everything")
        t.row(EnumSet.of(Gesture.NONE), EnumSet.of(Ev.INIT), GestureAction.TO_NONE, "again")
        try {
            t.seal()
            fail("sealed")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("NONE × INIT: rows \"everything\" and \"again\""))
            assertTrue(e.message, e.message!!.contains("1 bad cells"))
        }
    }

    @Test
    fun aCellHitByNoRowIsRefused() {
        val t = TransitionTable<Gesture, GestureAction>("t", Gesture.values(), Ev.values())
        t.row(EnumSet.allOf(Gesture::class.java), EnumSet.complementOf(EnumSet.of(Ev.ARRIVED)), GestureAction.STAY, "almost")
        t.row(EnumSet.complementOf(EnumSet.of(Gesture.BACK_DRAG)), EnumSet.of(Ev.ARRIVED), GestureAction.STAY, "the rest")
        try {
            t.seal()
            fail("sealed")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("BACK_DRAG × ARRIVED: no row"))
        }
    }

    @Test
    fun everyActionIsUsed() {
        val g = EnumSet.noneOf(GestureAction::class.java)
        for (s in Gesture.values()) for (e in Ev.values()) g += Tables.gesture.action(s, e)
        assertEquals(EnumSet.allOf(GestureAction::class.java), g)
        val r = EnumSet.noneOf(RecordAction::class.java)
        for (s in RecordState.values()) for (e in Ev.values()) r += Tables.record.action(s, e)
        assertEquals(EnumSet.allOf(RecordAction::class.java), r)
    }

    /** Events delivered to no record must not have rows that would change one, and the reverse. */
    @Test
    fun scopesAgreeWithTheRecordTable() {
        for (e in Ev.values()) {
            val acts = RecordState.values().any {
                val a = Tables.record.action(it, e)
                a != RecordAction.STAY && a != RecordAction.DROP
            }
            assertEquals("$e", acts, Tables.scope(e) != RecordScope.NONE)
        }
    }

    /** The expanded tables under docs/ are what was reviewed: a rule change must show there. */
    @Test
    fun theReviewedTablesAreCurrent() {
        val text = StringBuilder()
        text.append("# gesture (region B): state event action  # why\n")
        Tables.gesture.dump(text)
        text.append("# record (region C): state event action  # why\n")
        Tables.record.dump(text)
        val file = File(System.getProperty("nothingkit.director.tables"))
        if (System.getProperty("nothingkit.director.updateTables") == "true") {
            file.writeText(text.toString())
            return
        }
        assertTrue("${file.path} is missing: run the tests with -PupdateTables", file.exists())
        assertEquals("the tables changed: review them and run the tests with -PupdateTables", file.readText(), text.toString())
    }
}
