// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.contacts

import java.text.Normalizer
import java.time.LocalDate
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

data class ContactSection(val letter: String, val items: List<ContactSummary>)

object ContactsLogic {
    private val COMBINING = Regex("\\p{Mn}+")

    /** Lower-case, accent-folded text for matching ("Élodie" matches "elodie"). */
    fun fold(text: String): String = COMBINING.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "").lowercase(Locale.ROOT)

    /** `A`–`Z`, otherwise `#` (the hub computes `section` the same way; this guards against odd values). */
    fun normalizeSection(section: String?): String {
        val c = section?.firstOrNull()?.let { fold(it.toString()).uppercase(Locale.ROOT) } ?: return "#"
        return if (c.length == 1 && c[0] in 'A'..'Z') c else "#"
    }

    /** Consecutive runs of the same section, in the hub's order (`sort_name, id`); `#` stays where the hub put it. */
    fun sectionize(items: List<ContactSummary>): List<ContactSection> {
        val out = ArrayList<ContactSection>()
        var letter: String? = null
        var run = ArrayList<ContactSummary>()
        for (c in items) {
            val l = normalizeSection(c.section)
            if (l != letter) {
                letter?.let { out += ContactSection(it, run) }
                letter = l
                run = ArrayList()
            }
            run += c
        }
        letter?.let { out += ContactSection(it, run) }
        return out
    }

    /**
     * Instant filtering of the contacts already on screen while the hub search runs: every word of [query] must match
     * a name, the organization or the email; a query with at least 3 digits also matches phone digits.
     */
    fun matches(c: ContactSummary, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        val digits = q.filter { it.isDigit() }
        if (digits.length >= 3 && q.all { it.isDigit() || it in " +-()." }) {
            return c.primaryPhone?.filter { it.isDigit() }?.contains(digits) == true
        }
        val hay = fold(listOfNotNull(c.displayName, c.givenName, c.familyName, c.organization, c.primaryEmail).joinToString(" "))
        return fold(q).split(' ').filter { it.isNotEmpty() }.all { hay.contains(it) }
    }

    fun filter(items: List<ContactSummary>, query: String): List<ContactSummary> = items.filter { matches(it, query) }

    /** Up to two initials for the avatar. */
    fun initials(c: ContactSummary): String = initials(c.givenName, c.familyName, c.displayName)

    fun initials(given: String?, family: String?, display: String): String {
        val g = given?.trim()?.firstOrNull()
        val f = family?.trim()?.firstOrNull()
        val pair = listOfNotNull(g, f)
        if (pair.isNotEmpty()) return pair.joinToString("").uppercase()
        return display.split(' ').filter { it.isNotBlank() }.take(2).map { it.first() }.joinToString("").uppercase().ifEmpty { "#" }
    }

    /** "1990-04-01" or "--04-01" (no year) → localized text; null when unparseable. */
    fun birthdayText(value: String?, locale: Locale = Locale.getDefault()): String? {
        if (value == null) return null
        return runCatching {
            if (value.startsWith("--")) {
                MonthDay.parse(value).let { DateTimeFormatter.ofPattern("d MMMM", locale).format(it) }
            } else {
                LocalDate.parse(value).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale))
            }
        }.getOrNull()
    }

    /** `tel:` URI for ACTION_DIAL (the dialer opens; nothing is called automatically). Null if no dialable chars. */
    fun telUri(number: String): String? {
        val cleaned = number.filter { it.isDigit() || it in "+*#,;" }
        return if (cleaned.any { it.isDigit() }) "tel:" + cleaned.replace("#", "%23") else null
    }

    /** `mailto:` URI for ACTION_SENDTO (the mail app opens a draft; nothing is sent). Null for an invalid address. */
    fun mailtoUri(address: String): String? {
        val a = address.trim()
        val ok = a.length in 3..254 && a.count { it == '@' } == 1 && a.none { it.isWhitespace() || it in "<>\"?&#" } &&
            !a.startsWith('@') && !a.endsWith('@')
        return if (ok) "mailto:$a" else null
    }

    fun addressLines(a: PostalAddress): String = listOfNotNull(
        a.street?.takeIf { it.isNotBlank() },
        listOfNotNull(a.postalCode, a.city).filter { it.isNotBlank() }.joinToString(" ").takeIf { it.isNotBlank() },
        a.region?.takeIf { it.isNotBlank() },
        a.country?.takeIf { it.isNotBlank() },
    ).joinToString("\n")
}
