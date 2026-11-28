-- Retained installs (design section 7) at the edges, and the daily jobs are scheduled.
begin;
select plan(14);

insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-0000000000b1', 'authenticated', 'authenticated', 'owner-b@example.com', now(), false);
insert into public.profiles (id, handle) values ('00000000-0000-0000-0000-0000000000b1', 'owner-b1');
insert into public.macros (id, owner, slug, title, published_version, status)
select ('40000000-0000-0000-0000-00000000000' || n)::uuid, '00000000-0000-0000-0000-0000000000b1', 'retention-' || n, 'R' || n, '1.0.0', 'published'
from generate_series(1, 9) as n;

-- "now" for the whole test.
create temp table clock as select timestamptz '2026-12-31 12:00:00+00' as now;
grant select on clock to public;

insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous, installed_at, enabled_days, last_enabled_at, removed_at)
select ('40000000-0000-0000-0000-00000000000' || n)::uuid, u, d, '1.0.0', false, installed, days, last_enabled, removed
from clock, lateral (values
    -- 1: installed 6 days ago: too young
    (1, null::uuid, repeat('1', 20), now - interval '6 days', 5, now, null::timestamptz),
    -- 2: exactly 7 days, 5 enabled days, still on now (= installed + 7 days): counts
    (2, null, repeat('2', 20), now - interval '7 days', 5, now, null),
    -- 3: old enough but only 4 enabled days
    (3, null, repeat('3', 20), now - interval '10 days', 4, now, null),
    -- 4: 5 enabled days and the last report exactly on day 7: counts
    (4, null, repeat('4', 20), now - interval '10 days', 5, now - interval '10 days' + interval '7 days', null),
    -- 5: last report one second before day 7: no report from day 7 on
    (5, null, repeat('5', 20), now - interval '10 days', 5, now - interval '10 days' + interval '7 days' - interval '1 second', null),
    -- 6: the owner's own install never counts
    (6, '00000000-0000-0000-0000-0000000000b1', repeat('6', 20), now - interval '10 days', 6, now, null),
    -- 7: two rows with one device_hash count once (see the second row below)
    (7, null, repeat('7', 20), now - interval '10 days', 6, now, null),
    (7, null, repeat('7', 20), now - interval '9 days', 6, now, null),
    -- 8: removed afterwards but it qualified by the definition: counts
    (8, null, repeat('8', 20), now - interval '10 days', 6, now - interval '1 day', now - interval '1 day'),
    -- 9: never reported enabled
    (9, null, repeat('9', 20), now - interval '10 days', 5, null, null)
) as v (n, u, d, installed, days, last_enabled, removed);

select lives_ok($$select public.recompute_retained_installs((select now from clock))$$, 'the count runs');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000001'), 0, '6 days old: not yet');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000002'), 1, '7 days old, 5 days on, on again on day 7: counted');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000003'), 0, '4 enabled days: not counted');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000004'), 1, '5 enabled days and a report exactly on day 7: counted');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000005'), 0, 'no report on or after day 7: not counted');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000006'), 0, 'the owner is excluded');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000007'), 1, 'one device_hash counts once');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000008'), 1, 'removing later does not undo a retained install');
select is((select retained_installs from public.macros where id = '40000000-0000-0000-0000-000000000009'), 0, 'never enabled: not counted');
select is((select public.recompute_retained_installs((select now from clock))), 0, 'recomputing again changes nothing');

select is((select schedule from cron.job where jobname = 'market-retained-installs'), '10 3 * * *', 'the daily recount is scheduled');
select is((select command from cron.job where jobname = 'market-retained-installs'), 'select public.recompute_retained_installs()', 'and it runs the recount');
select is((select schedule from cron.job where jobname = 'market-cleanup-anonymous'), '30 3 * * *', 'the daily cleanup is scheduled');

select * from finish();
rollback;
