"""Synthetic fixtures. No database, embeddings or document corpus required."""

import asyncio
import json
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from app.api import health, knowledge
from app.services import knowledge_service as ks
from app.auth import AuthError
from app.rag.document_loader import MAX_UPLOAD_BYTES
from scripts import ingest_docs


def test_ingestion_uses_registered_upload_only(tmp_path,monkeypatch,caplog):
    upload=AsyncMock(return_value=SimpleNamespace(chunks=2,version=1,reviewStatus="PENDING_REVIEW"))
    service=SimpleNamespace(upload_document=upload)
    opened,closed=AsyncMock(),AsyncMock()
    for name,obj in dict(open_pool=opened,close_pool=closed,KnowledgeService=lambda:service).items():
        monkeypatch.setattr(ingest_docs,name,obj)
    args=["--input-dir",str(tmp_path),"--tenant-id","fixtureA","--category","TEST"]
    assert ingest_docs.main(args)!=0
    opened.assert_not_awaited()
    (tmp_path/"unlisted.txt").write_bytes(b"synthetic only")
    (tmp_path/"ignored.png").write_bytes(b"none")
    assert ingest_docs.main(args)==0
    upload.assert_awaited_once_with(tenant_id="fixtureA",filename="unlisted.txt",raw=b"synthetic only",
        category="TEST",uploaded_by="ingest-cli")
    closed.assert_awaited_once()
    upload.side_effect=ValueError("private-error-text")
    assert ingest_docs.main(args)!=0
    assert closed.await_count==2
    assert "unlisted" not in caplog.text and "private-error-text" not in caplog.text
    (tmp_path/"unlisted.txt").write_bytes(b"x"*(MAX_UPLOAD_BYTES+1))
    upload.reset_mock()
    assert ingest_docs.main(args)!=0
    upload.assert_not_awaited()


def test_global_scope_is_not_a_write_bypass():
    for role,tenant,requested in [("COOPERATIVE","global","global"),("COOPERATIVE","A","global"),
                                   ("VILLAGE","global","A"),("VILLAGE","A","B")]:
        with pytest.raises(AuthError):
            knowledge._resolve_tenant(SimpleNamespace(role=role,tenant_id=tenant),requested)
    assert knowledge._resolve_tenant(SimpleNamespace(role="VILLAGE",tenant_id="A"),"global")=="global"


def fake_connection(cur):
    @asynccontextmanager
    async def cursor():
        yield cur
    @asynccontextmanager
    async def connection():
        yield SimpleNamespace(cursor=cursor)
    return connection


def request():
    return SimpleNamespace(state=SimpleNamespace(request_id="synthetic-check"))


def test_ready_counts_only_authorized_versions_and_preserves_empty_admin_access(monkeypatch):
    cursor=SimpleNamespace(execute=AsyncMock(),fetchone=AsyncMock(side_effect=[{"vector_dimension":health.settings.embedding_dim},{"docs":0}]))
    monkeypatch.setattr(health,"connection",fake_connection(cursor))
    monkeypatch.setattr(health,"ping",AsyncMock())
    monkeypatch.setattr(health,"capabilities_payload",lambda settings:{"embedding":{"mode":"MOCK"},"llm":{"mode":"MOCK"}})
    result=asyncio.run(health.readyz(request()))
    assert result.status_code==200 and json.loads(result.body)["data"]["knowledgeEmpty"] is True
    sql=cursor.execute.await_args.args[0]
    assert "APPROVED" in sql and "contentSha256" in sql and "version" in sql and "c.tenant_id" in sql
    cursor.execute.side_effect=ValueError("sensitive")
    result=asyncio.run(health.readyz(request()))
    assert result.status_code==503 and b"sensitive" not in result.body


def test_review_preview_pinned_to_current_chunks(monkeypatch):
    cursor=SimpleNamespace(execute=AsyncMock(),fetchall=AsyncMock(return_value=[
        {"page_number":1,"chunk_text":"sample","chunks":1}
    ]))
    monkeypatch.setattr(ks,"connection",fake_connection(cursor))
    service=object.__new__(ks.KnowledgeService)
    args=dict(tenant_id="t",title="doc",version=3,content_sha256="a"*64)
    data=asyncio.run(service.preview_doc(**args))
    assert data.version==3 and data.chunks[0].text=="sample" and data.tenantId=="t"
    sql,values=cursor.execute.await_args.args
    assert all(value in values.values() for value in args.values())
    for key in ("version","contentSha256","d.content_sha256","d.tenant_id","c.doc_title"):
        assert key in sql
    for rows in ([],[{"page_number":1,"chunk_text":"sample","chunks":2}]):
        cursor.fetchall.return_value=rows
        with pytest.raises(ks.KnowledgeServiceError):
            asyncio.run(service.preview_doc(**args))


