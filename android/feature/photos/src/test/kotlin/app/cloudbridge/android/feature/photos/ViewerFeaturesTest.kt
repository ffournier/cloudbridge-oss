// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.network.model.AssetDetail
import app.cloudbridge.android.core.network.model.Exif
import app.cloudbridge.android.core.network.model.GeoLocation
import app.cloudbridge.android.core.network.model.Place
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/** Info panel text, album folder tree, grid selection and player labels. Synthetic data. */
class ViewerFeaturesTest {

    private fun detail(
        exif: Exif? = null,
        place: Place? = null,
        subtypes: List<String> = emptyList(),
        albumIds: List<String> = emptyList(),
        edited: Boolean? = null,
    ) = AssetDetail(
        id = "A1", createdAt = "2026-11-01T09:30:00Z", mediaType = "image", subtypes = subtypes, width = 4032, height = 3024,
        filename = "IMG_0001.HEIC", fileSize = 2_200_000, exif = exif, location = GeoLocation(45.5, 9.2), place = place,
        albumIds = albumIds, hasAdjustments = edited,
    )

    @Test
    fun infoPanel_dateCameraExposureFilePlace() {
        val d = detail(
            exif = Exif(
                make = "Apple", model = "iPhone 15 Pro", lens = "Main camera", iso = JsonPrimitive(100), exposure = JsonPrimitive(0.008),
                aperture = JsonPrimitive(1.78), focalLength = JsonPrimitive(6.86), focalLength35mm = JsonPrimitive(24),
                exposureBias = JsonPrimitive(-0.7), flash = false,
            ),
            place = Place(name = "Synthville", admin1 = "Synth Region", country = "Synthland"),
        )
        val (day, time) = InfoFormat.dateLines(d.createdAt, ZoneId.of("Europe/Rome"), Locale.UK)
        assertEquals("Sunday 1 November 2026", day)
        assertEquals("10:30", time)
        assertEquals("iPhone 15 Pro", InfoFormat.camera(d))
        assertEquals("ISO 100  ·  24 mm (35 mm eq.)  ·  ƒ1.8  ·  1/125 s  ·  −0.7 ev  ·  Flash off", InfoFormat.exposureLine(d))
        assertTrue(InfoFormat.fileLine(d)!!.startsWith("HEIC  ·  12.2 MP  ·  4032 × 3024  ·  "))
        assertEquals("Synthville, Synth Region, Synthland", InfoFormat.place(d))
        assertEquals("45.50000, 9.20000", InfoFormat.coordinates(d))
    }

    @Test
    fun infoPanel_degradesOnAnOlderHub() {
        val d = detail()
        assertNull(InfoFormat.exposureLine(d))
        assertNull(InfoFormat.place(d))
        assertNull(InfoFormat.camera(d))
        assertEquals("0 ev", ExifFormat.bias(JsonPrimitive(0.01)))
        assertEquals("2.0 s", ExifFormat.exposure(JsonPrimitive(2.0)))
        assertNull(ExifFormat.aperture(JsonPrimitive(0)))
    }

    @Test
    fun badges_knownSubtypesInOrder_editsAndUnknownsIgnored() {
        val d = detail(subtypes = listOf("hdr", "future_kind", "live", "spatial"), edited = true)
        assertEquals(listOf("Live Photo", "HDR", "Spatial", "Edited"), InfoFormat.badges(d))
    }

    @Test
    fun albumChips_useLocalTitles_skipSmartAndUnknown() {
        val known = listOf(
            AlbumEntity("a1", "Synthetic trip", "album", null, 3, null, 0),
            AlbumEntity("s1", "Favorites", "smart", null, 9, null, 1, "favorites"),
        )
        assertEquals(listOf("a1"), InfoFormat.albums(detail(albumIds = listOf("s1", "a1", "zz")), known).map { it.id })
    }

    private val tree = listOf(
        AlbumEntity("f1", "Trips", "folder", null, 0, null, 0),
        AlbumEntity("f2", "2026", "folder", "f1", 0, null, 1),
        AlbumEntity("a1", "Synthetic coast", "album", "f2", 12, null, 2),
        AlbumEntity("a2", "Synthetic hills", "album", "f1", 5, null, 3),
        AlbumEntity("a3", "Loose", "album", null, 2, null, 4),
        AlbumEntity("a4", "Orphan", "album", "gone", 1, null, 5),
        AlbumEntity("s1", "Videos", "smart", null, 7, null, 6, "videos"),
    )

