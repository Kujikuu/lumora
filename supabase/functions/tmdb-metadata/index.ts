// TMDB metadata for the TV app, with a shared cache in public.media_metadata.
//
// POST { language: "ar" | "en", items: [{ kind, title, year?, tmdbId? }] }  (max 40 items)
// ->   { success, data: [{ index, matched, tmdbId, title, ... }], error }
//
// The TMDB key lives only in the TMDB_API_KEY function secret. The caller must be a
// signed-in user; the cache is written with the service role.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2.49.1";
import { corsHeaders, jsonResponse } from "../_shared/cors.ts";
import { isFresh, matchKeyFor } from "./match.ts";
import { mapWithConcurrency, resolveItem } from "./resolve.ts";
import { createTmdbClient, TmdbUnavailableError } from "./tmdb.ts";
import type { MetadataRow } from "./tmdb.ts";
import { validateRequest } from "./validate.ts";
import type { Language, RequestItem } from "./validate.ts";

const TMDB_CONCURRENCY = 4;
const MAX_ITEMS_PER_WINDOW = 300;
const RATE_LIMIT_WINDOW_MS = 60_000;
const rateLimitBuckets = new Map<string, { count: number; resetAt: number }>();

// Best effort only: buckets live in this worker's memory, like exchange-activation-session.
function takeRateLimit(userId: string, items: number): boolean {
  const now = Date.now();
  const bucket = rateLimitBuckets.get(userId);
  if (!bucket || now >= bucket.resetAt) {
    rateLimitBuckets.set(userId, { count: items, resetAt: now + RATE_LIMIT_WINDOW_MS });
    return items <= MAX_ITEMS_PER_WINDOW;
  }
  if (bucket.count + items > MAX_ITEMS_PER_WINDOW) return false;
  rateLimitBuckets.set(userId, { count: bucket.count + items, resetAt: bucket.resetAt });
  return true;
}

function errorResponse(error: string, status: number): Response {
  return jsonResponse({ success: false, data: null, error }, status);
}

function log(event: string, detail: Record<string, unknown>) {
  console.warn(JSON.stringify({ event, ...detail }));
}

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

interface CastOut {
  name: string;
  character: string | null;
  profilePath: string | null;
}

function toResponseItem(index: number, row: MetadataRow | null) {
  const matched = row?.tmdb_id != null;
  return {
    index,
    matched,
    tmdbId: matched ? row!.tmdb_id : null,
    title: matched ? row!.title : null,
    overview: matched ? row!.overview : null,
    posterPath: matched ? row!.poster_path : null,
    backdropPath: matched ? row!.backdrop_path : null,
    voteAverage: matched && row!.vote_average != null ? Number(row!.vote_average) : null,
    releaseYear: matched ? row!.release_year : null,
    runtime: matched ? row!.runtime : null,
    genres: matched ? row!.genres ?? [] : [],
    cast: matched
      ? (row!.cast ?? []).map((c): CastOut => ({
        name: c.name,
        character: c.character ?? null,
        profilePath: c.profile_path ?? null,
      }))
      : [],
    trailerKey: matched ? row!.trailer_key : null,
  };
}

// Last row wins per (match_key, language) so one upsert never hits the same key twice.
function dedupeRows(rows: MetadataRow[]): MetadataRow[] {
  return [...new Map(rows.map((r) => [`${r.match_key}\u0000${r.language}`, r])).values()];
}

async function handle(req: Request): Promise<Response> {
  const supabaseUrl = Deno.env.get("SUPABASE_URL");
  const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const tmdbApiKey = Deno.env.get("TMDB_API_KEY");
  if (!supabaseUrl || !serviceRoleKey || !tmdbApiKey) {
    log("tmdb_metadata_misconfigured", { tmdbKey: Boolean(tmdbApiKey) });
    return errorResponse("server_misconfigured", 500);
  }

  const admin = createClient(supabaseUrl, serviceRoleKey, {
    auth: { autoRefreshToken: false, persistSession: false },
  });

  // verify_jwt already rejects bad tokens at the gateway; this also rejects the anon key
  // and gives us the user id for rate limiting.
  const jwt = req.headers.get("authorization")?.replace(/^Bearer\s+/i, "") ?? "";
  const { data: userData, error: userError } = jwt
    ? await admin.auth.getUser(jwt)
    : { data: { user: null }, error: null };
  if (userError || !userData.user) {
    return errorResponse("unauthorized", 401);
  }

  const body = await req.json().catch(() => undefined);
  const parsed = validateRequest(body);
  if (!parsed.ok) {
    return errorResponse(parsed.error, 400);
  }
  const { language, items } = parsed.value;

  if (!takeRateLimit(userData.user.id, items.length)) {
    log("tmdb_metadata_rate_limited", { user: userData.user.id.slice(0, 8), items: items.length });
    return errorResponse("rate_limited", 429);
  }

  const data = await lookup(admin, createTmdbClient(tmdbApiKey), language, items);
  return jsonResponse({ success: true, data, error: null });
}

async function lookup(
  admin: ReturnType<typeof createClient>,
  tmdb: ReturnType<typeof createTmdbClient>,
  language: Language,
  items: RequestItem[],
) {
  const keys = items.map(matchKeyFor);
  const uniqueKeys = [...new Set(keys)];
  const answers = new Map<string, MetadataRow | null>();

  if (uniqueKeys.length > 0) {
    const { data: cached, error } = await admin
      .from("media_metadata")
      .select("*")
      .eq("language", language)
      .in("match_key", uniqueKeys);
    if (error) {
      log("tmdb_metadata_cache_read_failed", { detail: error.message });
    }
    const now = Date.now();
    for (const row of (cached ?? []) as MetadataRow[]) {
      if (isFresh(row, now)) answers.set(row.match_key, row);
    }
  }

  // One TMDB lookup per distinct stale key, even if the key repeats in the request.
  const pending = uniqueKeys
    .filter((key) => !answers.has(key))
    .map((key) => ({ key, item: items[keys.indexOf(key)] }));
  const fetchedAt = new Date().toISOString();
  const toStore: MetadataRow[] = [];

  await mapWithConcurrency(pending, TMDB_CONCURRENCY, async ({ key, item }) => {
    try {
      const resolution = await resolveItem(tmdb, item, language, fetchedAt);
      answers.set(key, resolution.row);
      toStore.push(...resolution.rowsToStore);
    } catch (error) {
      // TMDB down or rate limited: answer "not matched" now, cache nothing, retry next time.
      answers.set(key, null);
      if (!(error instanceof TmdbUnavailableError)) throw error;
      log("tmdb_metadata_tmdb_unavailable", { detail: error.message });
    }
  });

  if (toStore.length > 0) {
    const { error } = await admin
      .from("media_metadata")
      .upsert(dedupeRows(toStore), { onConflict: "match_key,language" });
    if (error) {
      log("tmdb_metadata_cache_write_failed", { detail: error.message, rows: toStore.length });
    }
  }

  return items.map((_, index) => toResponseItem(index, answers.get(keys[index]) ?? null));
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }
  if (req.method !== "POST") {
    return errorResponse("method_not_allowed", 405);
  }
  try {
    return await handle(req);
  } catch (error) {
    log("tmdb_metadata_exception", { detail: errorMessage(error) });
    return errorResponse("server_error", 500);
  }
});
