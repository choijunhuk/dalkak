-- adopt: an install without an account moves to the caller when the device and the macro match, whatever the macro's
-- state (a blocked macro is carried over and its block reaches the device). Other people's rows, other devices and
-- other macros are never moved. A macro made from a blocked original is refused.
begin;
select plan(13);

insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-0000000000f0', 'authenticated', 'authenticated', 'owner-f@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000f1', 'authenticated', 'authenticated', 'f1@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000f2', 'authenticated', 'authenticated', 'f2@example.com', now(), false);
insert into public.profiles (id, handle) values ('00000000-0000-0000-0000-0000000000f0', 'owner-f0');
insert into public.macros (id, owner, slug, title, published_version, status, block_reason) values
    ('80000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000f0', 'adopt-one', 'A1', '1.0.0', 'published', null),
    ('80000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-0000000000f0', 'adopt-two', 'A2', '1.0.0', 'blocked', 'steals data'),
    ('80000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-0000000000f0', 'adopt-three', 'A3', '1.0.0', 'published', null);
insert into public.installs (id, macro_id, user_id, device_hash, version, was_anonymous) values
    ('81000000-0000-0000-0000-000000000001', '80000000-0000-0000-0000-000000000001', null, repeat('a', 20), '1.0.0', true),
    ('81000000-0000-0000-0000-000000000002', '80000000-0000-0000-0000-000000000002', null, repeat('a', 20), '1.0.0', true),
    ('81000000-0000-0000-0000-000000000003', '80000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-0000000000f2', repeat('a', 20), '1.0.0', false),
    ('81000000-0000-0000-0000-000000000004', '80000000-0000-0000-0000-000000000001', null, repeat('b', 20), '1.0.0', true);

-- Somebody else's row (it has an account) is not moved.
select is(public.market_adopt_install('00000000-0000-0000-0000-0000000000f1', '81000000-0000-0000-0000-000000000003', '80000000-0000-0000-0000-000000000003', repeat('a', 20)), null, 'a row with an account is not adopted');
select is((select user_id from public.installs where id = '81000000-0000-0000-0000-000000000003'), '00000000-0000-0000-0000-0000000000f2'::uuid, 'and it stays with its account');
-- Another device.
select is(public.market_adopt_install('00000000-0000-0000-0000-0000000000f1', '81000000-0000-0000-0000-000000000004', '80000000-0000-0000-0000-000000000001', repeat('a', 20)), null, 'another device hash is not adopted');
-- Another macro.
select is(public.market_adopt_install('00000000-0000-0000-0000-0000000000f1', '81000000-0000-0000-0000-000000000001', '80000000-0000-0000-0000-000000000003', repeat('a', 20)), null, 'another macro is not adopted');
select is((select user_id from public.installs where id = '81000000-0000-0000-0000-000000000001'), null, 'a refused row stays without an account');
-- An unknown id.
select is(public.market_adopt_install('00000000-0000-0000-0000-0000000000f1', '81000000-0000-0000-0000-0000000000ff', '80000000-0000-0000-0000-000000000001', repeat('a', 20)), null, 'an unknown install is not adopted');

-- The right row moves, with the same id and the macro's state.
select is((select public.market_adopt_install('00000000-0000-0000-0000-0000000000f1', '81000000-0000-0000-0000-000000000001', '80000000-0000-0000-0000-000000000001', repeat('a', 20)) ->> 'install_id'), '81000000-0000-0000-0000-000000000001', 'the same install id');
select is((select user_id from public.installs where id = '81000000-0000-0000-0000-000000000001'), '00000000-0000-0000-0000-0000000000f1'::uuid, 'the row belongs to the caller');

-- A blocked macro moves too, and the heartbeat of the new account says blocked.
select is((select public.market_adopt_install('00000000-0000-0000-0000-0000000000f1', '81000000-0000-0000-0000-000000000002', '80000000-0000-0000-0000-000000000002', repeat('a', 20)) ->> 'macro_status'), 'blocked', 'a blocked macro is adopted and says so');
select is((select public.market_heartbeat('00000000-0000-0000-0000-0000000000f1', '[{"install_id":"81000000-0000-0000-0000-000000000002","enabled":true}]'::jsonb) -> 0 ->> 'macro_status'), 'blocked', 'the heartbeat returns blocked');

-- A macro made from a blocked original is refused (the caller did install it).
select throws_ok($$select public.market_publish('00000000-0000-0000-0000-0000000000f1', 'fork-of-blocked', '1.0.0', 'F', '', 'x', '{"risk":"low","variant":"any"}'::jsonb, 1, '', '80000000-0000-0000-0000-000000000002')$$, 'P0001', 'FORKED_FROM_BLOCKED', 'forked_from a blocked macro is refused');
select lives_ok($$select public.market_publish('00000000-0000-0000-0000-0000000000f1', 'fork-of-open', '1.0.0', 'F', '', 'x', '{"risk":"low","variant":"any"}'::jsonb, 1, '', '80000000-0000-0000-0000-000000000001')$$, 'forked_from an open macro is accepted');
select is((select count(*)::int from public.macros where slug = 'fork-of-blocked'), 0, 'nothing was made from the blocked one');

select * from finish();
rollback;
