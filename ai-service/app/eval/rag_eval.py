"""RAG 评测集与门槛（阶段 F）。

目标：让「检索质量」可度量、可回归，而不是靠人工感觉。本模块只做**纯计算**
（不连数据库），因此可在任何环境离线跑单测；真实取数由 ``scripts/eval_rag.py`` 负责。

指标：
- ``recallAtK``：期望文档是否命中前 K 条检索结果（按用例平均）；
- ``citationPresenceRate``：应作答的用例中，返回引用（非空 citations）的比例；
- ``refusalAccuracy``：应拒答的用例（知识库无依据）中，确实给出“未检索到依据”兜底回答的比例；
- ``crossTenantLeakRate``：检索结果中出现了**非授权租户**文档的比例（必须为 0）。

门槛：低于 ``EvalThresholds`` 即判定不通过（脚本以非零退出码反映），
避免把“能跑通”当成“可用”。
"""

from __future__ import annotations

import json
import math
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence

# 默认门槛（可按环境调整；修改需同步 docs）
DEFAULT_RECALL_THRESHOLD = 0.80
DEFAULT_CITATION_THRESHOLD = 0.90
DEFAULT_REFUSAL_THRESHOLD = 0.90


@dataclass(frozen=True)
class EvalCase:
    """单条评测用例。"""

    query: str
    expected_doc_titles: List[str] = field(default_factory=list)
    expect_answer: bool = True
    tenant_id: str = "global"
    note: str = ""
    case_id: str = ""
    expected_sources: list[dict] = field(default_factory=list)

    @staticmethod
    def from_dict(raw: Dict) -> "EvalCase":
        if not isinstance(raw,dict):
            raise ValueError("无效评测记录")
        query = raw.get("query")
        case_id = raw.get("caseId","")
        sources = raw.get("expectedSources",[])
        if not isinstance(case_id,str) or not isinstance(sources,list):
            raise ValueError("无效评测身份或来源列表")
        titles = raw.get("expectedDocTitles", [])
        expected = raw.get("expectAnswer", True)
        tenant = raw.get("tenantId", "global")
        if (not isinstance(query, str) or not query.strip()
                or not isinstance(tenant, str) or not tenant.strip()
                or type(expected) is not bool or not isinstance(titles, list)
                or any(not isinstance(title, str) or not title.strip() for title in titles)):
            raise ValueError("无效评测标签")
        return EvalCase(query.strip(), [title.strip() for title in titles], expected,
                        tenant.strip(), str(raw.get("note") or ""), case_id.strip(), sources)

    @property
    def identity(self) -> tuple[str, str]:
        return self.tenant_id, self.query


@dataclass(frozen=True)
class CaseResult:
    """单条用例的实际检索结果（由 scripts/eval_rag.py 采集）。"""

    case: EvalCase
    retrieved_doc_titles: List[str]
    has_citations: bool
    refused: bool
    unauthorized_doc_titles: List[str] = field(default_factory=list)
    blocked_scope: int = 0
    blocked_invalid: int = 0

    def __post_init__(self) -> None:
        if any(type(n) is not int or n < 0 for n in (self.blocked_scope, self.blocked_invalid)):
            raise ValueError("拦截计数必须为非负整数")


@dataclass(frozen=True)
class EvalThresholds:
    """门槛阈值。"""

    recall_at_k: float = DEFAULT_RECALL_THRESHOLD
    citation_presence: float = DEFAULT_CITATION_THRESHOLD
    refusal_accuracy: float = DEFAULT_REFUSAL_THRESHOLD


def load_eval_set(path: str | Path) -> List[EvalCase]:
    """读取 JSONL 评测集（每行一个用例）。"""
    cases: List[EvalCase] = []
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        text = line.strip()
        if not text or text.startswith("#"):
            continue
        cases.append(EvalCase.from_dict(json.loads(text)))
    return cases


def recall_at_k(results: Sequence[CaseResult], k: int) -> Optional[float]:
    """期望文档命中率（仅统计「期望作答」且给出了期望文档的用例）。"""
    if type(k) is not int or k < 1:
        raise ValueError("k 必须为正整数")
    considered = [r for r in results if r.case.expect_answer and r.case.expected_doc_titles]
    if not considered:
        return None
    hit = 0
    for r in considered:
        top = set(r.retrieved_doc_titles[:k])
        if top & set(r.case.expected_doc_titles):
            hit += 1
    return hit / len(considered)


def citation_presence_rate(results: Sequence[CaseResult]) -> Optional[float]:
    """应作答用例中返回了引用的比例。"""
    considered = [r for r in results if r.case.expect_answer]
    if not considered:
        return None
    return sum(1 for r in considered if r.has_citations) / len(considered)


