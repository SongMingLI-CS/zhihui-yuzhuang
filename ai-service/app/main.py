"""智汇于庄 · ai-service FastAPI 入口。

挂载 / 装配：
- ``GET /ai/v1/healthz`` —— 健康检查（含 PostgreSQL ping）
- 请求级链路 ID（``X-Request-Id`` / body 内 requestId）
- 启动 / 关闭时管理 PostgreSQL(pgvector) 连接池
"""

from __future__ import annotations

import logging
from app.capacity import RequestLimits
from fastapi.exceptions import RequestValidationError
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException

from app import __version__
from app.api.health import router as health_router
from app.api.knowledge import router as knowledge_router
from app.api.marketing import router as marketing_router
from app.api.qa import router as qa_router
from app.config import get_settings
from app.db.init_tables import init_knowledge_chunk_table
from app.db.marketing_tables import init_marketing_task_table
from app.db.session import close_pool, open_pool
from app.schemas.base import ApiResponse

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger(__name__)
# Default HTTP and driver messages can contain destinations, request paths or query text.
for dependency in ("httpx","httpcore","openai","psycopg","psycopg.pool","pypdf","uvicorn.access"):
    logging.getLogger(dependency).setLevel(logging.CRITICAL+1)

settings = get_settings()


@asynccontextmanager
async def lifespan(app: FastAPI):
    """启动时打开连接池；关闭时优雅释放。"""
    logger.info("startup")
    try:
        await open_pool()
        if not settings.is_production:
            await init_knowledge_chunk_table()
            await init_marketing_task_table()
    except Exception as exc:  # noqa: BLE001
        # 数据库暂不可达时不阻断进程启动：/healthz 会返回 503，
        # 待数据库恢复后调用方可继续使用连接池。
        logger.error("pool_unavailable type=%s", type(exc).__name__)
    try:
        yield
    finally:
        try:
            await close_pool()
        except Exception as exc:
            logger.error("pool_close_failed type=%s", type(exc).__name__)
            # ASGI servers print the exception chain on failed shutdown.
            raise RuntimeError("database pool shutdown failed") from None
        logger.info("ai-service 已停止")


app = FastAPI(
    title="智汇于庄 · AI 服务",
    description="农技 / 政策 RAG 检索问答 + DeepSeek 多智能体（对接契约 docs/api-spec.yaml）",
    version=__version__,
    lifespan=lifespan,
    docs_url=f"{settings.api_prefix}/docs",
    redoc_url=f"{settings.api_prefix}/redoc",
    openapi_url=f"{settings.api_prefix}/openapi.json",
)


app.add_middleware(RequestLimits, prefix=settings.api_prefix)


@app.exception_handler(HTTPException)
async def http_error(request: Request, exc: HTTPException) -> JSONResponse:
    """Keep framework errors traceable without reflecting arbitrary details or headers."""
    code, message = {
        401: ("A1002", "请重新登录"),
        403: ("A1003", "无权访问该资源"),
        404: ("A1004", "请求的资源不存在"),
        405: ("A1001", "请求方式不受支持"),
    }.get(exc.status_code, ("A5001", "服务暂不可用") if exc.status_code >= 500
          else ("A1001", "请求参数不符合要求"))
    payload = ApiResponse.fail(code=code, message=message, request_id=request.state.request_id)
    headers = {}
    if exc.status_code == 405 and exc.headers:
        methods = [method.strip() for method in exc.headers.get("Allow", "").split(",")]
        if set(methods) <= {"GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE"}:
            headers["Allow"] = ", ".join(methods)
    return JSONResponse(status_code=exc.status_code, content=payload.model_dump(mode="json"), headers=headers)


@app.exception_handler(RequestValidationError)
async def invalid_request(request: Request, exc: RequestValidationError) -> JSONResponse:
    payload = ApiResponse.fail(
        code="A1001", message="请求参数不符合要求", request_id=request.state.request_id,
    )
    return JSONResponse(status_code=422, content=payload.model_dump(mode="json"))


@app.get("/", summary="服务信息", include_in_schema=False)
async def root(request: Request) -> JSONResponse:
    payload = ApiResponse.ok(
        request_id=request.state.request_id,
        data={
            "service": settings.app_name,
            "version": __version__,
            "docs": f"{settings.api_prefix}/docs",
            "health": f"{settings.api_prefix}/healthz",
        }
    )
    return JSONResponse(content=payload.model_dump(mode="json"))


# 挂载业务路由（前缀 /ai/v1 与 docs/api-spec.yaml 的 ai servers 对齐）
app.include_router(health_router, prefix=settings.api_prefix)
app.include_router(qa_router, prefix=settings.api_prefix)
app.include_router(knowledge_router, prefix=settings.api_prefix)
app.include_router(marketing_router, prefix=settings.api_prefix)
