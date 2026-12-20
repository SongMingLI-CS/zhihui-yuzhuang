"""Synthetic values only. No live database, provider, files or HTTP connections."""
import asyncio
import json
import logging
import re
import sys
import traceback
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest
from starlette.exceptions import HTTPException

from app import main
from app.api import health, knowledge, marketing, qa
from app.capacity import Busy, RequestLimits
from app.services.qa_service import AgriQAService


@pytest.fixture
def probe(caplog, capsys):
    caplog.set_level(logging.INFO)
    fields = SimpleNamespace(**{name: uuid4().hex for name in (
        "question", "address", "database", "intent", "detail", "path", "tenant", "title",
    )})

    def check(*values):
        captured = capsys.readouterr()
        output = "\n".join([*values, caplog.text, captured.out, captured.err])
        if any(value in output for value in vars(fields).values()):
            pytest.fail("synthetic field escaped", pytrace=False)

    yield fields, check
    check()


def request(probe, caplog, method, path, status, *, headers=(), expected_id=None, **kwargs):
    _, check = probe

    async def call():
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=main.app), base_url="http://fixture.invalid",
        ) as client:
            return await client.request(method, path, headers=headers, **kwargs)

    start = len(caplog.records)
    response = asyncio.run(call())
    check(response.text, repr(response.headers))
    assert response.status_code == status
    rid = response.headers["X-Request-Id"]
    if expected_id is None:
        assert re.fullmatch(r"req-[0-9a-f-]{36}", rid)
    else:
        assert rid == expected_id
    assert response.headers["Cache-Control"] == "no-store"
    body = response.json()
    assert body["requestId"] == rid
    assert set(body) == {"code", "message", "data", "timestamp", "requestId"}
    if status >= 400:
        assert body["code"] != "00000" and body["data"] is None
    summaries = [
        record.getMessage() for record in caplog.records[start:]
        if record.getMessage().startswith("request_finished ")
    ]
    assert len(summaries) == 1
    assert f"request_id={rid} " in summaries[0] and f"status={status} " in summaries[0]
    return response


def test_rebuild_all_invalid_or_multiple_headers_and_keep_valid(probe, caplog):
    fields, _ = probe
    name = "X-Request-Id"
    valid = "trace._-" + "x" * 56
    ids = []
    for headers in [[], [(name, "")], [(name, fields.intent + " ")], [(name, "x" * 65)],
                    [(name, fields.intent), (name, fields.intent)],
                    [(name, fields.intent), (name, fields.path)], [(name, fields.intent + "," + fields.path)]]:
        result = request(probe, caplog, "GET", "/ai/v1/livez", 200, headers=headers)
        ids.append(result.json()["requestId"])
    assert len(set(ids)) == len(ids)
    request(probe, caplog, "GET", "/ai/v1/livez", 200, headers=[(name, valid)], expected_id=valid)


@pytest.mark.parametrize("method,status", [("GET", 404), ("POST", 405), ("POST", 422)])
def test_router_and_validation_failures_have_a_trace_and_no_payload(probe, caplog, method, status):
    fields, _ = probe
    path = {404: "/" + fields.path, 405: "/ai/v1/livez", 422: "/ai/v1/qa/ask"}[status]
    response = request(probe, caplog, method, path + "?address=" + fields.address, status,
                       json={"question": {"invalid": fields.question}},
                       headers={"X-Request-Id": "router.1"}, expected_id="router.1")
    if status == 405:
        assert "GET" in response.headers["Allow"]


@pytest.mark.parametrize("error,status", [(None, 200), (TimeoutError, 504), (Busy, 503), (RuntimeError, 500)])
def test_qa_no_hit_or_dependency_failure(probe, caplog, monkeypatch, error, status):
    fields, _ = probe
    search = AsyncMock(return_value=[], side_effect=error(fields.detail) if error else None)
    llm = SimpleNamespace(available=True, achat=AsyncMock())
    service = AgriQAService(retriever=SimpleNamespace(search_hybrid=search), llm=llm,
                            settings=SimpleNamespace(rag_hybrid_enabled=True))
    monkeypatch.setattr(qa, "optional_principal", AsyncMock(return_value=SimpleNamespace(tenant_id=fields.tenant)))
    monkeypatch.setattr(qa, "_get_service", lambda: service)
    result = request(probe, caplog, "POST", "/ai/v1/qa/ask", status, json={"question": fields.question})
    search.assert_awaited_once()
    llm.achat.assert_not_awaited()
    if not error:
        assert result.json()["data"]["mode"] == "refused"


