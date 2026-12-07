package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * Apple Music 風の Search Addons 管理シート。
 * YouTube Music / SoundCloud アドオンをワンタップで追加・有効化/無効化できる。
 */
internal object MusicSearchAddonsSheet {

    private const val COLOR_SHEET_BG = 0xFF1C1C1E.toInt()
    private const val COLOR_CARD_BG = 0xFF2C2C2E.toInt()
    private const val COLOR_SECONDARY = 0xFF8E8E93.toInt()
    private const val COLOR_GRABBER = 0xFF48484A.toInt()
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()

    fun show(context: Context, onChanged: () -> Unit = {}) {
        MusicSearchAddonStore.ensureLoaded(context)
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)

        val dialog = BottomSheetDialog(
            context,
            com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog
        )

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_SHEET_BG)
                cornerRadii = floatArrayOf(24 * dp, 24 * dp, 24 * dp, 24 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding(0, (10 * dp).toInt(), 0, (24 * dp).toInt())
        }

        // Grabber
        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (5 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (10 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 2.5f * dp
                setColor(COLOR_GRABBER)
            }
        })

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = "Search Addons"
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            letterSpacing = -0.02f
        })
        titleCol.addView(TextView(context).apply {
            text = "アドオンを追加してオンライン検索を有効化"
            textSize = 12.5f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (2 * dp).toInt(), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(context).apply {
            text = "完了"
            textSize = 15.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        // Addon list container
        val listBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
        }

        fun rebuildCards() {
            listBox.removeAllViews()
            for (addon in MusicSearchAddon.entries) {
                val enabled = MusicSearchAddonStore.isEnabled(addon)
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = 16 * dp
                        setColor(COLOR_CARD_BG)
                        if (enabled) {
                            setStroke((1 * dp).toInt(), (addon.accentColorInt and 0x00FFFFFF) or 0x55000000)
                        }
                    }
                    setPadding((14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (10 * dp).toInt()
                    }
                }

                // Icon badge
                val iconBadge = TextView(context).apply {
                    text = if (addon == MusicSearchAddon.YOUTUBE_MUSIC) "▶" else "☁"
                    textSize = 17f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        cornerRadius = 12 * dp
                        setColor(addon.accentColorInt)
                    }
                    layoutParams = LinearLayout.LayoutParams((42 * dp).toInt(), (42 * dp).toInt()).apply {
                        marginEnd = (12 * dp).toInt()
                    }
                }
                card.addView(iconBadge)

                // Text column
                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (10 * dp).toInt()
                    }
                }
                textCol.addView(TextView(context).apply {
                    text = addon.displayName
                    textSize = 15.5f
                    setTextColor(Color.WHITE)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                })
                textCol.addView(TextView(context).apply {
                    text = addon.subtitle
                    textSize = 12f
                    setTextColor(COLOR_SECONDARY)
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                })
                card.addView(textCol)

                // Add / Enabled pill button
                val btnAction = TextView(context).apply {
                    text = if (enabled) "✓ 有効" else "＋ 追加"
                    textSize = 13f
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    setTextColor(if (enabled) COLOR_SUCCESS else Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = 18 * dp
                        setColor(if (enabled) 0x2630D158 else accent)
                    }
                    setOnClickListener {
                        val nowEnabled = MusicSearchAddonStore.toggle(context, addon)
                        val msg = if (nowEnabled) {
                            "${addon.displayName} アドオンを追加しました"
                        } else {
                            "${addon.displayName} アドオンをオフにしました"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        rebuildCards()
                        onChanged()
                    }
                }
                card.addView(btnAction)
                listBox.addView(card)
            }
        }

        rebuildCards()
        root.addView(listBox)

        // Footer note
        root.addView(TextView(context).apply {
            text = "ストリーム再生の一時キャッシュはアプリ再起動時に自動削除されます。曲を残したい場合は検索結果のダウンロードボタンから端末へ保存してください。"
            textSize = 11.5f
            setTextColor(COLOR_SECONDARY)
            setLineSpacing(2 * dp, 1f)
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), 0)
        })

        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }
}
