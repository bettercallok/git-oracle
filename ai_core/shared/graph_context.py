"""Repository-graph context for an investigation (git-forensics: POST /internal/graph/context).

git-forensics keeps a Neo4j graph of each allowed repository: commits, the
files they changed, which commits later fixes traced bugs back to, and which
files change together. For the files a bug report points at, it returns the
commits most likely to have caused the bug (scored, with reasons), those
files' bug history, and their usual co-changed files.

Fails soft. The graph improves an investigation but must never block one:
no repo_url, git-forensics down or slow, the repository refused, Neo4j
unavailable: all return None, and the investigator works from `git log` as
before. The call may take a while the first time a repository is seen, since
git-forensics clones and ingests it before answering
(GRAPH_CONTEXT_TIMEOUT_SECONDS, default 90).
"""
import logging
import os
from typing import Any, Dict, List, Optional

import httpx

logger = logging.getLogger(__name__)


def _base_url() -> str:
    return os.environ.get("GIT_FORENSICS_URL", "http://localhost:8082").rstrip("/")


def _timeout() -> float:
    try:
        return float(os.environ.get("GRAPH_CONTEXT_TIMEOUT_SECONDS", "90"))
    except ValueError:
        return 90.0


async def fetch_graph_context(
    *,
    repo_url: str,
    tenant_id: str,
    branch: str = "",
    head_sha: str = "",
    files: Optional[List[str]] = None,
    limit: int = 10,
    job_id: str = "",
) -> Optional[Dict[str, Any]]:
    """The graph's view of this bug, or None when there isn't one to be had."""
    if not repo_url:
        return None
    body = {
        "tenantId": tenant_id or None,
        "repoUrl": repo_url,
        "branch": branch or None,
        "headSha": head_sha or None,
        "files": files or [],
        "limit": limit,
    }
    try:
        async with httpx.AsyncClient(timeout=_timeout()) as client:
            resp = await client.post(
                f"{_base_url()}/internal/graph/context",
                json=body,
                headers={"X-Internal-Token": os.environ.get("GITORACLE_INTERNAL_TOKEN", "")},
            )
    except Exception as e:  # noqa: BLE001 — graph context is optional; any transport failure means "no graph"
        logger.warning(f"Graph context unavailable for job {job_id}: {e}")
        return None
    if resp.status_code != 200:
        logger.warning(f"Graph context for job {job_id} refused: HTTP {resp.status_code} {resp.text[:200]}")
        return None
    try:
        data = resp.json()
    except ValueError:
        logger.warning(f"Graph context for job {job_id} was not JSON")
        return None
    if not isinstance(data, dict) or not isinstance(data.get("candidates"), list):
        logger.warning(f"Graph context for job {job_id} had no candidate list")
        return None
    return data


def format_file_notes(graph: Optional[Dict[str, Any]], max_co_changed: int = 8) -> str:
    """The graph's history of the requested files, and what usually changes with them, as prompt text."""
    if not graph:
        return ""
    notes = []
    for f in graph.get("fileHistory") or []:
        notes.append(f"- {f.get('file')}: {f.get('commits')} commit(s), "
                     f"{f.get('bugsTracedHere')} earlier bug(s) traced to lines in this file")
    co = graph.get("coChanged") or []
    if co:
        notes.append("Files that usually change together with them:")
        notes.extend(f"- {c.get('file')} <-> {c.get('changesWith')} ({c.get('count')} commits)"
                     for c in co[:max_co_changed])
    return "\n".join(notes)
