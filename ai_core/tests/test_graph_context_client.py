"""shared/graph_context.py fails soft: no graph must never block an investigation."""
import asyncio
import os
import sys

import httpx

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from shared import graph_context  # noqa: E402


class _Resp:
    def __init__(self, status, body):
        self.status_code = status
        self._body = body
        self.text = str(body)

    def json(self):
        if isinstance(self._body, Exception):
            raise self._body
        return self._body


def _patch(monkeypatch, answer):
    calls = []

    async def post(self, url, *args, **kwargs):
        calls.append((url, kwargs))
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(httpx.AsyncClient, "post", post)
    return calls


def _fetch(**kw):
    args = {"repo_url": "https://github.com/o/r", "tenant_id": "t", "head_sha": "a" * 40, "files": ["a.py"]}
    args.update(kw)
    return asyncio.run(graph_context.fetch_graph_context(**args))


def test_sends_the_request_with_the_internal_token(monkeypatch):
    monkeypatch.setenv("GITORACLE_INTERNAL_TOKEN", "tok")
    monkeypatch.setenv("GIT_FORENSICS_URL", "http://forensics:8082/")
    calls = _patch(monkeypatch, _Resp(200, {"candidates": [{"sha": "a" * 40}]}))

    assert _fetch()["candidates"][0]["sha"] == "a" * 40
    url, kwargs = calls[0]
    assert url == "http://forensics:8082/internal/graph/context"
    assert kwargs["headers"]["X-Internal-Token"] == "tok"
    assert kwargs["json"]["files"] == ["a.py"] and kwargs["json"]["headSha"] == "a" * 40


def test_no_repo_url_means_no_call(monkeypatch):
    calls = _patch(monkeypatch, _Resp(200, {"candidates": []}))
    assert _fetch(repo_url="") is None
    assert calls == []


def test_every_failure_is_none(monkeypatch):
    for answer in (httpx.ConnectError("down"), httpx.ReadTimeout("slow"), _Resp(403, {"error": "not allowed"}),
                   _Resp(503, {}), _Resp(200, ValueError("not json")), _Resp(200, {"no": "candidates"}), _Resp(200, [])):
        _patch(monkeypatch, answer)
        assert _fetch() is None, answer
