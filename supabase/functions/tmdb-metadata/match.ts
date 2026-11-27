// Pure title matching helpers. No network, no Deno APIs, so they are easy to test.

export type MediaKind = "movie" | "tv";

export const MIN_SIMILARITY = 0.85;
export const MAX_YEAR_DIFF = 1;
export const HIT_TTL_MS = 30 * 24 * 60 * 60 * 1000;
export const MISS_TTL_MS = 7 * 24 * 60 * 60 * 1000;

// A search result as TMDB returns it from /search/movie or /search/tv.
export interface SearchResult {
  id: number;
  title?: string | null;
  original_title?: string | null;
  name?: string | null;
  original_name?: string | null;
  release_date?: string | null;
  first_air_date?: string | null;
}

export interface MatchQuery {
  kind: MediaKind;
  title: string;
  year?: number | null;
}

export interface MatchResult {
  result: SearchResult;
  confidence: number;
}

const ARABIC_TATWEEL = /ـ/g;
const COMBINING_MARKS = /\p{M}/gu;
const PUNCTUATION_AND_SYMBOLS = /[\p{P}\p{S}]/gu;
const WHITESPACE = /\s+/g;

// Lowercase, strip accents, Arabic diacritics, tatweel, punctuation and symbols,
// fold common Arabic letter variants, and collapse whitespace.
export function normalizeTitle(input: string): string {
  return input
    .normalize("NFKD")
    .replace(COMBINING_MARKS, "")
    .replace(ARABIC_TATWEEL, "")
    .toLowerCase()
    .replace(/[آأإٱ]/g, "ا") // alef forms -> alef
    .replace(/ى/g, "ي") // alef maksura -> yeh
    .replace(/ة/g, "ه") // teh marbuta -> heh
    .replace(PUNCTUATION_AND_SYMBOLS, " ")
    .replace(WHITESPACE, " ")
    .trim();
}

function levenshtein(a: string, b: string): number {
  const left = Array.from(a);
  const right = Array.from(b);
  if (left.length === 0) return right.length;
  if (right.length === 0) return left.length;

  let previous = Array.from({ length: right.length + 1 }, (_, i) => i);
  for (let i = 1; i <= left.length; i++) {
    const current = [i];
    for (let j = 1; j <= right.length; j++) {
      const cost = left[i - 1] === right[j - 1] ? 0 : 1;
      current[j] = Math.min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost);
    }
    previous = current;
  }
  return previous[right.length];
}

// 1.0 for identical normalized titles, 0.0 for nothing in common.
export function titleSimilarity(a: string, b: string): number {
  const left = normalizeTitle(a);
  const right = normalizeTitle(b);
  if (left.length === 0 || right.length === 0) return 0;
  if (left === right) return 1;
  const longest = Math.max(Array.from(left).length, Array.from(right).length);
  return 1 - levenshtein(left, right) / longest;
}

// Unknown years never block a match.
export function yearsCompatible(a?: number | null, b?: number | null): boolean {
  if (a == null || b == null) return true;
  return Math.abs(a - b) <= MAX_YEAR_DIFF;
}

export function yearFromDate(date?: string | null): number | null {
  if (!date) return null;
  const year = Number.parseInt(date.slice(0, 4), 10);
  return Number.isFinite(year) && year > 0 ? year : null;
}

function candidateTitles(kind: MediaKind, result: SearchResult): string[] {
  const titles = kind === "movie"
    ? [result.title, result.original_title]
    : [result.name, result.original_name];
  return titles.filter((t): t is string => typeof t === "string" && t.length > 0);
}

function resultYear(kind: MediaKind, result: SearchResult): number | null {
  return yearFromDate(kind === "movie" ? result.release_date : result.first_air_date);
}

// Best accepted result, or null. Ties keep TMDB's order (its relevance ranking).
export function pickBestMatch(query: MatchQuery, results: readonly SearchResult[]): MatchResult | null {
  let best: MatchResult | null = null;
  for (const result of results) {
    if (!yearsCompatible(query.year, resultYear(query.kind, result))) continue;
    const score = Math.max(0, ...candidateTitles(query.kind, result).map((t) => titleSimilarity(query.title, t)));
    if (score < MIN_SIMILARITY) continue;
    if (!best || score > best.confidence) {
      best = { result, confidence: Number(score.toFixed(3)) };
    }
  }
  return best;
}

export function tmdbMatchKey(kind: MediaKind, tmdbId: number): string {
  return `tmdb:${kind}:${tmdbId}`;
}

// The "q2" prefix versions the search rules: misses cached before Arabic titles were searched
// in Arabic (and before altTitle) are simply never read again, so they get a fresh lookup.
export function queryMatchKey(kind: MediaKind, title: string, year?: number | null): string {
  return `q2:${normalizeTitle(title)}|${year ?? ""}|${kind}`;
}

export function matchKeyFor(item: { kind: MediaKind; title: string; year?: number | null; tmdbId?: number | null }): string {
  return item.tmdbId != null ? tmdbMatchKey(item.kind, item.tmdbId) : queryMatchKey(item.kind, item.title, item.year);
}

// Hits stay fresh for 30 days, misses for 7.
export function isFresh(row: { tmdb_id: number | null; fetched_at: string }, now: number): boolean {
  const fetchedAt = Date.parse(row.fetched_at);
  if (!Number.isFinite(fetchedAt)) return false;
  const ttl = row.tmdb_id == null ? MISS_TTL_MS : HIT_TTL_MS;
  return now - fetchedAt < ttl;
}
