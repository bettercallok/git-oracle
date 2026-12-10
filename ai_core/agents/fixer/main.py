import asyncio
from fastapi import Depends, FastAPI
from pydantic import BaseModel, ValidationError
from typing import Any, List, Optional
import os
import logging
import re
import sys
import hashlib
import difflib
import shutil
import git
import httpx

# Ensure ai_core modules can be imported
sys.path.append(os.path.dirname(os.path.dirname(os.path.dirname(__file__))))
from shared.structured_output import llm_structured
from shared.memory import AgentMemory
from shared.prompt_registry import fetch_prompt_versioned, report_prompt_version
from shared.internal_auth import require_internal_token
from shared.job_events import report_event, ERROR
from shared.body_limit import BodySizeLimitMiddleware
from shared.safe_paths import UnsafePathError, partition_safe, resolve_within, safe_read_text
from shared.git_context import commit_diff
from shared.file_refs import extract_file_paths_from_text, related_tests, tracked_files
from shared.graph_context import fetch_graph_context, format_earlier_attempts
from shared.clone_auth import fetch_clone_token, git_auth_env
from shared.limits import PATCH_LINE_LIMIT, count_changed_lines
from shared.repo_refs import InvalidRepoRefError, is_within_workspace_root, validate_branch, validate_repo_url

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

# Seconds to wait for the test runner's /test (the orchestrator's InternalHttp.TEST_RUNNER_TIMEOUT).
SELF_TEST_TIMEOUT_SECONDS = 600.0

# How much of the affected files the model is shown. It was 4,000 characters,
# so a bug further into a file could not be copied verbatim into `search` and
# every attempt was rejected.
SOURCE_CONTEXT_CHARS = int(os.environ.get("FIXER_SOURCE_CONTEXT_CHARS", "24000"))

app = FastAPI(title="GitOracle Fixer Agent", version="1.0", dependencies=[Depends(require_internal_token)])
app.add_middleware(BodySizeLimitMiddleware)
# No CORS middleware: agents are called server-to-server only (orchestrator,
# other agents), never from a browser. allow_origins=["*"] with
# allow_credentials=True let any web page a developer visited call them.

class FixStrategy(str):
    pass

class PlannerOutput(BaseModel):
    strategy: str
    affected_files: List[str]
    affected_functions: List[str]
    max_lines_to_change: int
    reasoning: str
    confidence: float

class FixerRequest(BaseModel):
    tenant_id: str
    repo_path: str
    bug_description: str
    plan: PlannerOutput
    job_id: str = "debug-job"
    human_instructions: Optional[str] = None  # Set when triggered via dashboard or GitHub comment
    target_repo: Optional[str] = None          # GitHub repo to open PR against (owner/repo)
    repo_url: Optional[str] = None             # https://github.com/<owner>/<repo> to clone; anything else is ignored (see shared/repo_refs)
    branch: Optional[str] = None               # Branch to check out; None/empty = repo's default branch
    root_commit: Optional[str] = None          # Investigator's top suspect; its diff is shown to the model
    base_commit: Optional[str] = None          # The job's commit, for the repository graph (earlier fixes, tests)

class PatchOutput(BaseModel):
    diff: str                   # unified diff format
    summary: str                # one-line description of change
    files_modified: List[str]   # the LLM's own claim about what it edited — informational only, never used for authorization (see authorized_files)
    authorized_files: List[str] = []  # the file list resolved BEFORE the patch-generating LLM call ran (plan.affected_files, or the regex fallback over human-authored text) — this is what guardrails validates the diff against, so a patch can't authorize itself
    new_tests: Optional[str] = None # optional: new test cases agent wrote
    confidence: float

class PatchResult(BaseModel):
    patch: Optional[PatchOutput]
    attempts: int
    success: bool
    escalation_report: Optional[str] = None

class SearchReplaceEdit(BaseModel):
    """
    What the LLM actually produces: an exact block to find and its replacement,
    for a single file. Asking an LLM to hand-write a unified diff (precise
    @@ -a,b +c,d @@ line counts, correct line numbers) is unreliable — confirmed
    live, patches consistently failed `git apply` with "corrupt patch" even
    after giving the model line-numbered source and explicit format rules.
    Reproducing a verbatim snippet plus its replacement is a task LLMs handle
    far more reliably; the unified diff is then computed with difflib, which
    can never produce invalid diff syntax.
    """
    file_path: str              # one of plan.affected_files, relative to repo root
    search: str                 # exact existing text to locate (verbatim from source context)
    replace: str                # replacement text
    summary: str
    confidence: float


