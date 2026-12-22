# ai-orchestrator

LiteTask 多 Agent 系统（Demo A）。Python + FastAPI，单容器、可多副本，经 Gateway 对外提供服务。
设计依据：《LiteTask Agent 系统 · 本阶段开发说明》，下文“文档 x.x”均指该文档的章节。

## 核心原则

代码只实现**机制**，配置负责**选用机制和填写参数**（文档 4.5）。

- 新增业务 API 给 AI 用：只改 `config/tools.yaml`，在 `config/schemas/tools/` 加输入 schema，再把它加进某个 Agent 的白名单。
- 新增 Agent：只改 `config/agents.yaml`，提供 prompt 文件和输出 schema。
- 需要新机制（新的连接方式、新的确认人规则、新的决策方式等）：在对应插件点加一个实现类，主流程代码不动。
- 启动时严格校验配置：未知字段、引用不存在的 Tool / Agent / 服务、引用未实现的插件，一律拒绝启动。

## 目录

```
ai-orchestrator/
├── config/                     外部配置，部署时以 volume 挂载
│   ├── runtime.yaml            全局插件选择（身份、决策器、上下文策略、Billing）
│   ├── services.yaml           下游服务地址与出站认证方式
│   ├── tools.yaml              Tool 登记：请求模板、响应映射、依据提取、确认规则
│   ├── agents.yaml             Agent 登记：prompt、Tool 白名单、输出 schema、模型角色、上限
│   ├── modes.yaml              请求模式
│   ├── models.yaml             模型角色 → 具体模型
│   ├── budget.yaml             Runtime Budget
│   ├── prompts/                prompt 文件，文件名带版本号
│   └── schemas/                Tool 输入与 Agent 输出的 JSON Schema
├── src/ai_orchestrator/
│   ├── main.py                 入口与启动顺序
│   ├── container.py            装配：按配置名字实例化插件，连接所有组件
│   ├── plugins.py              内置插件清单；外部插件经 runtime.yaml 的 plugin_modules 加载
│   ├── settings.py             环境变量
│   ├── core/                   注册表、配置模型与校验、错误码、日志、traceId
│   ├── contracts/              对外契约：API、SSE 事件、ai.usage.recorded、AgentTask/AgentResult
│   ├── api/                    HTTP 接口（文档 6.1）
│   ├── identity/               入站身份【插件点 identity_provider】、项目权限检查
│   ├── orchestration/          状态机、Runtime Budget、意图识别、汇总、决策器【插件点 planner】
│   ├── agents/                 通用执行器、调度、钩子【插件点 agent_hook】、运行方式【插件点 deployment】
│   ├── tools/                  Tool Runtime、连接器【插件点 connector】、出站认证【插件点 outbound_auth】、
│   │                           响应映射、依据提取、文案模板
│   ├── actions/                写操作确认、确认人规则【插件点 approver_policy】
│   ├── model_gateway/          LiteLLM 封装、四类 token 归一化
│   ├── context/                会话历史【插件点 context_strategy】
│   ├── billing/                BillingPort【插件点 billing】，Demo A 为 noop
│   ├── usage/                  用量记录与汇总上报
│   ├── streaming/              SSE 事件写入 Redis Stream、读取推送
│   ├── persistence/            7 张表、Redis 键、仓储
│   ├── messaging/              outbox、RabbitMQ
│   └── discovery/              Nacos 注册
├── migrations/                 Alembic（首个迁移用 autogenerate 生成后人工核对）
└── tests/
```

## 插件点一览

