"""知识库管理服务：文档登记（版本/哈希/上传者/审核）+ 上传入库 + 列表 + 删除。

阶段 F 增强：
- 上传按扩展名隔离解析（txt/md/pdf），校验大小、魔数、页数（见 ``app.rag.document_loader``）；
- 每次上传登记 ``t_knowledge_doc``（当前版本）+ ``t_knowledge_doc_version``（版本历史），
  记录内容 SHA-256、上传者、页数、切片数，审核状态重置为 PENDING_REVIEW；
- 列表在 chunk 聚合基础上合并登记表元数据（历史数据无登记行时回退默认值，向后兼容）；
- 提供审核（APPROVED/REJECTED）与版本历史查询；租户/上传者/审核人均由调用方
  从已验证身份传入，服务不信任请求体。
"""

from __future__ import annotations

from app.capacity import embedding_workers, document_workers, Busy
import hashlib
import json
import logging
from datetime import date
from typing import List, Sequence

from pgvector import Vector

from app.config import get_settings
from app.db.init_tables import (
    KNOWLEDGE_CHUNK_TABLE,
    KNOWLEDGE_DOC_TABLE,
    KNOWLEDGE_DOC_VERSION_TABLE,
    init_knowledge_chunk_table,
)
from app.db.session import connection
from app.rag.document_loader import (
    DocumentValidationError,
    ExtractedPage,
    load_document,
    suffix_of,
)
from app.rag.embedder import Embedder, build_embedder
from app.rag.splitter import DocumentChunk, DocumentSplitter
from app.schemas.knowledge import (
    KnowledgeDeleteResponse,
    KnowledgeRevision,
    KnowledgeDocItem,
    KnowledgeReviewResponse,
    KnowledgePreview,
    KnowledgePreviewChunk,
    KnowledgeUploadResponse,
    KnowledgeVersionItem,
)

logger = logging.getLogger(__name__)

_CONTENT_TYPES = {
    "txt": "text/plain",
    "md": "text/markdown",
    "markdown": "text/markdown",
    "pdf": "application/pdf",
}

_INSERT_CHUNK_SQL = f"""
INSERT INTO {KNOWLEDGE_CHUNK_TABLE}
    (tenant_id, doc_title, page_number, category, chunk_text, embedding, metadata)
VALUES (%(tenant_id)s, %(doc_title)s, %(page_number)s, %(category)s,
        %(chunk_text)s, %(embedding)s, %(metadata)s::jsonb)
"""

_LIST_DOCS_SQL = f"""
SELECT d.id, d.tenant_id, d.doc_title, d.uploaded_at AS created_at,
       d.category, d.version, d.content_sha256, d.file_size, d.pages,
       d.chunks, d.review_status, d.source_file,
       CASE WHEN scope.manage THEN d.uploaded_by END AS uploaded_by,
       CASE WHEN scope.manage THEN d.reviewed_by END AS reviewed_by,
       d.reviewed_at,
       CASE WHEN scope.manage THEN d.review_comment END AS review_comment
FROM {KNOWLEDGE_DOC_TABLE} AS d
CROSS JOIN LATERAL (
  SELECT CASE WHEN d.tenant_id = 'global' THEN %(manage_global)s::boolean
              ELSE %(manage_local)s::boolean END AS manage
) AS scope
WHERE d.tenant_id IN (%(tenant_id)s, 'global')
  AND (scope.manage OR (
       d.review_status = 'APPROVED' AND d.chunks > 0 AND d.chunks = (
         SELECT COUNT(*) FROM {KNOWLEDGE_CHUNK_TABLE} AS c
         WHERE c.tenant_id=d.tenant_id AND c.doc_title=d.doc_title
           AND c.metadata->>'version' = d.version::text
           AND c.metadata->>'contentSha256' = d.content_sha256
       )
  ))
ORDER BY d.uploaded_at DESC, d.id DESC
"""

_SOURCE_SQL = f"""
SELECT version FROM {KNOWLEDGE_DOC_VERSION_TABLE}
WHERE tenant_id=%(tenant_id)s AND doc_title=%(doc_title)s
  AND version=%(version)s AND content_sha256=%(content_sha256)s AND file_size=%(file_size)s
"""

