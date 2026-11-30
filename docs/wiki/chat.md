# 聊天请求与会话

沿一次 POST SSE 请求看身份、幂等、工作流和响应如何衔接。

## 一次聊天请求

1. `ChatController` 校验请求并获取当前主体，立即创建 `SseEmitter`。
2. CUSTOMER 请求由 `ChatRequestStore` 在 MySQL 登记为 `PROCESSING`。失败或超过 2 分钟的处理记录可接管，完成与失败更新均需匹配当前执行标识。GUEST 在同一 Redis 脚本内检查完成结果并领取 2 分钟的锁，提交时验证标识并原子保存历史和 30 分钟完成记录。
3. `ChatController.stream`将实际工作交给虚拟线程；`ChatServiceImpl`调用`CustomerWorkflow`。Router结合模型分类与业务规则选择CHAT、PRODUCT_QUERY、KNOWLEDGE_QUERY、ORDER_QUERY或COMPLAINT。RedisSaver按sessionId记录图状态，但不负责业务副作用的可靠重放。
4. 产品请求先从 MySQL 读取结构化事实，再按 `productId` 和活动知识版本过滤 Milvus；比较事件仅使用类别白名单字段。
   商品页提示仅绑定入口会话，首次商品响应后不再逐轮覆盖记忆；手动选择历史会话会清除入口提示。页面与记忆商品都经过本轮明确SKU/型号的切换判断，未知SKU清除旧引用，避免旧商品范围进入检索与事实池。
5. RAG执行Dense/BM25各Top20、RRF融合、Reranker Top5和Grader；不足时至多改写一次并重检。两轮固定商品/文档类型/活动版本，Grader均判原问题。Reranker失败保留RRF Top5，Grader失败保留候选但判不足，累计降级不会被后轮成功清除；无证据不使用模型常识补全。

商品事实回答采用受约束的证据选择：云模型返回本轮事实编号，后端校验编号后输出目录事实或完整检索段落，阻止自由扩写参数和使用条件。选择完成后再发送正文 token，因而不再逐 token 转发模型自由生成。事实选择是否相关、是否完整仍需要评测；原始资料错误也不会被这种机制自动纠正。`rag_evidence` SSE 元数据仅提供分块 ID 和来源，不包含原文。
6. `SseEventWriter` 统一发出 `progress`、`meta`、`token`、结构化业务事件、`done` 或稳定错误码，并在关闭/超时/异常时递减连接指标。工作流执行前发送处理进度；首段非空正文产生时记录 `serviceflow.chat.first_token_server`，口径是服务端处理起点到正文产生，不包含缓存重放，也不代表浏览器收到数据的时间。
7. 客户请求的 begin 事务登记请求与用户消息，complete 事务登记助手消息与完成状态；两者之间包含外部模型调用，不是一笔长事务。独立 AI 审计默认不复制问题/回答正文，读取接口默认隐藏历史正文；`SERVICEFLOW_AUDIT_RECORD_CONTENT=true` 可显式开启。原聊天历史与旧审计数据均保留，不能宣称已删除或全面匿名化。公共报告只保留脱敏结果，不提交原始记录、JWT 或 API Key。

## 普通聊天断线恢复

前端以 `done` 确认本轮收全。读流失败或提前结束时，保留正文并显示「重试本轮」。点击后向原 SSE 端点提交同一会话、同一 `clientRequestId` 和完整的原请求体。已完成的请求重放原消息编号、正文和业务卡片，处理中保留原气泡，失败的请求领取新执行标识后重新执行。

重试入口保存在当前聊天页，适用于当前会话的最新一轮。用户可以直接发新一轮，旧气泡保留中断提示。刷新后可以从历史查看已保存的消息。订单取消确认仍使用独立的动作编号和只读核验接口。

确定性业务结果先保存，再发送正文和卡片。流式模型回答在生成完成后保存，然后发送 `done`。升级时先完成 Flyway 迁移至 V19。切换应用前让旧版聊天流结束，确保请求按执行标识提交，且会话能记录当前业务事件的引用。

## 会话事件

