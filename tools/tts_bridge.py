#!/usr/bin/env python3
"""Local-only OpenAI-compatible bridge for the official k2-fsa TTS Space.

The HTTP listener is intentionally bound to 127.0.0.1. It is for explicit
emulator demos via `adb reverse`, not for publishing as an app backend.

Optional cache:
    OPEN_TTS_CACHE_DIR=D:/Dev/BlindNav/demo/open-services

Metadata records source/model/time, text length and SHA-256, but never stores
the raw text. The generated WAV naturally contains the spoken demonstration.
"""

from __future__ import annotations

import hashlib
import json
import os
import pathlib
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


HOST = "127.0.0.1"
PORT = int(os.environ.get("OPEN_TTS_BRIDGE_PORT", "8765"))
SPACE_BASE = os.environ.get(
    "K2_SPACE_BASE", "https://k2-fsa-text-to-speech.hf.space"
).rstrip("/")
LANGUAGE = os.environ.get("K2_LANGUAGE", "Chinese+English")
MODEL = os.environ.get(
    "K2_MODEL", "csukuangfj/kokoro-multi-lang-v1_1|103 speakers"
)
DEFAULT_SPEAKER = os.environ.get("K2_SPEAKER", "0")
SPEED = float(os.environ.get("K2_SPEED", "1.0"))
HF_TOKEN = os.environ.get("K2_HF_TOKEN", "").strip()
CACHE_DIR = os.environ.get("OPEN_TTS_CACHE_DIR", "").strip()
MAX_TEXT_CHARS = 300
MAX_REQUEST_BYTES = 64 * 1024


def _request_headers() -> dict[str, str]:
    headers = {"Accept": "application/json, text/event-stream"}
    if HF_TOKEN:
        headers["Authorization"] = f"Bearer {HF_TOKEN}"
    return headers


def _space_config() -> dict[str, object]:
    request = urllib.request.Request(
        f"{SPACE_BASE}/config",
        headers=_request_headers(),
        method="GET",
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read().decode("utf-8"))


def _fn_index(config: dict[str, object], api_name: str) -> int:
    dependencies = config.get("dependencies")
    if not isinstance(dependencies, list):
        raise RuntimeError("Space config has no dependencies")
    for dependency in dependencies:
        if isinstance(dependency, dict) and dependency.get("api_name") == api_name:
            return int(dependency["id"])
    raise RuntimeError(f"Space API not found: {api_name}")


