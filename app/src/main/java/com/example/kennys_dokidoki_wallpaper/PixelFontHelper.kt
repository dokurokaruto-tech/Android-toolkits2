package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

internal enum class PixelFontRole {
    BODY_JP,
    DISPLAY_HUD
}

/**
 * ローカルに同梱したピクセルフォント（DotGothic16 / Silkscreen）を安全にキャッシュ適用する。
 */
internal object PixelFontHelper {

    @Volatile
    private var bodyJpCache: Typeface? = null

    @Volatile
    private var displayHudCache: Typeface? = null

    fun typeface(context: Context, role: PixelFontRole): Typeface {
        return when (role) {
            PixelFontRole.BODY_JP -> bodyJpCache ?: loadSafely(context, R.font.dotgothic16)
                .also { bodyJpCache = it }
            PixelFontRole.DISPLAY_HUD -> displayHudCache ?: loadSafely(context, R.font.silkscreen)
                .also { displayHudCache = it }
        }
    }

    fun applyToView(view: TextView, role: PixelFontRole = PixelFontRole.BODY_JP) {
        view.typeface = typeface(view.context, role)
        view.includeFontPadding = false
    }

    /** 指定コンテナ配下の全 TextView へピクセルフォントを一括適用する */
    fun applyTree(root: View, role: PixelFontRole = PixelFontRole.BODY_JP) {
        if (root is TextView) {
            applyToView(root, role)
            return
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                applyTree(root.getChildAt(i), role)
            }
        }
    }

    private fun loadSafely(context: Context, fontRes: Int): Typeface {
        return runCatching {
            ResourcesCompat.getFont(context, fontRes)
        }.getOrNull() ?: Typeface.MONOSPACE
    }
}
