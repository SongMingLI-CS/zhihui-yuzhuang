"""知识库管理路由：``/ai/v1/knowledge/docs``。

- ``POST /knowledge/docs/upload`` —— 上传 .txt/.md 文本并切片向量化入库（multipart）；
- ``GET  /knowledge/docs``     —— 列出本租户 ∪ global 文档；
- ``POST /knowledge/docs/delete`` —— 按确认版本删除文档。

安全（审计 P0-1 / 阶段 B）：上传/删除/列表均需有效 JWT，角色限
``COOPERATIVE/VILLAGE/PLATFORM_ADMIN``（读含 ``GOVERNMENT``）；租户一律从已验证身份推导，
不信任表单 ``tenant_id``。

错误包裹约定：参数/业务错误 HTTP 400 + ``A1001``；未认证 401 + ``A1002``；越权 403 + ``A1003``；
系统异常 HTTP 500 + ``A5001``。
"""

from __future__ import annotations

from app.capacity import Busy
import logging

from datetime import date
from typing import Annotated

from fastapi import APIRouter, File, Form, Request, UploadFile
from fastapi.responses import JSONResponse

from app.auth import (
    KNOWLEDGE_READ_ROLES,
    KNOWLEDGE_WRITE_ROLES,
    AuthError,
    Principal,
    error_response,
    resolve_principal,
)
from app.rag.document_loader import MAX_UPLOAD_BYTES
from app.schemas.base import ApiResponse, new_request_id
from app.schemas.knowledge import (
    KnowledgeDeleteRequest,
    KnowledgeDeleteResponse,
    KnowledgeDocItem,
    KnowledgeRevision,
    KnowledgePreview,
    KnowledgeReviewRequest,
    KnowledgeReviewResponse,
    KnowledgeUploadResponse,
    KnowledgeVersionItem,
)
from app.services.knowledge_service import KnowledgeService, KnowledgeServiceError

logger = logging.getLogger(__name__)

router = APIRouter(tags=["knowledge"])

# 允许写入共享（global）目录的角色
_SHARED_WRITE_ROLES = {"VILLAGE", "PLATFORM_ADMIN"}

# 审核角色（村委/平台管理员；商家可上传但不可自审）
_REVIEW_ROLES = {"VILLAGE", "PLATFORM_ADMIN"}

_service: "KnowledgeService | None" = None


def _get_service() -> KnowledgeService:
    """按需构建 / 复用知识库服务单例（Splitter/Embedder 构建不发网络请求）。"""
    global _service
    if _service is None:
        _service = KnowledgeService()
    return _service


def _resolve_tenant(principal: Principal, requested: str | None) -> str:
    """从已验证身份推导知识归属租户；仅允许受限的 global 共享写入。"""
    target = (requested or "").strip() or principal.tenant_id
    if target == "global":
        if principal.role in _SHARED_WRITE_ROLES:
            return target
    elif target and target == principal.tenant_id:
        return target
    raise AuthError(403, "A1003", "无权向该租户写入知识")



