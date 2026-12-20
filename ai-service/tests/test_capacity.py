"""No live API, database or personal data. All providers are local test doubles."""
import asyncio
import json
import threading
import time
from types import SimpleNamespace as Box
from unittest.mock import patch

import pytest


def test_keys_are_bounded_and_inactive_entries_expire(monkeypatch):
    from app.ratelimit import SlidingWindowLimiter
    now = [0.0]
    monkeypatch.setattr(time,"monotonic",lambda:now[0])
    quota = SlidingWindowLimiter(2, 1, max_keys=2)
    assert quota.allow("first")[0] and quota.allow("second")[0]
    assert not quota.allow("third")[0]
    now[0]=0.5
    assert quota.allow("second")[0]
    now[0]=1.0
    assert quota.allow("first")[0] and quota.allow("first")[0]
    assert not quota.allow("first")[0] and not quota.allow("third")[0]
    now[0]=1.5
    assert quota.allow("third")[0] and len(quota._events)==2


def test_bounded_worker_holds_capacity_until_it_really_returns():
    from app.capacity import WorkerPool, Busy
    gate = threading.Event()
    started = threading.Event()
    def slow():
        started.set()
        gate.wait(3)
        return 10
    async def test():
        pool = WorkerPool(1)
        try:
            with pytest.raises(TimeoutError):
                await pool.run(slow,timeout=0.1)
            assert started.is_set()
            with pytest.raises(Busy):
                await pool.run(lambda:0,timeout=1)
            gate.set()
            for _ in range(100):
                if not pool.in_use:
                    break
                await asyncio.sleep(.01)
            assert await pool.run(lambda:42,timeout=1)==42
            assert pool.in_use==0
            with pytest.raises(ValueError):
                await pool.run(lambda:int("fixture"),timeout=1)
            assert pool.in_use==0
        finally:
            gate.set()
            pool.close()
    asyncio.run(test())


def test_embedder_rejects_bad_provider_results_and_does_not_log_origin(caplog):
    from app.rag.embedder import Embedder
    cfg=Box(embedding_model="synthetic",embedding_dim=2,embedding_base_url="private-origin-marker",
            embedding_api_key_effective="fixture",mock_allowed=False)
    def rows(items):
        return Box(data=[Box(index=i,embedding=v) for i,v in items],usage=Box(total_tokens=3))
    with caplog.at_level("INFO"), patch("app.rag.embedder.OpenAI") as fake:
        embedder=Embedder(settings=cfg)
        assert fake.call_args.kwargs["max_retries"]==0
        assert 0<fake.call_args.kwargs["timeout"]<=20
        create=fake.return_value.embeddings.create
        for bad in ([],[(0,[1,2]),(0,[1,2])],[(0,[1]),(1,[2,3])],
                    [(0,[float("nan"),1]),(1,[2,3])],[(0,[1,1]),(1,[0,0])],
                    [(True,[1,1]),(0,[1,2])],[(1,[1,1]),(2,[1,1])],
                    [(0,[1e90,0]),(1,[1,1])]):
            create.return_value=rows(bad)
            with pytest.raises(ValueError):
                embedder.embed_texts(["one","two"])
        create.return_value=rows([(1,[1,0]),(0,[0,1])])
        assert embedder.embed_texts(["one","two"])[0].to_list()==[0,1]
    assert "private-origin-marker" not in caplog.text


def test_usage_counts_failed_attempts_and_never_fabricates_cost():
    from app.capacity import Meter, Busy
    meter=Meter(2)
    meter.attempt("chat")
    meter.record("chat",Box(prompt_tokens=5,completion_tokens=3,total_tokens=8))
    meter.attempt("embedding")
    with pytest.raises(Busy):
        meter.attempt("chat")
    snapshot=meter.snapshot()
    assert snapshot["attempts"]=={"chat":1,"embedding":1}
    assert snapshot["knownTokens"]==8 and snapshot["unknownUsageCalls"]==1
    assert snapshot["cost"] is None
    assert json.loads(json.dumps(snapshot))==snapshot


def test_request_limiter_timeout_is_bounded_and_reusable():
    from app.capacity import Capacity, Busy
    async def test():
        gate=Capacity(1)
        with pytest.raises(TimeoutError):
            async with gate.hold(0.02):
                with pytest.raises(Busy):
                    async with gate.hold(0.02):
                        pass
                await asyncio.sleep(.20)
        async with gate.hold(1):
            assert gate.in_use==1
        assert not gate.in_use
    asyncio.run(test())


