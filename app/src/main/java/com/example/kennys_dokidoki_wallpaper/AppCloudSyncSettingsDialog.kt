package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * アプリ全体（音楽・イラスト・タグ・AIチャット・日記・設定）の Google Drive ルートフォルダ
 * （例: My digital record）を一元設定する Apple Music 調の落ち着いた設定画面。
 * ルートフォルダを 1 つ選ぶだけで配下の音声・画像・設定フォルダを自動解決する。
 */
internal object AppCloudSyncSettingsDialog {

    private const val COLOR_BG = 0xFF0B0B0D.toInt()
    private const val COLOR_SURFACE = 0xFF18181B.toInt()
    private const val COLOR_FIELD = 0xFF232327.toInt()
    private const val COLOR_BORDER = 0xFF2C2C30.toInt()
    private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF8E8E93.toInt()
    private const val COLOR_ACCENT = 0xFFFA2D48.toInt()
    private const val COLOR_OK = 0xFF30D158.toInt()
    private const val COLOR_WARN = 0xFFFF9F0A.toInt()

    fun show(context: Context, onSaved: () -> Unit = {}) {
        PersistentSyncConfigStore.restoreIfNeeded(context)
        MusicLibraryStore.ensureLoaded(context)
        val (currentUrl, currentToken) = MusicLibraryStore.loadDriveSyncConfig(context)
        val initialRoot = DriveRootResolver.getRootFolder(context)
        val initialMusicFolder = MusicLibraryStore.snapshot.value.driveFolders.firstOrNull()

        var selectedRootId: String? = initialRoot?.first
        var selectedRootName: String? = initialRoot?.second
        var resolvedLayout: DriveRootLayout? = null

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_BG
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // ナビゲーションバー
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
        }
        val btnCancel = TextView(context).apply {
            text = "キャンセル"
            textSize = 15.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        val btnSave = TextView(context).apply {
            text = "保存"
            textSize = 15.5f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
        }
        navBar.addView(btnCancel)
        navBar.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        navBar.addView(btnSave)
        root.addView(navBar)

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (6 * dp).toInt(), (20 * dp).toInt(), (28 * dp).toInt())
        }

        content.addView(TextView(context).apply {
            text = "Google Drive 連携"
            textSize = 26f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        content.addView(TextView(context).apply {
            text = "親フォルダ（My digital record）を選ぶだけで、音楽・イラスト・タグ・AIチャット・設定をすべて包括的に紐付けます。"
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, (6 * dp).toInt(), 0, (18 * dp).toInt())
        })

        // セクション1: 接続情報 (GAS)
        content.addView(sectionTitle(context, dp, "接続情報 (GAS)"))
        val connCard = createCard(context, dp)
        val etUrl = createInput(context, dp, "GAS Web App URL", currentUrl, isPassword = false)
        val etToken = createInput(context, dp, "Secret Token", currentToken, isPassword = false)
        connCard.addView(etUrl)
        connCard.addView(divider(context, dp))
        connCard.addView(etToken)
        content.addView(connCard)

        // セクション2: 統合ルートフォルダ (My digital record)
        content.addView(sectionTitle(context, dp, "Drive ルートフォルダ"))
        val folderCard = createCard(context, dp)
        val tvFolderTitle = TextView(context).apply {
            textSize = 15f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        }
        val tvFolderDetail = TextView(context).apply {
            textSize = 12.5f
            setPadding(0, (4 * dp).toInt(), 0, (12 * dp).toInt())
        }
        val btnPickRoot = TextView(context).apply {
            text = "Drive から親フォルダを選択"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(COLOR_ACCENT)
            }
        }
        folderCard.addView(tvFolderTitle)
        folderCard.addView(tvFolderDetail)
        folderCard.addView(btnPickRoot)
        content.addView(folderCard)

        fun renderFolderStatus() {
            val layout = resolvedLayout
            if (layout != null) {
                tvFolderTitle.text = layout.rootFolderName
                val musicOk = !layout.musicFolderId.isNullOrBlank()
                val visualOk = !layout.userDataFolderId.isNullOrBlank()
                val parts = ArrayList<String>(2)
                parts.add(if (musicOk) "音楽: ${layout.musicFolderName}" else "音楽フォルダ未検出")
                parts.add(if (visualOk) "イラスト・設定: user data" else "user data 未検出")
                tvFolderDetail.text = parts.joinToString("  /  ")
                tvFolderDetail.setTextColor(if (musicOk && visualOk) COLOR_OK else COLOR_WARN)
                return
            }
            if (!selectedRootId.isNullOrBlank()) {
                tvFolderTitle.text = selectedRootName.orEmpty().ifBlank { "My digital record" }
                val musicName = initialMusicFolder?.name ?: "自動検出"
                tvFolderDetail.text = "音楽: $musicName  /  イラスト・設定: user data"
                tvFolderDetail.setTextColor(COLOR_OK)
                return
            }
            tvFolderTitle.text = "未選択"
            tvFolderDetail.text = "「My digital record」フォルダを選択すると音声・画像・設定が一括で同期対象になります"
            tvFolderDetail.setTextColor(COLOR_WARN)
        }
        renderFolderStatus()

        btnPickRoot.setOnClickListener {
            val urlNow = etUrl.text?.toString().orEmpty().trim()
            val tokenNow = etToken.text?.toString().orEmpty().trim()
            DriveFolderPickerDialog.show(
                context = context,
                gasUrl = urlNow,
                gasToken = tokenNow,
                title = "親フォルダを選択（例: My digital record）"
            ) { folderId, folderName ->
                selectedRootId = folderId
                selectedRootName = folderName
                resolvedLayout = null
                tvFolderTitle.text = folderName
                tvFolderDetail.text = "配下の音楽・イラストフォルダを確認中..."
                tvFolderDetail.setTextColor(COLOR_TEXT_SECONDARY)

                scope.launch {
                    val session = runCatching {
                        DriveSessionCache.acquire(context, urlNow, tokenNow)
                    }.getOrNull()
                    if (session != null) {
                        resolvedLayout = DriveRootResolver.resolveLayout(
                            accessToken = session.accessToken,
                            rootFolderId = folderId,
                            rootFolderName = folderName
                        )
                    }
                    renderFolderStatus()
                }
            }
        }

        // セクション3: 同期オプション
        content.addView(sectionTitle(context, dp, "同期オプション"))
        val optCard = createCard(context, dp)
        val swPersistConfig = Switch(context).apply {
            isChecked = PersistentSyncConfigStore.isPersistEnabled(context)
        }
        optCard.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                addView(TextView(context).apply {
                    text = "同期方式: 手動のみ（自動バックアップ廃止）"
                    textSize = 14.5f
                    setTextColor(COLOR_TEXT_PRIMARY)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                })
                addView(TextView(context).apply {
                    text = "意図しない上書きを防ぐため、クラウドへの保存・復元はすべて手動で行います。"
                    textSize = 12f
                    setTextColor(COLOR_TEXT_SECONDARY)
                    setPadding(0, (3 * dp).toInt(), 0, 0)
                })
            }
        )
        optCard.addView(divider(context, dp))
        optCard.addView(
            createSwitchRow(
                context,
                dp,
                "接続情報を共有ストレージへ保持",
                "再インストール後も URL・トークン・フォルダ設定を自動復元",
                swPersistConfig
            )
        )
        content.addView(optCard)

        // セクション4: 保存先ストレージ
        content.addView(sectionTitle(context, dp, "端末の保存先・移住"))
        val storageCard = createCard(context, dp)
        val tvStorageSummary = TextView(context).apply {
            text = PersistentStorageResolver.buildShortSummary(context)
            textSize = 13.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, 0, 0, (10 * dp).toInt())
        }
        val btnStorage = TextView(context).apply {
            text = "音楽 / イラストの保存先・移住を設定"
            textSize = 14f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            gravity = Gravity.CENTER
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 11f * dp
                setColor(COLOR_FIELD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setOnClickListener {
                PersistentStorageResolver.showSettingsDialog(context) {
                    tvStorageSummary.text = PersistentStorageResolver.buildShortSummary(context)
                    onSaved()
                }
            }
        }
        storageCard.addView(tvStorageSummary)
        storageCard.addView(btnStorage)
        content.addView(storageCard)

        // セクション5: メンテナンス
        content.addView(sectionTitle(context, dp, "メンテナンス"))
        val maintCard = createCard(context, dp)
        val tvMaintSummary = TextView(context).apply {
            text = "旧バージョンで .ogg ファイル内に書き込まれた無音時間タグ（LUNARTUNE_INTRO_SKIP_MS）のみを削除します。アプリ内（JSON）の無音時間設定は維持されます。"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setLineSpacing(3f * dp, 1f)
            setPadding(0, 0, 0, (10 * dp).toInt())
        }
        val btnCleanOggTags = TextView(context).apply {
            text = ".ogg ファイル内の無音時間タグを削除"
            textSize = 14f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            gravity = Gravity.CENTER
            minHeight = (48 * dp).toInt()
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 11f * dp
                setColor(COLOR_FIELD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
        }
        var cleanupRunning = false
        btnCleanOggTags.setOnClickListener {
            if (cleanupRunning) {
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(context)
                .setTitle(".ogg 内の無音時間タグを削除")
                .setMessage(
                    "端末内の .ogg ファイルから LUNARTUNE_INTRO_SKIP_MS タグのみを削除します。\n\n" +
                        "・曲名 / アーティスト / ジャケット / 音声データは保持されます\n" +
                        "・アプリ内（JSON）の冒頭無音スキップ設定は消えません"
                )
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("削除を実行") { _, _ ->
                    cleanupRunning = true
                    btnCleanOggTags.isEnabled = false
                    btnCleanOggTags.alpha = 0.6f
                    btnCleanOggTags.text = "タグを確認中..."
                    scope.launch {
                        val res = MusicOggTagCleaner.removeIntroSkipTagsFromLibrary(context) { done, total ->
                            scope.launch(Dispatchers.Main) {
                                btnCleanOggTags.text = "処理中 ($done / $total)..."
                            }
                        }
                        cleanupRunning = false
                        btnCleanOggTags.isEnabled = true
                        btnCleanOggTags.alpha = 1f
                        btnCleanOggTags.text = ".ogg ファイル内の無音時間タグを削除"
                        val msg = buildString {
                            append("対象スキャン: ${res.scannedCount} 曲\n")
                            append("タグ削除完了: ${res.cleanedCount} 曲\n")
                            append("タグなし（変更なし）: ${res.skippedCount} 曲")
                            if (res.failedCount > 0) {
                                append("\n失敗: ${res.failedCount} 曲")
                            }
                            append("\n\nアプリ内の冒頭無音スキップ設定は維持されています。")
                        }
                        MaterialAlertDialogBuilder(context)
                            .setTitle("無音時間タグの削除が完了しました")
                            .setMessage(msg)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
                .show()
        }
        maintCard.addView(tvMaintSummary)
        maintCard.addView(btnCleanOggTags)
        content.addView(maintCard)

        btnSave.setOnClickListener {
            val url = etUrl.text?.toString().orEmpty().trim()
            val token = etToken.text?.toString().orEmpty().trim()
            MusicLibraryStore.saveDriveSyncConfig(context, url, token)

            val layout = resolvedLayout
            val rootId = selectedRootId
            if (layout != null) {
                DriveRootResolver.saveResolvedLayout(context, layout)
            } else if (!rootId.isNullOrBlank()) {
                DriveRootResolver.saveRootFolder(
                    context = context,
                    rootFolderId = rootId,
                    rootFolderName = selectedRootName.orEmpty().ifBlank { "My digital record" }
                )
            }

            DriveBackupSync.setAutoBackupMode(context, DriveAutoBackupMode.DISABLED)
            PersistentSyncConfigStore.setPersistEnabled(context, swPersistConfig.isChecked)
            Toast.makeText(context, "クラウド設定を保存しました", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            onSaved()
        }

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(content)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()
    }

    private fun sectionTitle(context: Context, dp: Float, label: String): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((4 * dp).toInt(), (14 * dp).toInt(), 0, (6 * dp).toInt())
        }
    }

    private fun createCard(context: Context, dp: Float): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(COLOR_SURFACE)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
        }
    }

    private fun createInput(
        context: Context,
        dp: Float,
        hintText: String,
        initialValue: String,
        isPassword: Boolean
    ): EditText {
        return EditText(context).apply {
            hint = hintText
            setHintTextColor(COLOR_TEXT_SECONDARY)
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 14f
            setSingleLine(true)
            setText(initialValue)
            background = null
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            if (isPassword) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }
    }

    private fun divider(context: Context, dp: Float): View {
        return View(context).apply {
            setBackgroundColor(COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (1 * dp).toInt().coerceAtLeast(1)
            ).apply {
                topMargin = (8 * dp).toInt()
                bottomMargin = (8 * dp).toInt()
            }
        }
    }

    private fun createSwitchRow(
        context: Context,
        dp: Float,
        title: String,
        subtitle: String,
        sw: Switch
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (12 * dp).toInt()
                }
            }
            textCol.addView(TextView(context).apply {
                text = title
                textSize = 14.5f
                setTextColor(COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            })
            textCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(COLOR_TEXT_SECONDARY)
                setPadding(0, (2 * dp).toInt(), 0, 0)
            })
            addView(textCol)
            addView(sw)
        }
    }
}
