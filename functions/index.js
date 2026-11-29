/**
 * PartWare backend: getPrice(partId)
 *
 * The app calls this when the user opens a part's details. It returns the price,
 * store, image and listing link from Google Shopping (via RapidAPI), and saves the
 * answer in Firestore (prices/{partId}) so nobody calls the API again for 24 hours.
 * The RapidAPI key lives in the RAPIDAPI_KEY secret, never in the app.
 */
const { onCall, HttpsError } = require("firebase-functions/v2/https");
const { defineSecret } = require("firebase-functions/params");
const logger = require("firebase-functions/logger");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore, Timestamp } = require("firebase-admin/firestore");

initializeApp();
const db = getFirestore();
const RAPIDAPI_KEY = defineSecret("RAPIDAPI_KEY");

const RAPIDAPI_HOST = "google-search-master.p.rapidapi.com";
const CACHE_HOURS = 24;

// Only offers from these stores are used. "source" looks like "Newegg.com - SenyTech Global".
const TRUSTED_STORES = [
  { name: "Newegg", pattern: /\bnewegg\b/i },
  { name: "Best Buy", pattern: /\bbest\s*buy\b/i },
  { name: "Amazon", pattern: /\bamazon\b/i },
  { name: "Walmart", pattern: /\bwalmart\b/i },
  { name: "eBay", pattern: /\bebay\b/i },
];

// Listings we never want to show as "the price" of a new part.
const BLOCKED = /\b(bundle|combo|multi-?pack|used|refurbished|renewed|open[- ]box|for parts|pre-?owned|tray)\b/i;

exports.getPrice = onCall(
  { secrets: [RAPIDAPI_KEY], maxInstances: 5, timeoutSeconds: 30 },
  async (request) => {
    // 1. Only accept real part ids from our catalog (cpu-1, ram-42, motherboard-7...).
    const partId = request.data && request.data.partId;
    if (typeof partId !== "string" || !/^(cpu|ram|motherboard)-\d+$/.test(partId)) {
      throw new HttpsError("invalid-argument", "A valid partId is required.");
    }
    const partSnap = await db.collection("parts").doc(partId).get();
    if (!partSnap.exists) throw new HttpsError("not-found", "Unknown part.");
    const part = partSnap.data();

    // 2. Cache: reuse a price checked in the last 24 hours (0 API calls).
    const priceRef = db.collection("prices").doc(partId);
    const cached = await priceRef.get();
    if (cached.exists) {
      const checkedAt = cached.get("checkedAt");
      if (checkedAt && Date.now() - checkedAt.toMillis() < CACHE_HOURS * 3600 * 1000) {
        return toResponse(cached.data(), true);
      }
    }

    // 3. Ask Google Shopping. RAM model names are vague, so RAM searches by MPN first.
    const queries = part.category === "RAM" ? [part.mpn, part.model] : [part.model, part.mpn];
    let choice = { best: null, compared: 0 };
    for (const query of queries.filter(Boolean)) {
      choice = chooseOffer(await searchShopping(query), part);
      if (choice.best) break;
    }

    // 4. Save the answer (also "not found", so we don't search again for 24h).
    const best = choice.best;
    const result = best
      ? {
          found: true,
          priceCents: best.priceCents,
          store: best.storeName,
          seller: best.source || null,
          title: best.title,
          imageUrl: best.imageUrl || null,
          listingUrl: best.link || null,
          offersCompared: choice.compared,
          checkedAt: Timestamp.now(),
        }
      : { found: false, checkedAt: Timestamp.now() };
    await priceRef.set(result);
    return toResponse(result, false);
  }
);

/** Calls the RapidAPI Google Shopping endpoint and returns its list of offers. */
async function searchShopping(query) {
  const url = new URL(`https://${RAPIDAPI_HOST}/shopping`);
  url.search = new URLSearchParams({ q: query, gl: "us", hl: "en", num: "20", page: "1", autocorrect: "true" });
  let response;
  try {
    response = await fetch(url, {
      headers: { "x-rapidapi-key": RAPIDAPI_KEY.value(), "x-rapidapi-host": RAPIDAPI_HOST },
      signal: AbortSignal.timeout(10000),
    });
  } catch (error) {
    logger.error("Shopping request failed", error);
    throw new HttpsError("unavailable", "Price service is not reachable right now.");
  }
  if (!response.ok) {
    // 429 = monthly quota used up, 401/403 = key or subscription problem.
    logger.error("Shopping API error", { status: response.status, query });
    throw new HttpsError("unavailable", `Price service error (${response.status}).`);
  }
  const body = await response.json();
  return Array.isArray(body.shopping) ? body.shopping : [];
}

// ---------- matching: is this listing really our part? ----------

const tokens = (s) => String(s).toLowerCase().replace(/[^a-z0-9.]+/g, " ").trim().split(/\s+/).filter(Boolean);
const compact = (s) => String(s).toLowerCase().replace(/[^a-z0-9]/g, "");

/** "$1,299.99" -> 129999. Returns null for anything that isn't a dollar price. */
function parsePriceCents(text) {
  if (typeof text !== "string" || !text.includes("$")) return null;
  const match = text.replace(/,/g, "").match(/\$\s*(\d+(?:\.\d{1,2})?)/);
  return match ? Math.round(parseFloat(match[1]) * 100) : null;
}

function isMatch(offer, part) {
  const title = String(offer.title || "");
  if (!title || BLOCKED.test(title)) return false;
  // Exact manufacturer part number in the title is the strongest proof.
  if (part.mpn && compact(part.mpn).length >= 6 && compact(title).includes(compact(part.mpn))) return true;
  // Otherwise: the main model number (e.g. "5600x", "z690") must appear,
  // and most of the model's words must be in the title.
  const titleTokens = new Set(tokens(title));
  const modelTokens = tokens(part.model);
  const key = modelTokens.find((t) => /\d/.test(t) && t.length >= 3);
  if (key && !titleTokens.has(key)) return false;
  const hits = modelTokens.filter((t) => titleTokens.has(t)).length;
  return modelTokens.length > 0 && hits / modelTokens.length >= 0.6;
}

/** "Newegg.com - SenyTech Global" -> "Newegg". Returns null for stores not on the list. */
function trustedStore(source) {
  const store = TRUSTED_STORES.find((t) => t.pattern.test(String(source || "")));
  return store ? store.name : null;
}

/** Lowest believable price from a trusted store; ignores listings under half the median. */
function chooseOffer(offers, part) {
  const matches = offers
    .filter((offer) => trustedStore(offer.source))
    .filter((offer) => isMatch(offer, part))
    .map((offer) => ({ ...offer, storeName: trustedStore(offer.source), priceCents: parsePriceCents(offer.price) }))
    .filter((offer) => offer.priceCents && offer.priceCents > 0)
    .sort((a, b) => a.priceCents - b.priceCents);
  if (matches.length === 0) return { best: null, compared: 0 };
  const median = matches[Math.floor(matches.length / 2)].priceCents;
  const believable = matches.filter((offer) => offer.priceCents >= median * 0.5);
  return { best: believable[0], compared: matches.length };
}

/** What the app receives. Timestamps become plain milliseconds. */
function toResponse(data, fromCache) {
  return {
    found: data.found === true,
    priceCents: data.priceCents ?? null,
    store: data.store ?? null,
    seller: data.seller ?? null,
    title: data.title ?? null,
    imageUrl: data.imageUrl ?? null,
    listingUrl: data.listingUrl ?? null,
    offersCompared: data.offersCompared ?? 0,
    checkedAtMillis: data.checkedAt ? data.checkedAt.toMillis() : null,
    fromCache,
  };
}