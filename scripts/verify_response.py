"""Read one gateway response on stdin. Emit no request data or raw response bodies."""

from datetime import date, datetime, timedelta, timezone
import json
import math
import os
from pathlib import Path
import re
import sys


def unique(pairs):
    items = dict(pairs)
    if len(items) != len(pairs):
        raise ValueError("duplicate property")
    return items


def invalid_constant(_):
    raise ValueError("invalid number")


def decode(raw):
    try:
        value = json.loads(raw, object_pairs_hook=unique, parse_constant=invalid_constant)
        return value if isinstance(value, dict) else {}
    except (ValueError, RecursionError, TypeError):
        return {}


def text(value):
    return isinstance(value, str) and bool(value.strip())


def positive(value):
    return type(value) is int and value > 0


def is_citation(row):
    if not isinstance(row, dict):
        return False
    score = row.get("similarityScore")
    start, end = row.get("validFrom"), row.get("validUntil")
    if start is not None or end is not None:
        if not all(isinstance(v, str) and re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", v) for v in (start, end)):
            return False
        try:
            if not date.fromisoformat(start) <= datetime.now(timezone(timedelta(hours=8))).date() <= date.fromisoformat(end):
                return False
        except ValueError:
            return False
    page = row.get("pageNumber")
    return (
        (page is None or (positive(page) and page < 2**53))
        and row.get("tenantId") == "global" and positive(row.get("version")) and row["version"] < 2**53
        and text(row.get("contentSha256"))
        and re.fullmatch(r"[a-f0-9]{64}",row["contentSha256"]) is not None
        and text(row.get("docTitle")) and text(row.get("chunkText"))
        and type(score) in (float, int) and 0 <= score <= 1 and math.isfinite(score)
    )


def whole(value):
    return type(value) is int and 0 <= value < 2**53


def matches_catalog(item, shop):
    """Require a usable H5 offer before either rehearsal can post an order."""
    if not isinstance(item, dict):
        return False
    price = item.get("price")
    return (
        positive(item.get("id")) and item["id"] in (1001, 1002, 1003)
        and item.get("skuCode") == "SKU" + str(item["id"]) and text(item.get("spuName"))
        and item.get("tenantId") in (shop, "global") and item.get("status") == "ON_SALE"
        and whole(item.get("version")) and whole(item.get("stock")) and item["stock"] > 0
        and (item.get("stockAlert") is None or whole(item["stockAlert"]))
        and all(item.get(k) is None or isinstance(item[k], str)
                for k in ("unit", "origin", "category", "detail", "description", "imageUrl"))
        and type(price) in (int, float) and 0.01 <= price < 10**10
        and float(format(price, ".2f")) == price
        and (item["id"] != 1001 or (price == 68 and item["tenantId"] == shop))
    )


def check_payload(op, payload):
    if not isinstance(payload, dict) or payload.get("code") != "00000":
        return False
    data = payload.get("data")
    if op == "products":
        shop = os.environ.get("TENANT_ID", "")
        return (
            bool(re.fullmatch(r"[a-zA-Z0-9_.-]{1,64}", shop)) and shop.lower() != "global"
            and isinstance(data, list) and len(data) == 3
            and all(matches_catalog(item, shop) for item in data)
            and {item["id"] for item in data} == {1001, 1002, 1003}
        )
    if not isinstance(data, dict):
        return False
    if op == "backend-health":
        return data.get("status") == data.get("db") == "UP"
    if op == "ai-health":
        return data.get("status") == "ok" and data.get("database") == "connected"
    if op == "checkout":
        return (
            text(data.get("queryToken"))
            and re.fullmatch(r"[a-zA-Z0-9_-]{32}",data["queryToken"]) is not None
            and text(data.get("orderNo"))
            and bool(re.fullmatch(r"ORD[0-9]{21}", data["orderNo"]))
            and data.get("replayed") is False and data.get("status") == "STOCK_CONFIRMED"
            and type(data.get("totalAmount")) in (int, float) and data["totalAmount"] == 68
        )
    if op in ("qa", "generated"):
        citations = data.get("citations")
        if (not isinstance(citations, list) or not citations
                or not all(is_citation(c) for c in citations) or not text(data.get("answer"))):
            return False
        # Keep the gate aligned with the web and H5 presentQa publication contract.
        revisions = {}
        for row in citations:
            revision = (row["version"], row["contentSha256"], row.get("validFrom"), row.get("validUntil"))
            if revisions.setdefault(row["docTitle"], revision) != revision:
                return False
        if data.get("mode") == "evidence_only":
            return op == "qa"
        if data.get("mode") != "generated" or len(data["answer"]) > 2400:
            return False
        used = set()
        split = re.compile(r"[。！？!?\n]+").split
        for line in split(data["answer"].replace("。[依据", "[依据")):
            if not line.strip():
                continue
            match = re.fullmatch(r"([^\[\]]+)\[依据([1-9][0-9]{0,5})\]", line.strip())
            if not match:
                return False
            claim, index = match[1].strip(), int(match[2])
            if not claim or index in used or index > len(citations):
                return False
            if not any(sentence.strip() == claim for sentence in split(citations[index - 1]["chunkText"])):
                return False
            used.add(index)
        return bool(used)
    if op == "marketing":
        copies = data.get("copies")
        if not isinstance(copies, list) or not copies or not all(isinstance(c, dict) for c in copies):
            return False
        channels = [c.get("channel") for c in copies]
        if not all(c in ("MOMENTS", "RED_BOOK", "LIVESTREAM") for c in channels):
            return False
        stages = ["trend", *channels]
        templates = data.get("templateStages")
        if not isinstance(templates, list) or templates != [s for s in stages if s in templates]:
            return False
        mode = "model" if not templates else ("template" if templates == stages else "mixed")
        return (
            positive(data.get("taskId"))
            and data.get("replayed") is False and data.get("mode") == mode
            and len(channels) == len(set(channels))
            and data.get("review_status") == "PENDING_HUMAN_REVIEW"
            and isinstance(data.get("compliance"), dict)
            and type(data["compliance"].get("passed")) is bool
            and all(text(c.get("title")) and text(c.get("content")) and text(c.get("call_to_action"))
                    for c in copies)
        )
    return False


def lookup_matches(payload, original):
    if (not check_payload("checkout", original) or payload.get("code") != "00000"
            or not isinstance(payload.get("data"),dict)):
        return False
    row=payload["data"]
    return (row.get("orderNo")==original["data"]["orderNo"] and row.get("status")=="STOCK_CONFIRMED"
            and row.get("fulfillmentStatus")=="PENDING" and row.get("totalAmount")==68
            and not {"phone","recipientPhone","recipientName","detailedAddress","address",
                     "queryToken","recoveryToken","idempotencyKey"}.intersection(row))


def target_identity():
    version=os.environ.get("QA_DOC_VERSION","")
    digest=os.environ.get("QA_DOC_SHA256","")
    if re.fullmatch(r"[a-f0-9]{64}",digest) and re.fullmatch(r"[1-9][0-9]{0,8}",version):
        return digest,int(version)
    return None


def target_cited(payload, op):
    if not check_payload(op,payload) or not target_identity():
        return False
    data=payload["data"]
    return any((row["contentSha256"],row["version"])==target_identity()
               and (data["mode"]=="evidence_only" or f"[依据{i}]" in data["answer"])
               for i,row in enumerate(data["citations"],1))


def main():
    if len(sys.argv)==2 and sys.argv[1]=="qa-config":
        return 0 if target_identity() and os.environ.get("QA_REQUIRE_GENERATED","0") in ("0","1") else 2
    if len(sys.argv)==3 and sys.argv[1]=="lookup":
        try:
            original=decode(Path(sys.argv[2]).read_bytes())
            return 0 if lookup_matches(decode(sys.stdin.buffer.read()),original) else 1
        except OSError:
            return 1
    if len(sys.argv)!=2:
        return 2
    payload = decode(sys.stdin.buffer.read())
    op = sys.argv[1]
    if op=="lookup-request":
        # The shell pipes this directly to curl stdin. Never include it in argv or terminal output.
        if sys.stdout.isatty() or not check_payload("checkout",payload):
            return 1
        order=payload["data"]
        print(json.dumps({"orderNo":order["orderNo"],"queryToken":order["queryToken"]}))
        return 0
    if op in ("qa","generated"):
        return 0 if target_cited(payload,op) else 1
    if op=="marketing" and check_payload(op,payload):
        return 0 if [x["channel"] for x in payload["data"]["copies"]]==["MOMENTS","RED_BOOK"] else 1
    if op == "code":
        code = payload.get("code")
        if isinstance(code, str) and re.fullmatch(r"[A-Z0-9][0-9]{4}", code):
            print(code)
            return 0
        return 1
    return 0 if check_payload(op, payload) else 1


if __name__ == "__main__":
    raise SystemExit(main())
