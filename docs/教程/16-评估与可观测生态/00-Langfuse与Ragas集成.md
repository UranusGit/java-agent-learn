# 评估与可观测生态集成（Langfuse / Ragas / OpenLLMetry）

> **定位**：本文是对 [教程 15-架构师进阶/10-自我反思与Agent评估] 与 [教程 15-架构师进阶/15-数据飞轮与持续改进] 的深入展开——自研评估之外，业界事实标准工具（Langfuse/Ragas/promptfoo/OpenLLMetry）与 Spring AI Observation 的集成方式，以及"自研 vs 采用"的选型。读者画像：要搭建评估闭环但不想全手写的团队。前置阅读：[教程 11-企业级架构主干/04-工具执行可观测与审计 §评估体系]、[教程 03-WebFlux与响应式编程/06-线程模型与调度器 §OTel 集成]。


## 1. 自研 vs 采用：先回答选型问题

本体系教程 15-架构师进阶/10-自我反思与Agent评估 的手写评估（学习价值），生产选型的对照：

| 维度 | 自研 | Langfuse（观测+评估平台） | Ragas（RAG 评估库） | promptfoo（提示词评估） |
|------|------|--------------------------|--------------------|------------------------|
| 定位 | 完全控制 | Trace/数据集/评估一体 | RAG 专项指标 | 提示词回归测试 |
| 与 Spring 集成 | - | OTLP/OpenAI 兼容代理 | 侧车进程（Python） | CLI/CI 集成 |
| 何时用 | 特殊指标/强合规 | 需要可观测+评估闭环平台 | RAG 深度指标 | Prompt 变更防回归 |
| 代价 | 维护成本 | 引入外部平台 | Python 侧车 | - |

**主流组合**：Spring AI + OpenLLMetry OTel 导出 → Langfuse（观测与数据集）+ Ragas（RAG 离线指标）+ promptfoo（CI 回归）——三层各司其职，全开源可自托管（合规敏感场景的关键）。

## 2. OpenLLMetry / OTel：数据怎么流出去

Spring AI 原生 Observation 已经产出 gen_ai 语义约定的 Span（[教程 03-WebFlux与响应式编程/06-线程模型与调度器 §gen_ai]）。接 Langfuse 只需把 OTLP 指到它（或经 OTel Collector 转发）：

```yaml
# 需在 pom.xml 中添加依赖（OTel 导出器）后配置导出端点
otel:
  exporter:
    otlp:
      endpoint: http://langfuse:3000/otel   # Langfuse 的 OTLP/HTTP 入口
  traces:
    exporter: otlp
# 预期效果: ChatClient/ChatModel/Tool/VectorStore 的 Span 树(教程 03-WebFlux与响应式编程/06-线程模型与调度器)
#          直接出现在 Langfuse 的 Trace 视图中——零代码改动
```

**Trace 关联会话与用户**（Langfuse 数据集质量的关键）：Span 的 session.id/user.id 属性从业务上下文注入（Baggage 传播，[教程 03-WebFlux与响应式编程/06-线程模型与调度器 §Baggage]）。

### 2.5 Langfuse 的核心对象模型（照着它组织评估数据）

用 Langfuse 前先认识它的四个对象——你的数据组织方式将永久围绕它们（官方文档口径，未逐字段 javap 实证，版本演进以官网为准）：

| 对象 | 是什么 | 与本体系概念的对应 |
|------|--------|-------------------|
| **Trace** | 一次完整的请求旅程（根对象） | 一次 Agent 对话/一次任务执行——13 夹观测里的一个 trace |
| **Observation** | trace 内的一步（span：LLM 调用/工具/检索） | 13 夹的 span——Langfuse 复用 OpenTelemetry 的父子结构 |
| **Score** | 挂在 trace/observation 上的评分 | 人工标注分、LLM-as-Judge 分、线上用户反馈——评估数据的载体 |
| **Dataset / DatasetItem / DatasetRun** | 数据集与跑批记录 | 16 夹 02 篇的评估数据集——每次回归跑批是一个 Run |

自托管最小部署（docker-compose 形态，**需引入依赖**：Langfuse Server + Postgres；学习态资源占用约 1-2GB 内存）：

```bash
git clone https://github.com/langfuse/langfuse.git && cd langfuse
docker compose up -d      # 起 server:3000 + postgres;浏览器开 http://localhost:3000 注册
```

数据量级的账（决定要不要自托管）：万级月请求的团队，trace+observation 数据约 1-10GB/月——Postgres 单实例可扛；上去到百万级时再考虑 Langfuse Cloud 或拆库。**评测数据（Score/Dataset）与业务 trace 分库**是它的默认设计，正好接住 02 篇「金标资产防污染」的纪律。

