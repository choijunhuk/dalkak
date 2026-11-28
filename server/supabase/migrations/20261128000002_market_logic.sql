-- Market rules in SQL: immutability trigger, report trigger, call counting, publish/install/heartbeat/report
-- writes, admin approval, retained-install count, anonymous cleanup (market design sections 5 to 7).
--
-- Every function below is `security definer` and is callable by the service role only, except
-- `approve_version` (admin: signed-in admin, or a direct database session such as Studio's SQL editor) and
-- `my_macros` (a signed-in user reads their own macros).
-- Errors are raised as a fixed upper-case code (`raise exception 'CODE'`); the server functions map them to
-- fixed HTTP responses and never show database text to the client.

-- ---------------------------------------------------------------------------------------------------
-- macro_versions are immutable. The one allowed change is `review` going from pending to approved/rejected
-- (that is what approval is); every other column must stay as it was. Rows may go away only when their macro
-- is already gone, or while public.market_withdraw_account runs (it sets the transaction-local setting
-- `dalkak.allow_version_delete` for its own delete and nowhere else).
create function public.macro_versions_immutable() returns trigger
    language plpgsql set search_path = public, pg_temp
as $$
begin
    if tg_op = 'DELETE' then
        if current_setting('dalkak.allow_version_delete', true) = 'on' then
            return old;
        end if;
        if exists (select 1 from public.macros m where m.id = old.macro_id) then
            raise exception 'IMMUTABLE_VERSION';
        end if;
        return old;
    end if;
    if old.review = 'pending' and new.review in ('approved', 'rejected')
       and (new.macro_id, new.version, new.yaml, new.yaml_sha256, new.facts, new.registry_version,
            new.min_app_version, new.changelog, new.created_at)
           is not distinct from
           (old.macro_id, old.version, old.yaml, old.yaml_sha256, old.facts, old.registry_version,
            old.min_app_version, old.changelog, old.created_at) then
        return new;
    end if;
    raise exception 'IMMUTABLE_VERSION';
end
$$;
create trigger macro_versions_immutable before update or delete on public.macro_versions
    for each row execute function public.macro_versions_immutable();
revoke all on function public.macro_versions_immutable() from public, anon, authenticated;

-- ---------------------------------------------------------------------------------------------------
-- Reports: only a signed-in (email-linked) account that installed the macro, and not its owner, may report.
-- Five reports hide the macro (an admin can turn it back).
create function public.can_report(p_macro uuid, p_user uuid) returns boolean
    language sql stable security definer set search_path = public, pg_temp
as $$
    select exists (select 1 from public.installs i where i.macro_id = p_macro and i.user_id = p_user)
       and exists (select 1 from public.macros m where m.id = p_macro and m.owner is distinct from p_user)
       and exists (
           select 1 from auth.users u
           where u.id = p_user and not coalesce(u.is_anonymous, false)
             and u.email is not null and u.email <> '' and u.email_confirmed_at is not null
       )
$$;
revoke all on function public.can_report(uuid, uuid) from public, anon, authenticated;
grant execute on function public.can_report(uuid, uuid) to service_role;

create function public.reports_check() returns trigger
    language plpgsql security definer set search_path = public, pg_temp
as $$
begin
    if not public.can_report(new.macro_id, new.reporter) then
        raise exception 'REPORT_NOT_ALLOWED';
    end if;
    return new;
end
$$;
create trigger reports_check before insert on public.reports
    for each row execute function public.reports_check();
revoke all on function public.reports_check() from public, anon, authenticated;

create function public.reports_hide() returns trigger
    language plpgsql security definer set search_path = public, pg_temp
as $$
begin
    if (select count(*) from public.reports r where r.macro_id = new.macro_id) >= 5 then
        update public.macros
           set status = 'hidden', updated_at = now()
         where id = new.macro_id and status in ('published', 'pending_review');
    end if;
    return null;
end
$$;
create trigger reports_hide after insert on public.reports
    for each row execute function public.reports_hide();
revoke all on function public.reports_hide() from public, anon, authenticated;

-- ---------------------------------------------------------------------------------------------------
-- Call counting. p_keys[i] may be hit p_limits[i] times per p_windows[i]. Returns false (and counts nothing)
-- when any key is over its limit; otherwise counts one hit on every key and returns true.
create function public.rate_check(p_keys text[], p_limits integer[], p_windows interval[]) returns boolean
    language plpgsql security definer set search_path = public, pg_temp
as $$
declare
    k text;
    i integer;
begin
    -- One lock per key, in sorted order so two callers cannot wait on each other.
    for k in select distinct unnest(p_keys) order by 1 loop
        perform pg_advisory_xact_lock(hashtext('rate:' || k));
    end loop;
    for i in 1 .. coalesce(array_length(p_keys, 1), 0) loop
        if (select count(*) from public.rate_events e where e.key = p_keys[i] and e.at > now() - p_windows[i]) >= p_limits[i] then
            return false;
        end if;
    end loop;
    insert into public.rate_events (key) select unnest(p_keys);
    return true;
end
$$;
revoke all on function public.rate_check(text[], integer[], interval[]) from public, anon, authenticated;
grant execute on function public.rate_check(text[], integer[], interval[]) to service_role;

-- ---------------------------------------------------------------------------------------------------
-- publish (design section 6). The server function has already checked the YAML and derived p_facts.
create function public.market_publish(
    p_owner uuid, p_slug text, p_version text, p_title text, p_summary text, p_yaml text,
    p_facts jsonb, p_registry_version integer, p_changelog text, p_forked_from uuid
) returns jsonb
    language plpgsql security definer set search_path = public, pg_temp
as $$
declare
    m public.macros;
    high boolean := (p_facts ->> 'risk') = 'high';
    current_max integer[];
    new_version integer[] := string_to_array(p_version, '.')::integer[];
    v_review text := case when (p_facts ->> 'risk') = 'high' then 'pending' else 'auto' end;
begin
    insert into public.profiles (id, handle)
    values (p_owner, 'user-' || substr(replace(p_owner::text, '-', ''), 1, 12))
    on conflict (id) do nothing;

    perform pg_advisory_xact_lock(hashtext('macro:' || p_slug));
    select * into m from public.macros where slug = p_slug for update;
    if not found then
        if p_forked_from is not null and not exists (
            select 1 from public.installs i where i.user_id = p_owner and i.macro_id = p_forked_from
        ) then
            raise exception 'FORKED_FROM_NOT_INSTALLED';
        end if;
        insert into public.macros (owner, slug, title, summary, status, forked_from, variant)
        values (p_owner, p_slug, p_title, p_summary, case when high then 'pending_review' else 'published' end,
                p_forked_from, p_facts ->> 'variant')
        returning * into m;
    else
        if m.owner is distinct from p_owner then raise exception 'FORBIDDEN'; end if;
        if m.status = 'blocked' then raise exception 'MACRO_BLOCKED'; end if;
        if m.status = 'withdrawn' then raise exception 'MACRO_WITHDRAWN'; end if;
        if p_forked_from is not null and p_forked_from is distinct from m.forked_from then
            raise exception 'FORKED_FROM_IMMUTABLE';
        end if;
        select max(string_to_array(v.version, '.')::integer[]) into current_max
          from public.macro_versions v where v.macro_id = m.id;
        if current_max is not null and new_version <= current_max then
            raise exception 'VERSION_NOT_INCREASED';
        end if;
    end if;

    insert into public.macro_versions
        (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, changelog, review)
    values
        (m.id, p_version, p_yaml, encode(sha256(convert_to(p_yaml, 'UTF8')), 'hex'), p_facts,
         p_registry_version, p_registry_version, p_changelog, v_review);

    if high then
        -- Only the pending slot moves; what installers and the browse list see stays on published_version.
        update public.macros set pending_version = p_version, updated_at = now() where id = m.id;
    else
        update public.macros
           set published_version = p_version,
               pending_version = case
                   when pending_version is not null and string_to_array(pending_version, '.')::integer[] <= new_version then null
                   else pending_version end,
               status = case when status = 'pending_review' then 'published' else status end,
               title = p_title, summary = p_summary, variant = p_facts ->> 'variant', updated_at = now()
         where id = m.id;
    end if;
    select * into m from public.macros where id = m.id;
    return jsonb_build_object('macro_id', m.id, 'slug', m.slug, 'version', p_version, 'review', v_review,
                              'published', not high, 'status', m.status);
end
$$;
revoke all on function public.market_publish(uuid, text, text, text, text, text, jsonb, integer, text, uuid) from public, anon, authenticated;
grant execute on function public.market_publish(uuid, text, text, text, text, text, jsonb, integer, text, uuid) to service_role;

-- ---------------------------------------------------------------------------------------------------
-- install: only the macro's current published version of a public macro.
create function public.market_install(
    p_user uuid, p_macro uuid, p_version text, p_device_hash text,
    p_was_anonymous boolean, p_account_created timestamptz, p_ip_hash text
) returns jsonb
    language plpgsql security definer set search_path = public, pg_temp
as $$
declare
    m public.macros;
    install_id uuid;
begin
    select * into m from public.macros where id = p_macro;
    if not found then raise exception 'NOT_FOUND'; end if;
    if m.status <> 'published' or m.published_version is null then raise exception 'NOT_INSTALLABLE'; end if;
    if p_version is distinct from m.published_version then raise exception 'VERSION_NOT_CURRENT'; end if;
    insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous, account_created_at, ip_prefix_hash)
    values (p_macro, p_user, p_device_hash, p_version, p_was_anonymous, p_account_created, p_ip_hash)
    on conflict (macro_id, device_hash, user_id) where user_id is not null
    do update set version = excluded.version, removed_at = null
    returning id into install_id;
    return jsonb_build_object('install_id', install_id, 'version', p_version);
