"""Who last wrote the lines a stack trace points at (`git blame` at the job's commit).

A stack trace names the exact lines that failed. The commit that last changed
the code around them is often the cause, however old it is: on psf/requests the
repository graph alone ranked bugs introduced 7-14 years before their fix below
its top 10, since it weighs recency. Blaming the lines doesn't care how old they
are.

The frame's own line is usually where the bug surfaces, not where it was made
(a NullPointerException at user.getId() after a null check above it was
removed), so a few lines before it are blamed too. This is evidence for the
investigator's model, not an answer: it says which commits wrote that code.

Paths come from shared/file_refs (only files git tracks), revisions and line
numbers are checked before they reach git, and every failure is soft.
"""
import logging
import re
import subprocess
from typing import Dict, List, Tuple

from shared.file_refs import resolve_references

logger = logging.getLogger(__name__)

# 'File "/app/requests/models.py", line 12, in send'
_PY_FRAME = re.compile(r'File "([^"]+)", line (\d+)')
# 'at com.example.UserService.processPayment(UserService.java:42)'
_JVM_FRAME = re.compile(r"\bat\s+((?:[\w$]+\.)+)[\w$<>]+\(([\w$]+\.(?:java|kt|scala|groovy)):(\d+)\)")
# 'at total (/app/src/cart.js:10:5)', 'cart.go:12', 'src/lib.rs:40:9'
_PATH_LINE = re.compile(r"([\w][\w\-./]*\.[A-Za-z0-9]{1,10}):(\d+)")
_REV = re.compile(r"^[0-9a-fA-F]{7,40}$|^HEAD$")
_PORCELAIN_HEADER = re.compile(r"^([0-9a-f]{40}) \d+ (\d+)")

MAX_FRAMES = 6
LINES_BEFORE = 4
LINES_AFTER = 1
# The failing line itself outweighs the whole window before it: whoever wrote it comes first.
FRAME_LINE_WEIGHT = LINES_BEFORE + LINES_AFTER + 1


def frame_lines(text: str, files: List[str], limit: int = MAX_FRAMES) -> List[Tuple[str, int]]:
    """(tracked file, line) for each stack frame in `text` that names one, in order, deduplicated.

    Python tracebacks list the innermost frame last, so they are read from the end; other
    formats list it first.
    """
    if not text:
        return []
    found: List[Tuple[str, int]] = []
    py = [(m.group(1), int(m.group(2))) for m in _PY_FRAME.finditer(text)]
    found.extend(reversed(py))
    for m in _JVM_FRAME.finditer(text):
        package = [p for p in m.group(1).rstrip(".").split(".") if p and p[0].islower()]
        found.append(("/".join(package + [m.group(2)]), int(m.group(3))))
    py_spans = {m.span(1) for m in _PY_FRAME.finditer(text)}
    for m in _PATH_LINE.finditer(text):
        if not any(a <= m.start() < b for a, b in py_spans):
            found.append((m.group(1), int(m.group(2))))

    out: List[Tuple[str, int]] = []
    for ref, line in found:
        resolved = resolve_references([ref], files, limit=1)
        if resolved and line > 0 and (resolved[0], line) not in out:
            out.append((resolved[0], line))
            if len(out) >= limit:
                break
    return out


def blame_lines(repo_path: str, rev: str, path: str, line: int,
                before: int = LINES_BEFORE, after: int = LINES_AFTER) -> Dict[str, List[int]]:
    """commit sha -> the lines (of `line - before` .. `line + after`) it last changed, at `rev`."""
    if not _REV.match(rev or "") or path.startswith("-") or line <= 0:
        return {}
    start = max(1, line - before)
    result = None
    # The window can run past the end of the file (a frame on its last line), and then git
    # refuses the whole range: retry without the lines after the frame.
    for end in dict.fromkeys((line + after, line)):
        cmd = ["git", "-C", repo_path, "blame", "--porcelain", "-w", "-L", f"{start},{end}", rev, "--", path]
        try:
            result = subprocess.run(cmd, capture_output=True, text=True, timeout=20, check=False)
        except (OSError, subprocess.SubprocessError) as e:
            logger.warning(f"git blame failed for {path}:{line}: {e}")
            return {}
        if result.returncode == 0:
            break
    if result is None or result.returncode != 0:
        # The frame's line is past the end of the file at this commit: the trace came from
        # different code than the job's commit, so its line numbers don't apply here.
        logger.info(f"git blame {path}:{start},{line} at {rev[:12]}: {(result.stderr if result else '').strip()[:200]}")
        return {}
    blamed: Dict[str, List[int]] = {}
    for row in result.stdout.splitlines():
        m = _PORCELAIN_HEADER.match(row)
        if m:
            blamed.setdefault(m.group(1), []).append(int(m.group(2)))
    return blamed


def blame_frames(repo_path: str, rev: str, frames: List[Tuple[str, int]]) -> List[Dict]:
    """For each commit that last changed lines around the frames: sha, author, message, and
    where ("path:lines"). Ordered by weight: each line it wrote counts 1, a frame's own line
    FRAME_LINE_WEIGHT, so the commit that wrote the failing line comes first; then first seen."""
    by_sha: Dict[str, Dict] = {}
    for path, line in frames:
        for sha, lines in blame_lines(repo_path, rev, path, line).items():
            entry = by_sha.setdefault(sha, {"sha": sha, "where": [], "lines": 0, "weight": 0})
            entry["where"].append(f"{path}:{min(lines)}-{max(lines)} (frame line {line})")
            entry["lines"] += len(lines)
            entry["weight"] += len(lines) + (FRAME_LINE_WEIGHT - 1 if line in lines else 0)
    if not by_sha:
        return []
    meta = _commit_meta(repo_path, list(by_sha))
    out = []
    for sha, entry in by_sha.items():
        author, message = meta.get(sha, ("", ""))
        out.append({**entry, "author": author, "message": message})
    out.sort(key=lambda e: -e["weight"])
    return out


def _commit_meta(repo_path: str, shas: List[str]) -> Dict[str, Tuple[str, str]]:
    try:
        result = subprocess.run(["git", "-C", repo_path, "show", "-s", "--format=%H%x1f%an%x1f%s", *shas],
                                capture_output=True, text=True, timeout=20, check=False)
    except (OSError, subprocess.SubprocessError):
        return {}
    meta = {}
    for row in result.stdout.splitlines():
        parts = row.split("\x1f")
        if len(parts) == 3:
            meta[parts[0]] = (parts[1], parts[2])
    return meta
