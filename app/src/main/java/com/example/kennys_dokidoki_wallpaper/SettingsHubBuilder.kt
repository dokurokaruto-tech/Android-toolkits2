package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

internal data class SettingsRowSpec(
    val title: String,
    val subtitle: String = "",
    val onClick: () -> Unit
)

internal data class SettingsCategorySpec(
    val title: String,
    val subtitle: String,
    @DrawableRes val iconRes: Int,
    val accentColor: Int,
    val rows: () -> List<SettingsRowSpec>
)

/**
 * Apple Music 調の落ち着いたダーク UI と 2 列の大きなアイコンカードで構成される
 * 総合設定ハブおよびカテゴリ別詳細シートのビルダー。
 */
internal object SettingsHubBuilder {

    private const val COLOR_BG = 0xFF0B0B0D.toInt()
    private const val COLOR_CARD = 0xFF18181B.toInt()
    private const val COLOR_BORDER = 0xFF26262A.toInt()
    private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF8E8E93.toInt()
    private const val COLOR_CHEVRON = 0xFF636366.toInt()

    const val ACCENT_CLOUD = 0xFF5AC8FA.toInt()
    const val ACCENT_STORAGE = 0xFF30D158.toInt()
    const val ACCENT_AI = 0xFFBF5AF2.toInt()
    const val ACCENT_CONTROLS = 0xFFFA2D48.toInt()
    const val ACCENT_PC = 0xFFFF9F0A.toInt()
    const val ACCENT_DATA = 0xFF64D2FF.toInt()

