"""Which repository files a bug report points at.

The investigator used to start every investigation with affected_files=[]
("To be implemented via git diff inference"), so it never knew where to look.
A stack trace or a user's instruction almost always names files, just not as
repository paths: "/app/requests/models.py", "UserService.java:42",
"at com.example.UserService.processPayment(UserService.java:42)". This finds
those references and resolves each one to a file the repository actually has.

Only paths listed by `git ls-files` are ever returned, so text from a webhook
(attacker-controlled) can't steer anything outside the repository: it can only
pick among files that are already there.
"""
import logging
import re
import subprocess
from typing import Iterable, List, Optional

logger = logging.getLogger(__name__)

# Path-like tokens with an extension: "backend/signaling/views.py", "views.py".
# Was agents/fixer/main.py's own regex; the fixer imports it from here.
_FILE_PATH_RE = re.compile(r"[\w][\w\-./]*\.[A-Za-z0-9]{1,10}")

# JVM frames: "at com.example.UserService.processPayment(UserService.java:42)".
# The file name alone is ambiguous; the package says which directory.
_JVM_FRAME_RE = re.compile(r"\bat\s+((?:[\w$]+\.)+)[\w$<>]+\(([\w$]+\.(?:java|kt|scala|groovy)):\d+\)")

MAX_FILES = 10


def extract_file_paths_from_text(text: str) -> List[str]:
    """Every path-like token in `text`, in order, deduplicated. Not checked against anything."""
    if not text:
        return []
    return list(dict.fromkeys(_FILE_PATH_RE.findall(text)))


def file_references(text: str) -> List[str]:
    """Candidate file references in `text`, most specific first per mention.

    A JVM frame becomes "com/example/UserService.java" (package + file name);
    everything else is the path-like token as written.
    """
    if not text:
        return []
    refs: List[str] = []
    for match in _JVM_FRAME_RE.finditer(text):
        package = match.group(1).rstrip(".")
        parts = [p for p in package.split(".") if p and p[0].islower()]   # drop Outer$Inner class parts
        refs.append("/".join(parts + [match.group(2)]))
    refs.extend(extract_file_paths_from_text(text))
    return list(dict.fromkeys(refs))


def tracked_files(repo_path: str) -> Optional[List[str]]:
    """`git ls-files` for the checkout, or None if it can't be read."""
    try:
        result = subprocess.run(["git", "-C", repo_path, "ls-files", "-z"],
                                capture_output=True, timeout=20, check=False)
    except (OSError, subprocess.SubprocessError) as e:
        logger.warning(f"Could not list files in {repo_path}: {e}")
        return None
    if result.returncode != 0:
        return None
    return [p for p in result.stdout.decode("utf-8", "replace").split("\0") if p]


def resolve_references(refs: Iterable[str], files: List[str], limit: int = MAX_FILES) -> List[str]:
    """Map each reference to exactly one tracked file, or drop it.

    "/app/requests/models.py" tries "app/requests/models.py", then
    "requests/models.py", then "models.py" as a path suffix, and stops at the
    first that names exactly one file. A reference that stays ambiguous (two
    "models.py", nothing more specific given) is dropped rather than guessed.
    """
    by_suffix_cache: dict = {}
    tracked = set(files)
    out: List[str] = []
    for ref in refs:
        parts = [p for p in ref.replace("\\", "/").split("/") if p and p != "."]
        if not parts or ".." in parts:
            continue
        found = None
        for start in range(len(parts)):
            suffix = "/".join(parts[start:])
            if suffix in tracked:
                found = suffix
                break
            if suffix not in by_suffix_cache:
                by_suffix_cache[suffix] = [f for f in files if f.endswith("/" + suffix)]
            matches = by_suffix_cache[suffix]
            if len(matches) == 1:
                found = matches[0]
                break
            if len(matches) > 1:
                break   # a shorter suffix only gets more ambiguous
        if found and found not in out:
            out.append(found)
            if len(out) >= limit:
                break
    return out


def files_in_report(repo_path: str, *texts: str, limit: int = MAX_FILES) -> List[str]:
    """Tracked files named in any of `texts`, in order of mention. Empty when none or unreadable."""
    files = tracked_files(repo_path)
    if not files:
        return []
    refs: List[str] = []
    for text in texts:
        refs.extend(file_references(text or ""))
    return resolve_references(dict.fromkeys(refs), files, limit)
