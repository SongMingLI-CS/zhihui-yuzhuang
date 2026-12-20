"""Seed one immutable three-product test fixture in a dedicated, local, empty database.

Use the migration owner's temporary lab account. The application never runs this file.
No credentials, users, policies, documents, orders or payment records are seeded.
"""
from __future__ import annotations

import argparse
import json
import re

from pg_rehearsal import NAME, connect

CATALOG = (
    (1001, "SKU1001", "合成样品一", 68, 20, 0, "ON_SALE"),
    (1002, "SKU1002", "合成样品二", 12, 20, 0, "ON_SALE"),
    (1003, "SKU1003", "合成样品三", 23, 20, 0, "ON_SALE"),
)
TENANT_NAME = "隔离测试店铺"


def prepare(args) -> str:
    if (not args.approved_synthetic_fixture
            or not re.fullmatch(r"fixture_yz_[0-9a-f]{12,24}", args.source)
            or not re.fullmatch(r"[0-9]{1,20}", args.cluster_id)
            or not 1 <= args.port <= 65535 or not re.fullmatch(NAME, args.user)
            or not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", args.tenant)
            or args.tenant.lower() == "global"):
        raise ValueError("not an approved isolated test target")
    with connect(args, args.source) as db, db.transaction():
        db.execute("SET LOCAL search_path = pg_catalog")
        db.execute("""LOCK TABLE public.t_tenant, public.t_product_sku, public.t_order,
                      public.t_order_item, public.t_outbox_event, public.t_user IN EXCLUSIVE MODE""")
        history = db.execute("""SELECT version, type, success FROM public.flyway_schema_history
                                WHERE version IS NOT NULL ORDER BY installed_rank""").fetchall()
        if history != [(str(i), "SQL", True) for i in range(1, 11)]:
            raise ValueError("expected a new, fully migrated V10 lab")
        if db.execute("""SELECT EXISTS (SELECT 1 FROM public.t_user)
                           OR EXISTS (SELECT 1 FROM public.t_order)
                           OR EXISTS (SELECT 1 FROM public.t_order_item)
                           OR EXISTS (SELECT 1 FROM public.t_outbox_event)
                           OR EXISTS (SELECT 1 FROM public.t_event_inbox)
                           OR EXISTS (SELECT 1 FROM public.t_event_quarantine)
                           OR EXISTS (SELECT 1 FROM public.t_event_redrive)""").fetchone()[0]:
            raise ValueError("lab has already been used")
        shops, skus = db.execute("""SELECT (SELECT count(*) FROM public.t_tenant),
                                         (SELECT count(*) FROM public.t_product_sku)""").fetchone()
        if (shops, skus) == (0, 0):
            # Refuse a reused sequence. RESTART and the inserted rows roll back together.
            initial = db.execute("""SELECT last_value, start_value, increment_by FROM pg_catalog.pg_sequences
                WHERE schemaname='public' AND sequencename='t_product_sku_id_seq'""").fetchone()
            if initial != (None, 1, 1):
                raise ValueError("unexpected identity state")
            db.execute("ALTER TABLE public.t_product_sku ALTER COLUMN id RESTART WITH 1004")
            db.execute("""INSERT INTO public.t_tenant(tenant_id, name, tenant_type)
                           VALUES (%s,%s,'VILLAGE')""", (args.tenant, TENANT_NAME))
            for row in CATALOG:
                db.execute("""INSERT INTO public.t_product_sku
                    (tenant_id,id,sku_code,spu_name,price,stock,version,status)
                    VALUES (%s,%s,%s,%s,%s,%s,%s,%s)""", (args.tenant, *row))
            result = "created"
        elif (shops, skus) == (1, len(CATALOG)):
            result = "unchanged"
        else:
            raise ValueError("unexpected catalog")
        if not db.execute("""SELECT 1 FROM public.t_tenant
            WHERE tenant_id=%s AND name=%s AND tenant_type='VILLAGE' AND status='ACTIVE'""",
                          (args.tenant, TENANT_NAME)).fetchone():
            raise ValueError("tenant mismatch")
        rows = db.execute("""SELECT id,sku_code,spu_name,price,stock,version,status FROM public.t_product_sku
                              WHERE tenant_id=%s ORDER BY id""", (args.tenant,)).fetchall()
        if tuple(rows) != CATALOG:
            raise ValueError("never overwrite a changed catalog")
        return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    for flag in ("source", "cluster-id", "user", "tenant"):
        parser.add_argument("--" + flag, required=True)
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--approved-synthetic-fixture", action="store_true", required=True)
    args = parser.parse_args()
    try:
        status = prepare(args)
    except Exception:
        print(json.dumps({"status": "stopped", "reason": "check isolated V10 target and empty lab"}))
        return 1
    print(json.dumps({"status": status, "skus": len(CATALOG), "users_created": 0}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
