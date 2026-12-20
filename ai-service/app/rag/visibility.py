"""One SQL visibility rule for both candidate sets, before ranking or LIMIT."""
from app.db.init_tables import KNOWLEDGE_DOC_TABLE


def _calendar_date(key: str) -> str:
    """Accept canonical ISO dates only. Never cast untrusted text directly to date."""
    raw = f"(c.metadata->>'{key}')"
    # The regex and year guard make the first day of this month safe to build.
    # Round-trip a day offset to reject e.g. February 30 without aborting the query.
    return f"""
    CASE WHEN {raw} ~ '^[0-9]{{4}}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])$'
              AND left({raw}, 4) <> '0000'
         THEN to_char(make_date(left({raw}, 4)::int, substr({raw}, 6, 2)::int, 1)
                      + (right({raw}, 2)::int - 1), 'YYYY-MM-DD') = {raw}
         ELSE FALSE END"""


# The upload and QA checks use inclusive dates in UTC+8, independent of the
# PostgreSQL session timezone. Only non-policy material can be undated.
VALID_WINDOW = f"""
(
    (c.category <> 'POLICY' AND c.metadata->>'validFrom' IS NULL
                            AND c.metadata->>'validUntil' IS NULL)
    OR (
        to_char(statement_timestamp() AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM-DD')
            BETWEEN c.metadata->>'validFrom' AND c.metadata->>'validUntil'
        AND {_calendar_date('validFrom')}
        AND {_calendar_date('validUntil')}
    )
)
"""

# Unregistered chunks and pre-version uploads are invisible until reviewed.
# Version and digest are mandatory. Optional legacy copies of the identity
# must agree with the relational columns whenever present.
APPROVED_CHUNK = f"""
EXISTS (
    SELECT 1 FROM {KNOWLEDGE_DOC_TABLE} AS d
    WHERE d.tenant_id = c.tenant_id
      AND d.doc_title = c.doc_title
      AND d.category = c.category
      AND d.review_status = 'APPROVED'
      AND d.version > 0
      AND d.version::text = c.metadata->>'version'
      AND d.content_sha256 = c.metadata->>'contentSha256'
      AND d.content_sha256 ~ '^[0-9a-f]{{64}}$'
)
AND COALESCE(c.metadata->>'tenantId', c.tenant_id) = c.tenant_id
AND COALESCE(c.metadata->>'docTitle', c.doc_title) = c.doc_title
AND COALESCE(c.metadata->>'category', c.category) = c.category
AND {VALID_WINDOW}
"""

VISIBLE_CHUNK = f"""
(c.tenant_id = %(tenant_id)s OR c.tenant_id = 'global')
AND {APPROVED_CHUNK}
"""
