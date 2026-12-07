package com.example.kennys_dokidoki_wallpaper

import android.os.StrictMode
import android.os.strictmode.Violation
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
class MusicPlaybackAnrFixTest {

    @Test
    fun markPlayedDoesNotPerformDiskWriteOnMainThread() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        MusicLibraryStore.ensureLoaded(context)

        val violations = runOnMainWithDiskWriteCheck(instrumentation) {
            // 存在しないIDなら楽曲データを変えずに永続化経路だけを検証できる
            MusicLibraryStore.markPlayed(context, "__anr_regression_test_noop__")
        }

        assertTrue(
            "markPlayed must not perform disk writes on the main thread, found: $violations",
            violations.isEmpty()
        )
    }

    @Test
    fun playbackStateSaveDoesNotPerformDiskWriteOnMainThread() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        MusicLibraryStore.ensureLoaded(context)
        val currentState = MusicPlayerController.state.value

        val violations = runOnMainWithDiskWriteCheck(instrumentation) {
            MusicPlaybackStateStore.save(context, currentState, currentState.queue)
        }

        assertTrue(
            "MusicPlaybackStateStore.save must not perform disk writes on the main thread, found: $violations",
            violations.isEmpty()
        )
    }

    @Test
    fun atomicFilesWriteUtf8PreservesContentAndLeavesNoTmpFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "atomic_files_anr_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val target = File(dir, "sample.json")
            val payload = "{\"text\":\"テスト\",\"blob\":\"" + "a".repeat(200_000) + "\"}"
            AtomicFiles.writeUtf8(target, payload)
            AtomicFiles.writeUtf8(target, payload)

            assertEquals(payload, AtomicFiles.readUtf8(target))
            val leftovers = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue("Temporary files should not remain: $leftovers", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun runOnMainWithDiskWriteCheck(
        instrumentation: android.app.Instrumentation,
        action: () -> Unit
    ): List<Violation> {
        val violations = CopyOnWriteArrayList<Violation>()
        val directExecutor = java.util.concurrent.Executor { runnable -> runnable.run() }
        var previous: StrictMode.ThreadPolicy? = null
        instrumentation.runOnMainSync {
            previous = StrictMode.getThreadPolicy()
            val checkPolicy = StrictMode.ThreadPolicy.Builder()
                .detectDiskWrites()
                .penaltyListener(directExecutor) { violation ->
                    violations.add(violation)
                }
                .build()
            StrictMode.setThreadPolicy(checkPolicy)
            action()
        }
        // StrictMode posts violation callbacks to the main Looper; drain it before restoring policy.
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            previous?.let { StrictMode.setThreadPolicy(it) }
        }
        return violations
    }
}
