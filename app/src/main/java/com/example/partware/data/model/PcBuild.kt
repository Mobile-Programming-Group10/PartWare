package com.example.partware.data.model

import kotlin.math.ceil

/** The parts picked so far: at most one per category. */
data class PcBuild(val parts: Map<PartCategory, Part> = emptyMap()) {
    operator fun get(category: PartCategory): Part? = parts[category]
    fun with(part: Part) = PcBuild(parts + (part.category to part))
    fun without(category: PartCategory) = PcBuild(parts - category)
    val isEmpty: Boolean get() = parts.isEmpty()
}

enum class Severity { PROBLEM, WARNING }

/** One thing that doesn't fit, e.g. "The RAM is DDR5, but the motherboard takes DDR4." */
data class CompatibilityIssue(val severity: Severity, val message: String)

/** Compares the picked parts' specifications and lists everything that won't work together. */
object CompatibilityChecker {

    fun check(build: PcBuild): List<CompatibilityIssue> {
        val issues = mutableListOf<CompatibilityIssue>()
        fun problem(message: String) { issues += CompatibilityIssue(Severity.PROBLEM, message) }
        fun warning(message: String) { issues += CompatibilityIssue(Severity.WARNING, message) }

        val cpu = build[PartCategory.CPU]
        val board = build[PartCategory.MOTHERBOARD]
        val ram = build[PartCategory.RAM]
        val gpu = build[PartCategory.GPU]
        val psu = build[PartCategory.PSU]
        val case = build[PartCategory.CASE]
        val cooler = build[PartCategory.CPU_COOLER]

        // 1. The CPU socket must match the motherboard socket.
        if (cpu != null && board != null) {
            val cpuSockets = sockets(cpu.spec("Socket"))
            val boardSockets = sockets(board.spec("Socket"))
            if (cpuSockets.isNotEmpty() && boardSockets.isNotEmpty() && cpuSockets.none { it in boardSockets }) {
                problem("The CPU uses socket ${cpu.spec("Socket")}, but the motherboard is socket ${board.spec("Socket")}.")
            }
        }

        // 2. The cooler must support the CPU's socket.
        val socketText = cpu?.spec("Socket") ?: board?.spec("Socket")
        if (cooler != null && socketText != null) {
            val supported = sockets(cooler.spec("Supported Sockets"))
            if (supported.isNotEmpty() && sockets(socketText).none { it in supported }) {
                problem("The CPU cooler doesn't support socket $socketText.")
            }
        }

        // 3. RAM generation (DDR4, DDR5…) and stick count must suit the motherboard.
        if (ram != null && board != null) {
            val ramType = ddr(ram.spec("Ram Type"))
            val boardType = ddr(board.spec("Memory Type"))
            if (ramType != null && boardType != null && ramType != boardType) {
                problem("The RAM is $ramType, but the motherboard takes $boardType.")
            }
            val sticks = number(ram.spec("Sticks"))
            val slots = number(board.spec("RAM Slots"))
            if (sticks != null && slots != null && sticks > slots) {
                problem("The RAM kit has ${sticks.toInt()} sticks, but the motherboard only has ${slots.toInt()} slots.")
            }
        }

        // 4. The motherboard must fit in the case.
        if (board != null && case != null) {
            val size = formFactor(board.spec("Form Factor"))
            val supported = case.spec("Motherboard Support")?.split(",")?.mapNotNull { formFactor(it) }.orEmpty()
            if (size != null && supported.isNotEmpty() && size !in supported) {
                problem("The case doesn't fit a ${board.spec("Form Factor")} motherboard.")
            }
        }

        // 5. The graphics card must not be longer than the case allows.
        if (gpu != null && case != null) {
            val length = number(gpu.spec("Length"))
            val maxLength = number(case.spec("Max GPU Length"))
            if (length != null && maxLength != null && length > maxLength) {
                problem("The graphics card is ${length.toInt()} mm long, but the case fits up to ${maxLength.toInt()} mm.")
            }
        }

        // 6. An air cooler must not be taller than the case allows.
        if (cooler != null && case != null && cooler.spec("Type") == "Air") {
            val height = number(cooler.spec("Height"))
            val maxHeight = number(case.spec("Max CPU Cooler Height"))
            if (height != null && maxHeight != null && height > maxHeight) {
                problem("The CPU cooler is ${height.toInt()} mm tall, but the case fits up to ${maxHeight.toInt()} mm.")
            }
        }

        // 7. A full-size (ATX) power supply needs a case that takes ATX.
        if (psu != null && case != null) {
            val psuSize = psu.spec("Form Factor")?.uppercase()
            val supported = case.spec("PSU Support")?.uppercase()?.split(",")?.map { it.trim() }.orEmpty()
            if (psuSize == "ATX" && supported.isNotEmpty() && "ATX" !in supported) {
                problem("The case only takes ${case.spec("PSU Support")} power supplies, not ATX.")
            }
        }

        // 8. The power supply should have enough watts.
        val needed = recommendedWattage(build)
        val watts = number(psu?.spec("Wattage"))
        if (needed != null && watts != null && watts < needed) {
            warning("The power supply is ${watts.toInt()} W; about $needed W is recommended for this CPU and graphics card.")
        }

        return issues
    }

    /** CPU + graphics card power, plus ~75 W for everything else, plus 30% headroom, rounded up to 50 W. */
    fun recommendedWattage(build: PcBuild): Int? {
        val cpuWatts = number(build[PartCategory.CPU]?.spec("TDP")) ?: 0.0
        val gpuWatts = number(build[PartCategory.GPU]?.spec("TDP")) ?: 0.0
        if (cpuWatts == 0.0 && gpuWatts == 0.0) return null
        val total = (cpuWatts + gpuWatts + 75) * 1.3
        return (ceil(total / 50) * 50).toInt()
    }

    private fun Part.spec(label: String): String? =
        specifications.firstOrNull { it.label.equals(label, ignoreCase = true) }
            ?.value?.trim()?.takeIf { it.isNotEmpty() }

    /** "266.7 mm" → 266.7, "750 W" → 750.0 */
    private fun number(text: String?): Double? =
        text?.let { Regex("""\d+(\.\d+)?""").find(it)?.value?.toDoubleOrNull() }

    /** "DDR4-3200" → "DDR4" */
    private fun ddr(text: String?): String? =
        text?.let { Regex("""DDR\d""", RegexOption.IGNORE_CASE).find(it)?.value?.uppercase() }

    /** "FM2, FM2+" → {FM2, FM2+}, with different spellings of the same socket made equal. */
    private fun sockets(text: String?): Set<String> =
        text?.split(",")
            ?.map { raw ->
                when (val key = raw.trim().uppercase().removePrefix("LGA").replace(" ", "")) {
                    "2011-3", "2011-V3" -> "2011V3"
                    "STRX4" -> "TRX40"
                    "SWRX80" -> "SWRX8"
                    "SP3" -> "TR4"
                    else -> key
                }
            }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()

    /** "Micro-ATX" → "MICROATX"; rare sizes (CEB, XL-ATX…) return null and are skipped, not guessed. */
    private fun formFactor(text: String?): String? =
        when (text?.trim()?.uppercase()?.replace("-", "")?.replace(" ", "")) {
            "ATX" -> "ATX"
            "MICROATX", "MATX" -> "MICROATX"
            "MINIITX", "ITX" -> "MINIITX"
            "EATX" -> "EATX"
            else -> null
        }
}