import type { MediaKind } from "./match.ts";

export type Language = "ar" | "en";

export interface RequestItem {
  kind: MediaKind;
  title: string;
  // Another name for the same title, such as the Arabic half of "Qafla / قفلة".
  altTitle: string | null;
  year: number | null;
  tmdbId: number | null;
}

export interface MetadataRequest {
  language: Language;
  items: RequestItem[];
}

export type ValidationResult =
  | { ok: true; value: MetadataRequest }
  | { ok: false; error: string };

export const MAX_ITEMS = 40;
const MAX_TITLE_LENGTH = 300;
const MIN_YEAR = 1870;
const MAX_YEAR = 2100;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function optionalInt(value: unknown, min: number, max: number): number | null | undefined {
  if (value === undefined || value === null) return null;
  if (typeof value !== "number" || !Number.isInteger(value) || value < min || value > max) return undefined;
  return value;
}

function validateItem(raw: unknown, index: number): RequestItem | string {
  if (!isRecord(raw)) return `items[${index}] must be an object`;
  if (raw.kind !== "movie" && raw.kind !== "tv") return `items[${index}].kind must be "movie" or "tv"`;
  if (typeof raw.title !== "string") return `items[${index}].title must be a string`;
  const title = raw.title.trim();
  if (title.length === 0 || title.length > MAX_TITLE_LENGTH) {
    return `items[${index}].title must be 1-${MAX_TITLE_LENGTH} characters`;
  }
  const year = optionalInt(raw.year, MIN_YEAR, MAX_YEAR);
  if (year === undefined) return `items[${index}].year must be an integer between ${MIN_YEAR} and ${MAX_YEAR}`;
  const tmdbId = optionalInt(raw.tmdbId, 1, 2_147_483_647);
  if (tmdbId === undefined) return `items[${index}].tmdbId must be a positive integer`;
  let altTitle: string | null = null;
  if (raw.altTitle !== undefined && raw.altTitle !== null) {
    if (typeof raw.altTitle !== "string") return `items[${index}].altTitle must be a string`;
    altTitle = raw.altTitle.trim() || null;
    if (altTitle && altTitle.length > MAX_TITLE_LENGTH) {
      return `items[${index}].altTitle must be at most ${MAX_TITLE_LENGTH} characters`;
    }
  }
  return { kind: raw.kind, title, altTitle, year, tmdbId };
}

// Unknown extra keys are ignored. Everything we read is checked strictly.
export function validateRequest(body: unknown): ValidationResult {
  if (!isRecord(body)) return { ok: false, error: "body must be a JSON object" };
  if (body.language !== "ar" && body.language !== "en") {
    return { ok: false, error: 'language must be "ar" or "en"' };
  }
  if (!Array.isArray(body.items)) return { ok: false, error: "items must be an array" };
  if (body.items.length > MAX_ITEMS) return { ok: false, error: `items accepts at most ${MAX_ITEMS} entries` };

  const items: RequestItem[] = [];
  for (const [index, raw] of body.items.entries()) {
    const item = validateItem(raw, index);
    if (typeof item === "string") return { ok: false, error: item };
    items.push(item);
  }
  return { ok: true, value: { language: body.language, items } };
}