def test_upload_limits_stream_and_does_not_pass_large_payload_to_embeddings(monkeypatch):
    monkeypatch.setattr(knowledge,"resolve_principal",AsyncMock(return_value=SimpleNamespace(
        tenant_id="fixture",role="VILLAGE",username="user")))
    upload=AsyncMock()
    monkeypatch.setattr(knowledge,"_get_service",lambda:SimpleNamespace(upload_document=upload))
    file=SimpleNamespace(read=AsyncMock(return_value=b"a"*(MAX_UPLOAD_BYTES+1)),filename="fixture.md")
    result=asyncio.run(knowledge.upload_doc(request(),file,"fixture","TEST"))
    file.read.assert_awaited_once_with(MAX_UPLOAD_BYTES+1)
    assert result.status_code==413
    upload.assert_not_awaited()


def test_single_file_is_selected_by_exact_basename_only(tmp_path, monkeypatch):
    upload = AsyncMock(return_value=SimpleNamespace(chunks=1, version=1, reviewStatus="PENDING_REVIEW"))
    monkeypatch.setattr(ingest_docs, "open_pool", AsyncMock())
    monkeypatch.setattr(ingest_docs, "close_pool", AsyncMock())
    monkeypatch.setattr(ingest_docs, "KnowledgeService", lambda: SimpleNamespace(upload_document=upload))
    for name in ("one.md", "one.txt", "two.md"):
        (tmp_path / name).write_text("fixture", encoding="utf8")
    args = ["--input-dir", str(tmp_path), "--tenant-id", "A"]
    assert ingest_docs.main(args) == 2
    for filename in ("../one.md", str(tmp_path / "one.md"), "missing.md"):
        assert ingest_docs.main(args + ["--file-name", filename]) == 2
    upload.assert_not_awaited()
    assert ingest_docs.main(args + ["--file-name", "one.md"]) == 0
    upload.assert_awaited_once()
    assert upload.await_args.kwargs["filename"] == "one.md"


def test_review_receipt_uses_committed_version_and_database_timestamp(monkeypatch):
    from datetime import datetime, timezone

    stamp = datetime(2026, 1, 1, tzinfo=timezone.utc)
    cur = SimpleNamespace(execute=AsyncMock(), rowcount=1, fetchone=AsyncMock(return_value={"reviewed_at": stamp}))
    @asynccontextmanager
    async def scope(value=None):
        yield value
    monkeypatch.setattr(ks, "connection", lambda: scope(SimpleNamespace(transaction=scope, cursor=lambda: scope(cur))))
    monkeypatch.setattr(ks, "init_knowledge_chunk_table", AsyncMock())
    args = dict(tenant_id="A", title="doc", status="APPROVED", reviewed_by="reviewer",
                version=2, content_sha256="a"*64)
    service = object.__new__(ks.KnowledgeService)
    data = asyncio.run(service.review_doc(**args))
    assert data.version == 2 and data.contentSha256 == "a"*64 and data.reviewedAt == stamp.isoformat()
    assert "RETURNING reviewed_at" in cur.execute.await_args.args[0]
    cur.rowcount = 0
    with pytest.raises(ks.KnowledgeServiceError):
        asyncio.run(service.review_doc(**args))
    assert cur.fetchone.await_count == 1


def test_delete_pins_identity_and_stale_copy_keeps_chunks(monkeypatch):
    from app.schemas.knowledge import KnowledgeDeleteRequest
    from pydantic import ValidationError
    with pytest.raises(ValidationError):
        KnowledgeDeleteRequest(tenantId="A",title="sample")
    cur=SimpleNamespace(execute=AsyncMock(),rowcount=0)
    @asynccontextmanager
    async def scope(value=None):
        yield value
    monkeypatch.setattr(ks,"connection",lambda:scope(SimpleNamespace(transaction=scope,cursor=lambda:scope(cur))))
    monkeypatch.setattr(ks,"init_knowledge_chunk_table",AsyncMock())
    service=object.__new__(ks.KnowledgeService)
    args=dict(tenant_id="A",title="sample",version=3,content_sha256="c"*64)
    with pytest.raises(ks.KnowledgeServiceError):
        asyncio.run(service.delete_doc(**args))
    assert cur.execute.await_args.args[0]==ks._DELETE_DOC_META_SQL
    assert all(x.args[0]!=ks._DELETE_DOC_SQL for x in cur.execute.await_args_list)
    assert cur.execute.await_args.args[1]["version"]==3
    assert cur.execute.await_args.args[1]["content_sha256"]=="c"*64
    cur.rowcount=1
    assert asyncio.run(service.delete_doc(**args)).deleted==1
    assert cur.execute.await_args.args[0]==ks._DELETE_DOC_SQL


