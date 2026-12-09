package com.example.kennys_dokidoki_wallpaper

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreeJsPolicyTest {

    @Test
    fun catalogHasNoHardcodedBuiltInWorks() {
        assertTrue(ThreeJsCatalog.BUILT_IN_WORKS.isEmpty())
        assertEquals(null, ThreeJsCatalog.findById("32"))
        assertEquals(null, ThreeJsCatalog.workOrDefault(null))
    }

    @Test
    fun randomPickAvoidsRepeat() {
        val sampleWorks = listOf(
            ThreeJsWork(id = "32", title = "032", assetPath = null, origin = ThreeJsWorkOrigin.USER),
            ThreeJsWork(id = "36", title = "036", assetPath = null, origin = ThreeJsWorkOrigin.USER),
            ThreeJsWork(id = "38", title = "038", assetPath = null, origin = ThreeJsWorkOrigin.USER)
        )
        val seeded = Random(42L)
        var currentId: String? = "32"
        repeat(40) {
            val next = ThreeJsPolicy.pickNextRandomWork(
                sampleWorks,
                currentId
            ) { bound -> seeded.nextInt(bound) }
            assertNotNull(next)
            assertFalse(currentId == next!!.id)
            currentId = next.id
        }
    }

    @Test
    fun tagSelectionLocksForThreeJs() {
        assertEquals(
            TagSelectionState.LOCKED,
            ThreeJsPolicy.tagSelectionStateFor(WallpaperSourceKind.THREE_JS)
        )
        assertEquals(
            TagSelectionState.ENABLED,
            ThreeJsPolicy.tagSelectionStateFor(WallpaperSourceKind.IMAGES)
        )
    }

    @Test
    fun sourceKindRoundTrips() {
        assertEquals(WallpaperSourceKind.IMAGES, WallpaperSourceKind.fromStored(null))
        assertEquals(WallpaperSourceKind.IMAGES, WallpaperSourceKind.fromStored("UNKNOWN"))
        assertEquals(
            WallpaperSourceKind.THREE_JS,
            WallpaperSourceKind.fromStored(WallpaperSourceKind.THREE_JS.name)
        )
    }

    @Test
    fun autoSetNameAvoidsCollision() {
        assertEquals("three.js", ThreeJsPolicy.suggestAutoSetName(emptySet()))
        assertEquals(
            "three.js (2)",
            ThreeJsPolicy.suggestAutoSetName(setOf("three.js"))
        )
        assertEquals(
            "three.js",
            ThreeJsPolicy.suggestAutoSetName(
                setOf("three.js"),
                currentEditingName = "three.js"
            )
        )
    }

    @Test
    fun renderSizeCapsAndAlignsEven() {
        val dims = ThreeJsPolicy.computeRenderSize(1440, 3120)
        assertTrue(dims.height <= ThreeJsPolicy.MAX_RENDER_EDGE_PX)
        assertEquals(0, dims.width % 2)
        assertEquals(0, dims.height % 2)
        assertFalse(dims.width <= 0)
    }

    @Test
    fun setItemCountUsesLiveCount() {
        assertEquals(
            7,
            ThreeJsPolicy.setItemCount(
                kind = WallpaperSourceKind.THREE_JS,
                activeImageCount = 12,
                threeWorkCount = 7
            )
        )
        assertEquals(
            12,
            ThreeJsPolicy.setItemCount(
                kind = WallpaperSourceKind.IMAGES,
                activeImageCount = 12,
                threeWorkCount = 7
            )
        )
    }

    @Test
    fun loadTransitionFadesOnlyCold() {
        assertEquals(300L, ThreeJsPolicy.INITIAL_FADE_MS)
        assertEquals(
            ThreeJsLoadTransition.FADE_FROM_BLACK,
            ThreeJsPolicy.resolveLoadTransition(ThreeJsDisplayState.NOT_SHOWING)
        )
        assertEquals(
            ThreeJsLoadTransition.IMMEDIATE_IN_PLACE,
            ThreeJsPolicy.resolveLoadTransition(ThreeJsDisplayState.SHOWING_FRAME)
        )
    }

    @Test
    fun renderSizeRespectsCustomCap() {
        val ecoDims = ThreeJsPolicy.computeRenderSize(1440, 3200, 960)
        assertEquals(960, ecoDims.height)
        assertEquals(0, ecoDims.width % 2)
        assertTrue(ecoDims.width < 500)
    }

    @Test
    fun driveRootResolverMatchesThreeJsWorksSubfolder() {
        val subs = listOf(
            "id_music" to "LunarTune music data",
            "id_ud" to "user data",
            "id_3js" to "ThreeJsWorks"
        )
        val matched = DriveRootResolver.matchThreeJsWorksSubfolder(subs)
        assertEquals("id_3js", matched?.first)
        assertEquals("32", ThreeJsWorkStore.workIdFromSyncFileName("32.json"))
        assertEquals("u_123_abc.json", ThreeJsWorkStore.syncFileName("u_123_abc"))
    }

    @Test
    fun visualSyncPresetCoversThreeJsWorksBothWays() {
        val cloudWork = VisualSyncItem(
            id = "cloud_3js_1",
            kind = VisualSyncKind.CLOUD_ONLY_THREEJS,
            title = "32.json",
            subtitle = "",
            action = VisualSyncAction.SKIP
        )
        val phoneWork = VisualSyncItem(
            id = "phone_3js_1",
            kind = VisualSyncKind.PHONE_ONLY_THREEJS,
            title = "my_work.json",
            subtitle = "",
            action = VisualSyncAction.SKIP
        )
        val items = listOf(cloudWork, phoneWork)

        VisualCloudDiffSync.applyPreset(items, VisualSyncPreset.BIDIRECTIONAL)
        assertEquals(VisualSyncAction.DRIVE_TO_PHONE, cloudWork.action)
        assertEquals(VisualSyncAction.PHONE_TO_DRIVE, phoneWork.action)

        VisualCloudDiffSync.applyPreset(items, VisualSyncPreset.PREFER_CLOUD)
        assertEquals(VisualSyncAction.DRIVE_TO_PHONE, cloudWork.action)
        assertEquals(VisualSyncAction.SKIP, phoneWork.action)

        VisualCloudDiffSync.applyPreset(items, VisualSyncPreset.PREFER_DEVICE)
        assertEquals(VisualSyncAction.SKIP, cloudWork.action)
        assertEquals(VisualSyncAction.PHONE_TO_DRIVE, phoneWork.action)
    }
}
