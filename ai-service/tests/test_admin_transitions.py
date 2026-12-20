"""Isolated transition tests against synthetic metadata and async doubles."""
import asyncio
from contextlib import asynccontextmanager
import re
import sqlite3
from types import SimpleNamespace
from unittest.mock import AsyncMock
import pytest
from pydantic import ValidationError
from app.schemas.knowledge import KnowledgeReviewRequest
from app.services import knowledge_service as knowledge
from app.services import marketing_task_service as marketing
from app import auth
from app.eval.rag_eval import EvalCase


def sql(text):
    return re.sub(r"%\((\w+)\)s", r":\1", text).replace("d.version::text", "CAST(d.version AS TEXT)").replace(
        "c.metadata->>'version'", "CAST(c.metadata->>'version' AS TEXT)")


def test_stale_knowledge_review_cannot_approve_new_upload():
    db=sqlite3.connect(":memory:")
    db.executescript("""
        CREATE TABLE t_knowledge_doc(tenant_id TEXT,doc_title TEXT,version INTEGER,
            content_sha256 TEXT,review_status TEXT,reviewed_by TEXT,reviewed_at TEXT,review_comment TEXT,chunks INTEGER);
        CREATE TABLE t_knowledge_chunk(tenant_id TEXT,doc_title TEXT,metadata TEXT);
        INSERT INTO t_knowledge_doc VALUES ('A','sample',2,'digest','PENDING_REVIEW',null,null,null,1);
        INSERT INTO t_knowledge_chunk VALUES ('A','sample','{"version":2,"contentSha256":"digest"}');
    """)
    params=dict(tenant_id="A",doc_title="sample",version=1,content_sha256="digest",reviewed_by="tester",
                status="APPROVED",comment=None)
    assert db.execute(sql(knowledge._REVIEW_SQL),params).rowcount==0
    assert db.execute(sql(knowledge._REVIEW_SQL),dict(params,version=2,content_sha256="older")).rowcount==0
    db.execute("UPDATE t_knowledge_doc SET chunks=2")
    assert db.execute(sql(knowledge._REVIEW_SQL),dict(params,version=2)).rowcount==0
    db.execute("UPDATE t_knowledge_doc SET chunks=0")
    assert db.execute(sql(knowledge._REVIEW_SQL),dict(params,version=2)).rowcount==0
    db.execute("UPDATE t_knowledge_doc SET chunks=1")
    assert db.execute(sql(knowledge._REVIEW_SQL),dict(params,version=2)).rowcount==1
    db.execute("DELETE FROM t_knowledge_chunk")
    assert db.execute(sql(knowledge._REVIEW_SQL),dict(params,version=2)).rowcount==0
    assert db.execute(sql(knowledge._REVIEW_SQL),dict(params,version=2,status="REJECTED")).rowcount==1
    assert db.execute(sql(knowledge._REVIEW_SQL),dict(params,version=2)).rowcount==0
    db.close()


def test_review_must_bind_digest_and_version():
    args=dict(tenantId="A",title="sample",status="APPROVED")
    with pytest.raises(ValidationError):
        KnowledgeReviewRequest(**args)
    KnowledgeReviewRequest(**args,version=1,contentSha256="a"*64)


def test_new_versions_survive_delete_and_history_conflicts_are_visible():
    db=sqlite3.connect(":memory:")
    db.executescript("""
        CREATE TABLE t_knowledge_doc(tenant_id TEXT,doc_title TEXT,version INT);
        CREATE TABLE t_knowledge_doc_version(tenant_id TEXT,doc_title TEXT,version INT);
        INSERT INTO t_knowledge_doc_version VALUES('A','sample',7);
        INSERT INTO t_knowledge_doc_version VALUES('B','sample',20);
    """)
    assert db.execute(sql(knowledge._NEXT_VERSION_SQL),dict(tenant_id="A",doc_title="sample")).fetchone()[0]==8
    assert "DO NOTHING" not in knowledge._INSERT_VERSION_SQL
    db.close()


def test_task_approval_and_publish_predicates():
    db=sqlite3.connect(":memory:")
    db.execute(f"""CREATE TABLE {marketing.MARKETING_TASK_TABLE}(id INT,tenant_id TEXT,review_status TEXT,
        reviewed_by TEXT,reviewed_at TEXT,review_comment TEXT,published_at TEXT,compliance_passed INT,approved_sha256 TEXT,published_by TEXT,publication_note TEXT)""")
    db.execute(f"INSERT INTO {marketing.MARKETING_TASK_TABLE} VALUES (1,'A',?,null,null,null,null,1,null,null,null)",
               (marketing.STATUS_PENDING,))
    p=dict(id=1,tenant_id="A",status=marketing.STATUS_APPROVED,actor="a",comment="offline",digest="a"*64)
    assert db.execute(sql(marketing._PUBLISH_SQL),p).rowcount==0
    assert db.execute(sql(marketing._APPROVE_SQL),p).rowcount==1
    assert db.execute(sql(marketing._APPROVE_SQL),dict(p,status=marketing.STATUS_REJECTED)).rowcount==0
    assert db.execute(sql(marketing._PUBLISH_SQL),dict(p,digest="x"*64)).rowcount==0
    assert db.execute(sql(marketing._PUBLISH_SQL),p).rowcount==1
    assert db.execute(sql(marketing._PUBLISH_SQL),p).rowcount==0
    db.close()


@asynccontextmanager
async def scope(value=None):
    yield value


def test_empty_update_does_not_look_like_success(monkeypatch):
    row=dict(id=1,tenant_id="A",review_status=marketing.STATUS_PENDING,product_name="sample",
             created_by="writer",created_at=None,reviewed_by=None,reviewed_at=None,
             review_comment=None,published_at=None,compliance_score=100,compliance_passed=True,
             request_payload=dict(product_name="sample",channel_preferences=["MOMENTS"]),
             response_payload=dict(mode="model",compliance=dict(score=100,passed=True),
                 copies=[dict(channel="MOMENTS",title="a",content="b",call_to_action="c")]))
    digest=marketing._detail(row).contentSha256
    mock=SimpleNamespace(execute=AsyncMock(),fetchone=AsyncMock(return_value=row),rowcount=0)
    monkeypatch.setattr(marketing,"connection",lambda:scope(SimpleNamespace(transaction=scope,cursor=lambda:scope(mock))))
    monkeypatch.setattr(marketing,"init_marketing_task_table",AsyncMock())
    with pytest.raises(marketing.MarketingTaskError):
        asyncio.run(marketing.MarketingTaskService().act(
            tenant_id="A",task_id=1,action="approve",actor="reviewer",comment="checked",content_sha256=digest))
    assert mock.execute.await_count == 2
    assert mock.execute.await_args.args[0] == marketing._APPROVE_SQL


def test_invalid_session_is_distinct_from_no_session(monkeypatch):
    monkeypatch.setattr(auth,"extract_token",lambda r:None)
    assert asyncio.run(auth.optional_principal(None)) is None
    monkeypatch.setattr(auth,"extract_token",lambda r:"synthetic")
    def expired(_):raise auth.AuthError(401,"A1002","expired")
    monkeypatch.setattr(auth,"parse_token",expired)
    with pytest.raises(auth.AuthError):
        asyncio.run(auth.optional_principal(None))


@pytest.mark.parametrize("raw", [
    {"query":"  "},{"query":"sample","expectAnswer":"false"},
    {"query":"sample","expectedDocTitles":"one"},{"query":"sample","tenantId":" "},
])
def test_invalid_eval_label_is_not_coerced(raw):
    with pytest.raises(ValueError):
        EvalCase.from_dict(raw)
