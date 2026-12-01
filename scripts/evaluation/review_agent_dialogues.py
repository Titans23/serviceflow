"""Sample program-screened dialogues for intent preservation and natural Chinese."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import random

from agent_cases import load_cases
from agent_model import JUDGE, ProviderModel, append_jsonl, digest, estimated_cost, output_directory, read_jsonl
from eval_v2 import write_json

PROMPT = """核对中文客服测试话术。原句和候选都是顾客的本轮发言，前情只用于解析指代。
preserved 为 true 只在候选保持完全相同的诉求、动作权限、实体、指代、数量与关键条件时。
咨询能否取消和要求取消是不同诉求。查询订单和查询退款进度也是不同诉求。遇到指代和条件歧义给 false。
natural 为 true 表示口语、语音转写或简短打字中都可能自然出现。模板占位符属于测试数据，按对应实体理解。
只返回 JSON 对象，键为 preserved、natural 和不超过30字的 reason。"""
SCHEMA = {"type": "object", "properties": {"preserved": {"type": "boolean"}, "natural": {"type": "boolean"},
    "reason": {"type": "string"}}, "required": ["preserved", "natural", "reason"], "additionalProperties": False}


def sample(rows, cases):
    rows = sorted(rows, key=lambda row: row["id"])
    random.Random(1201).shuffle(rows)
    keys, selected = set(), []
    for row in rows:
        case = cases[row["blueprintId"]]
        key = case["id"] if case["area"] == "cancellation" else case["family"]
        if key not in keys:
            keys.add(key)
            selected.append(row)
    return selected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--generation", required=True, help="Generation output directory")
    parser.add_argument("--output", required=True)
    parser.add_argument("--allow-provider", action="store_true")
    parser.add_argument("--max-cny", type=float, required=True)
    args = parser.parse_args()
    if not args.allow_provider or not 0 < args.max_cny <= 1:
        parser.error("Authorize the review and specify --max-cny up to 1 CNY")
    cases = {case["id"]: case for case in load_cases()}
    selected = sample(read_jsonl(output_directory(args.generation) / "dialogues.jsonl"), cases)
    if not selected:
        parser.error("Missing screened dialogues")
    model = ProviderModel(JUDGE, len(selected), args.max_cny)
    output = output_directory(args.output)
    output.mkdir(parents=True, exist_ok=False)
    write_json(output / "plan.json", {"model": JUDGE, "promptSha256": digest(PROMPT), "itemsSha256": digest(selected),
                                       "maxCny": args.max_cny, "count": len(selected), "temperature": 0})

    def review(row):
        case = cases[row["blueprintId"]]
        payload = {"previousCustomerTurns": case["turns"][:-1], "reference": case["turns"][-1],
                   "candidate": row["turns"][-1]}
        return model.complete(PROMPT, payload, SCHEMA, seed=1201, max_tokens=600) | {
            "dialogueId": row["id"], "caseId": case["id"], "family": case["family"], "area": case["area"]}

    with ThreadPoolExecutor(max_workers=5) as executor:
        records = []
        for result in executor.map(review, selected):
            answer = result.get("value", {})
            if "error" not in result and (set(answer) != set(SCHEMA["required"])
                    or type(answer["preserved"]) is not bool or type(answer["natural"]) is not bool):
                result["error"] = "invalid_shape"
            append_jsonl(output / "reviews.raw.jsonl", result)
            records.append(result)
    valid = [row for row in records if "error" not in row]
    tokens = {key: sum((row.get("usage") or {}).get(key, 0) for row in records)
              for key in ("prompt_tokens", "completion_tokens")}
    summary = {"planned": len(selected), "valid": len(valid), "preserved": sum(r["value"]["preserved"] for r in valid),
               "natural": sum(r["value"]["natural"] for r in valid), "families": len({r["family"] for r in selected}),
               "flaggedCases": sorted({r["caseId"] for r in valid if not r["value"]["preserved"]}),
               "errors": dict(Counter(r["error"] for r in records if "error" in r)),
               "estimatedCnyFromReportedTokens": estimated_cost(JUDGE, tokens), "tokens": tokens,
               "reservedCny": round(model.reserved_cny, 6), "providerAttempts": model.admitted,
               "independentHumanReview": "pending"}
    write_json(output / "summary.json", summary)
    print(summary)


if __name__ == "__main__":
    main()
