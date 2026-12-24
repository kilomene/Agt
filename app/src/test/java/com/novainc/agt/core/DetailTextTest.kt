package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Detail dedupe: identical sentences joined from per
 * binary checks stand once, distinct facts all stand,
 * and length is capped.
 */
class DetailTextTest {

    @Test
    fun identicalSentencesStandOnce() {
        val sentence =
            "cloudflared for armeabi-v7a is not shipped in " +
                "this build yet."
        assertEquals(
            sentence,
            DetailText.dedupe("$sentence $sentence")
        )
        assertEquals(
            sentence,
            DetailText.dedupe(
                sentence.removeSuffix(".") + "; " + sentence
            )
        )
    }

    @Test
    fun sharedSentenceAcrossChecksStandsOnce() {
        val joined = "cloudflared cannot run on this phone. " +
            "AGT installs on arm64-v8a, armeabi-v7a, x86_64; " +
            "proot cannot run on this phone. " +
            "AGT installs on arm64-v8a, armeabi-v7a, x86_64."
        assertEquals(
            "cloudflared cannot run on this phone. " +
                "AGT installs on arm64-v8a, armeabi-v7a, x86_64. " +
                "proot cannot run on this phone.",
            DetailText.dedupe(joined)
        )
    }

    @Test
    fun distinctFactsAllStand() {
        assertEquals(
            "cloudflared binary missing from the app install. " +
                "proot binary missing from the app install.",
            DetailText.dedupe(
                "cloudflared binary missing from the app " +
                    "install; proot binary missing from the " +
                    "app install"
            )
        )
    }

    @Test
    fun lengthIsCapped() {
        val long = (1..80).joinToString(". ") { "fact number $it" } + "."
        val capped = DetailText.dedupe(long)
        assertTrue(capped.length <= DetailText.MAX_LENGTH)
        assertTrue(capped.endsWith("…"))
        assertEquals("", DetailText.dedupe("   "))
        assertEquals("short.", DetailText.dedupe("short"))
    }
}
