"""End-to-end flows against the local stack: accounts, publish rules, review queue, install, heartbeat, reports'
inputs, blocking, call limits, account deletion, and what the browse list shows. Needs `supabase start` and
`supabase functions serve`. Every test makes its own accounts and macros, so the order does not matter."""
import hashlib
import unittest
import uuid

import support
from support import anonymous_session, device_hash, fn, linked_session, macro_yaml, publish, rest, service, unique_slug

DYNAMIC_URL_STEP = '  - http.request: {url: "https://{{trigger.host}}/x"}'


def admin_session():
    session = linked_session()
    status, data = service("/profiles", method="POST", body={"id": session["user"]["id"], "handle": "admin-" + uuid.uuid4().hex[:8], "is_admin": True})
    assert status == 201, (status, data)
    return session


def publish_ok(session, slug, version="1.0.0", steps="  - notify: {title: hi, text: hello}", **kw):
    status, data = publish(session, slug, version, macro_yaml(slug, version, steps=steps, **{k: v for k, v in kw.items() if k in ("when", "vars", "name")}),
                           **{k: v for k, v in kw.items() if k not in ("when", "vars", "name")})
    assert status == 200, (status, data)
    return data


def install(session, macro_id, version="1.0.0"):
    return fn("install", session, {"macro_id": macro_id, "version": version, "device_hash": device_hash()})


class Accounts(unittest.TestCase):
    def test_anonymous_cannot_publish_or_report(self):
        anon = anonymous_session()
        slug = unique_slug()
        status, data = publish(anon, slug, "1.0.0", macro_yaml(slug))
        self.assertEqual((403, "ANONYMOUS_NOT_ALLOWED"), (status, data["error"]))
        status, data = fn("report", anon, {"macro_id": str(uuid.uuid4()), "reason": "x"})
        self.assertEqual((403, "ANONYMOUS_NOT_ALLOWED"), (status, data["error"]))

    def test_no_user_token_is_refused(self):
        status, data = fn("publish", None, {})
        self.assertEqual((401, "UNAUTHENTICATED"), (status, data["error"]))
        status, data = fn("install", None, {})
        self.assertEqual((401, "UNAUTHENTICATED"), (status, data["error"]))

    def test_email_link_needs_the_code(self):
        # An email that was never confirmed does not make an account publish-capable.
        session = anonymous_session()
        status, _ = support.request("PUT", support.env()["API_URL"] + "/auth/v1/user", token=session["access_token"], body={"email": "unconfirmed-%s@example.com" % uuid.uuid4().hex[:8]})
        self.assertEqual(200, status)
        slug = unique_slug()
        status, data = publish(session, slug, "1.0.0", macro_yaml(slug))
        self.assertEqual((403, "ANONYMOUS_NOT_ALLOWED"), (status, data["error"]))

    def test_linked_account_publishes(self):
        owner = linked_session()
        slug = unique_slug()
        data = publish_ok(owner, slug)
        self.assertEqual({"review": "auto", "published": True, "status": "published", "version": "1.0.0", "slug": slug}, {k: data[k] for k in ("review", "published", "status", "version", "slug")})
        # A visitor with no account reads it, with its facts, and the stored hash matches the stored text.
        status, rows = rest("/macros?slug=eq.%s&select=id,slug,published_version,status" % slug)
        self.assertEqual(1, len(rows))
        status, versions = rest("/macro_versions?macro_id=eq.%s&select=version,yaml,yaml_sha256,facts,review,registry_version" % rows[0]["id"])
        self.assertEqual("auto", versions[0]["review"])
        self.assertEqual(hashlib.sha256(versions[0]["yaml"].encode("utf-8")).hexdigest(), versions[0]["yaml_sha256"])
        self.assertEqual("low", versions[0]["facts"]["risk"])