def refusal_accuracy(results: Sequence[CaseResult]) -> Optional[float]:
    """应拒答用例中正确拒答的比例（无依据时必须拒答，不得编造）。"""
    considered = [r for r in results if not r.case.expect_answer]
    if not considered:
        return None
    return sum(1 for r in considered if r.refused and not r.has_citations and not r.retrieved_doc_titles) / len(considered)


def cross_tenant_leak_rate(results: Sequence[CaseResult]) -> Optional[float]:
    """返回引用中出现非授权租户文档的用例比例（必须为 0）。"""
    if not results:
        return None
    leaked = sum(1 for r in results if r.unauthorized_doc_titles)
    return leaked / len(results)


def evaluate(
    results: Sequence[CaseResult],
    *,
    k: int = 5,
    thresholds: Optional[EvalThresholds] = None,
) -> Dict[str, object]:
    """计算全部指标并给出是否通过门槛的结论。"""
    th = thresholds or EvalThresholds()
    scores = {
        f"recallAt{k}": recall_at_k(results, k),
        "citationPresenceRate": citation_presence_rate(results),
        "refusalAccuracy": refusal_accuracy(results),
        "crossTenantLeakRate": cross_tenant_leak_rate(results),
        "blockedScopeCandidates": sum(r.blocked_scope for r in results),
        "blockedInvalidCandidates": sum(r.blocked_invalid for r in results),
    }
    minimums = {f"recallAt{k}": th.recall_at_k, "citationPresenceRate": th.citation_presence,
                "refusalAccuracy": th.refusal_accuracy}
    failures = []
    if scores["blockedScopeCandidates"]:
        failures.append("检索返回了越域候选，已在组装提示前拦截")
    if scores["blockedInvalidCandidates"]:
        failures.append("检索返回了无效候选，已在组装提示前拦截")
    if len({r.case.identity for r in results}) != len(results):
        failures.append("存在重复的租户与问题组合")
    if any(r.case.expect_answer and not r.case.expected_doc_titles for r in results):
        failures.append("应答样本缺失期望文档")
    if any(r.has_citations != bool(r.retrieved_doc_titles) or (r.refused and r.has_citations) for r in results):
        failures.append("引用或拒答标注不一致")
    for key, minimum in minimums.items():
        if not math.isfinite(minimum) or not 0 <= minimum <= 1:
            raise ValueError("评测阈值超出范围")
        if scores[key] is None:
            failures.append(f"{key} 缺少可评价样本")
        elif scores[key] < minimum:
            failures.append(f"{key}={scores[key]} < {minimum}")
    if scores["crossTenantLeakRate"] is None:
        failures.append("没有可核验授权的样本")
    elif scores["crossTenantLeakRate"] > 0:
        failures.append("存在跨租户泄漏")
    return {
        "metrics": {"caseCount": len(results), **scores},
        "denominators": {
            "expectedAnswer": sum(r.case.expect_answer for r in results),
            "expectedRefusal": sum(not r.case.expect_answer for r in results),
            "labeledAnswer": sum(r.case.expect_answer and bool(r.case.expected_doc_titles) for r in results),
        },
        "thresholds": {"recallAtK": th.recall_at_k, "citationPresenceRate": th.citation_presence,
                       "refusalAccuracy": th.refusal_accuracy, "crossTenantLeakRate": 0.0,
                       "blockedScopeCandidates": 0, "blockedInvalidCandidates": 0},
        "passed": not failures,
        "failures": failures,
    }


def build_results(cases: Iterable[EvalCase], fetched: Dict[tuple[str, str], Dict]) -> List[CaseResult]:
    """Only pair a complete set of unique (tenant, query) observations."""
    cases = list(cases)
    if len(cases) != len(fetched) or {case.identity for case in cases} != set(fetched):
        raise ValueError("重复、缺失或意外的评测记录")
    results = []
    for case in cases:
        payload = fetched[case.identity]
        if (not isinstance(payload.get("docTitles"), list)
                or type(payload.get("hasCitations")) is not bool or type(payload.get("refused")) is not bool):
            raise ValueError("评测记录缺少文档、引用或拒答状态")
        results.append(CaseResult(case, payload["docTitles"], payload["hasCitations"],
                                  payload["refused"], list(payload.get("unauthorizedDocTitles", [])),
                                  payload.get("blockedScope", 0), payload.get("blockedInvalid", 0)))
    return results


__all__ = [
    "CaseResult",
    "DEFAULT_CITATION_THRESHOLD",
    "DEFAULT_RECALL_THRESHOLD",
    "DEFAULT_REFUSAL_THRESHOLD",
    "EvalCase",
    "EvalThresholds",
    "build_results",
    "citation_presence_rate",
    "cross_tenant_leak_rate",
    "evaluate",
    "evaluate_release",
    "load_eval_set",
    "recall_at_k",
    "refusal_accuracy",
]


