"""One SQL visibility rule for both candidate sets, before ranking or LIMIT."""
from app.db.init_tables import KNOWLEDGE_DOC_TABLE

# Unregistered chunks and pre-version uploads are invisible until reviewed.
# Avoid converting untrusted metadata to integers in the SQL predicate.
APPROVED_CHUNK = f"""
EXISTS (
    SELECT 1 FROM {KNOWLEDGE_DOC_TABLE} AS d
    WHERE d.tenant_id = c.tenant_id
      AND d.doc_title = c.doc_title
      AND d.review_status = 'APPROVED'
      AND d.version::text = c.metadata->>'version'
      AND d.content_sha256 = c.metadata->>'contentSha256'
)
"""

VISIBLE_CHUNK = f"""
(c.tenant_id = %(tenant_id)s OR c.tenant_id = 'global')
AND {APPROVED_CHUNK}
"""
