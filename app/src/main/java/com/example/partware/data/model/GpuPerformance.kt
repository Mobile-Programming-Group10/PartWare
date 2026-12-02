package com.example.partware.data.model

/** GPU-only labels: these must never be interpreted as CPU Blender benchmark scores. */
object GpuPerformance {
    const val SCORE = "GPU Performance Index"
    const val MODEL = "GPU Performance Model"
    const val METRIC = "GPU Performance Metric"
    const val SOURCE = "GPU Performance Source"
    const val URL = "GPU Performance URL"
    const val LICENSE = "GPU Performance License"
    const val MINIMUM = "GPU Minimum Performance Index"
    val labels = setOf(SCORE, MODEL, METRIC, SOURCE, URL, LICENSE, MINIMUM)
}

/** Returns only finite, positive GPU index values; missing or invalid scores stay unverified. */
fun Part.gpuIndex(label: String): Double? = specifications
    .firstOrNull { it.label == label }?.value?.toDoubleOrNull()
    ?.takeIf { it.isFinite() && it > 0 }
