"""ai-service 身份验证与授权（与业务后端 JWT 契约一致）。

背景（审计 P0-1）：AI 侧历史上无身份校验，任何公网调用者都能上传/删除知识、
指定任意 ``tenant_id``。本模块提供：

- HS256 JWT 校验（与 backend ``yuzhuang.auth.secret`` 同密钥、同载荷契约）；
- 会话 Cookie（``yz_session``）兼容读取，支持浏览器同源调用；
- 角色白名单校验（知识上传/删除、营销生成、管理型查询）；
- 匿名请求的公共知识域解析（QA 仅可访问 global，且限流，见 ``app/ratelimit.py``）。

约定：``tenant_id`` 一律从<b>已验证身份</b>推导，绝不信任 ``X-Tenant-Id`` 头 / 表单值。
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import time
from dataclasses import dataclass, field
from typing import Iterable, Optional, Sequence

from fastapi import Request
from fastapi.responses import JSONResponse

from app.config import get_settings
from app.db.session import connection
from app.schemas.base import ApiResponse

# 与 backend application.yml 的 yuzhuang.auth.secret 默认值保持一致（仅开发/演示）；
# 生产必须通过 AUTH_JWT_SECRET 注入高熵密钥（backend 端启动会 fail-fast）。
DEV_JWT_SECRET = "yuzhuang-demo-jwt-secret-0123456789abcdef"

SESSION_COOKIE_NAME = "yz_session"

# 角色常量（与 backend UserRole 对齐）
ROLE_PLATFORM_ADMIN = "PLATFORM_ADMIN"
ROLE_GOVERNMENT = "GOVERNMENT"
ROLE_VILLAGE = "VILLAGE"
ROLE_COOPERATIVE = "COOPERATIVE"
ROLE_FARMER = "FARMER"
ROLE_CONSUMER = "CONSUMER"

# 可写知识库/发起营销的角色
KNOWLEDGE_WRITE_ROLES = (ROLE_COOPERATIVE, ROLE_VILLAGE, ROLE_PLATFORM_ADMIN)
# 可读知识库（含政府只读）的角色
KNOWLEDGE_READ_ROLES = (
    ROLE_COOPERATIVE,
    ROLE_VILLAGE,
    ROLE_PLATFORM_ADMIN,
    ROLE_GOVERNMENT,
)
# 公共知识域（匿名 QA 只允许访问该租户域）
PUBLIC_TENANT_ID = "global"


def _b64url_decode(data: str) -> bytes:
    padding = "=" * (-len(data) % 4)
    return base64.urlsafe_b64decode(data + padding)


def _b64url_encode(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


@dataclass(frozen=True)
class Principal:
    """已验证的调用方身份。"""

    user_id: Optional[int]
    username: str
    tenant_id: str
    role: str
    security_revision: int = 0
    session_fingerprint: str = field(default="", repr=False, compare=False)

    def has_role(self, roles: Iterable[str]) -> bool:
        return self.role in set(roles)


class AuthError(Exception):
    """认证/授权错误（携带 HTTP 状态与业务码）。"""

    def __init__(self, status_code: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code
        self.message = message


def jwt_secret() -> str:
    """生效的 JWT 密钥（未配置时回退开发默认值）。"""
    settings = get_settings()
    configured = settings.auth_jwt_secret or ""
    if settings.is_production and (
        not configured.strip() or configured == DEV_JWT_SECRET or len(configured.encode("utf-8")) < 32
    ):
        raise AuthError(503, "C5002", "身份验证配置不可用")
    return configured or DEV_JWT_SECRET


def create_token(
    username: str,
    role: str,
    tenant_id: str,
    *,
    user_id: int = 1,
    security_revision: int = 0,
    display_name: str = "",
    expire_seconds: int = 3600,
    secret: Optional[str] = None,
) -> str:
    """签发 HS256 JWT（与 backend 契约一致；供本地联调 / 测试使用）。"""
    now = int(time.time())
    header = {"alg": "HS256", "typ": "JWT"}
    payload = {
        "sub": username,
        "userId": user_id,
        "securityRevision": security_revision,
        "tenantId": tenant_id,
        "role": role,
        "displayName": display_name or username,
        "iat": now,
        "exp": now + expire_seconds,
    }
    signing_input = (
        _b64url_encode(json.dumps(header, separators=(",", ":")).encode("utf-8"))
        + "."
        + _b64url_encode(json.dumps(payload, separators=(",", ":")).encode("utf-8"))
    )
    key = (secret if secret is not None else jwt_secret()).encode("utf-8")
    signature = hmac.new(key, signing_input.encode("ascii"), hashlib.sha256).digest()
    return signing_input + "." + _b64url_encode(signature)


def parse_token(token: str, *, secret: Optional[str] = None) -> Principal:
    """校验并解析 JWT；无效/过期抛 :class:`AuthError`。"""
    if not token:
        raise AuthError(401, "A1002", "未携带访问令牌")
    parts = token.split(".")
    if len(parts) != 3 or not token.isascii() or len(token) > 8192:
        raise AuthError(401, "A1002", "令牌格式非法")
    signing_input = f"{parts[0]}.{parts[1]}"
    key = (secret if secret is not None else jwt_secret()).encode("utf-8")
    expected = hmac.new(key, signing_input.encode("ascii"), hashlib.sha256).digest()
    try:
        actual = _b64url_decode(parts[2])
        if _b64url_encode(actual) != parts[2]:
            raise ValueError("Noncanonical encoding")
    except Exception as exc:  # noqa: BLE001
        raise AuthError(401, "A1002", "令牌签名编码非法") from exc
    if not hmac.compare_digest(expected, actual):
        raise AuthError(401, "A1002", "令牌签名无效")
    try:
        header = json.loads(_b64url_decode(parts[0]).decode("utf-8"))
        payload = json.loads(_b64url_decode(parts[1]).decode("utf-8"))
    except (UnicodeError, ValueError, RecursionError) as exc:
        raise AuthError(401, "A1002", "会话格式无效") from exc
    if not isinstance(header, dict) or header.get("alg") != "HS256" or not isinstance(payload, dict):
        raise AuthError(401, "A1002", "会话格式无效")
    exp = payload.get("exp")
    if type(exp) is not int or exp <= time.time():
        raise AuthError(401, "A1002", "会话已过期")
    if (any(not isinstance(payload.get(k), str) or not payload[k].strip()
            for k in ("sub", "role", "tenantId"))
            or any(type(payload.get(k)) is not int or not 0 <= payload[k] < 2**63
                   for k in ("userId", "securityRevision"))):
        raise AuthError(401, "A1002", "请重新登录")
    return Principal(
        user_id=payload["userId"], username=payload["sub"], tenant_id=payload["tenantId"],
        role=payload["role"], security_revision=payload["securityRevision"],
        session_fingerprint=hashlib.sha256(signing_input.encode("ascii")).hexdigest(),
    )


def _cookie(request: Request, name: str, status: int, code: str) -> str | None:
    # Do not let dictionary parsing silently choose between multiple browser scopes.
    values = [
        pair.partition("=")[2].strip()
        for raw in request.headers.getlist("cookie") for pair in raw.split(";")
        if pair.partition("=")[0].strip() == name
    ]
    if not values:
        return None
    if len(values) != 1 or not values[0] or any(c.isspace() for c in values[0]):
        raise AuthError(status, code, "请刷新页面后重新登录")
    return values[0]


def extract_token(request: Request) -> Optional[str]:
    """Fail closed on an incomplete or conflicting session."""
    values = request.headers.getlist("authorization")
    cookie = _cookie(request, SESSION_COOKIE_NAME, 401, "A1002")
    if len(values) > 1:
        raise AuthError(401, "A1002", "请重新登录")
    if not values:
        return cookie
    scheme, _, token = values[0].partition(" ")
    token = token.strip()
    if scheme.lower() != "bearer" or not token or (cookie is not None and cookie != token):
        raise AuthError(401, "A1002", "请重新登录")
    return token


def _check_csrf(request: Request) -> None:
    if request.method in {"GET", "HEAD", "OPTIONS"} or _cookie(
        request, SESSION_COOKIE_NAME, 401, "A1002"
    ) is None:
        return
    cookie = _cookie(request, "yz_csrf", 403, "A1003")
    proofs = request.headers.getlist("X-CSRF-Token")
    proof = proofs[0] if len(proofs) == 1 else None
    if (not cookie or not proof or not cookie.isascii() or not proof.isascii()
            or not hmac.compare_digest(cookie, proof)):
        raise AuthError(403, "A1003", "请刷新页面后重试")


_SESSION_SQL = """
SELECT must_change_password FROM v_active_session
WHERE user_id = %s AND username = %s AND tenant_id = %s AND role = %s AND security_revision = %s
AND NOT EXISTS (SELECT 1 FROM t_revoked_session WHERE fingerprint = %s)
"""


async def require_active(principal: Principal) -> None:
    try:
        async with connection() as conn:
            cursor = await conn.execute(_SESSION_SQL, (
                principal.user_id, principal.username, principal.tenant_id, principal.role,
                principal.security_revision, principal.session_fingerprint,
            ))
            row = await cursor.fetchone()
    except Exception as exc:
        raise AuthError(503, "C5002", "会话状态暂不可用") from exc
    if not row:
        raise AuthError(401, "A1002", "请重新登录")
    if row.get("must_change_password") is not False:
        raise AuthError(403, "A1003", "请先修改初始密码")


async def optional_principal(request: Request) -> Optional[Principal]:
    """Only a genuinely absent session may use the anonymous public fallback."""
    token = extract_token(request)
    if token is None:
        return None
    principal = parse_token(token)
    _check_csrf(request)
    await require_active(principal)
    return principal


async def resolve_principal(request: Request, allowed_roles: Sequence[str]) -> Principal:
    principal = await optional_principal(request)
    if not principal:
        raise AuthError(401, "A1002", "未登录或登录已过期")
    if allowed_roles and not principal.has_role(allowed_roles):
        raise AuthError(403, "A1003", "无权限访问该资源")
    return principal


def error_response(exc: AuthError, request_id: str) -> JSONResponse:
    """把 :class:`AuthError` 转换为统一错误包裹响应。"""
    payload = ApiResponse.fail(code=exc.code, message=exc.message, request_id=request_id)
    return JSONResponse(status_code=exc.status_code, content=payload.model_dump(mode="json"))


__all__ = [
    "AuthError",
    "Principal",
    "create_token",
    "error_response",
    "extract_token",
    "jwt_secret",
    "optional_principal",
    "parse_token",
    "resolve_principal",
    "PUBLIC_TENANT_ID",
    "KNOWLEDGE_READ_ROLES",
    "KNOWLEDGE_WRITE_ROLES",
    "ROLE_COOPERATIVE",
    "ROLE_GOVERNMENT",
    "ROLE_PLATFORM_ADMIN",
    "ROLE_VILLAGE",
    "SESSION_COOKIE_NAME",
]
