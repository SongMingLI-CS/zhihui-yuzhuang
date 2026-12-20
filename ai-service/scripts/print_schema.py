"""Print a reviewable PostgreSQL migration. Never read application settings or connect to a database."""
import argparse
import sys
from pathlib import Path

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.db import schema_sql as ddl


def render(dimension: int) -> str:
    statements = (
        "BEGIN",
        "SET LOCAL lock_timeout = '5s'",
        ddl.chunk_table_sql(dimension),
        ddl.CREATE_KNOWLEDGE_DOC_TABLE_SQL,
        ddl.CREATE_KNOWLEDGE_DOC_VERSION_TABLE_SQL,
        ddl.CREATE_KNOWLEDGE_CHUNK_INDEX_SQL,
        ddl.CREATE_KNOWLEDGE_DOC_INDEX_SQL,
        ddl.CREATE_MARKETING_TASK_TABLE_SQL,
        ddl.CREATE_MARKETING_TASK_INDEX_SQL,
        *ddl.MARKETING_UPGRADE_SQL,
        "COMMIT",
    )
    return "\n".join(s.strip().rstrip(";") + ";" for s in statements)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Print DDL only. Preinstall pgvector and verify the embedding dimension.")
    parser.add_argument("--dimension", type=int, required=True)
    args = parser.parse_args()
    try:
        print(render(args.dimension))
    except ValueError as exc:
        parser.error(str(exc))
