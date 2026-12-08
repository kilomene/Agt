package com.novainc.agt.deploy

import com.google.gson.Gson
import com.novainc.agt.core.Deployment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Environment profiles (deploy platform, item 8): named sets of
 * environment values on a deployment, exactly one active at a
 * time. The merge puts the record env at the base and the
 * active profile's values on top; a switch is recorded on the
 * record; an unknown profile is refused; an empty profile
 * behaves as no profile; and no profile value ever appears in
 * the one log line a switch writes.
 */
class EnvProfilesTest {

    private fun deployment(
        id: String = "d1",
        env: Map<String, String> = mapOf("MODE" to "base", "SHARED" to "from-record"),
        envProfiles: Map<String, Map<String, String>>? = null,
        activeProfile: String? = null
    ) = Deployment(
        id = id, name = "app-$id", kind = "template", source = "template:x",
        command = "run", workdir = "/root/deployments/$id",
        env = env, envProfiles = envProfiles, activeProfile = activeProfile
    )

    // ---- Storage and retrieval --------------------------------

    @Test fun standardNamesAreAlwaysAvailable() {
        val d = deployment()
        assertEquals(
            listOf("development", "staging", "production"),
            EnvProfiles.availableNames(d)
        )
        assertTrue(EnvProfiles.isKnown(d, "development"))
        assertTrue(EnvProfiles.isKnown(d, "staging"))
        assertTrue(EnvProfiles.isKnown(d, "production"))
        assertFalse(EnvProfiles.isKnown(d, "qa"))
    }

    @Test fun defineStoresValuesAndRetrievalReadsThemBack() {
        var d = deployment()
        d = EnvProfiles.define(d, "staging", mapOf("API_URL" to "https://staging.example"))
        d = EnvProfiles.define(d, "qa", mapOf("FLAG" to "1"))
        assertEquals(
            mapOf("API_URL" to "https://staging.example"),
            EnvProfiles.valuesOf(d, "staging")
        )
        assertEquals(mapOf("FLAG" to "1"), EnvProfiles.valuesOf(d, "qa"))
        assertEquals(
            listOf("development", "staging", "production", "qa"),
            EnvProfiles.availableNames(d)
        )
        // Redefining replaces the value set whole.
        d = EnvProfiles.define(d, "qa", mapOf("OTHER" to "2"))
        assertEquals(mapOf("OTHER" to "2"), EnvProfiles.valuesOf(d, "qa"))
    }

    @Test fun profilesSurviveAGsonRoundTrip() {
        var d = deployment()
        d = EnvProfiles.define(d, "production", mapOf("API_URL" to "https://api.example"))
        d = EnvProfiles.switch(d, "production", 1234L, "phoenix")
        val gson = Gson()
        val back = gson.fromJson(gson.toJson(d), Deployment::class.java)
        assertEquals(
            mapOf("API_URL" to "https://api.example"),
            EnvProfiles.valuesOf(back, "production")
        )
        assertEquals("production", EnvProfiles.storedActiveProfile(back))
        assertEquals(1234L, EnvProfiles.storedProfileSwitchedAt(back))
        assertEquals("phoenix", EnvProfiles.storedProfileSwitchedBy(back))
    }

    @Test fun aRowWrittenBeforeProfilesReadsAsNoProfiles() {
        // The pre-profile row shape: no envProfiles, no
        // activeProfile, no switch record. Gson hydrates those
        // as null, and every read must come back as the empty,
        // pre-profile behaviour.
        val json = """
            {"id":"old1","name":"old","kind":"git",
             "source":"https://github.com/owner/repo","command":"run",
             "workdir":"/root/deployments/old1",
             "env":{"MODE":"base"},"port":8080,"status":"running",
             "createdAt":42,"slug":"old","owner":"","secrets":[]}
        """.trimIndent()
        val d = Gson().fromJson(json, Deployment::class.java)
        assertEquals(emptyMap<String, Map<String, String>>(), EnvProfiles.storedProfiles(d))
        assertEquals("", EnvProfiles.storedActiveProfile(d))
        assertEquals(0L, EnvProfiles.storedProfileSwitchedAt(d))
        assertEquals("", EnvProfiles.storedProfileSwitchedBy(d))
        assertEquals(mapOf("MODE" to "base"), EnvProfiles.effectiveEnv(d))
    }

    // ---- Merge and precedence ---------------------------------

