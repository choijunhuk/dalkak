-- Row level security and privileges: clients never write; they read only what the design lets them read.
begin;
select plan(65);

-- Fixture (as the table owner): two accounts, a public macro, a pending-only macro and a hidden macro by u1,
-- one install each, a report.
insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-000000000001', 'authenticated', 'authenticated', 'u1@example.com', now(), false),
    ('00000000-0000-0000-0000-000000000002', 'authenticated', 'authenticated', 'u2@example.com', now(), false);
insert into public.profiles (id, handle) values
    ('00000000-0000-0000-0000-000000000001', 'user-one'), ('00000000-0000-0000-0000-000000000002', 'user-two');
insert into public.macros (id, owner, slug, title, published_version, pending_version, status) values
    ('10000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000001', 'public-one', 'Public', '1.0.0', '1.1.0', 'published'),
    ('10000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001', 'pending-only', 'Pending', null, '1.0.0', 'pending_review'),
    ('10000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-000000000001', 'hidden-one', 'Hidden', '1.0.0', null, 'hidden'),
    ('10000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-000000000001', 'blocked-one', 'Blocked', '1.0.0', null, 'blocked'),
    ('10000000-0000-0000-0000-000000000005', null, 'withdrawn-one', 'Withdrawn', '1.0.0', null, 'withdrawn');
insert into public.macro_versions (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, review)
select m, v, 'x', encode(sha256(convert_to('x', 'UTF8')), 'hex'), '{}', 1, 1, r
from (values
    ('10000000-0000-0000-0000-000000000001'::uuid, '1.0.0', 'auto'),
    ('10000000-0000-0000-0000-000000000001'::uuid, '1.1.0', 'pending'),
    ('10000000-0000-0000-0000-000000000002'::uuid, '1.0.0', 'pending'),
    ('10000000-0000-0000-0000-000000000003'::uuid, '1.0.0', 'auto'),
    ('10000000-0000-0000-0000-000000000004'::uuid, '1.0.0', 'auto')
) as t (m, v, r);
insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous) values
    ('10000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000001', repeat('a', 20), '1.0.0', false),
    ('10000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002', repeat('b', 20), '1.0.0', false);

-- Every table has RLS on, and neither client role holds any write privilege on any of them.
select ok((select relrowsecurity from pg_class where oid = ('public.' || t)::regclass), t || ' has row level security')
from unnest(array['profiles', 'macros', 'macro_versions', 'installs', 'reports', 'rate_events']) as t;
select ok(not has_table_privilege(r, 'public.' || t, p), r || ' has no ' || p || ' on ' || t)
from unnest(array['anon', 'authenticated']) as r,
     unnest(array['profiles', 'macros', 'macro_versions', 'installs', 'reports', 'rate_events']) as t,
     unnest(array['INSERT', 'UPDATE', 'DELETE', 'TRUNCATE']) as p
where (r, t, p) in (('anon', 'macros', 'INSERT'), ('anon', 'macros', 'UPDATE'), ('anon', 'macros', 'DELETE'),
                    ('authenticated', 'macros', 'INSERT'), ('authenticated', 'macros', 'UPDATE'), ('authenticated', 'macros', 'DELETE'),
                    ('authenticated', 'installs', 'INSERT'), ('authenticated', 'installs', 'UPDATE'), ('authenticated', 'installs', 'DELETE'),
                    ('authenticated', 'profiles', 'UPDATE'), ('authenticated', 'macro_versions', 'INSERT'),
                    ('authenticated', 'macro_versions', 'UPDATE'), ('authenticated', 'macro_versions', 'DELETE'),
                    ('authenticated', 'reports', 'INSERT'), ('authenticated', 'rate_events', 'INSERT'),
                    ('anon', 'installs', 'INSERT'), ('anon', 'reports', 'INSERT'));
select ok(not exists (
    select 1 from information_schema.role_table_grants
    where table_schema = 'public' and grantee in ('anon', 'authenticated') and privilege_type <> 'SELECT'
), 'the client roles hold no privilege other than SELECT on any public table');

-- Visitor (anon)
set local role anon;
select throws_ok($$insert into public.macros (owner, slug, title) values ('00000000-0000-0000-0000-000000000001', 'x-1', 'x')$$,
    '42501', null, 'anon cannot insert a macro');
select throws_ok($$update public.macros set title = 'hacked'$$, '42501', null, 'anon cannot update macros');
select throws_ok($$delete from public.macro_versions$$, '42501', null, 'anon cannot delete versions');
select throws_ok($$select is_admin from public.profiles$$, '42501', null, 'anon cannot read profiles.is_admin');
select throws_ok($$select * from public.installs$$, '42501', null, 'anon has no access to installs');
select throws_ok($$select * from public.rate_events$$, '42501', null, 'anon has no access to rate_events');
-- (The queries below look only at the fixture rows: the local database may hold other data.)
select results_eq($$select slug from public.macros where id::text like '10000000-%' order by slug$$, $$values ('public-one')$$,
    'anon sees only the public macro (not pending-only, hidden, blocked or withdrawn)');
select lives_ok($$select id, slug, title, summary, published_version, status, variant, retained_installs, created_at, updated_at, forked_from from public.macros$$,
    'anon can read the browse columns');
