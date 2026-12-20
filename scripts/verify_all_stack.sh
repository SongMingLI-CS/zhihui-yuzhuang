#!/usr/bin/env bash
# ============================================================
# 智汇于庄 · 全栈集成验证脚本（统一经 Nginx 网关，契约对齐 docs/api-spec.yaml）
#
# 8 项探针（全部经网关反代，模拟真实浏览器 / 调用方）：
#   1) GET  /healthz                   网关原生存活          期望 HTTP 200
#   2) GET  /api/v1/healthz            backend 真实 Postgres 期望 200 + code=00000
#   3) GET  /ai/v1/healthz             ai-service 真实 PG   期望 200 + code=00000
#   4) GET  /h5/                       C 端轻量 H5 首页      期望 HTTP 200（非 404）
#   5) GET  /b/                        B 端数据大屏首页      期望 HTTP 200/3xx（非 404）
#   6) GET  /api/v1/products           特产列表（租户∪global）期望 3 款规范 SKU 在售含真实库存
#   7) POST /api/v1/orders/checkout    下单闭环（CAS + 幂等） 期望 200 code=00000 + orderNo
#   8) POST /ai/v1/qa/ask              农技 RAG 问答         期望 200 code=00000 + 非空 citations
#
# 失败仅报告状态与业务码，不回显请求、凭证或响应内容。
#
# 用法：bash scripts/verify_all_stack.sh
#   环境变量：GATEWAY_HOST(默认 localhost) / GATEWAY_PORT(默认 80)
#             TENANT_ID(默认 tenant_yuzhuang_001)
#   提供隔离环境已审核公共文档的 QA_DOC_SHA256、QA_DOC_VERSION。
#   QA_REQUIRE_GENERATED=1 时仅接受带对应标引的生成答案。
# ============================================================
set -u
set -o pipefail
SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)" || exit 2
PYTHON="${PYTHON:-python3}"
if ! command -v "$PYTHON" >/dev/null 2>&1 || [ ! -r "$SCRIPT_DIR/verify_response.py" ]; then
    echo "验收需要 Python 3 和 scripts/verify_response.py" >&2
    exit 2
fi
umask 077
if ! "$PYTHON" -B "$SCRIPT_DIR/verify_response.py" qa-config; then
    echo "请指定验收文档摘要 QA_DOC_SHA256、版本 QA_DOC_VERSION 及有效的生成模式" >&2
    exit 2
fi

GATEWAY_HOST="${GATEWAY_HOST:-localhost}"
GATEWAY_PORT="${GATEWAY_PORT:-80}"
BASE_URL="${BASE_URL:-http://${GATEWAY_HOST}:${GATEWAY_PORT}}"
TENANT_ID="${TENANT_ID:-tenant_yuzhuang_001}"

# 探针超时 / 就绪等待
CONNECT_TIMEOUT="${CONNECT_TIMEOUT:-5}"
REQUEST_TIMEOUT="${REQUEST_TIMEOUT:-180}"
WAIT_STEP="${WAIT_STEP:-5}"
GATEWAY_WAIT="${GATEWAY_WAIT:-30}"
BACKEND_WAIT="${BACKEND_WAIT:-180}"
AI_WAIT="${AI_WAIT:-150}"
WEB_WAIT="${WEB_WAIT:-150}"

# ---------- 输出着色（非 TTY 自动降级） ----------
if [ -t 1 ]; then
    GREEN=$'\033[32m'; RED=$'\033[31m'; YELLOW=$'\033[33m'; BOLD=$'\033[1m'; NC=$'\033[0m'
else
    GREEN=''; RED=''; YELLOW=''; BOLD=''; NC=''
fi

PASS_COUNT=0
FAIL_COUNT=0

# 每项探针的结论矩阵：编号 / 名称 / 状态（PASS|FAIL）
MATRIX=()

# curl 输出：响应体写入 $BODY_FILE，HTTP 状态码打印到 stdout
BODY_FILE="$(mktemp -t yuzhuang_stack_verify.XXXXXX)" || exit 2
RECEIPT_FILE="$(mktemp -t yz_receipt.XXXXXX)" || { rm -f "$BODY_FILE"; exit 2; }
trap 'rm -f "$BODY_FILE" "$RECEIPT_FILE"' EXIT