def test_rrf_will_not_merge_an_inconsistent_chunk():
    from app.rag.retriever import reciprocal_rank_fusion
    hit=dict(id=1,tenant_id="global",doc_title="fixture",version=3,
             content_sha256="b"*64,chunk_text="alpha",score=0.75)
    for changes in (dict(tenant_id="a"),dict(content_sha256="c"*64),dict(version=2),
                    dict(chunk_text="beta"),dict(valid_until="2020-01-01")):
        with pytest.raises(ValueError):
            reciprocal_rank_fusion([[hit],[dict(hit,**changes)]])
    merged=reciprocal_rank_fusion([[hit,hit],[dict(hit,score=0.5)]],k=60)
    assert len(merged)==1 and merged[0]["rrf"]==pytest.approx(2/61)


def test_asgi_deadline_errors_and_attempts_are_anonymous(caplog):
    from app.capacity import RequestLimits,before_call,after_call
    import httpx
    from starlette.responses import JSONResponse
    async def handler(scope,receive,send):
        before_call("chat")
        if scope["query_string"]==b"wait":
            await asyncio.sleep(1)
        if scope["query_string"]==b"fail":
            raise RuntimeError("private-failure-marker")
        after_call("chat",Box(usage=Box(total_tokens=8)))
        await JSONResponse({"ok":True})(scope,receive,send)
    async def check():
        app=RequestLimits(handler,"/ai/v1")
        route="/ai/v1/qa/ask"
        name,gate,_,limit=app.routes[route]
        app.routes[route]=name,gate,.025,limit
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),base_url="http://fixture") as client:
            for query,expected in (("wait",504),("fail",500),("ok",200)):
                response=await client.post(route+"?"+query,content="private-body-marker",
                                           headers={"X-Request-Id":"valid-probe_1"})
                assert response.status_code==expected
                assert response.headers["X-Request-Id"]=="valid-probe_1"
                assert "private" not in response.text and gate.in_use==0
                if expected!=200:assert response.json()["requestId"]=="valid-probe_1"
            for ids in ([("X-Request-Id","has spaces")],[("X-Request-Id","a"*65)],[("X-Request-Id","first"),("X-Request-Id","second")]):
                response=await client.post(route,headers=ids)
                assert response.headers["X-Request-Id"].startswith("req-")
    with caplog.at_level("INFO",logger="app.capacity"):
        asyncio.run(check())
    assert "private" not in caplog.text
    summaries=[json.loads(r.getMessage().split("usage=")[1]) for r in caplog.records if "usage=" in r.getMessage()]
    assert len(summaries)==6
    assert [s["unknownUsageCalls"] for s in summaries]==[1,1,0,0,0,0]
    assert [s["knownTokens"] for s in summaries]==[0,0,8,8,8,8]


def test_release_summary_is_hand_counted_and_slice_precedes_dedup():
    from app.eval.rag_eval import EvalCase,evaluate_release
    doc=dict(tenantId="global",docTitle="private-fixture",version=1,contentSha256="f"*64)
    cases=[EvalCase("private-query"+str(i),case_id=str(i),expected_sources=[doc] if i<3 else [],
                    expect_answer=i<3,tenant_id="a") for i in range(5)]
    other=dict(doc,docTitle="private-different")
    found={case.identity:dict(caseId=str(i),k=2,blockedInvalid=0,blockedScope=0,
           mode="generated" if i<3 else "refused",sources=rows)
           for i,(case,rows) in enumerate(zip(cases,([doc],[other,doc],[other,other,doc],[],[]),strict=True))}
    stats=evaluate_release(cases,found,2)
    assert not stats["passed"] and "private" not in json.dumps(stats)
    assert stats["metrics"]["recallAt2"]==2/3 and stats["metrics"]["refusalAccuracy"]==1
    found[cases[2].identity]["sources"]=[doc]
    assert evaluate_release(cases,found,2)["passed"]
    for picked in (cases[:3],cases[3:]):
        result=evaluate_release(picked,{case.identity:found[case.identity] for case in picked},2)
        assert not result["passed"] and None in result["metrics"].values()


