"""The server must derive exactly what the engine derives: every golden pair (YAML in, expected facts and issues out)
exported by the engine is sent to `publish` with `dry_run`, and the answer must be identical, including list order
and key order. Needs `supabase start` and `supabase functions serve`."""
import glob
import json
import os
import re
import unittest

import support


class GoldenCorpus(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.session = support.linked_session()
        cls.cases = sorted(glob.glob(os.path.join(support.GOLDEN_DIR, "*.yaml")))

    def test_corpus_is_the_engines_fifty(self):
        self.assertEqual(len(self.cases), 50)

    def test_every_case_matches(self):
        mismatches = []
        for path in self.cases:
            name = os.path.basename(path)[: -len(".yaml")]
            with open(path, encoding="utf-8") as handle:
                yaml_text = handle.read()
            with open(os.path.join(support.GOLDEN_DIR, name + ".expected.json"), encoding="utf-8") as handle:
                expected = json.load(handle)
            slug = re.search(r"^id: (\S+)", yaml_text, re.M).group(1)
            version = re.search(r"^version: (\S+)", yaml_text, re.M).group(1)
            status, answer = support.publish(self.session, slug, version, yaml_text, dry_run=True)
            if status != 200:
                mismatches.append("%s: HTTP %s %s" % (name, status, answer))
                continue
            # Same text, same order: facts and issues are compared as serialized JSON, not just as equal values.
            actual_text = json.dumps({"facts": answer["facts"], "issues": answer["issues"]}, ensure_ascii=False)
            expected_text = json.dumps({"facts": expected["facts"], "issues": expected["issues"]}, ensure_ascii=False)
            if actual_text != expected_text:
                mismatches.append("%s:\n  server   %s\n  expected %s" % (name, actual_text, expected_text))
        self.assertEqual([], mismatches, "%d of %d golden cases differ" % (len(mismatches), len(self.cases)))


if __name__ == "__main__":
    unittest.main()