def build_unified_diff(repo_path: str, file_path: str, search: str, replace: str) -> Optional[str]:
    """Locate `search` verbatim in the file and return a valid unified diff replacing
    it with `replace`, computed via difflib so the diff syntax is always correct.
    Returns None if `search` isn't found (the LLM didn't reproduce the text exactly)
    or if the edit would leave brace-based source unbalanced — the diff itself is
    always syntactically valid, but a `replace` block that opens more braces than
    it closes (or vice versa) produces code that fails to compile (confirmed live:
    "reached end of file while parsing"). A cheap global brace-count check catches
    this before spending a full test-runner round-trip on code that can't compile.

    `file_path` here is raw LLM output (SearchReplaceEdit.file_path), so it is
    resolved through safe_paths rather than joined directly: os.path.join with
    an absolute second argument silently discards `repo_path` entirely, and the
    resulting diff's `--- a/<path>` / `+++ b/<path>` headers are what a later
    stage applies. An unconstrained path here is therefore both a read of an
    arbitrary file and, downstream, a write outside the checkout."""
    try:
        full_path = resolve_within(repo_path, file_path, for_read=True)
    except UnsafePathError as e:
        logger.warning(f"Refusing to build a diff for unsafe path {file_path!r}: {e}")
        return None

    try:
        with open(full_path, "r") as f:
            original = f.read()
    except OSError as e:
        logger.warning(f"Could not read {full_path} to build diff: {e}")
        return None

    if search not in original:
        return None

    updated = original.replace(search, replace, 1)
    if updated == original:
        return None

    if file_path.endswith((".java", ".c", ".cpp", ".h", ".cs", ".go", ".js", ".ts", ".jsx", ".tsx")):
        if updated.count("{") != updated.count("}"):
            logger.warning(f"Rejecting edit to {file_path}: unbalanced braces after replace")
            return None

    diff_lines = difflib.unified_diff(
        original.splitlines(keepends=True),
        updated.splitlines(keepends=True),
        fromfile=f"a/{file_path}",
        tofile=f"b/{file_path}",
    )
    diff_text = "".join(diff_lines)
    return diff_text if diff_text else None


# Dashboard "Ask to Fix" jobs always send plan.affected_files=[] (see
# DashboardController.triggerFix) — the fixer never got shown any source, so it was
# asked to reproduce an exact verbatim block from a file it never saw, and rejected
# every attempt. Confirmed live on job 97de3e96: instructions named the file
# explicitly ("backend/signaling/views.py's health_check function") but nothing
# read that file into context. extract_file_paths_from_text (shared/file_refs.py,
# shared with the investigator) pulls file paths straight out of the instructions.


# A retry used to be told only "your patch failed the tests", never which test or
# why. Eval case1 (job acce7f8e): the plan suggested Objects.requireNonNull, which
# still throws a NullPointerException; the test said exactly that ("must not let a
# raw NullPointerException escape ... validate explicitly instead"), but the model
# never saw it, regenerated the identical patch twice, and the job escalated.
# These pick the lines of a test run that say why it failed, for any framework.
_FAILURE_LINE_RE = re.compile(r"fail|error|exception|assert|expected|traceback|^E\s", re.IGNORECASE)
_FAILURE_NOISE = (
    "Failures: 0, Errors: 0",          # a passing test class's summary line
    "Please refer to", "[Help 1]", "-> [Help", "full stack trace", "Re-run Maven",
    "For more information about the errors", "Failed to execute goal",
)


def summarize_test_failure(logs: str, max_chars: int = 1500) -> str:
    """The failing tests and their messages from a test run's output — what the
    model needs to change its approach — without stack frames, download progress
    or build-tool boilerplate. Falls back to the end of the log when no line looks
    like a failure (e.g. a crash with an unusual message)."""
    picked: List[str] = []
    for raw in (logs or "").splitlines():
        line = raw.strip()
        if line in ("", "[ERROR]", "[INFO]") or line.startswith("at "):
            continue
        if any(noise in line for noise in _FAILURE_NOISE):
            continue
        if _FAILURE_LINE_RE.search(line) and line not in picked:
            picked.append(line)
    summary = "\n".join(picked) or (logs or "").strip()[-max_chars:]
    return summary[:max_chars]


