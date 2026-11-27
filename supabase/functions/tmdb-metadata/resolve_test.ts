import { assertEquals } from "jsr:@std/assert@1";
import { mapWithConcurrency, resolveItem, searchLanguageFor } from "./resolve.ts";
import { pickTrailerKey } from "./tmdb.ts";
import type { TmdbClient, TmdbDetails } from "./tmdb.ts";
import type { SearchResult } from "./match.ts";
import { validateRequest } from "./validate.ts";

const NOW = "2026-11-27T00:00:00.000Z";

function fakeClient(
  searches: (year: number | null) => SearchResult[],
  details: Record<string, TmdbDetails | null>,
): TmdbClient & { calls: string[] } {
  const calls: string[] = [];
  return {
    calls,
    search(kind, title, year, language) {
      calls.push(`search:${kind}:${title}:${year}:${language}`);
      return Promise.resolve(searches(year));
    },
    details(kind, id, language) {
      calls.push(`details:${kind}:${id}:${language}`);
      return Promise.resolve(details[`${id}:${language}`] ?? null);
    },
  };
}

const arDetails: TmdbDetails = {
  id: 27205,
  title: "استهلال",
  overview: "",
  poster_path: "/p.jpg",
  backdrop_path: "/b.jpg",
  vote_average: 8.4,
  release_date: "2010-07-15",
  runtime: 148,
  genres: [{ name: "حركة" }],
  credits: { cast: [{ name: "Leonardo DiCaprio", character: "Cobb", profile_path: "/l.jpg", order: 0 }] },
  videos: {
    results: [
      { site: "YouTube", type: "Teaser", key: "teaser", official: true },
      { site: "YouTube", type: "Trailer", key: "fan", official: false },
      { site: "YouTube", type: "Trailer", key: "official", official: true },
    ],
  },
};
const enDetails: TmdbDetails = { ...arDetails, title: "Inception", overview: "A thief who steals secrets." };

Deno.test("search hit stores query key and tmdb alias, Arabic overview falls back to English", async () => {
  const client = fakeClient(
    () => [{ id: 27205, title: "استهلال", original_title: "Inception", release_date: "2010-07-15" }],
    { "27205:ar": arDetails, "27205:en": enDetails },
  );
  const result = await resolveItem(client, { kind: "movie", title: "Inception", year: 2010, tmdbId: null, altTitle: null }, "ar", NOW);

  assertEquals(result.row.match_key, "q2:inception|2010|movie");
  assertEquals(result.row.tmdb_id, 27205);
  assertEquals(result.row.title, "استهلال");
  assertEquals(result.row.overview, "A thief who steals secrets.");
  assertEquals(result.row.trailer_key, "official");
  assertEquals(result.row.cast, [{ name: "Leonardo DiCaprio", character: "Cobb", profile_path: "/l.jpg" }]);
  assertEquals(
    result.rowsToStore.map((r) => `${r.match_key}|${r.language}`).sort(),
    ["q2:inception|2010|movie|ar", "q2:inception|2010|movie|en", "tmdb:movie:27205|ar", "tmdb:movie:27205|en"],
  );
});

Deno.test("year off by one is found by the second search without a year", async () => {
  const client = fakeClient(
    (year) => year == null ? [{ id: 27205, title: "Inception", release_date: "2010-07-15" }] : [],
    { "27205:en": enDetails },
  );
  const result = await resolveItem(client, { kind: "movie", title: "Inception", year: 2011, tmdbId: null, altTitle: null }, "en", NOW);
  assertEquals(result.row.tmdb_id, 27205);
  assertEquals(client.calls.filter((c) => c.startsWith("search")).length, 2);
});

Deno.test("no acceptable result stores a miss", async () => {
  const client = fakeClient(() => [{ id: 1, title: "Something Else" }], {});
  const result = await resolveItem(client, { kind: "movie", title: "Inception", year: null, tmdbId: null, altTitle: null }, "en", NOW);
  assertEquals(result.row.tmdb_id, null);
  assertEquals(result.rowsToStore.length, 1);
  assertEquals(client.calls.some((c) => c.startsWith("details")), false);
});

