"""Real services and validation, SQLite for portable state predicates, no external model or database."""
import asyncio
import json
import sqlite3
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from pydantic import ValidationError

from app.schemas.marketing import MarketingGenerateRequest, MarketingTaskActionRequest
from app.services import marketing_task_service as db
from app.services.marketing_service import MarketingOrchestrator, MarketingUnavailableError


def service(outputs, demo):
    return MarketingOrchestrator(
        llm=SimpleNamespace(available=True, achat=AsyncMock(side_effect=outputs)),
        settings=SimpleNamespace(mock_allowed=demo),
    )


ANGLE = json.dumps([{"angle_title": "合成", "hook": str(n)} for n in range(2)])
COPY = json.dumps(dict(title="合成", content="样例", call_to_action="请核对商品标签"))
BODY = dict(product_name="样例产品", selling_points=["合成"], channel_preferences=["MOMENTS", "LIVESTREAM"])
INPUT = MarketingGenerateRequest(**BODY)


def test_model_source_and_template_fallback_are_request_local():
    fake = service([ANGLE, COPY, TimeoutError(), ANGLE, COPY, COPY], True)
    first = asyncio.run(fake.generate(INPUT))
    second = asyncio.run(fake.generate(INPUT))
    assert first.mode == "mixed" and first.templateStages == ["LIVESTREAM"]
    assert second.mode == "model" and not second.templateStages
    assert first.templateStages == ["LIVESTREAM"]
    assert fake.llm.achat.await_count == 6
    with pytest.raises(ValidationError):
        MarketingGenerateRequest(product_name="  ")


@pytest.mark.parametrize("outputs,expected", [
    ([TimeoutError()], 1), (["[]"], 1), ([ANGLE, "not json"], 2),
    ([ANGLE, '{"title":true,"content":"x","call_to_action":"y"}'], 2),
    ([ANGLE, '{"title":"t","content":"c"}'], 2),
])
def test_disable_template_means_stop_on_first_invalid_result(outputs, expected):
    live = service(outputs, False)
    with pytest.raises(MarketingUnavailableError):
        asyncio.run(live.generate(INPUT))
    assert live.llm.achat.await_count == expected


def test_submitted_review_requires_the_exact_content_revision():
    for digest in ("", "a" * 63, "BAD"):
        with pytest.raises(ValidationError):
            MarketingTaskActionRequest(contentSha256=digest)
    with pytest.raises(ValidationError):
        MarketingTaskActionRequest(comment="checked")


def saved():
    output = asyncio.run(service([ANGLE, COPY, COPY], False).generate(INPUT))
    return dict(
        id=5, tenant_id="owner", product_name=INPUT.product_name, review_status=db.STATUS_PENDING,
        created_by="maker", created_at=None, reviewed_by=None, reviewed_at=None, review_comment=None,
        published_at=None, approved_sha256=None, published_by=None, publication_note=None,
        compliance_passed=True, compliance_score=output.compliance.score,
        request_payload=INPUT.model_dump(mode="json"), response_payload=output.model_dump(mode="json"),
    )


@asynccontextmanager
async def tx(value=None):
    yield value


def fixture(monkeypatch, rows):
    cursor = SimpleNamespace(execute=AsyncMock(), fetchone=AsyncMock(side_effect=rows), rowcount=1)
    conn = SimpleNamespace(transaction=tx, cursor=lambda: tx(cursor))
    monkeypatch.setattr(db, "connection", lambda: tx(conn))
    monkeypatch.setattr(db, "init_marketing_task_table", AsyncMock())
    return cursor


def test_detail_and_update_are_bound_to_tenant_content_and_locked_row(monkeypatch):
    row = saved()
    changed = dict(row, response_payload={**row["response_payload"], "copies": [
        {**c, "content": "修改后"} for c in row["response_payload"]["copies"]
    ]})
    cursor = fixture(monkeypatch, [row, changed, row, row])
    tasks = db.MarketingTaskService()
    detail = asyncio.run(tasks.detail(tenant_id="owner", task_id=5))
    assert detail.task.id == 5 and detail.draft.copies[0].content == "样例"
    assert detail.draft.taskId == 5 and len(detail.contentSha256) == 64
    args = dict(tenant_id="owner", task_id=5, actor="reviewer",
                content_sha256=detail.contentSha256, action="approve")
    with pytest.raises(db.MarketingTaskError):
        asyncio.run(tasks.act(**args))
    assert cursor.execute.await_count == 2
    assert cursor.execute.await_args.args[0].rstrip().endswith("FOR UPDATE")
    assert "tenant_id" in cursor.execute.await_args.args[0]
    assert cursor.execute.await_args.args[1] == {"id": 5, "tenant_id": "owner"}
    asyncio.run(tasks.act(**args))
    assert cursor.execute.await_args_list[-2].args[1]["digest"] == detail.contentSha256


def test_publish_is_blocked_after_post_approval_edit_or_when_source_unknown(monkeypatch):
    row = saved()
    row.update(review_status=db.STATUS_APPROVED, approved_sha256="a" * 64)
    row["response_payload"].pop("mode", None)
    cur = fixture(monkeypatch, [row, row])
    tasks = db.MarketingTaskService()
    preview = asyncio.run(tasks.detail(tenant_id="owner", task_id=5))
    assert not preview.approvalMatches and preview.draft.mode == "legacy"
    with pytest.raises(db.MarketingTaskError):
        asyncio.run(tasks.act(tenant_id="owner", task_id=5, actor="reviewer", action="publish",
                              content_sha256=preview.contentSha256, comment="test"))
    assert cur.execute.await_count == 2


