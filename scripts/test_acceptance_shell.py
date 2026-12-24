"""Offline end-to-end checks of the two shell programs. No live curl, gateway or API.
Use an installed Bash (BASH_EXE on Windows), and Python 3.10+.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent
NUMBER = "ORD" + "1"*21
PROOF = "x"*32
EXPECTED = hashlib.sha256(b"isolated public document").hexdigest()
ROUTE = {
    "/api/v1/orders/checkout": "checkout",
    "/api/v1/orders/guest/lookup": "lookup",
    "/ai/v1/qa/ask": "qa",
    "/ai/v1/marketing/generate": "marketing",
    "/api/v1/products": "products",
}


def fixtures(scenario):
    order = dict(orderNo=NUMBER, status="STOCK_CONFIRMED", totalAmount=68)
    citation = dict(tenantId="global", version=3, contentSha256=EXPECTED,
                    docTitle="synthetic", chunkText="fictional", similarityScore=.7)
    copies = [dict(channel=c,title="fixture",content="draft",call_to_action="read")
              for c in ("MOMENTS", "RED_BOOK")]
    response = {
        "health": {"state":"UP"},
        "backend": {"status":"UP","db":"UP"},
        "ai": {"status":"ok","database":"connected"},
        "products":[dict(skuCode="SKU100"+str(i), id=1000+i, tenantId="fixture", price=68, stock=5, status="ON_SALE", version=0, spuName="合成商品") for i in range(1,4)],
        "checkout":dict(order,queryToken=PROOF,replayed=False),
        "lookup":dict(order, fulfillmentStatus="PENDING",recipientPhoneMasked="***"),
        "qa":dict(mode="generated",answer="fictional[依据1]",citations=[citation]),
        "marketing":dict(taskId=42,mode="model",templateStages=[],replayed=False,
                         review_status="PENDING_HUMAN_REVIEW",compliance={"passed":True},copies=copies),
    }
    if scenario == "bad_backend":
        response["backend"]["db"]="DOWN"
    if scenario == "bad_ai":
        response["ai"]["database"]="unavailable"
    if scenario == "missing_db":
        response["backend"]={}
    if scenario == "unverified_answer":
        response["qa"]["answer"]="not the source[依据1]"
    if scenario == "missing_claim":
        response["qa"]["answer"]="fictional[依据1]。无依据"
    if scenario == "wrong_order":
        response["lookup"]["orderNo"] = "ORD" + "9"*21
    if scenario == "lookup_leak":
        response["lookup"]["queryToken"] = PROOF
    if scenario == "missing_revision":
        del response["products"][2]["version"]
    if scenario == "shared_target":
        response["products"][0]["tenantId"]="global"
    if scenario == "fractional_price":
        response["products"][1]["price"]=7.999
    if scenario == "wrong_price":
        response["products"][0]["price"]=68.01
    if scenario == "wrong_shop":
        response["products"][1]["tenantId"]="other"
    if scenario == "wrong_id":
        response["products"][0]["id"]=99
    if scenario == "empty":
        response["products"]=[]
    if scenario == "replay":
        response["checkout"]["replayed"]=True
    if scenario == "wrong_source":
        citation["contentSha256"]="a"*64
    if scenario == "wrong_version":
        citation["version"]=4
    if scenario == "unreferenced_target":
        response["qa"]["citations"].insert(0, dict(citation,contentSha256="b"*64))
    if scenario == "refused":
        response["qa"].update(mode="refused",citations=[])
    if scenario == "evidence":
        response["qa"].update(mode="evidence_only",answer="资料摘录")
    if scenario == "missing_channel":
        copies.pop()
    if scenario == "unpersisted":
        response["marketing"]["taskId"]=None
    return {k:json.dumps(dict(code="00000",data=v),ensure_ascii=False) for k,v in response.items()}


# The shell always resolves our local curl function before PATH. No request body or
# response is echoed to the console. Ignore the synthetic header file contents.
MOCK = r'''
# Git Bash may reuse a mount of a previous process's already-removed TEMP.
# PWD belongs to this case only. mktemp still creates the actual files.
export TMPDIR="$PWD"
curl() {
    local dest="" endpoint="" method="" arg="" last="" kind="health" body=""
    while [ "$#" -gt 0 ]; do
        arg="$1"; shift
        case "$arg" in
            -o) dest="$1"; shift;;
            -X) method="$1"; shift;;
            --data|--data-binary) body="$1"; shift;;
            http://fixture.invalid/*) endpoint="${arg#http://fixture.invalid}";;
        esac
    done
    [ -n "$dest" ] && [ -n "$endpoint" ] || return 92
    case "$endpoint" in
        /api/v1/orders/checkout) kind=checkout;;
        /api/v1/orders/guest/lookup) kind=lookup;;
        /ai/v1/qa/ask) kind=qa;;
        /ai/v1/marketing/generate) kind=marketing;;
        /api/v1/products) kind=products;;
        /api/v1/healthz) kind=backend;;
        /ai/v1/healthz) kind=ai;;
        /healthz|/b/|/h5/) kind=health;;
        *) return 94;;
    esac
    printf '%s %s\n' "$method" "$kind" >> fixture.log
    if [ "$kind" = lookup ]; then
        [ "$method" = POST ] && [ "$body" = "@-" ] || return 95
        local line=""
        IFS= read -r line || [ -n "$line" ] || return 96
        [[ "$line" == *"$CHECK_NO"* && "$line" == *"$CHECK_PROOF"* ]] || return 97
    fi
    # Native curl on Windows can re-encode non-ASCII argv. Require original UTF-8 bytes on stdin.
    case "$kind" in
        checkout|qa|marketing)
            [ "$method" = POST ] && [ "$body" = "@-" ] || return 98
            IFS= read -r body || [ -n "$body" ] || return 99
            case "$kind" in
                checkout) [[ "$body" == *于庄村* ]] || return 100;;
                qa) [[ "$body" == *小麦赤霉病* && "$body" != *打药* ]] || return 101;;
                marketing) [[ "$body" == *小磨香油* ]] || return 102;;
            esac
            ;;
    esac
    if [ "$endpoint" = /b/ ] && [ "$CASE" = web_redirect ]; then
        printf 308
        return 0
    fi
    cat "$kind.json" > "$dest"
    if [ "$kind" = checkout ]; then
        case "$CASE" in
            http409) printf 409; return 0;;
            timeout) printf 200; return 28;;
            broken) printf '{' > "$dest";;
        esac
    fi
    printf 200
}
readonly -f curl
'''


class OfflineShell(unittest.TestCase):
    def run_one(self, name, scenario, expected):
        bash = os.environ.get("BASH_EXE") or shutil.which("bash")
        self.assertTrue(bash,"Bash is required")
        with tempfile.TemporaryDirectory(prefix="verification-") as folder:
            tmp = Path(folder)
            for file in (name+".sh", "verify_response.py"):
                shutil.copyfile(ROOT/file,tmp/file)
            (tmp/"headers").write_text("X-Fixture: synthetic\n","utf8")
            (tmp/"offline.sh").write_text(MOCK,encoding="utf8",newline="\n")
            for key,data in fixtures(scenario).items():
                (tmp/(key+".json")).write_text(data,"utf8")
            env={key:os.environ[key] for key in ("PATH","SystemRoot","WINDIR","COMSPEC","PATHEXT") if key in os.environ}
            env.update(HOME=folder,TEMP=folder,TMP=folder,USERPROFILE=folder,PYTHONUTF8="1",
                       PYTHON=Path(sys.executable).as_posix(),BASE_URL="http://fixture.invalid",TENANT_ID="fixture",
                       MARKETING_HEADERS_FILE="headers",CASE=scenario,QA_DOC_SHA256=EXPECTED,
                       QA_DOC_VERSION="3",CHECK_NO=NUMBER,CHECK_PROOF=PROOF,
                       GATEWAY_WAIT="1",BACKEND_WAIT="1",AI_WAIT="1",WEB_WAIT="1",WAIT_STEP="1")
            if scenario == "no_shop":
                env.pop("TENANT_ID")
            if scenario == "no_gateway":
                env.pop("BASE_URL")
            if scenario == "no_identity":
                env.pop("MARKETING_HEADERS_FILE")
            if scenario == "no_target":
                env.pop("QA_DOC_SHA256")
            if scenario == "evidence":
                env["QA_REQUIRE_GENERATED"]="1"
            proc = subprocess.run([bash,"--noprofile","--norc","-c",
                'source ./offline.sh && source "./$1.sh"',"synthetic",name],cwd=folder,env=env,
                capture_output=True,timeout=45)
            for blocked in (PROOF,NUMBER,EXPECTED,"fictional"):
                self.assertFalse(blocked.encode() in proc.stdout+proc.stderr, "unredacted response")
            self.assertEqual(proc.returncode,expected,(name,scenario,proc.returncode))
            lines=(tmp/"fixture.log").read_text('utf8').splitlines() if (tmp/"fixture.log").exists() else []
            if expected==0:
                self.assertEqual(lines.count("POST lookup"),1)
                self.assertEqual(lines.count("POST checkout"),1)
            if scenario in {"no_shop","no_gateway"}:
                self.assertFalse(lines)
            if scenario in {"empty","wrong_shop","wrong_price","wrong_id","missing_revision","shared_target","fractional_price","bad_backend","bad_ai","missing_db","web_redirect"}:
                self.assertFalse(any(line.startswith("POST") for line in lines))
            if scenario in {"replay","http409","timeout","broken","wrong_order","lookup_leak"}:
                self.assertNotIn("POST marketing", lines)
                self.assertNotIn("POST qa", lines)
            if expected==2:
                self.assertFalse(any(line.startswith("POST") for line in lines))

    def test_acceptance(self):
        for script,extra in [
            ("verify_gateway",["empty","wrong_price","wrong_shop","wrong_id","missing_channel","unpersisted","no_identity"]),
            ("verify_all_stack",["web_redirect","empty","wrong_price","wrong_shop","wrong_id","wrong_source","wrong_version","unreferenced_target",
                                 "refused","evidence","no_target","unverified_answer","missing_claim"]),
        ]:
            for case in ["ok","missing_revision","shared_target","fractional_price","replay","http409","timeout","broken","wrong_order","lookup_leak","bad_backend","bad_ai","missing_db","no_shop","no_gateway",*extra]:
                expected = 0 if case=="ok" else (2 if case.startswith("no_") else 1)
                with self.subTest(script=script,scenario=case):
                    self.run_one(script,case,expected)


if __name__=="__main__":
    unittest.main()
