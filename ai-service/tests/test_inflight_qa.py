"""Offline invariants for the serving retriever. Never open a real connection."""
import asyncio
from types import SimpleNamespace as Box
from unittest.mock import AsyncMock

import pytest

from app.rag import retriever
from app.schemas.qa import AgriQARequest
from app.services.qa_service import AgriQAService, RetrievalTrace


def fixture():
    source = retriever.KnowledgeRetriever(embedder=Box(), settings=Box())
    hit = dict(id=1, tenant_id="local", doc_title="fixture", category="GENERAL",
               chunk_text="合成资料", version=3, content_sha256="b" * 64,
               page_number=1, valid_from=None, valid_until=None, score=.9)
    source.search = AsyncMock(return_value=[hit])
    model = Box(available=True, achat=AsyncMock(return_value="合成资料[依据1]"))
    service = AgriQAService(retriever=source, llm=model, settings=Box(rag_hybrid_enabled=False))
    return service, hit, model


@pytest.mark.parametrize("bad", [None, 0, True, "1", 2**63])
def test_missing_or_unusable_ids_never_skip_the_guard(monkeypatch, bad):
    service, hit, model = fixture()
    hit["id"] = bad
    def fail():
        pytest.fail("invalid IDs must be rejected before SQL")
    monkeypatch.setattr(retriever, "connection", fail)
    trace = RetrievalTrace()
    result = asyncio.run(service.answer_question(AgriQARequest(question="合成问题"), tenant_id="local", trace=trace))
    assert result.mode == "refused" and not result.citations
    assert trace.blocked_invalid == 1
    model.achat.assert_not_awaited()


@pytest.mark.parametrize("counts,calls", [([1], 0), ([0, 1], 1)])
def test_explicit_production_retriever_always_rechecks_at_the_right_boundary(counts, calls):
    service, hit, model = fixture()
    check = service.retriever.invalidated_count = AsyncMock(side_effect=counts)
    trace = RetrievalTrace()
    result = asyncio.run(service.answer_question(AgriQARequest(question="合成问题"), tenant_id="local", trace=trace))
    assert result.mode == "refused" and not result.citations and "合成资料" not in result.answer
    assert trace.blocked_invalid == 1 and trace.blocked_scope == 0
    assert check.await_count == len(counts) and model.achat.await_count == calls
    assert all(call.args == ([hit], "local") for call in check.await_args_list)


@pytest.mark.parametrize("invalid", [None, -1, 2, False, "0"])
def test_invalid_check_result_cannot_authorize_output(invalid):
    service, _, model = fixture()
    service.retriever.invalidated_count = AsyncMock(return_value=invalid)
    with pytest.raises(RuntimeError, match="invalid evidence check"):
        asyncio.run(service.answer_question(AgriQARequest(question="合成问题"), tenant_id="local"))
    model.achat.assert_not_awaited()


def test_duplicate_chunk_ids_fail_closed_without_reranking():
    service, hit, model = fixture()
    service.retriever.search.return_value = [hit, dict(hit)]
    result = asyncio.run(service.answer_question(AgriQARequest(question="合成问题"), tenant_id="local"))
    assert result.mode == "refused" and not result.citations
    model.achat.assert_not_awaited()
