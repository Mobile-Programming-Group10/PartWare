package com.example.partware.ui.parts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.partware.data.model.Part
import com.example.partware.data.model.PartCategory
import com.example.partware.ui.theme.PartWareTheme
import java.text.NumberFormat
import java.util.Locale
// filter imports
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import coil3.compose.AsyncImage
import com.example.partware.data.repository.PriceMatcher
import com.example.partware.data.repository.StoreOffer
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import com.example.partware.data.repository.PartPrice
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import com.example.partware.R
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedButton
import com.example.partware.data.model.CompatibilityChecker
import com.example.partware.data.model.PcBuild
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import com.example.partware.data.model.Severity
import com.example.partware.data.model.Benchmark
import com.example.partware.data.model.benchmarkResults
import com.example.partware.data.model.benchmarkScore
import com.example.partware.data.model.GpuPerformance
import com.example.partware.data.model.gpuIndex
import androidx.compose.material3.FilledTonalButton


/** Connects lifecycle-aware state and user actions to the screen. */
@Composable
fun PartsRoute(viewModel: PartsViewModel = viewModel(factory = PartsViewModel.Factory)) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val build by viewModel.build.collectAsStateWithLifecycle()
    // Android's Back action follows the same path as the visible Back button.
    BackHandler(enabled = state.selectedCategory != null || state.showingBuild, onBack = viewModel::goBack)
    PartsScreen(state, viewModel::openCategory, viewModel::openPart,
        viewModel::onQueryChange, viewModel::goBack, onFilterChange = viewModel::onFilterChange,
        onSortChange = viewModel::onSortChange,
        onRetryPrice = viewModel::retryPrice,
        onNextPage = viewModel::nextPage,
        onPreviousPage = viewModel::previousPage,
        build = build,
        onAddToBuild = viewModel::addToBuild,
        onRemoveFromBuild = viewModel::removeFromBuild,
        onOpenBuild = viewModel::openBuild,
        onChooseForBuild = viewModel::chooseForBuild,
        onClearBuild = viewModel::clearBuild,
        onOpenBuildPart = viewModel::openBuildPart,
        onOpenBuildFromBrowsing = viewModel::openBuildFromBrowsing,
        onGoHome = viewModel::goHome)
}

/** Keeps the PartWare header visible while switching between home, category and details. */
@Composable
fun PartsScreen(
    state: PartsUiState,
    onCategoryClick: (PartCategory) -> Unit,
    onPartClick: (String) -> Unit,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    onFilterChange: (String, String?) -> Unit = { _, _ -> },
    onSortChange: (PartSort) -> Unit = {},
    onRetryPrice: () -> Unit = {},
    onNextPage: () -> Unit = {},
    onPreviousPage: () -> Unit = {},
    build: PcBuild = PcBuild(),
    onAddToBuild: (Part) -> Unit = {},
    onRemoveFromBuild: (PartCategory) -> Unit = {},
    onOpenBuild: () -> Unit = {},
    onChooseForBuild: (PartCategory) -> Unit = {},
    onClearBuild: () -> Unit = {},
    onOpenBuildPart: (Part) -> Unit = {},
    onOpenBuildFromBrowsing: () -> Unit = {},
    onGoHome: () -> Unit = {}
) {
    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "PartWare",
                    style = MaterialTheme.typography.headlineLarge,
                    modifier = Modifier.weight(1f)
                )
                // Mini "cart" while browsing a category or a part.
                if (state.selectedCategory != null) {
                    MiniBuildButton(build, onOpenBuildFromBrowsing)
                }
            }
            if (state.selectedCategory != null || state.showingBuild) {
                // Back already goes home only from a plain category list or My Build opened from home.
                val backGoesHome = state.selectedPart == null && !state.returnToBuild &&
                        !(state.showingBuild && state.returnTo != null)

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onBack, modifier = Modifier.weight(1f, fill = false)) {
                        Text(
                            when {
                                state.detailsFromBuild -> "Back to my build"
                                state.selectedPart != null -> "Back to ${state.selectedCategory?.title}"
                                state.returnToBuild -> "Back to my build"
                                state.showingBuild && state.returnTo != null -> "Back to ${state.returnTo.title}"
                                else -> "Back to Home"
                            }
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (!backGoesHome) {
                        TextButton(onClick = onGoHome) { Text("Back to Home") }
                    }
                }
            }
            val selectedPart = state.selectedPart
            val category = state.selectedCategory
            when {
                selectedPart != null -> PartDetailsScreen(
                    selectedPart, state.priceState, onRetryPrice, build, onAddToBuild, onRemoveFromBuild
                )
                category != null -> CategoryPartsScreen(
                    category, state, onPartClick, onQueryChange, onFilterChange, onSortChange,
                    onNextPage, onPreviousPage
                )
                state.showingBuild -> MyBuildScreen(
                    build, state.listPrices, onChooseForBuild, onRemoveFromBuild, onClearBuild, onOpenBuildPart
                )
                else -> CategoryHomeScreen(onCategoryClick, build, onOpenBuild)
            }
        }
    }
}

