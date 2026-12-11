package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AcceptGuardTest {
    @Test
    fun acceptBackoffDoublesToCap() {
        assertEquals(0L, AcceptGuard.backoffMs(0))
        assertEquals(50L, AcceptGuard.backoffMs(1))
        assertEquals(100L, AcceptGuard.backoffMs(2))
        assertEquals(200L, AcceptGuard.backoffMs(3))
        assertEquals(AcceptGuard.MAX_BACKOFF_MS, AcceptGuard.backoffMs(50))
    }

    @Test
    fun boundedPoolRefusesPastItsBound() {
        val pool = BoundedConnectionPool("test-pool", maxThreads = 2, queueCapacity = 1)
        val release = CountDownLatch(1)
        val ran = AtomicInteger(0)
        try {
            assertTrue(pool.submit { release.await(5, TimeUnit.SECONDS); ran.incrementAndGet() })
            assertTrue(pool.submit { release.await(5, TimeUnit.SECONDS); ran.incrementAndGet() })
            assertTrue(pool.submit { ran.incrementAndGet() })
            assertFalse(pool.submit { ran.incrementAndGet() })
        } finally {
            release.countDown()
            Thread.sleep(300)
            pool.shutdown()
        }
        assertEquals(3, ran.get())
    }

    @Test
    fun poolSurvivesThrowingConnection() {
        val pool = BoundedConnectionPool("test-pool-two", maxThreads = 2, queueCapacity = 4)
        val done = CountDownLatch(1)
        try {
            assertTrue(pool.submit { throw IllegalStateException("connection fault") })
            assertTrue(pool.submit { done.countDown() })
            assertTrue(done.await(3, TimeUnit.SECONDS))
        } finally {
            pool.shutdown()
        }
    }
}