async def run_real_test(job_id: str, repo_path: str, repo_url: str, patch_diff: str,
                        branch: str = "") -> tuple[bool, str]:
    """Run the repo's test suite with the patch applied (Test Runner). Returns
    (passed, test output) — the output is what the next attempt is shown."""
    test_request = {
        "jobId": job_id,
        "repoUrl": repo_url,
        "repoPath": repo_path,
        "patchDiff": patch_diff,
        "branch": branch,
        "framework": "UNKNOWN",  # let Test Runner auto-detect (pom.xml/package.json/etc.)
    }
    # Lets the test runner clone a private repository (shared/clone_auth).
    clone_token = await asyncio.to_thread(fetch_clone_token, job_id)
    if clone_token:
        test_request["cloneToken"] = clone_token
    try:
        async with httpx.AsyncClient() as client:
            response = await client.post(
                os.environ.get("TEST_RUNNER_URL", "http://localhost:8084").rstrip("/") + "/test",
                json=test_request,
                headers={"X-Internal-Token": os.environ.get("GITORACLE_INTERNAL_TOKEN", "")},
                # Matches the orchestrator's read timeout on /test (InternalHttp.
                # TEST_RUNNER_TIMEOUT): the runner may take two 180s clone attempts
                # plus 180s of tests, so 130s gave up on suites that would have passed.
                timeout=SELF_TEST_TIMEOUT_SECONDS
            )
            response.raise_for_status()
            data = response.json()
            logger.info(f"Real Test Runner result: {data.get('allPassed', data.get('success'))}")
            passed = bool(data.get('allPassed', data.get('passed', data.get('success', False))))
            logs = str(data.get('logs', '') or '')
            if not passed:
                logger.info(f"Test Logs: {logs}")
            return passed, logs
    except (httpx.HTTPError, ValueError) as e:  # unreachable/HTTP error, or a non-JSON reply
        logger.error(f"Error calling real test runner: {e}")
        return False, f"Could not run the tests: {e}"


def clip_source_context(source_context: str, limit: int = 0) -> str:
    """The source shown to the model, cut at `limit` characters with a note saying so."""
    limit = limit or SOURCE_CONTEXT_CHARS
    if len(source_context) <= limit:
        return source_context
    return source_context[:limit] + "\n[...source truncated: the rest of the file(s) is not shown]"


def _clip(text: str, limit: int = 1200) -> str:
    return text if len(text) <= limit else text[:limit] + "\n[...truncated]"


MAX_PAST_FIXES = 2
TEST_CONTEXT_CHARS = 3000


async def repository_context(request: FixerRequest, src_path: str, affected_files: List[str]) -> str:
    """Two things from the repository's own history, shown before the first attempt:
    how earlier bugs in these files were fixed (the repository graph's BUG_FIXED_BY fixes,
    so a patch follows the codebase's own conventions), and the tests that exercise these
    files (read-only: the edit must keep them passing). Empty when there are none or the
    graph is unavailable; never blocks the fix."""
    if not affected_files:
        return ""
    head = request.base_commit or ""
    graph = await fetch_graph_context(
        repo_url=request.repo_url or "", tenant_id=request.tenant_id, branch=request.branch or "",
        head_sha=head, files=affected_files, limit=1, job_id=request.job_id)
    out = ""

    fixes: List[str] = []
    for past in (graph or {}).get("pastFixes") or []:
        sha = str(past.get("sha") or "")
        if len(fixes) >= MAX_PAST_FIXES or not sha or sha == (request.root_commit or ""):
            continue
        diff = await asyncio.to_thread(commit_diff, src_path, sha, [str(past.get("pathThen") or past.get("file") or "")], 1200)
        if diff:
            fixes.append(diff)
    if fixes:
        out += ("\nEarlier Bug Fixes in These Files (how this codebase fixes bugs here — not this bug):\n"
                + "\n\n".join(fixes) + "\n")

    tracked = await asyncio.to_thread(tracked_files, src_path) or []
    tests = related_tests(affected_files, tracked, (graph or {}).get("coChanged") or [])
    blocks: List[str] = []
    for test in tests:
        try:
            text = safe_read_text(src_path, test)
        except (UnsafePathError, OSError, UnicodeDecodeError):
            continue
        if len(text) > TEST_CONTEXT_CHARS:
            text = text[:TEST_CONTEXT_CHARS] + "\n[...test file truncated]"
        blocks.append(f"--- {test} ---\n{text}")
    if blocks:
        out += ("\nTests That Exercise This Code (read-only: do not edit them; your change must keep them passing):\n"
                + "\n".join(blocks) + "\n")
    attempts = format_earlier_attempts(graph, request.job_id, with_patches=True)
    if attempts:
        out += "\n" + attempts + "\n"
    n_attempts = len((graph or {}).get("earlierAttempts") or [])
    if fixes or blocks or n_attempts:
        await report_event(request.job_id, "fixer", "Shown earlier fixes, attempts and tests from the repository",
                           details={"earlier_fixes": len(fixes), "tests": tests, "earlier_attempts": n_attempts})
    return out


