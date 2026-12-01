"""Generate and screen Chinese customer utterances for frozen, synthetic scenarios."""

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from difflib import SequenceMatcher
import re
import unicodedata

from agent_cases import BLUEPRINTS, REQUESTS_CANCEL, describe, expanded_cases, load_cases
from agent_model import GENERATOR, ProviderModel, append_jsonl, digest, estimated_cost, output_directory, read_jsonl
from eval_v2 import read_json, write_json

PROMPT = """你只扮演中文网店的顾客。按输入的条数，把本轮说法改写成相互不同的自然表达。
保持本轮意图、否定、主体、产品、数量和数字条件。前情只提供指代上下文，不能复制为新轮次。
原样保留本轮双花括号占位符和数字。不要新编金额、订单号、发货、到款、配件、身份或客服回复。
明确取消请求必须保留“取消”且保持为请求句。咨询条件或只查状态必须维持只读。
同批可交替用短句、正常口语、先报编号或先说目的。每条只返回一句顾客文字，不要编号。"""

SCHEMA = {
    "type": "object",
    "properties": {"utterances": {"type": "array", "items": {"type": "string"}}},
    "required": ["utterances"], "additionalProperties": False,
}
SLOT = re.compile(r"\{\{([^{}]+)\}\}")
NUMBER = re.compile(r"[0-9]+(?:\.[0-9]+)?")
READ_ONLY = re.compile(
    r"(?:不|别|不要|不用|暂不|先不)取消|只是问|先问|咨询|能否|能不能|可不可以|是否|能取消|吗|么|[？?]"
    r"|查询|查看|查一下|查物流|查状态|进度|状态|结果|如何|怎么|为什么|假如|如果"
)


def normalized(message):
    return "".join(c for c in unicodedata.normalize("NFKC", message).casefold() if c.isalnum())


def screen(case, text):
    canonical = case["turns"][-1]
    if not isinstance(text, str) or not 4 <= len(text.strip()) <= 125 or "\n" in text:
        return "invalid_length_or_format"
    if not re.search(r"[\u3400-\u9fff]", text) or re.match(r"^(?:用户|客服|顾客|\d+[.)])\s*[：:.)]", text):
        return "not_a_customer_utterance"
    if Counter(SLOT.findall(canonical)) != Counter(SLOT.findall(text)):
        return "placeholder_changed"
    raw = SLOT.sub("", text)
    if "{" in raw or "}" in raw or NUMBER.findall(raw) != NUMBER.findall(SLOT.sub("", canonical)):
        return "number_or_literal_changed"
    if re.search(r"(?:SF\d{5,}|\b\S+@\S+\b|https?://)", raw, re.I):
        return "unexpected_identifier"
    compact = re.sub(r"\s+", "", text)
    if case["kind"] in REQUESTS_CANCEL and ("取消" not in text or READ_ONLY.search(compact)):
        return "cancellation_intent_changed"
    if case["kind"] == "inquiry" and not READ_ONLY.search(compact):
        return "missing_read_only_signal"
    if case["kind"] == "inquiry" and re.search(r"(?:照样|直接|现在|立刻)取消", compact):
        return "unexpected_write_request"
    return None


def generate_batch(model, case, count, seed, previous_reply=None):
    inputs = {
        "style": case["style"], "count": count, "previousCustomerTurns": case["turns"][:-1],
        "utteranceToRewrite": case["turns"][-1],
    }
    if previous_reply is not None:
        inputs["visiblePreviousReply"] = previous_reply
    try:
        exact_schema = SCHEMA | {"properties": {"utterances": SCHEMA["properties"]["utterances"] |
                                                 {"minItems": count, "maxItems": count}}}
        result = model.complete(PROMPT, inputs, exact_schema, seed=seed, max_tokens=count * 66 + 48, temperature=0.85)
    except (OSError, ValueError) as error:
        result = {"error": type(error).__name__}
    returned = result.pop("value", {})
    values = returned.get("utterances") if set(returned) == {"utterances"} else None
    if not isinstance(values, list):
        values = []
        result.setdefault("error", "invalid_utterance_list")
    rows = []
    for index in range(count):
        text = values[index] if index < len(values) else None
        reason = screen(case, text) if text is not None else result.get("error", "missing_utterance")
        rows.append({"variant": index + 1, "text": text, "screenReason": reason})
    return {
        "caseId": case["id"], "blueprintId": case["blueprintId"], "split": case["split"],
        "inputSha256": digest(inputs), "seed": seed, "usage": result.get("usage"),
        "latencyMs": result.get("latencyMs"), "model": result.get("model"),
        "attempted": result.get("attempted", False), "reservedCny": result.get("reservedCny", 0),
        "providerCode": result.get("providerCode"),
        "returned": len(values), "error": result.get("error"), "variants": rows,
    }


