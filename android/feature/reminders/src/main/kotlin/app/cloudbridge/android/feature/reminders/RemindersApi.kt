// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.reminders

import app.cloudbridge.android.core.modulekit.ModuleBaseApi
import app.cloudbridge.android.core.modulekit.ModuleBaseClient
import app.cloudbridge.android.core.modulekit.ModuleHttp
import app.cloudbridge.android.core.modulekit.ModuleInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// docs/modules/APPLE_MODULES.md §5.2 (device routes, read-only).

@Serializable
data class ReminderListDto(
    val id: String,
    val title: String,
    val color: String? = null,
    val source: String? = null,
    @SerialName("open_count") val openCount: Long = 0,
    @SerialName("completed_count") val completedCount: Long = 0,
)

@Serializable
data class ReminderDto(
    val id: String,
    @SerialName("list_id") val listId: String,
    val title: String,
    val notes: String? = null,
    val url: String? = null,
    @SerialName("due_at") val dueAt: String? = null,
    @SerialName("due_all_day") val dueAllDay: Boolean = false,
    @SerialName("start_at") val startAt: String? = null,
    val priority: Int = 0,
    val completed: Boolean = false,
    @SerialName("completed_at") val completedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("modified_at") val modifiedAt: String? = null,
    val recurring: Boolean = false,
)

@Serializable
data class ReminderListsResponse(val lists: List<ReminderListDto> = emptyList())

@Serializable
data class ReminderPage(val items: List<ReminderDto> = emptyList(), @SerialName("next_cursor") val nextCursor: String? = null)

enum class ReminderStatus(val wire: String) { OPEN("open"), COMPLETED("completed"), ALL("all") }

interface RemindersApi : ModuleBaseApi {
    suspend fun lists(): ReminderListsResponse

    /** [listId] null = every list. */
    suspend fun items(listId: String?, status: ReminderStatus, cursor: String?, limit: Int = PAGE_SIZE): ReminderPage

    companion object {
        const val PAGE_SIZE = 200
        const val MAX_LIMIT = 500
    }
}

val RemindersModule = ModuleInfo(id = "reminders", title = "Reminders", macPrivacyPane = "Reminders")

class RemindersClient(httpProvider: () -> ModuleHttp?) : ModuleBaseClient(RemindersModule.id, httpProvider), RemindersApi {
    override suspend fun lists(): ReminderListsResponse =
        http().let { it.get(it.url(module, "lists"), ReminderListsResponse.serializer()) }

    override suspend fun items(listId: String?, status: ReminderStatus, cursor: String?, limit: Int): ReminderPage = http().let {
        it.get(
            it.url(
                module, "items",
                query = mapOf(
                    "list_id" to listId,
                    "status" to status.wire,
                    "cursor" to cursor,
                    "limit" to limit.coerceIn(1, RemindersApi.MAX_LIMIT).toString(),
                ),
            ),
            ReminderPage.serializer(),
        )
    }
}