Deno.test("direct tmdbId skips search", async () => {
  const client = fakeClient(() => [], { "27205:en": enDetails });
  const result = await resolveItem(client, { kind: "movie", title: "x", year: null, tmdbId: 27205, altTitle: null }, "en", NOW);
  assertEquals(result.row.match_key, "tmdb:movie:27205");
  assertEquals(result.row.confidence, 1);
  assertEquals(client.calls, ["details:movie:27205:en"]);
});

Deno.test("trailer falls back to any YouTube trailer", () => {
  assertEquals(pickTrailerKey([{ site: "Vimeo", type: "Trailer", key: "v" }, { site: "YouTube", type: "Trailer", key: "y" }]), "y");
  assertEquals(pickTrailerKey(undefined), null);
});

Deno.test("mapWithConcurrency keeps order and caps parallelism", async () => {
  let inFlight = 0;
  let peak = 0;
  const out = await mapWithConcurrency([1, 2, 3, 4, 5, 6, 7, 8, 9], 4, async (n) => {
    inFlight++;
    peak = Math.max(peak, inFlight);
    await new Promise((r) => setTimeout(r, 5));
    inFlight--;
    return n * 2;
  });
  assertEquals(out, [2, 4, 6, 8, 10, 12, 14, 16, 18]);
  assertEquals(peak, 4);
});

Deno.test("request validation", () => {
  assertEquals(validateRequest({ language: "ar", items: [{ kind: "movie", title: " Inception ", year: 2010 }] }), {
    ok: true,
    value: { language: "ar", items: [{ kind: "movie", title: "Inception", year: 2010, tmdbId: null, altTitle: null }] },
  });
  assertEquals(validateRequest({ language: "fr", items: [] }).ok, false);
  assertEquals(validateRequest({ language: "en", items: [{ kind: "show", title: "x" }] }).ok, false);
  assertEquals(validateRequest({ language: "en", items: [{ kind: "tv", title: "" }] }).ok, false);
  assertEquals(validateRequest({ language: "en", items: [{ kind: "tv", title: "x", year: 20.5 }] }).ok, false);
  assertEquals(validateRequest({ language: "en", items: [{ kind: "tv", title: "x", tmdbId: -1 }] }).ok, false);
  assertEquals(validateRequest({ language: "en", items: Array(41).fill({ kind: "tv", title: "x" }) }).ok, false);
  assertEquals(validateRequest(null).ok, false);
});

Deno.test("an Arabic title is searched in Arabic, a Latin one in the requested language", () => {
  assertEquals(searchLanguageFor("المينيون والوحوش", "en"), "ar");
  assertEquals(searchLanguageFor("Inception", "en"), "en");
  assertEquals(searchLanguageFor("Inception", "ar"), "ar");
});

Deno.test("altTitle is tried when the main title finds nothing", async () => {
  const searches: Array<{ title: string; language: string }> = [];
  const qafla: SearchResult = { id: 99, title: "قفلة", original_title: "قفلة", release_date: "2024-01-01" };
  const client: TmdbClient = {
    search(_kind, title, _year, language) {
      searches.push({ title, language });
      return Promise.resolve(title === "قفلة" ? [qafla] : []);
    },
    details(_kind, id) {
      return Promise.resolve({ id, title: "Qafla", overview: "Plot", genres: [], credits: { cast: [] }, videos: { results: [] } } as unknown as TmdbDetails);
    },
  };

  const result = await resolveItem(client, { kind: "movie", title: "Qafla", altTitle: "قفلة", year: 2024, tmdbId: null }, "en", NOW);

  assertEquals(result.row.tmdb_id, 99);
  assertEquals(searches.some((s) => s.title === "قفلة" && s.language === "ar"), true);
});