def test_v18_disconnect_cancels_only_completed_read_only_request_body(caplog):
    from app.capacity import RequestLimits, before_call

    async def exercise():
        consumed, stopped = asyncio.Event(), asyncio.Event()
        incoming = asyncio.Queue()
        outgoing = []
        attempts = []

        async def handler(scope, receive, send):
            assert (await receive())["body"] == b"a"
            assert (await receive())["body"] == b"b"
            consumed.set()
            try:
                await asyncio.sleep(.15)
                before_call("chat")
                attempts.append(1)
                await send({"type": "http.response.start", "status": 200, "headers": []})
            finally:
                stopped.set()

        async def send(message):
            outgoing.append(message)

        app = RequestLimits(handler, "/ai/v1")
        scope = {"type": "http", "path": "/ai/v1/qa/ask", "method": "POST", "headers": []}
        await incoming.put({"type": "http.request", "body": b"a", "more_body": True})
        await incoming.put({"type": "http.request", "body": b"b", "more_body": False})
        task = asyncio.create_task(app(scope, incoming.get, send))
        await asyncio.wait_for(consumed.wait(), 1)
        await incoming.put({"type": "http.disconnect"})
        await asyncio.wait_for(task, 1)
        assert stopped.is_set() and app.routes[scope["path"]][1].in_use == 0
        assert attempts == [] and outgoing == []

    with caplog.at_level("INFO", logger="app.capacity"):
        asyncio.run(exercise())
    assert "status=499 interrupted=True" in caplog.text


@pytest.mark.parametrize("how", ["cancel", "timeout"])
def test_v18_cancelled_worker_cannot_start_another_batch_during_error_handling(how):
    from app.capacity import RequestLimits, WorkerPool, Busy, before_call

    async def exercise():
        pool = WorkerPool(1)
        proceed, entered, done = threading.Event(), threading.Event(), threading.Event()
        attempts = []

        def work():
            before_call("embedding")
            entered.set()
            assert proceed.wait(2)
            try:
                before_call("embedding")
                attempts.append(1)
            except Busy:
                pass
            finally:
                done.set()

        async def handler(scope, receive, send):
            pending = asyncio.create_task(pool.run(work, timeout=1 if how == "cancel" else .15))
            async with asyncio.timeout(1):
                while not entered.is_set():
                    await asyncio.sleep(.002)
            if how == "cancel":
                pending.cancel()
            with pytest.raises(asyncio.CancelledError if how == "cancel" else TimeoutError):
                await pending
            assert pool.in_use == 1
            proceed.set()
            async with asyncio.timeout(1):
                while not done.is_set() or pool.in_use:
                    await asyncio.sleep(.002)
            before_call("chat")  # the still-live parent's remaining budget is independent

        try:
            app = RequestLimits(handler, "/ai/v1")
            scope = {"type": "http", "path": "/ai/v1/knowledge/docs/upload", "headers": []}
            async def reject(message):
                raise AssertionError("unexpected error response")
            await app(scope, None, reject)
            assert not attempts
        finally:
            proceed.set()
            pool.close()

    asyncio.run(exercise())


def test_v18_error_transport_itself_has_a_deadline(caplog):
    from app.capacity import RequestLimits, Busy

    async def exercise():
        sends = []
        async def overload(scope, receive, send):
            raise Busy("fixture")

        async def stalled(message):
            sends.append(message["type"])
            await asyncio.sleep(3)

        app = RequestLimits(overload, "/ai/v1")
        app.error_send_timeout = .02
        scope = {"type": "http", "path": "/ai/v1/qa/ask", "headers": []}
        with pytest.raises(RuntimeError, match="response interrupted"):
            await asyncio.wait_for(app(scope, None, stalled), timeout=.5)
        assert sends == ["http.response.start"]
        assert app.routes[scope["path"]][1].in_use == 0

    with caplog.at_level("INFO", logger="app.capacity"):
        asyncio.run(exercise())
    assert "status=503 interrupted=True" in caplog.text


def test_v18_meter_does_not_double_count_or_rewrite_a_closed_snapshot():
    from app.capacity import Meter, Busy
    meter = Meter(2)
    meter.attempt("chat")
    meter.record("embedding", Box(total_tokens=900))
    meter.record("chat", Box(total_tokens=7))
    meter.record("chat", Box(total_tokens=7))
    meter.attempt("embedding")
    meter.finish()
    closed = meter.snapshot()
    assert closed["knownTokens"] == 7 and closed["unknownUsageCalls"] == 1
    meter.record("embedding", Box(total_tokens=500))
    assert meter.snapshot() == closed
    with pytest.raises(Busy):
        meter.attempt("chat")