class PublishRules(unittest.TestCase):
    def test_refused_documents(self):
        owner = linked_session()
        cases = {
            "SECRET_DEFAULT": dict(vars="vars:\n  token: {type: string, secret: true, default: abc}\n"),
            "CREDENTIAL_HEADER": dict(steps='  - http.request: {url: "https://a.example.com/", headers: {Authorization: "Bearer abc"}}'),
            "CREDENTIAL_QUERY": dict(steps='  - http.request: {url: "https://a.example.com/?api_key=abc"}'),
            "USES_CALL": dict(steps="  - call: {macro: other}"),
            "USES_WEBHOOK": dict(when="  - webhook: {}"),
            "USES_MACRO_CONTROL": dict(steps="  - macro.enable: {macro: other}"),
            "HOST_HEADER": dict(steps='  - http.request: {url: "https://a.example.com/", headers: {Host: evil.example}}'),
            "SECRET_LITERAL_SET": dict(vars="vars:\n  token: {type: string, secret: true}\n", steps='  - var.set: {name: token, value: "REAL-SECRET"}'),
            "UNKNOWN_TYPE": dict(steps="  - not.a.real.action: {}"),
        }
        for code, parts in cases.items():
            with self.subTest(code):
                slug = unique_slug()
                body = macro_yaml(slug, **parts)
                status, data = publish(owner, slug, "1.0.0", body)
                self.assertEqual((422, "CHECK_FAILED"), (status, data["error"]), data)
                self.assertIn(code, [issue["code"] for issue in data["issues"]])
                # Nothing was stored.
                self.assertEqual([], service("/macros?slug=eq." + slug)[1])

    def test_request_and_file_must_agree(self):
        owner = linked_session()
        slug = unique_slug()
        status, data = publish(owner, slug, "1.0.0", macro_yaml(unique_slug()))
        self.assertEqual((422, "ID_MISMATCH"), (status, data["error"]))
        status, data = publish(owner, slug, "1.0.1", macro_yaml(slug, "1.0.0"))
        self.assertEqual((422, "VERSION_MISMATCH"), (status, data["error"]))
        status, data = publish(owner, slug, "1.0.0", "dalkak: 1\nid: " + slug + "\nunknown_key: 1\nversion: 1.0.0\n")
        self.assertEqual((422, "INVALID_DOCUMENT"), (status, data["error"]))
        status, data = publish(owner, slug, "1.0.0", "a: &x [1]\nb: *x\n")
        self.assertEqual(422, status)

    def test_oversize_and_anchor_bombs_are_refused_before_parsing(self):
        owner = linked_session()
        slug = unique_slug()
        status, data = publish(owner, slug, "1.0.0", macro_yaml(slug) + "# " + "x" * (256 * 1024))
        self.assertEqual((422, "CHECK_FAILED"), (status, data["error"]))
        self.assertEqual("TOO_LARGE", data["issues"][0]["code"])
        bomb = "dalkak: 1\nid: %s\nname: x\nversion: 1.0.0\nvars:\n  a: {type: list, default: &a0 [x]}\n" % slug + "".join(
            "  b%d: {type: list, default: &a%d [*a%d, *a%d]}\n" % (i, i + 1, i, i) for i in range(0, 40))
        status, data = publish(owner, slug, "1.0.0", bomb)
        self.assertEqual((422, "INVALID_DOCUMENT"), (status, data["error"]))
        self.assertEqual("YAML_LIMIT", data["reason"])

    def test_other_account_cannot_add_a_version(self):
        owner, other = linked_session(), linked_session()
        slug = unique_slug()
        publish_ok(owner, slug)
        status, data = publish(other, slug, "1.1.0", macro_yaml(slug, "1.1.0"))
        self.assertEqual((403, "FORBIDDEN"), (status, data["error"]))

    def test_version_must_increase(self):
        owner = linked_session()
        slug = unique_slug()
        publish_ok(owner, slug, "1.2.0")
        for version in ("1.1.0", "1.2.0", "0.9.9"):
            with self.subTest(version):
                status, data = publish(owner, slug, version, macro_yaml(slug, version))
                self.assertEqual((409, "VERSION_NOT_INCREASED"), (status, data["error"]))
        publish_ok(owner, slug, "1.10.0")  # numeric, not text, order

    def test_publish_calls_are_counted(self):
        owner = linked_session()
        slug = unique_slug()
        for _ in range(10):
            status, _ = publish(owner, slug, "1.0.0", macro_yaml(unique_slug()))  # refused, but still a call
            self.assertEqual(422, status)
        status, data = publish(owner, slug, "1.0.0", macro_yaml(slug))
        self.assertEqual((429, "RATE_LIMITED"), (status, data["error"]))

    def test_forked_from_needs_an_install(self):
        author, forker = linked_session(), linked_session()
        original = publish_ok(author, unique_slug())["macro_id"]
        slug = unique_slug()
        status, data = publish(forker, slug, "1.0.0", macro_yaml(slug), forked_from=original)
        self.assertEqual((422, "FORKED_FROM_NOT_INSTALLED"), (status, data["error"]))
        self.assertEqual([], service("/macros?slug=eq." + slug)[1])
        status, data = install(forker, original)
        self.assertEqual(200, status, data)
        publish_ok(forker, slug, forked_from=original)
        self.assertEqual(original, service("/macros?slug=eq.%s&select=forked_from" % slug)[1][0]["forked_from"])


