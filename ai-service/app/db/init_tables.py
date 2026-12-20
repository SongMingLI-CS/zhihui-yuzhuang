"""知识库表结构初始化：``t_knowledge_chunk``。

- 提供同步 / 异步两个实现，均可独立执行（各自建立一条直连连接），
  不依赖 ``app.db.session`` 的连接池是否已打开；
- 幂等：``CREATE TABLE / CREATE INDEX IF NOT EXISTS`` 可安全重复调用；
- 建表前确保 ``vector`` 扩展存在（单连接内执行，避免并发 CREATE 冲突）。

约定：
- ``embedding`` 列维度取 ``settings.embedding_dim``（默认 1536，
  与 EMBEDDING_MODEL=text-embedding-3-small 一致）；
- 为 ``embedding`` 建 HNSW 余弦索引 ``vector_cosine_ops``，支持
  ``<=>`` 相似度检索。当表数据量较小（< ~1 万行）时顺序扫描通常更快，
  索引不影响正确性。
"""

from __future__ import annotations

import psycopg

from app.config import get_settings
from app.db.schema_sql import (
    CREATE_KNOWLEDGE_CHUNK_INDEX_SQL,
    CREATE_KNOWLEDGE_DOC_INDEX_SQL,
    CREATE_KNOWLEDGE_DOC_TABLE_SQL,
    CREATE_KNOWLEDGE_DOC_VERSION_TABLE_SQL,
    KNOWLEDGE_CHUNK_TABLE,
    KNOWLEDGE_DOC_TABLE,
    KNOWLEDGE_DOC_VERSION_TABLE,
    chunk_table_sql,
)

settings = get_settings()

__all__ = [
    "KNOWLEDGE_CHUNK_TABLE",
    "KNOWLEDGE_DOC_TABLE",
    "KNOWLEDGE_DOC_VERSION_TABLE",
    "EMBEDDING_DIM",
    "CREATE_KNOWLEDGE_CHUNK_TABLE_SQL",
    "CREATE_KNOWLEDGE_CHUNK_INDEX_SQL",
    "CREATE_KNOWLEDGE_DOC_TABLE_SQL",
    "CREATE_KNOWLEDGE_DOC_VERSION_TABLE_SQL",
    "CREATE_KNOWLEDGE_DOC_INDEX_SQL",
    "init_knowledge_chunk_table",
    "init_knowledge_chunk_table_sync",
]

EMBEDDING_DIM = settings.embedding_dim
CREATE_KNOWLEDGE_CHUNK_TABLE_SQL = chunk_table_sql(EMBEDDING_DIM)


async def init_knowledge_chunk_table() -> None:
    """异步初始化：确保 vector 扩展 + ``t_knowledge_chunk`` 表 + HNSW 索引就绪。

    使用一条独立异步连接执行，自动提交事务，调用方无需管理连接池。
    """
    # Production uses an explicitly provisioned schema and a runtime role without DDL.
    if settings.is_production:
        return
    conn = await psycopg.AsyncConnection.connect(settings.database_url)
    try:
        async with conn.transaction():
            await conn.execute("CREATE EXTENSION IF NOT EXISTS vector")
            await conn.execute(CREATE_KNOWLEDGE_CHUNK_TABLE_SQL)
            await conn.execute(CREATE_KNOWLEDGE_CHUNK_INDEX_SQL)
            await conn.execute(CREATE_KNOWLEDGE_DOC_TABLE_SQL)
            await conn.execute(CREATE_KNOWLEDGE_DOC_VERSION_TABLE_SQL)
            await conn.execute(CREATE_KNOWLEDGE_DOC_INDEX_SQL)
    finally:
        await conn.close()


def init_knowledge_chunk_table_sync() -> None:
    """同步初始化：确保 vector 扩展 + ``t_knowledge_chunk`` 表 + HNSW 索引就绪。

    使用一条独立同步连接执行，自动提交事务；供 CLI / 运维脚本调用。
    """
    conn = psycopg.connect(settings.database_url)
    try:
        with conn.transaction():
            conn.execute("CREATE EXTENSION IF NOT EXISTS vector")
            conn.execute(CREATE_KNOWLEDGE_CHUNK_TABLE_SQL)
            conn.execute(CREATE_KNOWLEDGE_CHUNK_INDEX_SQL)
            conn.execute(CREATE_KNOWLEDGE_DOC_TABLE_SQL)
            conn.execute(CREATE_KNOWLEDGE_DOC_VERSION_TABLE_SQL)
            conn.execute(CREATE_KNOWLEDGE_DOC_INDEX_SQL)
    finally:
        conn.close()
