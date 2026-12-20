"""No live database, model, filesystem dataset or credentials."""
import asyncio
import json
import logging
import sqlite3
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from starlette.requests import Request

from app.api import qa, health
from app.eval.rag_eval import CaseResult, EvalCase, build_results, evaluate
from app.rag import keyword_retriever, retriever
from app.schemas.base import ApiResponse
from app.schemas.qa import AgriQARequest
from app.services.qa_service import AgriQAService, DEGRADE_ANSWER, FALLBACK_ANSWER


def request():
    r = Request({"type": "http", "method": "POST", "path": "/", "headers": []})
    r.state.request_id = "req-local-1"
    return r


def test_envelope_preserves_request_id():
    assert ApiResponse.ok(request_id="req-local-1").requestId == "req-local-1"
    assert ApiResponse.fail("X", "test", request_id="req-local-2").requestId == "req-local-2"
    assert ApiResponse.ok().requestId


def test_failure_has_no_payload_or_low_level_detail(monkeypatch, caplog):
    caplog.set_level(logging.INFO)
    detail = "synthetic-internal-error"
    q = "synthetic-private-prompt"
    monkeypatch.setattr(qa, "optional_principal", AsyncMock(return_value=SimpleNamespace(tenant_id="test")))
    service = SimpleNamespace(answer_question=AsyncMock(side_effect=RuntimeError(detail)))
    monkeypatch.setattr(qa, "_get_service", lambda:service)
    monkeypatch.setattr(health, "ping", AsyncMock(side_effect=RuntimeError(detail)))
    for call in [health.healthz(request()), qa.qa_ask(AgriQARequest(question=q),request())]:
        response = asyncio.run(call)
        assert response.status_code >= 500
        body = response.body.decode()
        assert detail not in body + caplog.text
        assert q not in body + caplog.text
        assert json.loads(body)["requestId"] == "req-local-1"


def test_both_queries_enforce_visibility_on_actual_rows(monkeypatch):
    """Execute the common WHERE clause with SQLite JSON. No pgvector performance claim."""
    import re
    from datetime import date
    from app.services.qa_service import _business_today

    def valid_window(category, start, end):
        if start is None and end is None:
            return category != "POLICY"
        try:
            lower, upper = date.fromisoformat(start), date.fromisoformat(end)
            return (lower.isoformat() == start and upper.isoformat() == end
                    and lower <= _business_today() <= upper)
        except (TypeError, ValueError):
            return False

    db = sqlite3.connect(":memory:")
    db.create_function("regexp", 2, lambda pattern, value: bool(re.fullmatch(pattern, value)))
    db.create_function("valid_window", 3, valid_window)
    db.executescript("""
        CREATE TABLE t_knowledge_doc(tenant_id text, doc_title text, version integer,
            content_sha256 text, review_status text, category text DEFAULT 'GENERAL');
        CREATE TABLE t_knowledge_chunk(id integer, tenant_id text, doc_title text, metadata text,
            category text DEFAULT 'GENERAL');
    """)
    cases = [
        ("a","ok","APPROVED",1,"x"),("global","public","APPROVED",1,"x"),
        ("b","ok","APPROVED",1,"x"),("a","pending","PENDING_REVIEW",1,"x"),
        ("a","denied","REJECTED",1,"x"),("global","old","APPROVED",2,"x"),
        ("a","mismatch","APPROVED",1,"y"),("a","legacy","APPROVED",0,"x"),
        ("a","none",None,1,"x"),("global","withdrawn","REJECTED",1,"x"),
    ]
    for i, (tenant,title,status,version,digest) in enumerate(cases):
        if status:
            db.execute("INSERT INTO t_knowledge_doc(tenant_id,doc_title,version,content_sha256,review_status) "
                       "VALUES (?,?,?,?,?)",(tenant,title,1,"a"*64,status))
        meta={"version":version,"contentSha256":("a" if digest=="x" else "b")*64} if version else {}
        db.execute("INSERT INTO t_knowledge_chunk(id,tenant_id,doc_title,metadata) VALUES (?,?,?,?)",
                   (i,tenant,title,json.dumps(meta)))

    sqls=[]
    class Cursor:
        async def execute(self,sql,params):
            sqls.append(sql)
        async def fetchall(self):
            return []
    @asynccontextmanager
    async def cursor():
        yield Cursor()
    @asynccontextmanager
    async def conn():
        yield SimpleNamespace(cursor=cursor)
    monkeypatch.setattr(retriever,"connection",conn)
    monkeypatch.setattr(keyword_retriever,"connection",conn)
    agent=retriever.KnowledgeRetriever(embedder=SimpleNamespace(embed_texts=lambda xs:[[0]]))
    asyncio.run(agent.search_hybrid("合成样本",tenant_id="a"))
    assert len(sqls)==2
    from app.rag.visibility import VISIBLE_CHUNK, VALID_WINDOW
    for sql in sqls:
        assert VISIBLE_CHUNK in sql
        assert sql.index(VISIBLE_CHUNK) < sql.index("LIMIT")
    predicate=VISIBLE_CHUNK.replace("%(tenant_id)s",":tenant_id").replace("d.version::text","CAST(d.version AS text)")
    # PostgreSQL calendar expressions are executed directly in isolated_visibility_postgres.py.
    predicate=predicate.replace(VALID_WINDOW,
        "valid_window(c.category,c.metadata->>'validFrom',c.metadata->>'validUntil')")
    predicate=predicate.replace("d.content_sha256 ~ ", "d.content_sha256 REGEXP ")
    # SQLite ->> returns a numeric scalar for JSON numbers. PostgreSQL ->> is text.
    predicate=predicate.replace("c.metadata->>'version'","CAST(c.metadata->>'version' AS text)")
    for tenant,expected in [("a",[0,1]),("global",[1]),("b",[1,2])]:
        actual=db.execute("SELECT c.id FROM t_knowledge_chunk c WHERE "+predicate+" ORDER BY c.id",{"tenant_id":tenant})
        assert [r[0] for r in actual]==expected
    db.execute("UPDATE t_knowledge_doc SET review_status='REJECTED'")
    assert not db.execute("SELECT c.id FROM t_knowledge_chunk c WHERE "+predicate,{"tenant_id":"a"}).fetchall()
    db.close()