    @Test
    fun folders_showAppleHierarchy_orphansAtTopLevel() {
        val top = groupAlbums(tree)
        assertEquals(listOf(AlbumSection.SMART, AlbumSection.ALBUMS, AlbumSection.FOLDERS), top.map { it.first })
        assertEquals(listOf("a3", "a4"), top[1].second.map { it.id })
        assertEquals(listOf("f1"), top[2].second.map { it.id })
        assertEquals("folders first", listOf("f2", "a2"), AlbumTree.folderContents(tree, "f1").map { it.id })
        assertEquals(listOf("a1"), AlbumTree.folderContents(tree, "f2").map { it.id })
        assertEquals(2, AlbumTree.childCount(tree, "f1"))
        assertEquals(listOf("Trips", "2026"), AlbumTree.path(tree, "f2").map { it.title })
    }

    @Test
    fun folderCycles_areSafe() {
        val cyclic = listOf(
            AlbumEntity("x", "X", "folder", "y", 0, null, 0),
            AlbumEntity("y", "Y", "folder", "x", 0, null, 1),
        )
        assertEquals(listOf("X", "Y").toSet(), AlbumTree.path(cyclic, "y").map { it.title }.toSet())
        assertEquals("self-parent shown at top level", listOf("s"), AlbumTree.children(listOf(AlbumEntity("s", "S", "folder", "s", 0, null, 0)), null).map { it.id })
    }

    @Test
    fun smartAlbumIcons_coverEveryDocumentedType() {
        val types = listOf(
            "favorites", "recently_added", "videos", "selfies", "live_photos", "portrait", "panoramas", "timelapses", "slomo",
            "bursts", "screenshots", "screen_recordings", "animated", "long_exposures", "raw", "cinematic", "spatial",
            "unable_to_upload",
        )
        val generic = smartIcon("generic")
        assertTrue(types.all { smartIcon(it) != generic })
    }

    @Test
    fun dragSelection_addsTheRangeBetweenAnchorAndFinger_inBothDirections() {
        val ids = listOf("a", "b", "c", "d", "e")
        assertEquals(setOf("x", "b", "c", "d"), dragSelection(ids, setOf("x"), "b", "d"))
        assertEquals(setOf("b", "c", "d"), dragSelection(ids, emptySet(), "d", "b"))
        assertEquals(setOf("x"), dragSelection(ids, setOf("x"), "gone", "b"))
    }

    @Test
    fun gridSelection_togglesAndPrunesPurgedIds() {
        val s = GridSelection()
        s.toggle("a"); s.toggle("b"); s.toggle("a")
        assertEquals(setOf("b"), s.ids)
        s.add(listOf("c", "d"))
        s.retain(setOf("b", "d"))
        assertEquals(setOf("b", "d"), s.ids)
        s.clear()
        assertTrue(!s.active)
    }

    @Test
    fun gridSelection_purgeRemovesExactlyThePurgedIds_unloadedPagesStaySelected() {
        val s = GridSelection(setOf("a", "b", "c"))
        s.onPurge(app.cloudbridge.android.core.data.visibility.PurgeEvent.Ids(setOf("b", "zz")))
        assertEquals(setOf("a", "c"), s.ids)
        s.onPurge(app.cloudbridge.android.core.data.visibility.PurgeEvent.Ids(setOf("other")))
        assertEquals(setOf("a", "c"), s.ids)
        s.onPurge(app.cloudbridge.android.core.data.visibility.PurgeEvent.All)
        assertTrue(!s.active)
    }

    @Test
    fun playerLabels() {
        assertEquals("0:05", formatPlaybackTime(5_400))
        assertEquals("1:02:03", formatPlaybackTime(3_723_000))
        assertEquals("0.25×", formatSpeed(0.25f))
        assertEquals("1×", formatSpeed(1f))
        assertEquals("1.5×", formatSpeed(1.5f))
    }
}