@pytest.mark.parametrize("model_failure", [False, True])
def test_qa_public_answer_and_provider_fallback(probe, caplog, monkeypatch, model_failure):
    fields, _ = probe
    hit = dict(tenant_id="global", doc_title="公开合成资料", chunk_text="合成结论", score=.8,
               version=1, content_sha256="a" * 64)
    search = AsyncMock(return_value=[hit])
    call = AsyncMock(return_value="合成结论[依据1]", side_effect=RuntimeError(fields.detail) if model_failure else None)
    service = AgriQAService(retriever=SimpleNamespace(search_hybrid=search),
                            llm=SimpleNamespace(available=True, achat=call),
                            settings=SimpleNamespace(rag_hybrid_enabled=True))
    monkeypatch.setattr(qa, "optional_principal", AsyncMock(return_value=SimpleNamespace(tenant_id=fields.tenant)))
    monkeypatch.setattr(qa, "_get_service", lambda: service)
    result = request(probe, caplog, "POST", "/ai/v1/qa/ask", 200, json={"question": fields.question})
    call.assert_awaited_once()
    assert result.json()["data"]["mode"] == ("evidence_only" if model_failure else "generated")
    assert result.json()["data"]["citations"][0]["tenantId"] == "global"


def test_pool_health_and_shutdown_failures_hide_database_path(probe, caplog, monkeypatch):
    fields, check = probe
    failure = "postgresql://fixture.invalid/" + fields.database
    monkeypatch.setattr(main, "open_pool", AsyncMock(side_effect=RuntimeError(failure)))
    monkeypatch.setattr(main, "close_pool", AsyncMock(side_effect=RuntimeError(failure)))
    monkeypatch.setattr(health, "ping", AsyncMock(side_effect=RuntimeError(failure)))

    async def exercise():
        async with main.lifespan(main.app):
            assert "pool_unavailable" in caplog.text

    with pytest.raises(RuntimeError) as escaped:
        asyncio.run(exercise())
    check("".join(traceback.format_exception(escaped.value)))
    main.close_pool.assert_awaited_once()
    request(probe, caplog, "GET", "/ai/v1/healthz", 503)
    health.ping.assert_awaited_once()


def test_already_started_response_never_restarts_or_prints_underlying_trace(probe, caplog):
    fields, check = probe
    sent = []

    async def fail_after_headers(scope, receive, send):
        await send({"type": "http.response.start", "status": 200, "headers": []})
        raise RuntimeError(fields.detail)

    async def send(message):
        sent.append(message)

    limits = RequestLimits(fail_after_headers, "/ai/v1")
    scope = {"type": "http", "path": "/" + fields.path, "headers": []}
    with pytest.raises(RuntimeError) as escaped:
        asyncio.run(limits(scope, AsyncMock(), send))
    check("".join(traceback.format_exception(escaped.value)))
    assert len(sent) == 1 and sent[0]["type"] == "http.response.start"
    assert limits.default[1].in_use == 0
    assert "request_interrupted" in caplog.text and scope["state"]["request_id"] in caplog.text


def test_failure_while_sending_error_does_not_reveal_either_exception(probe, caplog):
    fields, check = probe
    sent = []

    async def fail_before_headers(scope, receive, send):
        raise RuntimeError(fields.detail)

    async def broken_transport(message):
        sent.append(message)
        raise OSError(fields.path)

    limits = RequestLimits(fail_before_headers, "/ai/v1")
    scope = {"type": "http", "path": "/", "headers": []}
    with pytest.raises(RuntimeError, match="response interrupted") as escaped:
        asyncio.run(limits(scope, AsyncMock(), broken_transport))
    check("".join(traceback.format_exception(escaped.value)))
    assert len(sent) == 1 and sent[0]["status"] == 500
    assert limits.default[1].in_use == 0
    assert "interrupted=True" in caplog.text


