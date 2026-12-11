package com.example.kennys_dokidoki_wallpaper

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoroutineSafetyTest {

    @Test
    fun returnsSuccessForNormalResult() {
        val result = runCatchingCancellable { 42 }
        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrNull())
    }

    @Test
    fun capturesRegularExceptionAsFailure() {
        val result = runCatchingCancellable<Int> {
            throw IllegalStateException("boom")
        }
        assertTrue(result.isFailure)
        assertEquals("boom", result.exceptionOrNull()?.message)
    }

    @Test(expected = CancellationException::class)
    fun rethrowsCancellationException() {
        runCatchingCancellable {
            throw CancellationException("cancelled")
        }
    }
}
