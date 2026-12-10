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
        notes.append("Files that usually change together with them (strongest first; a commit that changed "
                     "only the two counts 1, one spread over many files counts little):")
        notes.extend(f"- {c.get('file')} <-> {c.get('changesWith')} ({c.get('count')} commits"
                     + (f", strength {c.get('strength')}" if c.get("strength") is not None else "") + ")"
                     for c in co[:max_co_changed])
    return "\n".join(notes)


_STATE_LABELS = {
    "PR_MERGED": "PR merged",
    "PR_CLOSED": "PR closed without merging",
    "PR_OPENED": "PR opened, not merged yet",
    "FAILED": "failed",
    "ESCALATED": "escalated to a human",
}
# What a human (or the pipeline) turned down: worth not repeating.
REJECTED_STATES = {"PR_CLOSED", "FAILED", "ESCALATED"}


def format_earlier_attempts(graph: Optional[Dict[str, Any]], job_id: str = "", with_patches: bool = False) -> str:
    """This tenant's earlier GitOracle jobs on the same files or commits, and how each ended.

    With patches (for the fixer), a merged one is shown as accepted and a closed, failed or
    escalated one as something not to repeat. Empty when there are none.
    """
    attempts = (graph or {}).get("earlierAttempts") or []
    if not attempts:
        return ""
    lines = ["Earlier GitOracle attempts on these files (most recent first):"]
    for a in attempts:
        state = str(a.get("state") or "")
        label = _STATE_LABELS.get(state, state.lower() or "unknown")
        own = " (an earlier attempt of this same job)" if job_id and a.get("jobId") == job_id else ""
        parts = [f"- {label}{own}"]
        if a.get("prUrl"):
            parts.append(str(a["prUrl"]))
        if a.get("blamedCommit"):
            parts.append(f"blamed {str(a['blamedCommit'])[:12]}")
        if a.get("files"):
            parts.append("changed " + ", ".join(a["files"][:5]))
        if a.get("reason") and state in REJECTED_STATES:
            parts.append(f"reason: {str(a['reason'])[:200]}")
        lines.append(" | ".join(parts))
        if with_patches and a.get("patch"):
            verdict = ("accepted — this is how the change was made" if state == "PR_MERGED"
                       else "not accepted — do not repeat it" if state in REJECTED_STATES
                       else "not reviewed yet")
            lines.append(f"  Its patch ({verdict}):\n{a['patch']}")
    return "\n".join(lines)
