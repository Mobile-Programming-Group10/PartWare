package com.example.partware.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression coverage for shared socket spelling and actual build-check behavior. */
class SocketNamesTest {
    @Test
    fun intelSpellingsAndCatalogAliasesHaveOneIdentity() {
        assertEquals("1700", SocketNames.normalize(" Socket LGA 1700 "))
        assertEquals("1700", SocketNames.normalize("FCLGA1700"))
        assertEquals("2011V3", SocketNames.normalize("LGA2011-3"))
        assertEquals("2011V3", SocketNames.normalize("2011-v3"))
        assertEquals("STRX4", SocketNames.normalize("TRX40"))
        assertEquals("SWRX8", SocketNames.normalize("sWRX80"))
        assertEquals("TR4", SocketNames.normalize("sTR4"))
    }

    @Test
    fun differentSocketsAndPlusVariantsStayDifferent() {
        for ((left, right) in listOf("AM4" to "AM5", "SP3" to "TR4",
            "TR4" to "sTRX4", "2011" to "2011-v3", "AM3" to "AM3+")) {
            assertNotEquals(SocketNames.normalize(left), SocketNames.normalize(right))
        }
    }

    @Test
    fun listsHandleDelimitersDuplicatesAndMissingData() {
        assertEquals(setOf("AM4", "AM5", "1700", "FM2+"),
            SocketNames.parse("AM4 / AM5; LGA 1700, 1700, FM2+, N/A"))
        assertTrue(SocketNames.parse(null).isEmpty())
        assertTrue(SocketNames.parse("N/A").isEmpty())
        assertTrue(SocketNames.parse("Unknown").isEmpty())
        assertEquals("LGA1700", SocketNames.display("1700"))
        assertEquals(SocketNames.display("TRX40"), SocketNames.display("sTRX4"))
    }

    /** Equivalent labels must not produce a false motherboard or cooler incompatibility. */
    @Test
    fun buildChecksUseTheSameSocketIdentity() {
        val cpu = part("cpu", PartCategory.CPU, "Socket", "TRX40")
        val board = part("board", PartCategory.MOTHERBOARD, "Socket", "sTRX4")
        val cooler = part("cooler", PartCategory.CPU_COOLER, "Supported Sockets", "AM5 / sTRX4")
        val build = PcBuild(mapOf(cpu.category to cpu, board.category to board, cooler.category to cooler))
        assertTrue(CompatibilityChecker.check(build).isEmpty())

        val otherCpu = part("epyc", PartCategory.CPU, "Socket", "SP3")
        val tr4Cooler = part("tr4", PartCategory.CPU_COOLER, "Supported Sockets", "TR4")
        val mismatch = CompatibilityChecker.check(PcBuild(mapOf(
            otherCpu.category to otherCpu, tr4Cooler.category to tr4Cooler
        )))
        assertFalse(mismatch.isEmpty())
    }

    /** Small fixture with no unrelated dimensions or power requirements. */
    private fun part(id: String, category: PartCategory, label: String, value: String) =
        Part(id, "Example", id, category, null, -1, listOf(PartSpecification(label, value)))
}