perform() {
    local method="$1" url="$2"
    shift 2
    : > "$BODY_FILE" || return 1
    local status
    status="$(curl -q -s -o "$BODY_FILE" -w '%{http_code}' \
        --connect-timeout "${CONNECT_TIMEOUT}" \
        --max-time "${REQUEST_TIMEOUT}" \
        "$@" -X "$method" "$url")" || { : > "$BODY_FILE"; return 1; }
    printf '%s' "$status"
}

verify_lookup() {
    cat "$BODY_FILE" > "$RECEIPT_FILE" || return 1
    local status
    status="$("$PYTHON" -B "$SCRIPT_DIR/verify_response.py" lookup-request < "$RECEIPT_FILE" |
        perform POST "${BASE_URL}/api/v1/orders/guest/lookup" \
            -H "Content-Type: application/json" -H "X-Tenant-Id: ${TENANT_ID}" --data-binary @-)" || return 1
    [ "$status" = "200" ] && "$PYTHON" -B "$SCRIPT_DIR/verify_response.py" lookup "$RECEIPT_FILE" < "$BODY_FILE"
}

check_body() { TENANT_ID="$TENANT_ID" "$PYTHON" -B "$SCRIPT_DIR/verify_response.py" "$1" <"$BODY_FILE"; }
get_code() { check_body code || printf '%s' INVALID; }

# 记录矩阵行并计数
record() {
    local idx="$1" name="$2" result="$3"
    MATRIX+=("${idx}|${name}|${result}")
    if [ "${result}" = "PASS" ]; then
        PASS_COUNT=$((PASS_COUNT + 1))
    else
        FAIL_COUNT=$((FAIL_COUNT + 1))
    fi
}

pass() { printf '%s[PASS]%s %s\n' "${GREEN}" "${NC}" "$1"; }
fail() { printf '%s[FAIL]%s %s\n' "${RED}" "${NC}" "$1"; }

# 等待直到 HTTP 200（可选：再校验 code=00000）；$1 名称 $2 最大等待 $3 url，其余为 curl 参数
wait_ok() {
    local name="$1" max_wait="$2" url="$3"
    shift 3
    local check_code=1
    if [ "${1:-}" = "--code-ok" ]; then
        check_code=0
        shift
    fi
    local waited=0
    while [ "${waited}" -lt "${max_wait}" ]; do
        local http
        http="$(perform GET "${url}" "$@")"
        if [ "${http}" = "200" ]; then
            if [ "${check_code}" -eq 0 ]; then
                if [ "$(get_code)" = "00000" ]; then
                    return 0
                fi
            else
                return 0
            fi
        fi
        waited=$((waited + WAIT_STEP))
        sleep "${WAIT_STEP}"
    done
    return 1
}

echo "智汇于庄 · 全栈集成验证"

# ============================================================
# 1) 网关原生存活
# ============================================================
echo
echo "${BOLD}[1/8] 网关 /healthz${NC}"
http=""
waited=0
while [ "${waited}" -lt "${GATEWAY_WAIT}" ]; do
    http="$(perform GET "${BASE_URL}/healthz")"
    [ "${http}" = "200" ] && break
    waited=$((waited + WAIT_STEP))
    sleep "${WAIT_STEP}"
done
if [ "${http}" = "200" ]; then
    pass "GET /healthz -> HTTP 200"
    record 1 "GET /healthz 网关存活" "PASS"
else
    fail "GET /healthz -> HTTP ${http:-timeout/refused}（期望 200）"
    record 1 "GET /healthz 网关存活" "FAIL"
fi

# ============================================================
# 2) backend 健康（真实 Postgres）
# ============================================================
echo
echo "${BOLD}[2/8] backend /api/v1/healthz${NC}"
if wait_ok "backend" "${BACKEND_WAIT}" "${BASE_URL}/api/v1/healthz" --code-ok; then
    pass "GET /api/v1/healthz -> HTTP 200 code=00000（Postgres 已连通）"
    record 2 "backend /api/v1/healthz" "PASS"
else
    local_http="$(perform GET "${BASE_URL}/api/v1/healthz")"
    fail "GET /api/v1/healthz -> HTTP ${local_http:-timeout/refused}, code=$(get_code)（期望 200/00000）"
    record 2 "backend /api/v1/healthz" "FAIL"
fi

# ============================================================
# 3) ai-service 健康（真实 Postgres）
# ============================================================
echo
echo "${BOLD}[3/8] ai-service /ai/v1/healthz${NC}"
if wait_ok "ai-service" "${AI_WAIT}" "${BASE_URL}/ai/v1/healthz" --code-ok; then
    pass "GET /ai/v1/healthz -> HTTP 200 code=00000（Postgres 已连通）"
    record 3 "ai-service /ai/v1/healthz" "PASS"