    fun buildRootView(
        context: Context,
        categoriesProvider: () -> List<SettingsCategorySpec>
    ): LinearLayout {
        val dp = context.resources.displayMetrics.density
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        val scrollBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt(), (32 * dp).toInt())
        }

        fun rebuildGrid() {
            scrollBody.removeAllViews()
            val versionLabel = resolveVersionLabel(context)
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (4 * dp).toInt()
                }
            }
            titleRow.addView(TextView(context).apply {
                text = "設定"
                textSize = 30f
                setTextColor(COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                setPadding((4 * dp).toInt(), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            titleRow.addView(TextView(context).apply {
                text = versionLabel
                textSize = 12f
                setTextColor(ACCENT_CLOUD)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                background = GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(COLOR_CARD)
                    setStroke((1f * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
                }
                setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
                setOnClickListener { LunarTerminalUpdater.showUpdateCenterDialog(context) }
            })
            scrollBody.addView(titleRow)
            scrollBody.addView(TextView(context).apply {
                text = "クラウド・保存先・AI・操作をカテゴリごとにまとめています"
                textSize = 13f
                setTextColor(COLOR_TEXT_SECONDARY)
                setPadding((4 * dp).toInt(), 0, 0, (18 * dp).toInt())
            })

            val categories = categoriesProvider()
            val gapPx = (12 * dp).toInt()
            var idx = 0
            while (idx < categories.size) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = gapPx
                    }
                }
                val left = categories[idx]
                row.addView(createCategoryTile(context, dp, left, marginEndPx = gapPx / 2) {
                    showCategorySheet(context, left) { rebuildGrid() }
                })
                if (idx + 1 < categories.size) {
                    val right = categories[idx + 1]
                    row.addView(createCategoryTile(context, dp, right, marginStartPx = gapPx / 2) {
                        showCategorySheet(context, right) { rebuildGrid() }
                    })
                } else {
                    row.addView(View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            marginStart = gapPx / 2
                        }
                    })
                }
                scrollBody.addView(row)
                idx += 2
            }

            // 下部のアプリバージョン＆ワンタップ更新カード
            scrollBody.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = 16 * dp
                    setColor(COLOR_CARD)
                    setStroke((1f * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
                }
                setPadding((16 * dp).toInt(), (13 * dp).toInt(), (16 * dp).toInt(), (13 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (4 * dp).toInt()
                }
                val leftCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                leftCol.addView(TextView(context).apply {
                    text = "LunarTerminal アップデート"
                    textSize = 14.5f
                    setTextColor(COLOR_TEXT_PRIMARY)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                })
                leftCol.addView(TextView(context).apply {
                    text = "$versionLabel · 更新確認・ビルド送信"
                    textSize = 12f
                    setTextColor(COLOR_TEXT_SECONDARY)
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                })
                addView(leftCol)
                addView(TextView(context).apply {
                    text = "›"
                    textSize = 22f
                    setTextColor(ACCENT_CLOUD)
                })
                setOnClickListener { LunarTerminalUpdater.showUpdateCenterDialog(context) }
            })
        }

        rebuildGrid()

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(scrollBody)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        container.addView(scroll)
        container.tag = Runnable { rebuildGrid() }
        return container
    }

    fun refreshRootView(settingsRoot: View?) {
        (settingsRoot?.tag as? Runnable)?.run()
    }

    private fun createCategoryTile(
        context: Context,
        dp: Float,
        spec: SettingsCategorySpec,
        marginStartPx: Int = 0,
        marginEndPx: Int = 0,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START or Gravity.TOP
            setPadding((16 * dp).toInt(), (18 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt())
            minimumHeight = (156 * dp).toInt()
            background = GradientDrawable().apply {
                cornerRadius = 22f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = marginStartPx
                marginEnd = marginEndPx
            }

            // 大きく視認性の高いベクターアイコンバッジ
            val iconBadge = FrameLayout(context).apply {
                val size = (56 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    bottomMargin = (14 * dp).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = 16f * dp
                    setColor((spec.accentColor and 0x00FFFFFF) or 0x26000000)
                }
            }
            val iv = ImageView(context).apply {
                setImageResource(spec.iconRes)
                setColorFilter(spec.accentColor)
                val iconPx = (30 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)
            }
            iconBadge.addView(iv)
            addView(iconBadge)

            addView(TextView(context).apply {
                text = spec.title
                textSize = 16f
                setTextColor(COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(TextView(context).apply {
                text = spec.subtitle
                textSize = 12f
                setTextColor(COLOR_TEXT_SECONDARY)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (4 * dp).toInt(), 0, 0)
            })

            setOnClickListener { onClick() }
        }
    }

    private fun showCategorySheet(
        context: Context,
        spec: SettingsCategorySpec,
        onClosed: () -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_BG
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
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
        }
        navBar.addView(TextView(context).apply {
            text = "‹ 設定"
            textSize = 16.5f
            setTextColor(spec.accentColor)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(navBar)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (28 * dp).toInt())
        }

        // カテゴリヘッダー
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (18 * dp).toInt())
        }
        val iconBadge = FrameLayout(context).apply {
            val size = (46 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = (14 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor((spec.accentColor and 0x00FFFFFF) or 0x26000000)
            }
            addView(ImageView(context).apply {
                setImageResource(spec.iconRes)
                setColorFilter(spec.accentColor)
                val px = (24 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(px, px, Gravity.CENTER)
            })
        }
        headerRow.addView(iconBadge)
        headerRow.addView(TextView(context).apply {
            text = spec.title
            textSize = 24f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        body.addView(headerRow)

        val listCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
        }

        fun populateRows() {
            listCard.removeAllViews()
            val rows = spec.rows()
            rows.forEachIndexed { i, rowSpec ->
                if (i > 0) {
                    listCard.addView(View(context).apply {
                        setBackgroundColor(COLOR_BORDER)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (1 * dp).toInt().coerceAtLeast(1)
                        ).apply {
                            marginStart = (16 * dp).toInt()
                        }
                    })
                }
                listCard.addView(createRowItem(context, dp, rowSpec) {
                    dialog.dismiss()
                    rowSpec.onClick()
                })
            }
        }
        populateRows()
        body.addView(listCard)

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.setOnDismissListener { onClosed() }
        dialog.show()
    }

    private fun createRowItem(
        context: Context,
        dp: Float,
        spec: SettingsRowSpec,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * dp).toInt(), (15 * dp).toInt(), (16 * dp).toInt(), (15 * dp).toInt())

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * dp).toInt()
                }
            }
            textCol.addView(TextView(context).apply {
                text = spec.title
                textSize = 15f
                setTextColor(COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            })
            if (spec.subtitle.isNotBlank()) {
                textCol.addView(TextView(context).apply {
                    text = spec.subtitle
                    textSize = 12.5f
                    setTextColor(COLOR_TEXT_SECONDARY)
                    setPadding(0, (3 * dp).toInt(), 0, 0)
                })
            }
            addView(textCol)
            addView(TextView(context).apply {
                text = "›"
                textSize = 20f
                setTextColor(COLOR_CHEVRON)
            })
            setOnClickListener { onClick() }
        }
    }

    private fun resolveVersionLabel(context: Context): String {
        return runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            val name = info.versionName.orEmpty().ifBlank { "1.0" }
            val code = PackageInfoCompat.getLongVersionCode(info)
            "v$name (build $code)"
        }.getOrDefault("v1.0")
    }
}
