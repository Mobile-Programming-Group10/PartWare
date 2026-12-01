package com.example.partware.ui.parts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.ViewModelProvider
import com.example.partware.data.database.PartWareDatabase
import com.example.partware.data.repository.RoomPartsRepository
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.partware.data.model.Part
import com.example.partware.data.model.PartCategory
import com.example.partware.data.repository.PartsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.content.Context
import android.content.SharedPreferences
import com.example.partware.data.repository.FallbackPartsRepository
import com.example.partware.data.repository.FirestorePartsRepository
import com.google.firebase.firestore.FirebaseFirestore
import com.example.partware.data.repository.PartPrice
import com.example.partware.data.repository.PriceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import com.example.partware.BuildConfig
import com.example.partware.data.model.PcBuild
import com.example.partware.data.model.benchmarkScore
import com.example.partware.data.repository.DirectPriceRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** What the details screen shows in the price area. */
sealed interface PriceState {
    data object Idle : PriceState                       // no part open
    data object Loading : PriceState                    // waiting for getPrice
    data class Loaded(val price: PartPrice) : PriceState
    data class Failed(val message: String) : PriceState
}

/** How a category list is ordered. */
enum class PartSort(val label: String) {
    DEFAULT("Default"),
    BENCHMARK("Benchmark score")   // highest first; parts without a score go last
}

/** Parts shown per page in a category list. Each new page costs up to this many price lookups. */
const val PAGE_SIZE = 7

/** Null category means home; a selected part means its details are open. */
data class PartsUiState(
    val selectedCategory: PartCategory? = null,
    val selectedPart: Part? = null,
    val query: String = "",
    // select filter vals
    val filters: Map<String, String> = emptyMap(),
    // dropdown choices
    val filterOptions: Map<String, List<String>> = emptyMap(),
    val parts: List<Part> = emptyList(),
    // list order; sortOptions is empty when the category has nothing to sort by
    val sort: PartSort = PartSort.DEFAULT,
    val sortOptions: List<PartSort> = emptyList(),
    // live price of the open part
    val priceState: PriceState = PriceState.Idle,
    // current page of the category list (0 = first)
    val page: Int = 0,
    // live prices (and photos) already loaded for list items, by part id
    val listPrices: Map<String, PartPrice> = emptyMap(),
    // true while the My Build screen is open
    val showingBuild: Boolean = false,
    // true when a category was opened from My Build (Back and "Add to build" return there)
    val returnToBuild: Boolean = false
) {
    val pageCount: Int get() = maxOf(1, (parts.size + PAGE_SIZE - 1) / PAGE_SIZE)
    val pageParts: List<Part> get() = parts.drop(page * PAGE_SIZE).take(PAGE_SIZE)
}

