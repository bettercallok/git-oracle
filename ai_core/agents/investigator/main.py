import asyncio
from fastapi import Depends, FastAPI, HTTPException
from pydantic import BaseModel
from typing import Any, Dict, List, Optional, Tuple
import git
import os
import logging
import re
import subprocess
import sys

# Ensure ai_core modules can be imported
sys.path.append(os.path.dirname(os.path.dirname(os.path.dirname(__file__))))
from shared.structured_output import llm_structured
from shared.checkout import ensure_checkout
from shared.prompt_registry import fetch_prompt_versioned, report_prompt_version
from shared.internal_auth import require_internal_token
from shared.job_events import report_event
from shared.body_limit import BodySizeLimitMiddleware
from shared.file_refs import report_files, resolve_references, tracked_files
from shared.git_context import commit_diff
from shared.graph_context import fetch_graph_context, format_earlier_attempts, format_file_notes
from shared.line_blame import blame_frames, frame_lines

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

app = FastAPI(title="GitOracle Investigator Agent", version="1.0", dependencies=[Depends(require_internal_token)])
app.add_middleware(BodySizeLimitMiddleware)
# No CORS middleware: agents are called server-to-server only (orchestrator,
# other agents), never from a browser. allow_origins=["*"] with
# allow_credentials=True let any web page a developer visited call them.

class InvestigationRequest(BaseModel):
    tenant_id: str
    repo_path: str
    bug_description: str
    affected_files: List[str]
    job_id: str = "debug-job"
    # For the repository graph (shared/graph_context.py). Optional: without a
    # repo_url the investigation works from `git log` alone, as before.
    repo_url: str = ""
    branch: str = ""
    base_commit: str = ""

class CausalCandidate(BaseModel):
    commit_sha: str
    author: str
    message: str
    causal_effect_score: float
    reasoning: str

class InvestigationResult(BaseModel):
    ranked_causes: List[CausalCandidate]
    narrative: str
    confidence_score: float
    affected_files: List[str]
    recommended_strategy: str

def get_recent_commits(repo_path: str, files: List[str], max_commits: int = 10) -> str:
    """Fallback when the graph has nothing: recent git history for the affected
    files, or for the whole repository when none are known."""
    try:
        repo = git.Repo(repo_path)
        log_output = []
        if not files:
            log_output.append("--- Recent repo-wide history (no specific affected files known yet) ---")
            log_output.append(repo.git.log('-p', '-n', str(max_commits)))
            return "\n".join(log_output)
        for file in files:
            # git log -p -n 10 <file>
            log_output.append(f"--- History for {file} ---")
            log = repo.git.log('-p', '-n', str(max_commits), file)
            log_output.append(log)
        return "\n".join(log_output)
    except Exception as e:  # noqa: BLE001 — missing git history is passed to the LLM as LOW_DATA instead of failing
        logger.error(f"Git processing failed for {repo_path}: {e}")
        return f"WARNING [LOW_DATA]: Could not fetch git history. Error: {e}"


_SHA_RE = re.compile(r"^[0-9a-fA-F]{7,40}$")
TOP_DIFFS = 4
MAX_BLAMED = 4


def _git_lines(repo_path: str, *args: str) -> List[str]:
    try:
        out = subprocess.run(["git", "-C", repo_path, *args], capture_output=True, text=True, timeout=20, check=False)
    except (OSError, subprocess.SubprocessError) as e:
        logger.warning(f"git {args[0]} failed in {repo_path}: {e}")
        return []
    return out.stdout.splitlines() if out.returncode == 0 else []


def head_commit(repo_path: str) -> str:
    lines = _git_lines(repo_path, "rev-parse", "HEAD")
    return lines[0].strip() if lines and _SHA_RE.match(lines[0].strip()) else ""


def known_commits(repo_path: str, files: List[str], limit: int = 200) -> Dict[str, Dict[str, str]]:
    """sha -> {author, message} for recent commits (touching `files` when given), from git itself."""
    args = ["log", f"-n{limit}", "--no-merges", "--format=%H%x1f%an%x1f%s"]
    if files:
        args += ["--", *files]
    commits: Dict[str, Dict[str, str]] = {}
    for line in _git_lines(repo_path, *args):
        parts = line.split("\x1f")
        if len(parts) == 3 and _SHA_RE.match(parts[0]):
            commits[parts[0].lower()] = {"author": parts[1], "message": parts[2]}
    return commits


def candidate_table(candidates: List[Dict[str, Any]]) -> str:
    """One line per graph candidate: the full SHA first, so the model copies it rather than invents one."""
    rows = []
    for i, c in enumerate(candidates, 1):
        rows.append(
            f"{i}. {c.get('sha')} | {c.get('timestamp', '')[:10]} | {c.get('author', '')} | "
            f"{c.get('message', '')} | score {c.get('score')} | " + "; ".join(c.get("reasons") or []))
    return "\n".join(rows)