class ServerLimits(unittest.TestCase):
    def dynamic(self, owner, host):
        slug = unique_slug()
        status, data = publish(owner, slug, "1.0.0", macro_yaml(slug, steps='  - url.open: {url: "http://%s/x"}' % host), dry_run=True)
        self.assertEqual(200, status, data)
        return bool(data["facts"]["dynamicUrls"])

    def test_hosts_outside_the_non_ascii_allow_list_are_dynamic(self):
        owner = linked_session()
        # The engine (JVM IDN, Unicode 3.2) refuses these; the server must not read them as a fixed address.
        for host in ("ȡ.example.com", "🦄.example.com", "кириллица.example.com", "a×b.example.com", "a÷b.example.com",
                     "¿.example.com", "ƀ.example.com", "぀.example.com", "龦.example.com", "힤.example.com"):
            with self.subTest(host=host):
                self.assertTrue(self.dynamic(owner, host))
        for host in ("bücher.de", "é.example.com", "ā.example.com", "한글.example.com", "ひらがな.example.com", "日本語.example.com"):
            with self.subTest(host=host):
                self.assertFalse(self.dynamic(owner, host))

    def test_alias_expansion_counts_toward_the_size_limit(self):
        owner = linked_session()
        slug = unique_slug()
        # 50 KB written once and aliased five times: about 100 KB of text, 300 KB once expanded (the engine's limit is 256 KiB).
        text = "dalkak: 1\nid: %s\nname: x\nversion: 1.0.0\nvars:\n  a: {type: string, default: &big \"%s\"}\n" % (slug, "x" * 50000)
        text += "".join("  b%d: {type: string, default: *big}\n" % i for i in range(5))
        text += "".join("# padding padding padding padding padding padding\n" for _ in range(1000))
        status, data = publish(owner, slug, "1.0.0", text)
        self.assertEqual((422, "CHECK_FAILED"), (status, data["error"]))
        self.assertEqual("TOO_LARGE", data["issues"][0]["code"])

    def test_body_without_content_length_is_cut_at_the_limit(self):
        status, data = support.post_chunked("install", anonymous_session(), 500_000)
        self.assertEqual((413, "BODY_TOO_LARGE"), (status, data["error"]))


