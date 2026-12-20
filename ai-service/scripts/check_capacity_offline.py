"""V18 finite loopback check. Synthetic ASGI handler, no settings or remote services."""
from __future__ import annotations

import asyncio
import json
import logging
import socket
import sys
import threading
from pathlib import Path
from types import SimpleNamespace

import httpx
import uvicorn
from starlette.responses import JSONResponse

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from app import capacity as cap  # noqa: E402

PREFIX = "/ai/v1"
QA = PREFIX + "/qa/ask"
UPLOAD = PREFIX + "/knowledge/docs/upload"
MARKETING = PREFIX + "/marketing/generate"
LIVE = PREFIX + "/livez"
HOST = "127.0.0.1"


def report(name, ok, **counts):
    print(json.dumps({"v18": 1, "name": name, "result": "pass" if ok else "fail", **counts}), flush=True)
    if not ok:
        raise AssertionError(name)


async def until(predicate):
    async with asyncio.timeout(3):
        while not predicate():
            await asyncio.sleep(.003)


class Accounting(logging.Handler):
    """Retain only the numeric summary and synthetic correlation ID."""

    def __init__(self):
        super().__init__()
        self.rows = {}

    def emit(self, record):
        if record.msg.startswith("request_finished "):
            rid, _, status, interrupted, _, usage = record.args
            if rid in self.rows:
                raise AssertionError("duplicate final summary")
            self.rows[rid] = (status, interrupted, json.loads(usage))


class Fixture:
    def __init__(self):
        self.proceed = asyncio.Event()
        self.release_workers = threading.Event()
        self.body_read = asyncio.Event()
        self.late_calls = 0
        self.blocked_workers = 0
        self.mutex = threading.Lock()

    def slow_embedding(self):
        cap.before_call("embedding")
        with self.mutex:
            self.blocked_workers += 1
        if not self.release_workers.wait(6):
            raise TimeoutError("test safety timeout")
        try:
            cap.before_call("embedding")
        except cap.Busy:
            return
        with self.mutex:
            self.late_calls += 1

    async def __call__(self, scope, receive, send):
        while (await receive()).get("more_body", False):
            pass
        mode = scope["query_string"]
        if mode == b"hold":
            await self.proceed.wait()
        elif mode == b"chat":
            async with cap.chat_capacity.hold(4):
                await self.proceed.wait()
        elif mode == b"embed":
            await cap.embedding_workers.run(self.slow_embedding, timeout=.35)
        elif mode == b"database":
            await asyncio.sleep(3)
        elif mode == b"channels":
            cap.before_call("chat")  # provider rejects, no usage
            cap.before_call("chat")  # retry succeeds
            cap.after_call("chat", SimpleNamespace(usage=SimpleNamespace(total_tokens=7)))
            cap.before_call("embedding")
            cap.after_call("embedding", SimpleNamespace(usage=None))
            cap.before_call("chat")
            cap.after_call("chat", SimpleNamespace(usage=SimpleNamespace(total_tokens=2)))
            cap.before_call("chat")  # over budget
        elif mode == b"batches":
            for _ in range(17):
                cap.before_call("embedding")
        elif mode == b"disconnect":
            self.body_read.set()
            await asyncio.sleep(.4)
            cap.before_call("chat")
            self.late_calls += 1
        await JSONResponse({"ok": True})(scope, receive, send)