| 插件点 | 选择位置 | Demo A 实现 | 以后可能新增 |
| --- | --- | --- | --- |
| identity_provider | runtime.yaml | gateway_headers | 双令牌 |
| planner | runtime.yaml | llm | 规则路由、混合 |
| context_strategy | runtime.yaml | truncate | 摘要压缩 |
| billing | runtime.yaml | noop | 真实 Billing 客户端 |
| connector | tools.yaml 每个 Tool | http | MCP、带 API Key 的第三方系统 |
| outbound_auth | services.yaml 每个服务 | forward_user_headers | 服务令牌、API Key |
| approver_policy | tools.yaml 每个写工具的 confirm_by | SELF | 按角色审批（需配套“待我审批”页面） |
| agent_hook | agents.yaml 每个 Agent 的 hooks | 无 | 风险规则预计算等 |
| deployment | agents.yaml 每个 Agent | in_process | 独立 worker |

新增实现：写一个类，用对应注册表的 `register("名字")` 装饰；内置实现在 `plugins.py` 加一行，外部包在 `runtime.yaml` 的 `plugin_modules` 登记。

## 当前状态

已实现并有测试：配置模型与严格校验、插件注册表、状态机、Runtime Budget、四类 token 归一化、
响应映射、依据提取、文案模板、上下文截断、Gateway 请求头身份、项目权限检查、SELF 确认规则、noop Billing、HTTP 连接器、
Tool Runtime 主流程、SSE 事件写入、数据表定义、API 路由、后台任务管理。
模块之间的全部接口（含仓储方法签名、插件构造约定）已定死，mypy 检查通过。分工见根目录《多Agent系统开发指南》第 9 节。

待实现（函数体为 `NotImplementedError`，文档字符串写明了要求）：Orchestrator 主循环、意图识别、LLM 决策器、
通用 Agent 执行器、汇总、SSE 读取与续传、写操作确认服务、仓储 SQL、用量记录与上报、outbox 发送、Nacos 注册、
模型消息转换与流式调用。

```bash
pip install -e ".[dev]"
pytest      # 单元测试，包括“仓库里的配置能通过启动校验”
mypy        # 类型检查：模块之间的调用和接口定义对不上时会报错，提交前必须通过
```

## 还需要改动的现有文件（尚未改）

本目录只新增文件，没有改动 demo 原有文件。接入时还需要：

1. **gateway-service**：`application.yml` 在 `ai-service` 路由之前加一条路由，`uri: lb://ai-orchestrator`，
   匹配 `/api/v1/ai/requests/**`、`/api/v1/ai/actions/**`、`/api/v1/ai/conversations/**`。
2. **docker-compose**：新增 `ai-orchestrator` 服务。不映射宿主机端口；不写 `container_name`（否则无法 `--scale`）；
   挂载 `config/`；新建 `litetask_ai` 库和账号；billing 以 profile 占位。
3. **Java ai-service**：新增内部接口 `POST /internal/api/v1/rag/projects/{projectId}/search`，包一层 `RagSearchService.search`，
   **只检索、不调用聊天模型**。注意现有 `search()` 返回的 `RagSourceResponse` 只有 sourceType、sourceId、chunkIndex、title、score，
   **没有段落内容**；新接口必须把段落文字一起返回（字段名 snippet），否则 Knowledge Agent 无法回答。
   返回字段需与 `tools.yaml` 中 `search_documents` 的 `citation`（sourceId、title、snippet）对齐。
4. **前端**：AI 栏接入 `frontend/src/features/agent-system/`；任务依据链接 `/projects/{projectId}/board?issue={id}`
   需要看板页支持按 `issue` 参数打开任务弹窗。

## 已知待定

- 编排任务运行在某一个副本的内存里；副本崩溃时请求会停在 RUNNING，由 `run_stale_request_sweeper` 兜底标为 FAILED。
- 检索时 ai-service 会调用一次向量模型（默认本地 Ollama），这部分用量不在我们的 usage_records 里；换成付费云端模型时再补。
- 写工具的确认文案里，`stateName`、`assigneeNames` 由 LLM 提供，可能与实际不符；以后改为确认前由服务端按 id 查名称。
- 错误码取值、`data_path` 等响应路径需对照 demo 实际返回逐个核对。
- 首选 / 备用模型、Budget 初始值、待确认动作过期时间、决策方式见文档 9.2。