_NEXT_VERSION_SQL = f"""
SELECT COALESCE(MAX(version), 0) + 1 AS next_version
FROM (
    SELECT version FROM {KNOWLEDGE_DOC_VERSION_TABLE}
    WHERE tenant_id = %(tenant_id)s AND doc_title = %(doc_title)s
    UNION ALL
    SELECT version FROM {KNOWLEDGE_DOC_TABLE}
    WHERE tenant_id = %(tenant_id)s AND doc_title = %(doc_title)s
) AS versions
"""

# Serialize both an absent first upload and updates to the same logical title.
_TITLE_LOCK_SQL = """
SELECT pg_advisory_xact_lock(hashtextextended(
    CAST(%(tenant_id)s AS text) || ':' || CAST(%(doc_title)s AS text), 0))
"""

_UPSERT_DOC_SQL = f"""
INSERT INTO {KNOWLEDGE_DOC_TABLE}
    (tenant_id, doc_title, source_file, content_type, content_sha256, file_size,
     category, version, pages, chunks, review_status, uploaded_by, uploaded_at)
VALUES (%(tenant_id)s, %(doc_title)s, %(source_file)s, %(content_type)s, %(content_sha256)s,
        %(file_size)s, %(category)s, %(version)s, %(pages)s, %(chunks)s,
        'PENDING_REVIEW', %(uploaded_by)s, CURRENT_TIMESTAMP)
ON CONFLICT (tenant_id, doc_title) DO UPDATE SET
    source_file     = EXCLUDED.source_file,
    content_type    = EXCLUDED.content_type,
    content_sha256  = EXCLUDED.content_sha256,
    file_size       = EXCLUDED.file_size,
    category        = EXCLUDED.category,
    version         = EXCLUDED.version,
    pages           = EXCLUDED.pages,
    chunks          = EXCLUDED.chunks,
    review_status   = 'PENDING_REVIEW',
    uploaded_by     = EXCLUDED.uploaded_by,
    uploaded_at     = CURRENT_TIMESTAMP,
    reviewed_by     = NULL,
    reviewed_at     = NULL,
    review_comment  = NULL
"""

_INSERT_VERSION_SQL = f"""
INSERT INTO {KNOWLEDGE_DOC_VERSION_TABLE}
    (tenant_id, doc_title, version, content_sha256, file_size, chunks, uploaded_by, uploaded_at)
VALUES (%(tenant_id)s, %(doc_title)s, %(version)s, %(content_sha256)s, %(file_size)s,
        %(chunks)s, %(uploaded_by)s, CURRENT_TIMESTAMP)
"""

_PREVIEW_SQL = f"""
SELECT c.page_number, c.chunk_text, d.chunks, d.category,
       c.metadata->>'validFrom' AS valid_from, c.metadata->>'validUntil' AS valid_until
FROM {KNOWLEDGE_CHUNK_TABLE} AS c
JOIN {KNOWLEDGE_DOC_TABLE} AS d
  ON d.tenant_id = c.tenant_id AND d.doc_title = c.doc_title
 AND d.version::text = c.metadata->>'version'
 AND d.content_sha256 = c.metadata->>'contentSha256'
WHERE d.tenant_id = %(tenant_id)s AND d.doc_title = %(doc_title)s
  AND d.version = %(version)s AND d.content_sha256 = %(content_sha256)s
ORDER BY c.id
"""

_REVIEW_SQL = f"""
UPDATE {KNOWLEDGE_DOC_TABLE} AS d
SET review_status = %(status)s,
    reviewed_by = %(reviewed_by)s,
    reviewed_at = CURRENT_TIMESTAMP,
    review_comment = %(comment)s
WHERE tenant_id = %(tenant_id)s AND doc_title = %(doc_title)s
  AND version = %(version)s AND content_sha256 = %(content_sha256)s
  AND (review_status = 'PENDING_REVIEW'
       OR (review_status = 'APPROVED' AND %(status)s = 'REJECTED'))
  AND (%(status)s <> 'APPROVED' OR (d.chunks > 0 AND d.chunks = (
        SELECT COUNT(*) FROM {KNOWLEDGE_CHUNK_TABLE} AS c
        WHERE c.tenant_id = d.tenant_id AND c.doc_title = d.doc_title
          AND c.metadata->>'version' = d.version::text
          AND c.metadata->>'contentSha256' = d.content_sha256
  )))
"""

