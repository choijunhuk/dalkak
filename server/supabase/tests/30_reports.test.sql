-- Reports: only an email-linked account that installed the macro counts; five of them hide the macro.
begin;
select plan(16);

-- owner, six eligible reporters (r1..r6), and the people who must not be able to report.
insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous)
select ('00000000-0000-0000-0000-0000000001' || lpad(n::text, 2, '0'))::uuid, 'authenticated', 'authenticated',
       'r' || n || '@example.com', now(), false
from generate_series(1, 6) as n;
insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-000000000100', 'authenticated', 'authenticated', 'owner@example.com', now(), false),
    ('00000000-0000-0000-0000-000000000201', 'authenticated', 'authenticated', null, null, true),
    ('00000000-0000-0000-0000-000000000202', 'authenticated', 'authenticated', 'unconfirmed@example.com', null, false),
    ('00000000-0000-0000-0000-000000000203', 'authenticated', 'authenticated', 'noinstall@example.com', now(), false);
insert into public.profiles (id, handle) values ('00000000-0000-0000-0000-000000000100', 'owner-100');
insert into public.macros (id, owner, slug, title, published_version, status) values
    ('30000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000100', 'reported-one', 'R1', '1.0.0', 'published'),
    ('30000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000100', 'reported-blocked', 'R2', '1.0.0', 'blocked');
insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous)
select m, u, repeat(substr(md5(m::text || u::text), 1, 1), 20), '1.0.0', false
from unnest(array['30000000-0000-0000-0000-000000000001'::uuid, '30000000-0000-0000-0000-000000000002'::uuid]) as m,
     unnest(array['00000000-0000-0000-0000-000000000101', '00000000-0000-0000-0000-000000000102', '00000000-0000-0000-0000-000000000103',
                  '00000000-0000-0000-0000-000000000104', '00000000-0000-0000-0000-000000000105', '00000000-0000-0000-0000-000000000106',
                  '00000000-0000-0000-0000-000000000201', '00000000-0000-0000-0000-000000000202', '00000000-0000-0000-0000-000000000100']::uuid[]) as u;
-- (same-digit device hashes can collide between users; the unique index is per user, so that is fine)

select throws_ok($$insert into public.reports values ('30000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000203', 'spam')$$,
    'P0001', 'REPORT_NOT_ALLOWED', 'no install, no report');
select throws_ok($$insert into public.reports values ('30000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000201', 'spam')$$,
    'P0001', 'REPORT_NOT_ALLOWED', 'an anonymous account cannot report');
select throws_ok($$insert into public.reports values ('30000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000202', 'spam')$$,
    'P0001', 'REPORT_NOT_ALLOWED', 'an account whose email was never confirmed cannot report');
select throws_ok($$insert into public.reports values ('30000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000100', 'spam')$$,
    'P0001', 'REPORT_NOT_ALLOWED', 'the owner cannot report their own macro');
select is((select count(*) from public.reports where macro_id::text like '30000000-%')::int, 0, 'refused reports are not stored, so they are not counted');

select lives_ok($$select public.market_report(('00000000-0000-0000-0000-0000000001' || lpad(n::text, 2, '0'))::uuid, '30000000-0000-0000-0000-000000000001', 'spam') from generate_series(1, 4) as n$$,
    'four eligible reports');
select is((select status from public.macros where id = '30000000-0000-0000-0000-000000000001'), 'published', 'four reports do not hide');
select throws_ok($$select public.market_report('00000000-0000-0000-0000-000000000101', '30000000-0000-0000-0000-000000000001', 'again')$$,
    'P0001', 'ALREADY_REPORTED', 'one report per person per macro');
select is((select status from public.macros where id = '30000000-0000-0000-0000-000000000001'), 'published', 'a repeated report does not count twice');
select lives_ok($$select public.market_report('00000000-0000-0000-0000-000000000105', '30000000-0000-0000-0000-000000000001', 'spam')$$, 'the fifth report');
select is((select status from public.macros where id = '30000000-0000-0000-0000-000000000001'), 'hidden', 'five reports hide the macro');
select is((select count(*) from public.macros where id = '30000000-0000-0000-0000-000000000001' and published_version = '1.0.0')::int, 1,
    'hiding keeps the published version (installed devices keep working)');
select lives_ok($$select public.market_report('00000000-0000-0000-0000-000000000106', '30000000-0000-0000-0000-000000000001', 'spam')$$, 'a sixth report is stored');
select is((select status from public.macros where id = '30000000-0000-0000-0000-000000000001'), 'hidden', 'still hidden');

-- Reports never lift or override a block.
select lives_ok($$select public.market_report(('00000000-0000-0000-0000-0000000001' || lpad(n::text, 2, '0'))::uuid, '30000000-0000-0000-0000-000000000002', 'spam') from generate_series(1, 6) as n$$,
    'six reports on a blocked macro');
select is((select status from public.macros where id = '30000000-0000-0000-0000-000000000002'), 'blocked', 'a blocked macro stays blocked');

select * from finish();
rollback;
