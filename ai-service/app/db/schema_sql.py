"""Shared PostgreSQL DDL. Importing this module does not load settings or open connections."""

KNOWLEDGE_CHUNK_TABLE = "t_knowledge_chunk"


def chunk_table_sql(dimension: int) -> str:
    """Render a vector column compatible with the HNSW vector_cosine_ops index."""
    if type(dimension) is not int or not 1 <= dimension <= 2000:
        raise ValueError("HNSW vector dimension must be an integer from 1 to 2000")
    return f"""
CREATE TABLE IF NOT EXISTS {KNOWLEDGE_CHUNK_TABLE} (
    id          BIGSERIAL PRIMARY KEY,
    tenant_id   VARCHAR(64)  NOT NULL DEFAULT 'global',
    doc_title   VARCHAR(255) NOT NULL,
    page_number INT          NOT NULL DEFAULT 1,
    category    VARCHAR(64)  NOT NULL DEFAULT 'GENERAL',
    chunk_text  TEXT         NOT NULL,
    embedding   vector({dimension}),
    metadata    JSONB        NOT NULL DEFAULT '{{}}'::jsonb,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
"""


CREATE_KNOWLEDGE_CHUNK_INDEX_SQL = f"""
CREATE INDEX IF NOT EXISTS idx_{KNOWLEDGE_CHUNK_TABLE}_embedding_hnsw
ON {KNOWLEDGE_CHUNK_TABLE} USING hnsw (embedding vector_cosine_ops);
"""

KNOWLEDGE_DOC_TABLE = "t_knowledge_doc"
KNOWLEDGE_DOC_VERSION_TABLE = "t_knowledge_doc_version"

CREATE_KNOWLEDGE_DOC_TABLE_SQL = f"""
CREATE TABLE IF NOT EXISTS {KNOWLEDGE_DOC_TABLE} (
    id              BIGSERIAL PRIMARY KEY,
    tenant_id       VARCHAR(64)  NOT NULL,
    doc_title       VARCHAR(255) NOT NULL,
    source_file     VARCHAR(255) NOT NULL,
    content_type    VARCHAR(64)  NOT NULL DEFAULT 'text/plain',
    content_sha256  CHAR(64)     NOT NULL,
    file_size       BIGINT       NOT NULL DEFAULT 0,
    category        VARCHAR(64)  NOT NULL DEFAULT 'GENERAL',
    version         INT          NOT NULL DEFAULT 1,
    pages           INT          NOT NULL DEFAULT 1,
    chunks          INT          NOT NULL DEFAULT 0,
    review_status   VARCHAR(24)  NOT NULL DEFAULT 'PENDING_REVIEW',
    uploaded_by     VARCHAR(64),
    uploaded_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_by     VARCHAR(64),
    reviewed_at     TIMESTAMPTZ,
    review_comment  VARCHAR(512),
    CONSTRAINT uk_knowledge_doc_tenant_title UNIQUE (tenant_id, doc_title)
);
"""

CREATE_KNOWLEDGE_DOC_VERSION_TABLE_SQL = f"""
CREATE TABLE IF NOT EXISTS {KNOWLEDGE_DOC_VERSION_TABLE} (
    id              BIGSERIAL PRIMARY KEY,
    tenant_id       VARCHAR(64)  NOT NULL,
    doc_title       VARCHAR(255) NOT NULL,
    version         INT          NOT NULL,
    content_sha256  CHAR(64)     NOT NULL,
    file_size       BIGINT       NOT NULL DEFAULT 0,
    chunks          INT          NOT NULL DEFAULT 0,
    uploaded_by     VARCHAR(64),
    uploaded_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_knowledge_doc_version UNIQUE (tenant_id, doc_title, version)
);
"""

CREATE_KNOWLEDGE_DOC_INDEX_SQL = (
    f"CREATE INDEX IF NOT EXISTS idx_{KNOWLEDGE_DOC_TABLE}_tenant "
    f"ON {KNOWLEDGE_DOC_TABLE} (tenant_id, uploaded_at DESC);"
)

MARKETING_TASK_TABLE = "t_marketing_task"

# 审批状态
STATUS_PENDING = "PENDING_HUMAN_REVIEW"
STATUS_APPROVED = "APPROVED"
STATUS_REJECTED = "REJECTED"

CREATE_MARKETING_TASK_TABLE_SQL = f"""
CREATE TABLE IF NOT EXISTS {MARKETING_TASK_TABLE} (
    id                BIGSERIAL PRIMARY KEY,
    tenant_id         VARCHAR(64)  NOT NULL,
    product_name      VARCHAR(128) NOT NULL,
    request_payload   JSONB        NOT NULL DEFAULT '{{}}'::jsonb,
    response_payload  JSONB        NOT NULL DEFAULT '{{}}'::jsonb,
    compliance_score  INT          NOT NULL DEFAULT 0,
    compliance_passed BOOLEAN      NOT NULL DEFAULT FALSE,
    review_status     VARCHAR(32)  NOT NULL DEFAULT '{STATUS_PENDING}',
    created_by        VARCHAR(64),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_by       VARCHAR(64),
    reviewed_at       TIMESTAMPTZ,
    review_comment    VARCHAR(512),
    published_at      TIMESTAMPTZ
);
"""

CREATE_MARKETING_TASK_INDEX_SQL = (
    f"CREATE INDEX IF NOT EXISTS idx_{MARKETING_TASK_TABLE}_tenant_created "
    f"ON {MARKETING_TASK_TABLE} (tenant_id, created_at DESC);"
)


# Additive upgrade, compatible with pre-existing JSONB drafts. Historical approvals have no digest.
MARKETING_UPGRADE_SQL = (
    f"ALTER TABLE {MARKETING_TASK_TABLE} ADD COLUMN IF NOT EXISTS approved_sha256 CHAR(64)",
    f"ALTER TABLE {MARKETING_TASK_TABLE} ADD COLUMN IF NOT EXISTS published_by VARCHAR(64)",
    f"ALTER TABLE {MARKETING_TASK_TABLE} ADD COLUMN IF NOT EXISTS publication_note VARCHAR(500)",
    f"""CREATE TABLE IF NOT EXISTS t_marketing_generation (
        tenant_id VARCHAR(64) NOT NULL,
        user_id BIGINT NOT NULL,
        intent_key VARCHAR(96) NOT NULL,
        request_sha256 CHAR(64) NOT NULL,
        task_id BIGINT UNIQUE REFERENCES {MARKETING_TASK_TABLE}(id),
        started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
        finished_at TIMESTAMPTZ,
        PRIMARY KEY (tenant_id, user_id, intent_key)
    )""",
)
