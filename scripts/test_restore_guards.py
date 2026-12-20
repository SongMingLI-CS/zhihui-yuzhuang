"""Restore preflight regression tests. No database, archive or network is required."""
import io
from contextlib import redirect_stderr
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import pg_rehearsal as rehearsal


def profile(version):
    result = {key: [[0]] for key in rehearsal.CHECKS}
    result["migration"] = [[str(i), "SQL", -i, True] for i in range(1, version + 1)]
    names = {"orderLedger", "lineLedger", "stockLedger", "sessionLedger", "tenantLedger",
             "scopeLedger", "eventLedger", "deadlineLedger" if version >= 9 else "paymentLedger"}
    if version >= 8:
        names.update({"inboxLedger", "quarantineLedger", "redriveLedger"})
        result["unverifiedDeliveries"] = 1
    if version >= 10:
        names.add("revocationLedger")
    result.update({name: "a" * 64 for name in names})
    return result


class RestorePreflightTests(unittest.TestCase):
    def test_each_supported_version_needs_its_own_ledgers(self):
        for version in (7, 8, 9, 10):
            with self.subTest(version=version):
                data = profile(version)
                rehearsal.require_snapshot(data)
                for field in data:
                    removed = data.copy()
                    del removed[field]
                    with self.assertRaises(ValueError, msg=field):
                        rehearsal.require_snapshot(removed)

    def test_nonzero_reconciliation_and_damaged_digests_stop(self):
        for name, bad in (("invalidLines", [[1]]), ("invalidPayments", [[1]]),
                          ("orderEventMismatch", [[1]]), ("sessionMismatch", [[1]]),
                          ("eventLedger", "0"), ("revocationLedger", None),
                          ("unverifiedDeliveries", -1), ("unverifiedDeliveries", False)):
            with self.subTest(name=name), self.assertRaises(ValueError):
                rehearsal.require_snapshot({**profile(10), name: bad})

    def test_migration_must_be_ordered_complete_and_successful(self):
        for field, value in ((0, "9"), (1, "BASELINE"), (2, None), (2, True), (3, False), (3, 1)):
            rows = profile(10)["migration"]
            rows[-1][field] = value
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                rehearsal.history_version(rows)
        for version in (6, 11):
            with self.assertRaises(ValueError):
                rehearsal.history_version(profile(version)["migration"])

    def test_same_cluster_incomplete_profile_and_ambiguous_time_never_run_clients(self):
        args = SimpleNamespace(source="fixture_source", target="yz_restore_123456789abc", cluster_id="123")
        metadata = {"cluster": "456", "snapshot": profile(10), "snapshotAt": "2026-01-01T00:00:00+00:00"}
        for override in ({"cluster": "123"}, {"cluster": "0123"}, {"cluster": None}, {"snapshot": {}},
                         {"snapshotAt": "2026-01-01T00:00:00"}):
            with self.subTest(field=next(iter(override))), \
                    patch.object(rehearsal, "read_media", return_value={**metadata, **override}), \
                    patch.object(rehearsal, "client") as client, patch.object(rehearsal, "connect") as connect:
                with self.assertRaises(ValueError):
                    rehearsal.restore(args)
                client.assert_not_called()
                connect.assert_not_called()

    def test_approval_cannot_be_abbreviated(self):
        argv = ["pg_rehearsal.py", "restore", "--port", "12345", "--cluster-id", "123", "--user",
                "fixture", "--source", "fixture_source", "--directory", ".", "--manifest-sha256",
                "a" * 64, "--target", "yz_restore_123456789abc"]
        for extra in ([], ["--approved"], ["--approved-local"]):
            with self.subTest(extra=extra), patch("sys.argv", argv + extra), \
                    redirect_stderr(io.StringIO()), patch.object(rehearsal, "restore") as restore:
                restore.__name__ = "restore"
                with self.assertRaises(SystemExit) as stopped:
                    rehearsal.main()
                self.assertEqual(stopped.exception.code, 2)
                restore.assert_not_called()


if __name__ == "__main__":
    unittest.main()
