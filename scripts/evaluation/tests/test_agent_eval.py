import copy
from decimal import Decimal
import io
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agent_cases import PACKAGES, describe, expanded_cases, fixture, load_cases, summary_documents
from agent_judge_controls import controls
from agent_model import GENERATOR, ProviderModel, append_jsonl
from eval_v2 import ROOT, read_json
from generate_agent_dialogues import screen
from import_retail import import_package
from judge_agent_eval import DIMENSIONS, calibration_summary, grade, live_summary, passed, validated, weighted_kappa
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


if __name__ == "__main__":
    unittest.main()