/** Owns navigation and search state, surviving Activity recreation such as rotation. */
class PartsViewModel(
    repository: PartsRepository,
    private val priceRepository: PriceRepository? = null,
    private val buildPrefs: SharedPreferences? = null
    ) : ViewModel() {
    private var priceJob: Job? = null
    private var listPriceJob: Job? = null
    private var allParts = repository.getParts()
    private val _uiState = MutableStateFlow(PartsUiState())
    // The screen observes state and sends events back through the functions below.
    val uiState = _uiState.asStateFlow()
    // True until the catalog has finished loading (used to keep the splash screen up).
    private val _catalogLoading = MutableStateFlow(repository.loadsAsynchronously)
    val catalogLoading = _catalogLoading.asStateFlow()
    // The user's PC build. Kept outside uiState so going back to home never clears it.
    private val _build = MutableStateFlow(PcBuild())
    val build = _build.asStateFlow()

    init {
        if (repository.loadsAsynchronously) viewModelScope.launch {
            try {
                val loaded = repository.loadParts()
                allParts = loaded
                restoreBuild()

                val current = _uiState.value

                current.selectedCategory?.let { category ->
                    _uiState.value = current.copy(
                        parts = filterParts(
                            category,
                            current.query,
                            current.filters,
                            current.sort
                        ),
                        filterOptions = buildFilterOptions(category),
                        sortOptions = sortOptions(category)
                    )
                    loadListPrices()
                }
            } catch (exception: Exception) {
                exception.printStackTrace()
            } finally {
                _catalogLoading.value = false
            }
        }
    }

    /** Opens a category with its inventory and an empty search field. */
    fun openCategory(category: PartCategory) {
        _uiState.value = PartsUiState(
            selectedCategory = category,
            parts = filterParts(category, "", emptyMap()),
            filterOptions = buildFilterOptions(category),
            sortOptions = sortOptions(category)
        )
        loadListPrices()
    }

    /** Opens details for an item in the displayed list and starts loading its live price. */
    fun openPart(partId: String) {
        val part = _uiState.value.parts.find { it.id == partId } ?: return
        priceJob?.cancel()
        listPriceJob?.cancel()        // resumes in goBack()

        val prices = priceRepository
        if (prices == null) {
            _uiState.value = _uiState.value.copy(selectedPart = part)
            return
        }

        _uiState.value = _uiState.value.copy(selectedPart = part, priceState = PriceState.Loading)
        priceJob = viewModelScope.launch {
            val newState = try {
                PriceState.Loaded(prices.getPrice(part))
            } catch (cancelled: CancellationException) {
                throw cancelled // user left the screen; just stop
            } catch (error: Exception) {
                PriceState.Failed(error.message ?: "Couldn't load the price.")
            }
            // Ignore the answer if the user already opened a different part.
            if (_uiState.value.selectedPart?.id == part.id) {
                _uiState.value = _uiState.value.copy(priceState = newState)
            }
        }
    }

    /** Tries the price lookup again for the open part (the "Retry" button). */
    fun retryPrice() {
        _uiState.value.selectedPart?.let { openPart(it.id) }
    }

    fun nextPage() = goToPage(_uiState.value.page + 1)
    fun previousPage() = goToPage(_uiState.value.page - 1)

    private fun goToPage(page: Int) {
        val current = _uiState.value
        if (page !in 0 until current.pageCount) return
        _uiState.value = current.copy(page = page)
        loadListPrices()
    }

    /** Adds the part to the build, replacing any part already picked in the same category. */
    fun addToBuild(part: Part) {
        _build.update { it.with(part) }
        saveBuild()
        // Picked from My Build: go straight back to it.
        if (_uiState.value.returnToBuild) openBuild()
    }

    /** Removes the picked part of one category. */
    fun removeFromBuild(category: PartCategory) {
        _build.update { it.without(category) }
        saveBuild()
    }

    /** Starts a fresh build. */
    fun clearBuild() {
        _build.value = PcBuild()
        saveBuild()
    }

    /** Opens the My Build screen and loads the live prices of the picked parts. */
    fun openBuild() {
        priceJob?.cancel()
        listPriceJob?.cancel()
        _uiState.value = PartsUiState(showingBuild = true)
        loadBuildPrices()
    }

    /** From My Build: opens a category to pick the part for that slot. */
    fun chooseForBuild(category: PartCategory) {
        openCategory(category)
        _uiState.update { it.copy(returnToBuild = true) }
    }

    // Prices for the build come from the same 24 h cache, so reopening My Build is usually free.
    private fun loadBuildPrices() {
        val prices = priceRepository ?: return
        val parts = _build.value.parts.values.toList()
        listPriceJob = viewModelScope.launch {
            val slots = Semaphore(3)
            coroutineScope {
                parts.forEach { part ->
                    launch {
                        slots.withPermit {
                            val price = try {
                                prices.getPrice(part)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                return@withPermit
                            }
                            _uiState.update { it.copy(listPrices = it.listPrices + (part.id to price)) }
                        }
                    }
                }
            }
        }
    }

    // Saves just the part IDs, e.g. "cpu-12,gpu-340", so the build survives closing the app.
    private fun saveBuild() {
        val ids = _build.value.parts.values.joinToString(",") { it.id }
        buildPrefs?.edit()?.putString("part_ids", ids)?.apply()
    }

    // Turns the saved IDs back into parts from the loaded catalog.
    private fun restoreBuild() {
        val ids = buildPrefs?.getString("part_ids", null)
            ?.split(",")?.filter { it.isNotBlank() }?.toSet()
            ?: return
        _build.value = PcBuild(allParts.filter { it.id in ids }.associateBy { it.category })
    }

    /**
     * Fetches price + photo for the parts on the visible page, one at a time.
     * Waits a moment first, so flipping quickly through pages costs nothing,
     * and stops at the first error (e.g. quota used up) instead of failing 10 times.
     */
    private fun loadListPrices() {
        val prices = priceRepository ?: return          // unit tests: no lookups
        listPriceJob?.cancel()
        val state = _uiState.value
        val missing = state.pageParts.filter { it.id !in state.listPrices }
        if (missing.isEmpty()) return

        listPriceJob = viewModelScope.launch {
            delay(300)
            val slots = Semaphore(3)                      // at most 3 requests at the same time
            var failed = false
            coroutineScope {
                missing.forEach { part ->
                    launch {
                        slots.withPermit {
                            if (failed) return@withPermit
                            val price = try {
                                prices.getPrice(part)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                failed = true
                                return@withPermit
                            }
                            _uiState.update { it.copy(listPrices = it.listPrices + (part.id to price)) }
                        }
                    }
                }
            }
        }
    }

    /** Details → list; list → My Build (if it came from there) or home; My Build → home. */
    fun goBack() {
        val current = _uiState.value
        priceJob?.cancel()
        when {
            current.selectedPart != null -> {
                _uiState.value = current.copy(selectedPart = null, priceState = PriceState.Idle)
                loadListPrices()          // finish any photos still missing on this page
            }
            current.returnToBuild -> openBuild()
            else -> {
                listPriceJob?.cancel()
                _uiState.value = PartsUiState()
            }
        }
    }

    /** Searches brand, model and specifications inside the selected category. */
    fun onQueryChange(query: String) {
        val current = _uiState.value
        val category = _uiState.value.selectedCategory ?: return

        _uiState.value = current.copy(query = query, page = 0, parts = filterParts(category, query, current.filters, current.sort))
        loadListPrices()
    }

    /** Prevents matching items from unrelated categories when searching AMD, DDR5, etc. */
    private fun filterParts(
        category: PartCategory,
        query: String,
        filters: Map<String, String>,
        sort: PartSort = PartSort.DEFAULT
    ): List<Part> {
        val search = query.trim()

        val matches = allParts.filter { part ->
            val matchesCategory = part.category == category

            val matchesSearch =
                part.brand.contains(search, ignoreCase = true) || part.model.contains(search, ignoreCase =  true) || part.specifications.any { it.value.contains(search, ignoreCase = true) }

            val matchesFilters = filters.all { (field, selectedValue) ->
                filterValue(part, field)
                    .equals(selectedValue, ignoreCase = true)
            }

            matchesCategory && matchesSearch && matchesFilters
        }
        return when (sort) {
            PartSort.DEFAULT -> matches
            // Stable sort: equal scores (and unscored parts) keep the default order.
            PartSort.BENCHMARK -> matches.sortedByDescending { it.benchmarkScore ?: -1.0 }
        }
    }

    /** Offers the benchmark sort only in categories where some part has a score (CPUs for now). */
    private fun sortOptions(category: PartCategory): List<PartSort> =
        if (allParts.any { it.category == category && it.benchmarkScore != null }) PartSort.entries
        else emptyList()

    /** Re-orders the current list and goes back to its first page. */
    fun onSortChange(sort: PartSort) {
        val current = _uiState.value
        val category = current.selectedCategory ?: return
        _uiState.value = current.copy(
            sort = sort,
            page = 0,
            parts = filterParts(category, current.query, current.filters, sort)
        )
        loadListPrices()
    }

    // Filter control defs
    private fun filterFields(category: PartCategory): List<String> =
        when (category) {
            PartCategory.CPU -> listOf("Brand", "Cores")
            PartCategory.RAM -> listOf("Size", "Memory type", "Speed")
            PartCategory.GPU -> listOf("Brand", "VRAM")
            PartCategory.MOTHERBOARD -> listOf("Socket")
            PartCategory.STORAGE -> listOf("Brand", "Type", "Capacity", "Form Factor")
            PartCategory.PSU -> listOf("Brand", "Wattage", "Form Factor", "Efficiency")
            PartCategory.CASE -> listOf("Brand", "Type", "Max Motherboard", "Color")
            PartCategory.CPU_COOLER -> listOf("Brand", "Type", "Radiator Size")
            else-> emptyList()
        }

    // Read stored specific w/database label
    private fun specification(part: Part, label: String): String =
        part.specifications
            .firstOrNull { it.label.equals(label, ignoreCase = true) }
            ?.value
            ?.trim()
            .orEmpty()


    // filter label into product val
    private fun filterValue(part: Part, field: String): String =
        when(field) {
            "Brand" -> part.brand.trim()
            "Memory type" ->
                specification(part, "Ram Type").substringBefore("-")
            "Speed" -> specification(part, "Clock")
            else -> specification(part, field)
        }


    // from category not just current
    private fun buildFilterOptions(
        category: PartCategory
    ): Map<String, List<String>> {
        val categoryParts = allParts.filter { it.category == category }

        return filterFields(category).associateWith {field ->
            categoryParts
                .map { filterValue(it, field) }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .sortedWith(
                    compareBy<String> { sortNumber(it) }.thenBy { it.lowercase() }
                )
        }
    }


    // dropdown select
    fun onFilterChange(field: String, value: String?) {
        val current = _uiState.value
        val category = current.selectedCategory ?: return

        val filters = current.filters.toMutableMap()

        if (value == null) {
            filters.remove(field)
        } else {
            filters[field] = value
        }

        _uiState.value = current.copy(
            filters = filters,
            page = 0,
            parts = filterParts(category, current.query, filters, current.sort)
        )
        loadListPrices()
    }




    companion object {
        /** Cloud catalog (Firestore) first, bundled Room database when the cloud is unavailable. */
        val Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]
                    ?: error("Application required for Room")
                val cloud = FirestorePartsRepository(
                    FirebaseFirestore.getInstance(),
                    app.getSharedPreferences("catalog", Context.MODE_PRIVATE)
                )
                val local = RoomPartsRepository(PartWareDatabase.get(app).catalogPartDao())
                PartsViewModel(
                    FallbackPartsRepository(cloud, local),
                    DirectPriceRepository(
                        BuildConfig.RAPIDAPI_KEY,
                        app.getSharedPreferences("prices", Context.MODE_PRIVATE)
                    ),
                    app.getSharedPreferences("build", Context.MODE_PRIVATE)
                )
            }
        }
    }

    /** "512 GB" -> 512, "2 TB" -> 2000, "1.5 GB" -> 1.5; words sort last. */
    private fun sortNumber(value: String): Double {
        val match = Regex("""^(\d+(?:\.\d+)?)\s*(TB|GB)?""", RegexOption.IGNORE_CASE).find(value)
            ?: return Double.MAX_VALUE
        val number = match.groupValues[1].toDouble()
        return if (match.groupValues[2].equals("TB", ignoreCase = true)) number * 1000 else number
    }
}
