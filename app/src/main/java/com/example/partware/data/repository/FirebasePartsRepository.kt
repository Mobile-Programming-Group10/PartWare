package com.example.partware.data.repository

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.example.partware.data.model.Part
import com.example.partware.data.model.PartCategory
import com.example.partware.data.model.PartSpecification
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.QuerySnapshot
import com.google.firebase.firestore.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads the catalog from Cloud Firestore. tools/upload_to_firestore.py packs each category into
 * a few large documents (catalog/CPU-1, catalog/MOTHERBOARD-1, ...), each holding its parts as JSON
 * text, so a full download costs ~10 reads instead of one read per part.
 *
 * The app first reads meta/catalog. If its version matches the one we last downloaded, the
 * catalog comes from Firestore's offline cache (no billed reads).
 */
class FirestorePartsRepository(
    private val firestore: FirebaseFirestore,
    private val prefs: SharedPreferences
) : PartsRepository {

    override val loadsAsynchronously = true

    override fun getParts(): List<Part> = emptyList() // async catalog loads through loadParts()

    override suspend fun loadParts(): List<Part> {
        val chunks = firestore.collection(CATALOG)
        val remoteVersion = runCatching {
            firestore.document(META).get(Source.SERVER).await().getLong("version")
        }.getOrNull() // null when offline or the catalog was never uploaded

        val cachedVersion = prefs.getLong(KEY_VERSION, NO_VERSION)
        val cacheIsCurrent = remoteVersion == null || remoteVersion == cachedVersion

        val snapshot: QuerySnapshot =
            (if (cacheIsCurrent) fromCache(chunks) else null)
                ?: chunks.get(Source.SERVER).await().also {
                    if (remoteVersion != null) prefs.edit { putLong(KEY_VERSION, remoteVersion) }
                }

        // Parsing ~8,000 parts takes a moment: do it off the main thread.
        val result = withContext(Dispatchers.Default) { snapshot.documents.flatMap(::partsIn) }
        // Empty means nothing was uploaded yet: let the fallback (bundled db) take over.
        check(result.isNotEmpty()) { "Firestore catalog is empty" }
        return result.sortedWith(compareBy({ it.brand }, { it.model }))
    }

    private suspend fun fromCache(chunks: CollectionReference) =
        runCatching { chunks.get(Source.CACHE).await() }.getOrNull()?.takeIf { !it.isEmpty }

    /** One chunk document -> its parts. */
    private fun partsIn(document: DocumentSnapshot): List<Part> {
        val category = PartCategory.entries.find { it.name == document.getString("category") }
            ?: return emptyList()
        val text = document.getString("parts") ?: return emptyList()
        val array = JSONArray(text)
        return List(array.length()) { array.getJSONObject(it) }.mapNotNull { toPart(it, category) }
    }

    private fun toPart(json: JSONObject, category: PartCategory): Part? {
        val id = json.optString("id").ifBlank { return null }
        val specs = json.optJSONObject("specs")
        // Android's JSONObject keeps the keys in the order they were written, so specs stay in display order.
        val specifications = specs?.keys()?.asSequence()
            ?.map { key -> PartSpecification(key, specs.optString(key)) }
            ?.toList()
            .orEmpty()
        return Part(
            id = id,
            brand = json.optString("brand"),
            model = json.optString("model"),
            category = category,
            priceCents = if (json.isNull("priceCents")) null else json.optLong("priceCents"),
            stock = -1, // retailer availability not yet integrated
            specifications = specifications
        )
    }

    private companion object {
        const val CATALOG = "catalog"
        const val META = "meta/catalog"
        const val KEY_VERSION = "catalog_version"
        const val NO_VERSION = -1L
    }
}

/** Tries the cloud catalog first; if it fails (first launch offline, empty, error) uses the bundled db. */
class FallbackPartsRepository(
    private val primary: PartsRepository,
    private val fallback: PartsRepository
) : PartsRepository {
    override val loadsAsynchronously = true
    override fun getParts(): List<Part> = emptyList()
    override suspend fun loadParts(): List<Part> =
        runCatching { primary.loadParts() }
            .onSuccess { Log.d("PartWare", "Catalog loaded from Firestore: ${it.size} parts") }
            .getOrElse { error ->
                Log.w("PartWare", "Firestore failed, using local database instead", error)
                fallback.loadParts()
            }
}