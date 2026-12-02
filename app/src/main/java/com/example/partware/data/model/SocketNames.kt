package com.example.partware.data.model

import java.util.Locale

/** Shared socket names for catalog eligibility, filter choices and build checks.
 * Normalizing spelling does not establish chipset, BIOS or mounting-kit compatibility.
 */
object SocketNames {
    /** Canonicalizes one label without merging different socket generations. */
    fun normalize(value: String?): String {
        val cleaned = value.orEmpty().trim().uppercase(Locale.ROOT)
            .replace(Regex("^SOCKET\\s+"), "")
            .replace(Regex("^(?:FC[- ]?)?LGA[\\s-]*"), "")
            .replace(Regex("\\s+"), "")
        return when (cleaned) {
            "", "N/A", "NA", "UNKNOWN", "NONE", "NOTSPECIFIED", "-" -> ""
            "2011-3", "2011-V3" -> "2011V3"
            "STR4" -> "TR4"
            // Historical source-data aliases; these are not general chipset/socket equivalences.
            "TRX40" -> "STRX4"
            "SWRX80" -> "SWRX8"
            // SP3 stays SP3: it must not silently match a Threadripper TR4 record.
            else -> cleaned
        }
    }

    /** Reads explicit multi-socket lists, preserving AM3+, FM2+ and version suffixes. */
    fun parse(value: String?): Set<String> {
        if (normalize(value).isEmpty()) return emptySet()
        return value.orEmpty()
            .replace(Regex("""\bN\s*/\s*A\b""", RegexOption.IGNORE_CASE), "")
            .split(',', ';', '/')
            .map(::normalize)
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /** Uses a consistent visible label for equivalent socket choices in dropdowns. */
    fun display(value: String?): String = parse(value).sorted().joinToString(", ") { socket ->
        when {
            socket == "2011V3" -> "LGA2011-v3"
            socket.matches(Regex("\\d{4,5}")) -> "LGA$socket"
            socket == "STRX4" -> "sTRX4"
            socket == "SWRX8" -> "sWRX8"
            socket == "STR5" -> "sTR5"
            else -> socket
        }
    }
}
