"""严格回归。需显式传入经授权且标注原件身份的评测集。只输出序号、计数及质量指标。"""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
from pathlib import Path
from typing import Dict
from dataclasses import replace

PROJECT_ROOT = Path(__file__).resolve().parent.parent
if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from app.db.session import close_pool, open_pool  # noqa: E402
from app.eval.rag_eval import (  # noqa: E402
    evaluate_release,
    load_eval_set,
)
from app.schemas.qa import AgriQARequest  # noqa: E402
from app.services.qa_service import AgriQAService, RetrievalTrace  # noqa: E402



async def run(eval_set: Path, k: int, tenant_override: str | None) -> int:
    if k < 1:
        raise ValueError("k 必须为正整数")
    cases = load_eval_set(eval_set)
    if tenant_override:
        cases = [replace(case, tenant_id=tenant_override) for case in cases]
    if not cases or len({case.identity for case in cases}) != len(cases):
        print("[eval] 用例为空或租户与问题组合重复")
        return 1
    print(f"[eval] 用例数={len(cases)} k={k}")

    service = AgriQAService(top_k=k)
    fetched: Dict[tuple[str, str], Dict] = {}
    await open_pool(timeout=10)
    try:
        for case in cases:
            tenant = tenant_override or case.tenant_id
            trace = RetrievalTrace()
            response = await service.answer_question(
                AgriQARequest(question=case.query), tenant_id=tenant, trace=trace
            )
            fetched[case.identity] = {
                "caseId": case.case_id,
                "k": service.top_k,
                "sources": [c.model_dump(include={"tenantId","docTitle","version","contentSha256"})
                            for c in response.citations],
                "mode": response.mode,
                "blockedScope": trace.blocked_scope,
                "blockedInvalid": trace.blocked_invalid,
            }
            print(f"[eval] case={len(fetched)} citations={len(response.citations)} mode={response.mode}")
    finally:
        await close_pool()

    report = evaluate_release(cases, fetched, k=k)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if not report["passed"]:
        print("[eval] 未通过门槛：", "; ".join(report["failures"]))
        return 1
    print(f"[eval] 全部样本通过 k={k}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="RAG 评测集回归")
    parser.add_argument("--eval-set", required=True)
    parser.add_argument("--k", type=int, default=5)
    parser.add_argument("--tenant", default=None, help="覆盖用例租户（默认按评测集）")
    args = parser.parse_args()

    try:
        return asyncio.run(run(Path(args.eval_set), args.k, args.tenant))
    except Exception as exc:
        print(f"[eval] 评测中止 {type(exc).__name__}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