@app.post("/fix", response_model=PatchResult)
async def execute_fix(request: FixerRequest):
    logger.info(f"Starting ReAct loop for job {request.job_id} in {request.repo_path}")

    memory = AgentMemory()
    seen_patches = set()
    hint = ""
    # What the last tested patch was and why it failed — shown to every later
    # attempt, including one that just repeats that patch.
    last_failure = ""
    last_failure_summary = ""

    # The fixer needs its own private, stable checkout to read source from across
    # every retry attempt. request.repo_path is shared with Test Runner (via
    # run_real_test below), which deletes and re-clones that exact path on every
    # self-test call — so by attempt 2, request.repo_path could already be gone,
    # breaking source reads with "No such file or directory" (confirmed live: the
    # investigation and plan were correct, but every retry failed here before an
    # LLM call was even made). Clone into a separate, fixer-owned directory instead.
    local_src_path = request.repo_path
    # git.Repo.clone_from's branch kwarg must be omitted (not passed as None) to
    # get the repo's default branch — passing branch=None explicitly is not the
    # same as not passing it.
    #
    # repo_url/branch/repo_path are validated before any of them reaches git or
    # rmtree: an unchecked repo_url could be file:// (a local repository read
    # into the LLM prompt), and repo_path names a directory deleted below
    # whenever it lacks a .git — so it must be one of the pipeline's own
    # workspaces, never an arbitrary path from a request body.
    clone_url: Optional[str] = None
    clone_kwargs: dict[str, Any] = {}
    if request.repo_url:
        try:
            clone_url = validate_repo_url(request.repo_url)
            branch = validate_branch(request.branch)
            if branch:
                clone_kwargs["branch"] = branch
        except InvalidRepoRefError as e:
            logger.warning(f"Not cloning for job {request.job_id}: {e}")
            clone_url = None
        if clone_url and not is_within_workspace_root(request.repo_path):
            logger.warning(f"Not cloning for job {request.job_id}: repo_path {request.repo_path!r} "
                           "is outside the workspace root")
            clone_url = None
    if clone_url:
        fixer_src_path = request.repo_path.rstrip("/") + "-fixer-src"
        try:
            if not os.path.isdir(os.path.join(fixer_src_path, ".git")):
                shutil.rmtree(fixer_src_path, ignore_errors=True)
                # A private repository needs the orchestrator's read token; the
                # anonymous fallback below still covers a token that doesn't fit.
                auth = git_auth_env(fetch_clone_token(request.job_id))
                git.Repo.clone_from(clone_url, fixer_src_path, env=auth, **clone_kwargs)
            local_src_path = fixer_src_path
        except Exception as e:  # noqa: BLE001 — any clone failure falls back to a second clone below
            # request.repo_path is only populated when an earlier pipeline stage
            # (e.g. the investigator) already cloned it — jobs triggered via
            # "Ask to Fix" skip that stage, so repo_path can be an empty/nonexistent
            # directory. Confirmed live: a transient clone failure here (DNS blip)
            # silently fell through to reading from that empty directory for all 3
            # attempts, guaranteeing "file not found" on every retry instead of
            # actually retrying the clone. Retry once against repo_path itself.
            logger.warning(f"Could not set up private source checkout into {fixer_src_path}: {e}")
            try:
                if not os.path.isdir(os.path.join(request.repo_path, ".git")):
                    shutil.rmtree(request.repo_path, ignore_errors=True)
                    git.Repo.clone_from(clone_url, request.repo_path, **clone_kwargs)
                local_src_path = request.repo_path
            except Exception as e2:  # noqa: BLE001 — both clones failed; logged, and the attempt reports the files as unreadable
                logger.warning(f"Fallback clone into {request.repo_path} also failed: {e2}")

    # 1. Fetch source code for context
    affected_files = request.plan.affected_files
    if not affected_files:
        candidates = extract_file_paths_from_text(
            (request.human_instructions or "") + " " + request.bug_description
        )
        resolved = []
        for candidate in candidates:
            # These candidates come from a regex over human_instructions and
            # bug_description — for a webhook-triggered job that is entirely
            # attacker-supplied text, and the pattern accepts both '.' and '/',
            # so "a/../../../../etc/nginx/nginx.conf" matches it in full.
            # Screen every candidate before it can be probed for existence or
            # promoted into affected_files (which becomes authorized_files).
            try:
                resolve_within(local_src_path, candidate, for_read=True)
            except UnsafePathError as e:
                logger.warning(f"Ignoring unsafe file reference {candidate!r} from instructions: {e}")
                continue

            if os.path.isfile(os.path.join(local_src_path, candidate)):
                resolved.append(candidate)
                continue
            # Instructions may name just a basename (e.g. "views.py") rather than
            # the full relative path — search the checkout for a unique match.
            basename = os.path.basename(candidate)
            matches = []
            for root, _, files in os.walk(local_src_path):
                if ".git" in root.split(os.sep):
                    continue
                if basename in files:
                    matches.append(os.path.relpath(os.path.join(root, basename), local_src_path))
            if len(matches) == 1:
                resolved.append(matches[0])
            elif matches:
                logger.warning(f"Ambiguous file reference '{candidate}': matches {matches}")
        if resolved:
            logger.info(f"No affected_files in plan; resolved from instructions: {resolved}")
            affected_files = resolved
        else:
            logger.warning("No affected_files in plan and none could be resolved from instructions")

    # Contain affected_files BEFORE anything reads them or publishes them.
    #
    # This list is planner LLM output (or, above, a regex over attacker-supplied
    # webhook text) — never human-authored. It was previously passed straight to
    # os.path.join + open(), which reads an arbitrary host file whenever an entry
    # is absolute or traverses upward, and places its contents in the prompt sent
    # to the LLM provider. That is an exfiltration primitive whose output leaves
    # the machine by design.
    #
    # Filtering here rather than only at the read below is deliberate:
    # affected_files is also published as authorized_files — the allowlist
    # Guardrails validates the eventual patch against — so an unsafe entry that
    # survived this far would not merely be read, it would be *authorized*.
    safe_files, rejected_files = partition_safe(local_src_path, affected_files)
    if rejected_files:
        for path, reason in rejected_files:
            logger.warning(f"Dropping unsafe path from affected_files: {path!r} ({reason})")
    affected_files = safe_files

    source_context = ""
    for file_path in affected_files:
        try:
            source_context += f"\n--- {file_path} ---\n{safe_read_text(local_src_path, file_path)}\n"
        except UnsafePathError as e:
            # Should be unreachable after partition_safe, but this is the call
            # that actually reads bytes into a prompt — it enforces containment
            # itself rather than trusting an earlier filter to have run.
            logger.warning(f"Refusing to read unsafe path {file_path!r}: {e}")
            source_context += f"\n--- {file_path} ---\n[Rejected: path outside the repository]\n"
        except (OSError, ValueError) as e:  # unreadable or not text
            logger.warning(f"Could not read {file_path}: {e}")
            source_context += f"\n--- {file_path} ---\n[File not found or unreadable]\n"

    # Two facts the plan may have got wrong, shown from the first attempt on:
    # what the bug-introducing commit changed, and which test fails right now
    # (one test run with no patch). Before, the fixer first learned which test
    # failed after spending an attempt on the plan's guess.
    bug_change = commit_diff(local_src_path, request.root_commit, affected_files)
    baseline_failure = ""
    if not request.job_id.startswith("mock-test-"):
        baseline_passed, baseline_logs = await run_real_test(
            request.job_id, request.repo_path, request.repo_url or "", "", request.branch or "")
        if not baseline_passed and not baseline_logs.startswith("Could not run the tests"):
            baseline_failure = summarize_test_failure(baseline_logs)
        await report_event(request.job_id, "fixer",
                           "Baseline: tests fail before any change — the failure is shown to the model"
                           if baseline_failure else "Baseline: no failing test found before the change",
                           details={"baseline_failing": bool(baseline_failure)})
    facts = ""
    if bug_change:
        facts += f"\nWhat the Bug-Introducing Commit Changed:\n{bug_change}\n"
    if baseline_failure:
        facts += f"\nTests Failing Right Now (before your change):\n{baseline_failure}\n"
    if facts:
        facts += ("\nThe blueprint is guidance; the change and the failing tests above are facts. "
                  "Where they disagree, follow the facts — your edit must make those tests pass.\n")
    facts += await repository_context(request, local_src_path, affected_files)

    # ReAct Loop (Up to 3 attempts to save time during testing, normally 5)
    for attempt in range(3):
        logger.info(f"Fixer Attempt {attempt + 1}")
        await report_event(request.job_id, "fixer", f"Attempt {attempt + 1} of 3 started",
                           details={"attempt": attempt + 1})
        
        # 2. Retrieve Episodic Memory
        try:
            # Keyed by the repository (repo_url), not this job's workspace path —
            # otherwise no later job could ever recall this memory.
            memories = await memory.recall(request.tenant_id, request.repo_url or request.repo_path, request.bug_description, "episodic", top_k=2)
            past_fixes = "\n".join([f"- {m['content']} (Score: {m['metadata'].get('quality_score', 1.0)})" for m in memories])
        except Exception as e:  # noqa: BLE001 — memory is optional context; it must not block the fix
            logger.warning(f"Could not retrieve episodic memory: {e}")
            past_fixes = "None"
            
        # 3. Formulate Prompt — inject human instructions as top-priority constraint if present
        human_block = ""
        if request.human_instructions:
            human_block = f"""
⚠️ CRITICAL INSTRUCTION FROM USER (HIGHEST PRIORITY — MUST BE FOLLOWED EXACTLY):
{request.human_instructions}
Your patch MUST implement this instruction. All other guidelines are secondary.
"""
        base_prompt, prompt_version = await fetch_prompt_versioned(
            "fixer",
            "You are the GitOracle Fixer Agent. A Planner Agent has given you a strict blueprint to fix a bug. "
            "You MUST write a patch (unified diff) that fixes the bug according to the plan."
        )
        # Attribute this job to the prompt revision that produced its patch, so
        # per-version accuracy can be measured rather than asserted. Idempotent
        # server-side, so repeating it across ReAct attempts is harmless.
        await report_prompt_version(request.job_id, "fixer", prompt_version)
        prompt_text = f"""
{base_prompt}

Bug Description: {request.bug_description}
{human_block}
Architect's Blueprint:
Strategy: {request.plan.strategy}
Max Lines to Change: {min(request.plan.max_lines_to_change, PATCH_LINE_LIMIT)} (a patch over {PATCH_LINE_LIMIT} changed lines is rejected)
Reasoning: {request.plan.reasoning}
{facts}
Past Successful Fixes for Similar Bugs:
{past_fixes}

Source Code Context:
{clip_source_context(source_context)}

{hint}

Generate a search/replace edit for exactly one file:
- file_path: the file you're editing (must be one of the affected files shown above).
- search: an EXACT, VERBATIM copy of the block of existing lines you're replacing, copied character-for-character from the source context above (same indentation, same whitespace). Include enough surrounding lines to uniquely identify the location — a single line is fine if it's already unique in the file.
- replace: the full replacement text for that exact block (can be longer or shorter than search).
Do not write a diff yourself — the unified diff is computed automatically from search/replace.
"""
        messages = [
            {"role": "system", "content": "You are a master programmer AI. You make precise, minimal code edits."},
            {"role": "user", "content": prompt_text}
        ]

        # 4. Call LLM (Layer 3b)
        try:
            edit = await llm_structured(
                messages=messages,
                output_schema=SearchReplaceEdit,
                max_tokens=4096,
                temperature=0.2 + (attempt * 0.2), # Increase temp on retries for creativity
                job_id=request.job_id,
                agent_name="fixer_agent"
            )
        except Exception as e:  # noqa: BLE001 — an LLM failure costs one attempt (reported to the timeline), not the job
            logger.error(f"LLM call failed: {e}")
            await report_event(request.job_id, "fixer", f"Attempt {attempt + 1}: LLM call failed: {e}",
                               type=ERROR, details={"attempt": attempt + 1})
            continue

        diff_text = build_unified_diff(local_src_path, edit.file_path, edit.search, edit.replace)
        if diff_text is None:
            logger.warning(f"Rejected edit to {edit.file_path} — asking the model to retry")
            await report_event(request.job_id, "fixer",
                               f"Attempt {attempt + 1}: edit to {edit.file_path} rejected — search text not "
                               "found verbatim, or unbalanced braces",
                               details={"attempt": attempt + 1, "file": edit.file_path})
            hint = (
                f"WARNING: Your previous edit to {edit.file_path} was rejected — either the 'search' text didn't "
                "match exactly (copy it verbatim, including whitespace/indentation, from the source context above), "
                "or 'replace' left mismatched braces. Ensure every '{' in your replace text has a matching '}'."
            )
            continue

        changed = count_changed_lines(diff_text)
        if changed > PATCH_LINE_LIMIT:
            # Guardrails would reject it after the tests had already been run.
            logger.warning(f"Rejected edit to {edit.file_path}: {changed} changed lines (limit {PATCH_LINE_LIMIT})")
            await report_event(request.job_id, "fixer",
                               f"Attempt {attempt + 1}: edit changes {changed} lines, over the "
                               f"{PATCH_LINE_LIMIT}-line limit — retrying",
                               details={"attempt": attempt + 1, "file": edit.file_path, "lines": changed})
            hint = (
                f"WARNING: Your previous edit changed {changed} lines. A patch may change at most "
                f"{PATCH_LINE_LIMIT} lines (added plus removed). Make a smaller, more targeted edit: "
                "replace only the lines that must change."
            )
            continue

        patch = PatchOutput(
            diff=diff_text,
            summary=edit.summary,
            files_modified=[edit.file_path],
            # affected_files was resolved above, before this attempt's LLM call —
            # from the plan, or the regex fallback over human_instructions/
            # bug_description when the plan had none. Publishing THIS (not
            # files_modified) as the authorization boundary means guardrails
            # checks the diff against a list the patch-generating completion had
            # no way to influence, instead of against its own self-report.
            authorized_files=affected_files,
            confidence=edit.confidence,
        )

        # 5. Self-Healing Loop Detection
        patch_hash = hashlib.sha256(patch.diff.encode('utf-8')).hexdigest()
        if patch_hash in seen_patches:
            # Only a tested patch is in seen_patches, and a passing one returns —
            # so this exact patch already failed. Say so, with the reason.
            logger.warning("Loop detected! Agent generated the exact same patch.")
            await report_event(request.job_id, "fixer",
                               f"Attempt {attempt + 1}: produced the same patch as before — retrying",
                               details={"attempt": attempt + 1})
            hint = (
                "WARNING: You produced exactly the same edit as an attempt that already FAILED the tests. "
                "Do not output it again — make a fundamentally different edit.\n" + last_failure
            )
            continue

        seen_patches.add(patch_hash)

        # 6. Run tests (Layer 6 real execution)
        if request.job_id.startswith("mock-test-"):
            logger.info("Bypassing tests for mock-test- job.")
            tests_passed, test_logs = True, ""
        else:
            tests_passed, test_logs = await run_real_test(
                request.job_id, request.repo_path, request.repo_url or "", patch.diff,
                request.branch or ""
            )
        
        await report_event(request.job_id, "fixer",
                           f"Attempt {attempt + 1}: self-test {'passed' if tests_passed else 'failed'} "
                           f"({edit.file_path})",
                           details={"attempt": attempt + 1, "file": edit.file_path, "passed": bool(tests_passed)})
        if tests_passed:
            # 7. Store successful fix in episodic memory
            try:
                episode_text = f"Fixed bug '{request.bug_description}' using strategy {request.plan.strategy}. Key change: {patch.summary}."
                await memory.remember(request.tenant_id, request.repo_url or request.repo_path, "episodic", episode_text, metadata={"quality_score": 1.0})
                logger.info("Saved success to Episodic Memory.")
            except Exception as e:  # noqa: BLE001 — storing the success in memory is best-effort
                logger.warning(f"Failed to store memory: {e}")
                
            return PatchResult(patch=patch, attempts=attempt + 1, success=True)
        else:
            last_failure_summary = summarize_test_failure(test_logs)
            last_failure = (
                f"Your previous edit to {edit.file_path} replaced:\n{_clip(edit.search)}\n"
                f"with:\n{_clip(edit.replace)}\n"
                f"and the tests FAILED:\n{last_failure_summary}\n"
                "The tests are the source of truth: where they contradict the Architect's Blueprint "
                "(its suggested approach or its line limit), satisfy the tests. "
                "Make a different edit that resolves the failure above."
            )
            hint = "WARNING: Your previous patch failed the tests.\n" + last_failure

    # Escalation — with the last test failure, so the job's reason says why.
    report = "Fixer Agent exhausted all attempts and could not fix the bug."
    if last_failure_summary:
        report += " Last test failure:\n" + last_failure_summary[:1000]
    return PatchResult(patch=None, attempts=3, success=False, escalation_report=report)