end
$$;
revoke all on function public.market_install(uuid, uuid, text, text, boolean, timestamptz, text) from public, anon, authenticated;
grant execute on function public.market_install(uuid, uuid, text, text, boolean, timestamptz, text) to service_role;

-- ---------------------------------------------------------------------------------------------------
-- heartbeat: p_items is an array of {install_id, enabled, runs, removed}. Each install may report twice a day.
-- Returns one result per item. Only published_version is ever returned, never a pending one.
create function public.market_heartbeat(p_user uuid, p_items jsonb) returns jsonb
    language plpgsql security definer set search_path = public, pg_temp
as $$
declare
    item jsonb;
    row_install public.installs;
    m public.macros;
    results jsonb := '[]'::jsonb;
    is_enabled boolean;
    is_removed boolean;
    run_delta bigint;
begin
    -- At most 20 calls per user per day.
    if not public.rate_check(array['heartbeat_calls:' || p_user::text], array[20], array['24 hours'::interval]) then
        raise exception 'RATE_LIMITED';
    end if;
    -- Items go in install_id order, so two calls that share installs lock rows in the same order (no deadlock).
    for item in select e from jsonb_array_elements(p_items) as e order by e ->> 'install_id' loop
        -- Every item uses call budget, an unknown install id too (two per id per day).
        if not public.rate_check(array['heartbeat:' || p_user::text || ':' || (item ->> 'install_id')], array[2], array['24 hours'::interval]) then
            results := results || jsonb_build_object('install_id', item ->> 'install_id', 'result', 'rate_limited');
            continue;
        end if;
        select i.* into row_install from public.installs i
         where i.id = (item ->> 'install_id')::uuid and i.user_id = p_user for update;
        if not found then
            results := results || jsonb_build_object('install_id', item ->> 'install_id', 'result', 'not_found');
            continue;
        end if;
        is_removed := coalesce((item ->> 'removed')::boolean, false);
        is_enabled := coalesce((item ->> 'enabled')::boolean, false) and not is_removed;
        run_delta := greatest(coalesce((item ->> 'runs')::bigint, 0), 0);
        update public.installs i
           set run_count = i.run_count + run_delta,
               removed_at = case when is_removed then coalesce(i.removed_at, now()) else i.removed_at end,
               -- Only days inside the first 7 days after install count (design section 7).
               enabled_days = i.enabled_days + case
                   when is_enabled and now() < i.installed_at + interval '7 days'
                        and (i.last_enabled_at is null
                        or (i.last_enabled_at at time zone 'UTC')::date < (now() at time zone 'UTC')::date) then 1
                   else 0 end,
               last_enabled_at = case when is_enabled then now() else i.last_enabled_at end
         where i.id = row_install.id;
        select * into m from public.macros where id = row_install.macro_id;
        results := results || jsonb_build_object(
            'install_id', row_install.id, 'result', 'ok', 'macro_status', m.status,
            'published_version', m.published_version,
            'block_reason', case when m.status = 'blocked' then m.block_reason else null end);
    end loop;
    return results;
