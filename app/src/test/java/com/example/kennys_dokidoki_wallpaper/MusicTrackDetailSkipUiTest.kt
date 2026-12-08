package com.example.kennys_dokidoki_wallpaper

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicTrackDetailSkipUiTest {

    @Test(timeout = 20_000)
    fun detailUiShowsIntroSkipAndReplacesHalfSecondWithHundredthSecondButtons() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dummyAudio = File(app.cacheDir, "detail_ui_test.wav").apply {
            writeBytes(ByteArray(64))
        }
        try {
            val trackId = "track_detail_skip_ui_test"
            val track = MusicTrack(
                id = trackId,
                driveFileId = null,
                title = "Detail Test Song",
                artist = "Test Artist",
                album = "Test Album",
                durationMs = 180_000L,
                localPath = dummyAudio.absolutePath,
                artPath = null,
                driveFolderId = null,
                loopEnabled = true,
                loopStartMs = 0L,
                loopEndMs = 60_000L,
                leadingSilenceMs = 1_450L
            )
            MusicLibraryStore.upsertTrack(app, track)

            val intent = MusicTrackDetailActivity.createIntent(app, trackId)
            val controller = Robolectric.buildActivity(MusicTrackDetailActivity::class.java, intent)
            val activity = controller.create().start().resume().get()
            val root = activity.window.decorView

            val allTextViews = collectTextViews(root)
            val texts = allTextViews.map { it.text.toString() }

            // 0.5s ボタンは廃止され、0.01s ボタンが Intro Skip / Loop End / Loop Start の 3 行に配置される
            assertTrue("Should not contain -0.5s", texts.none { it == "-0.5s" })
            assertTrue("Should not contain +0.5s", texts.none { it == "+0.5s" })
            assertEquals(3, texts.count { it == "-0.01s" })
            assertEquals(3, texts.count { it == "+0.01s" })
            assertEquals(3, texts.count { it == "-0.1s" })
            assertEquals(3, texts.count { it == "+0.1s" })

            val introSkipVal = allTextViews.first { it.text.toString() == "1.45s" }
            val plus001Buttons = allTextViews.filter { it.text.toString() == "+0.01s" }
            val minus01Buttons = allTextViews.filter { it.text.toString() == "-0.1s" }

            // 1 行目 (Intro Skip) の +0.01s / -0.1s で 0.01 秒単位に変化する
            plus001Buttons[0].performClick()
            assertEquals("1.46s", introSkipVal.text.toString())

            minus01Buttons[0].performClick()
            assertEquals("1.36s", introSkipVal.text.toString())

            // 3 行目 (Loop Start) の +0.01s で 0:00.00 -> 0:00.01 へ変化する
            val loopStartVal = allTextViews.first { it.text.toString() == "0:00.00" }
            plus001Buttons[2].performClick()
            assertEquals("0:00.01", loopStartVal.text.toString())

            controller.pause().stop().destroy()
            MusicLibraryStore.deleteTrack(app, trackId)
        } finally {
            dummyAudio.delete()
        }
    }

    private fun collectTextViews(view: View): List<TextView> {
        val out = ArrayList<TextView>()
        if (view is TextView) {
            out.add(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                out.addAll(collectTextViews(view.getChildAt(i)))
            }
        }
        return out
    }
}
