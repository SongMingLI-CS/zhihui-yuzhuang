"""Offline rehearsal for controlled, local PostgreSQL clusters.

A restore always creates a new labelled database. No service, source, cache or
retention lifecycle is changed. Use a dedicated isolated target cluster and
independently approved media. This is not an automatic cutover utility.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from datetime import datetime,timezone

LOCAL = "127.0.0.1"
NAME = r"[a-z_][a-z_0-9]{0,62}"
TARGET = r"yz_restore_[0-9a-f]{12,24}"
# No addresses, tokens, questions, drafts or personal information in reports.
CHECKS = {
    "orders": "SELECT status, fulfillment_status, count(*), coalesce(sum(total_amount),0)::text FROM t_order GROUP BY 1,2 ORDER BY 1,2",
    "lines": "SELECT count(*), coalesce(sum(quantity),0), coalesce(sum(subtotal),0)::text FROM t_order_item",
    "stock": "SELECT count(*), coalesce(sum(stock),0), coalesce(sum(version),0) FROM t_product_sku",
    "outbox": "SELECT status, count(*), max(id), sum(retry_count) FROM t_outbox_event GROUP BY 1 ORDER BY 1",
    "unmatchedLines": "SELECT count(*) FROM t_order_item i LEFT JOIN t_order o USING(order_no) WHERE o.id IS NULL",
    "amountMismatch": """SELECT count(*) FROM t_order o LEFT JOIN
        (SELECT order_no,sum(subtotal) total FROM t_order_item GROUP BY 1) i USING(order_no)
        WHERE i.total IS DISTINCT FROM o.total_amount""",
    "orphanEvents": """SELECT count(*) FROM t_outbox_event e LEFT JOIN t_order o
        ON e.aggregate_id=o.order_no AND e.tenant_id=o.tenant_id
        WHERE e.aggregate_type='ORDER' AND o.id IS NULL""",
    "missingSku": """SELECT count(*) FROM t_order_item i LEFT JOIN t_product_sku p
        ON p.id=i.sku_id WHERE p.id IS NULL""",
    "inventoryAnomalies":"SELECT count(*) FROM t_product_sku WHERE stock<0",
    "invalidLines":"""SELECT count(*) FROM t_order_item i JOIN t_order o USING(order_no)
        JOIN t_product_sku p ON p.id=i.sku_id
        WHERE i.quantity<=0 OR i.subtotal<>i.unit_price*i.quantity
           OR p.tenant_id NOT IN (o.tenant_id, 'global')""",
    "invalidPayments":"""SELECT count(*) FROM t_order
        WHERE num_nonnulls(paid_at,pay_channel,pay_trade_no) NOT IN (0,3)
           OR btrim(pay_channel)='' OR btrim(pay_trade_no)=''
           OR (paid_at IS NOT NULL AND status NOT IN ('PROCESSING','COMPLETED'))
           OR (paid_at IS NULL AND status IN ('PROCESSING','COMPLETED'))""",
    # Re-delivery reuses an event row. It must never create a second business event.
    "orderEventMismatch":"""SELECT count(*) FROM t_order o LEFT JOIN (
          SELECT tenant_id,aggregate_id,
                 count(*) FILTER (WHERE event_type='ORDER_CREATED') AS created,
                 count(*) FILTER (WHERE event_type='ORDER_PAID') AS paid,
                 count(*) FILTER (WHERE event_type='ORDER_CANCELLED') AS cancelled
            FROM t_outbox_event WHERE aggregate_type='ORDER' GROUP BY tenant_id,aggregate_id
        ) e ON e.tenant_id=o.tenant_id AND e.aggregate_id=o.order_no
        WHERE e.created IS DISTINCT FROM 1 OR e.paid<>(o.paid_at IS NOT NULL)::int
           OR e.cancelled<>(o.status='CANCELLED')::int
           OR (o.status='CANCELLED')<>(o.cancelled_at IS NOT NULL)""",
    # Verify effective access, without copying names, passwords or bearer material.
    "sessionMismatch":"""WITH expected AS (
            SELECT u.id,u.tenant_id,u.role,u.security_revision,u.must_change_password
            FROM t_user u JOIN t_tenant t ON t.tenant_id=u.tenant_id
            WHERE u.status='ACTIVE' AND t.status='ACTIVE'
        ), actual AS (
            SELECT user_id,tenant_id,role,security_revision,must_change_password FROM v_active_session
        ) SELECT count(*) FROM (
            (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
            UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
        ) drift""",
    "migration":"SELECT version,type,checksum,success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
}
# Sorted internal identifiers and accounting values only. Stream straight into
# the digest so a balanced exchange between two rows cannot hide in totals.
LEDGERS = {
    "orderLedger":"""SELECT id,tenant_id,order_no,order_source,total_amount,status,fulfillment_status,
        paid_at,shipped_at,cancelled_at,created_at FROM t_order ORDER BY id""",
    "sessionLedger":"""SELECT id,tenant_id,role,status,security_revision,must_change_password,locked_until
        FROM t_user ORDER BY id""",
    "tenantLedger":"SELECT id,tenant_id,tenant_type,region,parent_region,status FROM t_tenant ORDER BY id",
    "scopeLedger":"SELECT id,user_id,tenant_id,scope_type,scope_value FROM t_gov_scope ORDER BY id",
    "lineLedger":"SELECT id,order_no,sku_id,quantity,unit_price,subtotal FROM t_order_item ORDER BY id",
    "stockLedger":"SELECT id,tenant_id,sku_code,price,stock,version,status FROM t_product_sku ORDER BY id",
    "eventLedger":"""SELECT id,tenant_id,aggregate_type,aggregate_id,event_type,payload,status,retry_count,
        created_at,claimed_at,lease_until,instance_id FROM t_outbox_event ORDER BY id""",
}
DELIVERY_V8 = {
    "eventLedger":"""SELECT id,tenant_id,aggregate_type,aggregate_id,event_type,payload,status,retry_count,
                  created_at,claimed_at,lease_until,instance_id,delivery_generation,stream_id,
                  published_at,next_attempt_at FROM t_outbox_event ORDER BY id""",
    "inboxLedger":"SELECT * FROM t_event_inbox ORDER BY subscriber,event_id",
    "quarantineLedger":"SELECT * FROM t_event_quarantine ORDER BY stream_name,subscriber,record_id",
    "redriveLedger":"SELECT * FROM t_event_redrive ORDER BY event_id,delivery_generation",
}
ANOMALIES = ("unmatchedLines","amountMismatch","orphanEvents","missingSku","inventoryAnomalies",
             "invalidLines","invalidPayments","orderEventMismatch","sessionMismatch")


def history_version(rows):
    if not isinstance(rows, list) or len(rows) not in (7, 8, 9, 10):
        raise ValueError("migration or reconciliation requires review")
    for number, row in enumerate(rows, 1):
        if (not isinstance(row, list) or len(row) != 4 or row[:2] != [str(number), "SQL"]
                or type(row[2]) is not int or row[3] is not True):
            raise ValueError("migration or reconciliation requires review")
    return len(rows)


def require_snapshot(snapshot_data):
    """Reject incomplete and older reconciliation profiles before creating a database."""
    if not isinstance(snapshot_data, dict) or not CHECKS.keys() <= snapshot_data.keys():
        raise ValueError("incomplete reconciliation profile")
    version = history_version(snapshot_data["migration"])
    names = set(LEDGERS)
    if version >= 8:
        names.update(DELIVERY_V8)
        if type(snapshot_data.get("unverifiedDeliveries")) is not int or snapshot_data["unverifiedDeliveries"] < 0:
            raise ValueError("incomplete reconciliation profile")
    names.add("deadlineLedger" if version >= 9 else "paymentLedger")
    if version == 10:
        names.add("revocationLedger")
    for key in names:
        value = snapshot_data.get(key)
        if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{64}", value):
            raise ValueError("incomplete reconciliation profile")
    if any(snapshot_data[key] != [[0]] for key in ANOMALIES):
        raise ValueError("migration or reconciliation requires review")


def delivery_review(db):
    # This subscriber commits its receipt and the PROCESSED state in one SQL transaction.
    # A historical processed flag without a verified receipt remains a manual review.
    if db.execute("""SELECT EXISTS (
            SELECT 1 FROM t_event_inbox i LEFT JOIN t_outbox_event e ON e.id=i.event_id
            WHERE i.subscriber='group_order_dispatch'
              AND (e.id IS NULL OR e.aggregate_type<>'ORDER' OR e.status<>'PROCESSED'
                OR (i.tenant_id,i.aggregate_id,i.event_type)<>(e.tenant_id,e.aggregate_id,e.event_type)))
        OR EXISTS (
            SELECT 1 FROM t_event_redrive r LEFT JOIN t_outbox_event e ON e.id=r.event_id
            WHERE e.id IS NULL OR e.tenant_id<>r.tenant_id OR r.delivery_generation>e.delivery_generation)
        """).fetchone()[0]:
        raise ValueError("migration or reconciliation requires review")
    return db.execute("""SELECT count(*) FROM t_outbox_event e
        LEFT JOIN t_event_inbox i ON i.event_id=e.id AND i.subscriber='group_order_dispatch'
        WHERE e.aggregate_type='ORDER' AND e.status='PROCESSED'
          AND i.result IS DISTINCT FROM 'VERIFIED'""").fetchone()[0]


def sha(path: Path) -> str:
    if path.is_symlink() or not path.is_file():
        raise ValueError("unexpected media")
    with path.open("rb") as f:
        return hashlib.file_digest(f,"sha256").hexdigest()


def validate_names(source: str, target: str | None=None):
    if not re.fullmatch(NAME,source) or source in ("postgres","template0","template1"):
        raise ValueError("invalid source")
    if target is not None and (target==source or not re.fullmatch(TARGET,target)):
        raise ValueError("restore requires a separate unique target")


def read_media(args):
    manifest=args.directory/"manifest.json"
    if args.directory.is_symlink() or sha(manifest)!=args.manifest_sha256 or manifest.stat().st_size>1048576:
        raise ValueError("untrusted manifest")
    data=json.loads(manifest.read_bytes())
    if (data["schema"]!=1 or data["source"]!=args.source
            or data["dumpSha256"]!=sha(args.directory/"database.dump")):
        raise ValueError("media mismatch")
    return data


def changed(left: dict,right: dict):
    return sorted(k for k in left.keys() | right.keys() if k not in left or k not in right or left[k]!=right[k])


def connect(args, database):
    import psycopg
    validate_names(args.source)
    if not (database in (args.source,"postgres") or re.fullmatch(TARGET,database)):
        raise ValueError("unknown target")
    db=psycopg.connect(host=LOCAL,hostaddr=LOCAL,port=args.port,dbname=database,
                       user=args.user,connect_timeout=5,autocommit=True,
                       options="-c search_path=pg_catalog,public -c statement_timeout=30000 -c lock_timeout=3000 -c timezone=UTC")
    try:
        identity=db.execute("""SELECT host(inet_server_addr()),inet_server_port(),current_database(),
                          system_identifier::text FROM pg_control_system()""").fetchone()
        if identity!=(LOCAL,args.port,database,args.cluster_id):
            raise ValueError("unexpected server")
    except BaseException:
        db.close()
        raise
    return db


def client(args, program, *flags):
    # Keep authentication in libpq. No password flag, DSN or raw tool output.
    dbflags=["--host",LOCAL,"--port",str(args.port),"--username",args.user,"--no-password"]
    if program=="pg_restore" and "--list" in flags:
        dbflags=[]
    result=subprocess.run([program,*dbflags,*flags],stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=1800,check=False)
    if result.returncode:
        raise RuntimeError("postgres tool failed")


def snapshot(db):
    result={key:[list(x) for x in db.execute(sql).fetchall()] for key,sql in CHECKS.items()}
    version = history_version(result["migration"])
    if any(result[key]!=[[0]] for key in ANOMALIES):
        raise ValueError("migration or reconciliation requires review")
    ledgers=dict(LEDGERS)
    if version>=8:
        result["unverifiedDeliveries"] = delivery_review(db)
        ledgers.update(DELIVERY_V8)
    elif any(db.execute("SELECT to_regclass(%s)",("public."+table,)).fetchone()[0]
             for table in ("t_event_inbox","t_event_quarantine","t_event_redrive")):
        raise ValueError("partially applied delivery migration")
    if version>=9:
        ledgers["deadlineLedger"] = """SELECT id,payment_expires_at_ms,close_failure_count,
            close_retry_after_ms,pay_channel,pay_trade_no FROM t_order ORDER BY id"""
        if not db.execute("""SELECT EXISTS (
                SELECT 1 FROM pg_index i JOIN pg_class c ON i.indexrelid=c.oid
                WHERE i.indrelid='public.t_order'::regclass AND i.indisvalid AND i.indisunique
                AND c.relname='uk_order_channel_receipt' AND i.indnkeyatts=3
                AND pg_get_indexdef(i.indexrelid,1,TRUE)='tenant_id'
                AND pg_get_indexdef(i.indexrelid,2,TRUE)='pay_channel'
                AND pg_get_indexdef(i.indexrelid,3,TRUE)='pay_trade_no'
                AND pg_get_expr(i.indpred,i.indrelid,TRUE)='pay_channel IS NOT NULL AND pay_trade_no IS NOT NULL'
                )""").fetchone()[0]:
            raise ValueError("migration or reconciliation requires review")
    elif db.execute("""SELECT EXISTS (SELECT 1 FROM information_schema.columns
            WHERE table_schema='public' AND table_name='t_order'
              AND column_name IN ('payment_expires_at_ms','close_failure_count','close_retry_after_ms'))""").fetchone()[0]:
        raise ValueError("migration or reconciliation requires review")
    else:
        ledgers["paymentLedger"] = "SELECT id,pay_channel,pay_trade_no FROM t_order ORDER BY id"
    if version==10:
        if not db.execute("""SELECT EXISTS (
                SELECT 1 FROM pg_index i JOIN pg_class c ON i.indexrelid=c.oid
                WHERE i.indrelid='public.t_revoked_session'::regclass AND i.indisvalid
                AND c.relname='idx_revoked_session_expiry' AND i.indpred IS NULL AND i.indnkeyatts=1
                AND pg_get_indexdef(i.indexrelid,1,TRUE)='expires_at_epoch')
                AND EXISTS (SELECT 1 FROM pg_index i
                WHERE i.indrelid='public.t_revoked_session'::regclass AND i.indisprimary AND i.indisvalid
                AND i.indnkeyatts=1 AND pg_get_indexdef(i.indexrelid,1,TRUE)='fingerprint')""").fetchone()[0]:
            raise ValueError("migration or reconciliation requires review")
        # Revocations must survive a restore. Publish only a digest, never individual session identifiers.
        ledgers["revocationLedger"] = """SELECT fingerprint,expires_at_epoch
            FROM t_revoked_session ORDER BY fingerprint COLLATE "C" """
    elif db.execute("SELECT to_regclass('public.t_revoked_session')").fetchone()[0]:
        raise ValueError("migration or reconciliation requires review")
    for name,sql in ledgers.items():
        digest=hashlib.sha256()
        with db.cursor() as cur,cur.copy("COPY ("+sql+") TO STDOUT") as stream:
            for row in stream:
                digest.update(row)
        result[name]=digest.hexdigest()
    for name in ("t_knowledge_doc","t_knowledge_doc_version","t_knowledge_chunk","t_marketing_task","t_marketing_generation"):
        if db.execute("SELECT to_regclass(%s)",("public."+name,)).fetchone()[0]:
            result[name]=db.execute("SELECT count(*) FROM public."+name).fetchone()[0]
    require_snapshot(result)
    return result


def extensions(db):
    return dict(db.execute("SELECT extname,extversion FROM pg_extension ORDER BY extname").fetchall())


def require_extensions(db,required):
    available=set(db.execute("SELECT name,version FROM pg_available_extension_versions").fetchall())
    if not set(required.items())<=available:
        raise ValueError("target lacks a required extension version")


def read_tx(db):
    db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")


def backup(args):
    with connect(args,args.source) as db, db.transaction():
        read_tx(db)
        snap,ts,lsn,server=db.execute("""SELECT pg_export_snapshot(),transaction_timestamp(),
                             pg_current_wal_lsn()::text,current_setting('server_version_num')""").fetchone()
        data={"schema":1,"cluster":args.cluster_id,"source":args.source,"serverVersion":server,
              "extensions":extensions(db),"snapshotAt":ts.isoformat(),"observedWal":lsn,"snapshot":snapshot(db)}
        args.directory.mkdir(mode=0o700,parents=False,exist_ok=False)
        archive=args.directory/"database.dump"
        client(args,"pg_dump","-Fc","--no-owner","--no-privileges","--snapshot",snap,
               "--lock-wait-timeout=5s","--file",str(archive),"--dbname",args.source)
    client(args,"pg_restore","--list",str(archive))
    data.update(dumpSha256=sha(archive),finishedAt=datetime.now(timezone.utc).isoformat())
    manifest=args.directory/"manifest.json"
    with manifest.open("x",encoding="utf8",newline="\n") as f:
        json.dump(data,f,ensure_ascii=False,sort_keys=True,indent=2)
        f.flush()
        os.fsync(f.fileno())
    return {"status":"snapshot_saved","manifestSha256":sha(manifest),"snapshotAt":data["snapshotAt"],
            "unverifiedDeliveries":data["snapshot"].get("unverifiedDeliveries")}


def restore(args):
    validate_names(args.source,args.target)
    data=read_media(args)
    if not isinstance(data.get("cluster"), str) or not re.fullmatch("[1-9][0-9]{0,19}", data["cluster"]):
        raise ValueError("media mismatch")
    if data["cluster"] == args.cluster_id:
        raise ValueError("restore requires a distinct target cluster")
    require_snapshot(data.get("snapshot"))
    if not isinstance(data.get("snapshotAt"), str) or not datetime.fromisoformat(data["snapshotAt"]).tzinfo:
        raise ValueError("media mismatch")
    from psycopg import sql
    archive=args.directory/"database.dump"
    client(args,"pg_restore","--list",str(archive))
    with connect(args,"postgres") as admin:
        require_extensions(admin,data["extensions"])
        if admin.execute("select 1 from pg_database where datname=%s",(args.target,)).fetchone():
            raise ValueError("existing database")
        # No IF NOT EXISTS. A competitor winning creation always aborts this run.
        admin.execute(sql.SQL("CREATE DATABASE {} TEMPLATE template0").format(sql.Identifier(args.target)))
        admin.execute(sql.SQL("REVOKE CONNECT ON DATABASE {} FROM PUBLIC").format(sql.Identifier(args.target)))
    with connect(args,args.target) as db:
        if db.execute("SELECT count(*) FROM pg_tables WHERE schemaname='public'").fetchone()[0]!=0:
            raise ValueError("target not empty")
    if read_media(args)!=data:
        raise ValueError("media changed")
    client(args,"pg_restore","--single-transaction","--exit-on-error","--no-owner","--no-privileges",
           "--dbname",args.target,str(archive))
    with connect(args,args.target) as db,db.transaction():
        read_tx(db)
        diff=changed(data["snapshot"],snapshot(db))
        if diff or extensions(db)!=data["extensions"]:
            raise ValueError("restored ledger mismatch")
    return {"status":"isolated_copy_verified","target":args.target,"cutover":False,
            "snapshotAt":data["snapshotAt"],"unverifiedDeliveries":data["snapshot"].get("unverifiedDeliveries"),
            "review":["grants","cache","pending_events","media","external_receipts"]}


def compare(args):
    data=read_media(args)
    require_snapshot(data.get("snapshot"))
    if data["cluster"]!=args.cluster_id:
        raise ValueError("comparison requires original cluster")
    with connect(args,args.source) as db,db.transaction():
        read_tx(db)
        diff=changed(data["snapshot"],snapshot(db))
        if extensions(db)!=data["extensions"]:
            diff.append("extensions")
    return {"status":"diverged" if diff else "same_ledger","changed":diff,"cutover":False}


def main():
    parser=argparse.ArgumentParser(description=__doc__,allow_abbrev=False)
    sub=parser.add_subparsers(dest="operation",required=True)
    for operation in (backup,restore,compare):
        cmd=sub.add_parser(operation.__name__,allow_abbrev=False)
        cmd.set_defaults(run=operation)
        cmd.add_argument("--port",type=int,required=True)
        cmd.add_argument("--cluster-id",required=True)
        cmd.add_argument("--user",required=True)
        cmd.add_argument("--source",required=True)
        cmd.add_argument("--directory",type=Path,required=True)
        if operation!=backup:
            cmd.add_argument("--manifest-sha256",required=True)
        if operation==restore:
            cmd.add_argument("--target",required=True)
            cmd.add_argument("--approved-local-media",action="store_true",required=True)
    args=parser.parse_args()
    try:
        if not (1<=args.port<=65535 and re.fullmatch("[0-9]{1,20}",args.cluster_id) and re.fullmatch(NAME,args.user)):
            raise ValueError("invalid endpoint")
        validate_names(args.source,getattr(args,"target",None))
        if args.directory.is_symlink():
            raise ValueError("unexpected directory")
        args.directory=args.directory.resolve()
        if args.directory.is_relative_to(Path(__file__).resolve().parents[1]):
            raise ValueError("media must stay outside the project")
        # PGHOSTADDR wins over a supplied hostname in libpq. Never inherit routes or service aliases.
        for key in ("PGHOST","PGHOSTADDR","PGPORT","PGDATABASE","PGUSER","PGSERVICE","PGSERVICEFILE",
                    "PGOPTIONS","PGTARGETSESSIONATTRS","PGLOADBALANCEHOSTS","PGSYSCONFDIR"):
            os.environ.pop(key,None)
        os.environ.update(PGHOSTADDR=LOCAL,PGCONNECT_TIMEOUT="5")
        if hasattr(os,"umask"):
            os.umask(0o077)
        result=args.run(args)
        print(json.dumps(result,sort_keys=True))
        return 2 if result.get("changed") else 0
    except Exception as exc:
        reason="tool_or_database"
        if type(exc) is ValueError and str(exc) in {
            "unexpected server","migration or reconciliation requires review","unknown target",
            "existing database","target not empty","target lacks a required extension version",
            "untrusted manifest","media mismatch","media changed","restored ledger mismatch",
            "invalid endpoint","invalid source","restore requires a separate unique target",
            "restore requires a distinct target cluster","incomplete reconciliation profile",
            "media must stay outside the project","comparison requires original cluster"
        }:
            reason=str(exc)
        print(json.dumps({"status":"stopped","kind":type(exc).__name__,"reason":reason,"cutover":False}),file=sys.stderr)
        return 1


if __name__=="__main__":
    sys.exit(main())
