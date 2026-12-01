"""Named local evaluation stack and its independent MySQL, Milvus and refund observations."""

from datetime import datetime
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import PurePosixPath
import re
import secrets
import subprocess
import threading
import uuid

from agent_cases import PACKAGES, SUMMARY_CORPUS_SHA256, approved_summary_files
from agent_model import digest
from eval_v2 import Client, ROOT, read_json
from cloud_business_recovery import budget_count
from prepare_v2_fixtures import prepare, sql_string

PROJECT = "serviceflow-agent-summary-eval"
DATABASE = "serviceflow_eval_agent_api"
COLLECTION = "serviceflow_agent_api_eval_v1"
API = "http://127.0.0.1:28380/api"
COMPOSE = ["docker", "compose", "-p", PROJECT, "-f", str(ROOT / "deploy/agent-evaluation-compose.yml")]
PROVIDER_LIMIT = 560


def drop_response(callback, observer_id):
    """Forward a single confirmation, withhold its response from the simulated browser."""
    upstream = []

    class DropResponse(BaseHTTPRequestHandler):
        def log_message(self, *_):
            return

        def do_POST(self):
            if self.path == "/" + observer_id:
                upstream.append(callback())
            self.close_connection = True

    with ThreadingHTTPServer(("127.0.0.1", 0), DropResponse) as server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        browser = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=75)
        lost = False
        try:
            browser.request("POST", "/" + observer_id, body=b"")
            browser.getresponse()
        except http.client.RemoteDisconnected:
            lost = True
        finally:
            browser.close()
            server.shutdown()
            worker.join(timeout=5)
    return lost, upstream[0] if upstream else None