def _queue_join(
    fn_index: int,
    data: list[object],
    session_hash: str,
) -> str:
    payload = {
        "data": data,
        "event_data": None,
        "fn_index": fn_index,
        "trigger_id": None,
        "session_hash": session_hash,
    }
    request = urllib.request.Request(
        f"{SPACE_BASE}/gradio_api/queue/join",
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={**_request_headers(), "Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        result = json.loads(response.read().decode("utf-8"))
    event_id = result.get("event_id")
    if not event_id:
        raise RuntimeError(f"Space did not return event_id: {result!r}")
    return str(event_id)


def _queue_result(session_hash: str, event_id: str) -> list[object]:
    request = urllib.request.Request(
        f"{SPACE_BASE}/gradio_api/queue/data?"
        + urllib.parse.urlencode({"session_hash": session_hash}),
        headers=_request_headers(),
        method="GET",
    )
    with urllib.request.urlopen(request, timeout=120) as response:
        for raw_line in response:
            line = raw_line.decode("utf-8").rstrip("\r\n")
            if not line.startswith("data:"):
                continue
            message = json.loads(line[5:].strip())
            if message.get("event_id") != event_id:
                continue
            if message.get("msg") == "process_completed":
                if not message.get("success"):
                    output = message.get("output") or {}
                    detail = output.get("error") or message.get("title") or "unknown error"
                    raise RuntimeError(
                        f"official Space failed (event_id={event_id}): {detail}"
                    )
                output = message.get("output") or {}
                data = output.get("data")
                if not isinstance(data, list):
                    raise RuntimeError("Space completed without result data")
                return data
    raise RuntimeError("Space stream ended without a complete result")


def _download_wav(result: list[object]) -> tuple[bytes, str]:
    if not result or not isinstance(result[0], dict):
        raise RuntimeError("Space result has no audio file")
    audio = result[0]
    audio_url = audio.get("url")
    if not audio_url:
        raise RuntimeError("Space audio result has no public URL")
    absolute_url = urllib.parse.urljoin(f"{SPACE_BASE}/", str(audio_url))
    headers = _request_headers() if urllib.parse.urlsplit(absolute_url).netloc == urllib.parse.urlsplit(SPACE_BASE).netloc else {}
    request = urllib.request.Request(absolute_url, headers=headers)
    with urllib.request.urlopen(request, timeout=120) as response:
        body = response.read(8 * 1024 * 1024 + 1)
    if len(body) > 8 * 1024 * 1024:
        raise RuntimeError("Space WAV exceeded 8 MiB")
    if len(body) < 12 or body[:4] != b"RIFF" or body[8:12] != b"WAVE":
        raise RuntimeError("Space result is not a WAV file")
    return body, absolute_url


def _cache_wav(body: bytes, text: str, speaker: str, source_url: str, event_id: str) -> None:
    if not CACHE_DIR:
        return
    directory = pathlib.Path(CACHE_DIR)
    directory.mkdir(parents=True, exist_ok=True)
    now = datetime.now(timezone.utc)
    stamp = now.strftime("%Y%m%dT%H%M%SZ")
    text_hash = hashlib.sha256(text.encode("utf-8")).hexdigest()
    stem = f"tts-{stamp}-{text_hash[:10]}"
    wav_path = directory / f"{stem}.wav"
    meta_path = directory / f"{stem}.json"
    model_source, model_license = _model_provenance(MODEL)
    metadata = {
        "generated_at_utc": now.isoformat(),
        "space": SPACE_BASE,
        "model": MODEL,
        "model_source": model_source,
        "model_license": model_license,
        "space_license": "Apache-2.0",
        "event_id": event_id,
        "source_audio_url": source_url,
        "language": LANGUAGE,
        "speaker": str(speaker),
        "speed": SPEED,
        "wav_file": wav_path.name,
        "wav_bytes": len(body),
        "input_redacted": True,
        "input_sha256": text_hash,
        "input_chars": len(text),
    }
    _atomic_write(wav_path, body)
    _atomic_write(
        meta_path,
        json.dumps(metadata, ensure_ascii=False, indent=2).encode("utf-8"),
    )


def _model_provenance(model: str) -> tuple[str | None, str]:
    if "kokoro-multi-lang-v1_1" in model:
        return "https://huggingface.co/hexgrad/Kokoro-82M-v1.1-zh", "Apache-2.0"
    if "vits-zh-aishell3" in model:
        return "https://huggingface.co/csukuangfj/vits-zh-aishell3", "Apache-2.0"
    return None, "UNVERIFIED"


def _atomic_write(path: pathlib.Path, body: bytes) -> None:
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as temp:
        temp.write(body)
        temp_path = pathlib.Path(temp.name)
    os.replace(temp_path, path)


def synthesize(text: str, voice: str) -> bytes:
    if not text.strip():
        raise ValueError("input is empty")
    if len(text) > MAX_TEXT_CHARS:
        raise ValueError(f"input exceeds {MAX_TEXT_CHARS} characters")
    speaker = voice.strip() or DEFAULT_SPEAKER
    session_hash = uuid.uuid4().hex
    config = _space_config()
    update_index = _fn_index(config, "update_model_dropdown")
    process_index = _fn_index(config, "process")

    update_event = _queue_join(update_index, [LANGUAGE], session_hash)
    _queue_result(session_hash, update_event)

    process_event = _queue_join(
        process_index,
        [LANGUAGE, MODEL, text, str(speaker), SPEED],
        session_hash,
    )
    result = _queue_result(session_hash, process_event)
    body, source_url = _download_wav(result)
    _cache_wav(body, text, speaker, source_url, process_event)
    return body


class Handler(BaseHTTPRequestHandler):
    server_version = "BlindNavTtsBridge/1"

    def do_GET(self) -> None:
        if self.path == "/health":
            self._json(
                200,
                {
                    "ok": True,
                    "space": SPACE_BASE,
                    "model": MODEL,
                    "cache_enabled": bool(CACHE_DIR),
                },
            )
            return
        self._json(404, {"error": "not found"})

    def do_POST(self) -> None:
        if self.path != "/v1/audio/speech":
            self._json(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > MAX_REQUEST_BYTES:
                raise ValueError("invalid Content-Length")
            payload = json.loads(self.rfile.read(length).decode("utf-8"))
            text = str(payload.get("input", ""))
            voice = str(payload.get("voice", ""))
            response_format = str(payload.get("response_format", "wav")).lower()
            if response_format != "wav":
                raise ValueError("bridge supports response_format=wav")
            audio = synthesize(text, voice)
            self.send_response(200)
            self.send_header("Content-Type", "audio/wav")
            self.send_header("Content-Length", str(len(audio)))
            self.end_headers()
            self.wfile.write(audio)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            # A new navigation prompt or urgent alert cancelled playback.
            return
        except urllib.error.HTTPError as error:
            detail = error.read(500).decode("utf-8", errors="replace")
            self._json(502, {"error": f"upstream HTTP {error.code}: {detail}"})
        except Exception as error:
            self._json(502, {"error": str(error)[:500]})

    def log_message(self, fmt: str, *args: object) -> None:
        # Never include request bodies; text may contain a private destination.
        sys.stderr.write(
            f"{time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())} "
            f"{self.address_string()} {fmt % args}\n"
        )

    def _json(self, status: int, payload: dict[str, object]) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


if __name__ == "__main__":
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(
        f"listening on http://{HOST}:{PORT}/v1/audio/speech "
        f"space={SPACE_BASE} cache={CACHE_DIR or 'off'}",
        flush=True,
    )
    server.serve_forever()
