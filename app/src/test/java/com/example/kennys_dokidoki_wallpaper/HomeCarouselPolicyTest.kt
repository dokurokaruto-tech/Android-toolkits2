package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeCarouselPolicyTest {

    @Test
    fun centeredItemIsFullSize() {
        val ratio = HomeCarouselPolicy.offsetRatio(itemCenter = 500f, listCenter = 500f, itemSpan = 200f)
        assertEquals(0f, ratio, 0.001f)
        assertEquals(1f, HomeCarouselPolicy.scale(ratio), 0.001f)
        assertEquals(1f, HomeCarouselPolicy.alpha(ratio), 0.001f)
    }

    @Test
    fun neighbourIsShrunkAndFaded() {
        val ratio = HomeCarouselPolicy.offsetRatio(itemCenter = 700f, listCenter = 500f, itemSpan = 200f)
        assertEquals(1f, ratio, 0.001f)
        assertTrue(HomeCarouselPolicy.scale(ratio) < 1f)
        assertTrue(HomeCarouselPolicy.alpha(ratio) < 1f)
    }

    @Test
    fun ratioIsClampedForFarItems() {
        val ratio = HomeCarouselPolicy.offsetRatio(itemCenter = 5000f, listCenter = 500f, itemSpan = 200f)
        assertEquals(1f, ratio, 0.001f)
    }

    @Test
    fun zeroSpanKeepsItemVisible() {
        assertEquals(0f, HomeCarouselPolicy.offsetRatio(100f, 500f, 0f), 0.001f)
    }

    @Test
    fun sidePaddingCentersOneItem() {
        assertEquals(200, HomeCarouselPolicy.sidePadding(listWidth = 600, itemWidth = 200))
        assertEquals(0, HomeCarouselPolicy.sidePadding(listWidth = 100, itemWidth = 200))
    }

    @Test
    fun homeSectionsIncludeMusicAfterVisual() {
        assertEquals(
            listOf(HomeSection.VISUAL, HomeSection.MUSIC, HomeSection.DIARY, HomeSection.SETTINGS),
            HomeSection.entries
        )
        assertEquals("ビジュアル", HomeSection.VISUAL.label)
        assertEquals("ミュージック", HomeSection.MUSIC.label)
        assertEquals(R.id.nav_all_images, HomeSection.VISUAL.navId)
        assertEquals(null, HomeSection.MUSIC.navId)
    }

    @Test
    fun loopWrapsBothEnds() {
        val count = HomeSection.entries.size
        val start = HomeCarouselPolicy.startPosition(count)
        assertEquals(0, HomeCarouselPolicy.sectionIndex(start, count))
        // 先頭の左には末尾の機能が居る
        assertEquals(count - 1, HomeCarouselPolicy.sectionIndex(start - 1, count))
        assertEquals(0, HomeCarouselPolicy.sectionIndex(start + count, count))
        assertTrue(HomeCarouselPolicy.loopCount(count) > count)
    }

    @Test
    fun singleSectionDoesNotLoop() {
        assertEquals(1, HomeCarouselPolicy.loopCount(1))
        assertEquals(0, HomeCarouselPolicy.startPosition(1))
    }

    @Test
    fun unknownKeyFallsBackToVisual() {
        assertEquals(HomeSection.VISUAL, HomeSection.of(null))
        assertEquals(HomeSection.SETTINGS, HomeSection.of("SETTINGS"))
    }
}
