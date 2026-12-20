"""Synthetic only. No external identity database or production signing material."""
import asyncio
import hashlib
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from starlette.requests import Request

from app import auth


def request(**headers):
    return Request({"type": "http", "method": "POST", "path": "/",
                    "headers": [(k.encode(), v.encode()) for k, v in headers.items()]})


def stub(monkeypatch, row):
    result = SimpleNamespace(fetchone=AsyncMock(return_value=row))
    conn = SimpleNamespace(execute=AsyncMock(return_value=result))

    @asynccontextmanager
    async def connection():
        yield conn

    monkeypatch.setattr(auth, "connection", connection)
    return conn


def caller(monkeypatch):
    monkeypatch.setattr(auth, "jwt_secret", lambda: "x" * 48)
    return auth.create_token("fixture", "VILLAGE", "shop-a", user_id=12, security_revision=7)


def test_signed_identity_bound_to_active_session(monkeypatch):
    token = caller(monkeypatch)
    conn = stub(monkeypatch, {"must_change_password": False})
    p = asyncio.run(auth.resolve_principal(request(authorization="Bearer " + token), ["VILLAGE"]))
    assert p.security_revision == 7 and p.user_id == 12
    sql, args = conn.execute.await_args.args
    assert "v_active_session" in sql and "password_hash" not in sql
    fingerprint = hashlib.sha256(token.rsplit(".", 1)[0].encode("ascii")).hexdigest()
    assert "t_revoked_session" in sql and "NOT EXISTS" in sql
    assert args == (12, "fixture", "shop-a", "VILLAGE", 7, fingerprint)
    assert token not in args and fingerprint not in repr(p)


@pytest.mark.parametrize("row,code", [(None, 401), ({"must_change_password": True}, 403)])
def test_server_side_revocation_and_first_change(monkeypatch, row, code):
    token = caller(monkeypatch)
    stub(monkeypatch, row)
    with pytest.raises(auth.AuthError) as error:
        asyncio.run(auth.optional_principal(request(authorization="Bearer " + token)))
    assert error.value.status_code == code


def test_no_public_fallback_on_outage_or_ambiguous_identity(monkeypatch):
    token = caller(monkeypatch)
    conn = stub(monkeypatch, None)
    conn.execute.side_effect = RuntimeError("private-marker")
    assert asyncio.run(auth.optional_principal(request())) is None
    conn.execute.assert_not_awaited()
    for req, code in [
        (request(authorization="Bearer " + token), 503),
        (request(authorization="Bearer " + token, cookie="yz_session=other"), 401),
        (request(authorization="Bearer "), 401),
        (request(authorization="invalid"), 401),
        (request(cookie="yz_session="), 401),
    ]:
        with pytest.raises(auth.AuthError) as error:
            asyncio.run(auth.optional_principal(req))
        assert error.value.status_code == code
        assert "private-marker" not in str(error.value)


def test_cookie_writes_need_matching_request_proof(monkeypatch):
    token = caller(monkeypatch)
    stub(monkeypatch, {"must_change_password": False})
    cookie = "yz_session=" + token + "; yz_csrf=fixture"
    for proof in ["", "different"]:
        with pytest.raises(auth.AuthError) as error:
            asyncio.run(auth.resolve_principal(
                request(cookie=cookie, **{"x-csrf-token": proof}), ["VILLAGE"]))
        assert error.value.status_code == 403
    p = asyncio.run(auth.resolve_principal(
        request(cookie=cookie, **{"x-csrf-token": "fixture"}), ["VILLAGE"]))
    assert p.tenant_id == "shop-a"


def test_production_does_not_use_the_demo_default(monkeypatch):
    monkeypatch.setattr(auth, "get_settings", lambda: SimpleNamespace(
        auth_jwt_secret="", is_production=True))
    with pytest.raises(auth.AuthError) as error:
        auth.jwt_secret()
    assert error.value.status_code == 503



def test_cookie_and_header_values_must_be_unambiguous(monkeypatch):
    token = caller(monkeypatch)
    db = stub(monkeypatch, {"must_change_password": False})
    raw = "yz_session=" + token + "; yz_csrf=p"
    for extra, code in (("; yz_session=" + token, 401), ("; yz_csrf=p", 403), ("", 403)):
        req = request(cookie=raw + extra, **{"x-csrf-token": "p"})
        if not extra:
            req.scope["headers"].append((b"x-csrf-token", b"p"))
        with pytest.raises(auth.AuthError) as exc:
            asyncio.run(auth.optional_principal(req))
        assert exc.value.status_code == code
    db.execute.assert_not_awaited()
