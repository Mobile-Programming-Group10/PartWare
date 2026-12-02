package com.example.partware.data.repository

import android.content.SharedPreferences
import androidx.core.content.edit
import com.example.partware.data.model.Part
import com.example.partware.data.model.PartCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One Amazon listing that matches the part. */
data class AmazonOffer(val title: String, val priceCents: Long, val url: String?, val photo: String?)

/**
 * Amazon prices from the Real-Time Amazon Data API (RapidAPI, same key as Google Shopping).
 * Only used for the details screen and cached for 24 hours, to save the small free quota.
 */
class AmazonPriceRepository(
    private val apiKey: String,
    private val cache: SharedPreferences,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    /** The best matching new Amazon listing, or null when Amazon doesn't have this part. */
    suspend fun getOffer(part: Part): AmazonOffer? = withContext(Dispatchers.IO) {
        readCache(part.id)?.let { cached -> return@withContext cached.offer }

        val mpn = part.specifications
            .firstOrNull { it.label.equals("MPN", ignoreCase = true) }
            ?.value?.trim().orEmpty()
        // One search only (to save quota): part number for vague names, model name otherwise.
        val query = if (part.category in setOf(PartCategory.RAM, PartCategory.GPU, PartCategory.STORAGE) && mpn.isNotBlank())
            mpn else part.model

        // Same rules as Google Shopping: right model, not a whole PC, not used/refurbished.
        // Amazon lists the most relevant results first, so the first match is the one we want.
        val offer = search(query).firstNotNullOfOrNull { json ->
            val title = json.text("product_title") ?: return@firstNotNullOfOrNull null
            if (PriceMatcher.looksLikeWholeSystem(title, part.category)) return@firstNotNullOfOrNull null
            if (!PriceMatcher.isMatch(title, part.model, mpn)) return@firstNotNullOfOrNull null
            val cents = PriceMatcher.parsePriceCents(json.text("product_price").orEmpty())
                ?: return@firstNotNullOfOrNull null
            AmazonOffer(title, cents, json.text("product_url"), json.text("product_photo"))
        }
        writeCache(part.id, offer)
        offer
    }

    private fun search(query: String): List<JSONObject> {
        val url = "https://$HOST/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("page", "1")
            .addQueryParameter("country", "US")
            .addQueryParameter("product_condition", "NEW")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("x-rapidapi-key", apiKey)
            .header("x-rapidapi-host", HOST)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Amazon price error (${response.code})")
            val body = response.body?.string().orEmpty()
            val products = JSONObject(body).optJSONObject("data")?.optJSONArray("products")
                ?: return emptyList()
            return List(products.length()) { products.getJSONObject(it) }
        }
    }

    // ---------- 24-hour cache (also remembers "not on Amazon") ----------

    private class Cached(val offer: AmazonOffer?)

    private fun readCache(partId: String): Cached? {
        val raw = cache.getString("amazon1:$partId", null) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (System.currentTimeMillis() - json.optLong("checkedAtMillis") > CACHE_MILLIS) return null
        if (!json.optBoolean("found")) return Cached(null)
        return Cached(
            AmazonOffer(
                title = json.text("title").orEmpty(),
                priceCents = json.optLong("priceCents"),
                url = json.text("url"),
                photo = json.text("photo")
            )
        )
    }

    private fun writeCache(partId: String, offer: AmazonOffer?) {
        val json = JSONObject()
            .put("checkedAtMillis", System.currentTimeMillis())
            .put("found", offer != null)
        if (offer != null) {
            json.put("title", offer.title)
                .put("priceCents", offer.priceCents)
                .putOpt("url", offer.url)
                .putOpt("photo", offer.photo)
        }
        cache.edit { putString("amazon1:$partId", json.toString()) }
    }

    private companion object {
        const val HOST = "real-time-amazon-data.p.rapidapi.com"
        const val CACHE_MILLIS = 24L * 60 * 60 * 1000
    }
}

/** Missing or JSON-null text becomes null. */
private fun JSONObject.text(key: String): String? =
    if (isNull(key)) null else optString(key).ifBlank { null }