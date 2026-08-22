package com.fireprogram.speakloop.server

import com.fireprogram.speakloop.server.cli.DatabaseIdentity
import com.fireprogram.speakloop.server.cli.DbProcessLock
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MainDatabaseLockTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `second start cannot enter initialization while first hands bootstrap to identity`() {
        val target = temp.resolve("nested").resolve("server.db").toAbsolutePath()
        val fileVisible = CountDownLatch(1)
        val releaseInitialization = CountDownLatch(1)
        val firstServing = CountDownLatch(1)
        val releaseServing = CountDownLatch(1)
        val secondInitialized = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit {
                withServerDatabaseLock(
                    target,
                    initialize = {
                        SqliteDatabase(target)
                        fileVisible.countDown()
                        assertTrue(releaseInitialization.await(5, TimeUnit.SECONDS))
                        "first"
                    },
                    serve = {
                        firstServing.countDown()
                        assertTrue(releaseServing.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            assertTrue(fileVisible.await(5, TimeUnit.SECONDS))
            val second = pool.submit(Callable {
                runCatching {
                    withServerDatabaseLock(
                        target,
                        initialize = { secondInitialized.set(true); "second" },
                        serve = { error("second server must not enter serve") },
                    )
                }
            })
            assertTrue(second.get(5, TimeUnit.SECONDS).isFailure)
            assertFalse(secondInitialized.get())
            releaseInitialization.countDown()
            assertTrue(firstServing.await(5, TimeUnit.SECONDS))
            releaseServing.countDown()
            first.get(5, TimeUnit.SECONDS)
        } finally {
            releaseInitialization.countDown()
            releaseServing.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `existing database initialization runs only while identity lock is held`() {
        val target = temp.resolve("existing.db").toAbsolutePath()
        SqliteDatabase(target)
        var initialized = false
        var served = false
        withServerDatabaseLock(
            target,
            initialize = {
                initialized = true
                assertTrue(runCatching { DbProcessLock(DatabaseIdentity.of(target)) }.isFailure)
                "existing"
            },
            serve = { served = true },
        )
        assertTrue(initialized)
        assertTrue(served)
    }
}