def test_listing_is_one_snapshot_and_never_exposes_drafts_to_readers(monkeypatch):
    cur=SimpleNamespace(execute=AsyncMock(),fetchall=AsyncMock(return_value=[]))
    monkeypatch.setattr(ks,"connection",fake_connection(cur))
    monkeypatch.setattr(ks,"init_knowledge_chunk_table",AsyncMock())
    service=object.__new__(ks.KnowledgeService)
    assert asyncio.run(service.list_docs("A"))==[]
    cur.execute.assert_awaited_once()
    sql,params=cur.execute.await_args.args
    assert params["manage_local"] is False and params["manage_global"] is False
    assert "'APPROVED'" in sql and "contentSha256" in sql and "d.chunks" in sql
    cur.fetchall.side_effect=RuntimeError("missing registration")
    with pytest.raises(RuntimeError):
        asyncio.run(service.list_docs("A"))
    assert cur.execute.await_count==2


def test_recovery_requires_a_matching_original_before_reembedding(monkeypatch):
    from app.schemas.knowledge import KnowledgeRevision
    monkeypatch.setattr(ks,"init_knowledge_chunk_table",AsyncMock())
    service=object.__new__(ks.KnowledgeService)
    source=KnowledgeRevision(tenantId="A",title="sample",version=2,contentSha256="1"*64)
    with pytest.raises(ks.KnowledgeServiceError,match="原件"):
        asyncio.run(service.upload_document("A","sample.txt",b"different",restore_from=source))
    with pytest.raises(ks.KnowledgeServiceError,match="原件"):
        asyncio.run(service.upload_document("B","sample.txt",b"different",restore_from=source))


def test_preview_displays_dates_and_approval_refuses_expired_policy(monkeypatch):
    from datetime import datetime,timezone
    from contextlib import nullcontext
    cur=SimpleNamespace(execute=AsyncMock(),rowcount=1,fetchall=AsyncMock(return_value=[
        dict(chunk_text="demo",chunks=1,page_number=2,category="POLICY",
             valid_from="2001-01-01",valid_until="2002-01-01")]))
    monkeypatch.setattr(ks,"connection",fake_connection(cur))
    service=object.__new__(ks.KnowledgeService)
    args=dict(tenant_id="a",title="synthetic",version=1,content_sha256="d"*64)
    preview=asyncio.run(service.preview_doc(**args))
    assert preview.validFrom=="2001-01-01" and preview.validUntil=="2002-01-01"
    assert preview.category=="POLICY"
    cur.fetchone=AsyncMock(return_value=dict(reviewed_at=datetime.now(timezone.utc),category="POLICY",
        valid_from="2001-01-01",valid_until="2002-01-01",date_consistent=True))
    monkeypatch.setattr(ks,"connection",lambda:nullcontext(SimpleNamespace(transaction=nullcontext,cursor=lambda:nullcontext(cur))))
    monkeypatch.setattr(ks,"init_knowledge_chunk_table",AsyncMock())
    with pytest.raises(ks.KnowledgeServiceError):
        asyncio.run(service.review_doc(status="APPROVED",reviewed_by="review",**args))
    assert asyncio.run(service.review_doc(status="REJECTED",reviewed_by="review",**args)).reviewStatus=="REJECTED"


@pytest.mark.parametrize("column", [None, {"vector_dimension": 512}, {"vector_dimension": -1}])
def test_readiness_checks_vector_dimension_before_advertising_answers(monkeypatch, column):
    cursor = SimpleNamespace(execute=AsyncMock(), fetchone=AsyncMock(side_effect=[column, {"docs": 2}]))
    monkeypatch.setattr(health, "connection", fake_connection(cursor))
    monkeypatch.setattr(health, "ping", AsyncMock())
    monkeypatch.setattr(health, "settings", SimpleNamespace(embedding_dim=768, app_env="test", demo_mode=True))
    monkeypatch.setattr(health, "capabilities_payload", lambda settings: {
        "embedding": {"mode": "MOCK"}, "llm": {"mode": "MOCK"},
    })
    response = asyncio.run(health.readyz(request()))
    assert response.status_code == 503
    data = json.loads(response.body)["data"]
    assert data["answerReadiness"] == "unavailable" and data["knowledgeDocs"] is None
    sql = " ".join(str(args.args[0]) for args in cursor.execute.await_args_list)
    assert "pg_attribute" in sql and "vector_dimension" in sql and "pg_extension" in sql
    assert "COUNT(DISTINCT" not in sql
