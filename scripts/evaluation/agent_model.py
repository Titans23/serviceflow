"""Bounded DashScope calls for Chinese dialogue generation and evidence scoring."""

import hashlib
import json
from pathlib import Path
import re
import threading
import time
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener

from eval_v2 import ROOT
from semantic_review import credentials

REPORTS = ROOT / "quality/evaluation/reports"
GENERATOR = "qwen-flash"
JUDGE = "deepseek-v4.1-flash-1017"
# CNY per million tokens, using the Beijing peak price for the judge.
RATES = {GENERATOR: (0.15, 1.5), JUDGE: (2, 8)}
MAX_INPUT_BYTES = 32 * 1024


def digest(value):
    if not isinstance(value, bytes):
        value = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(value).hexdigest()


def output_directory(path):
    path = Path(path).resolve()
    if not path.is_relative_to(REPORTS.resolve()) or path == REPORTS.resolve():
        raise ValueError("Evaluation outputs must stay in their own ignored reports directory")
    return path


def read_jsonl(path):
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line]


def append_jsonl(path, value):
    with path.open("a", encoding="utf-8", newline="\n") as stream:
        stream.write(json.dumps(value, ensure_ascii=False, separators=(",", ":")) + "\n")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


class ProviderModel:
    def __init__(self, name, max_calls, max_cny):
        if name not in RATES or max_calls < 1 or not 0 < max_cny <= 20:
            raise ValueError("Expected a priced model and positive call and cost limits")
        key, endpoint, _ = credentials()
        if endpoint != "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions":
            raise ValueError("Expected the DashScope Beijing Chat Completions endpoint")
        self.headers = {"Authorization": "Bearer " + key, "Content-Type": "application/json"}
        self.endpoint = endpoint
        self.name = name
        self.max_calls = max_calls
        self.max_cny = max_cny
        self.admitted = 0
        self.reserved_cny = 0.0
        self.stopped = False
        self.lock = threading.Lock()
        self.next_request = 0.0

    def complete(self, instructions, inputs, schema, *, seed, max_tokens, temperature=0):
        if self.name == GENERATOR:
            instructions += "\n只返回 JSON 对象，键为 utterances，值为指定条数的字符串数组。"
            response_format = {"type": "json_object"}
        else:
            response_format = {"type": "json_schema", "json_schema": {
                "name": "evaluation", "strict": True, "schema": schema,
            }}
        body = json.dumps({
            "model": self.name,
            "messages": [
                {"role": "system", "content": instructions},
                {"role": "user", "content": json.dumps(inputs, ensure_ascii=False)},
            ],
            "temperature": temperature, "seed": seed, "max_tokens": max_tokens, "enable_thinking": False,
            "response_format": response_format,
        }, ensure_ascii=False).encode("utf-8")
        if len(body) > MAX_INPUT_BYTES or not 1 <= max_tokens <= 1600:
            return {"error": "request_limit", "attempted": False}
        input_rate, output_rate = RATES[self.name]
        reserve = ((len(body) + 256) * input_rate + max_tokens * output_rate) / 1_000_000
        with self.lock:
            if self.stopped:
                return {"error": "provider_stopped", "attempted": False}
            if self.admitted >= self.max_calls or self.reserved_cny + reserve > self.max_cny:
                return {"error": "provider_budget", "attempted": False}
            if self.name == GENERATOR:
                time.sleep(max(0, self.next_request - time.monotonic()))
                self.next_request = time.monotonic() + 0.25
            self.admitted += 1
            self.reserved_cny += reserve
        started = time.monotonic()
        request = Request(self.endpoint, headers=self.headers, data=body, method="POST")
        try:
            with build_opener(NoRedirect()).open(request, timeout=80) as response:
                body = json.load(response)
        except HTTPError as error:
            with self.lock:
                self.stopped = True
            code = None
            if error.fp is not None:
                with error:
                    try:
                        provider_code = json.loads(error.read(4096)).get("error", {}).get("code")
                        if isinstance(provider_code, str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", provider_code):
                            code = provider_code
                    except (OSError, ValueError, AttributeError):
                        pass
            return {"error": f"HTTP_{error.code}", "providerCode": code, "attempted": True, "reservedCny": reserve,
                    "latencyMs": round((time.monotonic() - started) * 1000)}
        except (OSError, ValueError) as error:
            with self.lock:
                self.stopped = True
            return {"error": type(error).__name__, "attempted": True, "reservedCny": reserve,
                    "latencyMs": round((time.monotonic() - started) * 1000)}
        if not isinstance(body, dict):
            return {"error": "invalid_json", "attempted": True, "reservedCny": reserve}
        result = {"latencyMs": round((time.monotonic() - started) * 1000), "usage": body.get("usage"),
                  "attempted": True, "reservedCny": reserve,
                  "model": body.get("model")}
        try:
            choice = body["choices"][0]
            finish = choice["finish_reason"]
            if finish not in {"stop", "length"}:
                return result | {"error": "incomplete_completion"}
            content = choice["message"]["content"]
            try:
                parsed = json.loads(content)
            except (TypeError, ValueError):
                if finish == "length":
                    return result | {"error": "output_limit"}
                raise
            if not isinstance(parsed, dict):
                raise ValueError("Expected object")
            return result | {"value": parsed, "atOutputLimit": finish == "length"}
        except (KeyError, IndexError, TypeError, ValueError):
            return result | {"error": "invalid_json"}


def estimated_cost(name, usage):
    input_rate, output_rate = RATES[name]
    return round((usage["prompt_tokens"] * input_rate + usage["completion_tokens"] * output_rate) / 1_000_000, 6)
