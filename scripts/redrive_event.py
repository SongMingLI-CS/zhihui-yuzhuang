"""Reconcile one verified event in an explicitly identified isolated PostgreSQL cluster.

Inspect first. The operator confirms the incident and missing delivery separately.
This tool never writes a business order, creates a new event or talks to Redis.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re

from pg_rehearsal import NAME, connect, validate_names

REASONS = {"PUBLISHED": "stream_lost", "FAILED": "retry_exhausted"}
EVENTS = frozenset({"ORDER_CREATED", "ORDER_PAID", "ORDER_CANCELLED"})


def unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("ambiguous payload")
    return result


def identity(db, event_id: int, tenant: str, lock: bool) -> tuple:
    # The lock serializes with DeliveryLedger. Claims and redrives share the same row.
    row = db.execute(
        """SELECT tenant_id,aggregate_type,aggregate_id,event_type,payload,status,
                  delivery_generation,retry_count,stream_id,published_at,created_at
             FROM public.t_outbox_event
            WHERE id=%s AND tenant_id=%s AND instance_id IS NULL AND lease_until IS NULL
              AND claimed_at IS NULL AND next_attempt_at IS NULL"""
        + (" FOR UPDATE" if lock else ""),
        (event_id, tenant),
    ).fetchone()
    if not row:
        raise ValueError("unavailable")
    shop, kind, number, event, raw, status, generation, retries, stream, published, _ = row
    if kind != "ORDER" or event not in EVENTS or generation < 1 or status not in REASONS:
        raise ValueError("not eligible")
    if status == "PUBLISHED":
        if not published or not re.fullmatch(r"[0-9]{1,20}-[0-9]{1,20}", stream or ""):
            raise ValueError("incomplete publication")
    elif retries <= 0 or stream is not None or published is not None:
        raise ValueError("incorrect failure")
    if not isinstance(raw, str) or len(raw) > 65536:
        raise ValueError("invalid event")
    data = json.loads(raw, object_pairs_hook=unique)
    if not isinstance(data, dict) or (data.get("tenantId"), data.get("orderNo"), data.get("eventType")) != (
            shop, number, event):
        raise ValueError("invalid event")
    if not db.execute("SELECT 1 FROM public.t_order WHERE tenant_id=%s AND order_no=%s",
                      (shop, number)).fetchone():
        raise ValueError("missing order")
    if db.execute("SELECT 1 FROM public.t_event_inbox WHERE event_id=%s", (event_id,)).fetchone():
        raise ValueError("already reconciled")
    digest = hashlib.sha256(json.dumps([event_id, *row], separators=(",", ":"), default=str).encode()).hexdigest()
    return status, generation, digest, retries, stream, published


def execute(args):
    apply = args.action == "redrive"
    validate_names(args.source)
    if (not 1 <= args.port <= 65535 or not re.fullmatch(r"[0-9]{1,20}", args.cluster_id)
            or not re.fullmatch(NAME, args.user) or not 0 < args.event_id < 2**63
            or not re.fullmatch(r"[a-zA-Z0-9_.-]{1,64}", args.tenant)):
        raise ValueError("invalid destination")
    if apply and (not args.approved_isolated_redrive or not re.fullmatch(r"[A-Z][A-Z0-9_-]{4,63}",args.ticket)
                  or not re.fullmatch(r"[0-9a-f]{64}", args.expected_sha256)):
        raise ValueError("invalid approval")
    for key in ("PGHOST","PGHOSTADDR","PGPORT","PGDATABASE","PGUSER","PGSERVICE","PGSERVICEFILE",
                "PGOPTIONS","PGTARGETSESSIONATTRS","PGLOADBALANCEHOSTS","PGSYSCONFDIR"):
        os.environ.pop(key, None)
    with connect(args, args.source) as db, db.transaction():
        if not apply:
            db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        principal = db.execute("""SELECT session_user, current_user, rolsuper
            FROM pg_roles WHERE rolname = session_user""").fetchone()
        if principal != (args.user, args.user, False):
            raise ValueError("dedicated operator required")
        status, generation, digest, retries, stream, published = identity(
            db, args.event_id, args.tenant, apply)
        if not apply:
            return {"status":"review_required", "previous":status, "generation":generation,
                    "sha256":digest, "reason":REASONS[status]}
        if (generation != args.expected_generation or digest != args.expected_sha256
                or args.reason != REASONS[status]):
            raise ValueError("stale decision")
        changed = db.execute("""UPDATE public.t_outbox_event SET status='PENDING',
                    retry_count=0, stream_id=NULL, published_at=NULL, next_attempt_at=NULL
                WHERE id=%s AND tenant_id=%s AND delivery_generation=%s AND status=%s""",
                (args.event_id,args.tenant,generation,status))
        if changed.rowcount != 1:
            raise ValueError("stale event")
        audit = db.execute("""INSERT INTO public.t_event_redrive
               (event_id,delivery_generation,tenant_id,previous_status,previous_stream_id,
                previous_retries,previous_published_at,event_sha256,actor,ticket,reason)
               VALUES (%s,%s,%s,%s,%s,%s,%s,%s,session_user,%s,%s)""",
               (args.event_id,generation,args.tenant,status,stream,retries,published,digest,args.ticket,args.reason))
        if audit.rowcount != 1:
            raise ValueError("missing audit")
    return {"status":"queued", "delivered":False}


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    sub = parser.add_subparsers(dest="action", required=True)
    for operation in ("inspect","redrive"):
        cmd = sub.add_parser(operation, allow_abbrev=False)
        cmd.add_argument("--source",required=True)
        cmd.add_argument("--port",type=int,required=True)
        cmd.add_argument("--cluster-id",required=True)
        cmd.add_argument("--user",required=True)
        cmd.add_argument("--tenant",required=True)
        cmd.add_argument("--event-id",type=int,required=True)
        if operation=="redrive":
            cmd.add_argument("--reason",choices=list(REASONS.values()),required=True)
            cmd.add_argument("--expected-generation",type=int,required=True)
            cmd.add_argument("--expected-sha256",required=True)
            cmd.add_argument("--ticket",required=True)
            cmd.add_argument("--approved-isolated-redrive",action="store_true",required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(execute(args)))
        return 0
    except Exception as exc:
        print(json.dumps({"status":"stopped", "kind":type(exc).__name__}))
        return 1


if __name__=="__main__":
    raise SystemExit(main())
