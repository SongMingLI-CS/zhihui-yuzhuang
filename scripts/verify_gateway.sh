#!/usr/bin/env bash
# ============================================================
# 智汇于庄 · 网关端到端验证脚本
#
# 校验链路（统一经 Nginx 网关反向代理，契约对齐 docs/api-spec.yaml）：
#   1) GET  /healthz                    网关原生存活       期望 HTTP 200
#   2) GET  /api/v1/healthz             backend  真实 Postgres SELECT 1
#                                      （Spring Boot）  期望 200 + code=00000
#   3) GET  /ai/v1/healthz              ai-service 真实 Postgres ping
#                                      （FastAPI）     期望 200 + code=00000
#   4) POST /api/v1/orders/checkout     下单闭环（CAS 防超卖 + 幂等）
#   仅新建且金额与库存确认状态匹配时通过，409 为失败。
#   5) POST /ai/v1/marketing/generate   多 Agent 营销生成
#   必须携带隔离测试环境运营身份，且草稿落库待审核。
#
# 不打印请求或响应体。缺少测试身份时不发起写请求。
# 用法：bash scripts/verify_gateway.sh
#   必填环境变量：获准的隔离站点 BASE_URL 和测试店铺 TENANT_ID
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
if [ -z "${MARKETING_HEADERS_FILE:-}" ] || [ ! -r "$MARKETING_HEADERS_FILE" ]; then
    echo "缺少测试环境专用的 MARKETING_HEADERS_FILE，无法验证营销授权和草稿落库。" >&2
    exit 2
fi