@router.post(
    "/knowledge/docs/upload",
    summary="上传知识文档并入库（.txt/.md → 切片 → 向量化）",
    response_model=ApiResponse[KnowledgeUploadResponse],
)
async def upload_doc(
    request: Request,
    file: UploadFile = File(..., description="知识文档（.txt / .md）"),
    tenant_id: str = Form(default="", description="归属租户（受控：仅允许本租户或 global）"),
    category: str = Form(default="GENERAL", description="知识分类，如 DISEASE_PEST"),
    restore_version: Annotated[int | None, Form(ge=1)] = None,
    restore_sha256: Annotated[str | None, Form(pattern="^[0-9a-f]{64}$")] = None,
    valid_from: Annotated[date | None, Form()] = None,
    valid_until: Annotated[date | None, Form()] = None,
) -> JSONResponse:
    """接收上传文件，同步完成切分与入库；失败返回 400/500 标准包裹。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    try:
        principal = await resolve_principal(request, KNOWLEDGE_WRITE_ROLES)
        effective_tenant = _resolve_tenant(principal, tenant_id)
    except AuthError as exc:
        return error_response(exc, request_id)

    try:
        raw = await file.read(MAX_UPLOAD_BYTES + 1)
        if len(raw) > MAX_UPLOAD_BYTES:
            payload = ApiResponse.fail(code="A1001", message="文件超过上传上限", request_id=request_id)
            return JSONResponse(status_code=413, content=payload.model_dump(mode="json"))
        restore = None
        if (restore_version is None) != (restore_sha256 is None):
            raise KnowledgeServiceError("历史版本和原件摘要必须同时提供")
        if restore_version is not None:
            name = (file.filename or "").strip()
            if not name or len(name)>255 or principal.role not in _REVIEW_ROLES:
                raise KnowledgeServiceError("恢复原件需要审核员和有效文件名")
            restore = KnowledgeRevision(
                tenantId=effective_tenant, title=name.rsplit(".",1)[0].strip() or name,
                version=restore_version, contentSha256=restore_sha256,
            )
        result = await _get_service().upload_document(
            restore_from=restore, valid_from=valid_from, valid_until=valid_until,
            tenant_id=effective_tenant,
            filename=file.filename or "unnamed.txt",
            raw=raw,
            category=category or "GENERAL",
            uploaded_by=principal.username,
        )
    except KnowledgeServiceError as exc:
        logger.warning("knowledge_upload_rejected request_id=%s type=%s", request_id, type(exc).__name__)
        error_payload = ApiResponse.fail(code="A1001", message="文档未通过校验，请检查文件类型、大小与内容", request_id=request_id)
        return JSONResponse(status_code=400, content=error_payload.model_dump(mode="json"))
    except (Busy,TimeoutError) as exc:
        status = 503 if isinstance(exc,Busy) else 504
        payload = ApiResponse.fail(code="A5001",message="服务繁忙或超时，请稍后核对状态",request_id=request_id)
        return JSONResponse(status_code=status,content=payload.model_dump(mode="json"))
    except Exception as exc:  # noqa: BLE001 - 统一异常处理
        logger.error("knowledge_upload_failed request_id=%s type=%s", request_id, type(exc).__name__)
        error_payload = ApiResponse.fail(
            code="A5001", message="知识库服务暂时不可用", request_id=request_id
        )
        return JSONResponse(status_code=500, content=error_payload.model_dump(mode="json"))

    ok_payload = ApiResponse.ok(data=result, request_id=request_id)
    return JSONResponse(status_code=200, content=ok_payload.model_dump(mode="json"))


@router.get(
    "/knowledge/docs",
    summary="列出知识文档（本租户 ∪ global，按入库时间倒序）",
    response_model=ApiResponse[list[KnowledgeDocItem]],
)
async def list_docs(request: Request) -> JSONResponse:
    """返回文档元信息列表（切片数由 chunk 表聚合）；租户取已验证身份。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    try:
        principal = await resolve_principal(request, KNOWLEDGE_READ_ROLES)
    except AuthError as exc:
        return error_response(exc, request_id)
    effective_tenant = principal.tenant_id or "global"
    try:
        items = await _get_service().list_docs(
            effective_tenant, manage_local=principal.role in KNOWLEDGE_WRITE_ROLES,
            manage_global=principal.role in _SHARED_WRITE_ROLES,
        )
    except Exception as exc:  # noqa: BLE001
        logger.error("knowledge_listing_failed request_id=%s type=%s", request_id, type(exc).__name__)
        error_payload = ApiResponse.fail(
            code="A5001", message="知识库服务暂时不可用", request_id=request_id
        )
        return JSONResponse(status_code=500, content=error_payload.model_dump(mode="json"))

    ok_payload = ApiResponse.ok(data=items, request_id=request_id)
    return JSONResponse(status_code=200, content=ok_payload.model_dump(mode="json"))


