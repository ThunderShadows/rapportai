#!/usr/bin/env python3
"""Propose edge-case HTTP inputs from the OpenAPI documents.

Does nothing unless AI_TEST_IDEAS=1. CI does not set that variable.
With the flag set, the script calls Gemini (GOOGLE_API_KEY) or xAI (XAI_API_KEY).
The key is read from the environment and is never printed.
"""

from __future__ import annotations

import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path

SPECS = (
    Path(__file__).resolve().parents[1] / "openapi" / "support-core.openapi.json",
    Path(__file__).resolve().parents[1] / "openapi" / "agent-service.openapi.json",
)


def main() -> int:
    if os.environ.get("AI_TEST_IDEAS", "").strip() != "1":
        print("skipped: set AI_TEST_IDEAS=1 to propose edge cases")
        return 0

    google = os.environ.get("GOOGLE_API_KEY", "").strip()
    xai = os.environ.get("XAI_API_KEY", "").strip()
    prefer_xai = os.environ.get("LLM_PROVIDER", "").strip() == "xai"
    if prefer_xai and xai:
        provider, key = "xai", xai
    elif google:
        provider, key = "google", google
    elif xai:
        provider, key = "xai", xai
    else:
        print(
            "AI_TEST_IDEAS=1 but neither GOOGLE_API_KEY nor XAI_API_KEY is set",
            file=sys.stderr,
        )
        return 2

    model = os.environ.get("AI_TEST_MODEL", "").strip()
    if not model:
        model = "grok-4" if provider == "xai" else "gemini-2.5-flash"
    prompt = _prompt()
    try:
        text = _xai(prompt, key, model) if provider == "xai" else _gemini(prompt, key, model)
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        print(f"model request failed: HTTP {exc.code}", file=sys.stderr)
        print(_redact(detail, key)[:500], file=sys.stderr)
        return 1
    except urllib.error.URLError as exc:
        print(f"model request failed: {exc.reason}", file=sys.stderr)
        return 1
    print(text)
    return 0


def _prompt() -> str:
    documents = []
    for path in SPECS:
        documents.append(f"## {path.name}\n{path.read_text()}")
    return (
        "You are helping a software tester. Read the OpenAPI documents below and propose "
        "8 edge-case HTTP inputs. Return a JSON array only. Each item has keys method, path, "
        "case, and headers or json_body when relevant. Cover authentication, malformed ids, "
        "cross-tenant reads, and empty bodies. Do not invent endpoints that are not in the "
        "spec. Do not include real secrets.\n\n" + "\n\n".join(documents)
    )


def _gemini(prompt: str, key: str, model: str) -> str:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
    payload = json.dumps(
        {"contents": [{"parts": [{"text": prompt}]}], "generationConfig": {"temperature": 0}}
    ).encode()
    request = urllib.request.Request(
        url,
        data=payload,
        headers={"Content-Type": "application/json", "x-goog-api-key": key},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        body = json.load(response)
    return str(body["candidates"][0]["content"]["parts"][0]["text"])


def _xai(prompt: str, key: str, model: str) -> str:
    payload = json.dumps(
        {"model": model, "temperature": 0, "messages": [{"role": "user", "content": prompt}]}
    ).encode()
    request = urllib.request.Request(
        "https://api.x.ai/v1/chat/completions",
        data=payload,
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {key}"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        body = json.load(response)
    return str(body["choices"][0]["message"]["content"])


def _redact(text: str, secret: str) -> str:
    return text.replace(secret, "[redacted]") if secret else text


if __name__ == "__main__":
    raise SystemExit(main())
