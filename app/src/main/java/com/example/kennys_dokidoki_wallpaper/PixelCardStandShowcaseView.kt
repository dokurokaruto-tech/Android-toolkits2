package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.signature.ObjectKey
import kotlin.math.roundToInt

/**
 * イメージセット画面上部の「窓辺カードスタンド棚」。
 * 夜の星空窓・小さなぬいぐるみ・キャンドルをピクセルアートで描き、
 * 中央に最大3枚のイメージセットカードを木製イーゼルへ立てて飾る。
 */
internal class PixelCardStandShowcaseView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val dp = context.resources.displayMetrics.density
    private val px = (dp * 2f).coerceAtLeast(2f)
    private val paint = Paint().apply {
        isAntiAlias = false
        style = Paint.Style.FILL
    }
    private val slotRow: LinearLayout
    private var onStandClick: ((ImageSet) -> Unit)? = null

    init {
        setWillNotDraw(false)
        val padH = (44 * dp).toInt()
        val padTop = (10 * dp).toInt()
        val padBottom = (12 * dp).toInt()
        setPadding(padH, padTop, padH, padBottom)

        slotRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }
        addView(slotRow)
    }

    fun setOnStandClickListener(listener: (ImageSet) -> Unit) {
        onStandClick = listener
    }

    fun renderSets(sets: List<ImageSet>, allImages: List<ImageEntry>) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val homeName = prefs.getString("active_album_name_homescreen", null)
            ?: prefs.getString("active_album_name", null)
        val chatName = prefs.getString("active_album_name_chat", null)
            ?: prefs.getString("active_album_name", null)

        val picked = PixelDeskThemePolicy.pickShowcaseSlots(
            setNames = sets.map { it.name },
            homeSetName = homeName,
            chatSetName = chatName
        )
        val byName = sets.associateBy { it.name }

        slotRow.removeAllViews()
        if (picked.isEmpty()) {
            slotRow.addView(buildEmptyStandPlaceholder())
            return
        }

        for (slot in picked) {
            val set = byName[slot.setName] ?: continue
            slotRow.addView(buildStandCardView(set, slot.role, allImages, prefs))
        }
    }

    private fun buildEmptyStandPlaceholder(): View {
        return TextView(context).apply {
            text = "＋ 下からイメージセットを作って飾ろう"
            textSize = 11f
            setTextColor(PixelDeskPalette.PARCHMENT_SOFT)
            gravity = Gravity.CENTER
            setPadding((10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt())
            PixelFontHelper.applyToView(this, PixelFontRole.BODY_JP)
        }
    }

    private fun buildStandCardView(
        set: ImageSet,
        role: StandSlotRole,
        allImages: List<ImageEntry>,
        prefs: android.content.SharedPreferences
    ): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = "${role.plaqueText}: ${set.name}"
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (4 * dp).toInt()
                marginEnd = (4 * dp).toInt()
            }
            setOnClickListener { onStandClick?.invoke(set) }
        }

        // 真鍮の役割プレート (HOME / CHAT / STAND)
        val roleBadge = TextView(context).apply {
            text = role.plaqueText
            textSize = 8.5f
            gravity = Gravity.CENTER
            val fill = when (role) {
                StandSlotRole.HOME -> PixelDeskPalette.BRASS_GOLD
                StandSlotRole.CHAT -> PixelDeskPalette.STAMP_ROSE
                StandSlotRole.FEATURED -> PixelDeskPalette.WOOD_MID
            }
            val textCol = if (role == StandSlotRole.FEATURED) PixelDeskPalette.CREAM_TEXT else PixelDeskPalette.INK_TEXT
            setTextColor(textCol)
            background = PixelPanelDrawable(
                pixelUnit = px,
                fillColor = fill,
                highlightColor = PixelDeskPalette.BRASS_BRIGHT,
                shadowColor = PixelDeskPalette.WOOD_DEEP
            )
            setPadding((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (2 * dp).toInt())
            PixelFontHelper.applyToView(this, PixelFontRole.DISPLAY_HUD)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (3 * dp).toInt()
            }
        }
        column.addView(roleBadge)

        // 直立するカード本体（金縁ピクセルフレーム）
        val cardW = (58 * dp).toInt()
        val cardH = (86 * dp).toInt()
        val frame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(cardW, cardH)
            val borderHi = when (role) {
                StandSlotRole.HOME -> PixelDeskPalette.BRASS_BRIGHT
                StandSlotRole.CHAT -> PixelDeskPalette.STAMP_ROSE
                StandSlotRole.FEATURED -> PixelDeskPalette.WOOD_HIGHLIGHT
            }
            background = PixelPanelDrawable(
                pixelUnit = px,
                fillColor = PixelDeskPalette.POCKET_BG,
                highlightColor = borderHi,
                shadowColor = PixelDeskPalette.INK_OUTLINE
            )
            val inset = (3 * dp).toInt()
            setPadding(inset, inset, inset, inset)
        }
        val imageView = ImageView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        bindSetPreview(imageView, set, allImages, prefs)
        frame.addView(imageView)
        column.addView(frame)

        // 木製イーゼル台座
        val easel = View(context).apply {
            layoutParams = LinearLayout.LayoutParams((66 * dp).toInt(), (9 * dp).toInt()).apply {
                topMargin = (-2 * dp).toInt()
            }
            background = PixelPanelDrawable(
                pixelUnit = px,
                fillColor = PixelDeskPalette.WOOD_LIGHT,
                highlightColor = PixelDeskPalette.WOOD_HIGHLIGHT,
                shadowColor = PixelDeskPalette.WOOD_DEEP
            )
        }
        column.addView(easel)

        // セット名プレート
        val title = TextView(context).apply {
            text = set.name
            textSize = 9.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(PixelDeskPalette.CREAM_TEXT)
            PixelFontHelper.applyToView(this, PixelFontRole.BODY_JP)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * dp).toInt()
            }
        }
        column.addView(title)

        return column
    }

    private fun bindSetPreview(
        target: ImageView,
        set: ImageSet,
        allImages: List<ImageEntry>,
        prefs: android.content.SharedPreferences
    ) {
        when (set.sourceKind) {
            WallpaperSourceKind.THREE_JS -> {
                val storedWorkId = prefs.getString(ThreeJsPolicy.prefKeyForAlbum(set.name), null)
                val previewWork = ThreeJsWorkStore.workOrFirst(context, storedWorkId)
                val thumbFile = previewWork?.let { ThreeJsWorkStore.thumbnailFile(context, it.id) }
                if (thumbFile != null && thumbFile.isFile && thumbFile.length() > 0L) {
                    Glide.with(target.context)
                        .load(thumbFile)
                        .signature(ObjectKey(thumbFile.lastModified()))
                        .into(target)
                } else {
                    target.setBackgroundColor(PixelDeskPalette.SKY_BOTTOM)
                    target.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    target.setImageResource(R.drawable.ic_three_js_cube)
                }
            }
            WallpaperSourceKind.MUSIC -> {
                target.setImageResource(R.drawable.ic_music_set_thumb)
            }
            else -> {
                val filtered = set.filterImages(allImages)
                val active = filtered.filter { it.isActive }
                val candidates = active.ifEmpty { filtered }
                if (candidates.isEmpty()) {
                    target.setImageResource(android.R.drawable.ic_menu_gallery)
                    target.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    return
                }
                val lastIdx = prefs.getInt("last_index_for_album_${set.name}", 0)
                    .coerceIn(0, candidates.size - 1)
                val entry = candidates[lastIdx]
                val uri = entry.thumbnailUri ?: entry.uri
                target.loadThumb(
                    uri,
                    ImageMemoryPressurePolicy.GRID_THUMB_WIDTH,
                    ImageMemoryPressurePolicy.GRID_THUMB_HEIGHT,
                    ImageStoragePolicy.glideDiskCache(uri, DiskCacheStrategy.RESOURCE)
                )
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= px * 16f || h <= px * 16f) {
            return
        }

        val ledgeTop = snap(h - px * 13f)
        // 夜空窓背景
        paint.color = PixelDeskPalette.SKY_TOP
        canvas.drawRect(0f, 0f, w, ledgeTop * 0.55f, paint)
        paint.color = PixelDeskPalette.SKY_BOTTOM
        canvas.drawRect(0f, ledgeTop * 0.55f, w, ledgeTop, paint)

        // 星ドットと暖かいボケ光
        val starX = floatArrayOf(0.14f, 0.25f, 0.44f, 0.62f, 0.78f, 0.89f)
        val starY = floatArrayOf(0.22f, 0.45f, 0.18f, 0.34f, 0.20f, 0.40f)
        for (i in starX.indices) {
            val sx = snap(w * starX[i])
            val sy = snap(ledgeTop * starY[i])
            paint.color = if (i % 2 == 0) PixelDeskPalette.LAMP_GLOW else 0xFF9EB4EC.toInt()
            canvas.drawRect(sx, sy, sx + px, sy + px, paint)
        }

        // 木の棚板（出窓の飾り台）
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(0f, ledgeTop - px, w, ledgeTop, paint)
        paint.color = PixelDeskPalette.WOOD_HIGHLIGHT
        canvas.drawRect(0f, ledgeTop, w, ledgeTop + px * 2f, paint)
        paint.color = PixelDeskPalette.WOOD_LIGHT
        canvas.drawRect(0f, ledgeTop + px * 2f, w, h - px * 3f, paint)
        paint.color = PixelDeskPalette.WOOD_DARK
        canvas.drawRect(0f, h - px * 3f, w, h - px, paint)
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(0f, h - px, w, h, paint)

        drawPixelCatPlushie(canvas, px * 4f, ledgeTop)
        drawPixelJarCandle(canvas, w - px * 13f, ledgeTop)
    }

    /** 左端にちょこんと座るクッキー持ちピクセル猫ぬいぐるみ（リファレンス3のオマージュ） */
    private fun drawPixelCatPlushie(canvas: Canvas, x: Float, shelfY: Float) {
        val sx = snap(x)
        val baseY = snap(shelfY)
        // 輪郭・体
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(sx, baseY - px * 11f, sx + px * 9f, baseY, paint)
        paint.color = 0xFFD2B49A.toInt()
        canvas.drawRect(sx + px, baseY - px * 10f, sx + px * 8f, baseY - px, paint)
        // 猫耳
        canvas.drawRect(sx + px, baseY - px * 12f, sx + px * 3f, baseY - px * 10f, paint)
        canvas.drawRect(sx + px * 6f, baseY - px * 12f, sx + px * 8f, baseY - px * 10f, paint)
        // 目と鼻
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(sx + px * 2f, baseY - px * 8f, sx + px * 3f, baseY - px * 7f, paint)
        canvas.drawRect(sx + px * 6f, baseY - px * 8f, sx + px * 7f, baseY - px * 7f, paint)
        canvas.drawRect(sx + px * 4f, baseY - px * 7f, sx + px * 5f, baseY - px * 6f, paint)
        // クッキー
        paint.color = PixelDeskPalette.BRASS_GOLD
        canvas.drawRect(sx + px * 3f, baseY - px * 5f, sx + px * 6f, baseY - px * 2f, paint)
        paint.color = PixelDeskPalette.WOOD_DEEP
        canvas.drawRect(sx + px * 4f, baseY - px * 4f, sx + px * 5f, baseY - px * 3f, paint)
    }

    /** 右端の暖かいキャンドル＆木製フタ */
    private fun drawPixelJarCandle(canvas: Canvas, x: Float, shelfY: Float) {
        val cx = snap(x)
        val baseY = snap(shelfY)
        // 光輪
        paint.color = 0x33FFD580
        canvas.drawRect(cx - px * 2f, baseY - px * 15f, cx + px * 8f, baseY - px * 6f, paint)
        // 炎
        paint.color = PixelDeskPalette.LAMP_GLOW
        canvas.drawRect(cx + px * 2f, baseY - px * 12f, cx + px * 4f, baseY - px * 9f, paint)
        paint.color = PixelDeskPalette.BRASS_GOLD
        canvas.drawRect(cx + px * 2f, baseY - px * 10f, cx + px * 4f, baseY - px * 8f, paint)
        // 瓶本体
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(cx, baseY - px * 8f, cx + px * 6f, baseY, paint)
        paint.color = PixelDeskPalette.CREAM_TEXT
        canvas.drawRect(cx + px, baseY - px * 7f, cx + px * 5f, baseY - px, paint)
        paint.color = PixelDeskPalette.WOOD_LIGHT
        canvas.drawRect(cx + px, baseY - px * 4f, cx + px * 5f, baseY - px * 2f, paint)
        // 立てかけた木のフタ
        paint.color = PixelDeskPalette.WOOD_HIGHLIGHT
        canvas.drawRect(cx + px * 6f, baseY - px * 7f, cx + px * 8f, baseY, paint)
    }

    private fun snap(v: Float): Float = (v / px).roundToInt() * px
}
