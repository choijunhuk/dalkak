"""The server's registry.json is a copy of the engine's export. It must be current: same content hash as the engine's
`MarketRegistry.CONTENT_HASH`, the same bytes as a fresh export when one exists, and the hash must match the content.
No stack needed. After an engine registry change run server/scripts/sync-market-data.sh."""
import hashlib
import json
import os
import re
import unittest

import support

ENGINE_REGISTRY = os.path.join(support.SERVER_DIR, "..", "android", "engine", "src", "main", "kotlin", "app", "dalkak", "engine", "market", "MarketRegistry.kt")
EXPORT = os.path.join(support.SERVER_DIR, "..", "android", "engine", "build", "market-data", "registry.json")


def kotlin_json(value, depth=0):
    """The engine's MarketJson writer (2-space indent, keys in order, Kotlin number text) for the registry's value kinds."""
    pad = "  " * (depth + 1)
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return repr(value)
    if isinstance(value, str):
        out = []
        for c in value:
            out.append({'"': '\\"', "\\": "\\\\", "\n": "\\n", "\r": "\\r", "\t": "\\t"}.get(c) or ("\\u%04x" % ord(c) if c < " " else c))
        return '"' + "".join(out) + '"'
    if isinstance(value, dict):
        if not value:
            return "{}"
        body = ",\n".join('%s"%s": %s' % (pad, key, kotlin_json(item, depth + 1)) for key, item in value.items())
        return "{\n" + body + "\n" + "  " * depth + "}"
    if not value:
        return "[]"
    return "[\n" + ",\n".join(pad + kotlin_json(item, depth + 1) for item in value) + "\n" + "  " * depth + "]"


class RegistryCopy(unittest.TestCase):
    def setUp(self):
        with open(support.REGISTRY_COPY, encoding="utf-8") as handle:
            self.copy = json.load(handle)

    def test_hash_matches_the_engine_constant(self):
        with open(ENGINE_REGISTRY, encoding="utf-8") as handle:
            engine = handle.read()
        constant = re.search(r'CONTENT_HASH = "([0-9a-f]{64})"', engine).group(1)
        version = int(re.search(r"const val VERSION = (\d+)", engine).group(1))
        self.assertEqual(constant, self.copy["contentHash"], "registry.json is out of date: run server/scripts/sync-market-data.sh")
        self.assertEqual(version, self.copy["registryVersion"])

    def test_hash_matches_the_content(self):
        text = kotlin_json(self.copy["definitions"]) + "\n"
        self.assertEqual(self.copy["contentHash"], hashlib.sha256(text.encode("utf-8")).hexdigest())

    def test_same_bytes_as_a_fresh_export(self):
        if not os.path.exists(EXPORT):
            self.skipTest("no android/engine/build/market-data export on this machine (run sync-market-data.sh to make one)")
        with open(EXPORT, "rb") as fresh, open(support.REGISTRY_COPY, "rb") as copy:
            self.assertEqual(fresh.read(), copy.read(), "registry.json differs from the engine's export: run server/scripts/sync-market-data.sh")


if __name__ == "__main__":
    unittest.main()
