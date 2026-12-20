"""ASGI 离线问答。只使用合成命中，不读取原文、调用外部服务或修改知识库。"""
from __future__ import annotations

import asyncio
import secrets
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from httpx import ASGITransport, AsyncClient

from app.api import qa
from app.auth import AuthError, ROLE_COOPERATIVE, create_token
from app.main import app
from app.schemas.qa import AgriQAResponse
from app.services.qa_service import AgriQAService, FALLBACK_ANSWER


def _hit(tenant="global"):
    return dict(tenant_id=tenant, version=3, doc_title="示例指南", chunk_text="样本-" + tenant,
                page_number=2, content_sha256="c" * 64, score=0.83)


async def _exercise():
    search = AsyncMock(return_value=[_hit(), _hit("other"), _hit("local")])
    model = AsyncMock(return_value="样本-global[依据1]")
    service = AgriQAService(
        settings=SimpleNamespace(rag_hybrid_enabled=True),
        retriever=SimpleNamespace(search_hybrid=search),
        llm=SimpleNamespace(available=True, achat=model),
    )
    limit = Mock(return_value=(True, 1))
    active = AsyncMock()
    with (
        patch("app.auth.jwt_secret", return_value=secrets.token_hex(32)),
        patch("app.auth.require_active", active),
        patch.object(qa, "_get_service", return_value=service),
        patch.object(qa.anonymous_qa_limiter, "allow", limit),
    ):
        token = create_token("member", ROLE_COOPERATIVE, "local")
        headers = {"X-Tenant-Id": "other"}
        auth = {**headers, "Authorization": "Bearer " + token}
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://offline.invalid") as client:
            async def ask(h, status=200):
                response = await client.post(
                    "/ai/v1/qa/ask", headers=h, json={"question": "示例问题", "tenantId": "other"}
                )
                assert response.status_code == status
                assert "no-store" in response.headers.get("cache-control", "")
                body = response.json()
                assert body["requestId"]
                if status != 200:
                    assert body["code"] != "00000" and "detail-private" not in response.text
                    return None
                assert body["code"] == "00000"
                return AgriQAResponse.model_validate(body["data"])

            public = await ask(headers)
            assert search.await_args.kwargs["tenant_id"] == "global"
            assert public.mode == "generated" and public.disclaimer
            assert [(c.tenantId, c.version) for c in public.citations] == [("global", 3)]
            prompt = model.await_args.kwargs["messages"][1]["content"]
            assert "样本-global" in prompt and "样本-other" not in prompt and "样本-local" not in prompt
            limit.return_value = (False, 0)
            await ask(headers, 429)
            assert search.await_count == 1
            active.side_effect = AuthError(401, "A1002", "请重新登录")
            await ask(auth, 401)
            assert search.await_count == 1 and limit.call_count == 2
            active.side_effect = None
            model.return_value = "合成回答[依据3]"
            local = await ask(auth)
            assert search.await_args.kwargs["tenant_id"] == "local"
            assert local.mode == "evidence_only" and [c.tenantId for c in local.citations] == ["global", "local"]
            assert "样本-other" not in model.await_args.kwargs["messages"][1]["content"]
            model.side_effect = TimeoutError("detail-private")
            assert (await ask(auth)).mode == "evidence_only"
            search.return_value = [_hit("other"), dict(_hit(), version=0), dict(_hit(), content_sha256="")]
            refusal = await ask(auth)
            assert refusal.mode == "refused" and refusal.answer == FALLBACK_ANSWER and not refusal.citations
            assert model.await_count == 3
            search.side_effect = RuntimeError("detail-private")
            await ask(auth, 500)
            assert model.await_count == 3


def test_qa_flow_end_to_end():
    asyncio.run(_exercise())


if __name__ == "__main__":
    test_qa_flow_end_to_end()