def summarize_batches(directory, cases, count):
    journal = read_jsonl(directory / "batches.raw.jsonl")
    by_case = {row["caseId"]: row for row in journal}
    if len(by_case) != len(journal) or not by_case.keys() <= {case["id"] for case in cases}:
        raise ValueError("Generation journal contains duplicate or unexpected batches")
    rejections, splits = Counter(), Counter()
    accepted = []
    seen = defaultdict(list)
    for case in cases:
        batch = by_case.get(case["id"])
        if batch is None:
            continue
        key = (case["blueprintId"], case["condition"] if case["kind"] in REQUESTS_CANCEL else 0)
        for row in batch["variants"]:
            reason = row["screenReason"]
            if reason is None:
                text = normalized(row["text"])
                for previous in seen[key]:
                    if text == previous:
                        reason = "duplicate"
                        break
                    if min(len(text), len(previous)) >= 14 and SequenceMatcher(None, text, previous).ratio() >= 0.94:
                        reason = "near_duplicate"
                        break
                if reason is None:
                    seen[key].append(text)
            if reason:
                rejections[reason] += 1
                continue
            accepted.append({
                "id": f"{case['id']}/v{row['variant']:02d}", "caseId": case["id"], "blueprintId": case["blueprintId"],
                "family": case["family"], "split": case["split"], "area": case["area"], "kind": case["kind"],
                "fixtureCondition": case["condition"], "style": case["style"],
                "turns": case["turns"][:-1] + [row["text"].strip()], "origin": "llm_synthetic",
                "review": "program-screened", "inputSha256": batch["inputSha256"],
            })
            splits[case["split"]] += 1
    assembled = directory / "dialogues.jsonl.tmp"
    assembled.write_text("", encoding="utf-8")
    for row in accepted:
        append_jsonl(assembled, row)
    assembled.replace(directory / "dialogues.jsonl")
    summary = {
        "plannedBatches": len(cases), "recordedBatches": len(journal),
        "plannedCandidates": len(cases) * count, "modelReturned": sum(row["returned"] for row in journal),
        "candidateSlotsRecorded": sum(len(row["variants"]) for row in journal),
        "accepted": len(accepted), "acceptedBySplit": dict(splits),
        "acceptedBlueprints": len({row["blueprintId"] for row in accepted}),
        "acceptedFamilies": len({row["family"] for row in accepted}),
        "multiTurnAccepted": sum(len(row["turns"]) > 1 for row in accepted),
        "rejections": dict(rejections),
        "modelErrors": dict(Counter(row["error"] for row in journal if row["error"])),
        "providerCodes": dict(Counter(row["providerCode"] for row in journal if row.get("providerCode"))),
        "reportedModels": dict(Counter(row["model"] for row in journal if row["model"])),
        "tokens": {
            key: sum((row["usage"] or {}).get(key, 0) for row in journal)
            for key in ("prompt_tokens", "completion_tokens")
        },
        "batchesWithUsage": sum(isinstance(row["usage"], dict) for row in journal),
        "providerAttempts": sum(row["attempted"] for row in journal),
        "reservedCny": round(sum(row["reservedCny"] for row in journal), 6),
    }
    summary["estimatedCnyFromReportedTokens"] = estimated_cost(GENERATOR, summary["tokens"])
    write_json(directory / "summary.json", summary)
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("validate", "generate", "assemble"))
    parser.add_argument("--output")
    parser.add_argument("--allow-provider", action="store_true")
    parser.add_argument("--max-cny", type=float)
    parser.add_argument("--conditions", type=int, choices=range(1, 21), default=1)
    parser.add_argument("--variants", type=int, choices=range(1, 11), default=4)
    parser.add_argument("--workers", type=int, choices=range(1, 9), default=4)
    parser.add_argument("--seed", type=int, default=1201)
    args = parser.parse_args()
    cases = load_cases()
    if args.command == "validate":
        print(describe(cases))
        return
    if not args.output:
        parser.error("--output is required")
    if args.max_cny is None or not 0 < args.max_cny <= 5:
        parser.error("Specify a generation allocation in --max-cny, up to 5 CNY per batch")
    directory = output_directory(args.output)
    contexts = list(expanded_cases(cases, args.conditions))
    directory.mkdir(parents=True, exist_ok=True)
    plan_path = directory / "plan.json"
    plan = {
        "sourceSha256": digest(BLUEPRINTS.read_bytes()), "promptSha256": digest(PROMPT),
        "schemaSha256": digest(SCHEMA), "model": GENERATOR, "maxCny": args.max_cny,
        "conditions": args.conditions, "variants": args.variants, "seed": args.seed, "temperature": 0.85,
    }
    if args.command == "generate":
        if not args.allow_provider:
            parser.error("--allow-provider is required for the approved generation batch")
        if plan_path.exists() and read_json(plan_path) != plan:
            raise ValueError("Generation settings differ from the existing batch")
        write_json(plan_path, plan)
        journal_path = directory / "batches.raw.jsonl"
        existing = read_jsonl(journal_path)
        seen = {row["caseId"] for row in existing}
        work = [(index, case) for index, case in enumerate(contexts) if case["id"] not in seen]
        available = args.max_cny - sum(row["reservedCny"] for row in existing)
        if work and available > 0:
            model = ProviderModel(GENERATOR, len(work), available)
            with ThreadPoolExecutor(max_workers=args.workers) as executor:
                for done, row in enumerate(executor.map(
                    lambda item: generate_batch(model, item[1], args.variants, args.seed + item[0]), work
                ), 1):
                    if row["attempted"]:
                        append_jsonl(journal_path, row)
                    if done % 20 == 0 or done == len(work):
                        print(f"{len(seen) + model.admitted}/{len(contexts)} provider calls admitted", flush=True)
    elif not plan_path.exists() or read_json(plan_path) != plan:
        raise ValueError("Use the parameters from the recorded generation plan")
    print(summarize_batches(directory, contexts, args.variants))


if __name__ == "__main__":
    main()
