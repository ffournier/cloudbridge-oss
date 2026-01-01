// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.calendar

import app.cloudbridge.android.core.modulekit.ModuleBaseApi
import app.cloudbridge.android.core.modulekit.ModuleBaseClient
import app.cloudbridge.android.core.modulekit.ModuleHttp
import app.cloudbridge.android.core.modulekit.ModuleInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

// docs/modules/APPLE_MODULES.md §5.1 (device routes, read-only). Ids are opaque 32-char hex hashes made on the Mac.

@Serializable
data class CalendarDto(
    val id: String,
    val title: String,
    val color: String? = null,
    val source: String? = null,
    val type: String = "other",
    val writable: Boolean = false,
    @SerialName("event_count") val eventCount: Long = 0,
)

@Serializable
data class EventDto(
    val id: String,
    @SerialName("calendar_id") val calendarId: String,
    val title: String,
    val location: String? = null,
    val notes: String? = null,
    val url: String? = null,
    @SerialName("start_at") val startAt: String,
    @SerialName("end_at") val endAt: String,
    @SerialName("all_day") val allDay: Boolean = false,
    val timezone: String? = null,
    val recurring: Boolean = false,
    val status: String = "none",
    val availability: String = "not_supported",
    val organizer: String? = null,
    @SerialName("attendee_count") val attendeeCount: Int = 0,
)

@Serializable
data class CalendarsResponse(val calendars: List<CalendarDto> = emptyList())

@Serializable
data class EventsResponse(val events: List<EventDto> = emptyList(), val truncated: Boolean = false)

interface CalendarApi : ModuleBaseApi {
    suspend fun calendars(): CalendarsResponse

    /** Events overlapping `[from, to)`; the hub allows at most 400 days. */
    suspend fun events(from: Instant, to: Instant, calendarId: String? = null, limit: Int = DEFAULT_LIMIT): EventsResponse

    companion object {
        const val DEFAULT_LIMIT = 2000
        const val MAX_LIMIT = 5000
    }
}

val CalendarModule = ModuleInfo(id = "calendar", title = "Calendar", macPrivacyPane = "Calendars")

class CalendarClient(httpProvider: () -> ModuleHttp?) : ModuleBaseClient(CalendarModule.id, httpProvider), CalendarApi {
    override suspend fun calendars(): CalendarsResponse =
        http().let { it.get(it.url(module, "calendars"), CalendarsResponse.serializer()) }

    override suspend fun events(from: Instant, to: Instant, calendarId: String?, limit: Int): EventsResponse = http().let {
        it.get(
            it.url(
                module, "events",
                query = mapOf(
                    "from" to from.toString(),
                    "to" to to.toString(),
                    "calendar_id" to calendarId,
                    "limit" to limit.coerceIn(1, CalendarApi.MAX_LIMIT).toString(),
                ),
            ),
            EventsResponse.serializer(),
        )
    }
}
