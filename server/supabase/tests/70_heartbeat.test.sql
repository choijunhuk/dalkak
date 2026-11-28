-- heartbeat: enabled days count only inside the first 7 days, items go in install_id order, every item
-- (unknown ids too) uses call budget, and a user may call 20 times a day.
begin;
select plan(10);

insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-0000000000e0', 'authenticated', 'authenticated', 'owner-e@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000e1', 'authenticated', 'authenticated', 'e1@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000e2', 'authenticated', 'authenticated', 'e2@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000e3', 'authenticated', 'authenticated', 'e3@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000e4', 'authenticated', 'authenticated', 'e4@example.com', now(), false);
insert into public.profiles (id, handle) values ('00000000-0000-0000-0000-0000000000e0', 'owner-e0');
insert into public.macros (id, owner, slug, title, published_version, status) values
    ('70000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000e0', 'heartbeat-one', 'H1', '1.0.0', 'published');
insert into public.installs (id, macro_id, user_id, device_hash, version, was_anonymous, installed_at) values
    ('71000000-0000-0000-0000-00000000000a', '70000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000e1', repeat('a', 20), '1.0.0', false, now() - interval '6 days'),
    ('71000000-0000-0000-0000-00000000000b', '70000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000e1', repeat('b', 20), '1.0.0', false, now() - interval '7 days' - interval '1 minute'),
    ('71000000-0000-0000-0000-00000000000c', '70000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000e1', repeat('c', 20), '1.0.0', false, now() - interval '7 days' + interval '1 minute'),
    ('71000000-0000-0000-0000-0000000000a1', '70000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000e4', repeat('1', 20), '1.0.0', false, now()),
    ('71000000-0000-0000-0000-0000000000b1', '70000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000e4', repeat('2', 20), '1.0.0', false, now());

do $$ begin
    perform public.market_heartbeat('00000000-0000-0000-0000-0000000000e1', jsonb_build_array(
        jsonb_build_object('install_id', '71000000-0000-0000-0000-00000000000a', 'enabled', true),
        jsonb_build_object('install_id', '71000000-0000-0000-0000-00000000000b', 'enabled', true),
        jsonb_build_object('install_id', '71000000-0000-0000-0000-00000000000c', 'enabled', true)));
end $$;
select is((select enabled_days from public.installs where id = '71000000-0000-0000-0000-00000000000a'), 1, 'day 6 of the install counts');
select is((select enabled_days from public.installs where id = '71000000-0000-0000-0000-00000000000b'), 0, 'a day after the first 7 days does not count');
select isnt((select last_enabled_at from public.installs where id = '71000000-0000-0000-0000-00000000000b'), null, 'but the report still sets last_enabled_at');
select is((select enabled_days from public.installs where id = '71000000-0000-0000-0000-00000000000c'), 1, 'one minute before day 7 still counts');

-- 20 calls a day per user; the 21st is refused.
select lives_ok($$select public.market_heartbeat('00000000-0000-0000-0000-0000000000e2', '[]'::jsonb) from generate_series(1, 20)$$, '20 calls in a day');
select throws_ok($$select public.market_heartbeat('00000000-0000-0000-0000-0000000000e2', '[]'::jsonb)$$, 'P0001', 'RATE_LIMITED', 'the 21st call is refused');

-- An unknown install id answers not_found twice a day, then rate_limited: probing is not free.
select is((select public.market_heartbeat('00000000-0000-0000-0000-0000000000e3', '[{"install_id":"71000000-0000-0000-0000-0000000000ff"}]'::jsonb) -> 0 ->> 'result'), 'not_found', 'unknown id: not_found');
select is((select public.market_heartbeat('00000000-0000-0000-0000-0000000000e3', '[{"install_id":"71000000-0000-0000-0000-0000000000ff"}]'::jsonb) -> 0 ->> 'result'), 'not_found', 'unknown id again: not_found');
select is((select public.market_heartbeat('00000000-0000-0000-0000-0000000000e3', '[{"install_id":"71000000-0000-0000-0000-0000000000ff"}]'::jsonb) -> 0 ->> 'result'), 'rate_limited', 'third time: rate_limited');

-- Results follow install_id order whatever order the items came in.
select is((select public.market_heartbeat('00000000-0000-0000-0000-0000000000e4', jsonb_build_array(
        jsonb_build_object('install_id', '71000000-0000-0000-0000-0000000000b1'),
        jsonb_build_object('install_id', '71000000-0000-0000-0000-0000000000a1'))) -> 0 ->> 'install_id'),
    '71000000-0000-0000-0000-0000000000a1', 'items are handled in install_id order');

select * from finish();
rollback;