    @Test fun mergePutsProfileValuesOnTopOfTheRecordEnv() {
        var d = deployment()
        d = EnvProfiles.define(
            d, "staging",
            mapOf("SHARED" to "from-profile", "EXTRA" to "profile-only")
        )
        d = EnvProfiles.switch(d, "staging", 1L, "phoenix")
        val merged = EnvProfiles.effectiveEnv(d)
        // The profile wins a shared key (the more specific layer
        // overrides the base, the same discipline vault values
        // follow over the record env), adds its own keys, and
        // leaves record-only keys untouched.
        assertEquals("from-profile", merged["SHARED"])
        assertEquals("profile-only", merged["EXTRA"])
        assertEquals("base", merged["MODE"])
        assertEquals(3, merged.size)
    }

    @Test fun inactiveProfileValuesNeverReachTheEnvironment() {
        var d = deployment()
        d = EnvProfiles.define(d, "staging", mapOf("SHARED" to "from-staging"))
        d = EnvProfiles.define(d, "production", mapOf("SHARED" to "from-production"))
        d = EnvProfiles.switch(d, "staging", 1L, "phoenix")
        assertEquals("from-staging", EnvProfiles.effectiveEnv(d)["SHARED"])
        // Switching moves the one active slot whole: the old
        // profile's values are gone, not merged alongside.
        d = EnvProfiles.switch(d, "production", 2L, "phoenix")
        assertEquals("production", EnvProfiles.storedActiveProfile(d))
        assertEquals("from-production", EnvProfiles.effectiveEnv(d)["SHARED"])
    }

    @Test fun noActiveProfileReturnsTheRecordEnvUnchanged() {
        var d = deployment()
        d = EnvProfiles.define(d, "staging", mapOf("SHARED" to "from-profile"))
        assertEquals(d.env, EnvProfiles.effectiveEnv(d))
    }

    // ---- Switching: recording and the restart decision --------

    @Test fun everySwitchIsRecordedOnTheRecord() {
        var d = deployment()
        d = EnvProfiles.define(d, "qa", mapOf("FLAG" to "1"))
        d = EnvProfiles.switch(d, "qa", 98765L, "agent-7")
        assertEquals("qa", EnvProfiles.storedActiveProfile(d))
        assertEquals(98765L, EnvProfiles.storedProfileSwitchedAt(d))
        assertEquals("agent-7", EnvProfiles.storedProfileSwitchedBy(d))
        d = EnvProfiles.switch(d, "", 98766L, "phone")
        assertEquals("", EnvProfiles.storedActiveProfile(d))
        assertEquals(98766L, EnvProfiles.storedProfileSwitchedAt(d))
        assertEquals("phone", EnvProfiles.storedProfileSwitchedBy(d))
    }

    @Test fun runningDeploymentRestartsOnlyWhenTheEnvironmentChanged() {
        val base = deployment()
        val withProfile = EnvProfiles.define(
            base, "staging", mapOf("SHARED" to "from-profile")
        )
        val switched = EnvProfiles.switch(withProfile, "staging", 1L, "phoenix")
        // Running and the effective env changed: restart.
        assertTrue(EnvProfiles.shouldRestart(true, withProfile, switched))
        // Running but the switch changes nothing (to an empty
        // standard profile): no restart churn.
        val toEmpty = EnvProfiles.switch(base, "development", 1L, "phoenix")
        assertFalse(EnvProfiles.shouldRestart(true, base, toEmpty))
        // Switching back off a profile whose values differ is a
        // change too.
        assertTrue(EnvProfiles.shouldRestart(true, switched, withProfile))
    }

    @Test fun stoppedDeploymentRecordsTheSwitchWithoutRestarting() {
        val base = deployment()
        val withProfile = EnvProfiles.define(
            base, "staging", mapOf("SHARED" to "from-profile")
        )
        val switched = EnvProfiles.switch(withProfile, "staging", 1L, "phoenix")
        // The decision the engine runs for a stopped deployment:
        // never restart; the record carries the switch and the
        // next start picks the values up.
        assertFalse(EnvProfiles.shouldRestart(false, withProfile, switched))
        assertEquals("staging", EnvProfiles.storedActiveProfile(switched))
        assertEquals(
            "from-profile", EnvProfiles.effectiveEnv(switched)["SHARED"]
        )
    }

    @Test fun redefiningTheActiveProfileChangesWhatARestartWouldApply() {
        var d = deployment()
        d = EnvProfiles.define(d, "staging", mapOf("SHARED" to "v1"))
        d = EnvProfiles.switch(d, "staging", 1L, "phoenix")
        val redefined = EnvProfiles.define(d, "staging", mapOf("SHARED" to "v2"))
        assertTrue(EnvProfiles.shouldRestart(true, d, redefined))
        // Redefining an INACTIVE profile never touches the
        // running environment.
        val other = EnvProfiles.define(d, "production", mapOf("SHARED" to "v3"))
        assertFalse(EnvProfiles.shouldRestart(true, d, other))
    }

