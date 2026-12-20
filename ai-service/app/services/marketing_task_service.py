"""营销任务持久化与审批服务（阶段 F）。

职责：
- ``create``：生成完成后落库（输入/输出 JSON、合规快照、创建人）；
- ``list_tasks``：按租户（可选状态）分页查询，供 B 端审批台账；
- ``act``：审批（approve/reject）与发布（publish），严格走
  :mod:`app.services.marketing_review` 状态机 —— 未经人工批准不得标记为已发布。

租户与操作人一律由调用方从已验证身份传入，服务不信任请求体。
"""

from __future__ import annotations

import hashlib
import json
import logging
from typing import Optional

from app.db.marketing_tables import (
    MARKETING_TASK_TABLE,
    STATUS_APPROVED,
    STATUS_PENDING,
    STATUS_REJECTED,
    init_marketing_task_table,
)
from app.db.session import connection
from app.schemas.marketing import (
    DEFAULT_CHANNELS,
    MarketingGenerateRequest,
    MarketingGenerateResponse,
    MarketingTaskDetail,
    MarketingTaskItem,
    MarketingTaskPage,
)
from app.services.marketing_review import (
    ACTION_APPROVE,
    ACTION_PUBLISH,
    ACTION_REJECT,
    can_transition,
    transition_reason,
)

logger = logging.getLogger(__name__)

_RESERVE_SQL = """
INSERT INTO t_marketing_generation (tenant_id, user_id, intent_key, request_sha256)
VALUES (%(tenant_id)s, %(user_id)s, %(intent_key)s, %(digest)s)
ON CONFLICT (tenant_id, user_id, intent_key) DO NOTHING
RETURNING intent_key
"""

_RECEIPT_SQL = """
SELECT request_sha256, task_id FROM t_marketing_generation
WHERE tenant_id = %(tenant_id)s AND user_id = %(user_id)s AND intent_key = %(intent_key)s
"""

_FINISH_SQL = """
UPDATE t_marketing_generation SET task_id = %(task_id)s, finished_at = CURRENT_TIMESTAMP
WHERE tenant_id = %(tenant_id)s AND user_id = %(user_id)s AND intent_key = %(intent_key)s
  AND request_sha256 = %(digest)s AND task_id IS NULL
"""

_INSERT_TASK_SQL = f"""
INSERT INTO {MARKETING_TASK_TABLE}
    (tenant_id, product_name, request_payload, response_payload,
     compliance_score, compliance_passed, review_status, created_by, created_at)
VALUES (%(tenant_id)s, %(product_name)s, %(request_payload)s::jsonb, %(response_payload)s::jsonb,
        %(score)s, %(passed)s, '{STATUS_PENDING}', %(created_by)s, CURRENT_TIMESTAMP)
RETURNING id
"""

_LIST_SQL = f"""
SELECT id, tenant_id, product_name, compliance_score, compliance_passed, review_status,
       created_by, created_at, reviewed_by, reviewed_at, review_comment,
       published_at, published_by, publication_note
FROM {MARKETING_TASK_TABLE}
WHERE tenant_id = %(tenant_id)s
  AND (CAST(%(status)s AS text) IS NULL OR review_status = %(status)s)
ORDER BY id DESC
LIMIT %(limit)s OFFSET %(offset)s
"""

_COUNT_SQL = f"""
SELECT COUNT(*)::int AS total FROM {MARKETING_TASK_TABLE}
WHERE tenant_id = %(tenant_id)s
  AND (CAST(%(status)s AS text) IS NULL OR review_status = %(status)s)
"""

_GET_SQL = f"""
SELECT id, tenant_id, product_name, compliance_score, compliance_passed, review_status,
       created_by, created_at, reviewed_by, reviewed_at, review_comment, published_at,
       published_by, publication_note, request_payload, response_payload, approved_sha256
FROM {MARKETING_TASK_TABLE}
WHERE id = %(id)s AND tenant_id = %(tenant_id)s
"""

_APPROVE_SQL = f"""
UPDATE {MARKETING_TASK_TABLE}
SET review_status = %(status)s, reviewed_by = %(actor)s, reviewed_at = CURRENT_TIMESTAMP,
    review_comment = %(comment)s,
    approved_sha256 = CASE WHEN %(status)s = '{STATUS_APPROVED}' THEN %(digest)s ELSE NULL END
WHERE id = %(id)s AND tenant_id = %(tenant_id)s
  AND review_status = '{STATUS_PENDING}'
  AND (%(status)s = '{STATUS_REJECTED}' OR compliance_passed = TRUE)
"""

