"""The investigator ranks real commits: from the repository graph when it has
an answer, from git log otherwise, and never an invented SHA.

It used to get affected_files=[] and the repository's last 10 commits as raw
`git log -p`, and the model sometimes named commits that don't exist."""
import asyncio
import os
import subprocess
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
os.environ.setdefault("LLM_BASE_URL", "http://mock-llm.invalid/v1/chat/completions")
os.environ.setdefault("LLM_MODEL_NAME", "mock")

import agents.investigator.main as inv  # noqa: E402

TRACE = 'Traceback (most recent call last):\n  File "/app/shop/cart.py", line 2, in total\nIndexError'


@pytest.fixture
def repo(tmp_path):
    git = lambda *a: subprocess.run(["git", *a], cwd=tmp_path, check=True, capture_output=True, text=True)  # noqa: E731
    git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "T")
    (tmp_path / "shop").mkdir()
    (tmp_path / "shop" / "cart.py").write_text("def total(xs):\n    return sum(xs)\n")
    (tmp_path / "README.md").write_text("shop\n")
    git("add", "."); git("commit", "-qm", "Add cart")
    (tmp_path / "shop" / "cart.py").write_text("def total(xs):\n    return sum(xs[:-1])\n")
    git("commit", "-qam", "Tidy totals")
    bug = git("rev-parse", "HEAD").stdout.strip()
    (tmp_path / "README.md").write_text("shop docs\n")
    git("commit", "-qam", "Docs")
    return tmp_path, bug


@pytest.fixture
def harness(monkeypatch):
    seen = {"prompts": [], "graph_calls": [], "events": []}
    state = {"answer": None, "graph": None}

    async def llm(messages, **kwargs):
        seen["prompts"].append(messages[-1]["content"])
        return state["answer"]

    async def graph(**kwargs):
        seen["graph_calls"].append(kwargs)
        return state["graph"]

    async def prompt(agent, default):
        return default, "v"

    async def nothing(*args, **kwargs):
        seen["events"].append((args, kwargs))

    monkeypatch.setattr(inv, "llm_structured", llm)
    monkeypatch.setattr(inv, "fetch_graph_context", graph)
    monkeypatch.setattr(inv, "fetch_prompt_versioned", prompt)
    monkeypatch.setattr(inv, "report_prompt_version", nothing)
    monkeypatch.setattr(inv, "report_event", nothing)
    return seen, state


def _answer(*shas, files=("shop/cart.py",)):
    return inv.InvestigationResult(
        ranked_causes=[inv.CausalCandidate(commit_sha=s, author="Model's guess", message="made up",
                                           causal_effect_score=0.8, reasoning="r") for s in shas],
        narrative="n", confidence_score=0.7, affected_files=list(files), recommended_strategy="surgical_patch")


def _run(repo_path, **kw):
    req = inv.InvestigationRequest(tenant_id="t", repo_path=str(repo_path), bug_description=TRACE,
                                   affected_files=[], job_id="j", repo_url="https://github.com/o/shop", **kw)
    return asyncio.run(inv.investigate(req))


def test_graph_candidates_are_offered_and_the_answer_is_held_to_them(repo, harness):
    path, bug = repo
    seen, state = harness
    state["graph"] = {"synced": True, "candidates": [
        {"sha": bug, "message": "Tidy totals", "author": "T", "timestamp": "2026-01-01T00:00:00Z",
         "touchedFiles": ["shop/cart.py"], "score": 0.8, "reasons": ["touched shop/cart.py"]}],
        "fileHistory": [{"file": "shop/cart.py", "commits": 2, "bugsTracedHere": 1}],
        "coChanged": [{"file": "shop/cart.py", "changesWith": "shop/prices.py", "count": 3}]}
    state["answer"] = _answer(bug[:10], "f" * 40, files=("shop/cart.py", "no/such/file.py"))

    result = _run(path)

    # the report's file was found and sent, with the job's commit
    call = seen["graph_calls"][0]
    assert call["files"] == ["shop/cart.py"] and len(call["head_sha"]) == 40
    prompt = seen["prompts"][0]
    assert bug in prompt and "sum(xs[:-1])" in prompt and "shop/prices.py" in prompt
    # the prefix became the full SHA with git's author/message; the invented SHA is gone
    assert [c.commit_sha for c in result.ranked_causes] == [bug]
    assert result.ranked_causes[0].author == "T" and result.ranked_causes[0].message == "Tidy totals"
    assert result.affected_files == ["shop/cart.py"]