end
$$;
revoke all on function public.market_heartbeat(uuid, jsonb) from public, anon, authenticated;
grant execute on function public.market_heartbeat(uuid, jsonb) to service_role;

-- ---------------------------------------------------------------------------------------------------
-- report: the trigger decides who may report; a second report by the same person is refused.
create function public.market_report(p_user uuid, p_macro uuid, p_reason text) returns jsonb
    language plpgsql security definer set search_path = public, pg_temp
as $$
begin
    insert into public.reports (macro_id, reporter, reason) values (p_macro, p_user, p_reason);
    return jsonb_build_object('reported', true);
exception when unique_violation then
    raise exception 'ALREADY_REPORTED';
end
$$;
revoke all on function public.market_report(uuid, uuid, text) from public, anon, authenticated;
grant execute on function public.market_report(uuid, uuid, text) to service_role;

-- ---------------------------------------------------------------------------------------------------
-- approve_version: an admin moves a pending version into published_version. Allowed callers: a signed-in
-- profile with is_admin, the service role, or a direct database session (no JWT at all, e.g. Studio's SQL editor).
create function public.approve_version(p_macro_id uuid, p_version text) returns void
    language plpgsql security definer set search_path = public, pg_temp
as $$
declare
    m public.macros;
    v public.macro_versions;
begin
    -- A missing JWT claim is NOT a direct session: the role must be unset too. `session_user` is the login role
    -- (PostgREST logs in as `authenticator`); `role` is what SET ROLE chose ('none' when nobody did).
    if not (public.is_admin()
            or coalesce(auth.role(), '') = 'service_role'
            or (session_user in ('postgres', 'supabase_admin') and current_setting('role') = 'none')) then
        raise exception 'FORBIDDEN';
    end if;
    select * into m from public.macros where id = p_macro_id for update;
    if not found then raise exception 'NOT_FOUND'; end if;
    if m.status = 'blocked' then raise exception 'MACRO_BLOCKED'; end if;
    if m.status = 'withdrawn' then raise exception 'MACRO_WITHDRAWN'; end if;
    select * into v from public.macro_versions where macro_id = p_macro_id and version = p_version;
    if not found then raise exception 'NOT_FOUND'; end if;
    if v.review <> 'pending' then raise exception 'NOT_PENDING'; end if;
    if m.published_version is not null
       and string_to_array(p_version, '.')::integer[] <= string_to_array(m.published_version, '.')::integer[] then
        raise exception 'VERSION_NOT_INCREASED';
    end if;
    update public.macro_versions set review = 'approved' where macro_id = p_macro_id and version = p_version;
    update public.macros
       set published_version = p_version,
           pending_version = case when pending_version = p_version then null else pending_version end,
           status = case when status = 'pending_review' then 'published' else status end,
           variant = v.facts ->> 'variant',
           updated_at = now()
     where id = p_macro_id;
end
$$;
revoke all on function public.approve_version(uuid, text) from public, anon, authenticated;
grant execute on function public.approve_version(uuid, text) to authenticated, service_role;

-- ---------------------------------------------------------------------------------------------------
-- Retained installs (design section 7): installed at least 7 days ago, enabled on 5 or more days, still reported
-- enabled on or after day 7, not by the macro's owner, one per device_hash per macro. Recomputed from raw rows.
create function public.recompute_retained_installs(p_now timestamptz default now()) returns integer
    language plpgsql security definer set search_path = public, pg_temp
as $$
declare
    changed integer;
begin
    with counts as (
        select m.id as macro_id,
               count(distinct i.device_hash) filter (
                   where i.installed_at <= p_now - interval '7 days'
                     and i.enabled_days >= 5
                     and i.last_enabled_at >= i.installed_at + interval '7 days'
                     and (m.owner is null or i.user_id is distinct from m.owner)
               ) as n
          from public.macros m left join public.installs i on i.macro_id = m.id
         group by m.id
    ), updated as (
        update public.macros m set retained_installs = c.n
          from counts c
         where c.macro_id = m.id and m.retained_installs <> c.n
        returning 1
    )
    select count(*) into changed from updated;
    return changed;
end
$$;
revoke all on function public.recompute_retained_installs(timestamptz) from public, anon, authenticated;
grant execute on function public.recompute_retained_installs(timestamptz) to service_role;

-- ---------------------------------------------------------------------------------------------------
-- Account deletion, database part (design section 6). Called before the auth user is deleted. Macro rows stay,
-- so a block survives and the slug stays taken: anything not blocked or hidden becomes `withdrawn` (no browse,
-- no install, no new version) and loses its version rows (the author's content). Blocked and hidden macros keep
-- their versions as evidence. Install rows stay; the caller's own are stripped of the IP hash and account age
-- (device_hash stays: the retained-install count needs it). installs.user_id becomes null with the auth user.
create function public.market_withdraw_account(p_user uuid) returns void
    language plpgsql security definer set search_path = public, pg_temp
as $$
begin
    update public.installs set ip_prefix_hash = null, account_created_at = null where user_id = p_user;
    update public.macros
       set status = 'withdrawn', pending_version = null, updated_at = now()
     where owner = p_user and status not in ('blocked', 'hidden', 'withdrawn');
    perform set_config('dalkak.allow_version_delete', 'on', true);
    delete from public.macro_versions v using public.macros m
     where v.macro_id = m.id and m.owner = p_user and m.status = 'withdrawn';
    perform set_config('dalkak.allow_version_delete', 'off', true);
end
$$;
revoke all on function public.market_withdraw_account(uuid) from public, anon, authenticated;
grant execute on function public.market_withdraw_account(uuid) to service_role;

-- The owner's own macros with every column, pending version included (browsing never shows those).
create function public.my_macros() returns setof public.macros
    language sql stable security definer set search_path = public, pg_temp
as $$
    select * from public.macros m where m.owner = auth.uid()
$$;
revoke all on function public.my_macros() from public, anon, authenticated;
grant execute on function public.my_macros() to authenticated, service_role;

-- Anonymous accounts nobody has touched for 30 days and that installed nothing are deleted (Supabase never does).
-- Also drops call-count rows older than two days. Returns the number of deleted accounts.
create function public.cleanup_anonymous_users(p_now timestamptz default now()) returns integer
    language plpgsql security definer set search_path = public, auth, pg_temp
as $$
declare
    removed integer;
begin
    delete from public.rate_events where at < p_now - interval '2 days';
    with doomed as (
        delete from auth.users u
         where coalesce(u.is_anonymous, false)
           and greatest(
                   u.created_at, u.last_sign_in_at, u.updated_at,
                   (select max(greatest(s.created_at, s.updated_at, s.refreshed_at::timestamptz))
                      from auth.sessions s where s.user_id = u.id)
               ) < p_now - interval '30 days'
           and not exists (select 1 from public.installs i where i.user_id = u.id)
        returning 1
    )
    select count(*) into removed from doomed;
    return removed;
end
$$;
revoke all on function public.cleanup_anonymous_users(timestamptz) from public, anon, authenticated;
grant execute on function public.cleanup_anonymous_users(timestamptz) to service_role;
