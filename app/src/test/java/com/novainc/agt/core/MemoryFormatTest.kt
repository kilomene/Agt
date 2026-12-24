package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Memory tile numbers: total keeps one decimal and used
 * can never read larger than total. The field failure was
 * a 1.9 GB phone showing 1.4 / 1 GB.
 */
class MemoryFormatTest {

    @Test
    fun totalKeepsOneDecimal() {
        assertEquals("1.4 / 1.9 GB", MemoryFormat.tile(1.4, 1.9))
        assertEquals("0.9 / 3.7 GB", MemoryFormat.tile(0.94, 3.74))
        assertEquals("2.0 / 2.0 GB", MemoryFormat.tile(2.0, 2.0))
    }

    @Test
    fun usedCoercesToTotal() {
        assertEquals("1.9 / 1.9 GB", MemoryFormat.tile(2.6, 1.9))
        assertEquals(1f, MemoryFormat.fraction(2.6, 1.9), 0.0001f)
    }

    @Test
    fun fractionCoercesIntoZeroToOne() {
        assertEquals(0.5f, MemoryFormat.fraction(0.95, 1.9), 0.0001f)
        assertEquals(0f, MemoryFormat.fraction(-1.0, 1.9), 0.0001f)
        assertEquals(0f, MemoryFormat.fraction(1.0, 0.0), 0.0001f)
        assertEquals(
            0f,
            MemoryFormat.fraction(Double.NaN, Double.NaN),
            0.0001f
        )
    }

    @Test
    fun impossibleInputsReadZeroNotGarbage() {
        assertEquals("0.0 / 0.0 GB", MemoryFormat.tile(-1.0, -2.0))
        assertEquals(
            "0.0 / 1.9 GB",
            MemoryFormat.tile(Double.NaN, 1.9)
        )
    }
}
