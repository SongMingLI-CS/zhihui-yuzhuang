"""V14/V16 deterministic withdrawal race on a new, disposable PostgreSQL cluster.

Run with two autocommit dict-row connections. No external models or vector stand-ins.
"""
from __future__ import annotations

import asyncio
import json
from contextlib import asynccontextmanager
from types import SimpleNamespace as Box
from unittest.mock import AsyncMock, patch

from psycopg.types.json import Jsonb
from starlette.requests import Request

from app.api import qa
from app.db.schema_sql import CREATE_KNOWLEDGE_DOC_TABLE_SQL, chunk_table_sql
from app.rag import keyword_retriever, retriever
from app.schemas.qa import AgriQARequest
from app.services import knowledge_service, qa_service


async def verify_inflight(reader, writer):
    for conn in (reader, writer):
        if (conn.info.host != "127.0.0.1" or conn.info.dbname != "fixture_v14flight"
                or not conn.autocommit or conn.info.user != "fixture_owner"):
            raise RuntimeError("requires fresh loopback fixture_v14flight")
    if reader.info.port != writer.info.port or reader.info.backend_pid == writer.info.backend_pid:
        raise RuntimeError("two independent connections required")
    await writer.execute("CREATE SCHEMA flight_fixture")
    for conn in (reader, writer):
        await conn.execute("SET search_path = flight_fixture, pg_catalog")
    await writer.execute(CREATE_KNOWLEDGE_DOC_TABLE_SQL)
    await writer.execute("\n".join(line for line in chunk_table_sql(3).splitlines() if "embedding" not in line))
    checks = []
    digest = "c" * 64
    token = "flightfixture"
    title = "synthetic-doc"
    text = token + " 独立样本"
    model_answer = text + "[依据1]"
    service = knowledge_service.KnowledgeService(embedder=Box(), splitter=Box())

    @asynccontextmanager
    async def read_pool():
        yield reader

    @asynccontextmanager
    async def write_pool():
        yield writer

    async def seed(tenant):
        await writer.execute("""
            INSERT INTO t_knowledge_doc
            (tenant_id, doc_title, source_file, content_sha256, chunks, review_status)
            VALUES (%s,%s,'fixture.txt',%s,1,'APPROVED')
        """, (tenant, title, digest))
        meta = dict(tenantId=tenant, docTitle=title, category="GENERAL", version=1, contentSha256=digest)
        await writer.execute("""
            INSERT INTO t_knowledge_chunk (tenant_id, doc_title, chunk_text, metadata)
            VALUES (%s,%s,%s,%s)
        """, (tenant, title, text, Jsonb(meta)))

    async def change(action):
        if action == "keep":
            return
        if action in {"alpha", "beta", "global"}:
            receipt = await service.review_doc(action, title, "REJECTED", "fixture-review", 1, digest)
            assert receipt.reviewStatus == "REJECTED"
        elif action == "replace":
            async with writer.transaction():
                await writer.execute("""
                    UPDATE t_knowledge_doc SET version=2, content_sha256=%s WHERE tenant_id='alpha'
                """, ("d" * 64,))
                await writer.execute("DELETE FROM t_knowledge_chunk WHERE tenant_id='alpha'")
                await writer.execute("""
                    INSERT INTO t_knowledge_chunk (tenant_id,doc_title,chunk_text,metadata)
                    VALUES ('alpha',%s,%s,%s)
                """, (title, text, Jsonb(dict(version=2, contentSha256="d" * 64))))
        elif action == "revision":
            async with writer.transaction():
                await writer.execute("UPDATE t_knowledge_doc SET version=2 WHERE tenant_id='alpha'")
                await writer.execute("""
                    UPDATE t_knowledge_chunk SET metadata=metadata || '{"version":2}' WHERE tenant_id='alpha'
                """)
        elif action == "body":
            await writer.execute("UPDATE t_knowledge_chunk SET chunk_text='changed' WHERE tenant_id='alpha'")
        elif action == "page":
            await writer.execute("UPDATE t_knowledge_chunk SET page_number=3 WHERE tenant_id='alpha'")
        elif action in {"expire", "window"}:
            await writer.execute("""
                UPDATE t_knowledge_chunk SET metadata=metadata || %s WHERE tenant_id='alpha'
            """, (Jsonb(dict(validFrom="2000-01-01", validUntil="2000-01-02" if action=="expire" else "2099-01-01")),))
        elif action == "error":
            await writer.execute("ALTER TABLE t_knowledge_doc RENAME TO unavailable_doc")
        else:
            raise AssertionError("unknown action")

    # The first branch is a second *keyword* query. Production RRF and service
    # run normally, and the production recheck is not patched or simulated.
    async def keyword_branch(self, **kwargs):
        return await self.keyword_retriever.search(**kwargs)

    original_merge = retriever.KnowledgeRetriever.search_hybrid
    async def scenario(name, action, expected, *, pause_at="model", chat_mode="valid", public=False, both=False):
        await writer.execute("TRUNCATE t_knowledge_doc, t_knowledge_chunk")
        if not public:
            await seed("alpha")
        if public or both:
            await seed("global")
        await seed("beta")
        barrier, release = asyncio.Event(), asyncio.Event()
        entered = []

        async def pause():
            barrier.set()
            await release.wait()

        async def merged(self, **kwargs):
            hits = await original_merge(self, **kwargs)
            assert len(hits) == (2 if both else 1)
            if pause_at == "search":
                await pause()
            return hits

        async def provider(**kwargs):
            assert text in kwargs["messages"][1]["content"]
            entered.append(True)
            if pause_at == "model":
                await pause()
            if chat_mode == "error":
                raise TimeoutError("synthetic-only")
            return model_answer if chat_mode == "valid" else "unsupported"

        request = Request({"type": "http", "method": "POST", "path": "/ai/v1/qa/ask", "headers": []})
        request.state.request_id = "inflight"
        llm = Box(available=chat_mode != "off", achat=provider)
        principal = None if public else Box(tenant_id="alpha")
        with (
            patch.object(qa, "_service", None),
            patch.object(qa, "optional_principal", AsyncMock(return_value=principal)),
            patch.object(qa.anonymous_qa_limiter, "allow", return_value=(True, 1)),
            patch.object(qa_service, "build_deepseek_chat", return_value=llm),
            patch.object(retriever, "build_embedder", return_value=Box()),
            patch.object(retriever.KnowledgeRetriever, "search", keyword_branch),
            patch.object(retriever.KnowledgeRetriever, "search_hybrid", merged),
        ):
            task = asyncio.create_task(qa.qa_ask(AgriQARequest(question=token), request))
            try:
                await asyncio.wait_for(barrier.wait(), 4)
                assert reader.info.transaction_status.name == "IDLE"
                await change(action)
                assert writer.info.transaction_status.name == "IDLE"
            finally:
                release.set()
                response = await asyncio.wait_for(task, 4)
                if action == "error":
                    await writer.execute("ALTER TABLE unavailable_doc RENAME TO t_knowledge_doc")
        body = json.loads(response.body)
        data = body.get("data") or {}
        count = len(data.get("citations", []))
        if expected == "error":
            valid = (response.status_code == 500 and body.get("code") == "A5001"
                     and body.get("data") is None and body.get("requestId") == "inflight")
        else:
            valid = (response.status_code == 200 and data.get("mode") == expected
                     and count == (0 if expected == "refused" else 1))
            if expected == "generated":
                valid &= data.get("answer") == model_answer
        if expected in {"refused", "error"}:
            valid &= token not in response.body.decode() and title not in response.body.decode()
        expected_calls = int(chat_mode != "off" and (pause_at == "model" or expected == "generated"))
        valid &= len(entered) == expected_calls
        checks.append({"name":name, "passed":bool(valid), "mode":data.get("mode"), "http":response.status_code,
                       "citations":count, "modelCalls":len(entered)})

    with (
        patch.object(keyword_retriever, "connection", read_pool),
        patch.object(retriever, "connection", read_pool),
        patch.object(knowledge_service, "connection", write_pool),
    ):
        await scenario("unchanged", "keep", "generated")
        await scenario("other-tenant", "beta", "generated")
        await scenario("withdraw", "alpha", "refused")
        await scenario("withdraw-public", "global", "refused", public=True)
        await scenario("withdraw-secondary", "global", "refused", both=True)
        for action in ("replace", "revision", "body", "page", "expire", "window"):
            await scenario(action, action, "refused")
        await scenario("model-unavailable", "keep", "evidence_only", pause_at="search", chat_mode="off")
        await scenario("withdraw-no-model", "alpha", "refused", pause_at="search", chat_mode="off")
        await scenario("withdraw-before-provider", "alpha", "refused", pause_at="search")
        await scenario("withdraw-provider-timeout", "alpha", "refused", chat_mode="error")
        await scenario("withdraw-invalid-answer", "alpha", "refused", chat_mode="invalid")
        await scenario("valid-provider-timeout", "keep", "evidence_only", chat_mode="error")
        await scenario("check-unavailable", "error", "error")
        await scenario("check-unavailable-before-model", "error", "error", pause_at="search")
        await scenario("check-unavailable-no-model", "error", "error", pause_at="search", chat_mode="off")
        await scenario("recovered", "keep", "generated")
    return checks
