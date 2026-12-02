package com.example.partware.data.repository

import com.example.partware.data.model.Part

/** The cheapest offer from one trusted store. */
data class StoreOffer(
    val store: String,         // "Newegg"
    val priceCents: Long,
    val seller: String?,       // "Newegg.com - SenyTech Global"
    val title: String?,
    val listingUrl: String?,
)
/** A live price for one part. */
data class PartPrice(
    val found: Boolean,
    val priceCents: Long?,
    val store: String?,        // clean name: "Newegg", "Amazon", ...
    val seller: String?,       // full name: "Newegg.com - SenyTech Global"
    val title: String?,        // the listing title that matched
    val imageUrl: String?,
    val listingUrl: String?,
    val checkedAtMillis: Long?,
    val fromCache: Boolean,
    // cheapest offer per trusted store, cheapest first
    val offers: List<StoreOffer> = emptyList(),
    // Failed searches are different from successful searches with no matching offer.
    val failedStores: Set<String> = emptySet()
)

/** Looks up the current price of one part. An interface so tests can use a fake. */
interface PriceRepository {
    suspend fun getPrice(part: Part): PartPrice

    /** Explicit user refresh. Implementations with caches can bypass their stored result. */
    suspend fun refreshPrice(part: Part): PartPrice = getPrice(part)

    /** For the details screen: may include extra stores. refresh = true bypasses the price cache. */
    suspend fun getDetailedPrice(part: Part, refresh: Boolean = false): PartPrice =
        if (refresh) refreshPrice(part) else getPrice(part)
}

