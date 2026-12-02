package com.example.partware.data.repository

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.example.partware.data.model.Part
import com.example.partware.data.model.PartCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import org.json.JSONArray

/**
 * Looks up a part's price on Google Shopping (RapidAPI) straight from the app.
 * School-project setup: the key comes from local.properties via BuildConfig.
 * Each price is cached on the phone for 24 hours, so reopening a part is free.
 */
class DirectPriceRepository(
    private val apiKey: String,
    private val cache: SharedPreferences,
    private val amazon: AmazonPriceRepository? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
) : PriceRepository {

    override suspend fun getPrice(part: Part): PartPrice = withContext(Dispatchers.IO) {
        // 1. Cache: a price checked in the last 24 hours costs no API call.
        readCache(part.id)?.let { return@withContext it.copy(fromCache = true) }
        check(apiKey.isNotBlank()) { "RAPIDAPI_KEY is missing from local.properties." }

        // 2. Search. RAM names are vague ("Trident Z5 RGB"), so RAM tries its MPN first.
        val mpn = part.specifications
            .firstOrNull { it.label.equals("MPN", ignoreCase = true) }
            ?.value?.trim().orEmpty()
        val baseQuery =
            if(part.category in setOf(
                    PartCategory.RAM,
                    PartCategory.GPU,
                    PartCategory.STORAGE
                )
            ) {
                mpn.ifBlank { part.model }
            } else {
                part.model
            }

        val matches = mutableListOf<PriceMatcher.Offer>()
        val failedStores = mutableSetOf<String>()
        var lastError: Exception? = null

        // search every store
        for(store in PriceMatcher.STORE_NAMES) {
            try{
                val results = search("$baseQuery $store")

                val storeMatches = PriceMatcher.matchingOffers(
                    results,
                    part.model,
                    mpn,
                    part.category
                )
                // A store-specific query can still return useful offers from other stores.
                matches += storeMatches
                Log.d("PartWarePrices", "Search for $store: ${results.size} results; " +
                        "returned stores=${results.mapNotNull { PriceMatcher.trustedStore(it.optString("source")) }.groupingBy { it }.eachCount()}; " +
                        "accepted stores=${storeMatches.groupingBy { it.store }.eachCount()}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                failedStores += store
                // No keys, request headers or full API payloads are logged.
                Log.w("PartWarePrices", "Search for $store failed: ${error.message}")
            }
        }
        // If every usable lookup failed, surface an error instead of caching "not found".
        if (matches.isEmpty()) {
            lastError?.let { throw it}
        }

        // Repeated listings across both searches must not skew the median-price checks.
        val uniqueMatches = matches.distinctBy { Triple(it.store, it.title, it.priceCents) }
        val perStore = PriceMatcher.bestPerStore(uniqueMatches)
        Log.d("PartWarePrices", "Before price checks=${uniqueMatches.groupingBy { it.store }.eachCount()}; " +
                "displayed stores=${perStore.map { it.store }}")
        val best = perStore.firstOrNull()

        // 3. Save the answer (also "not found", so we don't search again for 24h).
        val now = System.currentTimeMillis()
        val result = PartPrice(
            found = best != null,
            priceCents = best?.priceCents,
            store = best?.store,
            seller = best?.seller,
            title = best?.title,
            imageUrl = PriceMatcher.bestImage(uniqueMatches) ?: best?.imageUrl,
            listingUrl = best?.link,
            checkedAtMillis = now,
            fromCache = false,
            offers = perStore.map { StoreOffer(it.store, it.priceCents, it.seller, it.title, it.link) },
            failedStores = failedStores
        )
        // Let the next normal lookup retry incomplete requests rather than caching failures for 24h.
        if (failedStores.isEmpty()) writeCache(part.id, result)
        result
    }

    /** A user-requested refresh clears only this part's cached offers. */
    override suspend fun refreshPrice(part: Part): PartPrice {
        cache.edit { remove(cacheKey(part.id)) }
        return getPrice(part)
    }

    /** Details screen: the Google Shopping prices plus Amazon's (one extra call, cached 24 h). */
    override suspend fun getDetailedPrice(part: Part, refresh: Boolean): PartPrice {
        val base = if (refresh) refreshPrice(part) else getPrice(part)
        val offer = try {
            amazon?.getOffer(part)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            null                                   // Amazon failing never breaks the Google prices
        } ?: return base

        // Ignore an Amazon "price" less than half of what the other stores ask: probably a wrong match.
        if (base.priceCents != null && offer.priceCents * 2 < base.priceCents) return base

        val offers = (base.offers.filter { it.store != "Amazon" } +
                StoreOffer("Amazon", offer.priceCents, "Amazon.com", offer.title, offer.url))
            .sortedBy { it.priceCents }
        val best = offers.first()
        return base.copy(
            found = true,
            priceCents = best.priceCents,
            store = best.store,
            seller = best.seller,
            title = best.title,
            listingUrl = best.listingUrl,
            imageUrl = base.imageUrl ?: offer.photo,
            offers = offers
        )
    }

    /** Calls the RapidAPI Google Shopping endpoint and returns its list of offers. */
    private fun search(query: String): List<JSONObject> {
        val url = "https://$HOST/shopping".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("gl", "us")
            .addQueryParameter("hl", "en")
            .addQueryParameter("num", "40")
            .addQueryParameter("page", "1")
            .addQueryParameter("autocorrect", "true")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("x-rapidapi-key", apiKey)
            .header("x-rapidapi-host", HOST)
            .build()

        client.newCall(request).execute().use { response ->
            // 429 = monthly quota used up, 401/403 = key or subscription problem.
            if (!response.isSuccessful) {
                val detail = response.body?.string()
                    ?.let { runCatching { JSONObject(it).optString("message") }.getOrNull() }
                    .orEmpty()
                error("Price service error (${response.code}). $detail".trim())
            }
            val body = response.body?.string().orEmpty()
            val results = JSONObject(body).optJSONArray("shopping") ?: return emptyList()
            return List(results.length()) { results.getJSONObject(it) }
        }
    }

    // ---------- 24-hour cache on the phone ----------

    private fun readCache(partId: String): PartPrice? {
        val raw = cache.getString(cacheKey(partId), null) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val checkedAt = json.optLong("checkedAtMillis", 0L)
        if (System.currentTimeMillis() - checkedAt > CACHE_MILLIS) return null
        return PartPrice(
            found = json.optBoolean("found"),
            priceCents = if (json.has("priceCents")) json.getLong("priceCents") else null,
            store = json.text("store"),
            seller = json.text("seller"),
            title = json.text("title"),
            imageUrl = json.text("imageUrl"),
            listingUrl = json.text("listingUrl"),
            checkedAtMillis = checkedAt,
            fromCache = true,
            offers = json.optJSONArray("offers")?.let { array ->
                List(array.length()) { array.getJSONObject(it) }.mapNotNull { offer ->
                    val store = offer.text("store") ?: return@mapNotNull null
                    StoreOffer(
                        store = store,
                        priceCents = offer.optLong("priceCents"),
                        seller = offer.text("seller"),
                        title = offer.text("title"),
                        listingUrl = offer.text("listingUrl")
                    )
                }
            }.orEmpty()
        )
    }

    private fun writeCache(partId: String, price: PartPrice) {
        val json = JSONObject()
            .put("found", price.found)
            .putOpt("priceCents", price.priceCents)
            .putOpt("store", price.store)
            .putOpt("seller", price.seller)
            .putOpt("title", price.title)
            .putOpt("imageUrl", price.imageUrl)
            .putOpt("listingUrl", price.listingUrl)
            .put("offers", JSONArray().apply {
                price.offers.forEach { offer ->
                    put(
                        JSONObject()
                            .put("store", offer.store)
                            .put("priceCents", offer.priceCents)
                            .putOpt("seller", offer.seller)
                            .putOpt("title", offer.title)
                            .putOpt("listingUrl", offer.listingUrl)
                    )
                }
            })
            .put("checkedAtMillis", price.checkedAtMillis ?: System.currentTimeMillis())
        cache.edit { putString(cacheKey(partId), json.toString()) }
    }

    private fun cacheKey(partId: String) = "price3:$partId"

    private companion object {
        const val HOST = "google-search-master.p.rapidapi.com"
        const val CACHE_MILLIS = 24L * 60 * 60 * 1000
    }
}

/** Missing or JSON-null text becomes null (optString would return "" or "null"). */
private fun JSONObject.text(key: String): String? =
    if (isNull(key)) null else optString(key).ifBlank { null }

/**
 * Decides which Google Shopping results are really our part, from a trusted store,
 * and picks the lowest believable price. Same rules as the Firebase function.
 */
object PriceMatcher {

    data class Offer(
        val title: String,
        val seller: String,      // "Newegg.com - SenyTech Global"
        val store: String,       // "Newegg"
        val priceCents: Long,
        val imageUrl: String?,
        val link: String?
    )

    // Listings we never want to show as "the price" of a new part.
    private val BLOCKED = Regex(
        """\b(bundle|combo|multi-?pack|used|refurbished|renewed|open[- ]box|for parts|pre-?owned|tray)\b""",
        RegexOption.IGNORE_CASE
    )

    // Whole computers that mention our part in their title, per category.
    // (RAM titles legitimately say "16GB ... Desktop Computer Memory", and motherboard
    // titles say "M.2 NVMe", so each category gets its own list.)
    private val SYSTEM_WORDS = mapOf(
        PartCategory.CPU to Regex(
            """\b(computer|pc|laptop|notebook|chromebook|tower|prebuilt|pre-built|workstation|all-in-one|windows|win ?1[01]|rtx|gtx|geforce|radeon rx|ssd|hdd|nvme|\d+\s?(gb|tb))\b""",
            RegexOption.IGNORE_CASE
        ),
        PartCategory.MOTHERBOARD to Regex(
            """\b(gaming (pc|desktop|computer)|desktop (pc|computer)|laptop|notebook|tower|prebuilt|pre-built|workstation|all-in-one|rtx|gtx|geforce|radeon rx|ryzen [3579] \d{4}[a-z0-9]*|core i[3579]-\d{4,5}[a-z]*|core ultra [579] \d{3}[a-z]*)\b""",
            RegexOption.IGNORE_CASE
        ),
        PartCategory.RAM to Regex(
            """\b(gaming (pc|desktop)|prebuilt|pre-built|tower|workstation|rtx|gtx|geforce|windows|laptop computer|notebook)\b""",
            RegexOption.IGNORE_CASE
        ),
        PartCategory.GPU to Regex(
            """\b(computer|gaming (pc|desktop)|desktop (pc|computer)|pc tower|laptop|notebook|chromebook|tower|prebuilt|pre-built|workstation pc|all-in-one|windows|win ?1[01]|ssd|hdd|nvme|intel core|core i[3579]|core ultra|ryzen [3579]|\d+\s?gb (ddr[345]|ram|memory)|\d+\s?tb)\b""",
            RegexOption.IGNORE_CASE
        ),
        PartCategory.STORAGE to Regex(
            """\b(gaming (pc|desktop|laptop)|chromebook|prebuilt|pre-built|all-in-one|windows 1[01]|external|portable|enclosure|docking|usb)\b""",
            RegexOption.IGNORE_CASE
        ),
        PartCategory.PSU to Regex(
            """\b(cable|cables|extension|sleeved|tester|ups|battery|adapter|replacement fan|gaming (pc|desktop)|prebuilt|pre-built)\b""",
            RegexOption.IGNORE_CASE
        ),
        PartCategory.CASE to Regex(
            """\b(gaming (pc|desktop)|desktop pc|prebuilt|pre-built|rtx|gtx|geforce|radeon|ryzen|intel core|core i[3579]|ssd|nvme|ddr[345]|windows|\d+\s?gb|\d+\s?tb|replacement|riser|vertical gpu|dust filter for|side panel for|front panel for)\b""",
            RegexOption.IGNORE_CASE
        ),
        PartCategory.CPU_COOLER to Regex(
            """\b(gaming (pc|desktop)|prebuilt|pre-built|rtx|geforce|ssd|nvme|windows|\d+\s?gb|\d+\s?tb|mounting kit|upgrade kit|replacement fan)\b""",
            RegexOption.IGNORE_CASE
        )
    )

    /** True for prebuilt PCs, laptops and CPU+board combos that merely mention our part. */
    fun looksLikeWholeSystem(title: String, category: PartCategory): Boolean =
        SYSTEM_WORDS[category]?.containsMatchIn(title) == true

    // Only offers from these stores are used.
    private val TRUSTED_STORES = listOf(
        "Newegg" to Regex("""\bnewegg\b""", RegexOption.IGNORE_CASE),
        "Best Buy" to Regex("""\bbest\s*buy\b""", RegexOption.IGNORE_CASE),
        "Amazon" to Regex("""\bamazon\b""", RegexOption.IGNORE_CASE),
        "Walmart" to Regex("""\bwalmart\b""", RegexOption.IGNORE_CASE),
        "eBay" to Regex("""\bebay\b""", RegexOption.IGNORE_CASE)
    )

    private val PRICE = Regex("""\$\s*(\d+(?:\.\d{1,2})?)""")

    fun matchingOffers(results: List<JSONObject>, model: String, mpn: String, category: PartCategory): List<Offer> =
        results.mapNotNull { json ->
            val title = json.text("title") ?: return@mapNotNull null
            if (looksLikeWholeSystem(title, category)) return@mapNotNull null
            val seller = json.text("source") ?: return@mapNotNull null
            val store = trustedStore(seller) ?: return@mapNotNull null
            if (!isMatch(title, model, mpn)) return@mapNotNull null
            val cents = parsePriceCents(json.text("price").orEmpty()) ?: return@mapNotNull null
            Offer(title, seller, store, cents, json.text("imageUrl"), json.text("link"))
        }

    /** Lowest price that isn't suspiciously cheap (under half the median). */
    fun chooseBest(offers: List<Offer>): Offer? {
        if (offers.isEmpty()) return null
        val sorted = offers.sortedBy { it.priceCents }
        val median = sorted[sorted.size / 2].priceCents
        return sorted.firstOrNull { it.priceCents * 2 >= median }
    }

    /** "Newegg.com - SenyTech Global" -> "Newegg"; null for stores not on the list. */
    fun trustedStore(seller: String): String? =
        TRUSTED_STORES.firstOrNull { (_, pattern) -> pattern.containsMatchIn(seller) }?.first

    /** "$1,299.99" -> 129999. */
    fun parsePriceCents(text: String): Long? {
        val match = PRICE.find(text.replace(",", "")) ?: return null
        return Math.round(match.groupValues[1].toDouble() * 100)
    }

    fun isMatch(title: String, model: String, mpn: String): Boolean {
        if (title.isBlank() || BLOCKED.containsMatchIn(title)) return false
        // Exact manufacturer part number in the title is the strongest proof.
        val compactMpn = compact(mpn)
        if (compactMpn.length >= 6 && compact(title).contains(compactMpn)) return true
        // Otherwise the main model number ("5600x", "z690") must appear,
        // and most of the model's words must be in the title.
        val titleTokens = tokens(title).toSet()
        val modelTokens = tokens(model)
        if (modelTokens.isEmpty()) return false
        val key = modelTokens.firstOrNull { token -> token.any(Char::isDigit) && token.length >= 3 }
        if (key != null && key !in titleTokens) return false
        val hits = modelTokens.count { it in titleTokens }
        return hits.toDouble() / modelTokens.size >= 0.6
    }

    private fun tokens(text: String): List<String> =
        text.lowercase()
            .replace(Regex("""(\d)(tb|gb|mb)\b"""), "\$1 \$2")   // "1tb" -> "1 tb"
            .replace(Regex("[^a-z0-9.]+"), " ").trim()
            .replace(Regex("""(\d)(tb|gb|mb|w)\b"""), "\$1 \$2")   // "1tb" -> "1 tb", "650w" -> "650 w"
            .split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun compact(text: String): String = text.lowercase().replace(Regex("[^a-z0-9]"), "")

    /** The trusted store names, in display order. */
    val STORE_NAMES: List<String> get() = TRUSTED_STORES.map { it.first }

    /** Cheapest believable offer from each trusted store, cheapest first. */
    fun bestPerStore(offers: List<Offer>): List<Offer> {
        if (offers.isEmpty()) return emptyList()
        val sorted = offers.sortedBy { it.priceCents }
        val median = sorted[sorted.size / 2].priceCents
        val believable = sorted.filter { it.priceCents * 2 >= median }  // drop suspiciously cheap
        val lowest = believable.firstOrNull()?.priceCents ?: return emptyList()
        return believable
            .filter { it.priceCents * 2 <= lowest * 5 }                  // drop > 2.5× the cheapest
            .groupBy { it.store }                                        // cheapest first inside each store
            .map { (_, storeOffers) -> storeOffers.first() }
            .sortedBy { it.priceCents }
    }

    // Stores ranked by how clean their product photos usually are (eBay last: often seller photos).
    private val IMAGE_STORE_ORDER = listOf("Newegg", "Best Buy", "Amazon", "Walmart", "eBay")

    /** Picks the photo from the best store, regardless of which store is cheapest. */
    fun bestImage(offers: List<Offer>): String? =
        offers
            .filter { !it.imageUrl.isNullOrBlank() }
            .minByOrNull { offer ->
                val rank = IMAGE_STORE_ORDER.indexOf(offer.store)
                if (rank == -1) Int.MAX_VALUE else rank
            }
            ?.imageUrl
}
