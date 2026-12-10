import asyncio
from fastapi import Depends, FastAPI, HTTPException
from pydantic import BaseModel, ValidationError
from typing import List
from enum import Enum
import os
import logging
import sys

# Ensure ai_core modules can be imported
sys.path.append(os.path.dirname(os.path.dirname(os.path.dirname(__file__))))
from shared.structured_output import llm_structured
from shared.checkout import ensure_checkout
from shared.memory import SemanticMemory
from shared.prompt_registry import fetch_prompt_versioned, report_prompt_version
from shared.internal_auth import require_internal_token
from shared.job_events import report_event
from shared.body_limit import BodySizeLimitMiddleware
from shared.git_context import commit_diff
from shared.graph_context import fetch_graph_context, format_earlier_attempts, format_file_notes

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

app = FastAPI(title="GitOracle Planner Agent", version="1.0", dependencies=[Depends(require_internal_token)])
app.add_middleware(BodySizeLimitMiddleware)
# No CORS middleware: agents are called server-to-server only (orchestrator,
# other agents), never from a browser. allow_origins=["*"] with
# allow_credentials=True let any web page a developer visited call them.

class FixStrategy(str, Enum):
    REWRITE_FUNCTION   = "rewrite_function"
    SURGICAL_PATCH     = "surgical_patch"
    DEPENDENCY_UPDATE  = "dependency_update"
    SYNC_FIX           = "synchronization_fix"
    API_REPLACEMENT    = "api_replacement"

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

class PlannerRequest(BaseModel):
    tenant_id: str
    repo_path: str
    bug_description: str
    investigation_result: InvestigationResult
    job_id: str = "debug-job"
    repo_url: str = ""          # memory is keyed by repository, not by the job's workspace path
    branch: str = ""            # with base_commit, for the repository graph (shared/graph_context.py)
    base_commit: str = ""

class PlannerOutput(BaseModel):
    strategy: FixStrategy
    affected_files: List[str]
    affected_functions: List[str]
    max_lines_to_change: int
    reasoning: str
    confidence: float

