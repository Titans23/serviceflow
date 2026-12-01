# Agent 端到端评测

这套评测使用厂商资料、合成顾客和模拟退款渠道。执行器走正式聊天 SSE 和确认 API，从隔离的 MySQL、Milvus 及渠道 SQLite 台账独立回读结果。话术生成、客服问答、裁判、嵌入和重排均通过阿里云百炼 API 调用。

## 场景、数据和评分

- [冻结蓝图](datasets/agent-harness-v1.json)有 50 个场景和 21 个任务族。任务族及手册源组按开发、校准、留出划分。试点有 200 个生成名额。扩写上限为 50 个蓝图 × 20 种条件 × 10 个说法，订单用例的条件还会改变金额。统计独立任务时回到 50 个蓝图。多轮用例保持前序发言，扩写末轮；交互模式可以基于上轮可见答复重写后续发言。
- `generate_agent_dialogues.py` 逐批追加候选及拒收理由，保存模型、参数与哈希。相同参数重跑可续作。程序核对占位符、数字、部分意图信号和重复表达；语义抽审需核对顾客目标、指代和否定表达。通过程序筛查的会话写入 `dialogues.jsonl`。
- `run_agent_eval.py` 默认按 `trial` 冻结的用例运行。一条生成话术可替换该用例末轮，缺失的用例计入未执行。指定 `--all-variants` 时，执行全部匹配的已筛话术及其订单条件。确认卡必须绑定正确顾客、会话、请求、订单和金额，执行器才点击。`--repeat 3` 对同一说法建立三组独立夹具，三次全部成功才计入 `pass³`。
- `judge_agent_eval.py` 按事实与依据、完整性与范围、状态与不确定性、对顾客的帮助分别打 0–2 分。前三维必须均为 2，帮助至少为 1。评分须引用有效证据 ID。整例同时满足程序断言和语义规则才计入联合通过；无效评分和未执行保留在分母。200 条项目编写的对照答复用于测裁判一致性和严重错答漏放。正式校准另需独立盲标。
- 按任务区域和数据分组报告程序成功率、确认绑定、退款台账、恢复、Recall@5、MRR@5、引文可回查比例和首字与整轮耗时。Recall@5 以首轮检索结果为准，已标注可回答但缺失检索证据的题按 0 计入。退款恢复场景扣留一次确认响应，并让渠道提交后返回超时，最后验证查单补偿。另有用例检查重复确认。

## 模型和调用范围

| 用途 | 百炼模型 |
| --- | --- |
| 用户话术 | `qwen-flash` |
| 被测客服 | `qwen-plus-2025-12-01` |
| 独立裁判 | `deepseek-v4.1-flash-1017` |
| 嵌入和重排 | `text-embedding-v4` 和 `qwen3-rerank` |

正式运行仅发送批准的公开资料摘要、合成会话和合成业务状态。摘要白名单包含 28 份独立资料，按 SKU 绑定后为 42 个活动文档。回放前核验活动文档的标题、SKU 和内容哈希。依赖英文手册正文的用例计作超出资料范围。程序记录生成和裁判 API 的请求数、Token 用量及按北京地域公开单价估算的金额。摘要入库和业务回放共享应用的 560 次调用限额。金额估算按模型和时段核对，结算以平台账单为准。[百炼价格](https://help.aliyun.com/zh/model-studio/model-pricing) · [结构化输出](https://help.aliyun.com/zh/model-studio/qwen-structured-output)

云评测从[已核验的摘要校验和](datasets/agent-summary-sha256.txt)读取内容范围。导入器在首个写入前校验整批摘要，消费者在删除旧向量或调用嵌入服务前核对文件名和实际字节。受限运行的裁判对照题也从这份快照读取证据。

## 运行

在仓库根目录用 PowerShell 执行。`agent-evaluation-compose.yml` 默认运行离线 Demo。获得数据和费用授权后叠加 `agent-evaluation-provider.yml`，由项目 `.env` 提供百炼凭据。使用同一个 Compose 项目导入资料及回放，保持服务进程和调用计数连续。单次只运行一个业务回放。

```powershell
$run = 'quality/evaluation/reports/agent-api-01'
docker compose --env-file .env -p serviceflow-agent-summary-eval -f deploy/agent-evaluation-compose.yml -f deploy/agent-evaluation-provider.yml up -d --build --wait
python -B scripts/evaluation/import_retail.py --base-url http://127.0.0.1:28380/api --package data/retail-v1.1 --receipt "$run/huawei-import.json" --allow-cloud-ingestion --summaries-only --wait-seconds 600
python -B scripts/evaluation/import_retail.py --base-url http://127.0.0.1:28380/api --package data/retail-official-v1 --receipt "$run/official-import.json" --allow-cloud-ingestion --summaries-only --wait-seconds 600
python -u -B scripts/evaluation/generate_agent_dialogues.py generate --allow-provider --max-cny 0.5 --output "$run/pilot" --conditions 1 --variants 4 --workers 6
python -u -B scripts/evaluation/review_agent_dialogues.py --allow-provider --max-cny 0.7 --generation "$run/pilot" --output "$run/pilot-review"
python -u -B scripts/evaluation/run_agent_eval.py --ai-mode cloud --allow-provider --output "$run/trial" --dialogues "$run/pilot/dialogues.jsonl"
python -u -B scripts/evaluation/judge_agent_eval.py controls --allow-provider --max-cny 2 --split development --output "$run/judge-dev"
python -u -B scripts/evaluation/judge_agent_eval.py controls --allow-provider --max-cny 2 --split validation --output "$run/judge-validation"
python -u -B scripts/evaluation/judge_agent_eval.py live --allow-provider --max-cny 1 --run "$run/trial" --output "$run/judge-trial"
```

扩大生成时应先抽审试点，使用新的输出子目录并设置 `--conditions 20 --variants 10`。守卫停止后，记录已用调用并保留批次结果。诊断后分段恢复时将 `SERVICEFLOW_AGENT_PROVIDER_LIMIT` 设为本批次剩余次数。查看 `plan.json`、`summary.json` 和各项分母。回放只使用 Git 忽略的 `quality/evaluation/reports/` 保存逐轮对话、运行证据、样本和模型评分理由。

## 复用已生成的语料

以下命令从已有的 `$run/bulk` 创建新版本。第一步离线检查新增通知、操作步骤被改成是非问句、笼统查询被收窄等偏差。第二步须在已批准的百炼额度内执行，按冻结种子从此前未抽查的编号中等概率抽样。最后一步将抽审结果与同一来源文件的 SHA-256 对齐，移出已知误例，逐条标明审核状态。

```powershell
python -B scripts/evaluation/generate_agent_dialogues.py rescreen --source "$run/bulk" --output "$run/rescreened"
python -B scripts/evaluation/review_agent_dialogues.py --generation "$run/rescreened" --output "$run/fresh-review" --sample-size 100 --seed 1202 --exclude-review "$run/pilot-review" "$run/bulk-review" --allow-provider --max-cny 1.2
python -B scripts/evaluation/generate_agent_dialogues.py rescreen --source "$run/rescreened" --review "$run/fresh-review" --prior-review "$run/bulk" "$run/bulk-review" --output "$run/release"
python -B scripts/evaluation/judge_agent_eval.py blind --split validation --output "$run/blind-review"
```

盲评包的两份评分表使用相同匿名编号和不同顺序。协调员将评分表与量表分别交给两人，独立收回评分后再按编号核对分歧。发布报告须区分模型对项目预编写标签的一致性和真正的人工一致性。