### 2.6 Langfuse 自身的成本治理：观测也是要花钱的

LLM 应用的观测成本会被习惯性忽略——trace 里存着完整 Prompt/Completion 文本（可能带图片 base64），存储增长是 token 增长的直接函数。三个治理旋钮：

| 旋钮 | 机制 | 判据 |
|------|------|------|
| **采样** | OTel 侧按比例导出（parent-based traceidratio），而非全量 | 排障期全量、稳态期 10-20%——但**负反馈命中的会话必须 100% 保留**（采样与反馈标记联动，否则评估集失去最值钱的负样本） |
| **保留期分级** | 生产 trace 30 天滚动清理，评估资产（Score/Dataset/金标）永不过期 | 与 [教程 11-企业级架构主干/06-历史记录持久化与合规 §6.2] 的留存矩阵对齐——trace 是运维数据按运维期留，评测资产是资产按资产管 |
| **大字段剥离** | 图片 base64/超长工具返回在导出前截断或落对象存储换引用 | trace 单条超 1MB 的逐条治理——观测库塞满大字段后查询性能雪崩，症状是"Langfuse 越用越卡" |

## 3. Ragas：RAG 专项指标（侧车形态）

Java 生态没有 Ragas 等价物（RAG 评估的 Python 垄断区）。集成形态是**侧车进程**：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    SA["Spring AI 应用"] -->|"① 导出评估集<br/>(question/retrieved/answer/ground_truth)"| JSON["评估数据集(JSONL)"]
    JSON --> RG["Ragas 侧车<br/>(Python, CI 或定时任务)"]
    RG -->|"② 指标: faithfulness/<br/>answer_relevancy/context_precision/<br/>context_recall"| RES["指标报告"]
    RES -->|"③ 回流"| LF["Langfuse/仪表板<br/>数据飞轮的评估输入(教程 15-架构师进阶/15-数据飞轮与持续改进)"]
```

**四个核心指标的业务含义**（选型必背）：

| 指标 | 测什么 | 什么问题会暴露 |
|------|--------|---------------|
| faithfulness | 答案是否忠于检索内容 | 幻觉（答案编造） |
| context_precision | 检索内容的相关度排序 | 检索质量/重排失效 |
| context_recall | 该检到的是否检到 | 知识库覆盖缺口 |
| answer_relevancy | 答案与问题的相关性 | 答非所问/提示词漂移 |

### 3.1 Ragas 落地前的三个工程质疑（架构师必答）

Ragas 指标表看起来开箱即用，落地前把三个质疑过一遍，避免"评估跑分很热闹、结论不可信"：

1. **它的指标是 LLM-as-Judge 实现**——faithfulness/context_precision 每条都要 LLM 打分：judge 自身的偏差会原样进入指标（判别 prompt 过敏 → faithfulness 系统性偏低）。校准方法：抽 20-30 条人工判一遍，与 Ragas 分数对比一致率，<80% 先调 judge prompt 再用（方法正本见 [教程 16-评估与可观测生态/01-LLM-as-Judge工程化]）
2. **分数波动与显著性**——LLM 打分有随机性：同一批数据跑两遍分数差 ±2 个点是常态。回归判定不能用"分数降了"——用 [教程 16-评估与可观测生态/03-在线实验与AB统计] 的显著性口径，或固定 seed + 多数投票压波动
3. **与自建评估的分工**——Ragas 是"快速起步的通用尺"（上线首周就有分数看），自建评估集（[教程 16-评估与可观测生态/02-评估数据集管理与版本化]）才是"业务的精准尺"。判据：Ragas 分数用于横向看趋势与报警，业务验收结论只用自建金标集出——**通用尺不许出验收结论**

## 4. promptfoo：Prompt 变更的回归测试

```yaml
# promptfooconfig.yaml —— CI 中的提示词回归门禁（接 [教程 05-SpringAI核心机制/02-Advisor链与拦截器 §灰度] 的影子验证）
prompts: [prompts/cs-main-v3.2.txt, prompts/cs-main-v3.3.txt]   # 新旧对照
providers: [deepseek:deepseek-chat]
tests:
  - vars: { question: "如何申请退款" }
    assert:
      - type: contains-any
        value: [退款流程, 7个工作日]
  - vars: { question: "订单 SO-123 状态" }
    assert:
      - type: llm-rubric
        value: "回答引导用户使用订单查询工具，不编造状态"
