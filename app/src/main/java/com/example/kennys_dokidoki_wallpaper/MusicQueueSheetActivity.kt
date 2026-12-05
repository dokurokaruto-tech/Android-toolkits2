package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity

/**
 * ライブ壁紙・ロック画面の再生リストアイコンからボトムシートを表示する軽量透明Activity。
 * showWhenLocked を有効にしており、ロック解除せずそのままリスト切替・選曲ができる。
 */
class MusicQueueSheetActivity : AppCompatActivity() {

    companion object {
        fun createIntent(context: Context): Intent {
            return Intent(context, MusicQueueSheetActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        super.onCreate(savedInstanceState)
        MusicLibraryStore.ensureLoaded(this)
        if (MusicPlayerController.state.value.queue.isEmpty()) {
            val tracks = MusicLibraryStore.snapshot.value.tracks
            if (tracks.isNotEmpty()) {
                MusicPlayerController.playQueue(this, tracks, startIndex = 0)
            }
        }
        MusicQueueSheet.show(this) {
            finishAndRemoveTask()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
