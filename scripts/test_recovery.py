"""Pure local tests. No database connections or secret files are used."""
import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

import pg_rehearsal as rehearsal


class RecoveryBoundaryTests(unittest.TestCase):
    def test_restore_scope_is_always_new_and_explicit(self):
        allowed = dict(source="fixture_orders", target="yz_restore_1234abcd9988")
        rehearsal.validate_names(**allowed)
        for bad in ("postgres","fixture_orders","yz_restore_latest","yz_restore_1234abcd9988-other",""):
            with self.assertRaises(ValueError):
                rehearsal.validate_names(**dict(allowed, target=bad))
        with self.assertRaises(ValueError):
            rehearsal.validate_names(**dict(allowed, source=allowed["target"]))

    def test_changed_archive_or_rewritten_metadata_cannot_pass_external_reference(self):
        with tempfile.TemporaryDirectory() as root:
            directory = Path(root)
            archive = directory / "database.dump"
            archive.write_bytes(b"synthetic archive")
            manifest = directory / "manifest.json"
            info = dict(schema=1,source="fixture_orders",cluster="1234",snapshot={},
                        extensions={},dumpSha256=rehearsal.sha(archive))
            manifest.write_text(json.dumps(info),encoding="utf8")
            expected = rehearsal.sha(manifest)
            accepted = SimpleNamespace(directory=directory,manifest_sha256=expected,source="fixture_orders")
            self.assertEqual(rehearsal.read_media(accepted)["source"],"fixture_orders")
            archive.write_bytes(b"truncated")
            with self.assertRaises(ValueError):
                rehearsal.read_media(accepted)
            info["dumpSha256"]=rehearsal.sha(archive)
            manifest.write_text(json.dumps(info),encoding="utf8")
            with self.assertRaises(ValueError):
                rehearsal.read_media(accepted)

    def test_compare_rejects_missing_context_and_changed_figures(self):
        original = {"orders":[3,"100.00"],"stock":[1,7],"outbox":[["PUBLISHED",2]]}
        self.assertEqual(rehearsal.changed(original,dict(original)),[])
        self.assertEqual(rehearsal.changed(original,dict(original,stock=[1,9])),["stock"])
        self.assertEqual(rehearsal.changed(original,{}),["orders","outbox","stock"])


if __name__ == "__main__":
    unittest.main()