# 效果: Prompt v3.3 在既有测试集上不劣化 → 允许进灰度
```

## 5. 与数据飞轮的拼装（完整闭环）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    L1["在线: OTel→Langfuse<br/>(Trace/成本/用户反馈)"] -->|"badcase/高价值 trace 样本"| L2["数据集: 生产 trace<br/>筛选→标注→评估集"]
    L2 -->|"评估集 vN"| L3["离线: Ragas+promptfoo<br/>(指标+回归)"]
    L3 -->|"指标报告/回归清单"| L4["改进: Prompt/RAG/模型<br/>(微调决策框架, 教程 20-AIInfra与推理部署/03-微调与数据回流决策)"]
    L4 -->|"新 Prompt/模型版本"| L5["灰度: 教程 05-SpringAI核心机制/02-Advisor链与拦截器<br/>(影子验证=先跑 promptfoo)"]
    L5 -->|"新版本线上 trace"| L1
```

这就是 [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流 §飞轮] 的工具化版本：飞轮的每一环都有标准工具承接，自研部分只剩"业务判断"（什么指标达标、如何改）——**把工程留给工具，把判断留给自己**。

## 适用场景与不适用场景

上面选型表回答"选什么"，这里回答"什么场景才值得选"。

### 适用场景

- 合规敏感团队搭评估闭环：三件工具全开源可自托管，评估数据不出内网
- 已有 Spring AI Observation 基建，想把 gen_ai Span 直通评估平台做 Trace 级数据集（§2 零代码路径）
- RAG 服务需要 faithfulness/context_recall 这类检索专项指标（Java 侧无等价物，Ragas 侧车）
- Prompt 高频迭代需要 CI 回归门禁（promptfoo 进流水线，接教程灰度的影子验证）

### 不适用场景

- 原型探索期：随手 20 条 + 脚本评估就够，三件套的平台化运维是过早优化
- 强合规环境却用 SaaS 版 Langfuse：评估数据（含用户对话）出域，必须自托管或改自研
- 进程内实时评估（如单请求的即时质检）：Ragas 是 Python 离线侧车，进程内用 Spring AI 自带 Evaluator（见 [01-LLM-as-Judge工程化 §5]）

## 6. 陷阱

| 陷阱 | 纠正 |
|------|------|
| 平台替代思考 | Langfuse 给数据，"改什么"仍是人的判断 |
| 评估集污染 | 生产 trace 直接当评估集→用当前答案自我验证；需人工标注金标子集 |
| Ragas 指标迷信 | LLM-as-Judge 的指标本身有偏差（[教程 11-企业级架构主干/04-工具执行可观测与审计 §Judge 偏差]），趋势比绝对值有用 |
| 侧车无人维护 | Python 侧车进 CI 与告警体系，别做"一次性脚本" |
| 双写 Trace（OTel+SDK 手动） | 二选一（[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]） |

## 7. 总结

| 概念 | 一句话 |
|------|--------|
| 组合拳 | OpenLLMetry→Langfuse（在线）+ Ragas（RAG 离线）+ promptfoo（回归） |
| 零代码观测 | Spring AI 原生 OTel Span 直通 Langfuse |
| 四指标 | faithfulness/precision/recall/relevancy 各暴露一类问题 |
| 飞轮工具化 | 工程环节用工具，业务判断留给自己 |

### 合上书自测

1. OpenLLMetry 路线下接 Langfuse 为什么零代码改动？是 Spring AI 的哪一层机制产出了 gen_ai 语义 Span？
2. Ragas 四个核心指标各暴露哪类问题？faithfulness 与 context_recall 的测点差在哪（一个管答案、一个管检索）？
3. "评估集污染"陷阱的成因是什么？为什么生产 trace 直接当评估集等于用当前答案自我验证？
4. Ragas 侧车进程要进 CI 与告警体系——为什么"一次性脚本"形态的侧车是陷阱？
5. 双写 Trace（OTel 导出 + SDK 手动埋点）为什么必须二选一？

**下一站**：工具给的是"能评"，评得可信是另一门工程——裁判的偏差与校准见 [01-LLM-as-Judge工程化]。

## 参考来源

- [Langfuse 官方文档（自托管/OTel 集成）](https://langfuse.com/docs)
- [Ragas 官方文档（RAG 评估指标）](https://docs.ragas.io/)
- [promptfoo 官方文档（提示词回归测试）](https://www.promptfoo.dev/docs/intro/)
- [OpenLLMetry（traceloop，OTel 语义约定扩展）](https://github.com/traceloop/openllmetry)
- [OpenTelemetry OTLP 协议规范](https://opentelemetry.io/docs/specs/otlp/)
