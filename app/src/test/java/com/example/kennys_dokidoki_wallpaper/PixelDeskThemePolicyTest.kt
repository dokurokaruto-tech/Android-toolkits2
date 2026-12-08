package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PixelDeskThemePolicyTest {

    @Test
    fun albumPageInfo_handlesEmptySingleAndMultiPage() {
        val empty = PixelDeskThemePolicy.albumPageInfo(0, 0)
        assertEquals("P.0 / 0", empty.formatBadge())

        val firstPage = PixelDeskThemePolicy.albumPageInfo(0, 9)
        assertEquals(1, firstPage.currentPage)
        assertEquals(1, firstPage.totalPages)
        assertEquals("P.1 / 1", firstPage.formatBadge())

        val secondPage = PixelDeskThemePolicy.albumPageInfo(9, 10)
        assertEquals(2, secondPage.currentPage)
        assertEquals(2, secondPage.totalPages)
        assertEquals("P.2 / 2", secondPage.formatBadge())

        val deepAlbum = PixelDeskThemePolicy.albumPageInfo(270, 275)
        assertEquals(31, deepAlbum.currentPage)
        assertEquals(31, deepAlbum.totalPages)
        assertEquals("P.31 / 31", deepAlbum.formatBadge())
    }

    @Test
    fun albumPageInfo_clampsNegativeOrOutOfBoundsIndex() {
        val negative = PixelDeskThemePolicy.albumPageInfo(-5, 18)
        assertEquals("P.1 / 2", negative.formatBadge())

        val beyond = PixelDeskThemePolicy.albumPageInfo(999, 18)
        assertEquals("P.2 / 2", beyond.formatBadge())
    }

    @Test
    fun tagNoteTone_wrapsAroundIncludingNegativeIndices() {
        val count = TagNoteTone.entries.size
        assertEquals(TagNoteTone.HONEY, PixelDeskThemePolicy.tagNoteTone(0))
        assertEquals(TagNoteTone.HONEY, PixelDeskThemePolicy.tagNoteTone(count))
        assertEquals(TagNoteTone.entries.last(), PixelDeskThemePolicy.tagNoteTone(-1))
    }

    @Test
    fun pickShowcaseSlots_prioritizesHomeThenChatThenFeaturedAndDeduplicates() {
        val sets = listOf("Morning", "Starlight", "Cozy", "Extra")
        val slots = PixelDeskThemePolicy.pickShowcaseSlots(
            setNames = sets,
            homeSetName = "Cozy",
            chatSetName = "Starlight"
        )
        assertEquals(3, slots.size)
        assertEquals(StandShowcaseSlot("Cozy", StandSlotRole.HOME), slots[0])
        assertEquals(StandShowcaseSlot("Starlight", StandSlotRole.CHAT), slots[1])
        assertEquals(StandShowcaseSlot("Morning", StandSlotRole.FEATURED), slots[2])

        val sameHomeAndChat = PixelDeskThemePolicy.pickShowcaseSlots(
            setNames = sets,
            homeSetName = "Cozy",
            chatSetName = "Cozy"
        )
        assertEquals(3, sameHomeAndChat.size)
        assertEquals(StandSlotRole.HOME, sameHomeAndChat[0].role)
        assertEquals("Morning", sameHomeAndChat[1].setName)
        assertEquals("Starlight", sameHomeAndChat[2].setName)
    }

    @Test
    fun pickShowcaseSlots_handlesEmptyAndMissingActiveNames() {
        assertTrue(PixelDeskThemePolicy.pickShowcaseSlots(emptyList(), "A", "B").isEmpty())

        val onlyOne = PixelDeskThemePolicy.pickShowcaseSlots(
            setNames = listOf("Solo"),
            homeSetName = "Deleted",
            chatSetName = null
        )
        assertEquals(listOf(StandShowcaseSlot("Solo", StandSlotRole.FEATURED)), onlyOne)
    }

    @Test
    fun visualDeskTab_mapsAllFourVisualSectionsOnly() {
        assertEquals(VisualDeskTab.ALBUM, VisualDeskTab.fromSectionId(R.id.nav_all_images))
        assertEquals(VisualDeskTab.STANDS, VisualDeskTab.fromSectionId(R.id.nav_sets))
        assertEquals(VisualDeskTab.TAGS, VisualDeskTab.fromSectionId(R.id.nav_tag_prompts))
        assertEquals(VisualDeskTab.BUILDER, VisualDeskTab.fromSectionId(R.id.nav_builder))
        assertNull(VisualDeskTab.fromSectionId(R.id.nav_settings))
    }
}
