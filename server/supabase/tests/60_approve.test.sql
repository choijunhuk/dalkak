-- approve_version: admins (and the service role, and a direct database session such as Studio) only.
begin;
select plan(19);

insert into auth.users (id, aud, role, email, email_confirmed_at, is_anonymous) values
    ('00000000-0000-0000-0000-0000000000d1', 'authenticated', 'authenticated', 'admin-d@example.com', now(), false),
    ('00000000-0000-0000-0000-0000000000d2', 'authenticated', 'authenticated', 'author-d@example.com', now(), false);
insert into public.profiles (id, handle, is_admin) values
    ('00000000-0000-0000-0000-0000000000d1', 'admin-d1', true), ('00000000-0000-0000-0000-0000000000d2', 'author-d2', false);
insert into public.macros (id, owner, slug, title, published_version, pending_version, status, variant) values
    ('60000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000d2', 'approve-new', 'A1', null, '1.0.0', 'pending_review', 'any'),
    ('60000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-0000000000d2', 'approve-update', 'A2', '1.0.0', '1.1.0', 'published', 'any'),
    ('60000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-0000000000d2', 'approve-blocked', 'A3', '1.0.0', '1.1.0', 'blocked', 'any'),
    ('60000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-0000000000d2', 'approve-service', 'A4', '1.0.0', '1.1.0', 'published', 'any');
insert into public.macro_versions (macro_id, version, yaml, yaml_sha256, facts, registry_version, min_app_version, review)
select m, v, 'x', encode(sha256(convert_to('x', 'UTF8')), 'hex'), '{"variant":"full"}', 1, 1, r
from (values
    ('60000000-0000-0000-0000-000000000001'::uuid, '1.0.0', 'pending'),
    ('60000000-0000-0000-0000-000000000002'::uuid, '1.0.0', 'auto'),
    ('60000000-0000-0000-0000-000000000002'::uuid, '0.9.0', 'pending'),
    ('60000000-0000-0000-0000-000000000002'::uuid, '1.1.0', 'pending'),
    ('60000000-0000-0000-0000-000000000003'::uuid, '1.0.0', 'auto'),
    ('60000000-0000-0000-0000-000000000003'::uuid, '1.1.0', 'pending'),
    ('60000000-0000-0000-0000-000000000004'::uuid, '1.0.0', 'auto'),
    ('60000000-0000-0000-0000-000000000004'::uuid, '1.1.0', 'pending')
) as t (m, v, r);

-- A visitor and the (non-admin) author cannot approve.
set local role anon;
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000001', '1.0.0')$$, '42501', null, 'a visitor cannot approve');
reset role;
set local role authenticated;
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-0000000000d2","role":"authenticated"}', true);
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000001', '1.0.0')$$, 'P0001', 'FORBIDDEN', 'the author cannot approve their own version');
select is((select published_version from public.macros where id = '60000000-0000-0000-0000-000000000001'), null, 'nothing changed');

-- An admin can.
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-0000000000d1","role":"authenticated"}', true);
select lives_ok($$select public.approve_version('60000000-0000-0000-0000-000000000001', '1.0.0')$$, 'an admin approves a new macro');
reset role;
select is((select (status, published_version, pending_version, variant)::text from public.macros where id = '60000000-0000-0000-0000-000000000001'),
    '(published,1.0.0,,full)', 'the macro is published, nothing is pending, the variant follows the version');
select is((select review from public.macro_versions where macro_id = '60000000-0000-0000-0000-000000000001'), 'approved', 'the version is marked approved');
set local role authenticated;
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-0000000000d1","role":"authenticated"}', true);
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000001', '1.0.0')$$, 'P0001', 'NOT_PENDING', 'a version is approved once');
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000002', '0.9.0')$$, 'P0001', 'VERSION_NOT_INCREASED', 'an older pending version cannot replace the published one');
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000002', '9.9.9')$$, 'P0001', 'NOT_FOUND', 'unknown version');
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000003', '1.1.0')$$, 'P0001', 'MACRO_BLOCKED', 'a blocked macro cannot be approved');

-- A direct database session (no token at all) is what Studio's SQL editor is.
reset role;
select set_config('request.jwt.claims', '', true);
select lives_ok($$select public.approve_version('60000000-0000-0000-0000-000000000002', '1.1.0')$$, 'a direct session approves');
select is((select (published_version, pending_version)::text from public.macros where id = '60000000-0000-0000-0000-000000000002'), '(1.1.0,)', 'the update replaces the published version');

-- The service role too.
set local role service_role;
select set_config('request.jwt.claims', '{"role":"service_role"}', true);
select lives_ok($$select public.approve_version('60000000-0000-0000-0000-000000000004', '1.1.0')$$, 'the service role approves');
reset role;
select is((select published_version from public.macros where id = '60000000-0000-0000-0000-000000000004'), '1.1.0', 'and it took effect');

-- Another signed-in user with no profile is not an admin.
set local role authenticated;
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-0000000000ff","role":"authenticated"}', true);
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000003', '1.1.0')$$, 'P0001', 'FORBIDDEN', 'an account without a profile is not an admin');
-- A client role whose token carries no claims at all is not a direct session either (it used to pass).
select set_config('request.jwt.claims', '', true);
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000003', '1.1.0')$$, 'P0001', 'FORBIDDEN', 'a signed-in role with no JWT claims is refused');
reset role;
set local role anon;
select set_config('request.jwt.claims', '', true);
select throws_ok($$select public.approve_version('60000000-0000-0000-0000-000000000003', '1.1.0')$$, '42501', null, 'the anon role is refused outright');
reset role;
select is((select review from public.macro_versions where macro_id = '60000000-0000-0000-0000-000000000003' and version = '1.1.0'), 'pending', 'the blocked macro keeps its pending version');
select is((select review from public.macro_versions where macro_id = '60000000-0000-0000-0000-000000000002' and version = '0.9.0'), 'pending', 'the skipped old version stays pending for the admin to reject');

select * from finish();
rollback;
