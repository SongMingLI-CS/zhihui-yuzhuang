"""离线运维入口。每个文件经过与上传接口相同的入库和版本审核流程。"""
from __future__ import annotations

import argparse
import asyncio
import logging
import sys
from pathlib import Path
from typing import List, Sequence

PROJECT_ROOT = Path(__file__).resolve().parent.parent
if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from app.db.init_tables import init_knowledge_chunk_table  # noqa: E402
from app.db.session import close_pool, open_pool  # noqa: E402
from app.rag.document_loader import MAX_UPLOAD_BYTES, SUPPORTED_DOC_SUFFIXES  # noqa: E402
from app.services.knowledge_service import KnowledgeService  # noqa: E402

logger = logging.getLogger("ingest_docs")


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="农技/政策文档切片入库，登记新版本并等待人工审核",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument(
        "--input-dir",
        type=Path,
        default=PROJECT_ROOT / "data" / "raw_docs",
        help="待入库文档所在目录",
    )
    parser.add_argument("--file-name", help="仅导入指定目录中同名的受支持文件")
    parser.add_argument("--tenant-id", default="global", help="租户标识")
    parser.add_argument("--category", default="GENERAL", help="知识分类（如 DISEASE_PEST）")
    parser.add_argument(
        "--init-table",
        action="store_true",
        help="启动时自动创建/确认 t_knowledge_chunk 表与 HNSW 索引（幂等）",
    )
    parser.add_argument("--verbose", action="store_true", help="输出逐文件进度（不记录文件名或内容）")
    return parser.parse_args(argv)


def discover_documents(input_dir: Path) -> List[Path]:
    """返回目录下受支持的文档文件（按文件名排序，保证输出确定性）。"""
    if not input_dir.exists():
        raise FileNotFoundError(f"输入目录不存在: {input_dir}")
    if not input_dir.is_dir():
        raise NotADirectoryError(f"输入路径不是目录: {input_dir}")
    docs = [
        p
        for p in input_dir.iterdir()
        if not p.is_symlink() and p.is_file() and p.suffix.lower().lstrip(".") in SUPPORTED_DOC_SUFFIXES
    ]
    return sorted(docs, key=lambda p: p.name.lower())


def _read(path: Path) -> bytes:
    with path.open("rb") as file:
        data = file.read(MAX_UPLOAD_BYTES + 1)
    if not data or len(data) > MAX_UPLOAD_BYTES:
        raise ValueError("unsupported file size")
    return data


async def _ingest(args: argparse.Namespace, files: list[Path]) -> int:
    failed = 0
    try:
        await open_pool()
        if args.init_table:
            await init_knowledge_chunk_table()
        service = KnowledgeService()
        for index, path in enumerate(files, start=1):
            try:
                result = await service.upload_document(
                    tenant_id=args.tenant_id.strip(), filename=path.name, raw=_read(path),
                    category=args.category.strip(), uploaded_by="ingest-cli",
                )
                if result.reviewStatus != "PENDING_REVIEW" or result.chunks <= 0:
                    raise ValueError("unexpected registration result")
                if args.verbose:
                    logger.info("pending index=%d version=%d chunks=%d", index, result.version, result.chunks)
            except Exception as exc:
                failed += 1
                logger.error("ingest_failed index=%d type=%s", index, type(exc).__name__)
        logger.info("pending=%d failed=%d", len(files)-failed, failed)
        return int(failed > 0)
    finally:
        await close_pool()


def run(args: argparse.Namespace) -> int:
    try:
        docs = discover_documents(args.input_dir)
        if getattr(args, "file_name", None) is not None:
            docs = [path for path in docs if path.name == args.file_name]
        if not docs or not args.tenant_id.strip() or not args.category.strip():
            logger.error("missing_documents_or_scope")
            return 2
        # Upload derives a title from the file stem. Do not silently replace
        # one input with another in the same invocation.
        if len({p.stem.strip() for p in docs}) != len(docs):
            logger.error("duplicate_titles")
            return 2
        return asyncio.run(_ingest(args, docs))
    except Exception as exc:
        logger.error("ingest_aborted type=%s", type(exc).__name__)
        return 1


def main(argv: Sequence[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    return run(parse_args(argv))


if __name__ == "__main__":
    if sys.platform == "win32":
        asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())
    raise SystemExit(main())
