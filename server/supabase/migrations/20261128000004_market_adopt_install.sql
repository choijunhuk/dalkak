-- Review round 1 of M4a-3: an install whose account is gone is taken over by the new account of the same device, and a
-- macro made from a blocked original is refused. Both functions are callable by the service role only.

-- ---------------------------------------------------------------------------------------------------
-- adopt: a device whose account changed (the account was deleted, or the session was lost) keeps its install row.
-- Only a row with no account (user_id is null), the same device and the same macro moves to the caller; the row of
-- somebody else never does. The macro's state does not matter: a blocked, hidden or withdrawn macro is carried over
-- too, so the block keeps reaching the device. Returns null when the row does not qualify (the caller then registers
-- a new install the usual way).
create function public.market_adopt_install(p_user uuid, p_install uuid, p_macro uuid, p_device_hash text) returns jsonb
    language plpgsql security definer set search_path = public, pg_temp
as $$
declare
    i public.installs;
    m public.macros;
begin
    select * into i from public.installs where id = p_install for update;
    if not found
       or i.user_id is not null
       or i.device_hash is distinct from p_device_hash
       or i.macro_id is distinct from p_macro then
        return null;
    end if;
    -- This account has an install of the macro on the device already (the unique index would refuse a second one).
    if exists (select 1 from public.installs o
                where o.macro_id = i.macro_id and o.device_hash = i.device_hash and o.user_id = p_user) then
        return null;
    end if;
    update public.installs set user_id = p_user, removed_at = null where id = i.id;
    select * into m from public.macros where id = i.macro_id;
    return jsonb_build_object(
        'install_id', i.id, 'version', i.version, 'adopted', true,
        'macro_status', m.status, 'published_version', m.published_version,
        'block_reason', case when m.status = 'blocked' then m.block_reason else null end);
end
$$;
revoke all on function public.market_adopt_install(uuid, uuid, uuid, text) from public, anon, authenticated;
grant execute on function public.market_adopt_install(uuid, uuid, uuid, text) to service_role;

-- ---------------------------------------------------------------------------------------------------
-- publish: the same function as before with one more refusal: a macro cannot be made from a blocked original.
create or replace function public.market_publish(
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
        if p_forked_from is not null and exists (
            select 1 from public.macros o where o.id = p_forked_from and o.status = 'blocked'
        ) then
            raise exception 'FORKED_FROM_BLOCKED';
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
