"""健康检查路由：``GET /ai/v1/healthz``（探针内对 PostgreSQL 执行一次真实 ping）。"""

from __future__ import annotations

import logging
import time
from typing import Optional

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from app import __version__
from app.auth import KNOWLEDGE_READ_ROLES, AuthError, error_response, resolve_principal
from app.capabilities import capabilities_payload
from app.config import get_settings
from app.db.session import connection, ping
from app.rag.visibility import APPROVED_CHUNK
from app.schemas.base import ApiResponse, new_request_id, utc_now_ms

logger = logging.getLogger(__name__)
settings = get_settings()

router = APIRouter(tags=["health"])


class HealthData(BaseModel):
    """健康检查载荷。"""

    service: str = Field(..., description="服务名")
    status: str = Field(default="ok", description="整体健康状态")
    database: str = Field(..., description="数据库连通状态：connected / unavailable")
    latencyMs: Optional[int] = Field(default=None, description="本次数据库 ping 耗时（毫秒）")
    version: str = Field(..., description="服务版本")


@router.get("/healthz", summary="健康检查（含 PostgreSQL ping）")
async def healthz(request: Request) -> JSONResponse:
    """探针：校验一次 Postgres ping，连通返回 HTTP 200 且 database=connected。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    started = time.perf_counter()
    try:
        await ping()
    except Exception as exc:  # noqa: BLE001 - 探针需要捕获一切数据库异常
        latency_ms = int((time.perf_counter() - started) * 1000)
        logger.warning("health_database_failed request_id=%s type=%s", request_id, type(exc).__name__)
        payload = ApiResponse.fail(
            code="A5000",
            message="database unavailable",
            request_id=request_id,
        )
        return JSONResponse(status_code=503, content=payload.model_dump(mode="json"))

    latency_ms = int((time.perf_counter() - started) * 1000)
    data = HealthData(
        service=settings.app_name,
        status="ok",
        database="connected",
        latencyMs=latency_ms,
        version=__version__,
    )
    payload = ApiResponse.ok(data=data, request_id=request_id, message="数据库连通正常")
    return JSONResponse(status_code=200, content=payload.model_dump(mode="json"))


# ============================================================
# 阶段 F：liveness / readiness / capabilities 分离
# ============================================================


class ReadinessChecks(BaseModel):
    """readiness 各项检查结果（不含任何密钥）。"""

    database: str = Field(description="connected / unavailable")
    embedding: str = Field(description="REAL / MOCK / UNAVAILABLE")
    llm: str = Field(description="REAL / MOCK / UNAVAILABLE")
    knowledgeDocs: Optional[int] = Field(default=None, description="各租户已审核且切片版本匹配的文档数（不可查时为 null）")
    knowledgeEmpty: Optional[bool] = Field(default=None, description="知识库是否为空（影响问答可用性）")
    appEnv: str = Field(description="运行环境")
    demoMode: bool = Field(description="演示开关")
    providerReachability: str = "not_probed"
    answerReadiness: str = "unavailable"


@router.get("/livez", summary="存活探针（进程是否运行，不依赖外部依赖）")
async def livez(request: Request) -> JSONResponse:
    """liveness：进程存活即 200，用于容器 restart 判定。"""
    payload = ApiResponse.ok(
        data={"status": "alive", "service": settings.app_name, "version": __version__},
        message="进程存活", request_id=request.state.request_id,
    )
    return JSONResponse(status_code=200, content=payload.model_dump(mode="json"))


@router.get("/readyz", summary="就绪探针（数据库 + AI 真实能力 + 知识库基础状态）")
async def readyz(request: Request) -> JSONResponse:
    """校验数据库和已配置能力，不产生付费调用。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    reasons: list[str] = []

    # 1) 数据库
    database = "connected"
    try:
        await ping()
    except Exception:  # noqa: BLE001
        database = "unavailable"
        reasons.append("database unavailable")

    # 2) AI 能力（真实/降级/不可用）
    payload_caps = capabilities_payload(settings)
    embedding_mode = str(payload_caps["embedding"]["mode"])
    llm_mode = str(payload_caps["llm"]["mode"])
    if embedding_mode == "UNAVAILABLE":
        reasons.append(payload_caps["embedding"]["detail"])
    if llm_mode == "UNAVAILABLE":
        reasons.append(payload_caps["llm"]["detail"])

    # 3) 空库仍可管理。查不到版本登记表时禁止宣称系统已就绪。
    knowledge_docs: Optional[int] = None
    knowledge_empty: Optional[bool] = None
    if database == "connected":
        try:
            from app.db.init_tables import KNOWLEDGE_CHUNK_TABLE  # noqa: PLC0415
            async with connection() as conn:  # noqa: PLC0415
                async with conn.cursor() as cur:
                    await cur.execute("SELECT id, review_status, published_at, approved_sha256, "
                                      "published_by, publication_note FROM t_marketing_task WHERE FALSE")
                    await cur.execute("SELECT intent_key, request_sha256, task_id FROM t_marketing_generation WHERE FALSE")
                    await cur.execute("SELECT tenant_id, version, content_sha256 FROM t_knowledge_doc_version WHERE FALSE")
                    # Verify read permission and V7 projection without fetching any account data.
                    await cur.execute("SELECT security_revision, must_change_password FROM v_active_session WHERE FALSE")
                    # CREATE TABLE IF NOT EXISTS cannot retrofit a changed vector dimension.
                    # Resolve the same relation as retrieval and require the extension's actual type.
                    await cur.execute(
                        """SELECT a.atttypmod AS vector_dimension
                             FROM pg_catalog.pg_attribute AS a
                             JOIN pg_catalog.pg_type AS t ON t.oid = a.atttypid
                             JOIN pg_catalog.pg_depend AS d
                               ON d.classid = 'pg_catalog.pg_type'::regclass AND d.objid = t.oid
                              AND d.refclassid = 'pg_catalog.pg_extension'::regclass AND d.deptype = 'e'
                             JOIN pg_catalog.pg_extension AS x ON x.oid = d.refobjid
                            WHERE a.attrelid = to_regclass(%s) AND a.attname = 'embedding'
                              AND a.attnum > 0 AND NOT a.attisdropped
                              AND t.typname = 'vector' AND x.extname = 'vector'""",
                        (KNOWLEDGE_CHUNK_TABLE,),
                    )
                    column = await cur.fetchone()
                    if not column or column["vector_dimension"] != settings.embedding_dim:
                        raise ValueError("vector schema mismatch")
                    await cur.execute(
                        f"""SELECT COUNT(DISTINCT (c.tenant_id, c.doc_title))::int AS docs
                            FROM {KNOWLEDGE_CHUNK_TABLE} AS c WHERE {APPROVED_CHUNK}"""
                    )
                    row = await cur.fetchone()
                    knowledge_docs = int(row["docs"]) if row else 0
                    knowledge_empty = knowledge_docs == 0
        except Exception as exc:  # noqa: BLE001
            reasons.append("application schema unavailable")
            logger.warning("readiness_knowledge_failed request_id=%s type=%s", request_id, type(exc).__name__)

    checks = ReadinessChecks(
        database=database,
        embedding=embedding_mode,
        llm=llm_mode,
        knowledgeDocs=knowledge_docs,
        knowledgeEmpty=knowledge_empty,
        appEnv=settings.app_env,
        demoMode=settings.demo_mode,
        answerReadiness=("unavailable" if reasons or not knowledge_docs else
                         "demo" if "MOCK" in (llm_mode,embedding_mode) else "configured_unverified"),
    )
    ready = database == "connected" and not reasons
    if not ready:
        content = {
            "code": "A5004",
            "message": "；".join(reasons) or "readiness 未通过",
            "data": checks.model_dump(mode="json"),
            "timestamp": utc_now_ms(),
            "requestId": request_id,
        }
        return JSONResponse(status_code=503, content=content)

    ok_payload = ApiResponse.ok(data=checks, request_id=request_id, message="AI 管理接口就绪，供应方连通性未探测")
    return JSONResponse(status_code=200, content=ok_payload.model_dump(mode="json"))


@router.get("/capabilities", summary="AI 能力状态（需登录；不含密钥）")
async def capabilities(request: Request) -> JSONResponse:
    """返回 LLM / Embedding 是否已配置、当前模式与模型名，便于运维确认自配置结果。"""
    request_id = getattr(request.state, "request_id", None) or new_request_id()
    try:
        await resolve_principal(request, KNOWLEDGE_READ_ROLES)
    except AuthError as exc:
        return error_response(exc, request_id)
    ok_payload = ApiResponse.ok(data=capabilities_payload(settings), request_id=request_id)
    return JSONResponse(status_code=200, content=ok_payload.model_dump(mode="json"))