def answer(text, hits):
    llm=SimpleNamespace(available=True,achat=AsyncMock(return_value=text))
    model=SimpleNamespace(search_hybrid=AsyncMock(return_value=hits))
    response=asyncio.run(AgriQAService(retriever=model,llm=llm,
        settings=SimpleNamespace(rag_hybrid_enabled=True)).answer_question(
            AgriQARequest(question="合成样本"),tenant_id="a"))
    return response,llm


def hit(tenant="a"):
    return dict(tenant_id=tenant,doc_title="sample",page_number=1,chunk_text="合成结论",score=.8,
                version=2,content_sha256="a"*64)


@pytest.mark.parametrize("text",["没有引用","错误[依据2]","[依据0]","[依据1]还有[依据X]","[依据01]"," "])
def test_missing_or_invalid_citation_degrades(text):
    result,_=answer(text,[hit()])
    assert result.answer==DEGRADE_ANSWER and result.citations
    assert result.mode=="evidence_only"


def test_valid_reference_and_no_context():
    result,_=answer("合成结论[依据1]",[hit()])
    assert result.mode=="generated" and result.answer=="合成结论[依据1]"
    cite=result.citations[0]
    assert cite.version==2 and cite.tenantId=="a"
    result,llm=answer("不应展示",[hit("b")])
    assert result.mode=="refused" and result.answer==FALLBACK_ANSWER and not result.citations
    llm.achat.assert_not_called()


def test_no_hits_leave_no_question_in_logs(caplog):
    caplog.set_level(logging.INFO)
    result,llm=answer("不应展示",[])
    assert "合成样本" not in caplog.text
    llm.achat.assert_not_called()
    assert result.mode=="refused"


def test_eval_incomplete_sets_and_ambiguous_cases_cannot_pass():
    pos=EvalCase("same",["doc"],tenant_id="a")
    neg=EvalCase("same",expect_answer=False,tenant_id="b")
    a=CaseResult(pos,["doc"],True,False)
    b=CaseResult(neg,[],False,True)
    for group in ([],[a],[b],[a,a,b],[CaseResult(EvalCase("q"),["doc"],True,False),b]):
        assert evaluate(group)["passed"] is False
    assert evaluate([])["metrics"]["recallAt5"] is None
    assert evaluate([a,b])["passed"] is True
    with pytest.raises(ValueError):
        evaluate([a,b],k=0)
    result=build_results([pos,neg],{("a","same"):{"docTitles":["doc"],"hasCitations":True,"refused":False},
                                   ("b","same"):{"docTitles":[],"hasCitations":False,"refused":True}})
    assert result==[a,b]
    with pytest.raises(ValueError):
        build_results([pos,neg],{"same":{"docTitles":["doc"]}})
    with pytest.raises(ValueError):
        build_results([pos],{})


