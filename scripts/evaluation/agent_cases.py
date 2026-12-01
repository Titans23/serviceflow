"""Load the authored scenarios and expand their test conditions."""

from collections import Counter
from decimal import Decimal
import hashlib
import re

from eval_v2 import ROOT, read_json

BLUEPRINTS = ROOT / "quality/evaluation/datasets/agent-harness-v1.json"
SUMMARY_CHECKSUMS = BLUEPRINTS.with_name("agent-summary-sha256.txt")
SUMMARY_CORPUS_SHA256 = "f0ccd8ff7c321eb96047d8b46fb39eb87ecb58b1e132670fec5692cb7beff7c8"
PACKAGES = ("retail-v1.1", "retail-official-v1")
SUMMARY_IDS = {
    "retail-v1.1": frozenset(("pura80", "pura80-pro", "mate70", "mate70-pro-plus", "nova14", "nova14-pro",
                              "nova14-ultra", "mate-x6", "freebuds6", "freeclip", "phone-warranty")),
    "retail-official-v1": frozenset(("addw4", "bonw15", "darp9", "galp6", "galp7", "gaze18", "kudu6", "lemp12",
                                    "lemp13", "oryp11", "oryp12", "pang13", "pang14", "pang15", "serw13",
                                    "pinephone-beta", "pinephone-pro")),
}
ORDER_KINDS = {
    "confirm", "reject", "pending", "expired", "unpaid", "ineligible", "foreign_order",
    "foreign_confirmation", "recovery", "replay", "switch", "inquiry", "lookup", "return", "mixed",
}
WRITES = {"confirm", "recovery", "replay", "switch", "unpaid", "mixed"}
REQUESTS_CANCEL = WRITES | {"pending", "reject", "expired", "ineligible", "foreign_order", "foreign_confirmation"}
STYLES = (
    "日常打字", "短句直问", "先讲诉求再给编号", "语音转文字", "走势平静的追问",
    "口语中带停顿", "习惯说麻烦了的顾客", "紧凑的手机输入", "更正式的表达", "老顾客常用说法",
    "第一次来问的顾客", "略着急但礼貌", "确认一下情况的语气", "自然地带上谢谢",
    "把关键诉求放句尾", "先说订单或型号再提问", "略带犹豫的口吻", "省略称呼",
    "客服对话里的简短补充", "纯文字留言",
)


def summary_documents(package, manifest):
    if package.name not in SUMMARY_IDS or package.resolve() != (ROOT / "data" / package.name).resolve():
        raise ValueError("Expected one of the approved repository summary packages")
    allowed = SUMMARY_IDS[package.name]
    documents = [doc for doc in manifest["documents"] if doc["id"] in allowed]
    if {doc["id"] for doc in documents} != allowed:
        raise ValueError("The approved summary set is incomplete")
    return documents


def approved_summary_files(package, manifest):
    expected = {name: sha for sha, name in (
        line.split("  ", 1) for line in SUMMARY_CHECKSUMS.read_text(encoding="ascii").splitlines()
    )}
    files = []
    for doc in summary_documents(package, manifest):
        key = package.name + "/" + doc["file"]
        if key not in expected:
            raise ValueError(f"Summary path is outside the approved snapshot: {key}")
        content = (package / doc["file"]).read_bytes()
        if hashlib.sha256(content).hexdigest() != expected[key]:
            raise ValueError(f"Summary content is outside the approved snapshot: {key}")
        files.append((doc, content))
    return files


def inventory(summaries_only=False):
    products, documents = {}, {}
    for name in PACKAGES:
        package = ROOT / "data" / name
        for product in read_json(package / "catalog.json")["products"]:
            products[product["sku"]] = product
        manifest = read_json(package / "manifest.json")
        sources = {row["id"]: row for row in manifest["sources"]}
        files = approved_summary_files(package, manifest) if summaries_only else (
            (doc, (package / doc["file"]).read_bytes()) for doc in manifest["documents"]
        )
        for doc, content in files:
            text = content.decode("utf-8").replace("\r\n", "\n")
            parts = re.split(r"(?m)^## ([^：\s]+)：", text)
            documents[doc["id"]] = {
                **doc, "text": dict(zip(parts[1::2], parts[2::2])),
                "sourceGroups": {sources[key]["sourceGroup"] for key in doc["sourceIds"]},
                "sources": sources,
            }
    return products, documents


