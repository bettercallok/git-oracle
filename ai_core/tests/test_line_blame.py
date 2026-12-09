"""Blaming the lines a stack trace points at (shared/line_blame.py)."""
import os
import subprocess
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from shared.line_blame import blame_frames, blame_lines, frame_lines  # noqa: E402

FILES = ["requests/models.py", "src/main/java/com/example/UserService.java", "web/src/cart.js", "pkg/cart.go"]


def test_frames_from_each_trace_format_innermost_first():
    py = ('Traceback (most recent call last):\n'
          '  File "/srv/app/requests/models.py", line 10, in outer\n'
          '  File "/srv/app/requests/models.py", line 42, in inner\n')
    assert frame_lines(py, FILES) == [("requests/models.py", 42), ("requests/models.py", 10)]
    jvm = "java.lang.NullPointerException\n\tat com.example.UserService.processPayment(UserService.java:57)\n"
    assert frame_lines(jvm, FILES) == [("src/main/java/com/example/UserService.java", 57)]
    js = "TypeError: x is undefined\n    at total (/app/web/src/cart.js:10:5)\n"
    assert frame_lines(js, FILES) == [("web/src/cart.js", 10)]
    assert frame_lines("panic: index out of range\n\tpkg/cart.go:12 +0x1d", FILES) == [("pkg/cart.go", 12)]


def test_untracked_or_lineless_references_give_no_frames():
    assert frame_lines('File "/usr/lib/python3/os.py", line 3', FILES) == []
    assert frame_lines("UserService.java is broken", FILES) == []
    assert frame_lines("", FILES) == []


@pytest.fixture
def repo(tmp_path):
    git = lambda *a: subprocess.run(["git", *a], cwd=tmp_path, check=True, capture_output=True, text=True)  # noqa: E731
    git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "T")
    lines = [f"line{i} = {i}\n" for i in range(1, 21)]
    (tmp_path / "a.py").write_text("".join(lines))
    git("add", "."); git("commit", "-qm", "Old code")
    old = git("rev-parse", "HEAD").stdout.strip()
    lines[14] = "line15 = None   # the bug\n"
    (tmp_path / "a.py").write_text("".join(lines))
    git("commit", "-qam", "Tidy")
    bug = git("rev-parse", "HEAD").stdout.strip()
    return tmp_path, old, bug


def test_blame_names_the_commit_that_wrote_the_lines_before_the_frame(repo):
    path, old, bug = repo
    # frame at line 17; the bug is on line 15, inside the window (13..18)
    blamed = blame_lines(str(path), "HEAD", "a.py", 17)
    assert blamed[bug] == [15]
    assert sorted(blamed[old]) == [13, 14, 16, 17, 18]

    frames = blame_frames(str(path), "HEAD", [("a.py", 17)])
    assert [f["sha"] for f in frames] == [old, bug]   # wrote the frame's line and 4 more
    assert frames[1]["message"] == "Tidy" and frames[1]["where"] == ["a.py:15-15 (frame line 17)"]

    # whoever wrote the frame's own line comes first, even against the 5 lines around it
    assert [f["sha"] for f in blame_frames(str(path), "HEAD", [("a.py", 15)])][0] == bug


def test_a_frame_on_the_last_line_is_still_blamed(repo):
    path, old, bug = repo
    assert blame_lines(str(path), "HEAD", "a.py", 20) == {old: [16, 17, 18, 19, 20]}


def test_bad_input_never_reaches_git(repo):
    path, _, _ = repo
    assert blame_lines(str(path), "--output=/tmp/x", "a.py", 3) == {}
    assert blame_lines(str(path), "HEAD", "-x", 3) == {}
    assert blame_lines(str(path), "HEAD", "a.py", 0) == {}
    assert blame_lines(str(path), "HEAD", "a.py", 999) == {}        # past the end at this revision
    assert blame_frames(str(path / "nope"), "HEAD", [("a.py", 3)]) == []