def resolve_sha(sha: str, allowed: Dict[str, Any]) -> Optional[str]:
    """The full SHA in `allowed` that `sha` names (full or a unique 7+ prefix), else None."""
    sha = (sha or "").strip().lower()
    if not _SHA_RE.match(sha):
        return None
    if sha in allowed:
        return sha
    matches = [s for s in allowed if s.startswith(sha)]
    return matches[0] if len(matches) == 1 else None


def validate_causes(result: InvestigationResult, allowed: Dict[str, Dict[str, Any]],
                    fallback: List[Dict[str, Any]]) -> Tuple[List[CausalCandidate], int]:
    """Keep only causes that name a real commit we offered (or that git knows), with the
    real author and message; drop invented SHAs. When none survive, fall back to the
    evidence's own order (stack-trace blame, then the graph). Returns (causes, how many
    were dropped)."""
    kept: List[CausalCandidate] = []
    dropped = 0
    for cause in result.ranked_causes:
        full = resolve_sha(cause.commit_sha, allowed)
        if not full or any(k.commit_sha == full for k in kept):
            dropped += 1
            continue
        facts = allowed[full]
        kept.append(CausalCandidate(
            commit_sha=full,
            author=facts.get("author") or cause.author,
            message=facts.get("message") or cause.message,
            causal_effect_score=max(0.0, min(1.0, cause.causal_effect_score)),
            reasoning=cause.reasoning,
        ))
    if not kept:
        for c in fallback:
            if len(kept) >= 3:
                break
            if any(k.commit_sha == c["sha"] for k in kept):
                continue
            kept.append(CausalCandidate(
                commit_sha=c["sha"], author=c.get("author", ""), message=c.get("message", ""),
                causal_effect_score=float(c.get("score") or 0.0),
                reasoning=c.get("fallback_reason") or ("Ranked by the repository graph: " + "; ".join(c.get("reasons") or [])),
            ))
    return kept, dropped


def validate_files(llm_files: List[str], tracked: Optional[List[str]], fallback: List[str]) -> List[str]:
    """The model's affected files as repository paths ("RateLimiter.java" -> its full path when
    only one file has that name), dropping any the repository doesn't have; else the files the
    report named. On the golden eval the model once answered a bare file name, the exact-match
    check dropped it, and the plan went out with no files at all."""
    if tracked is None:
        return llm_files or fallback
    return resolve_references([f.strip() for f in llm_files], tracked) or fallback