@pytest.mark.parametrize("route", ["knowledge/docs/upload", "marketing/generate"])
def test_v18_write_handlers_own_their_receive_channel(route):
    from app.capacity import RequestLimits

    async def exercise():
        incoming, finished = asyncio.Queue(), []
        await incoming.put({"type": "http.request", "body": b"{}"})
        await incoming.put({"type": "http.disconnect"})

        async def handler(scope, receive, send):
            await receive()
            await asyncio.sleep(.01)
            finished.append((await receive())["type"])

        app = RequestLimits(handler, "/ai/v1")
        scope = {"type": "http", "path": "/ai/v1/" + route, "method": "POST", "headers": []}
        await asyncio.wait_for(app(scope, incoming.get, None), .5)
        assert finished == ["http.disconnect"]
        assert not app.routes[scope["path"]][1].in_use

    asyncio.run(exercise())


def test_v18_outer_cancellation_propagates_and_stops_qa_receiver(caplog):
    from app.capacity import RequestLimits

    async def exercise():
        watching, stopped = asyncio.Event(), asyncio.Event()
        calls = []

        async def receive():
            calls.append(1)
            if len(calls) == 1:
                return {"type": "http.request", "body": b"{}"}
            try:
                watching.set()
                await asyncio.sleep(3)
            finally:
                stopped.set()

        async def handler(scope, receive, send):
            await receive()
            await asyncio.sleep(3)

        app = RequestLimits(handler, "/ai/v1")
        scope = {"type": "http", "path": "/ai/v1/qa/ask", "method": "POST", "headers": []}
        task = asyncio.create_task(app(scope, receive, None))
        await asyncio.wait_for(watching.wait(), 1)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(task, 1)
        assert stopped.is_set() and len(calls) == 2
        assert not app.routes[scope["path"]][1].in_use

    with caplog.at_level("INFO", logger="app.capacity"):
        asyncio.run(exercise())
    assert "status=0 interrupted=True" in caplog.text and "status=499" not in caplog.text


def test_v18_status_429_and_explicit_retry_use_two_sdk_entries(caplog):
    import httpx
    from openai import RateLimitError
    from unittest.mock import AsyncMock
    from app.capacity import RequestLimits, Busy, chat_capacity
    from app.llm.deepseek import DeepSeekChatClient, LLMServiceError
    from starlette.responses import JSONResponse

    origin = "https://fixture.invalid"
    response = httpx.Response(429, request=httpx.Request("POST", origin))
    rejected = RateLimitError("synthetic-detail", response=response, body=None)
    success = Box(choices=[Box(message=Box(content="ok"))], usage=Box(total_tokens=7))
    create = AsyncMock(side_effect=[rejected, success])

    async def handler(scope, receive, send):
        await receive()
        with pytest.raises(LLMServiceError):
            await sdk.achat([])
        assert await sdk.achat([]) == "ok"
        with pytest.raises(Busy):
            await sdk.achat([])
        await JSONResponse({"ok": True})(scope, receive, send)

    async def exercise():
        app = RequestLimits(handler, "/ai/v1")
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url=origin) as client:
            result = await client.post("/ai/v1/qa/ask", content=b"{}")
            assert result.status_code == 200
        assert create.await_count == 2 and not chat_capacity.in_use

    with patch("app.llm.deepseek.AsyncOpenAI") as fake, caplog.at_level("INFO"):
        fake.return_value.chat.completions.create = create
        sdk = DeepSeekChatClient(settings=Box(deepseek_api_key="synthetic", deepseek_base_url=origin))
        assert fake.call_args.kwargs["max_retries"] == 0
        asyncio.run(exercise())
    assert "synthetic-detail" not in caplog.text
    summaries = [json.loads(r.getMessage().split("usage=")[1]) for r in caplog.records
                 if r.getMessage().startswith("request_finished ")]
    assert summaries == [{"attempts": {"chat": 2, "embedding": 0}, "knownTokens": 7,
                          "unknownUsageCalls": 1, "cost": None}]