async def exercise(port, fixture, app, accounting):
    gates = [entry[1] for entry in [*app.routes.values(), app.probe, app.default]]
    gates.extend([cap.embedding_workers, cap.chat_capacity, cap.document_workers])

    def drained():
        return all(gate.in_use == 0 for gate in gates)

    report("clean-start", drained(), inUse=[gate.in_use for gate in gates])
    async with httpx.AsyncClient(
        base_url=f"http://{HOST}:{port}", trust_env=False, timeout=5,
        limits=httpx.Limits(max_connections=12),
    ) as client:
        async def post(path, mode="", rid=None):
            headers = {"X-Request-Id": rid} if rid else {}
            response = await client.post(path + "?" + mode, content=b"{}", headers=headers)
            if response.headers.get("cache-control") != "no-store":
                raise AssertionError("uncacheable replies required")
            if response.status_code != 200:
                if response.headers["x-request-id"] != response.json()["requestId"]:
                    raise AssertionError("lost trace ID")
            return response.status_code

        qa_gate = app.routes[QA][1]
        checks = [(QA, "hold", qa_gate, 8), (UPLOAD, "hold", app.routes[UPLOAD][1], 2),
                  (MARKETING, "hold", app.routes[MARKETING][1], 3), (QA, "chat", cap.chat_capacity, 6)]
        for turn in range(3):
            for route, mode, gate, n in checks:
                fixture.proceed.clear()
                tasks = [asyncio.create_task(post(route, mode)) for _ in range(n)]
                try:
                    await until(lambda: gate.in_use == n)
                    rejected = await post(route, mode)
                    probe = (await client.get(LIVE)).status_code
                finally:
                    fixture.proceed.set()
                    completed = await asyncio.gather(*tasks)
                recovered = await post(route, mode)
                report(f"{route}-{mode}-{turn}", rejected == 503 and probe == recovered == 200
                       and completed == [200] * n and drained(), concurrency=n, refused=rejected,
                       live=probe, completed=completed.count(200), recovered=recovered)

        pending = [asyncio.create_task(post(QA, "embed")) for _ in range(4)]
        try:
            await until(lambda: fixture.blocked_workers == 4)
            statuses = await asyncio.gather(*pending)
            still_held = cap.embedding_workers.in_use
            refused = await post(QA, "embed")
        finally:
            fixture.release_workers.set()
        await until(drained)
        recovered = await cap.embedding_workers.run(lambda: 42, timeout=1)
        report("slow-workers", statuses == [504] * 4 and still_held == 4 and refused == 503
               and recovered == 42 and fixture.late_calls == 0, timedOut=statuses.count(504),
               held=still_held, refused=refused, laterCalls=fixture.late_calls)

        name, gate, seconds, limit = app.routes[QA]
        app.routes[QA] = name, gate, .08, limit  # fixture only, no production timeout changes
        try:
            timeout = await post(QA, "database")
        finally:
            app.routes[QA] = name, gate, seconds, limit
        recovered = await post(QA)
        report("database-wait", timeout == 504 and recovered == 200 and drained(),
               deadlineMs=80, status=timeout, recovered=recovered)

        for route, mode, chat, embed, tokens, missing in [
            (MARKETING, "channels", 3, 1, 9, 2), (UPLOAD, "batches", 0, 16, 0, 16),
        ]:
            status = await post(route, mode, mode)
            await until(lambda: mode in accounting.rows)
            logged, interrupted, usage = accounting.rows[mode]
            expected = {"attempts": {"chat": chat, "embedding": embed}, "knownTokens": tokens,
                        "unknownUsageCalls": missing, "cost": None}
            report(mode, logged == status == 503 and not interrupted and usage == expected and drained(),
                   status=status, usage=usage)

        _, writer = await asyncio.open_connection(HOST, port)
        try:
            writer.write((f"POST {QA}?disconnect HTTP/1.1\r\nHost: {HOST}\r\n"
                          "X-Request-Id: canceled\r\nContent-Length: 2\r\n\r\n{}").encode("ascii"))
            await writer.drain()
            await asyncio.wait_for(fixture.body_read.wait(), 2)
        finally:
            writer.close()
            await writer.wait_closed()
        await until(lambda: "canceled" in accounting.rows)
        logged, interrupted, usage = accounting.rows["canceled"]
        recovered = await post(QA)
        report("client-disconnected", logged == 499 and interrupted and not fixture.late_calls
               and recovered == 200 and drained() and sum(usage["attempts"].values()) == 0,
               status=logged, laterCalls=fixture.late_calls, recovered=recovered)
        report("clean-finish", drained(), inUse=[gate.in_use for gate in gates],
               summaries=len(accounting.rows))


async def main():
    fixture = Fixture()
    app = cap.RequestLimits(fixture, PREFIX)
    accounting = Accounting()
    cap.logger.setLevel(logging.INFO)
    cap.logger.addHandler(accounting)
    server = uvicorn.Server(uvicorn.Config(
        app, host=HOST, http="h11", ws="none", lifespan="off", log_config=None,
        access_log=False, log_level="critical", timeout_graceful_shutdown=2,
    ))
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind((HOST, 0))
        port = sock.getsockname()[1]
        task = asyncio.create_task(server.serve(sockets=[sock]))
        try:
            async with asyncio.timeout(25):
                await until(lambda: server.started)
                await exercise(port, fixture, app, accounting)
        finally:
            fixture.release_workers.set()
            fixture.proceed.set()
            server.should_exit = True
            await asyncio.wait_for(task, 5)
            cap.logger.removeHandler(accounting)
            cap.embedding_workers.close()
            cap.document_workers.close()


if __name__ == "__main__":
    asyncio.run(main())