def test_rare_leak_is_not_rounded_away():
    rows=[CaseResult(EvalCase(str(i),["doc"]),["doc"],True,False) for i in range(20001)]
    rows.append(CaseResult(EvalCase("neg",expect_answer=False),[],False,True,["other"]))
    assert evaluate(rows)["passed"] is False


def test_rejected_candidates_are_counted_separately_from_disclosed_citations():
    from app.services.qa_service import RetrievalTrace
    trace = RetrievalTrace()
    rows = [hit("other"), hit("a"), dict(hit(), version=0), dict(hit(),score=float("nan")), None]
    service = AgriQAService(
        retriever=SimpleNamespace(search_hybrid=AsyncMock(return_value=rows)),
        llm=SimpleNamespace(available=False),
        settings=SimpleNamespace(rag_hybrid_enabled=True),
    )
    result = asyncio.run(service.answer_question(AgriQARequest(question="合成"), tenant_id="a", trace=trace))
    assert len(result.citations) == 1 and result.citations[0].tenantId == "a"
    assert (trace.blocked_scope, trace.blocked_invalid) == (1, 3)
    assert "blocked" not in result.model_dump_json() and "other" not in result.model_dump_json()
    pos = EvalCase("yes", ["sample"], True, "a")
    neg = EvalCase("no", [], False, "a")
    fetched = {
        pos.identity: {"docTitles":["sample"], "hasCitations":True, "refused":False,
                       "blockedScope":1, "blockedInvalid":3},
        neg.identity: {"docTitles":[], "hasCitations":False, "refused":True},
    }
    report = evaluate(build_results([pos,neg], fetched))
    assert report["metrics"]["crossTenantLeakRate"] == 0
    assert report["metrics"]["blockedScopeCandidates"] == 1
    assert report["metrics"]["blockedInvalidCandidates"] == 3
    assert report["passed"] is False
    for bad in (-1, "1", True):
        fetched[pos.identity]["blockedScope"] = bad
        with pytest.raises(ValueError):
            build_results([pos,neg], fetched)


def test_online_process_does_not_create_tables_in_production(monkeypatch):
    from app import main
    from app.db import init_tables, marketing_tables, session

    connect = AsyncMock(side_effect=AssertionError("runtime DDL"))
    monkeypatch.setattr(init_tables.psycopg.AsyncConnection, "connect", connect)

    monkeypatch.setattr(main, "settings", SimpleNamespace(is_production=True))
    monkeypatch.setattr(main, "open_pool", AsyncMock())
    monkeypatch.setattr(main, "close_pool", AsyncMock())
    monkeypatch.setattr(main, "init_knowledge_chunk_table", AsyncMock())
    for module in [init_tables, marketing_tables, session]:
        monkeypatch.setattr(module, "settings", main.settings)

    async def exercise():
        async with main.lifespan(main.app):
            main.init_knowledge_chunk_table.assert_not_awaited()
        await session._ensure_pgvector_extension()
        await init_tables.init_knowledge_chunk_table()
        await marketing_tables.init_marketing_task_table()

    asyncio.run(exercise())
    main.close_pool.assert_awaited_once()
    connect.assert_not_awaited()


def test_schema_print_matches_runtime_without_database(monkeypatch):
    from app.db import init_tables, marketing_tables
    from scripts.print_schema import render
    def blocked(*args, **kwargs):
        pytest.fail("DDL rendering must not connect to a database")
    monkeypatch.setattr(init_tables.psycopg, "connect", blocked)
    sql = render(init_tables.EMBEDDING_DIM)
    assert sql.startswith("BEGIN;") and sql.endswith("COMMIT;")
    assert sql.count("CREATE TABLE IF NOT EXISTS") == 5
    for statement in (init_tables.CREATE_KNOWLEDGE_CHUNK_TABLE_SQL, init_tables.CREATE_KNOWLEDGE_CHUNK_INDEX_SQL,
                      init_tables.CREATE_KNOWLEDGE_DOC_TABLE_SQL, init_tables.CREATE_KNOWLEDGE_DOC_VERSION_TABLE_SQL,
                      init_tables.CREATE_KNOWLEDGE_DOC_INDEX_SQL, marketing_tables.CREATE_MARKETING_TASK_TABLE_SQL,
                      marketing_tables.CREATE_MARKETING_TASK_INDEX_SQL, *marketing_tables.MARKETING_UPGRADE_SQL):
        assert statement.strip() in sql
    assert "vector(384)" in render(384)
    assert "CREATE EXTENSION" not in sql and "DROP " not in sql
    for dimension in (True, 0, -1, 2001, "384"):
        with pytest.raises(ValueError):
            render(dimension)