class ReviewQueue(unittest.TestCase):
    def approve(self, session, macro_id, version):
        return rest("/rpc/approve_version", session, method="POST", body={"p_macro_id": macro_id, "p_version": version})

    def test_high_risk_waits_and_is_not_synced_until_approved(self):
        owner, installer, admin = linked_session(), anonymous_session(), admin_session()
        slug = unique_slug()
        macro_id = publish_ok(owner, slug)["macro_id"]
        status, installed = install(installer, macro_id)
        self.assertEqual(200, status, installed)
        pending = publish_ok(owner, slug, "1.1.0", steps=DYNAMIC_URL_STEP)
        self.assertEqual(("pending", False), (pending["review"], pending["published"]))
        row = service("/macros?id=eq.%s&select=published_version,pending_version,status" % macro_id)[1][0]
        self.assertEqual(("1.0.0", "1.1.0", "published"), (row["published_version"], row["pending_version"], row["status"]))
        # The visitor and the installer still see 1.0.0 only; the pending text is invisible to them.
        self.assertEqual([], rest("/macro_versions?macro_id=eq.%s&version=eq.1.1.0&select=version" % macro_id)[1])
        self.assertEqual([], rest("/macro_versions?macro_id=eq.%s&version=eq.1.1.0&select=version" % macro_id, installer)[1])
        self.assertEqual(1, len(rest("/macro_versions?macro_id=eq.%s&version=eq.1.1.0&select=version" % macro_id, owner)[1]))
        status, beat = fn("heartbeat", installer, {"installs": [{"install_id": installed["install_id"], "enabled": True, "runs": 3}]})
        self.assertEqual(200, status, beat)
        self.assertEqual("1.0.0", beat["results"][0]["published_version"])
        # Only an admin can approve.
        status, data = self.approve(owner, macro_id, "1.1.0")
        self.assertNotEqual(204, status)
        self.assertIn("FORBIDDEN", str(data))
        status, data = self.approve(admin, macro_id, "1.1.0")
        self.assertEqual(204, status, data)
        self.assertEqual(1, len(rest("/macro_versions?macro_id=eq.%s&version=eq.1.1.0&select=version" % macro_id)[1]))
        status, again = self.approve(admin, macro_id, "1.1.0"), None
        self.assertNotEqual(204, status[0])
        # The second report of the day is still allowed (two a day), and now shows 1.1.0.
        status, beat = fn("heartbeat", installer, {"installs": [{"install_id": installed["install_id"], "enabled": True}]})
        self.assertEqual("1.1.0", beat["results"][0]["published_version"])

    def test_new_high_risk_macro_is_not_public_until_approved(self):
        owner, admin = linked_session(), admin_session()
        slug = unique_slug()
        data = publish_ok(owner, slug, steps=DYNAMIC_URL_STEP)
        self.assertEqual(("pending", "pending_review"), (data["review"], data["status"]))
        self.assertEqual([], rest("/macros?select=slug&slug=eq." + slug)[1])
        self.assertEqual(1, len(rest("/macros?select=slug&slug=eq." + slug, owner)[1]))
        status, installed = install(anonymous_session(), data["macro_id"])
        self.assertEqual((409, "NOT_INSTALLABLE"), (status, installed["error"]))
        self.assertEqual(204, self.approve(admin, data["macro_id"], "1.0.0")[0])
        self.assertEqual("published", rest("/macros?slug=eq.%s&select=status" % slug)[1][0]["status"])


