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
import com.example.partware.data.model.CompatibilityChecker
import com.example.partware.data.model.PcBuild
import com.example.partware.data.model.benchmarkScore
import com.example.partware.data.model.GpuPerformance
import com.example.partware.data.model.Severity
import com.example.partware.data.model.SocketNames
import com.example.partware.data.model.gpuIndex
import com.example.partware.data.repository.GpuIndexedPartsRepository
import com.example.partware.data.repository.GpuPerformanceCatalog
import com.example.partware.data.repository.DirectPriceRepository
import com.example.partware.data.repository.AmazonPriceRepository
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
    val returnToBuild: Boolean = false,
    // true when the details screen was opened from My Build (Back returns there)
    val detailsFromBuild: Boolean = false,
    // category to return to when My Build was opened from the top-right button
    val returnTo: PartCategory? = null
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
    // Cache the socket union once per catalog load, rather than scanning CPUs for every cooler.
    private var coolerCpuSockets = allowedCpuSockets()
    private val _uiState = MutableStateFlow(PartsUiState())
    // The screen observes state and sends events back through the functions below.
    val uiState = _uiState.asStateFlow()
    // True until the catalog has finished loading (used to keep the splash screen up).
    private val _catalogLoading = MutableStateFlow(repository.loadsAsynchronously)
    val catalogLoading = _catalogLoading.asStateFlow()
    // The user's PC build. Kept outside uiState so going back to home never clears it.
    private val _build = MutableStateFlow(PcBuild())
    val build = _build.asStateFlow()
    // The screen the user was on when they tapped the top-right "My Build" button.
    private var stateBeforeBuild: PartsUiState? = null

    init {
        if (repository.loadsAsynchronously) viewModelScope.launch {
            try {
                val loaded = repository.loadParts()
                allParts = loaded
                coolerCpuSockets = allowedCpuSockets()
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
        loadPartDetails(partId, forceRefresh = false)
    }

    /** Uses the cache for normal browsing and bypasses it for an explicit price refresh. */
    private fun loadPartDetails(partId: String, forceRefresh: Boolean) {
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
                // The details screen also asks Amazon (one extra call, cached 24 h).
                PriceState.Loaded(prices.getDetailedPrice(part, refresh = forceRefresh))
            } catch (cancelled: CancellationException) {
                throw cancelled // user left the screen; just stop
            } catch (error: Exception) {
                PriceState.Failed(error.message ?: "Couldn't load the price.")
            }
            // Ignore the answer if the user already opened a different part.
            _uiState.update { current ->
                if (current.selectedPart?.id != part.id) current
                else current.copy(
                    priceState = newState,
                    // Keep the list and My Build consistent with an explicitly refreshed price.
                    listPrices = if (newState is PriceState.Loaded)
                        current.listPrices + (part.id to newState.price)
                    else current.listPrices
                )
            }
        }
    }

    /** Tries the price lookup again for the open part (the "Retry" button). */
    fun retryPrice() {
        _uiState.value.selectedPart?.let { loadPartDetails(it.id, forceRefresh = true) }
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
        if (_uiState.value.returnToBuild) {
            openBuild()
        } else {
            refreshCompatibilityResults()
        }
    }

    /** Removes the picked part of one category. */
    fun removeFromBuild(category: PartCategory) {
        _build.update { it.without(category) }
        saveBuild()
        refreshCompatibilityResults()
    }

    /** Starts a fresh build. */
    fun clearBuild() {
        _build.value = PcBuild()
        saveBuild()
        refreshCompatibilityResults()
    }

    /** Opens the My Build screen and loads the live prices of the picked parts. */
    fun openBuild() {
        priceJob?.cancel()
        listPriceJob?.cancel()
        _uiState.value = PartsUiState(showingBuild = true, returnTo = stateBeforeBuild?.selectedCategory)
        loadBuildPrices()
    }

    /** Top-right "My Build" button: remembers the current screen, then opens My Build. */
    fun openBuildFromBrowsing() {
        stateBeforeBuild = _uiState.value
        openBuild()
    }

    /** From My Build: opens a category to pick the part for that slot. */
    fun chooseForBuild(category: PartCategory) {
        openCategory(category)
        _uiState.update { it.copy(returnToBuild = true) }
    }

    /** From My Build: opens a picked part's details directly. */
    fun openBuildPart(part: Part) {
        priceJob?.cancel()
        listPriceJob?.cancel()
        _uiState.value = PartsUiState(
            selectedCategory = part.category,
            parts = listOf(part),          // openPart() looks the part up in this list
            returnToBuild = true,
            detailsFromBuild = true
        )
        openPart(part.id)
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

    /** Back: details → list, My Build → where it was opened from, list → My Build or home. */
    fun goBack() {
        val current = _uiState.value
        val previous = stateBeforeBuild
        priceJob?.cancel()
        when {
            // My Build opened from the corner button: return to that exact screen.
            current.showingBuild && previous != null -> {
                stateBeforeBuild = null
                listPriceJob?.cancel()
                _uiState.value = previous.copy(listPrices = previous.listPrices + current.listPrices)
                if (previous.selectedPart != null) {
                    if (previous.priceState !is PriceState.Loaded) retryPrice()
                } else {
                    loadListPrices()
                }
            }
            current.selectedPart != null && current.detailsFromBuild -> openBuild()
            current.selectedPart != null -> {
                _uiState.value = current.copy(selectedPart = null, priceState = PriceState.Idle)
                loadListPrices()          // finish any photos still missing on this page
            }
            current.returnToBuild -> openBuild()
            else -> {
                listPriceJob?.cancel()
                stateBeforeBuild = null
                _uiState.value = PartsUiState()
            }
        }
    }

    /** Jumps straight to the home screen from anywhere, forgetting the back chain. */
    fun goHome() {
        priceJob?.cancel()
        listPriceJob?.cancel()
        stateBeforeBuild = null
        _uiState.value = PartsUiState()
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

            isPartAllowed(part) && matchesCategory && isCompatibleWithBuild(part) && matchesSearch && matchesFilters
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
            // RAM eligibility is fixed; these controls narrow the allowed DDR4/DDR5 catalog.
            PartCategory.RAM -> listOf("Brand", "Memory type", "Size", "Speed")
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
            "Socket" -> SocketNames.display(specification(part, "Socket"))
            "Memory type" ->
                ramMemoryType(part)
            "Speed" -> specification(part, "Clock")
            else -> specification(part, field)
        }


    // from category not just current
    private fun buildFilterOptions(
        category: PartCategory
    ): Map<String, List<String>> {
        val categoryParts = allParts.filter { it.category == category && isPartAllowed(it) && isCompatibleWithBuild(it) }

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


    /** auto compatibility, auto filters parts compatible with build ie: ddr5 w/am5 */
    private fun isCompatibleWithBuild(candidate: Part): Boolean {
        val otherParts = _build.value.parts.values.filter {
            it.category != candidate.category
        }

        return otherParts.all { selected ->
            val pair = PcBuild(
                mapOf(
                    candidate.category to candidate,
                    selected.category to selected
                )
            )

            CompatibilityChecker.check(pair).none {
                it.severity == Severity.PROBLEM
            }
        }
    }

    /** Refresh current page if parts added/cleared */
    private fun refreshCompatibilityResults() {
        val current = _uiState.value
        val category = current.selectedCategory ?: return
        val options = buildFilterOptions(category)

        // reduce dropdown to only compatible ones
        val validFilters = current.filters.filter { (field, value) ->
            options[field]?.any {
                it.equals(value, ignoreCase = true)
            } == true
        }

        _uiState.value = current.copy (
            filters = validFilters,
            filterOptions = options,
            parts = filterParts(
                category,
                current.query,
                validFilters,
                current.sort
            ),
            page = 0
        )

        if(current.selectedPart == null) {
            loadListPrices()
        }
    }

    /** Limit browsable parts */
    private fun isPartAllowed(part: Part): Boolean =
        when (part.category) {
            PartCategory.CPU -> isCPUAllowed(part)
            PartCategory.RAM -> isRAMAllowed(part)
            PartCategory.MOTHERBOARD -> isMotherboardAllowed(part)
            PartCategory.GPU -> isGPUAllowed(part)
            PartCategory.CPU_COOLER -> isCPUCoolerAllowed(part)

            else -> true
        }

    /** Collects only the socket labels used by CPUs that pass our catalog rules. */
    private fun allowedCpuSockets(): Set<String> = allParts
        .filter { it.category == PartCategory.CPU && isCPUAllowed(it) }
        .flatMap { SocketNames.parse(specification(it, "Socket")) }
        .toSet()

    /** Shows a cooler only when it explicitly supports at least one allowed CPU socket.
     * This is catalog eligibility, not a guarantee of cooling capacity or case clearance.
     * The build compatibility checker still checks the user's chosen CPU and case.
     */
    private fun isCPUCoolerAllowed(part: Part): Boolean {
        val supported = SocketNames.parse(specification(part, "Supported Sockets"))
        return supported.any { it in coolerCpuSockets }
    }

    /** Requires a matched index at least as high as the RX 580 8GB baseline.
     * Missing matches count as below minimum by policy; no score is invented.
     * Excluded GPUs remain in the database/report, but not in browse results or filters.
     */
    private fun isGPUAllowed(part: Part): Boolean {
        val score = part.gpuIndex(GpuPerformance.SCORE) ?: return false
        val minimum = part.gpuIndex(GpuPerformance.MINIMUM) ?: return false
        return score >= minimum
    }

    /** Normalizes speed labels such as DDR5-6000 for eligibility and dropdown matching. */
    private fun ramMemoryType(part: Part): String =
        specification(part, "Ram Type")
            .substringBefore("-")
            .trim()
            .uppercase()

    /** Always excludes other RAM generations, even when all dropdown filters are cleared. */
    private fun isRAMAllowed(part: Part): Boolean =
        ramMemoryType(part) in setOf("DDR4", "DDR5")

    /** Limits motherboard browsing to supported consumer and workstation platforms.
     * This is catalog eligibility; an exact CPU still needs the board's CPU/BIOS support.
     */
    private fun isMotherboardAllowed(part: Part): Boolean {
        val socket = SocketNames.normalize(specification(part, "Socket"))

        // AM4/AM5 consumer boards and Threadripper platforms, including catalog aliases.
        if (socket in setOf("AM4", "AM5", "TR4", "STR4", "STRX4", "SWRX8", "STR5")) {
            return true
        }

        // Intel desktop Core platforms from 10th gen through Core Ultra Series 2.
        if (socket in setOf("1200", "1700", "1851")) return true

        // Older Xeons share some consumer sockets: check chipset as well as socket.
        val chipset = specification(part, "Chipset").uppercase()
        val chipsetCode = Regex("""^(C\d{3}[A-Z]?|W\d{3}|X99)\b""")
            .find(chipset)?.value ?: return false

        val xeonChipsets = when (socket) {
            "1150" -> setOf("C222", "C224", "C226")
            "1151" -> setOf("C232", "C236", "C242", "C246")
            // X99 boards remain eligible; actual Xeon support depends on the specific board.
            "2011V3" -> setOf("C612", "X99")
            "2066" -> setOf("C422")
            "3647" -> setOf("C621", "C622", "C624", "C627", "C628")
            "4189" -> setOf("C621A", "C627A")
            "4677" -> setOf("W790", "C741")
            else -> emptySet()
        }
        return chipsetCode in xeonChipsets
    }

    private fun isCPUAllowed(part: Part): Boolean {
        val name = part.model
            .replace("®", "")
            .replace("™", "")
            .replace("(R)", "", ignoreCase = true)
            .replace("(TM)", "", ignoreCase = true)
            .lowercase()

        val socket = SocketNames.normalize(specification(part, "Socket"))

        // Workstation CPUs currently have no age cutoff.
        if ("xeon" in name || "threadripper" in name) return true

        // AMD: Ryzen 3/5/7/9 on AM4 or AM5.
        if (part.brand.equals("AMD", ignoreCase = true)) {
            val isRyzen = Regex("""\bryzen\s+[3579]\b""")
                .containsMatchIn(name)

            return isRyzen && socket in setOf("AM4", "AM5")
        }

        if (part.brand.equals("Intel", ignoreCase = true)) {
            // Traditional names, such as Core i5-10400 or Core i7-12700K.
            val coreModel = Regex(
                """\bcore\s+i[3579][\s-]+(\d{4,5})[a-z]*\b"""
            ).find(name)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()

            if (coreModel != null) {
                val generation = coreModel / 1000
                return generation >= 10
            }

            // Newer Core/Core Ultra naming; require a desktop LGA socket.
            val newerCore = Regex(
                """\bcore\s+(?:ultra\s+)?[3579]\s+\d{3}[a-z]*\b"""
            ).containsMatchIn(name)

            return newerCore && socket.matches(Regex("""\d{4,5}"""))
        }

        // Unrecognized CPU families aren't included.
        return false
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
                // Bundle the index so it also works with a stale cloud cache or installed local DB.
                val gpuCatalog = GpuPerformanceCatalog(
                    app.assets.open("catalog/gpu_performance.json")
                        .bufferedReader().use { it.readText() }
                )
                PartsViewModel(
                    GpuIndexedPartsRepository(FallbackPartsRepository(cloud, local), gpuCatalog),
                    DirectPriceRepository(
                        BuildConfig.RAPIDAPI_KEY,
                        app.getSharedPreferences("prices", Context.MODE_PRIVATE),
                        AmazonPriceRepository(
                            BuildConfig.RAPIDAPI_KEY,
                            app.getSharedPreferences("amazon", Context.MODE_PRIVATE)
                        )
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
