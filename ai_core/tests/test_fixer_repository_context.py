"""The fixer sees how earlier bugs in the same files were fixed, and the tests for
them (agents/fixer/main.py: repository_context)."""
import asyncio
import os
import subprocess
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import agents.fixer.main as fixer  # noqa: E402
from shared.file_refs import related_tests  # noqa: E402


@pytest.fixture
def repo(tmp_path):
    git = lambda *a: subprocess.run(["git", *a], cwd=tmp_path, check=True, capture_output=True, text=True)  # noqa: E731
    git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "T")
    src, test = tmp_path / "src" / "cart.py", tmp_path / "tests" / "test_cart.py"
    src.parent.mkdir(); test.parent.mkdir()
    src.write_text("def total(xs):\n    return sum(xs[1:])\n")
    test.write_text("from src.cart import total\n\ndef test_total():\n    assert total([1, 2]) == 3\n")
    git("add", "."); git("commit", "-qm", "Add cart")
    src.write_text("def total(xs):\n    return sum(xs)\n")
    git("commit", "-qam", "fix: total skipped the first item")
    fix = git("rev-parse", "HEAD").stdout.strip()
    return tmp_path, fix


@pytest.fixture
def quiet(monkeypatch):
    events = []

    async def event(*args, **kwargs):
        events.append((args, kwargs))

    monkeypatch.setattr(fixer, "report_event", event)
    return events


def _request(**kw):
    plan = fixer.PlannerOutput(strategy="surgical_patch", affected_files=["src/cart.py"], affected_functions=["total"],
                               max_lines_to_change=5, reasoning="r", confidence=0.9)
    return fixer.FixerRequest(tenant_id="t", repo_path="unused", bug_description="d", plan=plan, job_id="j",
                              repo_url="https://github.com/o/cart", **kw)


def test_earlier_fixes_and_tests_are_shown(repo, quiet, monkeypatch):
    path, fix = repo
    seen = []

    async def graph(**kwargs):
        seen.append(kwargs)
        return {"candidates": [], "pastFixes": [{"file": "src/cart.py", "sha": fix, "pathThen": "src/cart.py",
                                                 "message": "fix: total skipped the first item"}],
                "coChanged": []}

    monkeypatch.setattr(fixer, "fetch_graph_context", graph)
    text = asyncio.run(fixer.repository_context(_request(base_commit=fix), str(path), ["src/cart.py"]))

    assert seen[0]["head_sha"] == fix and seen[0]["files"] == ["src/cart.py"]
    assert "Earlier Bug Fixes in These Files" in text and "-    return sum(xs[1:])" in text
    assert "--- tests/test_cart.py ---" in text and "assert total([1, 2]) == 3" in text
    assert quiet[-1][1]["details"] == {"earlier_fixes": 1, "tests": ["tests/test_cart.py"], "earlier_attempts": 0}


def test_the_suspect_commit_is_not_repeated_and_no_graph_still_finds_tests(repo, quiet, monkeypatch):
    path, fix = repo

    async def graph(**kwargs):
        return {"candidates": [], "pastFixes": [{"file": "src/cart.py", "sha": fix, "pathThen": "src/cart.py"}]}

    monkeypatch.setattr(fixer, "fetch_graph_context", graph)
    text = asyncio.run(fixer.repository_context(_request(root_commit=fix), str(path), ["src/cart.py"]))
    assert "Earlier Bug Fixes" not in text        # already shown as the bug-introducing diff

    async def none(**kwargs):
        return None

    monkeypatch.setattr(fixer, "fetch_graph_context", none)
    text = asyncio.run(fixer.repository_context(_request(), str(path), ["src/cart.py"]))
    assert "Earlier Bug Fixes" not in text and "--- tests/test_cart.py ---" in text
    assert asyncio.run(fixer.repository_context(_request(), str(path), [])) == ""


def test_related_tests_by_graph_then_by_name():
    tracked = ["src/main/java/a/Cart.java", "src/test/java/a/CartTest.java", "src/test/java/a/PriceIT.java",
               "web/cart.ts", "web/cart.spec.ts", "pkg/cart.go", "pkg/cart_test.go", "src/Contest.java"]
    co = [{"file": "src/main/java/a/Cart.java", "changesWith": "src/test/java/a/PriceIT.java", "count": 3},
          {"file": "src/main/java/a/Cart.java", "changesWith": "web/cart.ts", "count": 5}]   # not a test
    assert related_tests(["src/main/java/a/Cart.java"], tracked, co) == ["src/test/java/a/PriceIT.java", "src/test/java/a/CartTest.java"]
    assert related_tests(["web/cart.ts"], tracked) == ["web/cart.spec.ts"]
    assert related_tests(["pkg/cart.go"], tracked) == ["pkg/cart_test.go"]
    # a test file the plan already edits is not shown twice
    assert related_tests(["pkg/cart.go", "pkg/cart_test.go"], tracked) == []



def test_earlier_attempts_show_what_was_accepted_and_what_not_to_repeat(repo, quiet, monkeypatch):
    path, fix = repo

    async def graph(**kwargs):
        return {"candidates": [], "earlierAttempts": [
            {"jobId": "j", "prUrl": "https://github.com/o/cart/pull/9", "state": "PR_CLOSED",
             "reason": "PR closed without merging", "blamedCommit": fix, "files": ["src/cart.py"],
             "patch": "--- a/src/cart.py\n+++ b/src/cart.py\n-    return sum(xs)\n+    return sum(xs) + 0\n"},
            {"jobId": "other", "prUrl": "https://github.com/o/cart/pull/3", "state": "PR_MERGED",
             "files": ["src/cart.py"], "patch": "--- a/src/cart.py\n+++ b/src/cart.py\n+# merged\n"}]}

    monkeypatch.setattr(fixer, "fetch_graph_context", graph)
    text = asyncio.run(fixer.repository_context(_request(), str(path), ["src/cart.py"]))

    assert "- PR closed without merging (an earlier attempt of this same job) | https://github.com/o/cart/pull/9" in text
    assert "Its patch (not accepted — do not repeat it):" in text and "+    return sum(xs) + 0" in text
    assert "- PR merged | https://github.com/o/cart/pull/3" in text
    assert "Its patch (accepted — this is how the change was made):" in text
    assert quiet[-1][1]["details"]["earlier_attempts"] == 2