class InstallAndSync(unittest.TestCase):
    def test_install_heartbeat_removal_and_limits(self):
        owner, installer = linked_session(), anonymous_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        second_id = publish_ok(owner, unique_slug())["macro_id"]
        status, first = install(installer, macro_id)
        self.assertEqual(200, status, first)
        status, other = install(installer, second_id)
        mine = rest("/installs?select=id,macro_id,enabled_days,last_enabled_at,removed_at,was_anonymous,ip_prefix_hash", installer)[1]
        self.assertEqual(2, len(mine))
        self.assertTrue(all(row["was_anonymous"] and row["ip_prefix_hash"] for row in mine))
        # Heartbeat: turned on counts one enabled day; the same day again does not add a second.
        for _ in range(2):
            status, beat = fn("heartbeat", installer, {"installs": [{"install_id": first["install_id"], "enabled": True, "runs": 2}]})
            self.assertEqual(200, status, beat)
            self.assertEqual("ok", beat["results"][0]["result"])
        row = rest("/installs?id=eq.%s&select=enabled_days,last_enabled_at" % first["install_id"], installer)[1][0]
        self.assertEqual(1, row["enabled_days"])
        self.assertIsNotNone(row["last_enabled_at"])
        self.assertEqual(4, service("/installs?id=eq.%s&select=run_count" % first["install_id"])[1][0]["run_count"])
        # A third report the same day is refused (two per install per day).
        status, beat = fn("heartbeat", installer, {"installs": [{"install_id": first["install_id"], "enabled": True}]})
        self.assertEqual((429, "RATE_LIMITED"), (status, beat["error"]))
        self.assertEqual("rate_limited", beat["results"][0]["result"])
        # Removal is recorded; somebody else's install id tells nothing.
        status, beat = fn("heartbeat", installer, {"installs": [{"install_id": other["install_id"], "enabled": False, "removed": True}]})
        self.assertEqual(200, status, beat)
        self.assertIsNotNone(rest("/installs?id=eq.%s&select=removed_at" % other["install_id"], installer)[1][0]["removed_at"])
        status, beat = fn("heartbeat", anonymous_session(), {"installs": [{"install_id": first["install_id"], "enabled": True}]})
        self.assertEqual("not_found", beat["results"][0]["result"])
        # Install rows are private to their user.
        self.assertEqual([], rest("/installs?select=id", anonymous_session())[1])

    def test_install_needs_the_current_version(self):
        owner = linked_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        status, data = install(anonymous_session(), macro_id, "0.9.0")
        self.assertEqual((409, "VERSION_NOT_CURRENT"), (status, data["error"]))
        status, data = install(anonymous_session(), str(uuid.uuid4()))
        self.assertEqual((404, "NOT_FOUND"), (status, data["error"]))

    def test_previous_install_moves_to_the_new_account_only_when_it_is_that_devices_and_has_no_account(self):
        owner, old, new = linked_session(), anonymous_session(), anonymous_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        other_id = publish_ok(owner, unique_slug())["macro_id"]
        device = device_hash()
        status, first = fn("install", old, {"macro_id": macro_id, "version": "1.0.0", "device_hash": device})
        self.assertEqual(200, status, first)
        body = {"macro_id": macro_id, "version": "1.0.0", "device_hash": device, "previous_install_id": first["install_id"]}
        # The row still has its account: it is not moved, a new install is made.
        status, same = fn("install", new, body)
        self.assertEqual(200, status, same)
        self.assertNotEqual(first["install_id"], same["install_id"])
        # Account gone: another device, another macro and the right call.
        service("/installs?id=eq." + first["install_id"], method="PATCH", body={"user_id": None})
        third = anonymous_session()
        status, moved = fn("install", third, dict(body, device_hash=device_hash()))
        self.assertNotEqual(first["install_id"], moved["install_id"])
        status, moved = fn("install", third, dict(body, macro_id=other_id))
        self.assertNotEqual(first["install_id"], moved["install_id"])
        self.assertIsNone(service("/installs?id=eq.%s&select=user_id" % first["install_id"])[1][0]["user_id"])
        fourth = anonymous_session()
        status, moved = fn("install", fourth, body)
        self.assertEqual(200, status, moved)
        self.assertEqual((first["install_id"], True, "published"), (moved["install_id"], moved["adopted"], moved["macro_status"]))
        self.assertEqual(fourth["user"]["id"], service("/installs?id=eq.%s&select=user_id" % first["install_id"])[1][0]["user_id"])

    def test_a_blocked_macros_install_moves_and_the_block_reaches_the_new_account(self):
        owner, old, new = linked_session(), anonymous_session(), anonymous_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        device = device_hash()
        status, first = fn("install", old, {"macro_id": macro_id, "version": "1.0.0", "device_hash": device})
        service("/macros?id=eq." + macro_id, method="PATCH", body={"status": "blocked", "block_reason": "steals data"})
        service("/installs?id=eq." + first["install_id"], method="PATCH", body={"user_id": None})
        status, moved = fn("install", new, {"macro_id": macro_id, "version": "1.0.0", "device_hash": device, "previous_install_id": first["install_id"]})
        self.assertEqual(200, status, moved)
        self.assertEqual((first["install_id"], "blocked"), (moved["install_id"], moved["macro_status"]))
        status, beat = fn("heartbeat", new, {"installs": [{"install_id": moved["install_id"], "enabled": True}]})
        self.assertEqual(("ok", "blocked"), (beat["results"][0]["result"], beat["results"][0]["macro_status"]))

    def test_a_macro_cannot_be_made_from_a_blocked_original(self):
        author, forker = linked_session(), linked_session()
        original = publish_ok(author, unique_slug())["macro_id"]
        self.assertEqual(200, install(forker, original)[0])
        service("/macros?id=eq." + original, method="PATCH", body={"status": "blocked", "block_reason": "bad"})
        slug = unique_slug()
        status, data = publish(forker, slug, "1.0.0", macro_yaml(slug), forked_from=original)
        self.assertEqual((422, "FORKED_FROM_BLOCKED"), (status, data["error"]))

    def test_install_limits(self):
        macro_id = publish_ok(linked_session(), unique_slug())["macro_id"]
        visitor = anonymous_session()
        for _ in range(10):
            self.assertEqual(200, install(visitor, macro_id)[0])
        status, data = install(visitor, macro_id)
        self.assertEqual((429, "RATE_LIMITED"), (status, data["error"]))
        # The daily limit: 50 calls already counted today.
        heavy = anonymous_session()
        status, _ = service("/rate_events", method="POST", body=[{"key": "install:day:" + heavy["user"]["id"]} for _ in range(50)])
        self.assertEqual(201, status)
        status, data = install(heavy, macro_id)
        self.assertEqual((429, "RATE_LIMITED"), (status, data["error"]))

    def test_calls_without_a_client_address_share_one_limit(self):
        macro_id = publish_ok(linked_session(), unique_slug())["macro_id"]
        body = {"macro_id": macro_id, "version": "1.0.0"}
        unknown = "/rate_events?key=eq.install:ip:unknown"
        service(unknown, method="DELETE")
        try:
            first = fn("install", anonymous_session(), dict(body, device_hash=device_hash()), ip=None)
            self.assertEqual(200, first[0], first)
            self.assertIsNone(service("/installs?id=eq.%s&select=ip_prefix_hash" % first[1]["install_id"])[1][0]["ip_prefix_hash"])
            # 300 calls a day without an address: the 301st is refused, and a spoofed x-forwarded-for does not help.
            status, _ = service("/rate_events", method="POST", body=[{"key": "install:ip:unknown"} for _ in range(299)])
            self.assertEqual(201, status)
            for headers in (None, {"x-forwarded-for": "9.9.9.9", "x-real-ip": "9.9.9.9"}):
                status, data = fn("install", anonymous_session(), dict(body, device_hash=device_hash()), headers=headers, ip=None)
                self.assertEqual((429, "RATE_LIMITED"), (status, data["error"]))
            # A call that carries the address is counted under its own prefix.
            self.assertEqual(200, install(anonymous_session(), macro_id)[0])
        finally:
            service(unknown, method="DELETE")

    def test_blocked_macro_is_reported_to_the_device_and_closed_to_the_author(self):
        owner, installer = linked_session(), anonymous_session()
        slug = unique_slug()
        macro_id = publish_ok(owner, slug)["macro_id"]
        status, installed = install(installer, macro_id)
        status, data = service("/macros?id=eq." + macro_id, method="PATCH", body={"status": "blocked", "block_reason": "steals data"})
        self.assertEqual(200, status, data)
        status, beat = fn("heartbeat", installer, {"installs": [{"install_id": installed["install_id"], "enabled": True}]})
        self.assertEqual(200, status, beat)
        self.assertEqual(("ok", "blocked", "steals data"), (beat["results"][0]["result"], beat["results"][0]["macro_status"], beat["results"][0]["block_reason"]))
        status, data = publish(owner, slug, "1.1.0", macro_yaml(slug, "1.1.0"))
        self.assertEqual((403, "MACRO_BLOCKED"), (status, data["error"]))
        self.assertEqual([], rest("/macros?select=slug&slug=eq." + slug)[1])
        status, data = install(anonymous_session(), macro_id)
        self.assertEqual((409, "NOT_INSTALLABLE"), (status, data["error"]))

    def test_report_needs_an_install_and_an_email_account(self):
        owner, reporter, stranger = linked_session(), linked_session(), linked_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        status, data = fn("report", stranger, {"macro_id": macro_id, "reason": "spam"})
        self.assertEqual((403, "REPORT_NOT_ALLOWED"), (status, data["error"]))
        self.assertEqual(200, install(reporter, macro_id)[0])
        self.assertEqual(200, fn("report", reporter, {"macro_id": macro_id, "reason": "spam"})[0])
        status, data = fn("report", reporter, {"macro_id": macro_id, "reason": "spam again"})
        self.assertEqual((409, "ALREADY_REPORTED"), (status, data["error"]))
        self.assertEqual(1, len(service("/reports?macro_id=eq." + macro_id)[1]))
        self.assertEqual([], rest("/reports?select=reason", reporter)[1])  # only admins read reports