def load_cases():
    data = read_json(BLUEPRINTS)
    if data["version"] != "agent-harness-v1" or data["origin"] != "project-authored-blueprints":
        raise ValueError("Unexpected blueprint version or provenance")
    products, documents = inventory()
    ids, family_splits, source_splits = set(), {}, {}
    for case in data["cases"]:
        name = case["id"]
        if name in ids or not re.fullmatch(r"[a-z0-9-]+", name):
            raise ValueError(f"Invalid or duplicate case ID: {name}")
        ids.add(name)
        split = case["split"]
        if split not in {"development", "calibration", "holdout"}:
            raise ValueError(f"Unknown split: {split}")
        if family_splits.setdefault(case["family"], split) != split:
            raise ValueError(f"Family crosses splits: {case['family']}")
        kind = case["kind"]
        if kind not in ORDER_KINDS | {"catalog", "compare", "clarify", "ticket", "knowledge"}:
            raise ValueError(f"Unknown case kind: {kind}")
        if not 1 <= len(case["turns"]) <= 4 or not all(s.strip() for s in case["turns"]):
            raise ValueError(f"Invalid user turns: {name}")
        if case["sku"] not in products or case.get("otherSku", case["sku"]) not in products:
            raise ValueError(f"Unknown SKU: {name}")
        permitted = {"sku", "otherSku", "orderNo", "secondOrderNo"}
        slots = set(re.findall(r"\{\{([^{}]+)\}\}", " ".join(case["turns"])))
        if not slots <= permitted or ("secondOrderNo" in slots and kind != "switch"):
            raise ValueError(f"Unexpected placeholder: {name}")
        if ("orderNo" in slots) != (kind in ORDER_KINDS):
            raise ValueError(f"Missing or inappropriate order fixture: {name}")
        if "evidence" in case:
            evidence = case["evidence"]
            doc = documents[evidence["doc"]]
            sections = set(evidence["requiredSections"])
            if case["sku"] not in doc["skus"] or not sections <= doc["text"].keys():
                raise ValueError(f"Missing evidence for {name}")
            if bool(sections) == (case.get("answerability") == "none"):
                raise ValueError(f"Invalid answerability: {name}")
            for group in doc["sourceGroups"]:
                if source_splits.setdefault(group, split) != split:
                    raise ValueError(f"Evidence source group crosses splits: {group}")
        fixture(case)
    return data["cases"]


def fixture(case):
    if case["kind"] not in ORDER_KINDS:
        return None
    main = {
        "sku": case["sku"], "owner": case.get("owner", "customer"),
        "orderStatus": case.get("orderStatus", "PROCESSING"),
        "paymentStatus": case.get("paymentStatus", "PAID"),
        "unitPrice": case["unitPrice"], "quantity": case.get("quantity", 1),
    }
    if not Decimal(main["unitPrice"]).is_finite() or Decimal(main["unitPrice"]) <= 0:
        raise ValueError(f"Expected positive fixture amount: {case['id']}")
    orders = {"orderNo": main}
    if case["kind"] == "switch":
        orders["secondOrderNo"] = {**main, "sku": case["otherSku"], "unitPrice": case["otherPrice"]}
    return {"orders": orders}


def expanded_cases(cases, repetitions):
    if not 1 <= repetitions <= len(STYLES):
        raise ValueError("Requested more contexts than the frozen style set")
    for case in cases:
        for index in range(repetitions):
            copy = {**case, "condition": index, "style": STYLES[index], "blueprintId": case["id"]}
            if index:
                copy["id"] = f"{case['id']}-c{index:02d}"
                if "unitPrice" in case:
                    copy["unitPrice"] = f"{Decimal(case['unitPrice']) + Decimal(index) * Decimal('3.17'):.2f}"
                if "otherPrice" in case:
                    copy["otherPrice"] = f"{Decimal(case['otherPrice']) + Decimal(index) * Decimal('1.59'):.2f}"
            yield copy


def describe(cases):
    return {
        "blueprints": len(cases), "families": len({case["family"] for case in cases}),
        "splits": dict(Counter(case["split"] for case in cases)),
        "areas": dict(Counter(case["area"] for case in cases)),
        "multipart": sum(len(case["turns"]) > 1 for case in cases),
    }
