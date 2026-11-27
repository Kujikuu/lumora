import { assert, assertEquals } from "jsr:@std/assert@1";
import {
  isFresh,
  matchKeyFor,
  normalizeTitle,
  pickBestMatch,
  titleSimilarity,
  yearsCompatible,
} from "./match.ts";
import type { SearchResult } from "./match.ts";

const inception: SearchResult = {
  id: 27205,
  title: "Inception",
  original_title: "Inception",
  release_date: "2010-07-15",
};

Deno.test("exact title and year match", () => {
  const match = pickBestMatch({ kind: "movie", title: "Inception", year: 2010 }, [inception]);
  assertEquals(match?.result.id, 27205);
  assertEquals(match?.confidence, 1);
});

Deno.test("Arabic title matches original_title", () => {
  const theMessage: SearchResult = {
    id: 46068,
    title: "The Message",
    original_title: "الرسالة",
    release_date: "1976-03-09",
  };
  // Provider titles often carry diacritics and a different alef form.
  const match = pickBestMatch({ kind: "movie", title: "الرِّسَالَة", year: 1976 }, [theMessage]);
  assertEquals(match?.result.id, 46068);
});

Deno.test("Arabic title matches tv name and folds letter variants", () => {
  const show: SearchResult = { id: 1, name: "باب الحارة", original_name: "باب الحارة", first_air_date: "2006-09-24" };
  const match = pickBestMatch({ kind: "tv", title: "بـاب الحاره", year: 2006 }, [show]);
  assertEquals(match?.result.id, 1);
});

Deno.test("year off by one is accepted", () => {
  const match = pickBestMatch({ kind: "movie", title: "Inception", year: 2011 }, [inception]);
  assertEquals(match?.result.id, 27205);
});

Deno.test("year off by two is rejected", () => {
  const match = pickBestMatch({ kind: "movie", title: "Inception", year: 2012 }, [inception]);
  assertEquals(match, null);
});

Deno.test("weak similarity is rejected", () => {
  const other: SearchResult = { id: 2, title: "Interstellar", original_title: "Interstellar", release_date: "2010-01-01" };
  assert(titleSimilarity("Inception", "Interstellar") < 0.85);
  assertEquals(pickBestMatch({ kind: "movie", title: "Inception", year: 2010 }, [other]), null);
});

Deno.test("best scoring result wins over an earlier weaker one", () => {
  const weaker: SearchResult = { id: 3, title: "Inceptions", release_date: "2010-01-01" };
  const match = pickBestMatch({ kind: "movie", title: "Inception", year: 2010 }, [weaker, inception]);
  assertEquals(match?.result.id, 27205);
});

Deno.test("unknown years never block a match", () => {
  assert(yearsCompatible(null, 2010));
  assert(yearsCompatible(2010, undefined));
  const noDate: SearchResult = { id: 27205, title: "Inception" };
  assertEquals(pickBestMatch({ kind: "movie", title: "Inception", year: 2010 }, [noDate])?.result.id, 27205);
});

Deno.test("normalizeTitle strips accents, punctuation and case", () => {
  assertEquals(normalizeTitle("  Amélie: Le Fabuleux-Destin!! "), "amelie le fabuleux destin");
  assertEquals(normalizeTitle("Spider-Man: No Way Home"), "spider man no way home");
});

Deno.test("match keys", () => {
  assertEquals(matchKeyFor({ kind: "movie", title: "Inception!", year: 2010 }), "q2:inception|2010|movie");
  assertEquals(matchKeyFor({ kind: "tv", title: "Dark", year: null }), "q2:dark||tv");
  assertEquals(matchKeyFor({ kind: "tv", title: "Dark", tmdbId: 70523 }), "tmdb:tv:70523");
});

Deno.test("freshness: hits 30 days, misses 7 days", () => {
  const now = Date.parse("2026-11-27T00:00:00Z");
  const daysAgo = (d: number) => new Date(now - d * 86_400_000).toISOString();
  assert(isFresh({ tmdb_id: 1, fetched_at: daysAgo(29) }, now));
  assert(!isFresh({ tmdb_id: 1, fetched_at: daysAgo(31) }, now));
  assert(isFresh({ tmdb_id: null, fetched_at: daysAgo(6) }, now));
  assert(!isFresh({ tmdb_id: null, fetched_at: daysAgo(8) }, now));
});
