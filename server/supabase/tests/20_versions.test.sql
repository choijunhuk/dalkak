-- macro_versions are immutable (only pending -> approved/rejected may change); deleting an account takes the
-- author's macros and versions along, and leaves install rows behind without their user.
begin;
select plan(14);

insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-0000000000a1', 'authenticated', 'authenticated', 'author@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000a2', 'authenticated', 'authenticated', 'installer@example.com', now(), false);
insert into public.profiles (id, handle) values ('00000000-0000-0000-0000-0000000000a1', 'author-a1');
insert into public.macros (id, owner, slug, title, published_version, status) values
    ('20000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000a1', 'immutable-one', 'One', '1.0.0', 'published');
insert into public.macro_versions (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, review) values
    ('20000000-0000-0000-0000-000000000001', '1.0.0', 'x', encode(sha256(convert_to('x', 'UTF8')), 'hex'), '{"risk":"low"}', 1, 1, 'auto'),
    ('20000000-0000-0000-0000-000000000001', '1.1.0', 'y', encode(sha256(convert_to('y', 'UTF8')), 'hex'), '{"risk":"high"}', 1, 1, 'pending');
insert into public.installs (macro_id, user_id, device_hash, version, was_anonymous) values
    ('20000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000a2', repeat('d', 20), '1.0.0', false);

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

-- Deleting the installer keeps the install row, without the user.
select lives_ok($$delete from auth.users where id = '00000000-0000-0000-0000-0000000000a2'$$, 'an account can be deleted');
select is((select user_id from public.installs where device_hash = repeat('d', 20)), null, 'the install row stays with user_id cleared');
-- Deleting the author takes the macro and its versions (the immutability trigger lets a cascade through).
select lives_ok($$delete from auth.users where id = '00000000-0000-0000-0000-0000000000a1'$$, 'the author account can be deleted');
select is((select count(*) from public.macro_versions where macro_id = '20000000-0000-0000-0000-000000000001')::int, 0, 'the versions went with the macro');
select is((select count(*) from public.macros where id = '20000000-0000-0000-0000-000000000001')::int, 0, 'the macro went with its author');

select * from finish();
rollback;
