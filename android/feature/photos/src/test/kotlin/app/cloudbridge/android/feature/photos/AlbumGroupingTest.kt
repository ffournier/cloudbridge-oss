// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import app.cloudbridge.android.core.data.db.AlbumEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumGroupingTest {
    private fun album(id: String, kind: String, count: Long = 3, pos: Int = 0) =
        AlbumEntity(id, "T$id", kind, null, count, null, pos)

    @Test
    fun smartAlbumsFirst_unknownKindsAsAlbums_emptySmartHidden() {
        val groups = groupAlbums(
            listOf(
                album("u1", "album"),
                album("s1", "smart"),
                album("s0", "smart", count = 0),
                album("sh", "shared"),
                album("f", "folder"),
                album("x", "memories-v9"),
                album("s2", "smart"),
            ),
        )
        assertEquals(
            listOf(AlbumSection.SMART, AlbumSection.ALBUMS, AlbumSection.SHARED, AlbumSection.FOLDERS),
            groups.map { it.first },
        )
        assertEquals(listOf("s1", "s2"), groups[0].second.map { it.id })
        assertEquals(listOf("u1", "x"), groups[1].second.map { it.id })
    }
}
