-- TMDB metadata cache shared by all users.
--
-- Filled only by the tmdb-metadata edge function (service role). Clients may read it.
--
-- match_key is one of:
--   tmdb:<movie|tv>:<id>                       a known TMDB title
--   q:<normalized title>|<year or empty>|<movie|tv>   a title search
-- The media type is part of the tmdb key because TMDB movie and tv ids overlap.
--
-- A row with tmdb_id null is a cached miss (nothing matched well enough).

create table if not exists public.media_metadata (
  match_key text not null,
  language text not null check (language in ('ar', 'en')),
  tmdb_id integer,
  media_type text not null check (media_type in ('movie', 'tv')),
  title text,
  overview text,
  poster_path text,
  backdrop_path text,
  vote_average numeric,
  release_year integer,
  runtime integer,
  genres text[] not null default '{}',
  "cast" jsonb not null default '[]'::jsonb,
  trailer_key text,
  confidence numeric,
  fetched_at timestamptz not null default now(),
  primary key (match_key, language)
);

create index if not exists media_metadata_tmdb_id_idx
  on public.media_metadata (tmdb_id)
  where tmdb_id is not null;

create index if not exists media_metadata_fetched_at_idx
  on public.media_metadata (fetched_at);

alter table public.media_metadata enable row level security;

revoke all on public.media_metadata from anon, authenticated;
grant select on public.media_metadata to authenticated;

drop policy if exists "Authenticated users can read media metadata" on public.media_metadata;
create policy "Authenticated users can read media metadata"
  on public.media_metadata
  for select
  to authenticated
  using (true);
