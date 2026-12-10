"""The planner bases its plan on what the suspect commit actually changed.

It used to see only the commit message, and on the rate-limiter eval case
guessed the off-by-one backwards. These pin that the real diff reaches the
planner's prompt and that the fixer is told which commit it was."""
import asyncio
import os
import subprocess
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import agents.planner.main as planner  # noqa: E402


@pytest.fixture
def repo(tmp_path):
    git = lambda *a: subprocess.run(["git", *a], cwd=tmp_path, check=True, capture_output=True, text=True)  # noqa: E731
    git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "T")
    (tmp_path / "RateLimiter.java").write_text("boolean allow(int n) { return n < limit; }\n")
    git("add", "."); git("commit", "-qm", "base")
    (tmp_path / "RateLimiter.java").write_text("boolean allow(int n) { return n <= limit; }\n")
    git("commit", "-qam", "chore: tidy rate limiter")
    return tmp_path, git("rev-parse", "HEAD").stdout.strip()


@pytest.fixture
def captured(monkeypatch):
    prompts, published = [], []

    class _NoFacts:
        async def retrieve_facts(self, *args, **kwargs):
            return []

    async def llm(messages, **kwargs):
        prompts.append(messages[-1]["content"])
        return planner.PlannerOutput(strategy="surgical_patch", affected_files=["RateLimiter.java"],
                                     affected_functions=["allow"], max_lines_to_change=1,
                                     reasoning="restore <", confidence=0.9)

    async def prompt(agent, default):
        return default, "test-version"

    async def noop(*args, **kwargs):
        return None

    class _Producer:
        async def publish(self, topic, payload):
            published.append((topic, payload))

    monkeypatch.setattr(planner, "SemanticMemory", _NoFacts)
    monkeypatch.setattr(planner, "llm_structured", llm)
    monkeypatch.setattr(planner, "fetch_prompt_versioned", prompt)
    monkeypatch.setattr(planner, "report_prompt_version", noop)
    monkeypatch.setattr(planner, "report_event", noop)
    monkeypatch.setattr(planner, "get_producer", lambda: _Producer())
    graph_calls = []

    async def no_graph(**kwargs):
        graph_calls.append(kwargs)
        return None

    monkeypatch.setattr(planner, "fetch_graph_context", no_graph)
    planner._graph_calls = graph_calls
    return prompts, published


def _investigation(sha):
    return {
        "ranked_causes": [{"commit_sha": sha, "author": "T", "message": "chore: tidy rate limiter",
                           "causal_effect_score": 0.9, "reasoning": "changed the limit check"}],
        "narrative": "The limiter admits one request too many.", "confidence_score": 0.9,
        "affected_files": ["RateLimiter.java"], "recommended_strategy": "surgical_patch",
    }


def test_the_planner_prompt_contains_the_suspect_commits_diff(repo, captured):
    path, sha = repo
    prompts, _ = captured
    request = planner.PlannerRequest(
        tenant_id="00000000-0000-0000-0000-000000000000", repo_path=str(path),
        bug_description="limiter admits too many",
        investigation_result=planner.InvestigationResult(**_investigation(sha)), job_id="job-1")

    asyncio.run(planner.create_plan(request))

    assert "-boolean allow(int n) { return n < limit; }" in prompts[0]
    assert "+boolean allow(int n) { return n <= limit; }" in prompts[0]


def test_the_fixer_is_told_which_commit_introduced_the_bug(repo, captured):
    path, sha = repo
    _, published = captured

    asyncio.run(planner.handle_planner_job({
        "job_id": "job-1", "repo_path": str(path), "repo_url": "https://github.com/o/r",
        "investigation_result": _investigation(sha)}))

    topic, payload = published[-1]
    assert topic == planner.topics.JOB_FIX
    assert payload["root_commit"] == sha



def test_the_planner_sees_the_files_history_and_co_changes_as_context(repo, captured, monkeypatch):
    path, sha = repo
    prompts, _ = captured
    calls = []

    async def graph(**kwargs):
        calls.append(kwargs)
        return {"candidates": [], "fileHistory": [{"file": "RateLimiter.java", "commits": 7, "bugsTracedHere": 2}],
                "coChanged": [{"file": "RateLimiter.java", "changesWith": "RateLimiterConfig.java", "count": 4}],
                "earlierAttempts": [{"jobId": "old", "state": "FAILED", "reason": "tests failed after 3 attempts",
                                     "files": ["RateLimiter.java"], "patch": "secret patch text"}]}

    monkeypatch.setattr(planner, "fetch_graph_context", graph)
    request = planner.PlannerRequest(
        tenant_id="t", repo_path=str(path), bug_description="limiter admits too many",
        investigation_result=planner.InvestigationResult(**_investigation(sha)), job_id="job-1",
        repo_url="https://github.com/o/r", branch="main", base_commit=sha)

    asyncio.run(planner.create_plan(request))

    assert calls[0]["files"] == ["RateLimiter.java"] and calls[0]["head_sha"] == sha and calls[0]["branch"] == "main"
    assert "2 earlier bug(s) traced to lines in this file" in prompts[0]
    assert "RateLimiter.java <-> RateLimiterConfig.java (4 commits)" in prompts[0]
    assert "Put one in affected_files only if the fix must change it" in prompts[0]
    assert "- failed | changed RateLimiter.java | reason: tests failed after 3 attempts" in prompts[0]
    assert "secret patch text" not in prompts[0]      # patches are for the fixer only


def test_without_a_graph_the_prompt_has_no_history_section(repo, captured):
    path, sha = repo
    prompts, _ = captured
    request = planner.PlannerRequest(
        tenant_id="t", repo_path=str(path), bug_description="x",
        investigation_result=planner.InvestigationResult(**_investigation(sha)), job_id="job-1")
    asyncio.run(planner.create_plan(request))
    assert "Repository History for These Files" not in prompts[0]


def test_the_base_commit_and_branch_travel_on_to_the_fixer(repo, captured):
    path, sha = repo
    _, published = captured
    asyncio.run(planner.handle_planner_job({
        "job_id": "job-1", "repo_path": str(path), "repo_url": "https://github.com/o/r", "branch": "main",
        "base_commit": sha, "investigation_result": _investigation(sha)}))
    payload = published[-1][1]
    assert payload["base_commit"] == sha and payload["branch"] == "main"
    assert planner._graph_calls[-1]["head_sha"] == sha
