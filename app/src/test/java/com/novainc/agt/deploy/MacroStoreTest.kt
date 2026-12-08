package com.novainc.agt.deploy

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The macro store (deploy platform, item 31): the records
 * round trip through macros.json, a damaged file reads as no
 * macros rather than failing, a row written before a field
 * existed reads back through the tolerant accessors, writes
 * leave no temp file behind, and a macro's run log appends,
 * tails and deletes with its record.
 */
class MacroStoreTest {

    private lateinit var dir: File
    private lateinit var store: MacroStore

    @Before fun setUp() {
        dir = Files.createTempDirectory("macro-store-test").toFile()
        store = MacroStore(dir)
    }

    private fun macro(id: String, name: String) = Macro(
        id = id, name = name, icon = "Bolt", command = "echo $name",
        createdBy = "phoenix", createdAt = 100L, updatedAt = 100L
    )

    @Test fun missingFileReadsAsNoMacros() {
        assertTrue(store.load().isEmpty())
    }

    @Test fun roundTripPreservesEveryField() {
        val macros = listOf(macro("m1", "Lights"), macro("m2", "Deploy"))
        store.save(macros)
        val back = store.load()
        assertEquals(macros, back)
        assertEquals("Bolt", Macros.storedIcon(back[0]))
        assertEquals("echo Lights", Macros.storedCommand(back[0]))
        assertEquals("phoenix", Macros.storedCreatedBy(back[0]))
    }

    @Test fun saveIsAtomicAndLeavesNoTempBehind() {
        store.save(listOf(macro("m1", "Lights")))
        assertTrue(File(dir, "macros.json").exists())
        assertFalse(File(dir, "macros.json.tmp").exists())
    }

    @Test fun damagedFileReadsAsNoMacros() {
        File(dir, "macros.json").writeText("this is not json {{{")
        assertTrue(store.load().isEmpty())
    }

    @Test fun rowWrittenBeforeFieldsExistedReadsTolerantly() {
        // A row carrying only the fields the first shape had:
        // Gson leaves the rest null, and the accessors supply
        // the honest defaults.
        File(dir, "macros.json").writeText(
            """[{"id":"m1","name":"Lights","createdAt":5}]"""
        )
        val back = store.load()
        assertEquals(1, back.size)
        assertEquals(Macros.DEFAULT_ICON, Macros.storedIcon(back[0]))
        assertEquals("", Macros.storedCommand(back[0]))
        assertEquals("", Macros.storedCreatedBy(back[0]))
        assertEquals(0L, Macros.storedUpdatedAt(back[0]))
        assertEquals(5L, back[0].createdAt)
    }

    @Test fun runLogAppendsTailsAndDeletes() {
        store.appendRunLog("m1", "first run\n")
        store.appendRunLog("m1", "second run\n")
        assertEquals("first run\nsecond run\n", store.readRunLogTail("m1"))
        store.deleteRunLog("m1")
        assertEquals("", store.readRunLogTail("m1"))
        assertFalse(store.runLogFile("m1").exists())
    }

    @Test fun runLogTailKeepsOnlyTheMostRecentChars() {
        store.appendRunLog("m1", "a".repeat(100) + "b".repeat(100))
        assertEquals(
            "a".repeat(50) + "b".repeat(100),
            store.readRunLogTail("m1", maxChars = 150)
        )
    }

    @Test fun runLogForAnUnknownMacroReadsEmpty() {
        assertEquals("", store.readRunLogTail("never-ran"))
    }
}
