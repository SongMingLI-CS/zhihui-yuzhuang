"""V14: run only with a fresh synthetic fixture_v14 connection, never the app pool.

Uses the installed PostgreSQL engine, temporary tables and live keyword SQL.
The vector column is omitted. No vector operation or model is emulated.
"""
from contextlib import asynccontextmanager
from datetime import timedelta
from types import SimpleNamespace as Box
from unittest.mock import AsyncMock, patch

import psycopg
from psycopg.types.json import Jsonb

from app.db.schema_sql import CREATE_KNOWLEDGE_DOC_TABLE_SQL, chunk_table_sql
from app.rag import keyword_retriever
from app.rag.retriever import reciprocal_rank_fusion
from app.schemas.qa import AgriQARequest
from app.services import knowledge_service
from app.services.qa_service import AgriQAService, _business_today


async def verify_visibility(conn):
    if (conn.info.host != "127.0.0.1" or conn.info.dbname != "fixture_v14"
            or not conn.autocommit or conn.info.user != "fixture_owner"):
        raise RuntimeError("disposable local lab required")
    await conn.execute("SET search_path = pg_temp, pg_catalog")
    await conn.execute("SET TIME ZONE 'Pacific/Honolulu'")
    await conn.execute(CREATE_KNOWLEDGE_DOC_TABLE_SQL.replace("CREATE TABLE IF NOT EXISTS", "CREATE TEMP TABLE"))
    chunks = chunk_table_sql(3).replace("CREATE TABLE IF NOT EXISTS", "CREATE TEMP TABLE")
    await conn.execute("\n".join(line for line in chunks.splitlines() if "embedding" not in line))

    checks = []

    def check(name, ok, **measures):
        checks.append(dict(name=name, passed=bool(ok), **measures))

    today = _business_today()
    yesterday = str(today - timedelta(days=1))
    tomorrow = str(today + timedelta(days=1))
    digest = "a" * 64

    async def insert(title, text, tenant="alpha", status="APPROVED", *, category="GENERAL",
                     changes=None, skip_metadata=False, doc_category=None, version=1, sha=digest):
        if status:
            await conn.execute("""
                INSERT INTO t_knowledge_doc
                (tenant_id, doc_title, version, source_file, content_sha256, category, review_status, chunks)
                VALUES (%s,%s,%s,'fixture.txt',%s,%s,%s,1)
            """, (tenant, title, version, sha, doc_category or category, status))
        meta = dict(tenantId=tenant, docTitle=title, version=version, contentSha256=sha,
                    category=category, validFrom=None, validUntil=None)
        meta.update(changes or {})
        await conn.execute("""
            INSERT INTO t_knowledge_chunk (tenant_id, doc_title, category, chunk_text, metadata)
            VALUES (%s,%s,%s,%s,%s)
        """, (tenant, title, category, text, Jsonb({} if skip_metadata else meta)))

    @asynccontextmanager
    async def pool():
        yield conn

    keyword = keyword_retriever.KeywordRetriever(settings=Box())
    llm = Box(available=False, achat=AsyncMock())

    async def query(text, tenant="alpha", top=10, category="GENERAL"):
        return await keyword.search(query_text=text, tenant_id=tenant, category=category, top_k=top)

    async def answer(text, tenant="alpha", top=3, category="GENERAL", merged=False):
        async def combine(**kwargs):
            first = await keyword.search(**kwargs)
            second = await keyword.search(**kwargs)
            return reciprocal_rank_fusion([first, second])[:top]

        source = Box(search_hybrid=combine) if merged else keyword
        qa = AgriQAService(retriever=source, settings=Box(rag_hybrid_enabled=merged), llm=llm, top_k=top)
        return await qa.answer_question(AgriQARequest(question=text, category=category), tenant_id=tenant)

    with patch.object(keyword_retriever, "connection", pool), patch.object(knowledge_service, "connection", pool):
        for domain in ("alpha", "beta", "global"):
            await insert("same-title", "scopefixture", tenant=domain)
        for state in ("PENDING_REVIEW", "REJECTED", "WITHDRAWN", None):
            await insert("state-" + str(state), "scopefixture", status=state)
        await insert("wrong-version", "scopefixture", changes={"version": 2})
        await insert("wrong-digest", "scopefixture", changes={"contentSha256": "b" * 64})
        await insert("absent-meta", "scopefixture", skip_metadata=True)
        await insert("bad-version", "scopefixture", changes={"version": "invalid"})
        for tenant in ("alpha", "beta", "global", "other"):
            expected = {"global", tenant} if tenant in {"alpha", "beta"} else {"global"}
            rows = await query("scopefixture", tenant)
            check("scope-" + tenant, len(rows) == len(expected) and {r["tenant_id"] for r in rows} == expected
                  and all(r["doc_title"] == "same-title" for r in rows), rows=len(rows))
            result = await answer("scopefixture", tenant, merged=True)
            check("rrf-" + tenant, result.mode == "evidence_only" and len(result.citations) == len(expected)
                  and {c.tenantId for c in result.citations} == expected, count=len(result.citations))

        service = knowledge_service.KnowledgeService(embedder=Box(), splitter=Box())
        for domain in ("alpha", "global"):
            receipt = await service.review_doc(domain, "same-title", "REJECTED", "reviewer", 1, digest)
            result = await answer("scopefixture", merged=True)
            expected = ["global"] if domain == "alpha" else []
            check("withdraw-" + domain, receipt.reviewStatus == "REJECTED"
                  and [c.tenantId for c in result.citations] == expected
                  and result.mode == ("evidence_only" if expected else "refused"), remaining=len(result.citations))
        check("other-domain-survives", [r["tenant_id"] for r in await query("scopefixture", "beta")] == ["beta"])

        async with conn.transaction():
            for i in range(52):
                await insert(f"stale-{i}", "periodfixture", category="POLICY",
                             changes={"validFrom": "2000-01-01", "validUntil": yesterday})
            await insert("current", "periodfixture", category="POLICY",
                         changes={"validFrom": str(today), "validUntil": str(today)})
        rows = await query("periodfixture", top=1, category="POLICY")
        check("expiry-before-limit", [r["doc_title"] for r in rows] == ["current"],
              expiredReturned=sum(r["doc_title"].startswith("stale-") for r in rows))
        result = await answer("periodfixture", top=1, category="POLICY", merged=True)
        check("current-policy-evidence", result.mode == "evidence_only"
              and [c.docTitle for c in result.citations] == ["current"], mode=result.mode)

        edges = [
            ("not-yet", "GENERAL", tomorrow, "2099-12-31", False),
            ("partial", "GENERAL", None, tomorrow, False),
            ("undated-policy", "POLICY", None, None, False),
            ("undated-general", "GENERAL", None, None, True),
            ("invalid-day", "GENERAL", "2001-02-29", tomorrow, False),
            ("valid-leap", "GENERAL", "2000-02-29", tomorrow, True),
            ("invalid-year", "GENERAL", "0000-01-01", tomorrow, False),
            ("invalid-month", "GENERAL", "2000-13-01", tomorrow, False),
            ("invalid-end", "GENERAL", yesterday, "2099-04-31", False),
            ("non-text", "GENERAL", {"broken": 1}, tomorrow, False),
            ("compact-date", "GENERAL", "20001001", tomorrow, False),
        ]
        for index, (label, category, start, end, expected) in enumerate(edges):
            text = f"datefixture{index}x"
            await insert(label, text, category=category, changes={"validFrom": start, "validUntil": end})
            rows = await query(text)
            check("date-" + label, len(rows) == int(expected), rows=len(rows))

        invalid = [
            ("metadata-domain", dict(changes={"tenantId": "beta"})),
            ("metadata-title", dict(changes={"docTitle": "another"})),
            ("metadata-category", dict(changes={"category": "POLICY"})),
            ("registration-category", dict(doc_category="POLICY")),
            ("nonpositive-version", dict(version=0)),
            ("nonhex-digest", dict(sha="z" * 64)),
        ]
        for index, (label, options) in enumerate(invalid):
            text = f"conflictfixture{index}x"
            await insert(label, text, **options)
            rows = await query(text)
            result = await answer(text)
            check(label, not rows and result.mode == "refused" and not result.citations,
                  rows=len(rows), citations=len(result.citations))

        await conn.execute("ALTER TABLE pg_temp.t_knowledge_doc RENAME TO hidden_registration")
        try:
            await query("periodfixture")
        except psycopg.errors.UndefinedTable:
            check("no-registration-table", True)
        else:
            check("no-registration-table", False)
        check("no-model", llm.achat.await_count == 0, attempts=llm.achat.await_count)
    return checks
