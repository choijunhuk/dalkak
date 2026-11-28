-- Anonymous accounts idle for 30 days with no installs are deleted; everything else stays.
begin;
select plan(9);

insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous, created_at, updated_at, last_sign_in_at) values
    ('00000000-0000-0000-0000-0000000000c1', 'authenticated', 'authenticated', null, null, true, now() - interval '40 days', now() - interval '40 days', now() - interval '40 days'),
    ('00000000-0000-0000-0000-0000000000c2', 'authenticated', 'authenticated', null, null, true, now() - interval '40 days', now() - interval '40 days', now() - interval '40 days'),
    ('00000000-0000-0000-0000-0000000000c3', 'authenticated', 'authenticated', null, null, true, now() - interval '2 days', now() - interval '2 days', now() - interval '2 days'),
    ('00000000-0000-0000-0000-0000000000c4', 'authenticated', 'authenticated', 'old@example.com', now(), false, now() - interval '400 days', now() - interval '400 days', now() - interval '400 days'),
    ('00000000-0000-0000-0000-0000000000c5', 'authenticated', 'authenticated', null, null, true, now() - interval '40 days', now() - interval '40 days', now() - interval '40 days'),
    ('00000000-0000-0000-0000-0000000000c6', 'authenticated', 'authenticated', null, null, true, now() - interval '31 days', now() - interval '31 days', now() - interval '31 days'),
    ('00000000-0000-0000-0000-0000000000c7', 'authenticated', 'authenticated', null, null, true, now() - interval '29 days', now() - interval '29 days', now() - interval '29 days');
-- c2 installed something; c5 was seen recently (a fresh session); c6 is just over the line, c7 just under it.
insert into public.profiles (id, handle) values ('00000000-0000-0000-0000-0000000000c4', 'old-owner-c4');
insert into public.macros (id, owner, slug, title, published_version, status) values
    ('50000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000c4', 'cleanup-one', 'C1', '1.0.0', 'published');
insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous) values
    ('50000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000c2', repeat('c', 20), '1.0.0', true);
insert into auth.sessions (id, user_id, created_at, updated_at, refreshed_at) values
    (gen_random_uuid(), '00000000-0000-0000-0000-0000000000c5', now() - interval '40 days', now() - interval '1 day', now() - interval '1 day');
insert into public.rate_events (key, at) values ('cleanup-old', now() - interval '3 days'), ('cleanup-new', now() - interval '1 hour');

select lives_ok($$select public.cleanup_anonymous_users()$$, 'the cleanup runs');
select is((select count(*) from auth.users where id = '00000000-0000-0000-0000-0000000000c1')::int, 0, 'idle anonymous account with no installs: deleted');
select is((select count(*) from auth.users where id = '00000000-0000-0000-0000-0000000000c2')::int, 1, 'anonymous account with an install: kept');
select is((select count(*) from auth.users where id = '00000000-0000-0000-0000-0000000000c3')::int, 1, 'recent anonymous account: kept');
select is((select count(*) from auth.users where id = '00000000-0000-0000-0000-0000000000c4')::int, 1, 'old email account: kept');
select is((select count(*) from auth.users where id = '00000000-0000-0000-0000-0000000000c5')::int, 1, 'anonymous account with a recent session: kept');
select is((select count(*) from auth.users where id = '00000000-0000-0000-0000-0000000000c6')::int, 0, '31 days idle: deleted');
select is((select count(*) from auth.users where id = '00000000-0000-0000-0000-0000000000c7')::int, 1, '29 days idle: kept');
select is((select array_agg(key order by key) from public.rate_events where key like 'cleanup-%'), array['cleanup-new'], 'old call counts are dropped');

select * from finish();
rollback;