@app.post("/plan", response_model=PlannerOutput)
async def create_plan(request: PlannerRequest):
    logger.info(f"Starting planning for job {request.job_id} in {request.repo_path}")
    
    # 1. Retrieve Semantic Memory (Architectural Rules) from Qdrant
    memory = SemanticMemory()
    # We query rules based on the bug description and narrative to find relevant architectural constraints
    query_text = f"{request.bug_description}. {request.investigation_result.narrative}"
    try:
        facts = await memory.retrieve_facts(request.repo_url or request.repo_path, query_text, top_k=3)
        architectural_rules = "\n".join([f"- {f['fact']} (Confidence: {f['confidence']})" for f in facts])
    except Exception as e:  # noqa: BLE001 — memory is optional context; it must not block planning
        logger.warning(f"Could not retrieve semantic memory: {e}")
        architectural_rules = "No specific architectural rules found."

    # 2. Fetch base prompt from the dynamic prompt registry, then formulate the full prompt
    base_prompt, prompt_version = await fetch_prompt_versioned(
        "planner",
        "You are the GitOracle Planner Agent. An Investigator Agent has found the likely root cause of a bug. "
        "Your job is to generate a strict, constrained action plan for the Fixer Agent to execute."
    )
    await report_prompt_version(request.job_id, "planner", prompt_version)
    # What the top suspect commit actually changed. Without it the planner only
    # had the commit message and guessed — e.g. the direction of an off-by-one.
    top_cause = request.investigation_result.ranked_causes[0] if request.investigation_result.ranked_causes else None
    bug_change = commit_diff(request.repo_path, top_cause.commit_sha if top_cause else None,
                             request.investigation_result.affected_files)
    # What the repository graph knows about these files: their bug history, and which files
    # usually change with them. Context only: a related file joins affected_files (which
    # becomes the guardrails allow-list) only if the planner decides the fix must change it.
    graph = await fetch_graph_context(
        repo_url=request.repo_url, tenant_id=request.tenant_id, branch=request.branch,
        head_sha=request.base_commit, files=request.investigation_result.affected_files[:10],
        limit=1, job_id=request.job_id)
    file_notes = format_file_notes(graph)
    history_block = (f"""
Repository History for These Files (from the repository graph):
{file_notes}
Files that usually change together with the affected ones are listed so you can judge whether this fix
needs them too. Put one in affected_files only if the fix must change it.
""" if file_notes else "")
    attempts = format_earlier_attempts(graph, request.job_id)
    if attempts:
        history_block += f"""
{attempts}
Plan around what was turned down before: a closed or failed attempt's approach should not be repeated.
"""
    prompt_text = f"""
{base_prompt}

Bug Description: {request.bug_description}

Investigator Findings:
Narrative: {request.investigation_result.narrative}
Top Suspect Commit: {top_cause.message if top_cause else 'None'}
Affected Files: {', '.join(request.investigation_result.affected_files)}
Investigator's Recommended Strategy: {request.investigation_result.recommended_strategy}

What the Top Suspect Commit Changed (the actual diff — base the plan on it; do not guess):
{bug_change or 'Not available.'}

Architectural Rules for this Repository (MUST OBEY):
{architectural_rules}
{history_block}
Generate a strict plan. You must pick exactly one FixStrategy.
Be very specific about which functions need to change, using the names that appear in the code above.
If the diff shows the bug being introduced, say in 'reasoning' exactly which change to undo or correct,
and in which direction (e.g. "restore `<` where the commit changed it to `<=`").
Constrain the Fixer Agent by setting 'max_lines_to_change' to the absolute minimum needed.
"""
    messages = [
        {"role": "system", "content": "You are a senior software architect AI. You write strict plans to fix bugs without violating repository rules."},
        {"role": "user", "content": prompt_text}
    ]

    # 3. Call LLM (Layer 3b)
    try:
        result = await llm_structured(
            messages=messages,
            output_schema=PlannerOutput,
            max_tokens=1024,
            temperature=0.1,  # Lower temperature for strict planning
            job_id=request.job_id,
            agent_name="planner_agent"
        )
        return result
    except Exception as e:  # noqa: BLE001 — HTTP boundary: logged and returned as a 500
        logger.error(f"Planning failed: {e}")
        raise HTTPException(status_code=500, detail=str(e))

# ==========================================
# Phase 3: Real Kafka Event Integration
# ==========================================
from shared.kafka_consumer import KafkaEventConsumer
from shared import topics
from shared.tenancy import tenant_id_of
from shared.kafka_producer import get_producer
from shared.consumer_lifespan import run_consumer_with_app
from shared.health import add_health_route

