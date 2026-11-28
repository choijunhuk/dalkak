-- Market server tables (market design section 5). Loaded by `supabase start` / `supabase db reset`.
-- Rule: clients (`anon`, `authenticated`) get NO write privilege on any table. Every write goes through a server
-- function with the service role (or through the security definer functions in the next migration).
-- Reads are RLS policies below. Column grants keep `profiles.is_admin` private.

create table public.profiles (
    id uuid primary key references auth.users (id) on delete cascade,
    handle text not null unique check (handle ~ '^[a-z0-9][a-z0-9_-]{2,31}$'),
    is_admin boolean not null default false,
    created_at timestamptz not null default now()
);

create table public.macros (
    id uuid primary key default gen_random_uuid(),
    -- Account deletion never deletes a macro row (a block must survive it): the owner becomes null and the macro
    -- is `withdrawn` (see public.market_withdraw_account). The slug stays taken.
    owner uuid references public.profiles (id) on delete set null,
    slug text not null unique check (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$' and char_length(slug) <= 64),
    title text not null check (char_length(title) between 1 and 100),
    summary text not null default '' check (char_length(summary) <= 500),
    published_version text,
    pending_version text,
    status text not null default 'pending_review' check (status in ('published', 'pending_review', 'hidden', 'blocked', 'withdrawn')),
    block_reason text check (char_length(block_reason) <= 500),
    forked_from uuid references public.macros (id) on delete set null,
    variant text not null default 'any' check (variant in ('any', 'full')),
    retained_installs integer not null default 0 check (retained_installs >= 0),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);
create index macros_browse_idx on public.macros (retained_installs desc, created_at desc)
    where published_version is not null and status not in ('hidden', 'blocked', 'withdrawn');
create index macros_owner_idx on public.macros (owner);

create table public.macro_versions (
    macro_id uuid not null references public.macros (id) on delete cascade,
    version text not null check (version ~ '^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$'),
    yaml text not null check (octet_length(yaml) <= 262144),
    yaml_sha256 text not null check (yaml_sha256 = encode(sha256(convert_to(yaml, 'UTF8')), 'hex')),
    facts jsonb not null,
    registry_version integer not null,
    min_app_version integer not null,
    changelog text not null default '' check (char_length(changelog) <= 2000),
    review text not null check (review in ('auto', 'pending', 'approved', 'rejected')),
    created_at timestamptz not null default now(),
    primary key (macro_id, version)
);

create table public.installs (
    id uuid primary key default gen_random_uuid(),
    macro_id uuid not null references public.macros (id) on delete cascade,
    user_id uuid references auth.users (id) on delete set null,
    device_hash text not null check (device_hash ~ '^[A-Za-z0-9_-]{16,128}$'),
    version text not null,
    installed_at timestamptz not null default now(),
    last_enabled_at timestamptz,
    enabled_days integer not null default 0 check (enabled_days >= 0),
    removed_at timestamptz,
    -- Raw material kept so abuse can be filtered out later (design section 7).
    run_count bigint not null default 0 check (run_count >= 0),
    was_anonymous boolean not null,
    account_created_at timestamptz,
    ip_prefix_hash text
);
create index installs_macro_idx on public.installs (macro_id);
create index installs_user_idx on public.installs (user_id);
create unique index installs_device_uidx on public.installs (macro_id, device_hash, user_id) where user_id is not null;

create table public.reports (
    macro_id uuid not null references public.macros (id) on delete cascade,
    reporter uuid not null references auth.users (id) on delete cascade,
    reason text not null check (char_length(reason) between 1 and 500),
    created_at timestamptz not null default now(),
    primary key (macro_id, reporter)
);

-- Call counting for the per-account limits (design section 6). Written only by public.rate_check.
create table public.rate_events (
    id bigint generated always as identity primary key,
    key text not null,
    at timestamptz not null default now()
);
create index rate_events_key_idx on public.rate_events (key, at);

alter table public.profiles enable row level security;
alter table public.macros enable row level security;
alter table public.macro_versions enable row level security;
alter table public.installs enable row level security;
alter table public.reports enable row level security;
alter table public.rate_events enable row level security;

-- Privileges: nothing for clients, then only the reads below. The service role gets everything.
revoke all on public.profiles, public.macros, public.macro_versions, public.installs, public.reports, public.rate_events
    from public, anon, authenticated;
grant all on public.profiles, public.macros, public.macro_versions, public.installs, public.reports, public.rate_events
    to service_role;
grant select (id, handle, created_at) on public.profiles to anon, authenticated;
-- Browsing reads only these macro columns: `owner` and `pending_version` (an unapproved version number) stay private.
-- Owners read their own full rows through public.my_macros() (next migration).
grant select (id, slug, title, summary, published_version, status, variant, retained_installs, created_at, updated_at, forked_from)
    on public.macros to anon, authenticated;
grant select on public.macro_versions to anon, authenticated;
grant select on public.installs, public.reports to authenticated;
-- Identity sequences get default grants to the client roles; nothing there is for them.
revoke all on all sequences in schema public from public, anon, authenticated;

-- True for the signed-in user when profiles.is_admin is set. Policies call it as the invoker, hence security definer.
create function public.is_admin() returns boolean
    language sql stable security definer set search_path = public, pg_temp
as $$
    select coalesce((select p.is_admin from public.profiles p where p.id = auth.uid()), false)
$$;
revoke all on function public.is_admin() from public, anon, authenticated;
grant execute on function public.is_admin() to anon, authenticated, service_role;

create policy profiles_read on public.profiles for select to anon, authenticated using (true);

-- Public: has a published version and is not hidden or blocked. Otherwise only the owner and admins.
create policy macros_read on public.macros for select to anon, authenticated using (
    (published_version is not null and status not in ('hidden', 'blocked', 'withdrawn'))
    or owner = (select auth.uid())
    or (select public.is_admin())
);

-- A version is public only while it is the macro's published_version of a public macro; the owner and admins see all.
-- A function, because clients may not read `macros.owner` (a policy subquery runs with the caller's privileges).
create function public.version_visible(p_macro uuid, p_version text) returns boolean
    language sql stable security definer set search_path = public, pg_temp
as $$
    select exists (
        select 1 from public.macros m
        where m.id = p_macro
          and (
              (m.published_version = p_version and m.status not in ('hidden', 'blocked', 'withdrawn'))
              or m.owner = auth.uid()
              or public.is_admin()
          )
    )
$$;
revoke all on function public.version_visible(uuid, text) from public, anon, authenticated;
grant execute on function public.version_visible(uuid, text) to anon, authenticated, service_role;

create policy macro_versions_read on public.macro_versions for select to anon, authenticated using (
    public.version_visible(macro_id, version)
);

create policy installs_read on public.installs for select to authenticated using (user_id = (select auth.uid()));

create policy reports_read on public.reports for select to authenticated using ((select public.is_admin()));
