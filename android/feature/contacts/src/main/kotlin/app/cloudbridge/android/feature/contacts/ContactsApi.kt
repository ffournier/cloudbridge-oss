// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.contacts

import app.cloudbridge.android.core.modulekit.ModuleBaseApi
import app.cloudbridge.android.core.modulekit.ModuleBaseClient
import app.cloudbridge.android.core.modulekit.ModuleHttp
import app.cloudbridge.android.core.modulekit.ModuleInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// docs/modules/APPLE_MODULES.md §5.3 (device routes, read-only). No contact photos in v1.

@Serializable
data class ContactSummary(
    val id: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("given_name") val givenName: String? = null,
    @SerialName("family_name") val familyName: String? = null,
    val organization: String? = null,
    val kind: String = "person",
    val section: String = "#",
    @SerialName("primary_phone") val primaryPhone: String? = null,
    @SerialName("primary_email") val primaryEmail: String? = null,
)

@Serializable
data class LabeledValue(val label: String? = null, val value: String)

@Serializable
data class PostalAddress(
    val label: String? = null,
    val street: String? = null,
    val city: String? = null,
    val region: String? = null,
    @SerialName("postal_code") val postalCode: String? = null,
    val country: String? = null,
)

@Serializable
data class ContactDetail(
    val id: String,
    val kind: String = "person",
    @SerialName("given_name") val givenName: String? = null,
    @SerialName("middle_name") val middleName: String? = null,
    @SerialName("family_name") val familyName: String? = null,
    val nickname: String? = null,
    val organization: String? = null,
    val department: String? = null,
    @SerialName("job_title") val jobTitle: String? = null,
    @SerialName("display_name") val displayName: String,
    val section: String = "#",
    val phones: List<LabeledValue> = emptyList(),
    val emails: List<LabeledValue> = emptyList(),
    val addresses: List<PostalAddress> = emptyList(),
    val urls: List<LabeledValue> = emptyList(),
    val birthday: String? = null,
    @SerialName("group_ids") val groupIds: List<String> = emptyList(),
)

@Serializable
data class ContactGroupDto(val id: String, val name: String, @SerialName("member_count") val memberCount: Long = 0)

@Serializable
data class ContactPage(val items: List<ContactSummary> = emptyList(), @SerialName("next_cursor") val nextCursor: String? = null)

@Serializable
data class ContactGroupsResponse(val groups: List<ContactGroupDto> = emptyList())

interface ContactsApi : ModuleBaseApi {
    suspend fun contacts(query: String?, groupId: String?, cursor: String?, limit: Int = PAGE_SIZE): ContactPage
    suspend fun contact(id: String): ContactDetail
    suspend fun groups(): ContactGroupsResponse

    companion object {
        const val PAGE_SIZE = 200
        const val MAX_QUERY = 100
    }
}

val ContactsModule = ModuleInfo(id = "contacts", title = "Contacts", macPrivacyPane = "Contacts")

class ContactsClient(httpProvider: () -> ModuleHttp?) : ModuleBaseClient(ContactsModule.id, httpProvider), ContactsApi {
    override suspend fun contacts(query: String?, groupId: String?, cursor: String?, limit: Int): ContactPage = http().let {
        it.get(
            it.url(
                module, "contacts",
                query = mapOf(
                    "q" to query?.trim()?.take(ContactsApi.MAX_QUERY)?.takeIf { q -> q.isNotEmpty() },
                    "group_id" to groupId,
                    "cursor" to cursor,
                    "limit" to limit.coerceIn(1, 500).toString(),
                ),
            ),
            ContactPage.serializer(),
        )
    }

    override suspend fun contact(id: String): ContactDetail =
        http().let { it.get(it.url(module, "contacts", id), ContactDetail.serializer()) }

    override suspend fun groups(): ContactGroupsResponse =
        http().let { it.get(it.url(module, "groups"), ContactGroupsResponse.serializer()) }
}