def test_only_full_source_sentences_can_be_shown_as_generated():
    evidence=dict(hit(),chunk_text="不可过早移栽。先观察土壤。")
    for unsupported in ("可过早移栽[依据1]","直接移栽。先观察土壤[依据1]",
                        "先观察土壤[依据1][依据1]","先观察土壤[依据1]。自行补水",
                        "先观察土壤[依据1]。不可过早移栽[依据1]。"):
        result,_=answer(unsupported,[evidence])
        assert result.mode=="evidence_only" and result.answer==DEGRADE_ANSWER
    ok,_=answer("先观察土壤[依据1]。",[evidence])
    assert ok.mode=="generated"
    assert ok.citations[0].contentSha256=="a"*64


def test_high_risk_or_unverifiable_policy_never_reaches_model():
    from datetime import date,timedelta
    from app.services.qa_service import _business_today
    today=_business_today()
    stale=dict(hit(),category="POLICY",valid_from="2020-01-01",valid_until=str(today-timedelta(days=1)))
    for bad in ([dict(hit(),chunk_text="农药用量以说明为准")],[dict(hit(),category="POLICY")],
                [stale],[dict(stale,valid_until="invalid")],
                [dict(stale,valid_until=str(today),valid_from=str(today+timedelta(days=1)))],
                [hit(),dict(hit(),content_sha256="b"*64)]):
        result,model=answer("合成[依据1]",bad)
        assert result.mode=="refused" and result.citations==[]
        model.achat.assert_not_awaited()
    valid=dict(stale,chunk_text="资料内容",valid_from=str(today),valid_until=str(today))
    result,_=answer("资料内容[依据1]",[valid])
    assert result.mode=="generated"
    assert result.citations[0].validUntil==str(today)
    search=AsyncMock()
    service=AgriQAService(retriever=SimpleNamespace(search_hybrid=search),
        llm=SimpleNamespace(available=False),settings=SimpleNamespace(rag_hybrid_enabled=True))
    result=asyncio.run(service.answer_question(AgriQARequest(question="每亩农药怎么配比")))
    assert result.mode=="refused"
    search.assert_not_awaited()


def test_release_evaluation_pins_effective_k_domain_version_digest_and_id():
    from app.eval.rag_eval import evaluate_release
    doc=dict(tenantId="a",docTitle="same",version=2,contentSha256="a"*64)
    cases=[EvalCase.from_dict(dict(caseId="yes",tenantId="a",query="sample",expectedSources=[doc])),
           EvalCase.from_dict(dict(caseId="no",tenantId="b",query="sample",expectAnswer=False))]
    good={("a","sample"):dict(caseId="yes",k=2,sources=[doc],mode="generated",blockedScope=0,blockedInvalid=0),
          ("b","sample"):dict(caseId="no",k=2,sources=[],mode="refused",blockedScope=0,blockedInvalid=0)}
    run=lambda f:evaluate_release(cases,f,k=2)
    report=run(good)
    assert report["passed"] and report["metrics"]["recallAt2"]==1
    assert len(report["rows"])==2 and "sample" not in json.dumps(report)
    for bad in (dict(k=1),dict(caseId="no"),dict(mode="evidence_only"),dict(blockedScope=1),
                dict(sources=[dict(doc,tenantId="global")]),dict(sources=[dict(doc,version=1)]),
                dict(sources=[dict(doc,contentSha256="b"*64)]),dict(sources=[dict(doc,tenantId="c")])):
        altered={**good,("a","sample"):{**good[("a","sample")],**bad}}
        assert run(altered)["passed"] is False
    assert not run({})["passed"]
    assert not evaluate_release([cases[0],cases[0]],good,k=2)["passed"]
    assert not evaluate_release([EvalCase("sample",["same"],tenant_id="a"),cases[1]],good,k=2)["passed"]
    assert not evaluate_release([],{},k=2)["passed"]
