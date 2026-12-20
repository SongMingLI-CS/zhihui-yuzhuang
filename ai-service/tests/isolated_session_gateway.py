"""Child of IsolatedSessionIT. Real QA auth, synthetic answerer, dedicated loopback DB role."""
from __future__ import annotations

import asyncio
import json
import logging
import os
import socket
import sys
import threading
from contextlib import asynccontextmanager
from pathlib import Path


def restrict(event, args):
    if event == "open" and isinstance(args[0], str) and Path(args[0]).name.startswith(".env"):
        raise PermissionError("External configuration disabled")
    if event in {"socket.bind", "socket.connect", "socket.getaddrinfo"}:
        peer = args[0] if event == "socket.getaddrinfo" else args[1][0]
        if peer not in {"127.0.0.1", b"127.0.0.1"}:
            raise ConnectionRefusedError("Loopback only")
    if event in {"os.system", "subprocess.Popen"}:
        raise ChildProcessError("No downstream tools")


async def main():
    stage = "Configuration"
    timer = threading.Timer(77, lambda: print("STOP", stage, flush=True))
    timer.daemon = True
    timer.start()
    config = json.load(sys.stdin)
    sys.path.insert(0, str(Path(sys.argv[1]).resolve(strict=True)))
    sys.path.append(str(Path(sys.argv[2]).resolve(strict=True)))
    sys.addaudithook(restrict)
    logging.disable(logging.CRITICAL)
    os.environ.update(APP_ENV="test", DATABASE_URL="postgresql://offline.invalid/offline",
                      AUTH_JWT_SECRET=config["signing"])
    stage = "Imports"
    import psycopg
    import uvicorn
    from fastapi import FastAPI, Request
    from fastapi.responses import JSONResponse, Response
    from psycopg.rows import dict_row

    stage = "Auth"
    from app import auth
    stage = "Qa"
    from app.api import qa
    from app.schemas.qa import AgriQAResponse

    @asynccontextmanager
    async def connection():
        async with await psycopg.AsyncConnection.connect(
            host="127.0.0.1", port=config["dbPort"], dbname="postgres",
            user="fixture_ai", password=config["proof"], sslmode="disable",
            connect_timeout=4, row_factory=dict_row,
        ) as conn:
            yield conn

    class ScopeProbe:
        async def answer_question(self, payload, *, tenant_id):
            return AgriQAResponse(mode="refused", answer=tenant_id)

    stage = "Routes"
    auth.connection = connection
    qa._service = ScopeProbe()
    api = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)

    @api.middleware("http")
    async def gate(request: Request, call_next):
        if (request.client.host != "127.0.0.1"
                or request.headers.get("X-Fixture-Run") != config["runId"]):
            return Response(status_code=403)
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store"
        return response

    api.include_router(qa.router, prefix="/ai/v1")

    @api.post("/fixture/legacy/{kind}")
    async def legacy(kind: str):
        # Existing local test issuer omits jti, exactly as pre-V10 sessions did.
        if kind not in {"short", "normal"}:
            return Response(status_code=400)
        value = auth.create_token("legacy", "VILLAGE", "fixture-a", user_id=config["legacy"],
                                  expire_seconds=10 if kind == "short" else 300)
        return JSONResponse({"value": value})

    stage = "Connection"
    async with connection() as conn:
        cursor = await conn.execute("""
            SELECT has_table_privilege('t_user', 'SELECT') AS private,
                   has_table_privilege('v_active_session', 'SELECT') AS sessions,
                   has_table_privilege('t_revoked_session', 'SELECT') AS revoked,
                   has_table_privilege('t_revoked_session', 'INSERT,UPDATE,DELETE') AS writes
        """)
        row = await cursor.fetchone()
        if row != {"private": False, "sessions": True, "revoked": True, "writes": False}:
            raise AssertionError("Unexpected privileges")
    stage = "Server"
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(16)
        server = uvicorn.Server(uvicorn.Config(
            api, host="127.0.0.1", port=0, access_log=False, log_config=None, lifespan="off",
            proxy_headers=False, ws="none", http="h11",
        ))
        serving = asyncio.create_task(server.serve(sockets=[listener]))
        while not server.started:
            if serving.done():
                await serving
                raise RuntimeError("Server unavailable")
            await asyncio.sleep(0.025)
        timer.cancel()
        print("READY", listener.getsockname()[1], flush=True)
        await serving


if __name__ == "__main__":
    try:
        if sys.platform == "win32":
            asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())
        asyncio.run(main())
    except Exception as exc:
        # Phase names and classes only. Never log an exception body, request or connection string.
        trace = exc.__traceback__
        while trace.tb_next is not None:
            trace = trace.tb_next
        print("STOP", type(exc).__name__ + "At" + "".join(chr(65 + int(digit)) for digit in str(trace.tb_lineno)), flush=True)
        sys.exit(1)
