package com.example.partware.ui.parts

import com.example.partware.data.model.Benchmark
import com.example.partware.data.model.Part
import com.example.partware.data.model.PartCategory
import com.example.partware.data.model.PartSpecification
import com.example.partware.data.repository.PartsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Benchmark sorting in category lists and the points-per-$100 value calculation. */
class PartsSortTest {
    private fun cpu(id: String, score: String?) = Part(
        id, "AMD", "CPU $id", PartCategory.CPU, null, -1,
        listOfNotNull(score?.let { PartSpecification(Benchmark.SCORE_LABEL, it) })
    )

    private val slow = cpu("slow", "50.0")
    private val unscored = cpu("unscored", null)
    private val fast = cpu("fast", "300.5")
    private val ram = Part("ram", "Demo", "DDR5 kit", PartCategory.RAM, 9900, 10)
    private val repository = object : PartsRepository {
        override fun getParts() = listOf(slow, unscored, fast, ram)
    }

    /** Highest score first, unscored CPUs last; Default restores the catalog order. */
    @Test
    fun benchmarkSortOrdersByScoreWithUnscoredLast() {
        val viewModel = PartsViewModel(repository)
        viewModel.openCategory(PartCategory.CPU)
        assertEquals(listOf(slow, unscored, fast), viewModel.uiState.value.parts)

        viewModel.onSortChange(PartSort.BENCHMARK)
        assertEquals(listOf(fast, slow, unscored), viewModel.uiState.value.parts)
        assertEquals(0, viewModel.uiState.value.page)

        viewModel.onSortChange(PartSort.DEFAULT)
        assertEquals(listOf(slow, unscored, fast), viewModel.uiState.value.parts)
    }

    /** Searching keeps the chosen order. */
    @Test
    fun searchKeepsBenchmarkSort() {
        val viewModel = PartsViewModel(repository)
        viewModel.openCategory(PartCategory.CPU)
        viewModel.onSortChange(PartSort.BENCHMARK)
        viewModel.onQueryChange("CPU")
        assertEquals(listOf(fast, slow, unscored), viewModel.uiState.value.parts)
    }

    /** The sort menu only appears where there is something to sort by. */
    @Test
    fun sortOptionsOnlyForCategoriesWithScores() {
        val viewModel = PartsViewModel(repository)
        viewModel.openCategory(PartCategory.CPU)
        assertEquals(PartSort.entries, viewModel.uiState.value.sortOptions)
        viewModel.goBack()
        viewModel.openCategory(PartCategory.RAM)
        assertTrue(viewModel.uiState.value.sortOptions.isEmpty())
    }

    /** 151.2 points at $158.86 is about 95.2 points per $100; no price means no value. */
    @Test
    fun pointsPer100Dollars() {
        assertEquals(95.18, Benchmark.pointsPer100Dollars(151.2, 15886)!!, 0.01)
        assertNull(Benchmark.pointsPer100Dollars(151.2, null))
        assertNull(Benchmark.pointsPer100Dollars(151.2, 0))
    }
}
