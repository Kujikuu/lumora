// TMDB client plus pure mapping from TMDB details to a media_metadata row.

import type { MediaKind, SearchResult } from "./match.ts";
import { yearFromDate } from "./match.ts";
import type { Language } from "./validate.ts";

const TMDB_BASE = "https://api.themoviedb.org/3";
const REQUEST_TIMEOUT_MS = 8_000;
const MAX_CAST = 10;

export const TMDB_LOCALE: Record<Language, string> = { ar: "ar-SA", en: "en-US" };

// Thrown for failures that should not be cached as a miss (network, 5xx, 429, auth).
export class TmdbUnavailableError extends Error {}

export interface CastMember {
  name: string;
  character: string | null;
  profile_path: string | null;
}

export interface MetadataRow {
  match_key: string;
  language: Language;
  tmdb_id: number | null;
  media_type: MediaKind;
  title: string | null;
  overview: string | null;
  poster_path: string | null;
  backdrop_path: string | null;
  vote_average: number | null;
  release_year: number | null;
  runtime: number | null;
  genres: string[];
  cast: CastMember[];
  trailer_key: string | null;
  confidence: number | null;
  fetched_at: string;
}

interface TmdbVideo {
  site?: string;
  type?: string;
  official?: boolean;
  key?: string;
  iso_639_1?: string | null;
}

export interface TmdbDetails {
  id: number;
  title?: string;
  name?: string;
  original_title?: string;
  original_name?: string;
  overview?: string | null;
  poster_path?: string | null;
  backdrop_path?: string | null;
  vote_average?: number | null;
  release_date?: string | null;
  first_air_date?: string | null;
  runtime?: number | null;
  episode_run_time?: number[] | null;
  genres?: { name?: string }[];
  credits?: { cast?: { name?: string; character?: string | null; profile_path?: string | null; order?: number }[] };
  videos?: { results?: TmdbVideo[] };
}

export interface TmdbClient {
  search(kind: MediaKind, title: string, year: number | null, language: Language): Promise<SearchResult[]>;
  details(kind: MediaKind, id: number, language: Language): Promise<TmdbDetails | null>;
}

// TMDB_API_KEY may be a v4 read access token (a JWT, sent as Bearer) or a v3 api key.
export function createTmdbClient(apiKey: string, fetchFn: typeof fetch = fetch): TmdbClient {
  const isBearer = apiKey.split(".").length === 3;

  async function get(path: string, params: Record<string, string>): Promise<unknown | null> {
    const url = new URL(`${TMDB_BASE}${path}`);
    for (const [key, value] of Object.entries(params)) url.searchParams.set(key, value);
    if (!isBearer) url.searchParams.set("api_key", apiKey);

    let response: Response;
    try {
      response = await fetchFn(url, {
        headers: {
          accept: "application/json",
          ...(isBearer ? { authorization: `Bearer ${apiKey}` } : {}),
        },
        signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
      });
    } catch (error) {
      throw new TmdbUnavailableError(`network: ${error instanceof Error ? error.message : String(error)}`);
    }
    if (response.status === 404) {
      await response.body?.cancel();
      return null;
    }
    if (!response.ok) {
      await response.body?.cancel();
      throw new TmdbUnavailableError(`http ${response.status} on ${path}`);
    }
    return await response.json();
  }

  return {
    async search(kind, title, year, language) {
      const params: Record<string, string> = {
        query: title,
        language: TMDB_LOCALE[language],
        include_adult: "false",
        page: "1",
      };
      if (year != null) params[kind === "movie" ? "year" : "first_air_date_year"] = String(year);
      const body = await get(`/search/${kind}`, params) as { results?: SearchResult[] } | null;
      return Array.isArray(body?.results) ? body.results : [];
    },
    async details(kind, id, language) {
      const body = await get(`/${kind}/${id}`, {
        language: TMDB_LOCALE[language],
        append_to_response: "credits,videos",
        include_video_language: `${language},en,null`,
      });
      return body as TmdbDetails | null;
    },
  };
}

// First official YouTube trailer; falls back to any YouTube trailer.
export function pickTrailerKey(videos: readonly TmdbVideo[] | undefined): string | null {
  const youtubeTrailers = (videos ?? []).filter((v) => v.site === "YouTube" && v.type === "Trailer" && v.key);
  const official = youtubeTrailers.find((v) => v.official === true);
  return (official ?? youtubeTrailers[0])?.key ?? null;
}

function textOrNull(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed ? trimmed : null;
}

export function detailsToRow(
  kind: MediaKind,
  details: TmdbDetails,
  meta: { matchKey: string; language: Language; confidence: number; fetchedAt: string; fallbackOverview?: string | null },
): MetadataRow {
  const runtime = kind === "movie" ? details.runtime : details.episode_run_time?.[0];
  const cast = [...(details.credits?.cast ?? [])]
    .filter((c) => typeof c.name === "string" && c.name.length > 0)
    .sort((a, b) => (a.order ?? 0) - (b.order ?? 0))
    .slice(0, MAX_CAST)
    .map((c) => ({ name: c.name as string, character: textOrNull(c.character), profile_path: c.profile_path ?? null }));

  return {
    match_key: meta.matchKey,
    language: meta.language,
    tmdb_id: details.id,
    media_type: kind,
    title: textOrNull(kind === "movie" ? details.title : details.name)
      ?? textOrNull(kind === "movie" ? details.original_title : details.original_name),
    overview: textOrNull(details.overview) ?? textOrNull(meta.fallbackOverview),
    poster_path: details.poster_path ?? null,
    backdrop_path: details.backdrop_path ?? null,
    vote_average: typeof details.vote_average === "number" ? details.vote_average : null,
    release_year: yearFromDate(kind === "movie" ? details.release_date : details.first_air_date),
    runtime: typeof runtime === "number" && runtime > 0 ? runtime : null,
    genres: (details.genres ?? []).map((g) => g.name).filter((n): n is string => typeof n === "string" && n.length > 0),
    cast,
    trailer_key: pickTrailerKey(details.videos?.results),
    confidence: meta.confidence,
    fetched_at: meta.fetchedAt,
  };
}

export function missRow(matchKey: string, language: Language, kind: MediaKind, fetchedAt: string): MetadataRow {
  return {
    match_key: matchKey,
    language,
    tmdb_id: null,
    media_type: kind,
    title: null,
    overview: null,
    poster_path: null,
    backdrop_path: null,
    vote_average: null,
    release_year: null,
    runtime: null,
    genres: [],
    cast: [],
    trailer_key: null,
    confidence: null,
    fetched_at: fetchedAt,
  };
}
