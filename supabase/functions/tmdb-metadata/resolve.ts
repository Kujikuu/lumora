// Turns one request item into cache rows using a TmdbClient. No database access here.

import { pickBestMatch, queryMatchKey, tmdbMatchKey } from "./match.ts";
import type { MediaKind } from "./match.ts";
import { detailsToRow, missRow } from "./tmdb.ts";
import type { MetadataRow, TmdbClient, TmdbDetails } from "./tmdb.ts";
import type { Language, RequestItem } from "./validate.ts";

export interface Resolution {
  // The row answering this item (a hit or a cached miss) in the requested language.
  row: MetadataRow;
  // Every row worth upserting, including `row`, the tmdb:<kind>:<id> alias and any
  // English rows fetched as a side effect of the Arabic overview fallback.
  rowsToStore: MetadataRow[];
}

interface Found {
  id: number;
  confidence: number;
}

async function findBySearch(client: TmdbClient, item: RequestItem, language: Language): Promise<Found | null> {
  const query = { kind: item.kind, title: item.title, year: item.year };
  const withYear = await client.search(item.kind, item.title, item.year, language);
  let best = pickBestMatch(query, withYear);
  // TMDB's year filter is exact, so a provider year that is off by one can hide the
  // right title. Search again without it; pickBestMatch still enforces +-1 year.
  if (!best && item.year != null) {
    best = pickBestMatch(query, await client.search(item.kind, item.title, null, language));
  }
  return best ? { id: best.result.id, confidence: best.confidence } : null;
}

function buildRows(
  kind: MediaKind,
  details: TmdbDetails,
  keys: string[],
  language: Language,
  confidence: number,
  fetchedAt: string,
  fallbackOverview: string | null,
): MetadataRow[] {
  return keys.map((matchKey) =>
    detailsToRow(kind, details, { matchKey, language, confidence, fetchedAt, fallbackOverview })
  );
}

export async function resolveItem(
  client: TmdbClient,
  item: RequestItem,
  language: Language,
  fetchedAt: string,
): Promise<Resolution> {
  const requestKey = item.tmdbId != null
    ? tmdbMatchKey(item.kind, item.tmdbId)
    : queryMatchKey(item.kind, item.title, item.year);

  const found: Found | null = item.tmdbId != null
    ? { id: item.tmdbId, confidence: 1 }
    : await findBySearch(client, item, language);

  const details = found ? await client.details(item.kind, found.id, language) : null;
  if (!found || !details) {
    const miss = missRow(requestKey, language, item.kind, fetchedAt);
    return { row: miss, rowsToStore: [miss] };
  }

  const keys = [...new Set([requestKey, tmdbMatchKey(item.kind, details.id)])];
  const rowsToStore: MetadataRow[] = [];
  let fallbackOverview: string | null = null;

  if (language === "ar" && !details.overview?.trim()) {
    const english = await client.details(item.kind, details.id, "en");
    if (english) {
      fallbackOverview = english.overview?.trim() || null;
      rowsToStore.push(...buildRows(item.kind, english, keys, "en", found.confidence, fetchedAt, null));
    }
  }

  const rows = buildRows(item.kind, details, keys, language, found.confidence, fetchedAt, fallbackOverview);
  return { row: rows[0], rowsToStore: [...rows, ...rowsToStore] };
}

// Runs `task` over `inputs` with at most `limit` in flight. Results keep input order.
export async function mapWithConcurrency<T, R>(
  inputs: readonly T[],
  limit: number,
  task: (input: T, index: number) => Promise<R>,
): Promise<R[]> {
  const results = new Array<R>(inputs.length);
  let next = 0;
  async function worker(): Promise<void> {
    while (next < inputs.length) {
      const index = next++;
      results[index] = await task(inputs[index], index);
    }
  }
  await Promise.all(Array.from({ length: Math.min(limit, inputs.length) }, worker));
  return results;
}