_PUBLISH_SQL = f"""
UPDATE {MARKETING_TASK_TABLE}
SET published_at = CURRENT_TIMESTAMP, published_by = %(actor)s, publication_note = %(comment)s
WHERE id = %(id)s AND tenant_id = %(tenant_id)s AND review_status = '{STATUS_APPROVED}'
  AND compliance_passed = TRUE AND published_at IS NULL AND approved_sha256 = %(digest)s
"""


class MarketingTaskError(Exception):
    """营销任务业务错误（消息直接返回调用方）。"""


def _iso(value) -> str:
    return value.isoformat() if value is not None else ""


def _to_item(row) -> MarketingTaskItem:
    return MarketingTaskItem(
        id=int(row["id"]),
        tenantId=str(row["tenant_id"]),
        productName=str(row["product_name"]),
        complianceScore=int(row["compliance_score"] or 0),
        compliancePassed=bool(row["compliance_passed"]),
        reviewStatus=str(row["review_status"]),
        createdBy=str(row["created_by"] or ""),
        createdAt=_iso(row["created_at"]),
        reviewedBy=str(row["reviewed_by"] or ""),
        reviewedAt=_iso(row["reviewed_at"]),
        reviewComment=str(row["review_comment"] or ""),
        publishedAt=_iso(row["published_at"]),
        publishedBy=str(row.get("published_by") or ""),
        publicationNote=str(row.get("publication_note") or ""),
    )


def content_digest(value: dict) -> str:
    encoded = json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False)
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def _detail(row) -> MarketingTaskDetail:
    if row is None:
        raise MarketingTaskError("任务不存在或不属于该租户")
    try:
        task = _to_item(row)
        request = MarketingGenerateRequest.model_validate(row["request_payload"])
        draft = MarketingGenerateResponse.model_validate(row["response_payload"])
        digest = content_digest({k: row[k] for k in (
            "tenant_id", "id", "product_name", "request_payload", "response_payload",
            "compliance_score", "compliance_passed",
        )})
        return MarketingTaskDetail(
            task=task, request=request, draft=draft.model_copy(update={"taskId": task.id}),
            contentSha256=digest,
            approvalMatches=(task.reviewStatus == STATUS_APPROVED and draft.mode != "legacy"
                             and row.get("approved_sha256") == digest),
        )
    except (TypeError, ValueError, KeyError) as exc:
        raise MarketingTaskError("任务快照不完整，请核对台账") from exc


def _check_draft(detail: MarketingTaskDetail, action: str) -> None:
    draft, task, request = detail.draft, detail.task, detail.request
    if draft.mode == "legacy":
        raise MarketingTaskError("历史稿缺少来源记录，仅供查阅")
    if action == ACTION_REJECT:
        return
    channels = request.channel_preferences or DEFAULT_CHANNELS
    stages = ["trend", *channels]
    templates = draft.templateStages
    expected_mode = "model" if not templates else ("template" if templates == stages else "mixed")
    if (task.productName != request.product_name or draft.review_status != STATUS_PENDING
            or draft.mode != expected_mode or templates != [s for s in stages if s in templates]
            or [copy.channel for copy in draft.copies] != channels
            or any(not p.strip() for c in draft.copies for p in (c.title, c.content, c.call_to_action))
            or not task.compliancePassed or not draft.compliance.passed
            or task.complianceScore != draft.compliance.score or draft.compliance.risk_terms_detected):
        raise MarketingTaskError("稿件或质检记录不完整，不能通过或登记")