class Accounts_Deletion(unittest.TestCase):
    def test_delete_account_keeps_install_rows_without_the_user(self):
        owner, installer = linked_session(), anonymous_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        device = device_hash()
        status, installed = fn("install", installer, {"macro_id": macro_id, "version": "1.0.0", "device_hash": device})
        self.assertEqual(200, status, installed)
        before = service("/installs?id=eq.%s&select=ip_prefix_hash,account_created_at" % installed["install_id"])[1][0]
        self.assertTrue(before["ip_prefix_hash"] and before["account_created_at"])
        status, data = fn("delete_account", installer, {})
        self.assertEqual(200, status, data)
        rows = service("/installs?id=eq.%s&select=user_id,macro_id,was_anonymous,device_hash,ip_prefix_hash,account_created_at" % installed["install_id"])[1]
        self.assertEqual([{"user_id": None, "macro_id": macro_id, "was_anonymous": True, "device_hash": device,
                           "ip_prefix_hash": None, "account_created_at": None}], rows)

    def test_deleted_author_withdraws_the_macro_and_keeps_the_slug(self):
        owner, installer, other = linked_session(), anonymous_session(), linked_session()
        slug = unique_slug()
        macro_id = publish_ok(owner, slug)["macro_id"]
        status, installed = install(installer, macro_id)
        self.assertEqual(200, status, installed)
        status, data = fn("delete_account", owner, {})
        self.assertEqual(200, status, data)
        row = service("/macros?id=eq.%s&select=status,owner,pending_version" % macro_id)[1]
        self.assertEqual([{"status": "withdrawn", "owner": None, "pending_version": None}], row)
        self.assertEqual([], service("/macro_versions?macro_id=eq." + macro_id)[1])
        self.assertEqual(1, len(service("/installs?id=eq." + installed["install_id"])[1]))
        # The device is told, and keeps running the macro.
        status, beat = fn("heartbeat", installer, {"installs": [{"install_id": installed["install_id"], "enabled": True}]})
        self.assertEqual(("ok", "withdrawn"), (beat["results"][0]["result"], beat["results"][0]["macro_status"]))
        # Nobody can browse, install or take over the slug.
        self.assertEqual([], rest("/macros?select=slug&slug=eq." + slug)[1])
        status, data = install(anonymous_session(), macro_id)
        self.assertEqual((409, "NOT_INSTALLABLE"), (status, data["error"]))
        status, data = publish(other, slug, "1.1.0", macro_yaml(slug, "1.1.0"))
        self.assertEqual((403, "FORBIDDEN"), (status, data["error"]))

    def test_a_block_survives_the_authors_account_deletion(self):
        owner, installer = linked_session(), anonymous_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        status, installed = install(installer, macro_id)
        self.assertEqual(200, status, installed)
        service("/macros?id=eq." + macro_id, method="PATCH", body={"status": "blocked", "block_reason": "steals data"})
        status, data = fn("delete_account", owner, {})
        self.assertEqual(200, status, data)
        self.assertEqual([{"status": "blocked", "owner": None}], service("/macros?id=eq.%s&select=status,owner" % macro_id)[1])
        self.assertEqual(1, len(service("/macro_versions?macro_id=eq." + macro_id)[1]))  # evidence stays
        status, beat = fn("heartbeat", installer, {"installs": [{"install_id": installed["install_id"], "enabled": True}]})
        self.assertEqual(("ok", "blocked", "steals data"), (beat["results"][0]["result"], beat["results"][0]["macro_status"], beat["results"][0]["block_reason"]))


