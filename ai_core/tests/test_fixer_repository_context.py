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
    assert quiet[-1][1]["details"] == {"earlier_fixes": 1, "tests": ["tests/test_cart.py"]}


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