else
    local_http="$(perform GET "${BASE_URL}/ai/v1/healthz")"
    fail "GET /ai/v1/healthz -> HTTP ${local_http:-timeout/refused}, code=$(get_code)（期望 200/00000）"
    record 3 "ai-service /ai/v1/healthz" "FAIL"
fi

# ============================================================
# 4) C 端轻量 H5 首页（网关 /h5/ -> 容器内 nginx）
# ============================================================
echo
echo "${BOLD}[4/8] GET /h5/${NC}"
if wait_ok "h5" "${WEB_WAIT}" "${BASE_URL}/h5/"; then
    pass "GET /h5/ -> HTTP 200（C 端 H5 可访问）"
    record 4 "GET /h5/ C 端 H5 首页" "PASS"
else
    local_http="$(perform GET "${BASE_URL}/h5/")"
    fail "GET /h5/ -> HTTP ${local_http:-timeout/refused}（期望 200，非 404）"
    record 4 "GET /h5/ C 端 H5 首页" "FAIL"
fi

# ============================================================
# 5) B 端数据大屏首页（网关 /b/ -> Next.js）
#    200 或 3xx 重定向均视为可达；404 视为失败
# ============================================================
echo
echo "${BOLD}[5/8] GET /b/${NC}"
http=""
waited=0
while [ "${waited}" -lt "${WEB_WAIT}" ]; do
    http="$(perform GET "${BASE_URL}/b/")"
    case "${http}" in
        200|301|302|307|308) break ;;
    esac
    waited=$((waited + WAIT_STEP))
    sleep "${WAIT_STEP}"
done
case "${http}" in
    200|301|302|307|308)
        pass "GET /b/ -> HTTP ${http}（B 端大屏可访问）"
        record 5 "GET /b/ B 端大屏首页" "PASS"
        ;;
    *)
        fail "GET /b/ -> HTTP ${http:-timeout/refused}（期望 200/3xx，非 404）"
        record 5 "GET /b/ B 端大屏首页" "FAIL"
        ;;
esac

# ============================================================
# 6) 特产商品列表：租户∪global 共 3 款规范 SKU 在售、含真实库存
# ============================================================
echo
echo "${BOLD}[6/8] GET /api/v1/products${NC}"
http="$(perform GET "${BASE_URL}/api/v1/products" \
    -H "X-Tenant-Id: ${TENANT_ID}")"
code="$(get_code)"
if [ "$http" = 200 ] && check_body products; then
    pass "GET /products 店铺及三款 SKU 身份已核对，目标报价匹配，各自可售且有库存"
    record 6 "GET /api/v1/products 商品列表" "PASS"
else
    fail "GET /products HTTP ${http:-timeout}，业务码 ${code}。请核对各 SKU 与独立库存。"
    record 6 "GET /api/v1/products 商品列表" "FAIL"
fi

# ============================================================
# 7) 下单闭环（经网关 POST /api/v1/orders/checkout）
#    隔离商品夹具 SKU1001 价格 68.00，库存须大于零。
# ============================================================
echo
echo "${BOLD}[7/8] POST /api/v1/orders/checkout${NC}"
if [ "$FAIL_COUNT" -ne 0 ]; then
    printf '%s\n' "前置检查失败，停止创建测试订单和后续请求。" >&2
    exit 1
fi
IDEM_KEY="verify_stack_$(date +%Y%m%d%H%M%S)_$$"
checkout_body='{"orderSource":"H5_PRIVATE","remark":"全栈集成验证","items":[{"skuId":1001,"quantity":1,"expectedUnitPrice":68.00}],"receiverAddress":{"recipientName":"集成验证","phone":"13800138000","detailedAddress":"河南省周口市鹿邑县试量镇于庄村"}}'
http="$(perform POST "${BASE_URL}/api/v1/orders/checkout" \
    -H "Content-Type: application/json" \
    -H "X-Tenant-Id: ${TENANT_ID}" \
    -H "X-Idempotency-Key: ${IDEM_KEY}" \
    --data "${checkout_body}")"
code="$(get_code)"
if [ "$http" = 200 ] && check_body checkout && verify_lookup; then
    pass "POST /orders/checkout 新建库存确认订单，凭原凭证查回同一笔订单，金额匹配"
    record 7 "POST /orders/checkout 下单闭环" "PASS"
else
    fail "POST /orders/checkout 新单或凭证查回校验未通过，下单 HTTP ${http:-timeout}，业务码 ${code}"
    record 7 "POST /orders/checkout 下单闭环" "FAIL"
