// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.contacts

import app.cloudbridge.android.core.modulekit.ModuleConnectorState
import app.cloudbridge.android.core.modulekit.ModuleGate
import app.cloudbridge.android.core.modulekit.ModuleStateDto
import app.cloudbridge.android.core.modulekit.RefreshOutcome
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.HubJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** Synthetic people only (no real names, numbers or addresses). */
@OptIn(ExperimentalCoroutinesApi::class)
class ContactsTest {
    private fun c(id: String, name: String, section: String, given: String? = null, family: String? = null,
                  org: String? = null, phone: String? = null, email: String? = null, kind: String = "person") =
        ContactSummary(id, name, given, family, org, kind, section, phone, email)

    @Test
    fun decodesTheContract() {
        val d = HubJson.decodeFromString(
            ContactDetail.serializer(),
            """{"id":"x1","kind":"person","given_name":"Test","middle_name":null,"family_name":"Person","nickname":null,
               "organization":"Example Org","department":null,"job_title":"Tester","display_name":"Test Person","section":"P",
               "phones":[{"label":"mobile","value":"+39 000 000 0000"}],"emails":[{"label":"work","value":"test@example.invalid"}],
               "addresses":[{"label":"home","street":"1 Example Street","city":"Sampletown","region":null,"postal_code":"00000","country":"Nowhere"}],
               "urls":[],"birthday":"--04-01","group_ids":["g1"]}""",
        )
        assertEquals("Test Person", d.displayName)
        assertEquals("mobile", d.phones.single().label)
        assertEquals("00000", d.addresses.single().postalCode)
        assertEquals(listOf("g1"), d.groupIds)
        val page = HubJson.decodeFromString(ContactPage.serializer(),
            """{"items":[{"id":"x1","display_name":"Test Person","given_name":"Test","family_name":"Person","organization":null,
               "kind":"person","section":"P","primary_phone":"+39 000","primary_email":null}],"next_cursor":null}""")
        assertNull(page.nextCursor)
        assertEquals("P", page.items.single().section)
    }

    @Test
    fun sectionizeKeepsHubOrderAndNormalizes() {
        val items = listOf(c("1", "Alpha One", "A"), c("2", "Alpha Two", "a"), c("3", "Émile", "É"), c("4", "Beta", "B"),
            c("5", "123 Corp", "#"), c("6", "Zed", "Z"))
        val sections = ContactsLogic.sectionize(items)
        assertEquals(listOf("A", "E", "B", "#", "Z"), sections.map { it.letter })
        assertEquals(2, sections.first().items.size)
        assertEquals("#", ContactsLogic.normalizeSection("7"))
        assertEquals("#", ContactsLogic.normalizeSection(""))
        assertEquals("#", ContactsLogic.normalizeSection(null))
    }

    @Test
    fun localSearchMatchesNamesAccentsOrgEmailAndPhoneDigits() {
        val a = c("1", "Élodie Sample", "S", "Élodie", "Sample", org = "Acme Test", phone = "+39 012 345 6789", email = "elodie@example.invalid")
        assertTrue(ContactsLogic.matches(a, "elodie"))
        assertTrue(ContactsLogic.matches(a, "ELO sam"))
        assertTrue(ContactsLogic.matches(a, "acme"))
        assertTrue(ContactsLogic.matches(a, "example.invalid"))
        assertTrue(ContactsLogic.matches(a, "345 67"))
        assertTrue(ContactsLogic.matches(a, ""))
        assertFalse(ContactsLogic.matches(a, "999"))
        assertFalse(ContactsLogic.matches(a, "bob"))
        assertEquals(listOf("1"), ContactsLogic.filter(listOf(a, c("2", "Other", "O")), "élo").map { it.id })
    }

    @Test
    fun initialsAndBirthdays() {
        assertEquals("TP", ContactsLogic.initials(c("1", "Test Person", "P", "Test", "Person")))
        assertEquals("EO", ContactsLogic.initials(c("2", "Example Org", "E", kind = "organization")))
        assertEquals("#", ContactsLogic.initials(null, null, ""))
        assertEquals("1 April", ContactsLogic.birthdayText("--04-01", Locale.UK))
        assertTrue(ContactsLogic.birthdayText("1990-04-01", Locale.UK)!!.contains("1990"))
        assertNull(ContactsLogic.birthdayText("someday"))
    }

    @Test
    fun dialAndMailUrisAreSafe() {
        assertEquals("tel:+390123456789", ContactsLogic.telUri("+39 (012) 345-6789"))
        assertEquals("tel:*31%2312", ContactsLogic.telUri("*31#12"))
        assertNull(ContactsLogic.telUri("ext."))
        assertEquals("mailto:test@example.invalid", ContactsLogic.mailtoUri(" test@example.invalid "))
        assertNull(ContactsLogic.mailtoUri("not an address"))
        assertNull(ContactsLogic.mailtoUri("a@b?subject=x"))
        assertNull(ContactsLogic.mailtoUri("@x"))
    }

