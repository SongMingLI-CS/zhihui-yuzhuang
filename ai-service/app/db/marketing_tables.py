"""营销生成任务表结构（阶段 F：生成/审批/发布持久化）。

``t_marketing_task`` 一行 = 一次营销生成任务，含：
- 输入（request_payload）与输出（response_payload）原始 JSON，便于追溯与版本对比；
- 合规结果（compliance_score/passed）快照；
- 审批状态机（PENDING_HUMAN_REVIEW → APPROVED / REJECTED）与审批人/时间/意见；
- 发布留痕（published_at，仅 APPROVED 后可写）。

幂等：``CREATE TABLE IF NOT EXISTS``，可安全重复调用。
"""

from __future__ import annotations

import psycopg

from app.config import get_settings
from app.db.schema_sql import (
    CREATE_MARKETING_TASK_INDEX_SQL,
    CREATE_MARKETING_TASK_TABLE_SQL,
    MARKETING_TASK_TABLE,
    MARKETING_UPGRADE_SQL,
    STATUS_APPROVED,
    STATUS_PENDING,
    STATUS_REJECTED,
)

settings = get_settings()


async def init_marketing_task_table() -> None:
    """确保 ``t_marketing_task`` 表与索引就绪（幂等）。"""
    # Production uses an explicitly provisioned schema and a runtime role without DDL.
    if settings.is_production:
        return
    conn = await psycopg.AsyncConnection.connect(settings.database_url)
    try:
        async with conn.transaction():
            await conn.execute(CREATE_MARKETING_TASK_TABLE_SQL)
            await conn.execute(CREATE_MARKETING_TASK_INDEX_SQL)
            for statement in MARKETING_UPGRADE_SQL:
                await conn.execute(statement)
    finally:
        await conn.close()


def init_marketing_task_table_sync() -> None:
    """同步初始化（供脚本/运维调用）。"""
    conn = psycopg.connect(settings.database_url)
    try:
        with conn.transaction():
            conn.execute(CREATE_MARKETING_TASK_TABLE_SQL)
            conn.execute(CREATE_MARKETING_TASK_INDEX_SQL)
            for statement in MARKETING_UPGRADE_SQL:
                conn.execute(statement)
    finally:
        conn.close()


__all__ = [
    "MARKETING_TASK_TABLE",
    "MARKETING_UPGRADE_SQL",
    "STATUS_APPROVED",
    "STATUS_PENDING",
    "STATUS_REJECTED",
    "CREATE_MARKETING_TASK_TABLE_SQL",
    "CREATE_MARKETING_TASK_INDEX_SQL",
    "init_marketing_task_table",
    "init_marketing_task_table_sync",
]
