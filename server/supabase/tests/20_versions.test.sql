-- macro_versions are immutable (only pending -> approved/rejected may change). Account deletion withdraws the
-- author's macros (rows stay; versions go unless blocked or hidden) and leaves install rows behind without their user.
begin;
select plan(28);

insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-0000000000a1', 'authenticated', 'authenticated', 'author@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000a2', 'authenticated', 'authenticated', 'installer@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000a3', 'authenticated', 'authenticated', 'installer3@example.com', now(), false);
insert into public.profiles (id, handle) values ('00000000-0000-0000-0000-0000000000a1', 'author-a1');
insert into public.macros (id, owner, slug, title, published_version, status) values
    ('20000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000a1', 'immutable-one', 'One', '1.0.0', 'published');
insert into public.macro_versions (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, review) values
    ('20000000-0000-0000-0000-000000000001', '1.0.0', 'x', encode(sha256(convert_to('x', 'UTF8')), 'hex'), '{"risk":"low"}', 1, 1, 'auto'),
    ('20000000-0000-0000-0000-000000000001', '1.1.0', 'y', encode(sha256(convert_to('y', 'UTF8')), 'hex'), '{"risk":"high"}', 1, 1, 'pending');
insert into public.macros (id, owner, slug, title, published_version, status) values
    ('20000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-0000000000a1', 'blocked-keep', 'Blocked', '1.0.0', 'blocked'),
    ('20000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-0000000000a1', 'hidden-keep', 'Hidden', '1.0.0', 'hidden');
insert into public.macro_versions (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, review)
select m, '1.0.0', 'x', encode(sha256(convert_to('x', 'UTF8')), 'hex'), '{"risk":"low"}', 1, 1, 'auto'
from unnest(array['20000000-0000-0000-0000-000000000002'::uuid, '20000000-0000-0000-0000-000000000003'::uuid]) as m;
insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous, account_created_at, ip_prefix_hash) values
    ('20000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000a2', repeat('d', 20), '1.0.0', false, now(), 'some-hash'),
    ('20000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000a3', repeat('e', 20), '1.0.0', false, now(), 'keep-hash');

select throws_ok($$update public.macro_versions set yaml = 'z', yaml_sha256 = encode(sha256(convert_to('z', 'UTF8')), 'hex') where version = '1.0.0' and macro_id = '20000000-0000-0000-0000-000000000001'$$,
    'P0001', 'IMMUTABLE_VERSION', 'the YAML of a version cannot change');
select throws_ok($$update public.macro_versions set facts = '{"risk":"low"}' where version = '1.1.0' and macro_id = '20000000-0000-0000-0000-000000000001'$$,
    'P0001', 'IMMUTABLE_VERSION', 'the facts of a version cannot change');
select throws_ok($$delete from public.macro_versions where version = '1.0.0' and macro_id = '20000000-0000-0000-0000-000000000001'$$,
    'P0001', 'IMMUTABLE_VERSION', 'a version cannot be deleted while its macro exists');
select throws_ok($$update public.macro_versions set review = 'pending' where version = '1.0.0' and macro_id = '20000000-0000-0000-0000-000000000001'$$,
    'P0001', 'IMMUTABLE_VERSION', 'an auto-approved version cannot go back to pending');
select throws_ok($$update public.macro_versions set review = 'approved', changelog = 'sneaky' where version = '1.1.0' and macro_id = '20000000-0000-0000-0000-000000000001'$$,
    'P0001', 'IMMUTABLE_VERSION', 'approval cannot carry another change with it');
select lives_ok($$update public.macro_versions set review = 'approved' where version = '1.1.0' and macro_id = '20000000-0000-0000-0000-000000000001'$$,
    'pending -> approved is the one allowed change');
select throws_ok($$update public.macro_versions set review = 'pending' where version = '1.1.0' and macro_id = '20000000-0000-0000-0000-000000000001'$$,
    'P0001', 'IMMUTABLE_VERSION', 'an approved version cannot go back');
select throws_ok($$insert into public.macro_versions (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, review)
    values ('20000000-0000-0000-0000-000000000001', '2.0.0', 'q', repeat('0', 64), '{}', 1, 1, 'auto')$$,
    '23514', null, 'the stored hash must match the stored text');
select throws_ok($$insert into public.macro_versions (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, review)
    values ('20000000-0000-0000-0000-000000000001', '2.0', 'q', encode(sha256(convert_to('q', 'UTF8')), 'hex'), '{}', 1, 1, 'auto')$$,
    '23514', null, 'versions are three numbers');

-- Account deletion, database part: market_withdraw_account runs first, then the auth user goes.
-- The installer: the IP hash and account age are cleared, the device hash stays, other people's rows are untouched.
select lives_ok($$select public.market_withdraw_account('00000000-0000-0000-0000-0000000000a2')$$, 'the installer is withdrawn');
select is((select ip_prefix_hash from public.installs where device_hash = repeat('d', 20)), null, 'the IP hash is cleared');
select is((select account_created_at from public.installs where device_hash = repeat('d', 20)), null, 'the account age is cleared');
select is((select count(*) from public.installs where device_hash = repeat('d', 20))::int, 1, 'the install row and its device hash stay');
select is((select ip_prefix_hash from public.installs where device_hash = repeat('e', 20)), 'keep-hash', 'another account''s install is untouched');
select lives_ok($$delete from auth.users where id = '00000000-0000-0000-0000-0000000000a2'$$, 'an account can be deleted');
select is((select user_id from public.installs where device_hash = repeat('d', 20)), null, 'the install row stays with user_id cleared');
-- The author: a published macro is withdrawn and loses its versions; blocked and hidden macros keep theirs.
select lives_ok($$select public.market_withdraw_account('00000000-0000-0000-0000-0000000000a1')$$, 'the author is withdrawn');
select is((select status from public.macros where id = '20000000-0000-0000-0000-000000000001'), 'withdrawn', 'the published macro is withdrawn');
select is((select pending_version from public.macros where id = '20000000-0000-0000-0000-000000000001'), null, 'its pending version is cleared');
select is((select count(*) from public.macro_versions where macro_id = '20000000-0000-0000-0000-000000000001')::int, 0, 'its versions are deleted');
select is((select status from public.macros where id = '20000000-0000-0000-0000-000000000002'), 'blocked', 'a blocked macro stays blocked');
select is((select count(*) from public.macro_versions where macro_id = '20000000-0000-0000-0000-000000000002')::int, 1, 'a blocked macro keeps its version as evidence');
select is((select status from public.macros where id = '20000000-0000-0000-0000-000000000003'), 'hidden', 'a hidden macro stays hidden');
select is((select count(*) from public.macro_versions where macro_id = '20000000-0000-0000-0000-000000000003')::int, 1, 'a hidden macro keeps its version');
select lives_ok($$delete from auth.users where id = '00000000-0000-0000-0000-0000000000a1'$$, 'the author account can be deleted');
select is((select (count(*), count(owner))::text from public.macros where id::text like '20000000-%'), '(3,0)', 'all three macro rows stay, owner cleared');
select throws_ok($$delete from public.macro_versions where macro_id = '20000000-0000-0000-0000-000000000002'$$,
    'P0001', 'IMMUTABLE_VERSION', 'the delete exception is closed again after the withdrawal');
select lives_ok($$select public.market_withdraw_account('00000000-0000-0000-0000-0000000000a1')$$, 'withdrawing twice is harmless');

select * from finish();
rollback;