def test_when_the_model_names_nothing_real_the_graphs_top_candidates_stand(repo, harness):
    path, bug = repo
    _, state = harness
    state["graph"] = {"candidates": [{"sha": bug, "message": "Tidy totals", "author": "T", "score": 0.8,
                                      "reasons": ["touched shop/cart.py"]}]}
    state["answer"] = _answer("0" * 40, files=())

    result = _run(path)

    # The trace's line 2 was last written by the bug commit: blame is the first fallback,
    # and the graph's (same) candidate isn't repeated.
    shas = [c.commit_sha for c in result.ranked_causes]
    assert shas[0] == bug and len(shas) == len(set(shas))
    assert result.ranked_causes[0].reasoning.startswith("Last changed the code at the stack trace's lines: shop/cart.py:")
    assert result.affected_files == ["shop/cart.py"]   # nothing valid from the model: the report's file


def test_without_line_numbers_the_graphs_candidates_are_the_fallback(repo, harness, monkeypatch):
    path, bug = repo
    _, state = harness
    monkeypatch.setattr(inv, "TRACE_FOR_TEST", None, raising=False)
    state["graph"] = {"candidates": [{"sha": bug, "message": "Tidy totals", "author": "T", "score": 0.8,
                                      "reasons": ["touched shop/cart.py"]}]}
    state["answer"] = _answer("0" * 40, files=())
    req = inv.InvestigationRequest(tenant_id="t", repo_path=str(path), bug_description="shop/cart.py totals are short by one",
                                   affected_files=[], job_id="j", repo_url="https://github.com/o/shop")
    result = asyncio.run(inv.investigate(req))
    assert [c.commit_sha for c in result.ranked_causes] == [bug]
    assert result.ranked_causes[0].reasoning.startswith("Ranked by the repository graph")


def test_the_stack_traces_commits_are_shown_and_accepted_even_outside_the_graphs_list(repo, harness):
    path, bug = repo
    seen, state = harness
    state["graph"] = {"candidates": [{"sha": "f" * 40, "message": "unrelated", "author": "X", "score": 0.9, "reasons": []}]}
    state["answer"] = _answer(bug)
    result = _run(path)
    assert "Commits that last changed the code at and just before the stack trace's lines" in seen["prompts"][0]
    assert f"- {bug} | shop/cart.py:2-2 (frame line 2)" in seen["prompts"][0]
    assert [c.commit_sha for c in result.ranked_causes] == [bug]
    assert seen["events"][-1][1]["details"]["stack_trace_commits"][0] == bug


def test_without_a_graph_it_uses_git_log_and_still_drops_invented_shas(repo, harness):
    path, bug = repo
    seen, state = harness
    state["graph"] = None
    state["answer"] = _answer(bug, "e" * 40)

    result = _run(path)

    assert "Recent Git History" in seen["prompts"][0] and "--- History for shop/cart.py ---" in seen["prompts"][0]
    assert [c.commit_sha for c in result.ranked_causes] == [bug]


def test_base_commit_from_the_job_is_what_the_graph_is_asked_about(repo, harness):
    path, bug = repo
    seen, state = harness
    state["answer"] = _answer(bug)
    _run(path, base_commit=bug, branch="main")
    assert seen["graph_calls"][0]["head_sha"] == bug and seen["graph_calls"][0]["branch"] == "main"


def test_resolve_sha_needs_a_unique_real_prefix():
    allowed = {"abcdef1" + "0" * 33: {}, "abcdef2" + "0" * 33: {}}
    assert inv.resolve_sha("ABCDEF1", allowed) == "abcdef1" + "0" * 33
    assert inv.resolve_sha("abcdef", allowed) is None        # too short
    assert inv.resolve_sha("abcdef", {"abcdef0" * 1: {}}) is None
    assert inv.resolve_sha("--all", allowed) is None