@app.post("/investigate", response_model=InvestigationResult)
async def investigate(request: InvestigationRequest):
    logger.info(f"Starting investigation for job {request.job_id} in {request.repo_path}")

    # 1. Which files the report points at: given ones first, then any the stack
    #    trace or instructions name, resolved against the files git tracks.
    tracked = await asyncio.to_thread(tracked_files, request.repo_path)
    seeds = report_files(tracked or [], "\n".join(request.affected_files), request.bug_description)

    # 2. Candidate commits from the repository graph, scored, with the files'
    #    bug history and co-change. None when unavailable: then plain git log.
    head = request.base_commit or await asyncio.to_thread(head_commit, request.repo_path)
    graph = await fetch_graph_context(
        repo_url=request.repo_url, tenant_id=request.tenant_id, branch=request.branch,
        head_sha=head, files=seeds, job_id=request.job_id)
    graph_candidates = [c for c in (graph or {}).get("candidates", []) if _SHA_RE.match(str(c.get("sha", "")))]

    # 3. Who last wrote the lines the stack trace points at, however long ago.
    frames = frame_lines(request.bug_description, tracked or [])
    blamed = await asyncio.to_thread(blame_frames, request.repo_path, head or "HEAD", frames) if frames else []
    blamed = blamed[:MAX_BLAMED]
    for b in blamed:
        b["score"] = 0.0
        b["fallback_reason"] = "Last changed the code at the stack trace's lines: " + "; ".join(b["where"])
    blame_text = ""
    if blamed:
        blame_text = ("Commits that last changed the code at and just before the stack trace's lines "
                      "(git blame at the job's commit; sha | where | author | subject):\n" + "\n".join(
                          f"- {b['sha']} | {', '.join(b['where'])} | {b['author']} | {b['message']}" for b in blamed)
                      + "\n\n")

    if graph_candidates:
        allowed: Dict[str, Dict[str, Any]] = {c["sha"].lower(): c for c in graph_candidates}
        diffs = []
        shown = graph_candidates[:TOP_DIFFS] + [b for b in blamed if b["sha"].lower() not in allowed][:2]
        for c in shown:
            diff = await asyncio.to_thread(commit_diff, request.repo_path, c["sha"], c.get("touchedFiles") or seeds, 1500)
            if diff:
                diffs.append(diff)
        evidence = (
            "Candidate commits, chosen and pre-scored from the repository graph "
            "(sha | date | author | subject | score | why):\n"
            f"{candidate_table(graph_candidates)}\n\n"
            f"{format_file_notes(graph)}\n\n"
            f"{format_earlier_attempts(graph, request.job_id)}\n\n"
            "What the top candidates changed:\n" + ("\n\n".join(diffs) or "Not available.")
        )
        instruction = (
            "Pick at most the 3 commits from the candidate list (or the stack-trace commits) above that most likely introduced the bug, "
            "most likely first. Use only SHAs from that list, copied in full. The graph's score is a prior, "
            "not the answer: the diffs and the bug description decide. Commit messages can be wrong: "
            "a commit titled as a fix or a refactor can still be the cause."
        )
    else:
        allowed = await asyncio.to_thread(known_commits, request.repo_path, seeds)
        evidence = "Recent Git History:\n" + get_recent_commits(request.repo_path, seeds)[:8000]
        instruction = (
            "Analyze the git history and determine which commits (at most 3, most likely first) introduced "
            "the bug. Use only full commit SHAs that appear in the history (or the stack-trace commits) above."
        )
    for b in blamed:
        allowed.setdefault(b["sha"].lower(), b)
    evidence = blame_text + evidence

    # 4. Prompt
    base_prompt, prompt_version = await fetch_prompt_versioned(
        "investigator",
        "You are the GitOracle Investigator Agent. A bug has been reported."
    )
    await report_prompt_version(request.job_id, "investigator", prompt_version)
    prompt_text = f"""
{base_prompt}
Bug Description: {request.bug_description}
Files the report points at: {', '.join(seeds) or 'none identified'}

{evidence}

{instruction}
Rank them and provide a causal_effect_score (0.0 to 1.0) and reasoning for each.
List in affected_files the repository paths that need to change.
"""
    messages = [
        {"role": "system", "content": "You are an expert debugging AI. Analyze git diffs to find root causes."},
        {"role": "user", "content": prompt_text}
    ]

    # 5. Call LLM (Layer 3b)
    try:
        result = await llm_structured(
            messages=messages,
            output_schema=InvestigationResult,
            # 4096, not 2048: InvestigationResult requires a reasoning string per
            # ranked cause, so output length scales with how many commits the repo
            # history offers. On a real repo the model ran out of completion budget
            # mid-JSON and Groq rejected the whole request with 400
            # json_validate_failed ("max completion tokens reached before generating
            # a valid document") — a hard failure, not a truncated result. The
            # 3-commit eval repo never hit it, which is why it went unnoticed.
            max_tokens=4096,
            temperature=0.2,
            job_id=request.job_id,
            agent_name="investigator_agent"
        )
    except Exception as e:  # noqa: BLE001 — HTTP boundary: logged and returned as a 500
        logger.error(f"Investigation failed: {e}")
        raise HTTPException(status_code=500, detail=str(e))

    # 6. Keep the answer to real commits and files. The model used to name
    #    commits that don't exist (confirmed live), which then became rootCommit.
    causes, dropped = validate_causes(result, allowed, blamed + graph_candidates)
    if dropped:
        logger.warning(f"Job {request.job_id}: dropped {dropped} cause(s) naming commits that weren't offered")
    result.ranked_causes = causes
    result.affected_files = validate_files(result.affected_files, tracked, seeds)
    await report_event(
        request.job_id, "investigator",
        (f"Repository graph offered {len(graph_candidates)} candidate commit(s)"
         + (" (synced first)" if (graph or {}).get("synced") else "")
         if graph_candidates else "No repository graph context; ranked from git log"),
        details={"files_from_report": seeds, "graph": bool(graph_candidates), "dropped_causes": dropped,
                 "stack_trace_commits": [b["sha"] for b in blamed]},
    )
    return result

# ==========================================
# Phase 3: Real Kafka Event Integration
# ==========================================
from shared.kafka_consumer import KafkaEventConsumer
from shared import topics
from shared.tenancy import tenant_id_of
from shared.kafka_producer import get_producer
from shared.consumer_lifespan import run_consumer_with_app
from shared.health import add_health_route