/** Home screen: two columns of category buttons, ordered row by row. */
@Composable
private fun CategoryHomeScreen(
    onCategoryClick: (PartCategory) -> Unit,
    build: PcBuild,
    onOpenBuild: () -> Unit
) {
    Card(
        onClick = onOpenBuild,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("My Build", style = MaterialTheme.typography.titleMedium)
            Text(
                if (build.isEmpty) "Start picking parts for your PC"
                else "${build.parts.size} of ${PartCategory.entries.size} parts picked · tap to review",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
    Text("Browse parts", style = MaterialTheme.typography.titleMedium)
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        gridItems(PartCategory.entries, key = { it.name }) { category ->
            // The entire tile opens this category's inventory list.
            Card(onClick = { onCategoryClick(category) }, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 112.dp)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(category.title, style = MaterialTheme.typography.titleMedium)
                        Text("Browse parts", style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.width(8.dp))
                    Image(
                        painter = painterResource(categoryIcon(category)),
                        contentDescription = null,
                        modifier = Modifier.size(44.dp)
                    )
                }
            }
        }
    }
}

/** Small top-right shortcut to My Build: icon plus how many parts are picked. */
@Composable
private fun MiniBuildButton(build: PcBuild, onOpenBuild: () -> Unit) {
    FilledTonalButton(onClick = onOpenBuild) {
        Image(
            painter = painterResource(R.drawable.ic_cat_case),
            contentDescription = null,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text("My Build · ${build.parts.size}")
    }
}

/** My Build: total price, compatibility check, then one row per category. */
@Composable
private fun MyBuildScreen(
    build: PcBuild,
    prices: Map<String, PartPrice>,
    onChoose: (PartCategory) -> Unit,
    onRemove: (PartCategory) -> Unit,
    onClear: () -> Unit,
    onOpen: (Part) -> Unit
) {
    val issues = CompatibilityChecker.check(build)
    // Live price when known, otherwise the catalog's historical price.
    fun priceOf(part: Part): Long? =
        prices[part.id]?.takeIf { it.found }?.priceCents ?: part.priceCents
    val total = build.parts.values.sumOf { priceOf(it) ?: 0L }
    val missingPrices = build.parts.values.count { priceOf(it) == null }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item { Text("My Build", style = MaterialTheme.typography.headlineMedium) }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Total: ${formatPrice(total)}", style = MaterialTheme.typography.titleLarge)
                    if (missingPrices > 0) {
                        Text("$missingPrices part(s) have no price", style = MaterialTheme.typography.bodySmall)
                    }
                    CompatibilityChecker.recommendedWattage(build)?.let {
                        Text("Recommended power supply: about $it W", style = MaterialTheme.typography.bodySmall)
                    }
                    when {
                        build.parts.size < 2 ->
                            Text("Pick at least two parts to check compatibility.", style = MaterialTheme.typography.bodySmall)
                        issues.isEmpty() ->
                            Text("✓ No compatibility problems found", color = MaterialTheme.colorScheme.primary)
                        else -> issues.forEach { issue ->
                            Text(
                                text = (if (issue.severity == Severity.PROBLEM) "⚠ " else "ⓘ ") + issue.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (issue.severity == Severity.PROBLEM) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
        items(PartCategory.entries.toList(), key = { it.name }) { category ->
            val part = build[category]
            BuildSlot(category, part, part?.let { priceOf(it) }, part?.let { prices[it.id] }, onChoose, onRemove, onOpen)
        }
        if (!build.isEmpty) {
            item { TextButton(onClick = onClear) { Text("Clear build") } }
        }
    }
}

/** One category row in My Build: photo (or icon), the picked part and its buttons. */
@Composable
private fun BuildSlot(
    category: PartCategory,
    part: Part?,
    priceCents: Long?,
    livePrice: PartPrice?,
    onChoose: (PartCategory) -> Unit,
    onRemove: (PartCategory) -> Unit,
    onOpen: (Part) -> Unit
) {
    // Picked part: open its details. Empty slot: choose one.
    Card(
        onClick = { if (part != null) onOpen(part) else onChoose(category) },
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (part == null) {
                Image(
                    painter = painterResource(categoryIcon(category)),
                    contentDescription = null,
                    modifier = Modifier.size(36.dp)
                )
            } else {
                PartThumbnail(livePrice)
            }
            Column(Modifier.weight(1f)) {
                Text(category.title, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (part == null) {
                    Text("Not chosen yet", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(part.model, style = MaterialTheme.typography.titleMedium)
                    Text(formatPrice(priceCents), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (part == null) {
                TextButton(onClick = { onChoose(category) }) { Text("Choose") }
            } else {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = { onChoose(category) }) { Text("Change") }
                    TextButton(onClick = { onRemove(category) }) { Text("Remove") }
                }
            }
        }
    }
}

/** Category screen: searchable, scrolling inventory with clickable product cards. */
@Composable
private fun CategoryPartsScreen(
    category: PartCategory,
    state: PartsUiState,
    onPartClick: (String) -> Unit,
    onQueryChange: (String) -> Unit,
    onFilterChange: (String, String?) -> Unit,
    onSortChange: (PartSort) -> Unit,
    onNextPage: () -> Unit,
    onPreviousPage: () -> Unit
) {
    Text(category.title, style = MaterialTheme.typography.headlineMedium)
    Text(
        if (category == PartCategory.GPU)
            "Minimum: RX 580 8 GB · derived 1080p index · unrated cards hidden"
        else "Live prices from trusted stores · tap a part for full specs",
        style = MaterialTheme.typography.bodySmall
    )
    // Searches only this category, including spec values such as Ryzen, AM5 and DDR5.
    OutlinedTextField(
        value = state.query,
        onValueChange = onQueryChange,
        label = { Text("Search ${category.title}") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    // Display filter controls
    PartFilters(
        state = state,
        onFilterChange = onFilterChange
    )
    if (state.sortOptions.isNotEmpty()) {
        SortSelector(state.sort, state.sortOptions, onSortChange)
    }

    if (state.parts.isEmpty()) {
        Text("No parts match your search.")
    } else {
        val listState = rememberLazyListState()
        // Every new page starts at the top.
        LaunchedEffect(state.page) { listState.scrollToItem(0) }

        LazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            items(state.pageParts, key = { it.id }) { part ->
                PartListCard(part, state.listPrices[part.id], onClick = { onPartClick(part.id) })
            }
            item {
                PagerBar(state, onPreviousPage, onNextPage)
            }
        }
    }
}

/** One product in the list: name, brand and price on the left, photo on the right. */
@Composable
private fun PartListCard(part: Part, livePrice: PartPrice?, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(part.model, style = MaterialTheme.typography.titleMedium)
                Text(part.brand, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = when {
                        livePrice == null -> formatPrice(part.priceCents)        // not loaded (yet)
                        livePrice.found && livePrice.priceCents != null ->
                            "${formatPrice(livePrice.priceCents)} at ${livePrice.store ?: "an online store"}"
                        else -> "No current price"
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                BenchmarkLine(part, livePrice)
            }
            PartThumbnail(livePrice)
        }
    }
}

/** "Benchmark 151 · 95 per $100" under a CPU's price; nothing for parts without a score. */
@Composable
private fun BenchmarkLine(part: Part, livePrice: PartPrice?) {
    val score = part.benchmarkScore ?: return
    val value = Benchmark.pointsPer100Dollars(score, currentPriceCents(part, livePrice))
    Text(
        text = buildString {
            append("Benchmark ${formatScore(score)}")
            value?.let { append(" · ${formatScore(it)} per \$100") }
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary
    )
}

/** "Sort: Default" button that opens a menu of the available orders. */
@Composable
private fun SortSelector(sort: PartSort, options: List<PartSort>, onSortChange: (PartSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text("Sort: ${sort.label}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        onSortChange(option)
                        expanded = false
                    }
                )
            }
        }
    }
}

/** Small product photo; empty while loading, "No image" when the store listing had none. */
@Composable
private fun PartThumbnail(livePrice: PartPrice?) {
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center
    ) {
        val url = livePrice?.imageUrl
        when {
            url != null -> AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(4.dp)
            )
            livePrice != null -> Text(
                "No image",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** ‹ Previous   Page 2 of 47   Next › */
@Composable
private fun PagerBar(state: PartsUiState, onPrevious: () -> Unit, onNext: () -> Unit) {
    val first = state.page * PAGE_SIZE + 1
    val last = minOf(first + PAGE_SIZE - 1, state.parts.size)
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            TextButton(onClick = onPrevious, enabled = state.page > 0) { Text("‹ Previous") }
            Text("Page ${state.page + 1} of ${state.pageCount}", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onNext, enabled = state.page < state.pageCount - 1) { Text("Next ›") }
        }
        Text(
            "Showing $first–$last of ${state.parts.size}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// filter dropdown
@Composable
private fun PartFilters(
    state: PartsUiState,
    onFilterChange: (String, String?) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        state.filterOptions.forEach { (field, options) ->
            // open and close state
            var expanded by remember(state.selectedCategory, field) {
                mutableStateOf(false)
            }
            Box {
                // hide unavailable
                TextButton(
                    enabled = options.isNotEmpty(),
                    onClick = { expanded = true }
                ) {
                    Text("$field: ${state.filters[field] ?: "All"}")
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    //remove selected filter
                    DropdownMenuItem(
                        text = { Text("All") },
                        onClick = {
                            onFilterChange(field, null)
                            expanded = false
                        }
                    )
                    options.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option) },
                            onClick = {
                                onFilterChange(field, option)
                                expanded = false
                            }
                        )
                    }
                }
            }
        }
    }
}

/** Detail screen: photo, live price, shared product fields, then this part's specifications. */
@Composable
private fun PartDetailsScreen(
    part: Part,
    priceState: PriceState,
    onRetryPrice: () -> Unit,
    build: PcBuild,
    onAddToBuild: (Part) -> Unit,
    onRemoveFromBuild: (PartCategory) -> Unit
) {
    val imageUrl = (priceState as? PriceState.Loaded)?.price?.imageUrl
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item { PartImage(imageUrl) }
        item { Text(part.model, style = MaterialTheme.typography.headlineMedium) }
        item { LivePriceCard(part, priceState, onRetryPrice) }
        part.benchmarkScore?.let { score ->
            item { PerformanceCard(part, score, priceState) }
        }
        if (part.category == PartCategory.GPU && part.gpuIndex(GpuPerformance.SCORE) != null) {
            item { GpuPerformanceCard(part) }
        }
        item { BuildButton(part, build, onAddToBuild, onRemoveFromBuild) }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("ID: ${part.id}")
                    Text("Brand: ${part.brand}")
                    Text("Category: ${part.category.title}")
                }
            }
        }
        item { Text("Specifications", style = MaterialTheme.typography.titleLarge) }
        // The benchmark specs are shown in the Performance card above instead.
        items(part.specifications.filter {
            it.label !in Benchmark.LABELS && it.label !in GpuPerformance.labels
        }) { specification ->
            Column {
                Text(specification.label, style = MaterialTheme.typography.labelLarge)
                Text(specification.value, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** Credits the open index and makes its estimated nature and fixed baseline explicit. */
@Composable
private fun GpuPerformanceCard(part: Part) {
    val uriHandler = LocalUriHandler.current
    val score = part.gpuIndex(GpuPerformance.SCORE) ?: return
    val minimum = part.gpuIndex(GpuPerformance.MINIMUM) ?: return
    val reference = part.specifications.first { it.label == GpuPerformance.MODEL }.value
    val source = part.specifications.first { it.label == GpuPerformance.SOURCE }.value
    val url = part.specifications.first { it.label == GpuPerformance.URL }.value
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Estimated gaming performance", style = MaterialTheme.typography.titleMedium)
            Text("1080p raster index: ${formatScore(score)} (RTX 4060 = 100)")
            Text("Reference GPU: $reference")
            Text("Minimum: RX 580 8 GB (${formatScore(minimum)})")
            Text("Derived from review data; not measured FPS or a PassMark score.")
            TextButton(onClick = { uriHandler.openUri(url) }) {
                Text("Source: $source · CC BY 4.0")
            }
            TextButton(onClick = {
                uriHandler.openUri("https://creativecommons.org/licenses/by/4.0/")
            }) { Text("View data license") }
        }
    }
}

@Composable
private fun BuildButton(
    part: Part,
    build: PcBuild,
    onAdd: (Part) -> Unit,
    onRemove: (PartCategory) -> Unit
) {
    val current = build[part.category]
    val inBuild = current?.id == part.id

    // Only the problems THIS part causes: compare the build with and without it.
    val others = build.without(part.category)
    val before = CompatibilityChecker.check(others)
    val issues = CompatibilityChecker.check(others.with(part)).filter { it !in before }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (inBuild) {
            OutlinedButton(onClick = { onRemove(part.category) }, modifier = Modifier.fillMaxWidth()) {
                Text("✓ In your build · Remove")
            }
        } else {
            Button(onClick = { onAdd(part) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (current == null) "Add to build" else "Replace in build")
            }
            current?.let {
                Text(
                    "Currently in your build: ${it.model}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        issues.forEach { issue ->
            Text(
                text = (if (issue.severity == Severity.PROBLEM) "⚠ " else "ⓘ ") + issue.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (issue.severity == Severity.PROBLEM) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Product photo from the store listing, or a grey placeholder until one is known. */
@Composable
private fun PartImage(imageUrl: String?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        if (imageUrl != null) {
            AsyncImage(
                model = imageUrl,
                contentDescription = "Product photo",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(8.dp)
            )
        } else {
            Text("No image yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Current price from trusted stores, with loading, not-found and error states. */
@Composable
private fun LivePriceCard(part: Part, priceState: PriceState, onRetry: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (priceState) {
                PriceState.Idle -> {
                    HistoricalPrice(part)
                    TextButton(onClick = onRetry) { Text("Check prices") }
                }

                PriceState.Loading -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Looking up the current price…")
                }

                is PriceState.Loaded -> {
                    val price = priceState.price
                    if (price.found && price.priceCents != null) {
                        Text(formatPrice(price.priceCents), style = MaterialTheme.typography.headlineSmall)
                        Text("at ${price.store ?: "an online store"}", style = MaterialTheme.typography.bodyLarge)
                        price.seller?.takeIf { it != price.store }?.let {
                            Text("Seller: $it", style = MaterialTheme.typography.bodySmall)
                        }
                        price.checkedAtMillis?.let {
                            Text(
                                "Checked ${DateUtils.getRelativeTimeSpanString(it)}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    } else {
                        Text("No current price found at trusted stores.")
                        HistoricalPrice(part)
                    }
                    // Show every store even when the completed check returned no offers.
                    if (price.failedStores.isNotEmpty()) {
                        Text("Some store checks failed; these prices may be incomplete.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    StorePriceList(part, price.offers, price.failedStores)
                    // Unlike reopening the part, this explicitly bypasses its 24-hour cache.
                    TextButton(onClick = onRetry) { Text("Check prices") }
                }

                is PriceState.Failed -> {
                    Text("Couldn't load the current price.", color = MaterialTheme.colorScheme.error)
                    Text(priceState.message, style = MaterialTheme.typography.bodySmall)
                    HistoricalPrice(part)
                    TextButton(onClick = onRetry) { Text("Check prices") }
                }
            }
        }
    }
}

/** Benchmark score, how reliable it is, and how much performance the price buys. */
@Composable
private fun PerformanceCard(part: Part, score: Double, priceState: PriceState) {
    val live = (priceState as? PriceState.Loaded)?.price?.takeIf { it.found && it.priceCents != null }
    val priceCents = live?.priceCents ?: part.priceCents
    val value = Benchmark.pointsPer100Dollars(score, priceCents)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Performance", style = MaterialTheme.typography.titleMedium)
            Text("Benchmark score: ${formatScore(score)}", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Multi-core 3D rendering speed. Higher is better.",
                style = MaterialTheme.typography.bodyMedium
            )
            part.benchmarkResults?.let { runs ->
                Text(
                    if (runs < 5) "Based on only $runs benchmark runs, so treat it as a rough estimate."
                    else "Median of $runs benchmark runs.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            when {
                value == null -> Text(
                    "No price, so value per dollar can't be calculated.",
                    style = MaterialTheme.typography.bodySmall
                )
                live != null -> Text(
                    "Value: ${formatScore(value)} points per \$100 at the current price",
                    style = MaterialTheme.typography.bodyLarge
                )
                else -> Text(
                    "Value: ${formatScore(value)} points per \$100 at the last known (historical) price",
                    style = MaterialTheme.typography.bodyLarge
                )
            }
            Text("Source: ${Benchmark.SOURCE}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Every trusted store: its cheapest matching offer, or the requested no-offer label. */
@Composable
private fun StorePriceList(
    part: Part,
    offers: List<StoreOffer>,
    failedStores: Set<String>
) {
    val uriHandler = LocalUriHandler.current
    val found = offers.sortedBy { it.priceCents }
    val missing = PriceMatcher.STORE_NAMES.filter { name -> found.none { it.store == name } }

    Column(
        modifier = Modifier.padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text("Prices by store", style = MaterialTheme.typography.titleSmall)
        found.forEach { offer ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(offer.store, Modifier.weight(1f))
                Text(formatPrice(offer.priceCents), style = MaterialTheme.typography.bodyLarge)
                // A matched price may lack a listing URL; always provide a usable action.
                val listing = offer.listingUrl?.takeIf {
                    it.startsWith("https://") || it.startsWith("http://")
                }
                TextButton(onClick = {
                    uriHandler.openUri(listing ?: storeSearchUrl(offer.store, part))
                }) {
                    Text(if (listing != null) "View" else "Search")
                }
            }
        }
        missing.forEach { store ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(store, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (store in failedStores) "Couldn't check this store" else "None at this store",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // A web search is not a confirmed offer and does not use the price API.
                TextButton(onClick = { uriHandler.openUri(storeSearchUrl(store, part)) }) {
                    Text("Search")
                }
            }
        }
    }
}

/** Searches the retailer's domain when the API did not return a direct product link. */
private fun storeSearchUrl(store: String, part: Part): String {
    val domain = when (store) {
        "Newegg" -> "newegg.com"
        "Best Buy" -> "bestbuy.com"
        "Amazon" -> "amazon.com"
        "Walmart" -> "walmart.com"
        "eBay" -> "ebay.com"
        else -> return "https://www.google.com/"
    }
    return android.net.Uri.parse("https://www.google.com/search").buildUpon()
        .appendQueryParameter("q", "site:$domain ${part.model}")
        .build().toString()
}

/** The old price stored in the catalog, clearly labeled as historical. */
@Composable
private fun HistoricalPrice(part: Part) {
    part.priceCents?.let {
        Text(
            "Last known price: ${formatPrice(it)} (historical)",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

/** Uses explicit wording and color to distinguish sold-out items. */
@Composable
private fun StockLabel(stock: Int) {
    Text(
        text = if (stock < 0) "Availability unknown" else if (stock == 0) "Out of stock" else "In stock: $stock",
        color = if (stock == 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    )
}

/** The live price when it was found, otherwise the catalog's historical price. */
private fun currentPriceCents(part: Part, livePrice: PartPrice?): Long? =
    if (livePrice != null && livePrice.found && livePrice.priceCents != null) livePrice.priceCents
    else part.priceCents

/** 151.24 -> "151", 9.87 -> "9.9": whole numbers once they're big enough to not need decimals. */
private fun formatScore(value: Double): String =
    if (value >= 100) "%.0f".format(Locale.US, value) else "%.1f".format(Locale.US, value)

/** Formats integer cents consistently as USD for this starter catalog. */
private fun formatPrice(cents: Long?): String =
    cents?.let { NumberFormat.getCurrencyInstance(Locale.US).format(java.math.BigDecimal.valueOf(it, 2)) } ?: "Price unavailable"

/** Allows the category grid to be inspected in Android Studio without running the app. */
@Preview(showBackground = true)
@Composable
private fun PartsHomePreview() {
    PartWareTheme {
        PartsScreen(PartsUiState(), {}, {}, {}, {})
    }
}

/** The icon shown on each category tile on the home screen. */
@DrawableRes
fun categoryIcon(category: PartCategory): Int = when (category) {
    PartCategory.CPU -> R.drawable.ic_cat_cpu
    PartCategory.RAM -> R.drawable.ic_cat_ram
    PartCategory.MOTHERBOARD -> R.drawable.ic_cat_motherboard
    PartCategory.GPU -> R.drawable.ic_cat_gpu
    PartCategory.STORAGE -> R.drawable.ic_cat_storage
    PartCategory.PSU -> R.drawable.ic_cat_psu
    PartCategory.CASE -> R.drawable.ic_cat_case
    PartCategory.CPU_COOLER -> R.drawable.ic_cat_cpu_cooler
    PartCategory.CASE_FANS -> R.drawable.ic_cat_case_fans
}