    @Test
    fun addressLines() {
        assertEquals("1 Example Street\n00000 Sampletown\nNowhere",
            ContactsLogic.addressLines(PostalAddress("home", "1 Example Street", "Sampletown", null, "00000", "Nowhere")))
    }

    // ---- ViewModel ----

    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private inner class FakeApi : ContactsApi {
        var state = ModuleStateDto("contacts", true, ModuleConnectorState(true, true, true, null), "2026-11-27T09:00:00Z")
        val queries = mutableListOf<Triple<String?, String?, String?>>()
        val all = listOf(c("1", "Alpha Test", "A", "Alpha", "Test"), c("2", "Beta Sample", "B", "Beta", "Sample"),
            c("3", "Gamma Example", "G", "Gamma", "Example"))
        override suspend fun state() = state
        override suspend fun refresh() = RefreshOutcome.Started
        override suspend fun groups() = ContactGroupsResponse(listOf(ContactGroupDto("g1", "Team", 1)))
        override suspend fun contacts(query: String?, groupId: String?, cursor: String?, limit: Int): ContactPage {
            queries += Triple(query, groupId, cursor)
            var items = if (query == null) all else ContactsLogic.filter(all, query)
            if (groupId == "g1") items = items.take(1)
            return if (cursor == null && query == null && groupId == null) ContactPage(items.take(2), "k2")
            else if (cursor == "k2") ContactPage(items.drop(2)) else ContactPage(items)
        }
        override suspend fun contact(id: String): ContactDetail {
            if (id == "gone") throw HubHttpException(404, "not_found", "not found", null)
            return ContactDetail(id = id, displayName = all.first { it.id == id }.displayName, groupIds = listOf("g1"))
        }
    }

    @Test
    fun listsPagesAndSections() = runTest(dispatcher) {
        val api = FakeApi()
        val vm = ContactsViewModel(api, searchDebounceMs = 300, refreshPollsMs = listOf(10L))
        advanceUntilIdle()
        assertTrue(vm.gate.value is ModuleGate.Ready)
        assertEquals(listOf("A", "B"), vm.state.value.sections.map { it.letter })
        vm.loadMore()
        advanceUntilIdle()
        assertEquals(listOf("1", "2", "3"), vm.state.value.items.map { it.id })
        assertNull(vm.state.value.nextCursor)
    }

    @Test
    fun searchFiltersLocallyAtOnceThenAsksTheHubAfterTheDebounce() = runTest(dispatcher) {
        val api = FakeApi()
        val vm = ContactsViewModel(api, searchDebounceMs = 300)
        advanceUntilIdle()
        val before = api.queries.size
        vm.setQuery("bet")
        runCurrent()
        assertEquals(listOf("2"), vm.state.value.visible.map { it.id }) // instant, from loaded items
        assertEquals(before, api.queries.size)
        vm.setQuery("beta")
        advanceTimeBy(200)
        assertEquals(before, api.queries.size) // still debouncing
        advanceUntilIdle()
        assertEquals("beta", api.queries.last().first)
        assertEquals("beta", vm.state.value.loadedQuery)
        assertEquals(listOf("2"), vm.state.value.visible.map { it.id })
    }

    @Test
    fun groupFilter() = runTest(dispatcher) {
        val api = FakeApi()
        val vm = ContactsViewModel(api)
        advanceUntilIdle()
        vm.setGroup("g1")
        advanceUntilIdle()
        assertEquals("g1", api.queries.last().second)
        assertEquals(listOf("1"), vm.state.value.items.map { it.id })
        assertEquals("Team", vm.state.value.group("g1")?.name)
    }

    @Test
    fun detailLoadsAndMissingContactIsExplained() = runTest(dispatcher) {
        val vm = ContactsViewModel(FakeApi())
        advanceUntilIdle()
        vm.open("2")
        advanceUntilIdle()
        assertEquals("Beta Sample", vm.state.value.detail?.displayName)
        assertFalse(vm.state.value.detailLoading)
        vm.open("gone")
        advanceUntilIdle()
        assertNull(vm.state.value.detail)
        assertTrue(vm.state.value.detailMissing)
        vm.open(null)
        assertNull(vm.state.value.openContactId)
    }

    @Test
    fun disabledOnHub() = runTest(dispatcher) {
        val api = FakeApi().apply { state = state.copy(enabled = false) }
        val vm = ContactsViewModel(api)
        advanceUntilIdle()
        assertEquals(ModuleGate.DisabledOnHub, vm.gate.value)
        assertTrue(vm.state.value.items.isEmpty())
        assertTrue(api.queries.isEmpty())
    }
}