def test_idempotent_generation_is_reserved_before_model_and_replayed_from_saved_data(monkeypatch):
    row = saved()
    request = row["request_payload"]
    args = dict(tenant_id="owner", user_id=3, intent="unique-offline-key", request_payload=request)
    receipt = dict(request_sha256=db.content_digest(request), task_id=5)
    cur = fixture(monkeypatch, [{"intent_key": args["intent"]}, None, receipt, row, None, receipt,
                                None, {**receipt,"task_id":None}])
    tasks = db.MarketingTaskService()
    assert asyncio.run(tasks.reserve(**args)) is None
    assert "ON CONFLICT" in cur.execute.await_args.args[0]
    replay = asyncio.run(tasks.reserve(**args))
    assert replay.taskId == 5 and replay.replayed and replay.mode == "model"
    with pytest.raises(db.MarketingTaskError):
        asyncio.run(tasks.reserve(**{**args, "request_payload": {**request, "product_name": "不同"}}))
    with pytest.raises(db.MarketingTaskError):
        asyncio.run(tasks.reserve(**args))


def test_finish_reservation_is_conditional_and_cannot_rebind():
    import re
    def sqlite(sql):
        return re.sub(r"%\((\w+)\)s", r":\1", sql)
    conn = sqlite3.connect(":memory:")
    conn.execute("""CREATE TABLE t_marketing_generation (tenant_id TEXT, user_id INTEGER, intent_key TEXT,
        request_sha256 TEXT, task_id INTEGER, finished_at TEXT, PRIMARY KEY(tenant_id,user_id,intent_key))""")
    values = dict(tenant_id="a", user_id=1, intent_key="generate", digest="d", task_id=9)
    claim = sqlite(db._RESERVE_SQL)
    finish = sqlite(db._FINISH_SQL)
    assert conn.execute(claim,values).fetchone()
    assert conn.execute(claim,values).fetchone() is None
    for change in (dict(user_id=2),dict(tenant_id="b"),dict(digest="other")):
        assert conn.execute(finish,{**values,**change}).rowcount == 0
    assert conn.execute(finish,values).rowcount == 1
    assert conn.execute(finish,{**values,"task_id":10}).rowcount == 0
    conn.close()


def test_marketing_task_http_binds_detail_and_actor_and_requires_content(monkeypatch):
    from httpx import ASGITransport, AsyncClient
    from app.api import marketing
    from app.main import app

    detail = db._detail(saved())
    principal = SimpleNamespace(tenant_id="owner", username="reviewer")
    auth = AsyncMock(return_value=principal)
    monkeypatch.setattr(marketing, "resolve_principal", auth)
    lookup = AsyncMock(return_value=detail)
    act = AsyncMock(return_value=detail.task)
    monkeypatch.setattr(db.MarketingTaskService, "detail", lookup)
    monkeypatch.setattr(db.MarketingTaskService, "act", act)

    async def check():
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://offline.invalid") as client:
            url = "/ai/v1/marketing/tasks/5"
            response = await client.get(url, headers={"X-Tenant-Id": "untrusted"})
            assert response.status_code == 200
            assert response.json()["data"]["draft"]["copies"][0]["content"] == "样例"
            lookup.assert_awaited_once_with(tenant_id="owner", task_id=5)
            assert "COOPERATIVE" in auth.await_args.args[1]
            action = url + "/approve"
            invalid = await client.post(action, json={"comment": "checked"})
            assert invalid.status_code in (400, 422)
            act.assert_not_awaited()
            body = {"comment": "checked", "contentSha256": detail.contentSha256}
            response = await client.post(action, json=body)
            assert response.status_code == 200
            assert set(auth.await_args.args[1]) == {"VILLAGE", "PLATFORM_ADMIN"}
            act.assert_awaited_once_with(tenant_id="owner", task_id=5, actor="reviewer", action="approve",
                                        content_sha256=detail.contentSha256, comment="checked")
            act.side_effect = db.MarketingTaskError("changed")
            assert (await client.post(action, json=body)).status_code == 409
            lookup.side_effect = db.MarketingTaskError("unavailable")
            assert (await client.get(url)).status_code == 404
    asyncio.run(check())


def test_preview_publish_requires_note_and_approved_digest(monkeypatch):
    row = saved()
    row.update(review_status=db.STATUS_APPROVED, approved_sha256="b"*64)
    same = db._detail(row).contentSha256
    approved = dict(row, approved_sha256=same)
    cur = fixture(monkeypatch, [row, approved, approved, approved])
    tasks = db.MarketingTaskService()
    args = dict(tenant_id="owner", task_id=5, content_sha256=same, actor="reviewer", action="publish")
    for comment in ("confirmed", "  "):
        with pytest.raises(db.MarketingTaskError):
            asyncio.run(tasks.act(**args, comment=comment))
    assert cur.execute.await_count == 2
    asyncio.run(tasks.act(**args, comment="  verified locally  "))
    values = cur.execute.await_args_list[-2].args[1]
    assert values["comment"] == "verified locally" and values["actor"] == "reviewer"


def test_reservation_and_draft_must_commit_together(monkeypatch):
    row = saved()
    cur = fixture(monkeypatch, [{"id": 5}])
    cur.rowcount=0
    with pytest.raises(db.MarketingTaskError):
        asyncio.run(db.MarketingTaskService().create(
            tenant_id="owner", user_id=3, intent="offline-only-intent", product_name=INPUT.product_name,
            request_payload=row["request_payload"], response_payload=row["response_payload"],
            compliance_score=100, compliance_passed=True, created_by="author",
        ))
    assert cur.execute.await_args.args[0] == db._FINISH_SQL
    assert cur.execute.await_args.args[1]["digest"] == db.content_digest(row["request_payload"])