from shared.kafka_consumer import KafkaEventConsumer
from shared import topics
from shared.tenancy import tenant_id_of
from shared.kafka_producer import get_producer
from shared.consumer_lifespan import run_consumer_with_app
from shared.health import add_health_route

async def handle_fix_job(payload: dict):
    logger.info(f"Received Kafka event for fixer: {payload}")
    
    job_id = payload.get("job_id", "unknown")
    repo_path = payload.get("repo_path", "")
    repo_url = payload.get("repo_url", "")
    plan_dict = payload.get("plan", {})
    human_instructions = payload.get("human_instructions")
    target_repo = payload.get("target_repo", "")
    branch = payload.get("branch") or None

    try:
        # Inside a try: a malformed plan used to raise straight out of the
        # handler — before any escalation code — and kill the consumer.
        plan = PlannerOutput(**plan_dict)
    except (ValidationError, TypeError) as e:
        await _escalate(job_id, f"Fixer received an invalid plan: {e}", None)
        return

    bug_desc = payload.get("bug_description", "Fixing error based on plan")
    if human_instructions:
        bug_desc = human_instructions  # user's instructions become the primary description

    request = FixerRequest(
        tenant_id=tenant_id_of(payload),
        repo_path=repo_path,
        bug_description=bug_desc,
        plan=plan,
        job_id=job_id,
        human_instructions=human_instructions,
        target_repo=target_repo if target_repo else None,
        repo_url=repo_url if repo_url else None,
        branch=branch,
        root_commit=payload.get("root_commit") or None,
        base_commit=payload.get("base_commit") or None,
    )
    
    try:
        result = await execute_fix(request)
        producer = get_producer()
        if result.success and result.patch:
            fix_payload = {
                "jobId": job_id,
                "patch": result.patch.diff,
                "targetRepo": target_repo or "",
                "humanInstructions": human_instructions or "",
                "isRegeneration": bool(human_instructions),
                "filesModified": ",".join(result.patch.files_modified),
                # What guardrails' allowed_files check actually validates
                # against — resolved before the fixer's own LLM call, not the
                # LLM's self-report (filesModified, above). See PatchOutput.
                "authorizedFiles": ",".join(result.patch.authorized_files),
                "branch": branch or "",
            }
            await producer.publish(topics.FIX_GENERATED, fix_payload)
            logger.info(f"Published fix-generated for job {job_id} (human_directed={bool(human_instructions)})")
        else:
            logger.warning(f"Fixer failed to produce a valid patch for job {job_id}")
            await producer.publish(topics.JOB_ESCALATED, {
                "jobId": job_id,
                "reason": result.escalation_report or "Fixer Agent exhausted all attempts and could not fix the bug.",
                # Was hardcoded 0.0 regardless of the actual plan/investigation
                # confidence — confirmed live: every row in the Escalation Queue
                # showed 0.0 even when the underlying investigation had a real
                # confidence_score of 0.7-1.0, making the "Avg Confidence" stat
                # on that page permanently meaningless. Use the planner's own
                # confidence in what it asked the fixer to do.
                "confidenceScore": request.plan.confidence
            })
            logger.info(f"Published job-escalated for job {job_id}")
    except Exception as e:
        # Used to only log, leaving the job in FIXING forever. The investigator
        # and planner already escalated on failure; now the fixer does too.
        logger.exception(f"Fix execution failed for job {job_id}: {e}")
        await _escalate(job_id, f"Fixer Agent failed: {e}", request.plan.confidence)


async def _escalate(job_id: str, reason: str, confidence: Optional[float]) -> None:
    try:
        await get_producer().publish(topics.JOB_ESCALATED, {
            "jobId": job_id, "reason": reason, "confidenceScore": confidence, "source": "fixer",
        })
        logger.info(f"Published job-escalated for job {job_id}")
    except Exception as publish_error:  # noqa: BLE001 — escalation publish failed; JobWatchdog still escalates the stalled job
        logger.error(f"Could not escalate job {job_id}: {publish_error}")

# Created at import so /health can report on it; runs for the app's lifetime.
_consumer = KafkaEventConsumer(topic=topics.JOB_FIX, group_id="fixer-agent-group")
add_health_route(app, "fixer", _consumer)
run_consumer_with_app(app, _consumer, handle_fix_job)

if __name__ == "__main__":
    from shared.config import check_startup_config
    check_startup_config("fixer", needs_llm=True)
    import uvicorn
    uvicorn.run(app, host=os.getenv("BIND_HOST", "127.0.0.1"), port=9002)