fi

# ============================================================
# 8) 农技 RAG 问答（经网关 POST /ai/v1/qa/ask）
#    期望 200 code=00000 且 citations 非空（本地知识库真实召回）
# ============================================================
echo
echo "${BOLD}[8/8] POST /ai/v1/qa/ask（RAG 检索召回）${NC}"
if [ "$FAIL_COUNT" -ne 0 ]; then
    printf '%s\n' "测试订单未通过，跳过可能计费的问答请求。" >&2
    exit 1
fi
qa_body='{"question":"小麦赤霉病的田间观察要点有哪些","category":"DISEASE_PEST"}'
http="$(perform POST "${BASE_URL}/ai/v1/qa/ask" \
    -H "Content-Type: application/json" \
    -H "X-Tenant-Id: ${TENANT_ID}" \
    --data "${qa_body}")"
code="$(get_code)"
qa_check=qa
[ "${QA_REQUIRE_GENERATED:-0}" = 1 ] && qa_check=generated
if [ "$http" = 200 ] && check_body "$qa_check"; then
    pass "POST /qa/ask 匿名公共域引用有效，验收模式 ${qa_check}"
    record 8 "POST /ai/v1/qa/ask 公共知识依据（${qa_check}）" "PASS"
else
    fail "POST /qa/ask HTTP ${http:-timeout}，业务码 ${code}。请核对已审核的 global 资料、版次与回答模式。"
    record 8 "POST /ai/v1/qa/ask 公共知识依据（${qa_check}）" "FAIL"
fi

# ============================================================
# 汇总（PASS/FAIL 矩阵 + 绿色 ASCII）
# ============================================================
echo
echo "----------------------------------------------"
echo "${BOLD}  探针汇总矩阵${NC}"
echo "----------------------------------------------"
for row in "${MATRIX[@]}"; do
    IFS='|' read -r idx name result <<<"${row}"
    if [ "${result}" = "PASS" ]; then
        printf '  %s[ %s ]%s %-38s %s\n' "${GREEN}" "PASS" "${NC}" "[${idx}] ${name}" "${GREEN}✓${NC}"
    else
        printf '  %s[ %s ]%s %-38s %s\n' "${RED}" "FAIL" "${NC}" "[${idx}] ${name}" "${RED}✗${NC}"
    fi
done
echo "----------------------------------------------"

if [ "${FAIL_COUNT}" -eq 0 ]; then
    printf '%s%s[PASS] %d/%d 全部通过%s\n' "${GREEN}" "${BOLD}" "${PASS_COUNT}" "$((PASS_COUNT + FAIL_COUNT))" "${NC}"
    cat <<'EOF'
  ██████╗  █████╗ ███████╗███████╗    ███████╗████████╗ █████╗  ██████╗██╗  ██╗
 ██╔════╝ ██╔══██╗██╔════╝██╔════╝    ██╔════╝╚══██╔══╝██╔══██╗██╔════╝██║ ██╔╝
 ██║      ███████║███████╗███████╗    ███████╗   ██║   ███████║██║     █████╔╝
 ██║      ██╔══██║╚════██║╚════██║    ╚════██║   ██║   ██╔══██║██║     ██╔═██╗
 ╚██████╗ ██║  ██║███████║███████║    ███████║   ██║   ██║  ██║╚██████╗██║  ██╗
  ╚═════╝ ╚═╝  ╚═╝╚══════╝╚══════╝    ╚══════╝   ╚═╝   ╚═╝  ╚═╝ ╚═════╝╚═╝  ╚═╝
EOF
    echo "All 8 Stack Checks Passed Successfully!"
    exit 0
else
    printf '%s[FAIL] %s%d 项失败 / %d 项通过%s\n' "${RED}" "${BOLD}" "${FAIL_COUNT}" "${PASS_COUNT}" "${NC}"
    echo
    echo "请按如下顺序排查失败项："
    echo "  1) docker compose -f deploy/docker-compose.yml ps            # 容器是否 Running"
    echo "  2) docker compose -f deploy/docker-compose.yml logs backend  # backend 日志"
    echo "  3) docker compose -f deploy/docker-compose.yml logs ai-service"
    echo "  4) 核对演示商品夹具与已审核的 global 版本。租户上传和待审核资料不能用于匿名问答。"
    echo "  5) 核对公共资料的版本、摘要、检索通道和限定的回答模式"
    exit 1
fi