select throws_ok($$select pending_version from public.macros$$, '42501', null, 'anon cannot read pending_version');
select throws_ok($$select owner from public.macros$$, '42501', null, 'anon cannot read owner');
select throws_ok($$select block_reason from public.macros$$, '42501', null, 'anon cannot read block_reason');
select throws_ok($$select * from public.my_macros()$$, '42501', null, 'anon cannot call my_macros');
select ok(not exists (
    select 1 from pg_class c join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relkind = 'S'
      and (has_sequence_privilege('anon', c.oid, 'USAGE, SELECT, UPDATE') or has_sequence_privilege('authenticated', c.oid, 'USAGE, SELECT, UPDATE'))
), 'the client roles hold nothing on any sequence');
select results_eq($$select version from public.macro_versions where macro_id::text like '10000000-%' order by version$$, $$values ('1.0.0')$$,
    'anon sees only the published version, not the pending one');
select results_eq($$select handle from public.profiles where id::text like '00000000-%' order by handle$$, $$values ('user-one'), ('user-two')$$, 'handles are public');

-- Signed in as u2 (not the owner)
reset role;
set local role authenticated;
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-000000000002","role":"authenticated"}', true);
select throws_ok($$update public.macros set owner = auth.uid()$$, '42501', null, 'u2 cannot take over a macro');
select throws_ok($$delete from public.macros$$, '42501', null, 'u2 cannot delete macros');
select throws_ok($$insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous)
    values ('10000000-0000-0000-0000-000000000001', auth.uid(), repeat('c', 20), '1.0.0', false)$$, '42501', null, 'u2 cannot write an install row');
select throws_ok($$update public.profiles set handle = 'stolen'$$, '42501', null, 'u2 cannot edit profiles');
select throws_ok($$insert into public.reports (macro_id, reporter, reason) values ('10000000-0000-0000-0000-000000000001', auth.uid(), 'x')$$,
    '42501', null, 'u2 cannot write a report directly');
select results_eq($$select slug from public.macros where id::text like '10000000-%' order by slug$$, $$values ('public-one')$$, 'u2 sees only the public macro');
select throws_ok($$select owner from public.macros$$, '42501', null, 'u2 cannot read owner');
select throws_ok($$select pending_version from public.macros$$, '42501', null, 'u2 cannot read pending_version');
select is((select count(*) from public.my_macros())::int, 0, 'my_macros shows u2 nothing of u1''s');
select results_eq($$select device_hash from public.installs$$, $$values (repeat('b', 20))$$, 'u2 sees only their own install');
select is((select count(*) from public.reports)::int, 0, 'u2 sees no reports');
select throws_ok($$select is_admin from public.profiles$$, '42501', null, 'u2 cannot read is_admin');

-- Signed in as u1 (the owner)
reset role;
set local role authenticated;
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-000000000001","role":"authenticated"}', true);
select results_eq($$select slug from public.my_macros() order by slug$$,
    $$values ('blocked-one'), ('hidden-one'), ('pending-only'), ('public-one')$$, 'my_macros gives the owner all four of their macros');
select is((select pending_version from public.my_macros() where slug = 'public-one'), '1.1.0', 'and the owner sees their pending version there');
select throws_ok($$select pending_version from public.macros$$, '42501', null, 'the owner cannot read pending_version through the table');
select results_eq($$select version from public.macro_versions where macro_id = '10000000-0000-0000-0000-000000000001' order by version$$,
    $$values ('1.0.0'), ('1.1.0')$$, 'the owner also sees their pending version');
select results_eq($$select device_hash from public.installs$$, $$values (repeat('a', 20))$$, 'u1 sees only their own install row');
select throws_ok($$update public.macros set status = 'published', published_version = '9.9.9'$$, '42501', null, 'the owner cannot change status or versions either');

-- Admin
reset role;
update public.profiles set is_admin = true where id = '00000000-0000-0000-0000-000000000002';
set local role authenticated;
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-000000000002","role":"authenticated"}', true);
select is((select count(*) from public.macros where id::text like '10000000-%')::int, 5, 'an admin sees every macro (withdrawn ones too)');
select is((select count(*) from public.macro_versions where macro_id::text like '10000000-%')::int, 5, 'an admin sees every version');

-- The helper functions are not callable by clients
reset role;
set local role anon;
select throws_ok($$select public.rate_check(array['k'], array[1], array['1 minute']::interval[])$$, '42501', null, 'anon cannot call rate_check');
select throws_ok($$select public.market_publish(null, null, null, null, null, null, null, null, null, null)$$, '42501', null, 'anon cannot call market_publish');
select throws_ok($$select public.approve_version('10000000-0000-0000-0000-000000000002', '1.0.0')$$, '42501', null, 'anon cannot call approve_version');
reset role;
set local role authenticated;
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-000000000002","role":"authenticated"}', true);
select throws_ok($$select public.market_install(null, null, null, null, null, null, null)$$, '42501', null, 'a signed-in user cannot call market_install');
select throws_ok($$select public.recompute_retained_installs()$$, '42501', null, 'a signed-in user cannot recompute retained installs');
select throws_ok($$select public.cleanup_anonymous_users()$$, '42501', null, 'a signed-in user cannot run the cleanup');

select * from finish();
rollback;
