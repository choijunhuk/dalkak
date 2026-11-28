"""Helpers for the market server tests. Standard library only.

The tests talk to the local Supabase stack over HTTP: `supabase start` and `supabase functions serve` must be running
(see server/README.md). Keys come from `supabase status -o env`; nothing is hard-coded and nothing leaves the machine.
"""
import http.client
import json
import os
import random
import re
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

SERVER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GOLDEN_DIR = os.path.join(SERVER_DIR, "tests", "golden")
REGISTRY_COPY = os.path.join(SERVER_DIR, "supabase", "functions", "_shared", "registry.json")

_env = None


def env():
    global _env
    if _env is None:
        out = subprocess.run(["supabase", "status", "-o", "env"], cwd=SERVER_DIR, capture_output=True, text=True, check=True).stdout
        _env = {}
        for line in out.splitlines():
            if "=" in line:
                key, value = line.split("=", 1)
                _env[key.strip()] = value.strip().strip('"')
        # `status` leaves FUNCTIONS_URL out while the functions are not served yet; the address is fixed anyway.
        _env.setdefault("FUNCTIONS_URL", _env["API_URL"] + "/functions/v1")
    return _env


def request(method, url, token=None, body=None, apikey=None, headers=None):
    """Returns (status, parsed JSON or raw text). `token` is a user access token, `apikey` the project key."""
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("apikey", apikey or env()["ANON_KEY"])
    req.add_header("authorization", "Bearer " + (token or apikey or env()["ANON_KEY"]))
    if data is not None:
        req.add_header("content-type", "application/json")
    for name, value in (headers or {}).items():
        req.add_header(name, value)
    try:
        with urllib.request.urlopen(req, timeout=60) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
        error.close()
    text = raw.decode("utf-8")
    try:
        return status, json.loads(text) if text else None
    except ValueError:
        return status, text


# The functions read the client address from `cf-connecting-ip` (CLIENT_IP_HEADER, see functions/.env.example). Each
# test run picks its own /24, so the per-address daily limits do not carry over from earlier runs.
TEST_IP = "198.51.%d.%d" % (random.randint(0, 255), random.randint(1, 254))


def fn(name, session, body, headers=None, ip=TEST_IP):
    """Calls a market function as the signed-in session (None = with the anon key only).
    `ip` goes in the client-address header; `ip=None` sends no address at all."""
    token = session["access_token"] if session else None
    merged = dict(headers or {})
    if ip:
        merged["cf-connecting-ip"] = ip
    return request("POST", env()["FUNCTIONS_URL"] + "/" + name, token=token, body=body, headers=merged)


def post_chunked(name, session, size, piece=65536):
    """POSTs a JSON object of about `size` bytes to a function with chunked transfer encoding (no content-length)."""
    url = urllib.parse.urlparse(env()["FUNCTIONS_URL"] + "/" + name)

    def chunks():
        yield b'{"x":"'
        left = size
        while left > 0:
            n = min(piece, left)
            yield b"a" * n
            left -= n
        yield b'"}'

    conn = http.client.HTTPConnection(url.hostname, url.port, timeout=60)
    try:
        conn.request("POST", url.path, body=chunks(), encode_chunked=True, headers={
            "apikey": env()["ANON_KEY"], "authorization": "Bearer " + session["access_token"],
            "content-type": "application/json", "cf-connecting-ip": TEST_IP})
        response = conn.getresponse()
        raw = response.read().decode("utf-8")
        return response.status, json.loads(raw) if raw else None
    finally:
        conn.close()


def rest(path, session=None, method="GET", body=None, headers=None):
    """PostgREST as a signed-in user (or anonymous visitor when session is None)."""
    token = session["access_token"] if session else None
    return request(method, env()["REST_URL"] + path, token=token, body=body, headers=headers)


def service(path, method="GET", body=None, headers=None):
    """PostgREST with the service role: for test set-up and for reading what clients may not read."""
    key = env()["SERVICE_ROLE_KEY"]
    merged = {"prefer": "return=representation"}
    merged.update(headers or {})
    return request(method, env()["REST_URL"] + path, token=key, apikey=key, body=body, headers=merged)


def anonymous_session():
    status, data = request("POST", env()["API_URL"] + "/auth/v1/signup", body={})
    assert status == 200, (status, data)
    return data


def _mail_code(address):
    for _ in range(40):
        status, data = request("GET", env()["MAILPIT_URL"] + "/api/v1/search?query=" + urllib.parse.quote("to:" + address))
        if status == 200 and data["messages"]:
            status, message = request("GET", env()["MAILPIT_URL"] + "/api/v1/message/" + data["messages"][0]["ID"])
            match = re.search(r"\*(\d{6})\*", message["Text"])
            if match:
                return match.group(1)
        time.sleep(0.25)
    raise AssertionError("no mail for " + address)


def linked_session(address=None):
    """An anonymous account turned into an email account: email -> 6-digit code from the local mailbox -> verify."""
    session = anonymous_session()
    address = address or "user-%s@example.com" % uuid.uuid4().hex[:12]
    status, data = request("PUT", env()["API_URL"] + "/auth/v1/user", token=session["access_token"], body={"email": address})
    assert status == 200, (status, data)
    code = _mail_code(address)
    status, data = request("POST", env()["API_URL"] + "/auth/v1/verify", body={"type": "email_change", "email": address, "token": code})
    assert status == 200 and data.get("access_token"), (status, data)
    return data


def user_id(session):
    return session["user"]["id"]


def device_hash():
    return uuid.uuid4().hex + uuid.uuid4().hex[:8]


MACRO_TEMPLATE = """dalkak: 1
id: {slug}
name: {name}
version: {version}
{vars}when:
{when}
do:
{steps}
"""


def macro_yaml(slug, version="1.0.0", steps="  - notify: {title: hi, text: hello}", name="Test macro",
               when="  - manual: {}", vars=""):
    """Indent `steps` and `when` yourself (two spaces, `- type: {...}`); `vars` is a whole `vars:` block or empty."""
    return MACRO_TEMPLATE.format(slug=slug, version=version, steps=steps, name=name, when=when, vars=vars)


def unique_slug(prefix="t"):
    return "%s-%s" % (prefix, uuid.uuid4().hex[:10])


def publish(session, slug, version, yaml, **extra):
    body = {"slug": slug, "version": version, "yaml": yaml}
    body.update(extra)
    return fn("publish", session, body)