    // ---- Unknown profile refusal -------------------------------

    @Test fun switchingToAnUndefinedCustomProfileIsRefused() {
        val d = deployment()
        try {
            EnvProfiles.switch(d, "qa", 1L, "phoenix")
            fail("switch to an undefined profile should have thrown")
        } catch (expected: IllegalArgumentException) {
            assertEquals("unknown profile: qa", expected.message)
        }
        // The refusal changed nothing on the row.
        assertEquals("", EnvProfiles.storedActiveProfile(d))
        assertEquals(0L, EnvProfiles.storedProfileSwitchedAt(d))
    }

    @Test fun invalidProfileNamesAreRefusedEverywhere() {
        val d = deployment()
        for (bad in listOf("", "a b", "../x", "a/b", "-lead", "a:b", "x".repeat(65))) {
            assertFalse("name should be invalid: [$bad]", EnvProfiles.isValidName(bad))
            try {
                EnvProfiles.define(d, bad, mapOf("K" to "V"))
                fail("define should have thrown for [$bad]")
            } catch (expected: IllegalArgumentException) {
            }
            if (bad.isNotEmpty()) {
                try {
                    EnvProfiles.switch(d, bad, 1L, "phoenix")
                    fail("switch should have thrown for [$bad]")
                } catch (expected: IllegalArgumentException) {
                }
            }
        }
        for (good in listOf("development", "staging", "production", "qa-1", "rel_2.0", "QA")) {
            assertTrue("name should be valid: [$good]", EnvProfiles.isValidName(good))
        }
    }

    // ---- Empty profile behaves as no profile -------------------

    @Test fun emptyProfileBehavesAsNoProfile() {
        var d = deployment()
        // A standard profile with no values: switching to it is
        // allowed and recorded, and the environment is the
        // record env alone.
        d = EnvProfiles.switch(d, "development", 5L, "phoenix")
        assertEquals("development", EnvProfiles.storedActiveProfile(d))
        assertEquals(d.env, EnvProfiles.effectiveEnv(d))
        // Defining with an empty value set clears a custom
        // profile out of existence.
        d = EnvProfiles.define(d, "qa", mapOf("FLAG" to "1"))
        assertTrue(EnvProfiles.isKnown(d, "qa"))
        d = EnvProfiles.define(d, "qa", emptyMap())
        assertFalse(EnvProfiles.isKnown(d, "qa"))
        assertEquals(emptyMap<String, String>(), EnvProfiles.valuesOf(d, "qa"))
    }

    @Test fun clearingTheActiveProfilesValuesFallsBackToTheRecordEnv() {
        var d = deployment()
        d = EnvProfiles.define(d, "staging", mapOf("SHARED" to "from-profile"))
        d = EnvProfiles.switch(d, "staging", 1L, "phoenix")
        assertEquals("from-profile", EnvProfiles.effectiveEnv(d)["SHARED"])
        val cleared = EnvProfiles.define(d, "staging", emptyMap())
        // The name stays active over an empty set, which behaves
        // as no profile: the record env alone.
        assertEquals("staging", EnvProfiles.storedActiveProfile(cleared))
        assertEquals(cleared.env, EnvProfiles.effectiveEnv(cleared))
        assertTrue(EnvProfiles.shouldRestart(true, d, cleared))
    }

    // ---- Redaction ---------------------------------------------

    @Test fun theSwitchLogLineCarriesNameAndSourceNeverAValue() {
        val secretish = "prof-secret-value-9f27"
        var d = deployment()
        d = EnvProfiles.define(
            d, "production",
            mapOf("API_TOKEN" to secretish, "REGION" to "eu-west-2")
        )
        d = EnvProfiles.switch(d, "production", 1L, "phoenix")
        val note = EnvProfiles.switchNote(d)
        assertEquals("environment profile switched to production by phoenix", note)
        assertFalse(note.contains(secretish))
        assertFalse(note.contains("eu-west-2"))
        val off = EnvProfiles.switch(d, "", 2L, "phoenix")
        val offNote = EnvProfiles.switchNote(off)
        assertEquals("environment profile switched off by phoenix", offNote)
        assertFalse(offNote.contains(secretish))
    }
}