async def handle_investigate_job(payload: dict):
    logger.info(f"Received Kafka event for investigation: {payload}")
    
    job_id = payload.get("job_id", "unknown-job")
    repo_path = payload.get("repo_path", "")
    error_id = payload.get("error_id", "unknown")
    raw_payload = payload.get("raw_payload")
    human_instructions = payload.get("human_instructions") or ""
    target_repo = payload.get("target_repo") or ""
    branch = payload.get("branch") or ""

    # raw_payload carries the real stack trace / webhook body captured by
    # error-ingestor. Falling back to the generic error_id-only description
    # when it's absent (e.g. not every ingestion path populates it) rather
    # than requiring it, but using the real signal whenever it's there —
    # without it the investigator has nothing but an opaque error_id string
    # to reason from and reliably hallucinates a plausible-sounding but
    # wrong root cause (confirmed live, repeatedly).
    #
    # human_instructions is a different kind of signal: observed evidence vs.
    # stated intent. Both are useful to an investigation, so use whichever are
    # present rather than picking one — deduped, because a dashboard-triggered
    # job sets both fields to the same text.
    _parts = []
    if raw_payload:
        _parts.append(str(raw_payload))
    if human_instructions and human_instructions != raw_payload:
        _parts.append(f"User instruction: {human_instructions}")
    bug_description = "\n\n".join(_parts) if _parts else f"Error {error_id} reported from ingestor."

    # On another host the orchestrator's clone isn't here: make our own at the
    # job's base commit (shared/checkout.py). A no-op on one machine.
    base_commit = payload.get("base_commit") or ""
    checkout = await asyncio.to_thread(ensure_checkout, repo_path, payload.get("repo_url", ""), branch, base_commit, job_id)
    request = InvestigationRequest(
        tenant_id=tenant_id_of(payload),
        repo_path=checkout or repo_path,
        bug_description=bug_description,
        affected_files=[],   # resolved from the report itself in investigate()
        job_id=job_id,
        repo_url=payload.get("repo_url", ""),
        branch=branch,
        base_commit=base_commit,
    )
    
    try:
        # 1. Execute AI Investigation
        await report_event(job_id, "investigator", "Looking for candidate causes")
        investigation_result = await investigate(request)
        logger.info(f"Investigation Complete for job {job_id}")
        await report_event(
            job_id, "investigator",
            f"Ranked {len(investigation_result.ranked_causes)} candidate cause(s), "
            f"confidence {investigation_result.confidence_score:.2f}",
            details={"affected_files": investigation_result.affected_files[:20]},
        )
        
        # 2. Publish to Planner Agent
        producer = get_producer()
        plan_payload = {
            "job_id": job_id,
            "repo_url": payload.get("repo_url", ""),
            "repo_path": repo_path,
            "base_commit": base_commit,
            "error_id": error_id,
            "investigation_result": investigation_result.dict(),
            # Pass-through so the Fixer, two hops downstream, still receives them.
            "human_instructions": human_instructions,
            "target_repo": target_repo,
            "branch": branch,
            "tenant_id": tenant_id_of(payload),
        }
        await producer.publish(topics.JOB_PLAN, plan_payload)
        logger.info(f"Published job.events.plan for job {job_id}")
    except Exception as e:  # noqa: BLE001 — any investigation failure escalates the job (below)
        # Escalate rather than just logging. The orchestrator moves a job to
        # INVESTIGATING before dispatching here and nothing else ever moves it on, so
        # an investigation that throws leaves the job stranded in a non-terminal state
        # indefinitely — invisible in the Escalation Queue and never retried.
        # Confirmed live: three jobs sat in INVESTIGATING after the Groq daily token
        # quota was exhausted, with no indication anywhere in the UI that they were dead.
        logger.error(f"Investigation event failed for job {job_id}: {e}")
        try:
            await get_producer().publish(topics.JOB_ESCALATED, {
                "jobId": job_id,
                "reason": f"Investigator Agent failed: {e}",
                # No confidenceScore: a crash has none, and a placeholder 0.0
                # showed in the Escalation Queue as a real, very low score.
            })
            logger.info(f"Published job-escalated for job {job_id}")
        except Exception as publish_error:  # noqa: BLE001 — escalation publish failed; JobWatchdog still escalates the stalled job
            logger.error(f"Could not escalate job {job_id}: {publish_error}")

# Created at import so /health can report on it; runs for the app's lifetime.
_consumer = KafkaEventConsumer(topic=topics.JOB_INVESTIGATE, group_id="investigator-agent-group")
add_health_route(app, "investigator", _consumer)
run_consumer_with_app(app, _consumer, handle_investigate_job)

if __name__ == "__main__":
    from shared.config import check_startup_config
    check_startup_config("investigator", needs_llm=True)
    import uvicorn
    # Loopback by default — this agent used to bind 0.0.0.0 (network-reachable)
    # regardless of the internal-token dependency wired in below. Override only
    # for a real container network where callers reach it by service name.
    uvicorn.run(app, host=os.getenv("BIND_HOST", "127.0.0.1"), port=9001)
