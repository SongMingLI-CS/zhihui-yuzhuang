"""Small per-process budgets. Cancellation never grants a running thread's slot."""
from __future__ import annotations

import asyncio
import contextvars
import json
import logging
import re
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager

from starlette.datastructures import Headers, MutableHeaders
from starlette.responses import JSONResponse

from app.schemas.base import ApiResponse, new_request_id

logger = logging.getLogger(__name__)


class Busy(RuntimeError):
    """Local resource or per-request call limit reached."""


_abandoned: contextvars.ContextVar[threading.Event | None] = contextvars.ContextVar(
    "ai_abandoned_worker", default=None
)


class Capacity:
    def __init__(self, limit: int):
        if limit < 1:
            raise ValueError("positive capacity required")
        self.limit = limit
        self.in_use = 0
        self._lock = threading.Lock()

    def take(self):
        with self._lock:
            if self.in_use >= self.limit:
                raise Busy("capacity")
            self.in_use += 1

    def release(self):
        with self._lock:
            self.in_use -= 1

    @asynccontextmanager
    async def hold(self, seconds: float):
        self.take()
        try:
            async with asyncio.timeout(seconds):
                yield
        finally:
            self.release()


class WorkerPool(Capacity):
    def __init__(self, limit: int):
        super().__init__(limit)
        self._workers = ThreadPoolExecutor(limit,thread_name_prefix="ai-bounded")

    async def run(self, fn, *args, timeout: float):
        self.take()
        try:
            abandoned = threading.Event()
            context = contextvars.copy_context()
            context.run(_abandoned.set, abandoned)
            future = self._workers.submit(context.run, fn, *args)
        except BaseException:
            self.release()
            raise
        # A cancelled asyncio Future alone says nothing about the real work.
        future.add_done_callback(lambda _:self.release())
        try:
            return await asyncio.wait_for(asyncio.wrap_future(future),timeout=timeout)
        finally:
            # Do not close the parent meter. It may still have other live work.
            abandoned.set()

    def close(self):
        self._workers.shutdown(wait=False,cancel_futures=True)


class Meter:
    """Count SDK entries including failures. No price schedule has been approved."""
    def __init__(self, max_calls: int, *, expiry: float | None = None):
        self.max_calls = max_calls
        self.expiry = expiry
        self._lock = threading.Lock()
        self._attempts = {"chat":0,"embedding":0}
        self._reported = dict.fromkeys(self._attempts, 0)
        self._tokens = 0
        self._closed = False

    def attempt(self, kind: str):
        with self._lock:
            if (self._closed or sum(self._attempts.values()) >= self.max_calls
                    or (self.expiry is not None and time.monotonic() >= self.expiry)):
                raise Busy("request budget")
            self._attempts[kind] += 1

    def record(self, kind: str, usage):
        count = getattr(usage,"total_tokens",None)
        if type(count) is int and count >= 0:
            with self._lock:
                if (self._closed or kind not in self._attempts
                        or self._reported[kind] >= self._attempts[kind]):
                    return
                self._tokens += count
                self._reported[kind] += 1

    def finish(self):
        with self._lock:
            self._closed = True

    def snapshot(self):
        with self._lock:
            return {"attempts":self._attempts.copy(),"knownTokens":self._tokens,
                    "unknownUsageCalls":sum(self._attempts.values())-sum(self._reported.values()),"cost":None}


_current: contextvars.ContextVar[Meter | None] = contextvars.ContextVar("ai_meter",default=None)
embedding_workers = WorkerPool(4)
document_workers = WorkerPool(2)
chat_capacity = Capacity(6)


def before_call(kind: str):
    abandoned = _abandoned.get()
    if abandoned is not None and abandoned.is_set():
        raise Busy("worker abandoned")
    meter = _current.get()
    if meter:
        meter.attempt(kind)


def after_call(kind: str, response):
    meter = _current.get()
    if meter:
        meter.record(kind,getattr(response,"usage",None))


