"""Offline guards and synthetic upstream tests. No nginx, database or active service."""
from contextlib import ExitStack, closing
from http.client import HTTPConnection
import json
import os
import socket
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import gateway_rehearsal as gate


class GatewayFixture(unittest.TestCase):
    ports = {"api": 31001, "ai": 31002, "h5": 31003, "b": 31004}

    def test_render_localizes_only_the_network_and_test_files(self):
        for prod in (False, True):
            config = gate.configuration(prod, self.ports, 31005, 31006)
            self.assertNotIn("resolver ", config)
            self.assertNotIn("/etc/nginx", config)
            self.assertNotIn("/var/log", config)
            self.assertNotIn("include /", config)
            self.assertIn("listen 127.0.0.1:31005;", config)
            self.assertEqual(config.count("listen "), 2 if prod else 1)
            self.assertEqual(config.count("http://127.0.0.1:"), 10 if prod else 6)
            self.assertEqual(config.count("proxy_set_header X-Request-Id $yz_trace;"), 10 if prod else 6)
            self.assertIn("proxy_buffering off;", config)
            self.assertIn("proxy_cache off;", config)
            for app, target in gate.UPSTREAMS.items():
                self.assertNotIn("http://" + target, config)
                self.assertIn("http://127.0.0.1:" + str(self.ports[app]), config)
            if prod:
                self.assertIn("listen 127.0.0.1:31006 ssl;", config)
                self.assertIn("fixture.crt;", config)
                self.assertIn("fixture.key;", config)
                self.assertIn("limit_conn_status 429;", config)
                self.assertIn("limit_req_status 429;", config)
                for zone in ("login", "ai", "checkout", "upload"):
                    self.assertIn("limit_req zone=rl_" + zone + " ", config)

    def test_invalid_ports_or_unreviewed_changes_are_rejected(self):
        for ports in [{}, {**self.ports, "api": 31005}, {**self.ports, "api": True},
                      {**self.ports, "api": 65536}, {**self.ports, "api": "8080"}]:
            with self.assertRaises(gate.GateError):
                gate.configuration(False, ports, 31005, 31006)
        with patch.object(Path, "read_text", return_value="unreviewed;"):
            with self.assertRaisesRegex(gate.GateError, "drift"):
                gate.configuration(True, self.ports, 31005, 31006)

    def test_missing_executable_stops_before_launch_or_socket_bind(self):
        with tempfile.TemporaryDirectory() as tmp:
            args = ["script", "--nginx", str(Path(tmp) / "nginx"), "--openssl", str(Path(tmp) / "openssl")]
            with patch.object(sys, "argv", args), patch.object(gate.Lab, "start") as start, \
                    patch.object(gate.subprocess, "Popen") as spawn:
                with self.assertRaises(gate.GateError):
                    gate.main()
                start.assert_not_called()
                spawn.assert_not_called()

    def test_owned_socket_set_must_match_exactly(self):
        try:
            import psutil
        except ImportError:
            self.skipTest("psutil unavailable")
        if not hasattr(psutil.Process, "net_connections"):
            self.skipTest("psutil 6 required")
        with socket.socket() as listener:
            listener.bind((gate.HOST, 0))
            listener.listen(1)
            port = listener.getsockname()[1]
            self.assertTrue(gate.allocated(os.getpid(), {port}))
            self.assertFalse(gate.allocated(os.getpid(), set()))
            self.assertFalse(gate.allocated(os.getpid(), {port, 1}))

    def test_local_synthetic_routes_only(self):
        # Exercise the actual loopback upstream, not any gateway or real login flow.
        with ExitStack() as stack:
            lab = gate.Lab(False)
            lab.start(stack)
            headers = {"Host": "fixture.invalid", "X-Request-Id": "test", "X-Forwarded-Proto": "http"}
            with closing(HTTPConnection(gate.HOST, lab.ports["api"], timeout=3)) as client:
                client.request("GET", "/api/v1/events/recent", headers=headers)
                with client.getresponse() as reply:
                    self.assertEqual(reply.status, 403)
            self.assertFalse(lab.calls)
            headers.update({"X-Fixture": lab.marker, "Cookie": "yz_session=fixture; yz_csrf=fixture"})
            for csrf in (False, True):
                if csrf:
                    headers["X-CSRF-Token"] = "fixture"
                with closing(HTTPConnection(gate.HOST, lab.ports["api"], timeout=3)) as client:
                    client.request("POST", gate.LOGOUT, headers=headers)
                    with client.getresponse() as reply:
                        self.assertEqual(reply.status, 200 if csrf else 403)
                        self.assertEqual(reply.headers.get_all("Set-Cookie", []), list(gate.COOKIES) if csrf else [])
                        self.assertEqual(json.loads(reply.read(2048)), {"app": "api", "requestId": "test"})
            with closing(HTTPConnection(gate.HOST, lab.ports["api"], timeout=3)) as client:
                client.request("GET", gate.STREAM, headers={**headers, "Last-Event-ID": "8"})
                with client.getresponse() as reply:
                    self.assertEqual(reply.status, 200)
                    self.assertEqual(reply.read(16), b"id: 9\ndata: {}\n\n")
            self.assertTrue(lab.closed.wait(3))
            self.assertEqual(len(lab.calls), 3)

    def test_gateway_client_rejects_a_direct_upstream(self):
        # No edge trace header is injected here. A bare upstream must not count as nginx.
        with ExitStack() as stack:
            lab = gate.Lab(False)
            lab.start(stack)
            def connect(timeout, plain=False):
                return HTTPConnection(gate.HOST, lab.ports["api"], timeout=timeout)
            with self.assertRaisesRegex(gate.GateError, "HTTP status|trace uniqueness"):
                gate.run_cases(lab, connect)


if __name__ == "__main__":
    unittest.main()