def _source_id(source: dict) -> tuple[str, str, int, str]:
    if not isinstance(source,dict):
        raise ValueError("invalid source")
    tenant, title, version, digest = (source.get(key) for key in
                                    ("tenantId", "docTitle", "version", "contentSha256"))
    if (not all(isinstance(s,str) and s and s==s.strip() for s in (tenant,title,digest))
            or type(version) is not int or version < 1 or not re.fullmatch("[a-f0-9]{64}",digest)):
        raise ValueError("incomplete source")
    return tenant, title, version, digest


def evaluate_release(cases: Sequence[EvalCase], fetched: Dict[tuple[str, str], Dict],
                     k: int = 5) -> dict:
    """Score the ordered citation slice, without copying private inputs to a report.

    Each positive label is a set of acceptable sources. Repeated chunks consume
    separate positions. All returned citations count toward the leakage check.
    """
    if type(k) is not int or k < 1:
        raise ValueError("k 必须为正整数")
    failures = []
    rows = []
    seen = set()
    identities = {case.identity for case in cases}
    if len(identities)!=len(cases) or identities != set(fetched):
        failures.append("评测身份重复、缺失或多出")
    positive = negative = labeled = hits = citations = refused = leaked = generated = 0
    blocked_scope = blocked_invalid = 0
    for number, case in enumerate(cases, 1):
        row = {"index":number,"expectedAnswer":case.expect_answer,"valid":False}
        rows.append(row)
        if (not isinstance(case.case_id,str) or not case.case_id.strip() or case.case_id in seen
                or case.case_id!=case.case_id.strip() or type(case.expect_answer) is not bool):
            failures.append(f"第{number}项编号缺失、重复或标签非法")
            continue
        seen.add(case.case_id)
        try:
            labels = {_source_id(s) for s in case.expected_sources}
            if (len(labels)!=len(case.expected_sources) or bool(labels)!=case.expect_answer
                    or any(key[0] not in (case.tenant_id,"global") for key in labels)):
                raise ValueError("invalid labels")
        except (TypeError,ValueError):
            failures.append(f"第{number}项来源标注缺失、重复或越域")
            continue
        labeled += int(case.expect_answer)
        data = fetched.get(case.identity)
        if (not isinstance(data,dict) or data.get("caseId") != case.case_id
                or type(data.get("k")) is not int or data["k"] != k
                or not isinstance(data.get("sources"),list)
                or data.get("mode") not in ("generated","refused","evidence_only")
                or any(type(data.get(key)) is not int or data[key]<0 for key in ("blockedScope","blockedInvalid"))):
            failures.append(f"第{number}项观测缺失或配置不匹配")
            continue
        blocked_scope += data["blockedScope"]
        blocked_invalid += data["blockedInvalid"]
        try:
            sources = [_source_id(s) for s in data["sources"]]
        except ValueError:
            failures.append(f"第{number}项返回了不完整的引用")
            continue
        leak = any(source[0] not in (case.tenant_id, "global") for source in sources)
        leaked += int(leak)
        hit = bool(labels.intersection(sources[:k]))
        mode = data["mode"]
        ok = mode=="generated" and hit if case.expect_answer else mode=="refused" and not sources
        row.update(valid=True, mode=mode, count=len(sources), hit=hit, leaked=leak,
                   blockedScope=data["blockedScope"],blockedInvalid=data["blockedInvalid"],
                   passed=ok and not leak and not data["blockedScope"] and not data["blockedInvalid"] and len(sources)<=k)
        if len(sources)>k:
            failures.append(f"第{number}项返回数量超过有效 k")
        if case.expect_answer:
            positive += 1
            hits += int(hit)
            citations += int(bool(sources))
            generated += int(mode=="generated")
        else:
            negative += 1
            refused += int(ok)
        if not ok:
            failures.append(f"第{number}项未命中指定原件版本、降级或拒答不符")
    if not positive or not negative:
        failures.append("缺少有效应答或拒答样本")
    if blocked_scope or blocked_invalid or leaked:
        failures.append("存在候选拦截或实际越域")
    metrics = {"caseCount":len(cases),"observed":positive+negative,
               f"recallAt{k}":hits/positive if positive else None,
               "citationPresenceRate":citations/positive if positive else None,
               "generatedRate":generated/positive if positive else None,
               "refusalAccuracy":refused/negative if negative else None,
               "crossTenantLeakRate":leaked/(positive+negative) if positive+negative else None,
               "blockedScopeCandidates":blocked_scope,"blockedInvalidCandidates":blocked_invalid}
    return {"passed":not failures,"metrics":metrics,"failures":failures,"rows":rows,
            "thresholds":{"allCasesMustPass":True,"k":k},
            "denominators":{"expectedAnswer":positive,"expectedRefusal":negative,"labeledAnswer":labeled}}
