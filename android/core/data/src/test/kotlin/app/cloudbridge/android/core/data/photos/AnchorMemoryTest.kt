// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import app.cloudbridge.android.core.data.db.AssetEntity
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Review M1 (0.4.1): a new Pager must not be seeded by photos of the list the grid showed before it. */
class AnchorMemoryTest {
    private val photo = AssetEntity(
        id = "a1", createdAt = "2026-01-01T00:00:00Z", createdAtMs = 1L, mediaType = "image", subtypes = "",
        width = 1, height = 1, durationS = null, favorite = false, hasThumb = true, originalCached = false,
    )

    @Test
    fun visibleReportsBeforeTheFirstLoadAreIgnored() {
        val memory = KeyedRefreshPagingSource.AnchorMemory()
        memory.visible = photo
        assertNull(memory.visible)
    }

    @Test
    fun visibleReportsAfterTheFirstLoadAreKept() {
        val memory = KeyedRefreshPagingSource.AnchorMemory()
        memory.firstLoadDone = true
        memory.visible = photo
        assertSame(photo, memory.visible)
    }
}
