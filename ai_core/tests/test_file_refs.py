"""Finding the repository files a bug report points at (shared/file_refs.py).

The investigator used to start with affected_files=[] on every job."""
import os
import subprocess
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from shared.file_refs import (  # noqa: E402
    extract_file_paths_from_text, file_references, files_in_report, resolve_references,
)

TRACKED = [
    "requests/models.py", "requests/utils.py", "tests/test_models.py", "docs/models.py",
    "src/main/java/com/example/UserService.java", "src/main/java/com/other/UserService.java",
    "web/src/cart.ts",
]


def test_python_traceback_paths_resolve_by_suffix():
    trace = 'Traceback (most recent call last):\n  File "/app/venv/requests/models.py", line 12, in send\n'
    assert resolve_references(file_references(trace), TRACKED) == ["requests/models.py"]


def test_jvm_frames_use_the_package_to_pick_between_same_named_files():
    trace = ("java.lang.NullPointerException\n"
             "\tat com.example.UserService.processPayment(UserService.java:42)\n"
             "\tat com.example.UserService$Inner.run(UserService.java:10)\n")
    refs = file_references(trace)
    assert refs[0] == "com/example/UserService.java"
    assert resolve_references(refs, TRACKED) == ["src/main/java/com/example/UserService.java"]


def test_an_ambiguous_bare_name_is_dropped_not_guessed():
    # two models.py and two UserService.java, nothing more specific given
    assert resolve_references(["models.py", "UserService.java"], TRACKED) == []


def test_references_outside_the_repository_resolve_to_nothing():
    assert resolve_references(["../../etc/passwd", "/etc/passwd", "a/../requests/utils.py"], TRACKED) == []


def test_order_dedup_and_limit():
    refs = ["web/src/cart.ts", "requests/utils.py", "./web/src/cart.ts", "requests/models.py"]
    assert resolve_references(refs, TRACKED) == ["web/src/cart.ts", "requests/utils.py", "requests/models.py"]
    assert resolve_references(refs, TRACKED, limit=1) == ["web/src/cart.ts"]


def test_the_fixer_keeps_its_regex_behaviour():
    assert extract_file_paths_from_text("the bug is in app.py's f() and lib/x.js") == ["app.py", "lib/x.js"]
    assert extract_file_paths_from_text("") == []


@pytest.fixture
def repo(tmp_path):
    run = lambda *a: subprocess.run(["git", *a], cwd=tmp_path, check=True, capture_output=True)  # noqa: E731
    run("init", "-q")
    (tmp_path / "pkg").mkdir()
    (tmp_path / "pkg" / "cart.py").write_text("x = 1\n")
    (tmp_path / "untracked.py").write_text("y = 2\n")
    run("add", "pkg/cart.py")
    return tmp_path


def test_files_in_report_only_returns_tracked_files(repo):
    assert files_in_report(str(repo), 'File "/srv/pkg/cart.py", line 1', "also untracked.py") == ["pkg/cart.py"]
    assert files_in_report(str(repo / "missing")) == []


def test_class_names_in_prose_resolve_to_their_file():
    from shared.file_refs import report_files
    files = ["src/main/java/com/example/RateLimiter.java", "src/main/java/com/example/Stats.java",
             "src/main/java/com/example/AuthService.java", "docs/RateLimiter.md", "README.md"]
    assert report_files(files, "RateLimiter lets one request too many through") == [files[0]]
    assert report_files(files, "Stats.average returns 1.0 for [1, 2]") == [files[1]]
    assert report_files(files, "AuthService#isAdmin is wrong; Requests hang. The README says") == [files[2]]
    # two source files with the name: dropped, not guessed
    assert report_files(files + ["lib/Stats.py"], "Stats.average is off") == []
    # paths still come first
    assert report_files(files, "see README.md and RateLimiter") == ["README.md", files[0]]
