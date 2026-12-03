package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeSectionOrderTest {

    private val all = HomeSection.entries

    @Test
    fun savedOrderIsKept() {
        val saved = listOf(HomeSection.DIARY.name, HomeSection.SETTINGS.name)
        val merged = HomeSectionOrder.merge(saved, all)
        assertEquals(HomeSection.DIARY, merged[0])
        assertEquals(HomeSection.SETTINGS, merged[1])
        assertEquals(all.size, merged.size)
    }

    @Test
    fun newSectionGoesToTheEnd() {
        val saved = all.filterNot { it == HomeSection.DIARY }.map { it.name }
        val merged = HomeSectionOrder.merge(saved, all)
        assertEquals(HomeSection.DIARY, merged.last())
    }

    @Test
    fun unknownAndDuplicateNamesAreDropped() {
        val saved = listOf("ALL_IMAGES", "TAGS", HomeSection.SETTINGS.name, HomeSection.SETTINGS.name)
        val merged = HomeSectionOrder.merge(saved, all)
        assertEquals(HomeSection.SETTINGS, merged.first())
        assertEquals(all.size, merged.size)
    }

    @Test
    fun moveReordersOneItem() {
        val order = listOf(HomeSection.VISUAL, HomeSection.DIARY, HomeSection.SETTINGS)
        assertEquals(
            listOf(HomeSection.DIARY, HomeSection.VISUAL, HomeSection.SETTINGS),
            HomeSectionOrder.move(order, 0, 1)
        )
    }

    @Test
    fun moveOutOfRangeKeepsOrder() {
        val order = listOf(HomeSection.VISUAL, HomeSection.DIARY)
        assertEquals(order, HomeSectionOrder.move(order, 0, 5))
        assertEquals(order, HomeSectionOrder.move(order, 1, 1))
    }
}