文字、卡片和用户点选按同一格式组织。登录用户的事件存入 MySQL，访客的事件存入 Redis。SSE 的 `done.events`、重放和历史接口从同一份回复生成事件编号。旧版消息的卡片也能在历史中展示。

会话保存当前订单、商品和比较状态所指向的回复。点选订单和比较候选时，后端读取当前事件，并在保存回复时核对会话版本。卡片点选的有效期是 30 分钟。登录用户可以在同一会话里继续问已经确认的商品和订单，后台会重新查库。升级前产生的待选卡片需要重新发起查询或比较。

## 短期记忆

模型按需读取同一会话的摘要和近期完整轮次。窗口最多 10 轮，并限制历史文本长度。超出预算时优先保留最近 6 轮，将较早已提交的轮次写入摘要。摘要记录最后覆盖的 `coveredThroughEventId`，更新时校验旧游标。摘要失败时保留旧摘要和游标，本轮使用预算内的近期对话。点卡和精确编号直达业务代码时无需组装模型上下文。

登录用户的摘要存 MySQL。访客的摘要及对应事件存 Redis，摘要随访客会话过期。模型从历史理解目标和限制，商品规格、订单状态和候选权限以本轮业务查询为准。

## 多商品比较

商品路由一次提取有序目标列表，MySQL 逐项核对 SKU、型号、容量和地区。需要澄清时，`comparison_selection_required` 带已确认商品和逐项候选。比如要比较 10 款、已确认 8 款，用户可补充其余两款，也可先比较已确认的 8 款。

聊天支持比较 2–10 款同类别商品，独立比较页支持 2–3 款。会话按比较编号和版本验证 `comparisonSelection`，用于选择候选、补充型号或先比较已确认的商品。部分比较后仍可继续补充，候选与对比表都支持历史展示和同请求重放。

有效的模型计划区分查询、新建比较、追加和替换。追加只解析新增目标，替换使用当前清单的序号。多商品查询沿用同一套候选确认，按提及顺序展示已核验的目录信息。

模型不可用时，规则按明确列出的商品逐项匹配目录。查不准的商品保留为待确认，已确认的商品可以继续比较。

订单工具支持按候选位置查询多笔订单，以及按本轮商品或当前清单的已确认商品筛本人订单。上个自然月按北京时间计算。多订单详情只读状态和物流等数据，取消仍逐笔确认。

## 跨会话偏好

登录客户可以在聊天中明确要求记住自己的品牌、品类或屏幕偏好。例如「以后优先推荐小屏手机」。偏好和来源消息编号随本轮回复一起提交。同一请求重放时只读取原回复。聊天页的「偏好记忆」可以查看、纠正和删除账号偏好，也可以清除浏览记录。

登录客户打开商品详情会记录一次浏览。同一商品在北京时间同一天只计一次，推荐读取近 30 天的品牌和品类浏览记录。推荐优先满足本轮要求，其次按已保存偏好排序，浏览记录用作补充。给他人选购使用本轮条件。购买、物流和退款事实按需从业务表查询。

## 源码阅读入口

- [ChatController](../../apps/serviceflow-server/src/main/java/com/serviceflow/controller/ChatController.java)
- [ChatServiceImpl](../../apps/serviceflow-server/src/main/java/com/serviceflow/service/impl/ChatServiceImpl.java)
- [ChatRequestStore](../../apps/serviceflow-server/src/main/java/com/serviceflow/service/impl/support/ChatRequestStore.java)
- [ChatEventCodec](../../apps/serviceflow-server/src/main/java/com/serviceflow/service/impl/support/ChatEventCodec.java)
- [ConversationMemory](../../apps/serviceflow-server/src/main/java/com/serviceflow/service/impl/support/ConversationMemory.java)
- [CustomerPreferences](../../apps/serviceflow-server/src/main/java/com/serviceflow/service/CustomerPreferences.java)
- [CustomerWorkflow](../../apps/serviceflow-server/src/main/java/com/serviceflow/agent/CustomerWorkflow.java)
- [ProductComparisonConversation](../../apps/serviceflow-server/src/main/java/com/serviceflow/agent/ProductComparisonConversation.java)
- [SseEventWriter](../../apps/serviceflow-server/src/main/java/com/serviceflow/web/sse/SseEventWriter.java)