class Sandbox:
    def __init__(self, ai_mode):
        self.ai_mode = ai_mode
        self.client = Client(API, measure_stream=True)
        self.images = {}
        for service in ("server", "mysql", "milvus", "refund-channel"):
            container = subprocess.check_output(COMPOSE + ["ps", "-q", service], text=True).strip()
            if not container:
                raise ValueError(f"Start isolated {PROJECT}/{service} first")
            label, image = subprocess.check_output(
                ["docker", "inspect", "-f", '{{index .Config.Labels "com.docker.compose.project"}} {{.Image}}', container],
                text=True,
            ).split()
            if label != PROJECT:
                raise ValueError("Wrong Docker project")
            self.images[service] = image
            if service == "server":
                self.server = container
        info = self.client.request("GET", "/actuator/info")["body"]["serviceflow"]
        expected = {"aiMode": ai_mode, "ragMode": ai_mode, "evaluationEnabled": "true",
                    "refundDispatchEnabled": "true", "refundSandboxEnabled": "false",
                    "refundChannel": "local-simulator"}
        if any(str(info.get(key)).lower() != value for key, value in expected.items()):
            raise ValueError("Unexpected evaluation service configuration")
        if self.mysql("SELECT DATABASE();") != DATABASE:
            raise ValueError("Wrong MySQL database")
        self.provider_models = self.check_provider() if ai_mode == "cloud" else {}
        self.source_scope = self.check_summary_corpus() if ai_mode == "cloud" else None

    def check_provider(self):
        state = json.loads(subprocess.check_output(["docker", "inspect", self.server], encoding="utf-8"))[0]
        env = dict(entry.split("=", 1) for entry in state["Config"]["Env"])
        required = {
            "OPENAI_BASE_URL": "https://dashscope.aliyuncs.com/compatible-mode",
            "OPENAI_EMBEDDING_BASE_URL": "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "OPENAI_RERANKER_BASE_URL": "https://dashscope.aliyuncs.com/api/v1",
            "SERVICEFLOW_EVALUATION_PROVIDER_BUDGET_ENABLED": "true",
            "SERVICEFLOW_EVALUATION_STOP_ON_PROVIDER_FAILURE": "true",
            "SERVICEFLOW_EVALUATION_APPROVED_SUMMARY_FILE": "/config/agent-summary-sha256.txt",
        }
        models = {
            "OPENAI_MODEL": "qwen-plus-2025-12-01",
            "OPENAI_EMBEDDING_MODEL": "text-embedding-v4",
            "OPENAI_RERANKER_MODEL": "qwen3-rerank",
        }
        if (any(env.get(key) != value for key, value in (required | models).items()) or state["RestartCount"]
                or state["HostConfig"]["RestartPolicy"]["Name"] != "no"):
            raise ValueError("Unexpected DashScope model or budget configuration")
        self.provider_limit = int(env["SERVICEFLOW_EVALUATION_PROVIDER_REQUEST_LIMIT"])
        if not 1 <= self.provider_limit <= PROVIDER_LIMIT:
            raise ValueError("Unexpected provider call cap")
        return models

    def check_summary_corpus(self):
        expected = {}
        for name in PACKAGES:
            package = ROOT / "data" / name
            for doc, content in approved_summary_files(package, read_json(package / "manifest.json")):
                sha = digest(content)
                for sku in doc["skus"] or [None]:
                    title = f"{doc['title']}/{sku}" if sku else doc["title"]
                    expected[title] = (sku, sha)
        if digest(expected) != SUMMARY_CORPUS_SHA256:
            raise ValueError("Summary names, SKU links or checksums differ from the frozen corpus")
        data = self.mysql(
            "SELECT JSON_OBJECT('title',d.title,'sku',p.sku,'storage',v.storage_path,'status',v.status) "
            "FROM knowledge_document d LEFT JOIN product p ON p.id=d.product_id "
            "LEFT JOIN knowledge_document_version v ON v.id=d.active_version_id ORDER BY d.title;"
        )
        rows = [json.loads(line) for line in data.splitlines()]
        if len(rows) != len(expected) or {row["title"] for row in rows} != expected.keys():
            raise ValueError("The isolated corpus must contain exactly the approved summaries")
        paths = []
        for row in rows:
            path = PurePosixPath(row["storage"] or "")
            if (row["status"] != "READY" or expected[row["title"]][0] != row["sku"]
                    or not path.is_relative_to("/data/uploads") or ".." in path.parts):
                raise ValueError("Summary version, SKU, or storage path mismatch")
            paths.append(str(path))
        actual = self.exec("server", "sha256sum", "--", *paths).splitlines()
        if [line.split()[0] for line in actual] != [expected[row["title"]][1] for row in rows]:
            raise ValueError("Summary file content differs from the approved corpus")
        return {"name": "approved-summaries", "activeDocuments": len(rows), "sha256": SUMMARY_CORPUS_SHA256}

    def provider_state(self):
        if self.ai_mode != "cloud":
            return {"requests": 0, "stopped": False}
        result = subprocess.run(["docker", "logs", self.server], capture_output=True, encoding="utf-8", timeout=30, check=True)
        lines = [line for line in result.stdout.splitlines() if "Evaluation provider" in line]
        if sum("budget enabled:" in line for line in lines) != 1:
            raise ValueError("Provider counter missing or reset")
        count = budget_count(lines)
        stopped = count >= self.provider_limit or any("calls stopped:" in line for line in lines)
        return {"requests": count, "limit": self.provider_limit, "stopped": stopped}

    def exec(self, service, *args, stdin=None):
        result = subprocess.run(COMPOSE + ["exec", "-T", service, *args], input=stdin,
                                encoding="utf-8", capture_output=True, timeout=150, check=True)
        return result.stdout.strip()

    def mysql(self, sql):
        command = ('exec env MYSQL_PWD="$MYSQL_PASSWORD" mysql --user="$MYSQL_USER" '
                   f'--default-character-set=utf8mb4 --batch --raw --skip-column-names {DATABASE}')
        return self.exec("mysql", "sh", "-c", command, stdin=sql)

    def seed(self, case, fixture):
        run_id = datetime.now().strftime("%Y%m%d%H%M%S") + f"{secrets.randbelow(10_000):04}"
        sql, receipt = prepare({"cases": [{"id": case["id"], "fixture": fixture}]}, run_id)
        self.mysql(sql)
        self.client = Client(API, measure_stream=True)
        self.client.usernames = receipt["principals"]
        return receipt["cases"].get(case["id"], {})

    def products(self):
        raw = self.mysql("SELECT JSON_OBJECT('id',id,'sku',sku) FROM product;")
        return {row["sku"]: row["id"] for row in map(json.loads, raw.splitlines())}

    def orders(self):
        # Include every order on the two fresh synthetic accounts, including any unexpected write.
        users = ",".join(sql_string(value) for value in self.client.usernames.values())
        rows = self.mysql(
            "SELECT JSON_OBJECT('number',o.order_no,'owner',u.username,'status',o.status,'version',o.version,"
            "'amount',CAST(o.total_amount AS CHAR),'payment',p.status,'paymentRefund',p.refund_status,"
            "'refundStatus',r.status,'refundId',r.public_id,'refundAmount',CAST(r.amount AS CHAR),"
            "'attempt',r.attempt_no,'delivery',d.state,'queries',d.query_count,'submits',d.submit_count,"
            "'operations',(SELECT COUNT(*) FROM order_operation a WHERE a.order_id=o.id),"
            "'appliedEvents',(SELECT COUNT(*) FROM refund_event e WHERE e.refund_id=r.id AND e.disposition='APPLIED'),"
            "'items',(SELECT JSON_ARRAYAGG(JSON_OBJECT('sku',s.sku,'quantity',i.quantity,'unitPrice',CAST(i.unit_price AS CHAR))) "
            "FROM order_item i JOIN product s ON s.id=i.product_id WHERE i.order_id=o.id),"
            "'returns',(SELECT COUNT(*) FROM return_request t WHERE t.order_id=o.id)) "
            "FROM customer_order o JOIN app_user u ON u.customer_id=o.customer_id JOIN payment p ON p.order_id=o.id "
            "LEFT JOIN refund_request r ON r.order_id=o.id LEFT JOIN refund_delivery d ON d.refund_id=r.id "
            f"WHERE u.username IN ({users});"
        )
        return {row["number"]: row for row in map(json.loads, rows.splitlines())}

    def tickets(self):
        users = ",".join(sql_string(value) for value in self.client.usernames.values())
        return int(self.mysql(f"SELECT COUNT(*) FROM ticket t JOIN app_user u ON u.customer_id=t.customer_id "
                              f"WHERE u.username IN ({users});"))

    def action(self, identifier):
        identifier = str(uuid.UUID(identifier))
        row = self.mysql(
            "SELECT JSON_OBJECT('owner',u.username,'session',a.session_public_id,'order',a.order_no,"
            "'request',a.source_request_id,'type',a.action_type,'status',a.status) "
            "FROM chat_action a JOIN app_user u ON u.customer_id=a.customer_id "
            f"WHERE a.public_id={sql_string(identifier)};"
        )
        return json.loads(row) if row else None

    def expire(self, identifier):
        identifier = str(uuid.UUID(identifier))
        self.mysql(f"UPDATE chat_action SET expires_at=DATE_SUB(NOW(6),INTERVAL 1 SECOND) "
                   f"WHERE public_id={sql_string(identifier)} AND status='PENDING';")

    def channel(self):
        # Separate SQLite ledger queried read-only. This also catches surprises under other refund IDs.
        query = ("import json, sqlite3; c=sqlite3.connect('file:/data/channel.sqlite?mode=ro',uri=True);"
                 " c.row_factory=sqlite3.Row;"
                 " print(json.dumps({r['refund_id']:dict(r) for r in c.execute("
                 "'SELECT refund_id,amount,status,attempt_no,accept_count,effective_refunds "
                 "FROM refunds ORDER BY refund_id')}))")
        return json.loads(self.exec("refund-channel", "python", "-c", query))

    def set_channel_mode(self, identifier, mode):
        identifier = str(uuid.UUID(identifier))
        self.exec("milvus", "curl", "--fail", "--silent", "--show-error", "-H", "Content-Type: application/json",
                  "-H", "X-Refund-Token: isolated-refund-channel-token", "--data-binary", "@-",
                  "http://refund-channel:8090/control/" + identifier, stdin=json.dumps({"mode": mode}))

    def evidence(self, trace_id):
        trace_id = str(uuid.UUID(trace_id))
        trace = json.loads(self.exec("server", "cat", f"/data/uploads/agent-eval-traces/{trace_id}.raw.json"))
        ids = {row["chunkId"] for stage in trace["stages"] for key in ("input", "output") for row in stage[key]}
        ids.update(row["chunkId"] for row in trace["result"]["evidence"])
        if not ids:
            return trace, {}
        if not all(re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", value) for value in ids):
            raise ValueError("Unexpected chunk ID")
        data = {"collectionName": COLLECTION, "filter": "chunkId in " + json.dumps(sorted(ids)), "limit": len(ids),
                "outputFields": ["chunkId", "productId", "documentVersionId", "source", "content"]}
        response = json.loads(self.exec("milvus", "curl", "--fail", "--silent", "--show-error", "-H",
            "Content-Type: application/json", "--data-binary", "@-", "http://localhost:19530/v2/vectordb/entities/query",
            stdin=json.dumps(data)))
        chunks = {row["chunkId"]: row for row in response["data"]}
        if chunks.keys() != ids:
            raise ValueError("Incomplete trace evidence")
        return trace, chunks
