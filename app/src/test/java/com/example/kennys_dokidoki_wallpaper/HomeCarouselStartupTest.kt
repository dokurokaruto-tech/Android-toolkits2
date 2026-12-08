package com.example.kennys_dokidoki_wallpaper

import android.app.WallpaperManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeCarouselStartupTest {

    @Test(timeout = 20_000)
    fun homeCarouselLaunchesDrawsAndShowsStartupPrompts() {
        val app = RuntimeEnvironment.getApplication()
        val shadowPm = shadowOf(app.packageManager)
        shadowPm.setSystemFeature(PackageManager.FEATURE_LIVE_WALLPAPER, true)
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.android.wallpaper.livepicker"
                name = "com.android.wallpaper.livepicker.LiveWallpaperChange"
            }
        }
        shadowPm.addResolveInfoForIntent(
            Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER),
            resolveInfo
        )

        val controller = Robolectric.buildActivity(HomeCarouselActivity::class.java)
            .create()
            .start()
            .resume()

        val activity = controller.get()
        assertNotNull(activity)

        val stage = activity.findViewById<BocchiLive2dStageView>(R.id.live2d_bocchi_stage)
        stage.stopStage()

        val root = activity.findViewById<View>(R.id.home_carousel_root)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
        root.measure(widthSpec, heightSpec)
        root.layout(0, 0, 1080, 2400)

        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))

        WallpaperSetupCoordinator.offerIfNeeded(activity)
        DriveVaultDialog.showStartupPromptIfNeeded(activity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

        stage.doFrame(16_000_000L)
        stage.doFrame(32_000_000L)
        root.draw(Canvas(bitmap))
    }

    @Test(timeout = 20_000)
    fun mainActivityLaunchesWithoutCrashing() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
        assertNotNull(controller.get())
    }

    @Test(timeout = 20_000)
    fun musicActivityLaunchesWithoutCrashing() {
        val controller = Robolectric.buildActivity(MusicActivity::class.java)
            .create()
            .start()
            .resume()
        assertNotNull(controller.get())
    }

    @Test(timeout = 20_000)
    fun diaryActivityLaunchesWithoutCrashing() {
        val controller = Robolectric.buildActivity(DiaryCalendarActivity::class.java)
            .create()
            .start()
            .resume()
        assertNotNull(controller.get())
    }
}