async def handle_planner_job(payload: dict):
    logger.info(f"Received Kafka event for planning: {payload}")
    
    # 1. Parse Kafka payload
    job_id = payload.get("job_id", "unknown-job")
    repo_path = payload.get("repo_path", "")
    error_id = payload.get("error_id", "unknown")
    human_instructions = payload.get("human_instructions") or ""
    target_repo = payload.get("target_repo") or ""
    branch = payload.get("branch") or ""
    
    # 2. Extract Investigation Result from payload
    investigation_dict = payload.get("investigation_result", {})
    try:
        investigation = InvestigationResult(**investigation_dict)
    except (ValidationError, TypeError) as e:
        logger.error(f"Failed to parse investigation_result: {e}")
        # Fallback to a mock if the pipeline is incomplete or data is missing
        investigation = InvestigationResult(
            ranked_causes=[],
            narrative="Fallback: Missing or invalid investigation data from previous step.",
            confidence_score=0.0,
            affected_files=[],
            recommended_strategy="surgical_patch"
        )
    
    # The bug description was hardcoded to a generic "Error <id> occurred in the
    # system." string, which told the planner nothing it couldn't already infer from
    # the investigation narrative — and actively discarded the user's own words on
    # dashboard-triggered jobs. Prefer the explicit instruction, then the
    # investigation's narrative, and only then the generic fallback.
    if human_instructions:
        bug_description = human_instructions
    elif investigation.narrative:
        bug_description = investigation.narrative
    else:
        bug_description = f"Error {error_id} occurred in the system."

    # Our own checkout at the job's base commit when the orchestrator's isn't on
    # this host (shared/checkout.py).
    base_commit = payload.get("base_commit") or ""
    checkout = await asyncio.to_thread(ensure_checkout, repo_path, payload.get("repo_url", ""), branch, base_commit, job_id)
    request = PlannerRequest(
        tenant_id=tenant_id_of(payload),
        repo_path=checkout or repo_path,
        bug_description=bug_description,
        investigation_result=investigation,
        job_id=job_id,
        repo_url=payload.get("repo_url", "") or "",
        branch=branch,
        base_commit=base_commit,
    )
    
    try:
        # 2. Execute AI Planning
        plan = await create_plan(request)
        logger.info(f"Generated Plan for job {job_id}: {plan.strategy}")
        await report_event(
            job_id, "planner",
            f"Plan: {plan.strategy}, up to {plan.max_lines_to_change} lines in "
            f"{', '.join(plan.affected_files) or 'no specific files'}",
            details={"strategy": plan.strategy, "affected_files": plan.affected_files[:20],
                     "confidence": plan.confidence},
        )
        
        # 3. Publish to next step (Fixer)
        producer = get_producer()
        fix_payload = {
            "job_id": job_id,
            "repo_url": payload.get("repo_url", ""),
            "repo_path": repo_path,
            "plan": plan.dict(),
            # Final hop: the Fixer reads human_instructions and injects it as a
            # highest-priority constraint, and target_repo determines which GitHub
            # repo the PR is opened against.
            "human_instructions": human_instructions,
            "target_repo": target_repo,
            "branch": branch,
            "tenant_id": tenant_id_of(payload),
            # The investigator's top suspect, so the fixer can read the same
            # bug-introducing diff the plan was based on.
            "root_commit": investigation.ranked_causes[0].commit_sha if investigation.ranked_causes else "",
            # The job's commit, for the fixer's repository-graph context (earlier fixes, tests).
            "base_commit": base_commit,
        }
        await producer.publish(topics.JOB_FIX, fix_payload)
        logger.info(f"Published job.events.fix for job {job_id}")
    except Exception as e:  # noqa: BLE001 — any planning failure escalates the job (below)
        # Same gap as the investigator: a job sits in TESTING/INVESTIGATING forever
        # if planning throws, because nothing downstream ever runs to move it on.
        logger.error(f"Planning failed for job {job_id}: {e}")
        try:
            await get_producer().publish(topics.JOB_ESCALATED, {
                "jobId": job_id,
                "reason": f"Planner Agent failed: {e}",
                # The investigator's own confidence when it sent one; null, not a
                # placeholder 0.0 (which the Escalation Queue showed as a real score).
                "confidenceScore": (payload.get("investigation_result") or {}).get("confidence_score"),
            })
            logger.info(f"Published job-escalated for job {job_id}")
        except Exception as publish_error:  # noqa: BLE001 — escalation publish failed; JobWatchdog still escalates the stalled job
            logger.error(f"Could not escalate job {job_id}: {publish_error}")

# Created at import so /health can report on it; runs for the app's lifetime.
_consumer = KafkaEventConsumer(topic=topics.JOB_PLAN, group_id="planner-agent-group")
add_health_route(app, "planner", _consumer)
run_consumer_with_app(app, _consumer, handle_planner_job)

if __name__ == "__main__":
    from shared.config import check_startup_config
    check_startup_config("planner", needs_llm=True)
    import uvicorn
    uvicorn.run(app, host=os.getenv("BIND_HOST", "127.0.0.1"), port=9007)