class RequestLimits:
    """Apply deadlines to the ASGI task itself, including auth, body and persistence."""
    error_send_timeout = 1.0

    def __init__(self, app, prefix: str):
        self.app = app
        self.routes = {
            prefix+"/qa/ask": ("qa",Capacity(8),50,2),
            prefix+"/knowledge/docs/upload": ("upload",Capacity(2),105,16),
            prefix+"/marketing/generate": ("marketing",Capacity(3),100,4),
        }
        self.default = ("other",Capacity(32),15,0)
        self.probe = ("probe",Capacity(4),5,0)
        self.probes = {prefix+"/"+key for key in ("healthz","readyz","livez")}

    async def _qa_disconnected(self, scope, receive, send, meter):
        """Observe a disconnect only after the read-only handler consumes the whole body."""
        watcher = None
        disconnected = completed = False

        async def observe():
            nonlocal disconnected
            try:
                event = await receive()
            except OSError:
                event = {"type": "http.disconnect"}
            if event["type"] == "http.disconnect" and not completed and not handler.done():
                disconnected = True
                meter.finish()
                handler.cancel()
            return event

        async def inbound():
            nonlocal watcher
            if watcher is not None:
                # ASGI has one receive channel. Never race a second reader.
                return await asyncio.shield(watcher)
            event = await receive()
            if event["type"] == "http.request" and not event.get("more_body", False):
                watcher = asyncio.create_task(observe())
            return event

        async def outbound(message):
            nonlocal completed
            await send(message)
            if message["type"] == "http.response.body" and not message.get("more_body", False):
                # Transports can signal http.disconnect after successful response completion.
                completed = True

        handler = asyncio.create_task(self.app(scope, inbound, outbound))
        try:
            await handler
        except asyncio.CancelledError:
            if not disconnected or asyncio.current_task().cancelling():
                raise  # Preserve the enclosing deadline and upstream cancellation.
        finally:
            if watcher is not None:
                watcher.cancel()
                await asyncio.gather(watcher, return_exceptions=True)
        return disconnected

    async def __call__(self,scope,receive,send):
        if scope["type"]!="http":
            return await self.app(scope,receive,send)
        ids = Headers(scope=scope).getlist("x-request-id")
        rid = ids[0] if len(ids)==1 and re.fullmatch(r"[a-zA-Z0-9._-]{1,64}",ids[0]) else new_request_id()
        scope.setdefault("state",{})["request_id"]=rid
        path = scope["path"]
        if scope.get("root_path") and path.startswith(scope["root_path"]+"/"):
            path = path[len(scope["root_path"]):]
        name,gate,seconds,limit = self.routes.get(path,self.probe if path in self.probes else self.default)
        start = time.monotonic()
        meter = Meter(limit,expiry=start+seconds)
        token = _current.set(meter)
        status = 0
        interrupted = False
        async def outbound(message):
            nonlocal status
            if message["type"]=="http.response.start":
                status=message["status"]
                headers=MutableHeaders(scope=message)
                headers["X-Request-Id"]=rid
                headers["Cache-Control"]="no-store"
            await send(message)
        try:
            try:
                async with gate.hold(seconds):
                    if name == "qa" and scope.get("method") == "POST":
                        if await self._qa_disconnected(scope, receive, outbound, meter):
                            status, interrupted = 499, True  # internal only, never send a second response
                    else:
                        await self.app(scope, receive, outbound)
            except Exception as exc:
                meter.finish()
                if status:
                    raise  # Once headers are sent a second response is invalid.
                code = 503 if isinstance(exc, Busy) else 504 if isinstance(exc, TimeoutError) else 500
                logger.warning("request_failed request_id=%s type=%s", rid, type(exc).__name__)
                payload = ApiResponse.fail(code="A5001", message="暂时无法完成请求，写入结果请先核对记录",
                                           request_id=rid)
                response = JSONResponse(payload.model_dump(mode="json"), status_code=code)
                async with asyncio.timeout(self.error_send_timeout):
                    await response(scope, receive, outbound)
        except asyncio.CancelledError:
            interrupted = True
            raise
        except Exception:
            # Also cover a broken transport while sending our own error. Do not
            # hand the ASGI server either exception chain or try a third send.
            interrupted = True
            logger.warning("request_interrupted request_id=%s status=%d", rid, status)
            raise RuntimeError("response interrupted") from None
        finally:
            meter.finish()
            _current.reset(token)
            logger.info("request_finished request_id=%s route=%s status=%d interrupted=%s elapsed_ms=%d usage=%s",
                        rid,name,status,interrupted,int((time.monotonic()-start)*1000),json.dumps(meter.snapshot()))
