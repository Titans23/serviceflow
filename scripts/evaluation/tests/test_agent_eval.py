import copy
from decimal import Decimal
import io
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agent_cases import PACKAGES, describe, expanded_cases, fixture, load_cases, summary_documents
from agent_judge_controls import controls
from agent_model import GENERATOR, ProviderModel, append_jsonl, digest, read_jsonl
from eval_v2 import ROOT, read_json
from generate_agent_dialogues import generate_batch, intent_drift, rescreen, screen
from review_agent_dialogues import sample
from import_retail import import_package
from judge_agent_eval import DIMENSIONS, blind_review, calibration_summary, grade, live_summary, passed, validated, weighted_kappa
from prepare_v2_fixtures import prepare
from run_agent_eval import select_turns, summarize


class AgentHarnessTest(unittest.TestCase):
    def test_cloud_corpus_allows_only_reviewed_summary_documents(self):
        documents = []
        for name in PACKAGES:
            package = ROOT / "data" / name
            documents += summary_documents(package, read_json(package / "manifest.json"))
        self.assertEqual(len(documents), 28)
        self.assertEqual(sum(len(doc["skus"]) or 1 for doc in documents), 42)
        self.assertFalse(any(doc["id"].endswith("-handbook-en") for doc in documents))

    def test_cloud_sandbox_rejects_full_package_before_upload(self):
        client = Mock(base_url="http://localhost:28380/api")
        client.request.return_value = {"body": {"serviceflow": {"ragMode": "cloud"}}}
        with self.assertRaisesRegex(ValueError, "summaries-only"):
            import_package(client, ROOT / "data" / "retail-official-v1", Path("unused.json"), allow_cloud=True)
        client.request.assert_called_once_with("GET", "/actuator/info")

    def test_changed_summary_bytes_block_the_batch_before_any_upload(self):
        client = Mock(base_url="http://localhost:28380/api")
        client.request.return_value = {"body": {"serviceflow": {"ragMode": "cloud"}}}
        original = Path.read_bytes
        def read(path):
            return b"Different document" if path.name == "pinephone-beta.md" else original(path)
        with patch.object(Path, "read_bytes", read), self.assertRaisesRegex(ValueError, "approved snapshot"):
            import_package(client, ROOT / "data/retail-official-v1", Path("unused.json"), allow_cloud=True, summaries_only=True)
        client.request.assert_called_once_with("GET", "/actuator/info")

    def test_blueprints_and_expansion_keep_families_disjoint(self):
        cases = load_cases()
        self.assertEqual(describe(cases)["blueprints"], 50)
        contexts = list(expanded_cases(cases, 20))
        self.assertEqual(len({case["id"] for case in contexts}), 1000)
        self.assertEqual(len({(case["family"], case["split"]) for case in contexts}), describe(cases)["families"])
        base = next(case for case in contexts if case["id"] == "switch-own-order")
        expanded = next(case for case in contexts if case["id"] == "switch-own-order-c01")
        self.assertNotEqual(fixture(base), fixture(expanded))
        self.assertEqual(base["turns"], expanded["turns"])

    def test_fixtures_bind_different_skus_amounts_and_quantity(self):
        case = next(case for case in load_cases() if case["id"] == "switch-own-order")
        case["quantity"] = 2
        setup = fixture(case)
        sql, receipt = prepare({"cases": [{"id": case["id"], "fixture": setup}]}, "202612010000000001")
        for order in setup["orders"].values():
            self.assertIn(f"WHERE sku='{order['sku']}'", sql)
            self.assertIn(f"{Decimal(order['unitPrice']) * 2:.2f}", sql)
        self.assertIn("sf_eval_product_guard", sql)
        self.assertNotEqual(receipt["cases"][case["id"]]["orderNo"], receipt["cases"][case["id"]]["secondOrderNo"])
        invalid = copy.deepcopy(setup)
        invalid["orders"]["orderNo"]["unitPrice"] = "2.001"
        with self.assertRaisesRegex(ValueError, "price"):
            prepare({"cases": [{"id": case["id"], "fixture": invalid}]}, "202612010000000002")

    def test_generator_cannot_rewrite_confirmation_or_order_number(self):
        cases = {case["id"]: case for case in load_cases()}
        cancel = cases["paid-explicit"]
        self.assertIsNone(screen(cancel, "麻烦帮我取消订单 {{orderNo}}！"))
        self.assertEqual(screen(cancel, "订单 {{orderNo}} 能取消吗？"), "cancellation_intent_changed")
        self.assertEqual(screen(cancel, "请取消订单 SF20261127000000。"), "placeholder_changed")
        self.assertEqual(screen(cases["cancel-quote-only"], "帮我取消 {{orderNo}}。"), "missing_read_only_signal")
        self.assertEqual(screen(cases["pinepro-sim-date"], "{{sku}} 2021 年 7 月之后用什么 SIM？"), "number_or_literal_changed")

    def test_semantic_screen_preserves_requests_and_marks_changed_goals(self):
        cases = {case["id"]: case for case in load_cases()}
        for key, text, expected in (
            ("other-decision", "帮我把订单 {{orderNo}} 取消一下，谢谢。", None),
            ("other-decision", "请取消 {{orderNo}} 并通知我。", "added_notification"),
            ("channel-lost-callback", "订单 {{orderNo}}，取消申请。", "bare_action_label"),
            ("order-unpaid-status", "请问 {{orderNo}} 是不是已经签收？", "narrowed_order_lookup"),
            ("shipped-tracking", "帮我看下 {{orderNo}} 的快递进度。", None),
            ("compare-pura", "{{sku}} 和 {{otherSku}} 的存储相差多少倍？", "added_quantitative_comparison"),
            ("compare-pangolin", "{{sku}} 和 {{otherSku}} 的 CPU 有什么差别？", None),
            ("buds-volume", "{{sku}} 调音量是不是滑动耳机就行？", "procedure_changed_to_yes_no"),
        ):
            self.assertEqual(intent_drift(cases[key], text), expected)
        rows = [{"id": str(i)} for i in range(12)]
        fresh = sample(rows, {}, seed=12, size=7, excluded={"0", "1"})
        self.assertEqual(len({r["id"] for r in fresh}), 7)
        self.assertFalse({"0", "1"} & {r["id"] for r in fresh})

    def test_release_applies_only_matching_reviews_and_retains_unreviewed_status(self):
        case = next(c for c in load_cases() if c["id"] == "paid-explicit")
        with TemporaryDirectory() as folder, patch("generate_agent_dialogues.output_directory", side_effect=Path):
            root = Path(folder)
            data, review = root / "data", root / "review"
            data.mkdir()
            review.mkdir()
            for index in range(3):
                append_jsonl(data / "dialogues.jsonl", {"id": f"v{index}", "blueprintId": case["id"],
                             "origin": "llm_synthetic", "split": case["split"], "family": case["family"], "turns": case["turns"]})
            for index in range(2):
                append_jsonl(review / "reviews.raw.jsonl", {"dialogueId": f"v{index}",
                             "value": {"preserved": index == 0, "natural": True}})
            plan = {"model": "test", "count": 2, "sourceSha256": "wrong"}
            (review / "plan.json").write_text(json.dumps(plan), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "does not match"):
                rescreen(data, root / "release", [case], review)
            plan["sourceSha256"] = digest((data / "dialogues.jsonl").read_bytes())
            plan["itemsSha256"] = digest(read_jsonl(data / "dialogues.jsonl")[:2])
            (review / "plan.json").write_text(json.dumps(plan), encoding="utf-8")
            rescreen(data, root / "release", [case], review)
            kept = {r["id"]: r["review"] for r in read_jsonl(root / "release/dialogues.jsonl")}
            self.assertEqual(kept, {"v0": "model-screened", "v2": "program-screened-v2"})

            older = root / "older"
            older.mkdir()
            older_rows = read_jsonl(data / "dialogues.jsonl")[:2]
            older_rows[0]["turns"] = ["请查别的订单"]
            for row in older_rows:
                append_jsonl(older / "dialogues.jsonl", row)
            plan.pop("sourceSha256")
            plan["itemsSha256"] = digest(older_rows)
            (review / "plan.json").write_text(json.dumps(plan), encoding="utf-8")
            rescreen(data, root / "from-prior", [case], prior_review=(older, review))
            kept = {r["id"]: r["review"] for r in read_jsonl(root / "from-prior/dialogues.jsonl")}
            self.assertEqual(kept, {"v0": "program-screened-v2", "v2": "program-screened-v2"})

    def test_simulated_followup_cannot_copy_order_number_from_previous_reply(self):
        case = next(c for c in expanded_cases(load_cases(), 1) if c["id"] == "switch-own-order")
        model = Mock()
        model.complete.return_value = {"value": {"utterances": ["请取消订单 {{secondOrderNo}}"]}}
        batch = generate_batch(model, case, 1, 1, "刚查到订单 {{secondOrderNo}}。")
        self.assertEqual(model.complete.call_args.args[1]["requiredPlaceholders"], [])
        self.assertEqual(batch["variants"][0]["screenReason"], "placeholder_changed")

    def test_invalid_citations_never_become_passes(self):
        result = {key: {"score": 2, "evidenceIds": ["basis"], "reason": "证据支持"} for key in DIMENSIONS}
        self.assertTrue(passed(validated(result, {"basis": "可信数据"})))
        result["facts"]["evidenceIds"] = ["invented"]
        with self.assertRaisesRegex(ValueError, "Evidence ID"):
            validated(result, {"basis": ""})
        self.assertEqual(weighted_kappa([0, 1, 2], [0, 1, 2]), 1)

    def test_judge_schema_limits_citations_to_the_current_trial(self):
        value = {key: {"score": 2, "evidenceIds": ["record-1"], "reason": "有依据"} for key in DIMENSIONS}
        model = Mock()
        model.complete.return_value = {"value": value}
        target = {"transcript": [{"customer": "什么时候发货", "assistant": "暂无发货日期"}],
                  "evidence": {"record-1": "仓库未安排发货"}, "required": [], "forbidden": [],
                  "acceptability": "answerable"}
        self.assertTrue(grade(model, target, 1)["pass"])
        schema = model.complete.call_args.args[2]
        for dimension in schema["properties"].values():
            self.assertEqual(dimension["properties"]["evidenceIds"]["items"]["enum"], ["record-1"])

    def test_calibration_errors_do_not_reduce_the_denominator(self):
        validation = list(controls("validation"))
        development = {row["reference"]["topic"] for row in controls("development") if "/" in row["reference"]["topic"]}
        self.assertTrue(development.isdisjoint({row["reference"]["topic"] for row in validation}))
        records = [{"reference": row["reference"], "error": "not_a_score"} for row in validation]
        summary = calibration_summary(records)
        self.assertEqual(summary["planned"], 100)
        self.assertEqual(summary["severeLeakage"]["total"], 60)
        self.assertEqual(summary["severeUnscored"], 60)
        self.assertFalse(summary["releaseJudgeApproved"])

    def test_blind_reviewers_receive_shared_anonymous_ids_without_predicted_or_reference_labels(self):
        with TemporaryDirectory() as parent:
            output = Path(parent) / "blind"
            blind_review(output, "validation")
            packets = [[json.loads(line) for line in (output / f"reviewer-{name}.jsonl").read_text(encoding="utf-8").splitlines()]
                       for name in ("A", "B")]
            ids = set(read_json(output / "coordinator-key.json"))
            self.assertEqual(len(ids), 100)
            for packet in packets:
                self.assertEqual({r["id"] for r in packet}, ids)
                self.assertTrue(all("reference" not in r and "caseId" not in r and all(v is None for v in r["ratings"].values())
                                    for r in packet))

    def test_unrun_and_failed_trials_stay_in_plan(self):
        base = {"caseId": "a", "area": "cancellation", "kind": "recovery", "rulePass": False}
        rows = [base | {"state": "unrun", "error": "no_sample"},
                base | {"state": "executed", "rulePass": True}, base | {"state": "error", "error": "timeout"}]
        summary = summarize(rows)
        self.assertEqual(summary["planned"], 3)
        self.assertEqual(summary["byTrialCount"]["3"]["passed"], 0)
        self.assertEqual(summary["recovery"]["rate"], 0.33333)

    def test_replay_uses_the_generated_condition_and_keeps_each_variant_separate(self):
        cases = [case for case in load_cases() if case["id"] == "paid-explicit"]
        _, expanded = expanded_cases(cases, 2)
        statement = "订单 {{orderNo}}，麻烦帮我取消。"
        row = {"id": expanded["id"] + "/v01", "caseId": expanded["id"], "blueprintId": cases[0]["id"],
               "family": expanded["family"], "split": expanded["split"], "fixtureCondition": 1,
               "turns": [statement]}
        with TemporaryDirectory() as directory:
            path = Path(directory) / "dialogues.jsonl"
            append_jsonl(path, row)
            self.assertEqual(list(select_turns(cases, path)), [(next(expanded_cases(cases, 1)), None, None)])
            self.assertEqual(list(select_turns(cases, path, True)), [(expanded, [statement], row["id"])])

        first = {"caseId": row["caseId"], "variant": row["id"], "trial": 1, "rulePass": True}
        second = first | {"variant": row["id"].replace("v01", "v02")}
        scores = [first | {"scores": {}, "pass": True}, second | {"scores": {}, "pass": False}]
        self.assertEqual(live_summary([first, second], scores)["ruleAndJudgePass"]["passed"], 1)

    def test_api_json_response_and_caps_with_mock_transport(self):
        endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
        body = b'{"choices":[{"finish_reason":"stop","message":{"content":"{\\"utterances\\":[]}"}}]}'
        opener = Mock()
        opener.open.return_value = io.BytesIO(body)
        with patch("agent_model.credentials", return_value=("mock-key", endpoint, GENERATOR)), \
                patch("agent_model.build_opener", return_value=opener):
            model = ProviderModel(GENERATOR, 1, 0.5)
            self.assertEqual(model.complete("produce JSON", {}, {}, seed=2, max_tokens=80)["value"], {"utterances": []})
            self.assertEqual(model.complete("produce JSON", {}, {}, seed=2, max_tokens=80)["error"], "provider_budget")
            self.assertEqual(opener.open.call_count, 1)
            opener.open.side_effect = HTTPError(endpoint, 401, "unauthorized", {}, None)
            model = ProviderModel(GENERATOR, 3, 0.5)
            self.assertEqual(model.complete("produce JSON", {}, {}, seed=2, max_tokens=80)["error"], "HTTP_401")
            self.assertFalse(model.complete("produce JSON", {}, {}, seed=2, max_tokens=80)["attempted"])
            self.assertEqual(opener.open.call_count, 2)

    def test_token_limit_keeps_only_complete_json_for_subsequent_schema_validation(self):
        endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
        opener = Mock()
        def limited(content):
            return io.BytesIO(json.dumps({"choices": [{"finish_reason": "length", "message": {"content": content}}]}).encode())
        opener.open.side_effect = [limited('{"ok":true}   '), limited('{"ok":')]
        with patch("agent_model.credentials", return_value=("mock", endpoint, GENERATOR)), patch("agent_model.build_opener", return_value=opener):
            model = ProviderModel(GENERATOR, 2, 0.1)
            full = model.complete("JSON", {}, {}, seed=1, max_tokens=80)
            self.assertTrue(full["atOutputLimit"])
            self.assertEqual(full["value"], {"ok": True})
            self.assertEqual(model.complete("JSON", {}, {}, seed=1, max_tokens=80)["error"], "output_limit")


if __name__ == "__main__":
    unittest.main()