@router.post(
    "/knowledge/docs/delete",
    summary="按确认版本删除文档",
    response_model=ApiResponse[KnowledgeDeleteResponse],
)
async def delete_doc(payload: KnowledgeDeleteRequest, request: Request) -> JSONResponse:
    """按 (tenantId, title) 删除该文档全部切片行，返回删除行数；租户取已验证身份。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    try:
        principal = await resolve_principal(request, KNOWLEDGE_WRITE_ROLES)
        effective_tenant = _resolve_tenant(principal, payload.tenantId)
    except AuthError as exc:
        return error_response(exc, request_id)

    try:
        result = await _get_service().delete_doc(
            tenant_id=effective_tenant, title=payload.title.strip(),
            version=payload.version, content_sha256=payload.contentSha256,
        )
    except KnowledgeServiceError:
        error = ApiResponse.fail(code="A1001", message="未能删除该版本，请刷新并核对文档", request_id=request_id)
        return JSONResponse(status_code=409, content=error.model_dump(mode="json"))
    except Exception as exc:  # noqa: BLE001
        logger.error("knowledge_delete_failed request_id=%s type=%s", request_id, type(exc).__name__)
        error_payload = ApiResponse.fail(
            code="A5001", message="知识库服务暂时不可用", request_id=request_id
        )
        return JSONResponse(status_code=500, content=error_payload.model_dump(mode="json"))

    ok_payload = ApiResponse.ok(data=result, request_id=request_id)
    return JSONResponse(status_code=200, content=ok_payload.model_dump(mode="json"))


@router.post(
    "/knowledge/docs/preview",
    summary="审核前核对指定版本的实际切片",
    response_model=ApiResponse[KnowledgePreview],
)
async def preview_doc(payload: KnowledgeRevision, request: Request) -> JSONResponse:
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    try:
        principal = await resolve_principal(request, tuple(_REVIEW_ROLES))
        tenant = _resolve_tenant(principal, payload.tenantId)
        result = await _get_service().preview_doc(
            tenant_id=tenant, title=payload.title.strip(), version=payload.version,
            content_sha256=payload.contentSha256,
        )
    except AuthError as exc:
        return error_response(exc, request_id)
    except KnowledgeServiceError:
        error = ApiResponse.fail(code="A1001", message="无法预览该版本，请刷新并核对文档", request_id=request_id)
        return JSONResponse(status_code=409, content=error.model_dump(mode="json"))
    except Exception as exc:
        logger.error("knowledge_preview_failed request_id=%s type=%s", request_id, type(exc).__name__)
        error = ApiResponse.fail(code="A5001", message="知识库服务暂时不可用", request_id=request_id)
        return JSONResponse(status_code=500, content=error.model_dump(mode="json"))
    data = ApiResponse.ok(data=result, request_id=request_id)
    return JSONResponse(content=data.model_dump(mode="json"), headers={"Cache-Control": "no-store"})


@router.post(
    "/knowledge/docs/review",
    summary="审核知识文档（APPROVED 通过 / REJECTED 驳回；村委/平台管理员）",
    response_model=ApiResponse[KnowledgeReviewResponse],
)
async def review_doc(payload: KnowledgeReviewRequest, request: Request) -> JSONResponse:
    """对已登记文档给出审核结论；审核人取已验证身份，租户取身份或受控 global。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    try:
        principal = await resolve_principal(request, tuple(_REVIEW_ROLES))
        effective_tenant = _resolve_tenant(principal, payload.tenantId)
    except AuthError as exc:
        return error_response(exc, request_id)

    try:
        result = await _get_service().review_doc(
            tenant_id=effective_tenant,
            title=payload.title.strip(),
            status=payload.status,
            version=payload.version,
            content_sha256=payload.contentSha256,
            reviewed_by=principal.username,
            comment=payload.comment or "",
        )
    except KnowledgeServiceError:
        error_payload = ApiResponse.fail(code="A1001", message="审核未生效，请重新核对文档版本及状态", request_id=request_id)
        return JSONResponse(status_code=409, content=error_payload.model_dump(mode="json"))
    except Exception as exc:  # noqa: BLE001
        logger.error("knowledge_review_failed request_id=%s type=%s", request_id, type(exc).__name__)
        error_payload = ApiResponse.fail(
            code="A5001", message="知识库服务暂时不可用", request_id=request_id
        )
        return JSONResponse(status_code=500, content=error_payload.model_dump(mode="json"))

    ok_payload = ApiResponse.ok(data=result, request_id=request_id)
    return JSONResponse(status_code=200, content=ok_payload.model_dump(mode="json"))


@router.get(
    "/knowledge/docs/versions",
    summary="查询知识文档版本历史（按标题倒序）",
    response_model=ApiResponse[list[KnowledgeVersionItem]],
)
async def list_versions(
    request: Request,
    title: str,
    tenant_id: str = "",
) -> JSONResponse:
    """返回指定文档的版本历史（含内容哈希/大小/上传者/时间）。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    if not title or not title.strip():
        error_payload = ApiResponse.fail(code="A1001", message="title 不能为空", request_id=request_id)
        return JSONResponse(status_code=400, content=error_payload.model_dump(mode="json"))
    try:
        principal = await resolve_principal(request, KNOWLEDGE_WRITE_ROLES)
        effective_tenant = _resolve_tenant(principal, tenant_id)
    except AuthError as exc:
        return error_response(exc, request_id)

    try:
        items = await _get_service().list_versions(effective_tenant, title.strip())
    except Exception as exc:  # noqa: BLE001
        logger.error("knowledge_versions_failed request_id=%s type=%s", request_id, type(exc).__name__)
        error_payload = ApiResponse.fail(
            code="A5001", message="知识库服务暂时不可用", request_id=request_id
        )
        return JSONResponse(status_code=500, content=error_payload.model_dump(mode="json"))

    ok_payload = ApiResponse.ok(data=items, request_id=request_id)
    return JSONResponse(status_code=200, content=ok_payload.model_dump(mode="json"))


__all__ = ["router"]

