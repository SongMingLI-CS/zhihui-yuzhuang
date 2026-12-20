#!/usr/bin/env bash
# 仅在隔离环境用现行镜像加载选定夹具。每个文件各自生成待审版本。
# 重跑会替换本租户的当前版。审核员核对后才可用于检索。
set -euo pipefail

COMPOSE_FILE="${COMPOSE_FILE:-deploy/docker-compose.yml}"

# docker compose 命令必须以「数组」形式保存并展开（"${COMPOSE_CMD[@]}"）。
# 若按字符串保存并加引号执行（"${COMPOSE}"），"docker compose" 会被 bash
# 当成单个命令名 → command not found（rc=127），进而误报「服务未运行」。
COMPOSE_CMD=(docker compose)
if [[ -n "${COMPOSE:-}" ]]; then
    # 允许外部覆盖，例如：COMPOSE="docker-compose" 或 COMPOSE="docker /opt/bin/compose"
    read -r -a COMPOSE_CMD <<< "${COMPOSE}"
fi

TENANT_ID="${TENANT_ID:-tenant_yuzhuang_001}"
# 映射：源文档名(容器内路径) -> 知识分类
#   仅处理本次交付的两份属地化文档；yuzhuang_wheat_guide.txt 属于既有样例，不动。
DOC_PAIRS=(
    "luyi_wheat_pest_control_2026.txt|DISEASE_PEST"
    "luyi_subsidy_policy_2026.txt|POLICY"
)

# docker compose 按【服务名】寻址（非 container_name）
AI_SERVICE="ai-service"
POSTGRES_SVC="postgres"

if [ -t 1 ]; then
    GREEN=$'\033[32m'; RED=$'\033[31m'; YELLOW=$'\033[33m'; BOLD=$'\033[1m'; NC=$'\033[0m'
else
    GREEN=''; RED=''; YELLOW=''; NC=''; BOLD=''
fi

say() { printf '%s\n' "$*"; }
ok()  { printf '%s[ OK ]%s %s\n' "${GREEN}" "${NC}" "$*"; }
warn(){ printf '%s[WARN]%s %s\n' "${YELLOW}" "${NC}" "$*"; }
die() { printf '%s[FAIL]%s %s\n' "${RED}" "${NC}" "$*" >&2; exit 1; }

echo "${BOLD}==> 智汇于庄 · RAG 文档向量化入库（租户 ${TENANT_ID}）${NC}"

# ---------- 0) 前置检查：容器在跑 ----------
if ! command -v docker >/dev/null 2>&1; then
    die "未检测到 docker，请先安装并启动 Docker Desktop。"
fi
if [ -z "$("${COMPOSE_CMD[@]}" -f "${COMPOSE_FILE}" ps -q "${AI_SERVICE}" 2>/dev/null)" ]; then
    die "ai-service 服务未运行。请先执行：make all-up（或 docker compose -f ${COMPOSE_FILE} up -d ai-service postgres）"
fi
if [ -z "$("${COMPOSE_CMD[@]}" -f "${COMPOSE_FILE}" ps -q "${POSTGRES_SVC}" 2>/dev/null)" ]; then
    die "postgres 服务未运行。请先执行：make all-up"
fi
# 旧镜像可能绕过登记表，拒绝直接删除切片或向运行中的容器复制旧脚本。
if ! "${COMPOSE_CMD[@]}" -f "${COMPOSE_FILE}" exec -T "${AI_SERVICE}" \
    python scripts/ingest_docs.py --help | grep -q -- '--file-name'; then
    die "镜像缺少版本化入库入口，请核对 ai-service 镜像。"
fi
for pair in "${DOC_PAIRS[@]}"; do
    file="${pair%%|*}"
    "${COMPOSE_CMD[@]}" -f "${COMPOSE_FILE}" exec -T "${AI_SERVICE}" \
        test -f "/app/data/raw_docs/${file}" || die "指定夹具缺失"
done
for pair in "${DOC_PAIRS[@]}"; do
    "${COMPOSE_CMD[@]}" -f "${COMPOSE_FILE}" exec -T "${AI_SERVICE}" \
        python scripts/ingest_docs.py --input-dir /app/data/raw_docs \
        --file-name "${pair%%|*}" --tenant-id "${TENANT_ID}" \
        --category "${pair##*|}" --init-table --verbose
done
ok "文档已登记，仍需核对切片并审核。仅 global 的已审核版本可供匿名问答。"