# Refuse accidental writes to a default shop or a local service.
if ! [[ "${BASE_URL:-}" =~ ^https?://([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\])(:[0-9]{1,5})?$ ]] ||
   ! [[ "${TENANT_ID:-}" =~ ^[a-zA-Z0-9_.-]{1,64}$ ]] || [ "$TENANT_ID" = global ]; then
    printf '%s\n' "请明确指定获准的隔离站点 BASE_URL（仅源）及测试店铺 TENANT_ID。" >&2
    exit 2
fi

# 探针超时 / 就绪等待
CONNECT_TIMEOUT="${CONNECT_TIMEOUT:-5}"
REQUEST_TIMEOUT="${REQUEST_TIMEOUT:-180}"
WAIT_STEP="${WAIT_STEP:-5}"
GATEWAY_WAIT="${GATEWAY_WAIT:-30}"
BACKEND_WAIT="${BACKEND_WAIT:-150}"
AI_WAIT="${AI_WAIT:-120}"

# ---------- 输出着色（非 TTY 自动降级） ----------
if [ -t 1 ]; then
    GREEN=$'\033[32m'; RED=$'\033[31m'; YELLOW=$'\033[33m'; BOLD=$'\033[1m'; NC=$'\033[0m'
else
    GREEN=''; RED=''; YELLOW=''; BOLD=''; NC=''
fi

PASS_COUNT=0
FAIL_COUNT=0

# curl 输出：响应体写入 $BODY_FILE，HTTP 状态码打印到 stdout
BODY_FILE="$(mktemp -t yuzhuang_verify.XXXXXX)" || exit 2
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

# HTTP and upstream-specific database state must agree.
wait_until() {
    local check="$1" max_wait="$2" url="$3" waited=0 http
    while [ "$waited" -lt "$max_wait" ]; do
        http="$(perform GET "$url")"
        if [ "$http" = "200" ] && check_body "$check"; then
            return 0
        fi
        waited=$((waited + WAIT_STEP))
        sleep "$WAIT_STEP"
    done
    return 1
}

pass() { PASS_COUNT=$((PASS_COUNT + 1)); printf '%s[PASS]%s %s\n' "${GREEN}" "${NC}" "$1"; }
fail() { FAIL_COUNT=$((FAIL_COUNT + 1)); printf '%s[FAIL]%s %s\n' "${RED}" "${NC}" "$1"; }

echo "智汇于庄 · 网关端到端验证"

# ============================================================
# 1) 网关原生存活
# ============================================================
echo
echo "${BOLD}[1/5] 网关 /healthz${NC}"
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
else
    fail "GET /healthz -> HTTP ${http:-timeout/refused}（期望 200）"
fi

# ============================================================
# 2) backend 健康（真实 Postgres）
# ============================================================
echo
echo "${BOLD}[2/5] backend /api/v1/healthz${NC}"
if wait_until "backend-health" "${BACKEND_WAIT}" "${BASE_URL}/api/v1/healthz"; then
    pass "GET /api/v1/healthz -> HTTP 200 code=00000（Postgres 已连通）"
else
    local_http="$(perform GET "${BASE_URL}/api/v1/healthz")"
    fail "GET /api/v1/healthz -> HTTP ${local_http:-timeout/refused}, code=$(get_code)（期望 200/00000）"
fi

# ============================================================
# 3) ai-service 健康（真实 Postgres）
# ============================================================
echo
echo "${BOLD}[3/5] ai-service /ai/v1/healthz${NC}"
if wait_until "ai-health" "${AI_WAIT}" "${BASE_URL}/ai/v1/healthz"; then
    pass "GET /ai/v1/healthz -> HTTP 200 code=00000（Postgres 已连通）"
else
    local_http="$(perform GET "${BASE_URL}/ai/v1/healthz")"
    fail "GET /ai/v1/healthz -> HTTP ${local_http:-timeout/refused}, code=$(get_code)（期望 200/00000）"
fi

# ============================================================
# 4) 下单闭环（CAS 防超卖 + 幂等，经网关 POST /api/v1/orders/checkout）
#    隔离商品夹具 SKU1001 价格 68.00，库存须大于零。
#    期望 200 且为新建的库存已确认订单。
# ============================================================
echo
echo "${BOLD}[4/5] POST /api/v1/orders/checkout${NC}"
if [ "$FAIL_COUNT" -ne 0 ]; then
    printf '%s\n' "前置检查失败，停止创建测试订单和后续请求。" >&2
    exit 1
fi
http="$(perform GET "${BASE_URL}/api/v1/products" -H "X-Tenant-Id: ${TENANT_ID}")"
if [ "$http" != 200 ] || ! check_body products; then
    printf '%s\n' "未确认隔离商品清单、店铺及报价，停止写入。" >&2
    exit 1
fi
IDEM_KEY="verify_gateway_$(date +%Y%m%d%H%M%S)_$$"
# 通过标准输入发送 UTF-8 JSON，避免 Windows curl 按本地代码页转换中文参数。
checkout_body='{"orderSource":"H5_PRIVATE","remark":"网关端到端验证","items":[{"skuId":1001,"quantity":1,"expectedUnitPrice":68.00}],"receiverAddress":{"recipientName":"网关验证","phone":"13800138000","detailedAddress":"河南省周口市鹿邑县试量镇于庄村"}}'
http="$(printf '%s\n' "${checkout_body}" | perform POST "${BASE_URL}/api/v1/orders/checkout" \
    -H "Content-Type: application/json" \
    -H "X-Tenant-Id: ${TENANT_ID}" \
    -H "X-Idempotency-Key: ${IDEM_KEY}" \
    --data-binary @-)"
code="$(get_code)"
if [ "$http" = 200 ] && check_body checkout && verify_lookup; then
    pass "POST /orders/checkout 新建库存确认订单，凭原凭证查回同一笔订单，金额匹配"
    :
else
    fail "POST /orders/checkout 新单或凭证查回校验未通过，下单 HTTP ${http:-timeout}，业务码 ${code}"
    :
fi

# ============================================================
# 5) AI 多 Agent 营销生成（经网关 POST /ai/v1/marketing/generate）
# ============================================================
echo
echo "${BOLD}[5/5] POST /ai/v1/marketing/generate${NC}"
if [ "$FAIL_COUNT" -ne 0 ]; then
    printf '%s\n' "测试订单未通过，跳过可能计费的营销请求。" >&2
    exit 1
fi
marketing_body='{"product_name":"于庄传统石磨小磨香油","selling_points":["古法初榨","无任何添加剂","芝麻原香浓郁"],"target_audience":"注重食品健康的家庭主妇","channel_preferences":["MOMENTS","RED_BOOK"]}'
http="$(printf '%s\n' "${marketing_body}" | perform POST "${BASE_URL}/ai/v1/marketing/generate" \
    -H "Content-Type: application/json" \
    -H "@${MARKETING_HEADERS_FILE}" \
    -H "X-Idempotency-Key: mkt_${IDEM_KEY}" \
    --data-binary @-)"
code="$(get_code)"
if [ "$http" = 200 ] && check_body marketing; then
    pass "POST /marketing/generate 已创建待审核任务"
else
    fail "营销任务未完成，HTTP ${http:-timeout}，业务码 ${code}"
fi

# ============================================================
# 汇总
# ============================================================
echo
echo "----------------------------------------------"
if [ "${FAIL_COUNT}" -eq 0 ]; then
    printf '%s%s[PASS] %d/%d 全部通过%s\n' "${GREEN}" "${BOLD}" "${PASS_COUNT}" "$((PASS_COUNT + FAIL_COUNT))" "${NC}"
    echo "All Gateway Endpoints Verified Successfully!"
    exit 0
else
    printf '%s[FAIL] %s%d 项失败 / %d 项通过%s\n' "${RED}" "${BOLD}" "${FAIL_COUNT}" "${PASS_COUNT}" "${NC}"
    echo "Verification failed. 请检查上述失败探针的响应与容器日志（docker compose -f deploy/docker-compose.yml logs）。"
    exit 1
fi