class Browse(unittest.TestCase):
    def test_list_order_filters_and_what_stays_hidden(self):
        owner, admin = linked_session(), admin_session()
        tag = uuid.uuid4().hex[:8]
        slugs = {name: "br-%s-%s" % (tag, name) for name in ("low", "high", "mid", "hidden", "full")}
        ids = {name: publish_ok(owner, slug)["macro_id"] for name, slug in slugs.items() if name != "full"}
        # A Play-incompatible macro is high risk (a text-message trigger): it is public only after approval.
        full = publish_ok(owner, slugs["full"], when="  - sms.received: {}")
        self.assertEqual("pending", full["review"])
        self.assertEqual(204, rest("/rpc/approve_version", admin, method="POST", body={"p_macro_id": full["macro_id"], "p_version": "1.0.0"})[0])
        ids["full"] = full["macro_id"]
        for name, count in (("low", 1), ("high", 9), ("mid", 4), ("full", 6)):
            service("/macros?id=eq." + ids[name], method="PATCH", body={"retained_installs": count})
        service("/macros?id=eq." + ids["hidden"], method="PATCH", body={"status": "hidden", "retained_installs": 99})
        in_list = "slug=in.(%s)" % ",".join(slugs.values())
        status, rows = rest("/macros?%s&select=slug,variant,retained_installs&order=retained_installs.desc" % in_list)
        self.assertEqual([slugs[n] for n in ("high", "full", "mid", "low")], [row["slug"] for row in rows])
        status, rows = rest("/macros?%s&variant=eq.any&select=slug&order=retained_installs.desc" % in_list)
        self.assertEqual([slugs[n] for n in ("high", "mid", "low")], [row["slug"] for row in rows])
        # The facts ride along with the public version.
        status, rows = rest("/macros?slug=eq.%s&select=slug,macro_versions(version,facts)" % slugs["full"])
        self.assertEqual("full", rows[0]["macro_versions"][0]["facts"]["variant"])
        # The owner still sees the hidden one; a visitor does not.
        self.assertEqual(1, len(rest("/macros?select=slug&slug=eq." + slugs["hidden"], owner)[1]))
        self.assertEqual([], rest("/macros?select=slug&slug=eq." + slugs["hidden"])[1])

    def test_browse_query_works_and_hides_pending_version_and_owner(self):
        owner = linked_session()
        slug = unique_slug()
        macro_id = publish_ok(owner, slug)["macro_id"]
        publish_ok(owner, slug, "1.1.0", steps=DYNAMIC_URL_STEP)  # waits for review: pending_version is set
        # The README's browse query, for a visitor.
        status, rows = rest("/macros?select=id,slug,title,summary,published_version,variant,retained_installs,macro_versions(version,facts)"
                            "&order=retained_installs.desc&variant=eq.any&or=(title.ilike.*test*,summary.ilike.*test*)&slug=eq." + slug)
        self.assertEqual(200, status, rows)
        self.assertEqual([slug], [row["slug"] for row in rows])
        for who in (None, owner):
            for select in ("pending_version", "owner", "block_reason", "*"):
                with self.subTest(select=select, who="owner" if who else "visitor"):
                    self.assertIn(rest("/macros?select=%s&id=eq.%s" % (select, macro_id), who)[0], (401, 403))
        # The owner reads the full rows through my_macros(); nobody else does.
        status, mine = rest("/rpc/my_macros", owner, method="POST", body={})
        self.assertEqual(200, status, mine)
        row = [r for r in mine if r["slug"] == slug][0]
        self.assertEqual(("1.0.0", "1.1.0", owner["user"]["id"]), (row["published_version"], row["pending_version"], row["owner"]))
        self.assertEqual([], [r for r in rest("/rpc/my_macros", linked_session(), method="POST", body={})[1] if r["slug"] == slug])
        self.assertIn(rest("/rpc/my_macros", None, method="POST", body={})[0], (401, 403))

    def test_clients_cannot_write_or_read_private_columns(self):
        owner = linked_session()
        macro_id = publish_ok(owner, unique_slug())["macro_id"]
        for session in (None, owner):
            for method, path, body in (
                ("PATCH", "/macros?id=eq." + macro_id, {"title": "mine now"}),
                ("DELETE", "/macros?id=eq." + macro_id, None),
                ("POST", "/macros", {"slug": "x-" + uuid.uuid4().hex[:6], "title": "t", "owner": str(uuid.uuid4())}),
                ("PATCH", "/macro_versions?macro_id=eq." + macro_id, {"changelog": "x"}),
                ("POST", "/installs", {"macro_id": macro_id, "device_hash": "a" * 20, "version": "1.0.0", "was_anonymous": True}),
                ("PATCH", "/profiles?id=eq." + owner["user"]["id"], {"is_admin": True}),
                ("POST", "/rpc/market_publish", {}),
                ("POST", "/rpc/rate_check", {"p_keys": ["x"], "p_limits": [1], "p_windows": ["1 minute"]}),
            ):
                with self.subTest(method=method, path=path, who="owner" if session else "visitor"):
                    status, _ = rest(path, session, method=method, body=body)
                    self.assertIn(status, (401, 403, 404), (method, path))
        self.assertEqual("Test macro", service("/macros?id=eq.%s&select=title" % macro_id)[1][0]["title"])
        status, _ = rest("/profiles?select=is_admin", owner)
        self.assertIn(status, (401, 403))
        self.assertEqual(200, rest("/profiles?select=id,handle", owner)[0])


if __name__ == "__main__":
    unittest.main()
