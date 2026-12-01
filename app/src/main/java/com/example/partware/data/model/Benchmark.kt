package com.example.partware.data.model

/**
 * CPU benchmark scores added to the catalog by tools/import_cpu_benchmarks.py.
 *
 * The score is Blender Open Data's Benchmark Score: how fast the CPU renders 3D scenes using all
 * its cores (higher is better). Blender publishes these results as public domain data.
 */
object Benchmark {
    const val SCORE_LABEL = "Benchmark Score"
    const val RESULTS_LABEL = "Benchmark Results"
    const val SOURCE = "Blender Open Data"

    /** Shown in the Performance card instead of the plain specification list. */
    val LABELS = setOf(SCORE_LABEL, RESULTS_LABEL)

    /** Score per $100 of price: 151.2 points at $158.86 -> 95.2. Null without a usable price. */
    fun pointsPer100Dollars(score: Double, priceCents: Long?): Double? =
        if (priceCents == null || priceCents <= 0) null else score / (priceCents / 10_000.0)
}

/** The part's benchmark score, or null when it has none (non-CPUs, CPUs missing from the data). */
val Part.benchmarkScore: Double?
    get() = specifications.firstOrNull { it.label == Benchmark.SCORE_LABEL }?.value?.toDoubleOrNull()

/** How many benchmark runs the score is the median of. */
val Part.benchmarkResults: Int?
    get() = specifications.firstOrNull { it.label == Benchmark.RESULTS_LABEL }?.value?.toIntOrNull()
