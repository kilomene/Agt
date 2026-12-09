package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Databases query guard, pure: a single SELECT runs,
 * everything else refuses, and the scanning rules (quoted
 * runs blanked, comments refused, one statement only) are
 * pinned one by one.
 */
class SelectGuardTest {

    @Test
    fun plainSelectsRun() {
        assertNull(SelectGuard.validate("SELECT * FROM jobs"))
        assertNull(SelectGuard.validate("select id, name from jobs where id > 3"))
        assertNull(SelectGuard.validate("  SELECT count(*) FROM jobs;  "))
        assertNull(
            SelectGuard.validate(
                "SELECT * FROM jobs ORDER BY created_at DESC LIMIT 5"
            )
        )
    }

    @Test
    fun writesRefuse() {
        assertNotNull(SelectGuard.validate("INSERT INTO jobs VALUES (1)"))
        assertNotNull(SelectGuard.validate("UPDATE jobs SET status = 'x'"))
        assertNotNull(SelectGuard.validate("DELETE FROM jobs"))
        assertNotNull(SelectGuard.validate("DROP TABLE jobs"))
        assertNotNull(SelectGuard.validate("PRAGMA journal_mode"))
        assertNotNull(SelectGuard.validate("ALTER TABLE jobs ADD COLUMN x"))
        assertNotNull(SelectGuard.validate("CREATE TABLE x (id INTEGER)"))
        // A write word hiding behind a SELECT lead still
        // refuses: the scan covers the whole statement.
        assertNotNull(
            SelectGuard.validate("SELECT * FROM jobs; DELETE FROM jobs")
        )
    }

    @Test
    fun multipleStatementsRefuse() {
        val error = SelectGuard.validate("SELECT 1; SELECT 2")
        assertEquals("One statement only.", error)
    }

    @Test
    fun keywordsInsideLiteralsAreValuesNotWords() {
        assertNull(
            SelectGuard.validate(
                "SELECT * FROM notes WHERE body = 'delete this later'"
            )
        )
        assertNull(
            SelectGuard.validate(
                "SELECT * FROM notes WHERE body = 'it''s an update'"
            )
        )
        assertNull(
            SelectGuard.validate(
                """SELECT "created_at", "updated_at" FROM jobs"""
            )
        )
    }

    @Test
    fun commentsRefuse() {
        assertNotNull(SelectGuard.validate("SELECT * FROM jobs -- all of them"))
        assertNotNull(SelectGuard.validate("SELECT /* x */ * FROM jobs"))
    }

    @Test
    fun nonSelectShapesRefuse() {
        assertEquals(
            "The query is empty.", SelectGuard.validate("   ")
        )
        assertEquals(
            "Only SELECT statements run here.",
            SelectGuard.validate("WITH x AS (SELECT 1) SELECT * FROM x")
        )
        assertNotNull(SelectGuard.validate("SELECT * FROM jobs WHERE x = 'oops"))
    }
}