def test_custom_http_error_cannot_reflect_detail_or_untrusted_headers(probe, caplog, monkeypatch):
    fields, _ = probe
    error = HTTPException(405, detail=fields.detail, headers={"Allow": fields.address, "X-Other": fields.path})
    monkeypatch.setattr(qa, "optional_principal", AsyncMock(side_effect=error))
    result = request(probe, caplog, "POST", "/ai/v1/qa/ask", 405, json={"question": fields.question})
    assert "Allow" not in result.headers and "X-Other" not in result.headers


@pytest.mark.parametrize("action", ["delete", "review", "preview"])
def test_knowledge_conflict_has_static_public_message(probe, caplog, monkeypatch, action):
    fields, _ = probe
    principal = SimpleNamespace(role="VILLAGE", username=fields.address, tenant_id=fields.tenant)
    monkeypatch.setattr(knowledge, "resolve_principal", AsyncMock(return_value=principal))
    operation = AsyncMock(side_effect=knowledge.KnowledgeServiceError(fields.detail))
    monkeypatch.setattr(knowledge, "_get_service", lambda: SimpleNamespace(**{action + "_doc": operation}))
    payload = dict(tenantId=fields.tenant, title=fields.title, version=1, contentSha256="a" * 64)
    if action == "review":
        payload.update(status="APPROVED", comment=fields.question)
    response = request(probe, caplog, "POST", "/ai/v1/knowledge/docs/" + action, 409, json=payload)
    assert response.json()["code"] == "A1001"
    operation.assert_awaited_once()


@pytest.mark.parametrize("action", ["reserve", "detail", "act"])
def test_marketing_conflicts_do_not_reflect_intent_or_error(probe, caplog, monkeypatch, action):
    fields, _ = probe
    principal = SimpleNamespace(role="VILLAGE", username=fields.address, tenant_id=fields.tenant, user_id=7)
    monkeypatch.setattr(marketing, "resolve_principal", AsyncMock(return_value=principal))
    operation = AsyncMock(side_effect=marketing.MarketingTaskError(fields.detail))
    monkeypatch.setattr(marketing, "MarketingTaskService", lambda: SimpleNamespace(**{action: operation}))
    method, endpoint, status, payload = {
        "reserve": ("POST", "/generate", 409, {"product_name": fields.title}),
        "detail": ("GET", "/tasks/7", 404, None),
        "act": ("POST", "/tasks/7/approve", 409, {"contentSha256": "b" * 64, "comment": fields.question}),
    }[action]
    response = request(probe, caplog, method, "/ai/v1/marketing" + endpoint, status,
                       headers={"X-Idempotency-Key": fields.intent}, json=payload)
    assert response.json()["code"] == "A1001"
    operation.assert_awaited_once()


def test_ingest_cli_omits_file_content_name_and_exception(probe, monkeypatch, tmp_path):
    from scripts import ingest_docs
    fields, _ = probe
    path = tmp_path / (fields.title + ".txt")
    path.write_text(fields.address, encoding="utf8")
    monkeypatch.setattr(ingest_docs, "open_pool", AsyncMock())
    monkeypatch.setattr(ingest_docs, "close_pool", AsyncMock())
    upload = AsyncMock(side_effect=RuntimeError(fields.detail))
    monkeypatch.setattr(ingest_docs, "KnowledgeService", lambda: SimpleNamespace(upload_document=upload))
    assert ingest_docs.main(["--input-dir", str(tmp_path), "--tenant-id", fields.tenant, "--verbose"]) == 1
    upload.assert_awaited_once()
    ingest_docs.close_pool.assert_awaited_once()


def test_eval_cli_omits_query_tenant_path_and_failure(probe, monkeypatch, tmp_path):
    from scripts import eval_rag
    fields, _ = probe
    path = tmp_path / (fields.title + ".jsonl")
    path.write_text(json.dumps(dict(query=fields.question, tenantId=fields.tenant)), encoding="utf8")
    monkeypatch.setattr(sys, "argv", ["eval_rag", "--eval-set", str(path)])
    monkeypatch.setattr(eval_rag, "open_pool", AsyncMock())
    monkeypatch.setattr(eval_rag, "close_pool", AsyncMock())
    answer = AsyncMock(side_effect=RuntimeError(fields.detail))
    monkeypatch.setattr(eval_rag, "AgriQAService", lambda **_: SimpleNamespace(answer_question=answer))
    assert eval_rag.main() == 1
    answer.assert_awaited_once()
    eval_rag.close_pool.assert_awaited_once()