_LIST_VERSIONS_SQL = f"""
SELECT version, content_sha256, file_size, chunks, uploaded_by, uploaded_at
FROM {KNOWLEDGE_DOC_VERSION_TABLE}
WHERE tenant_id = %(tenant_id)s AND doc_title = %(doc_title)s
ORDER BY version DESC
"""

_DELETE_DOC_SQL = f"""
DELETE FROM {KNOWLEDGE_CHUNK_TABLE}
WHERE tenant_id = %(tenant_id)s AND doc_title = %(title)s
"""

_DELETE_DOC_META_SQL = f"""
DELETE FROM {KNOWLEDGE_DOC_TABLE}
WHERE tenant_id = %(tenant_id)s AND doc_title = %(title)s
  AND version = %(version)s AND content_sha256 = %(content_sha256)s
"""


class KnowledgeServiceError(Exception):
    """知识库管理业务错误（消息直接返回调用方）。"""


class KnowledgeService:
    """知识库管理服务（异步连接池执行 SQL）。"""

    def __init__(
        self,
        splitter: DocumentSplitter | None = None,
        embedder: Embedder | None = None,
    ) -> None:
        self.settings = get_settings()
        self.splitter = splitter or DocumentSplitter()
        self.embedder = embedder if embedder is not None else build_embedder()

    # ---------------------------------------------------------------- 列表

    async def list_docs(
        self, tenant_id: str, *, manage_local: bool = False, manage_global: bool = False,
    ) -> List[KnowledgeDocItem]:
        """同一个数据库快照中核对版本、切片数和可见范围。缺表时拒绝降级。"""
        await init_knowledge_chunk_table()
        if not tenant_id:
            raise KnowledgeServiceError("缺少知识库范围")
        async with connection() as conn:
            async with conn.cursor() as cur:
                await cur.execute(_LIST_DOCS_SQL, {
                    "tenant_id": tenant_id, "manage_local": manage_local, "manage_global": manage_global,
                })
                rows = await cur.fetchall()
        return [
            KnowledgeDocItem(
                id=r["id"], tenantId=r["tenant_id"], title=r["doc_title"], source=r["source_file"],
                category=r["category"], version=r["version"], contentSha256=r["content_sha256"],
                createdAt=r["created_at"].isoformat(), pages=r["pages"], chunks=r["chunks"],
                reviewStatus=r["review_status"], fileSize=r["file_size"], uploadedBy=r["uploaded_by"] or "",
                reviewedBy=r["reviewed_by"] or "", reviewComment=r["review_comment"] or "",
                reviewedAt=r["reviewed_at"].isoformat() if r["reviewed_at"] else "",
            )
            for r in rows
        ]

    async def _verify_source(self, source: KnowledgeRevision, file_size: int) -> None:
        async with connection() as conn:
            async with conn.cursor() as cur:
                await cur.execute(_SOURCE_SQL, {
                    "tenant_id": source.tenantId, "doc_title": source.title, "version": source.version,
                    "content_sha256": source.contentSha256, "file_size": file_size,
                })
                if not await cur.fetchone():
                    raise KnowledgeServiceError("历史版本无法核对，需管理员查验原件")

    async def upload_document(
        self,
        tenant_id: str,
        filename: str,
        raw: bytes,
        category: str = "GENERAL",
        uploaded_by: str = "",
        restore_from: KnowledgeRevision | None = None,
        valid_from: date | None = None, valid_until: date | None = None,
    ) -> KnowledgeUploadResponse:
        """校验并解析文档 → 切片 → 向量化 → 单事务写入切片 + 登记文档版本。"""
        await init_knowledge_chunk_table()

        if ((valid_from is None) != (valid_until is None)
                or (valid_from is not None and valid_from > valid_until)
                or (category.strip().upper()=="POLICY" and valid_from is None)):
            raise KnowledgeServiceError("政策资料需注明有效起止日期，且起始日不得晚于结束日")
        if not tenant_id or len(filename)>255 or "/" in filename or chr(92) in filename or len(category.strip().upper())>64:
            raise KnowledgeServiceError("无效的知识资料标识")
        title = filename.rsplit(".", 1)[0].strip() or filename.strip()
        content_sha256 = hashlib.sha256(raw).hexdigest()
        if restore_from is not None:
            if (restore_from.tenantId,restore_from.title,restore_from.contentSha256) != (tenant_id,title,content_sha256):
                raise KnowledgeServiceError("历史原件与版本不符")
            await self._verify_source(restore_from,len(raw))

        # 1) 隔离解析（扩展名/大小/魔数/页数校验在此统一执行）
        try:
            pages: List[ExtractedPage] = await document_workers.run(load_document, filename, raw, timeout=15)
        except DocumentValidationError as exc:
            raise KnowledgeServiceError("文件格式或内容不符合要求") from exc

        if not title:
            raise KnowledgeServiceError("无法从文件名推导文档标题")

        # 2) 逐页切片（保留真实页码，便于引用定位）
        chunks: List[DocumentChunk] = []
        offset = 0
        for page in pages:
            page_chunks = self.splitter.split_text(
                page.text,
                page_number=page.page_number,
                chunk_index_offset=offset,
                doc_title=title,
            )
            offset += len(page_chunks)
            chunks.extend(page_chunks)
        if not chunks:
            raise KnowledgeServiceError("切片结果为空，请检查文档正文是否过短")

        # 3) 向量化（可能调用远端端点，放入线程池避免阻塞事件循环）
        if len(chunks)>1024:
            raise KnowledgeServiceError("切片过多，请拆分资料后再上传")
        try:
            vectors: Sequence[Vector] = await embedding_workers.run(
                self.embedder.embed_texts, [c.chunk_text for c in chunks],timeout=70
            )
        except (Busy,TimeoutError):
            raise
        except Exception as exc:
            raise Busy("向量化服务不可用") from exc
        if len(vectors) != len(chunks):
            raise KnowledgeServiceError(
                f"向量化数量不一致 chunks={len(chunks)} vectors={len(vectors)}"
            )

        effective_category = (category or "GENERAL").strip().upper() or "GENERAL"
        suffix = suffix_of(filename)
        content_type = _CONTENT_TYPES.get(suffix, "application/octet-stream")

        # 4) 单事务：写切片 + 登记文档与版本
        version = await self._register_and_insert(
            tenant_id=tenant_id,
            filename=filename,
            title=title,
            category=effective_category,
            content_type=content_type,
            content_sha256=content_sha256,
            file_size=len(raw),
            pages=len(pages),
            chunks=chunks,
            vectors=vectors,
            uploaded_by=uploaded_by,
            restored_from=restore_from.version if restore_from else None,
            valid_from=valid_from, valid_until=valid_until,
        )

        logger.info("knowledge_uploaded chunks=%d version=%d",len(chunks),version)
        return KnowledgeUploadResponse(
            title=title,
            tenantId=tenant_id,
            category=effective_category,
            chunks=len(chunks),
            embeddingMode=self.embedder.mode,
            version=version,
            pages=len(pages),
            fileSize=len(raw),
            contentSha256=content_sha256,
            reviewStatus="PENDING_REVIEW",
        )

    async def _register_and_insert(
        self,
        *,
        tenant_id: str,
        filename: str,
        title: str,
        category: str,
        content_type: str,
        content_sha256: str,
        file_size: int,
        pages: int,
        chunks: List[DocumentChunk],
        vectors: Sequence[Vector],
        uploaded_by: str,
        restored_from: int | None = None,
        valid_from: date | None = None, valid_until: date | None = None,
    ) -> int:
        """单事务：登记文档（当前版本）+ 追加版本历史 + 写入全部切片；返回版本号。"""
        async with connection() as conn:
            async with conn.transaction():
                async with conn.cursor() as cur:
                    await cur.execute(_TITLE_LOCK_SQL, {"tenant_id": tenant_id, "doc_title": title})
                    await cur.execute(
                        _NEXT_VERSION_SQL, {"tenant_id": tenant_id, "doc_title": title}
                    )
                    row = await cur.fetchone()
                    version = int(row["next_version"]) if row else 1

                    await cur.execute(
                        _UPSERT_DOC_SQL,
                        {
                            "tenant_id": tenant_id,
                            "doc_title": title,
                            "source_file": filename,
                            "content_type": content_type,
                            "content_sha256": content_sha256,
                            "file_size": file_size,
                            "category": category,
                            "version": version,
                            "pages": pages,
                            "chunks": len(chunks),
                            "uploaded_by": uploaded_by,
                        },
                    )
                    await cur.execute(
                        _INSERT_VERSION_SQL,
                        {
                            "tenant_id": tenant_id,
                            "doc_title": title,
                            "version": version,
                            "content_sha256": content_sha256,
                            "file_size": file_size,
                            "chunks": len(chunks),
                            "uploaded_by": uploaded_by,
                        },
                    )
                    # 覆盖上传：先清掉旧版本切片，避免同一文档新旧切片混杂
                    await cur.execute(
                        _DELETE_DOC_SQL, {"tenant_id": tenant_id, "title": title}
                    )
                    for chunk, vec in zip(chunks, vectors, strict=True):
                        metadata = json.dumps(
                            {
                                "source": filename,
                                "category": category,
                                "tenantId": tenant_id,
                                "docTitle": title,
                                "version": version,
                                "contentSha256": content_sha256,
                                "restoredFrom": restored_from,
                                "validFrom": valid_from.isoformat() if valid_from else None,
                                "validUntil": valid_until.isoformat() if valid_until else None,
                            },
                            ensure_ascii=False,
                        )
                        await cur.execute(
                            _INSERT_CHUNK_SQL,
                            {
                                "tenant_id": tenant_id,
                                "doc_title": title,
                                "page_number": chunk.page_number,
                                "category": category,
                                "chunk_text": chunk.chunk_text,
                                "embedding": vec,
                                "metadata": metadata,
                            },
                        )
        return version

    # ---------------------------------------------------------------- 审核

    async def preview_doc(
        self, *, tenant_id: str, title: str, version: int, content_sha256: str
    ) -> KnowledgePreview:
        """Show reviewers the current extracted text in ingestion order."""
        async with connection() as conn:
            async with conn.cursor() as cur:
                await cur.execute(_PREVIEW_SQL, {
                    "tenant_id": tenant_id, "doc_title": title,
                    "version": version, "content_sha256": content_sha256,
                })
                rows = await cur.fetchall()
        if not rows or len(rows) != rows[0]["chunks"]:
            raise KnowledgeServiceError("文档已变更或切片不完整，请刷新后核对")
        validity = {(r.get("valid_from"),r.get("valid_until")) for r in rows}
        if len(validity)!=1:
            raise KnowledgeServiceError("切片有效期不一致，请重新导入")
        return KnowledgePreview(
            category=rows[0].get("category","GENERAL"),
            validFrom=rows[0].get("valid_from"), validUntil=rows[0].get("valid_until"),
            tenantId=tenant_id, title=title, version=version, contentSha256=content_sha256,
            chunks=[KnowledgePreviewChunk(page=r["page_number"], text=r["chunk_text"]) for r in rows],
        )

    async def review_doc(
        self,
        tenant_id: str,
        title: str,
        status: str,
        reviewed_by: str,
        version: int,
        content_sha256: str,
        comment: str = "",
    ) -> KnowledgeReviewResponse:
        """审核文档（APPROVED/REJECTED）；未登记文档返回业务错误。"""
        await init_knowledge_chunk_table()
        if status not in {"APPROVED", "REJECTED"}:
            raise KnowledgeServiceError("审核结论仅支持 APPROVED / REJECTED")
        async with connection() as conn:
            async with conn.transaction():
                async with conn.cursor() as cur:
                    await cur.execute(
                        _REVIEW_SQL + f""" RETURNING reviewed_at, category,
                          (SELECT MIN(c.metadata->>'validFrom') FROM {KNOWLEDGE_CHUNK_TABLE} c
                           WHERE c.tenant_id=d.tenant_id AND c.doc_title=d.doc_title) AS valid_from,
                          (SELECT MIN(c.metadata->>'validUntil') FROM {KNOWLEDGE_CHUNK_TABLE} c
                           WHERE c.tenant_id=d.tenant_id AND c.doc_title=d.doc_title) AS valid_until,
                          (SELECT COUNT(DISTINCT ROW(c.metadata->>'validFrom', c.metadata->>'validUntil'))=1
                           FROM {KNOWLEDGE_CHUNK_TABLE} c
                           WHERE c.tenant_id=d.tenant_id AND c.doc_title=d.doc_title) AS date_consistent""",
                        {
                            "status": status,
                            "version": version,
                            "content_sha256": content_sha256,
                            "reviewed_by": reviewed_by,
                            "comment": comment or None,
                            "tenant_id": tenant_id,
                            "doc_title": title,
                        },
                    )
                    if cur.rowcount != 1:
                        raise KnowledgeServiceError("文档已变更、切片不完整或不可审核，请刷新后重试")
                    receipt = await cur.fetchone()
                    if not receipt or receipt["reviewed_at"] is None:
                        raise KnowledgeServiceError("审核回执不可用，已撤销本次操作")
                    if status=="APPROVED":
                        start,end = receipt.get("valid_from"),receipt.get("valid_until")
                        if not receipt.get("date_consistent",True):
                            raise KnowledgeServiceError("切片有效期不一致")
                        if receipt.get("category")=="POLICY" or start is not None or end is not None:
                            from datetime import timedelta,timezone
                            today=receipt["reviewed_at"].astimezone(timezone(timedelta(hours=8))).date()
                            try:
                                if not date.fromisoformat(start)<=today<=date.fromisoformat(end):
                                    raise ValueError
                            except (ValueError,TypeError) as exc:
                                raise KnowledgeServiceError("材料不在有效期内，请检查起止日期") from exc
                    result = KnowledgeReviewResponse(
                        title=title, tenantId=tenant_id, version=version, contentSha256=content_sha256,
                        reviewStatus=status, reviewedBy=reviewed_by,
                        reviewedAt=receipt["reviewed_at"].isoformat(), comment=comment or "",
                    )
        logger.info("knowledge_review version=%d status=%s", version, status)
        return result
    # ---------------------------------------------------------------- 版本

    async def list_versions(self, tenant_id: str, title: str) -> List[KnowledgeVersionItem]:
        """列出某文档的版本历史（倒序）。"""
        await init_knowledge_chunk_table()
        rows: list = []
        async with connection() as conn:
            async with conn.cursor() as cur:
                await cur.execute(
                    _LIST_VERSIONS_SQL, {"tenant_id": tenant_id, "doc_title": title}
                )
                rows = await cur.fetchall()
        return [
            KnowledgeVersionItem(
                version=int(r["version"]),
                contentSha256=str(r["content_sha256"] or ""),
                fileSize=int(r["file_size"] or 0),
                chunks=int(r["chunks"] or 0),
                uploadedBy=str(r["uploaded_by"] or ""),
                uploadedAt=r["uploaded_at"].isoformat() if r["uploaded_at"] is not None else "",
            )
            for r in rows
        ]

    # ---------------------------------------------------------------- 删除

    async def delete_doc(self, tenant_id: str, title: str, *, version: int,
                         content_sha256: str) -> KnowledgeDeleteResponse:
        """删除前用同一标题锁和条件更新确认版本，保留历史序号。"""
        await init_knowledge_chunk_table()
        async with connection() as conn:
            async with conn.transaction():
                async with conn.cursor() as cur:
                    await cur.execute(_TITLE_LOCK_SQL, {"tenant_id": tenant_id, "doc_title": title})
                    await cur.execute(_DELETE_DOC_META_SQL, {
                        "tenant_id": tenant_id, "title": title, "version": version,
                        "content_sha256": content_sha256,
                    })
                    if cur.rowcount != 1:
                        raise KnowledgeServiceError("资料已删除或改版，请刷新列表")
                    await cur.execute(_DELETE_DOC_SQL, {"tenant_id": tenant_id, "title": title})
                    result = KnowledgeDeleteResponse(
                        tenantId=tenant_id, title=title, version=version,
                        contentSha256=content_sha256, deleted=cur.rowcount,
                    )
        logger.info("knowledge_deleted chunks=%d version=%d", result.deleted, version)
        return result


__all__ = ["KnowledgeService", "KnowledgeServiceError"]