class MarketingTaskService:
    """营销任务台账服务。"""

    async def reserve(
        self, *, tenant_id: str, user_id: int, intent: str, request_payload: dict,
    ) -> MarketingGenerateResponse | None:
        """先短事务占位，提交后才允许调用模型。结果不明时禁止自动再次付费。"""
        await init_marketing_task_table()
        params = dict(tenant_id=tenant_id, user_id=user_id, intent_key=intent,
                      digest=content_digest(request_payload))
        async with connection() as conn:
            async with conn.transaction(), conn.cursor() as cur:
                await cur.execute(_RESERVE_SQL, params)
                if await cur.fetchone():
                    return None
                await cur.execute(_RECEIPT_SQL, params)
                receipt = await cur.fetchone()
                if not receipt or receipt["request_sha256"] != params["digest"]:
                    raise MarketingTaskError("同一生成标识不能用于不同内容")
                if receipt["task_id"] is None:
                    raise MarketingTaskError("该请求正在处理或结果待核实，请稍后用原标识查询")
                await cur.execute(_GET_SQL, {"tenant_id": tenant_id, "id": receipt["task_id"]})
                row = await cur.fetchone()
                detail = _detail(row)
                if content_digest(row["request_payload"]) != params["digest"]:
                    raise MarketingTaskError("已存任务与原请求不一致，请核对台账")
                return detail.draft.model_copy(update={"replayed": True})

    async def detail(self, *, tenant_id: str, task_id: int) -> MarketingTaskDetail:
        await init_marketing_task_table()
        async with connection() as conn:
            async with conn.cursor() as cur:
                await cur.execute(_GET_SQL, {"tenant_id": tenant_id, "id": task_id})
                return _detail(await cur.fetchone())

    async def create(
        self,
        *,
        tenant_id: str,
        product_name: str,
        request_payload: dict,
        response_payload: dict,
        compliance_score: int,
        compliance_passed: bool,
        created_by: str,
        user_id: int,
        intent: str,
    ) -> int:
        """落库一次生成任务，返回任务 ID。"""
        await init_marketing_task_table()
        async with connection() as conn:
            async with conn.transaction(), conn.cursor() as cur:
                await cur.execute(
                    _INSERT_TASK_SQL,
                    {
                        "tenant_id": tenant_id,
                        "product_name": product_name[:128],
                        "request_payload": json.dumps(request_payload, ensure_ascii=False),
                        "response_payload": json.dumps(response_payload, ensure_ascii=False),
                        "score": int(compliance_score),
                        "passed": bool(compliance_passed),
                        "created_by": created_by or None,
                    },
                )
                row = await cur.fetchone()
                task_id = int(row["id"])
                await cur.execute(_FINISH_SQL, {
                    "tenant_id": tenant_id, "user_id": user_id, "intent_key": intent,
                    "digest": content_digest(request_payload), "task_id": task_id,
                })
                if cur.rowcount != 1:
                    raise MarketingTaskError("无法确认生成标识，已撤回本次草稿写入")
        logger.info("marketing_task_created")
        return task_id

    async def list_tasks(
        self,
        *,
        tenant_id: str,
        status: Optional[str] = None,
        page: int = 1,
        page_size: int = 20,
    ) -> MarketingTaskPage:
        """分页查询任务台账（可按状态过滤）。"""
        await init_marketing_task_table()
        page = max(1, page)
        page_size = min(max(1, page_size), 100)
        params = {
            "tenant_id": tenant_id,
            "status": status or None,
            "limit": page_size,
            "offset": (page - 1) * page_size,
        }
        async with connection() as conn:
            async with conn.cursor() as cur:
                await cur.execute(_COUNT_SQL, params)
                total_row = await cur.fetchone()
                total = int(total_row["total"]) if total_row else 0
                await cur.execute(_LIST_SQL, params)
                rows = await cur.fetchall()
        total_pages = (total + page_size - 1) // page_size
        return MarketingTaskPage(
            items=[_to_item(r) for r in rows],
            page=page,
            pageSize=page_size,
            total=total,
            totalPages=total_pages,
        )

    async def act(
        self,
        *,
        tenant_id: str,
        task_id: int,
        action: str,
        actor: str,
        content_sha256: str,
        comment: str = "",
    ) -> MarketingTaskItem:
        """执行审批/发布动作（严格状态机校验）。"""
        await init_marketing_task_table()
        async with connection() as conn:
            async with conn.transaction(), conn.cursor() as cur:
                key = {"id": task_id, "tenant_id": tenant_id}
                await cur.execute(_GET_SQL + " FOR UPDATE", key)
                detail = _detail(await cur.fetchone())
                if detail.contentSha256 != content_sha256:
                    raise MarketingTaskError("任务内容已变更，请重新核对完整稿件")
                current = detail.task.reviewStatus
                if not can_transition(current, action):
                    raise MarketingTaskError(transition_reason(current, action))
                _check_draft(detail, action)
                params = dict(**key, digest=content_sha256, actor=actor, comment=comment.strip() or None)
                if action == ACTION_PUBLISH:
                    if not detail.approvalMatches or not params["comment"]:
                        raise MarketingTaskError("登记需要同版审批和实际发布说明")
                    await cur.execute(_PUBLISH_SQL, params)
                elif action in (ACTION_APPROVE, ACTION_REJECT):
                    params["status"] = STATUS_APPROVED if action == ACTION_APPROVE else STATUS_REJECTED
                    await cur.execute(_APPROVE_SQL, params)
                else:
                    raise MarketingTaskError("未知操作")
                if cur.rowcount != 1:
                    raise MarketingTaskError("任务状态已变更或质检未通过，请刷新后重试")
                await cur.execute(_GET_SQL, {"id": task_id, "tenant_id": tenant_id})
                updated = _to_item(await cur.fetchone())

        logger.info("marketing_action_recorded")
        return updated


__all__ = ["MarketingTaskError", "MarketingTaskService"]

