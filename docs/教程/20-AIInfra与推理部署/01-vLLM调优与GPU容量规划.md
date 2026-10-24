# vLLM 调优与 GPU 容量规划

> **定位**：[教程 20-AIInfra与推理部署/00-vLLM推理服务与SpringAI集成] 讲了"怎么跑起来"，本文讲"怎么跑得好、跑多少卡"——PagedAttention 与连续批处理的机制拆解、吞吐-延迟权衡的关键参数（显存利用率/前缀缓存/并行度）、**模型量化的方式、代价与准入评估**、**QPS→卡数的容量公式与算例**、基准测试方法、Spring AI 侧的配合参数。兑现 [教程 15-架构师进阶/18-多模型协作与供应策略] 审计点名的"GPU 容量规划"缺口。本次增量补 §4「MoE 与稀疏激活：容量账要重算」——总参数与激活参数是两个数，显存、并行、负载、路由四本账全部改写。
>
> **读者画像**：自建推理（[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §6] 自建 vs 商用决策已定）需要压榨单卡吞吐、或要回答"这套 QPS 要买几张卡"的工程师/架构师。
>
> **前置阅读**：[教程 20-AIInfra与推理部署/00-vLLM推理服务与SpringAI集成]；[教程 15-架构师进阶/18-多模型协作与供应策略 §7]。
>
> **版本基准**：vLLM 0.9+/1.x（参数名以所引版本文档为准，演进较快）；GPU 以 A100/H100/L40S/4090 家族讨论。


## 1. 机制回顾：钱都花在哪了

[00 篇] 已给概念，这里按"调优视角"重排三件套：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph TB
    subgraph MEM["显存账本（单卡 80GB 例）"]
        M1["模型权重<br/>（7B-FP16 ≈14GB / 70B-FP16 ≈140GB→需多卡或量化）"]
        M2["KV Cache（大头变量）<br/>PagedAttention 分页管理，按需增长"]
        M3["激活与碎片<br/>（Paged 后碎片<4%）"]
    end
    subgraph PERF["吞吐的两个引擎"]
        E1["PagedAttention<br/>KV 分页 → 显存利用率↑ → 并发序列↑"]
        E2["Continuous Batching<br/>序列完成即插入新请求<br/>（不等整批结束）"]
    end
    MEM -.->|"剩余显存决定<br/>max_num_seqs 上限"| PERF

    style M2 fill:#fff9c4
```

**核心认知：推理吞吐的瓶颈几乎总是"能同时养多少并发序列"**，而并发数由（总显存 − 权重 − 激活）能容纳的 KV Cache 决定——一切调优都在这个等式里做文章。

## 2. 参数调优：按目标组织

### 2.1 吞吐优先（离线批处理/评估管道）

| 参数 | 建议 | 机理 |
|------|------|------|
| `gpu-memory-utilization` | 0.90~0.95 | 留给 KV Cache 的比例；留太低浪费卡，太高 OOM |
| `max-num-seqs` | 128~512 | 并发序列上限（受 KV 余量约束，vLLM 会自动调度） |
| `max-num-batched-tokens` | 8192~32768 | 单步 prefill 预算；越大吞吐越高、首响延迟越抖 |
| 量化 | AWQ/GPTQ INT4 或 FP8（H 系原生） | 权重变小 → 同卡塞更多 KV；质量损失先评估——完整展开见 §3 |

### 2.2 延迟优先（在线交互/Agent 对话）

| 参数 | 建议 | 机理 |
|------|------|------|
| `enable-prefix-caching` | **开** | 共享前缀（System Prompt/工具 Schema，[教程 13-Observation可观测/01-读懂输出：span树与观测生命周期 §5]）的 KV 直接复用——Agent 场景收益极大：同租户同工具集的首 Token 延迟可降 30%+ |
| `chunked-prefill` | 开 | 长 prompt 的 prefill 与 decode 交错，避免长输入阻塞在线 decode |
| `max-num-batched-tokens` | 适度调小 | 在线流优先响应平滑 |
| speculative decoding | 草稿模型可用时开 | 小模型起草大模型校验，decode 提速（接受率决定收益） |

### 2.3 推测解码：什么时候值得开

§2.2 参数表里 speculative decoding 那一行写着"草稿模型可用时开"——值得追问一句：**可用 ≠ 值得开**。它是两张参数表里最容易被当成"免费加速"开错场景的一项，本节把这行展开成可执行的判断。

**机制**：推测解码（speculative decoding）= 让一个"草稿方"先连猜几个 token，主模型把这串草稿塞进**一次前向**里并行校验。走一遍循环：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["当前已确认前缀"] --> B["草稿方连猜 K 个 token<br/>（ngram / eagle3 / mtp）"]
    B --> C["主模型一次前向<br/>并行校验 K 个草稿"]
    C --> D{"从左到右逐个比对：<br/>草稿与主模型采样一致？"}
    D -->|"一致：整段收下"| E["接受长度 = 命中数 + 1<br/>一次前向前进多个 token"]
    D -->|"第一个不一致处"| F["截断：只收前面的<br/>丢弃其后草稿"]
    E --> B
    F --> B
    style D fill:#fff9c4
```

1. 草稿方（独立的小草稿模型，或主模型自带的草稿头）从当前位置连猜 K 个 token；
2. 主模型对"已确认前缀 + K 个草稿"做**一次**前向，并行得到每个草稿位置的判定；
3. 从第一个与主模型采样结果不一致的草稿处截断，猜对的整段收下——一次前向前进多个 token；
4. 从截断点回到第 1 步，如此往复。

每步前进的 token 数从 1 变成"平均接受长度"，decode 提速倍数 ≈ 平均接受长度（另有 prefill 调度与校验的少量开销）。**接受率决定一切**：草稿猜得准就是纯加速，猜不准就是白烧校验算力。与 §3 的量化不同，标准拒绝采样在数学上保持输出分布（vLLM 官方文档论证"理论无损，硬件数值精度除外"）——**它不改变输出质量，只改变速度**（浮点级数值抖动存在，但非语义性劣化），因此不需要 §3.3 式的金标准门禁，收益/代价是一本纯性能账。

**配置现行形态**：新版 vLLM 把推测参数统一收进一个 JSON 块（旧的 `--speculative-model`/`--num-speculative-tokens` 散装旗标已弃用；YAML 配置文件里写嵌套映射而非转义 JSON 串，[官方 Speculative Decoding 文档](https://docs.vllm.ai/en/latest/features/speculative_decoding.html)）：

```bash
# 示例（以所引 vLLM 版本 `vllm serve --help` 为准）
vllm serve /models/qwen3-32b \
  --speculative-config '{"method": "ngram", "num_speculative_tokens": 4}'
```

三个免训练/低门槛方法怎么选（完整方法清单还含 draft_model/suffix 等更多档，见官方文档）：

| 方法 | 草稿方是什么 | 额外开销 | 接受率什么时候高 |
|------|-------------|---------|----------------|
| `ngram` | 无模型——在当前上下文里做 n-gram 匹配（prompt lookup decoding），匹配上的续写直接当草稿 | **零**：不加载第二个模型 | 输出大量复用输入文本的任务：改写、摘要、代码编辑 |
| `eagle3` | 特征级草稿头：吃主模型多层中间特征做预测（多层融合 + training-time test，[EAGLE-3 论文](https://arxiv.org/abs/2503.01840)），不需要拷贝主模型的 embedding 层 | 一个小草稿头权重（社区有预训练版，如 RedHatAI speculator 系列） | 通用文本生成里追求高接受率的首选 |
| `mtp` | 主模型自带的"多 token 预测"头（DeepSeek-V3、GLM-4.5、Qwen3 系等原生附带；vLLM 逐模型家族支持，以所引版本支持列表为准） | 头随主模型发布，无需另找草稿模型 | 模型家族原生支持 MTP 时；官方口径 `num_speculative_tokens: 1` 起步 |

草稿深度 K（`num_speculative_tokens`）别贪大：K 大了单步校验算力浪费多、K 小了"接受长度"上不去，官方各方法示例的取值（ngram 4、eagle 2、mtp 1）都比直觉保守——从示例值起步，按接受率指标调。

**收益边界（本节真正要带走的工程判断）**：

- **"2~6×"是低并发单流的量级参考，不是承诺值。** EAGLE-3 论文报最高 6.5×，但同篇也报出 batch size 64 时 SGLang 吞吐增益只剩 1.38×——**高并发收益收窄是规律而非意外**：batch 一大，每步校验挤占的正是 batch 本来要用的算力。vLLM 官方对推测解码的定位原话就是"中低 QPS、访存受限负载下的 inter-token latency 优化"，选型表对模型类方法（EAGLE/MTP/草稿模型）在 High QPS 列给出的收益等级也普遍低于 Low QPS 列。旧版参数 `disable_by_batch_size`（batch 超过阈值自动关停推测）就是为这条边界设计的回退门——新版此思路演进为 Dynamic/Adaptive 一类动态档（以所引版本 `vllm serve --help` 为准）。
- **Agent 在线流量恰是反甜点区。** 工具调用的短输出跑不满"接受长度"的复利（生成几个 token 就拐进工具执行），高并发又把收益收窄——两头都踩在差的那一格。
- **怎么判：按 §2.1/§2.2 的框架落位，用 §6 的压测证实。** 推测解码是"**延迟优先 + 低并发 + 长生成**"的杠杆——落点是离线批处理与评估管道（§2.1 口径）里的长文本生成环节；在线 Agent 池（§2.2 口径）默认不开，除非压测证明该实例池长期运行在低并发区。开之前先跑一组梯度压测（`benchmark_serving` 逐档扫 request-rate），确认增益曲线在自己的流量分布上仍立得住。

一句话对照——**值得开**：离线评估/批处理管道的长生成、改写摘要类低并发服务、单用户本地部署；**不值得开**：高并发在线 Agent 池、短输出工具调用流量、显存余量吃紧的实例（下一行的账）。

- **容量影响**：草稿方也占显存——回到 §1 的显存账本，这是一笔新增固定开销，直接压缩 KV Cache 余量，并发上限随之下降；eagle3/mtp 的"头"比整只草稿模型小得多，这是头类方法在容量账上的优势。
- **两个部署门**：MoE 模型 + TP≥2 时需 `--enable-expert-parallel`（推测配置继承目标模型的专家并行设置）；DeepSeek 系 MTP 需 `--trust-remote-code`。
- **开了之后怎么确认赚了**：vLLM 提供逐请求接受率指标（spec decode acceptance metrics），配合 §7 的 Prometheus 埋点看"平均接受长度"——接受率持续上不去就关掉，别恋战。
- **Spring AI 侧视角（一句话点破）**：推测解码是**纯引擎启动参数**——Spring AI 零 API，`extraBody` 也传不了（它不是请求字段，是 serve 进程的启动配置），应用层完全无感知；生效与否只能从延迟观测（TPOT/TTFT 前后对照，§7）里看出来。**别在应用侧配置里找它的开关。**

### 2.4 权衡曲线（经验形态）

| 配置 | TTFT | 单流 TPOT | 总吞吐 |
|------|------|-----------|--------|
| 小 batch 上限（在线专用） | 低 | 低 | 低 |
| 大 batch + chunked prefill | 中 | 中 | 高 |
| 大 batch 无 chunked + 长输入 | 高（被 prefill 排队） | 中 | 高 |

没有"两全"——**用两个实例池分流**（在线小 batch / 离线大 batch，[教程 11-企业级架构主干/13-模型路由与降级] 模型路由思想平移到实例层）。

## 3. 模型量化：方式、代价与评估

§2 的参数表里，量化是唯一"动的是权重本身"的参数——它跨过了调参边界、进入"换模型"领域，质量后果不能沿用调参直觉，值得独立一节。本节是对 §2.1 表格量化行与 §10 误区 4（"量化不评估直接上"）的展开，不重复造轮子。

### 3.1 主流方式的机制区分

| 方式 | 一句话机制 | 位宽形态 | vLLM 启动示例 | 硬件要求 | 相对质量风险 |
|------|-----------|---------|--------------|---------|------------|
| **GPTQ** | 训练后量化（PTQ）：基于近似二阶信息的逐层误差补偿，把权重压到低比特 | 权重 INT4、激活 FP16（weight-only） | `--quantization gptq` | 无特殊要求 | 中 |
| **AWQ** | 激活感知量化：按激活分布找出"显著权重"通道做缩放保护，其余压低比特 | 权重 INT4、激活 FP16（weight-only） | `--quantization awq` | 无特殊要求 | 中（生成类任务常略优于 GPTQ） |
| **FP8** | 权重与激活一起压到 8-bit 浮点，由张量核心原生计算——不仅省显存，计算也提速 | 权重+激活均 FP8（W8A8） | `--quantization fp8` | H100/H200/L40S 等原生 FP8 | 低（近无损） |
| **FP4（NVFP4/MXFP4）** | 4-bit 浮点档：权重与激活一起压到 4-bit 浮点，逻辑同 FP8 再降一档；权重由 LLM Compressor 量化产线产出，vLLM 直接 serve | 权重+激活均 FP4（W4A4）；MXFP4 另有 weight-only 形态 | checkpoint 自带 config 直接 serve（LLM Compressor 产出） | **仅 Blackwell**（无对应计算单元的卡只省显存不提速） | 中-高（报告口径 ~2.3× 吞吐近无损；劣化大于 FP8，§3.3 门禁必跑） |
| **INT4（统称）** | 4-bit 位宽档位的统称，常见实现即 GPTQ-Int4 / AWQ-Int4，显存收益最大 | 权重 INT4 | 同上两种 | 无特殊要求 | 五者中最高 |

三个容易混淆的边界：**weight-only（GPTQ/AWQ）只省显存与带宽、不加速计算**——计算仍走 FP16 激活；**FP8 连计算一起降精度**，所以它需要硬件原生支持，收益也是"显存+速度"双份；**INT4 不是独立算法而是位宽**，选 INT4 时真正的决策是"GPTQ 还是 AWQ"。**FP4 与 FP8 同属"连激活一起降"的浮点档**——逻辑相同、位宽再减半，代价是硬件门槛更硬（仅 Blackwell）与更大的劣化风险，完整展开见 §3.5。另有一条生态线：GGUF（llama.cpp/K-quants）是 [教程 20-AIInfra与推理部署/04-Ollama本地模型部署与SpringAI集成] 所在的本地部署生态的量化格式，与 vLLM 的服务端量化是两条路线，不要混用。

### 3.2 代价：Agent 场景的两个特有关切

通用规律一句话：量化扰动采样分布，任务级影响**极不均匀**——闲聊摘要几乎无感，"逐 token 精确"类任务最敏感。而 Agent 恰好把最敏感的两类任务放在主路径上：

**关切一：中文任务。** 各开源模型量化版的公开发布指标多以英文 benchmark 为准，量化噪声对不同语言 token 分布的影响并不均匀——中文高密度字符级 token 对扰动的敏感度通常更高，**英文 benchmark 的"基本无损"不能平移到中文任务**。这是"信 benchmark 不如信自己的金标准集"的推理侧版本。

**关切二：结构化输出与工具调用（Agent 特有）。** JSON mode 的合法性依赖引号/花括号/逗号这类高精度 token 的采样一致性；工具调用要求函数名与参数枚举值逐字正确。量化后，**JSON 合法率、字段完整性、工具名命中率都可能劣化**——这三个恰恰是 Agent 的命门指标（[教程 18-调优实战与方法论/02-环节体检：五环节指标与判病阈值] 的工具环节体检指标）。一个必须点破的误区：vLLM 的受限解码（guided decoding，`guided_json`，新版演进出 structured outputs 系参数名，以所引版本文档为准）能在**语法层**强制合法 JSON，但它治不了"字段值质量差、选错工具"——**别把受限解码当量化劣化的遮羞布**。

### 3.3 准入评估：金标准集量化前后对照

方法直接复用 [教程 15-架构师进阶/10-自我反思与Agent评估] 的金标准问题集与回归门禁——量化版和 FP16 基线跑**同一份题、同一套采样参数**，只变量化这一个变量：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    A["金标准问题集<br/>（FP16 基线成绩已在册）"] --> B["量化版同集重跑<br/>（同 GPU/同 vLLM 版本/同采样参数，只变量化）"]
    B --> C{"三项指标逐一对照：<br/>① JSON 合法率（解析+schema 校验）<br/>② 工具调用成功率（函数名+参数枚举命中）<br/>③ 业务任务分（Evaluator 打分）"}
    C -->|"三项劣化均 ≤ 门禁<br/>（如 ≤1~2 个百分点）"| D["准入：按任务分级路由<br/>关键路径留 FP16，批量与便宜档走量化"]
    C -->|"任一超线"| E["回退：精度升一档重测<br/>（INT4 → FP8 → FP16 基线）"]
    E --> B
    style C fill:#fff9c4
```

三条纪律：**指标必须是上面三个 Agent 命门，不是通用困惑度**（困惑度降 0.5 看不出 JSON 合法率掉了 8 个百分点）；**评估集与量化候选之间无泄漏**（评测集治理见 [教程 15-架构师进阶/10-自我反思与Agent评估] §评测集资产管理）；**结论绑定参数集**（位宽+量化实现+采样参数），换任何一个都要重跑对照——这与 §6 基准测试的对照表纪律是同一条。

### 3.4 量化与成本帕累托：排在哪里、排不进哪里

[教程 18-调优实战与方法论/06-架构调优] 的成本-效果帕累托排序把候选手段按"预期收益 ÷ 投入"排座次，量化降档在这个座次上位置特殊：

- **它是改动半径最小的一档**——不训练、不动管线、服务级换一个权重文件，投入约等于一轮 §3.3 评估；收益侧是显存账本直接改写（§1：权重减半 = 同卡 KV 余量翻倍 ≈ 并发上限近似翻倍），并同步改写 §5 容量公式的"单卡吞吐"供给参数。
- **它又是收益上限有限的一档**——量化解决"跑得下、跑得快"，不解决"答不对"。当 [教程 18-调优实战与方法论/02-环节体检：五环节指标与判病阈值] 把病判在"模型能力不足"环节时，量化降档不入选（那是升维问题，走 05-架构调优的调优阶梯）；判在"容量不够、成本超支"时，量化才进候选池。
- **帕累托最优常是"两档并存+分级路由"而非"全量一刀切"**：FP16 档与量化档都部署，关键路径（结构化输出/工具调用密集的会话）路由到 FP16，批量任务与便宜档路由到量化版——这正是 [教程 11-企业级架构主干/13-模型路由与降级] 的模型路由思想在"同模型不同精度档"上的应用，成本归因照常走 [教程 11-企业级架构主干/08-成本治理与Token计量] 按档计量。

### 3.5 2026 增量：FP4 档、KV cache 量化与量化产线

§3 的骨架——方式对照（§3.1）、门禁（§3.3）、帕累托与分级路由（§3.4）——不因时间失效；2026 年的推理栈在这骨架上多了三块拼图：一档新位宽（FP4）、一个 §3 一直没动的显存大头（KV Cache 量化）、一条把量化从"一次性准入实验"变成"常设产线"的官方工具链。逐块补上：

**FP4 档（NVFP4/MXFP4）——Blackwell 原生的 4-bit 浮点**

- **硬件前提是硬门槛**：NVFP4 是随 NVIDIA Blackwell 架构引入的 4-bit 浮点编码（[llm-compressor 的 W4A4 FP4 示例文档](https://docs.vllm.ai/projects/llm-compressor/en/latest/examples/quantization_w4a4_fp4)），W4A4 在 Blackwell 张量核心上原生计算；Hopper/Ampere 没有对应计算单元——FP4 在那类卡上退化成"只省显存不省算力"，吞吐故事不成立。选型先看卡代。
- **收益口径**：公开报告 ~2.3× 吞吐、近无损——第三方基准量级参考：数据中心 Blackwell 大 batch 报 ~2.3×；消费级 Blackwell（RTX PRO 6000，Qwen3-32B）实测 ≈2× BF16 且无可测精度损失（[Jarvislabs 实测](https://jarvislabs.ai/blog/nvfp4-rtxpro-6000)）。量级参考，不是承诺值。
- **两条形态分工**：NVFP4 主打"Blackwell 上的吞吐档"；MXFP4 主要服务**预量化模型**——gpt-oss-120b 这类官方直接发布 MXFP4 权重的模型开箱即用；用 ModelOpt 自己产出 MXFP4 checkpoint 再 serve 则有已知坑（vLLM 加载不了部分 ModelOpt MXFP4 配置，[issue #35528](https://github.com/vllm-project/vllm/issues/35528)——用前先查该 issue 现状与替代路径）。
- **准入纪律不豁免**：FP4 劣化大于 FP8，**§3.3 金标准集三指标门禁（JSON 合法率/工具成功率/业务任务分）对 FP4 必须完整重跑**，不能引用 FP8 的结论顺延——"近无损"是报告口径，你自己的任务集才是判据（§3.3 "结论绑定参数集"的同一纪律）。

**KV Cache 量化——§1 显存账本里那个大头的直接杠杆**

- §3 开篇说量化"动的是权重"，但 §1 的账本里 KV Cache 才是大头变量——它自己也能量化：`--kv-cache-dtype fp8` 把每个 KV 数值从 FP16 的 2 字节压到 FP8 的 1 字节，**同预算可容纳 token 数近似翻倍 → 并发上限近似翻倍**，效果等价于一次"不动权重的 §3.4 降档"（[vLLM 量化 KV Cache 文档](https://docs.vllm.ai/en/latest/features/quantization/quantized_kvcache/)）。
- **编码选择**：`fp8`（默认 scales=1.0，即 e4m3 语义）为主——e4m3 尾码 3 位比 e5m2 的 2 位精确，e5m2 用精度换动态范围，KV 场景常规选 e4m3；另有显式取值 `fp8_e4m3`/`fp8_e5m2`，以所引版本文档为准。
- **质量纪律照旧**：KV 精度劣化随上下文变长累积，**长上下文任务单独过 §3.3 门禁**；滑动窗口这类对 KV 量化敏感的层可用 `--kv-cache-dtype-skip-layers` 豁免（指定层保留原精度，其余层照常量化）。
- **与其它手段正交可叠加**：权重量化管权重、KV 量化管激活驻留、分层卸载管"放不下的挪出去"——分层卸载见 20 夹 KVCache 分层卸载与跨实例共享篇。

**量化产线——LLM Compressor 把量化从实验变成常设工序**

[LLM Compressor](https://docs.vllm.ai/en/latest/features/quantization/llm_compressor/) 是 vLLM 官方压缩库：FP8/INT8/INT4/NVFP4/MXFP4 各档、AWQ/GPTQ 等算法、KV cache 量化校准一把抓，产出 compressed-tensors 格式 checkpoint 供 vLLM **直接 serve**。官方 INT4 教程即标准四步工序（[INT4 W4A16](https://docs.vllm.ai/en/latest/features/quantization/llm_compressor/int4/)）：装 `llmcompressor`（与 vLLM 分环境）→ 备校准集（512 条起步，贴近部署分布）→ `oneshot(...)` 按 recipe 量化并保存 → vLLM 加载 + `lm_eval` 验收。整条产线的样子：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    SRC["HF 上的 FP16/BF16 权重"] --> LC["llmcompressor oneshot<br/>校准集 + 量化 recipe<br/>（FP8/INT4/FP4，AWQ/GPTQ）"]
    LC --> CKPT["量化 checkpoint<br/>（compressed-tensors 格式<br/>自带量化 config）"]
    CKPT --> SERVE["vllm serve<br/>启动零参数<br/>（或 --quantization fp8）"]
    SERVE --> GATE{"过 §3.3 门禁了吗"}
    GATE -->|"过"| ROUTE["进模型路由表<br/>成为 §3.4 分级路由的一档"]
    GATE -->|"不过"| UP["精度升一档重产<br/>（INT4 → FP8 → FP16）"]
    UP --> LC
    style CKPT fill:#fff9c4
```

**与 §3.4 分级路由的衔接：切档 = 改路由条目，代码零改动**

- OpenAI 兼容协议里"档"就是一个模型名——FP16/FP8/FP4 多档并存（§3.4 帕累托结论）时，应用层切量化档 = **改路由条目/模型名**：Spring AI 侧改 `OpenAiChatOptions` 的 model 字段或路由表条目即可（本地 javap spring-ai-openai-2.0.0 实证：`getModel(): String` 与 `getExtraBody(): Map<String,Object>` 透传通道都在——但切档连 `extraBody` 都用不上，改 model 就够）。
- 产线化的意义：量化从"一轮准入实验"变成"产线批量产出 + 路由表指一下"，§3.4 的"两档并存"由此才真正运维得起。

**档位决策 2026 口径（一句话小结）**

| 硬件/场景 | 首选 | 一句话理由 |
|-----------|------|-----------|
| 非 Blackwell（Ampere/Ada/Hopper、L40S） | FP8 首选（Hopper 原生）；显存吃紧走 INT4（AWQ） | 无 FP4 计算单元，FP4 只剩省显存收益 |
| Blackwell（B200、RTX 50 系） | FP8 做基线，FP4 冲吞吐 | W4A4 原生档；FP4 上线前过 §3.3 门禁 |
| 端侧/本地单卡 | GGUF（K-quants） | [教程 20-AIInfra与推理部署/04-Ollama本地模型部署与SpringAI集成] 的本地部署生态线 |

## 4. MoE 与稀疏激活：容量账要重算

§1 的显存账本默认"每个 token 都要过全部权重"。MoE 打破了这个前提：**总参数和每 Token 激活参数是两个数**——买卡按总参数算，算力按激活参数算，两本账混在一起，容量规划必错。

### 4.1 原理：router 选专家，算力只看激活参数

每层把 FFN 换成多个"专家"（每个专家是一个独立 FFN），router 为每个 Token 选 top-k 个专家计算并加权合并。于是有两个参数量：

```
P_active ≈ P_shared + (k ÷ E_routed) × P_routed + P_attention
```

`P_shared` 是共享专家、`P_attention` 是注意力层——它们每个 Token 都要过；只有路由专家是稀疏激活的。几个公开模型的账：

| 模型 | 总参数 | 激活参数/Token | 结构（官方来源） |
|------|--------|----------------|------------------|
| DeepSeek-V3 | 671B | 37B | 每层 1 个共享专家 + 256 个路由专家，每 Token 激活 8 个（[arXiv 2412.19437](https://arxiv.org/abs/2412.19437)） |
| Mixtral 8x7B | 47B | 13B | 每层 8 个专家，每 Token 选 2 个（[arXiv 2401.04088](https://arxiv.org/abs/2401.04088)） |
| Qwen3-235B-A22B | 235B | 22B | Qwen3 两个 MoE 档之一（[arXiv 2505.09388](https://arxiv.org/abs/2505.09388)） |
| Qwen3-30B-A3B | 30B | 3B | 名称即 30B 总参/3B 激活（同上） |

**第一层直觉**：37B 激活 ≠ 37B 显存，671B 的权重一个都不能少。

### 4.2 影响一：显存按总参数买，不按激活参数买

| 模型 | BF16（2 B/参） | FP8（1 B/参） | INT4（0.5 B/参） |
|------|---------------|---------------|------------------|
| DeepSeek-V3 671B | ≈1342 GB | ≈671 GB | ≈336 GB |
| Qwen3-235B-A22B 235B | ≈470 GB | ≈235 GB | ≈118 GB |
| Mixtral 8x7B 47B | ≈94 GB | ≈47 GB | ≈24 GB |

DeepSeek-V3 的 37B 激活参数常被误读成"37B 的卡就能跑"——BF16 光权重就要 1.3 TB，8×H200（8×141 GB）都不够；FP8 才勉强装进 8 卡。**量化对 MoE 的容量意义比对 dense 更大**，因为它压的是"全部专家"这本账。

### 4.3 影响二：EP 与 TP 的组合方式与通信代价

vLLM 的 MoE 层默认走张量并行；要让专家分散到不同 GPU，显式开专家并行（[官方 Expert Parallel Deployment](https://docs.vllm.ai/en/latest/serving/expert_parallel_deployment.html)）：

- `--enable-expert-parallel`：MoE 层改用 EP，而不是 TP；
- **`EP_SIZE = TP_SIZE × DP_SIZE`**（官方公式，自动计算）；
- 层行为：**专家层按全部 EP rank 分片；注意力层在 TP=1 时跨 DP rank 复制，TP>1 时在 DP 组内按 TP 分片**；
- 每个 EP rank 分到 `NUM_TOTAL_EXPERTS ÷ NUM_EP_RANKS` 个专家（官方公式）——所以路由专家数要被 EP 整除；
- 通信后端用 `--all2all-backend` 选：`allgather_reducescatter`（默认，通用）、`deepep_high_throughput`（多机 prefill）、`deepep_low_latency`（decode）等；DeepEP/DeepGEMM 是额外依赖。

官方示例：DeepSeek-V3-0324 在 8×H200/H20 单机上用 `TP=1, DP=8, EP=8`——注意力权重复制 8 份，专家权重切 8 份。**MoE 的并行账不是"TP 加大就行"**：EP 跨机时每个 MoE 层都有 all-to-all，网络带宽和延迟直接进 TTFT/TPOT。

### 4.4 影响三：批量下专家负载不均，热点专家拖慢整批

训练时 router 通常被约束得比较均衡，线上分布却可能高度偏斜。vLLM 提供专家并行负载均衡器 EPLB（`--enable-eplb`），用 `--eplb-config` 调参：`window_size`（默认 1000 步）、`step_interval`（默认 3000 步重平衡一次）、`log_balancedness`（默认 false；指标 = 平均每专家 Token 数 ÷ 最大每专家 Token 数）、`num_redundant_experts`（默认 0）、`use_async`（默认 true）。

代价是显存：冗余专家要装得下，官方公式为 `NUM_MOE_LAYERS × BYTES_PER_EXPERT × (NUM_TOTAL_EXPERTS + NUM_REDUNDANT_EXPERTS) ÷ NUM_EP_RANKS`；**DeepSeek-V3 每 EP rank 加一个冗余专家约 2.4 GB**。显存吃紧时 EPLB 可能不划算——先开 `log_balancedness` 看偏斜，再决定要不要冗余。

### 4.5 影响四：Token 丢弃——vLLM 没有 capacity-factor 参数

这里要纠正一个常见混用：**`capacity factor` / token drop 是训练框架（Megatron-LM、NeMo）的概念，不是 vLLM 的 EP 参数**。vLLM 的 EP 文档与 engine args 中没有 capacity-factor 开关（所引版本实测）；它按 router 的 top-k 路由，不做"每专家容量上限"截断，因此也没有对应的丢 Token 参数。

Megatron-LM 的机制是：`capacity = ceil((Token 总数 × top-k ÷ 专家数) × capacity_factor)`，超出容量的 Token 被丢弃（drop-and-pad；dropless 是训练默认），对应配置项 `moe_expert_capacity_factor` 与 `moe_pad_expert_input_to_capacity`（[Megatron 源码 `get_capacity`](https://github.com/NVIDIA/Megatron-LM/blob/main/megatron/core/transformer/moe/moe_utils.py)）。**在 vLLM 上排容量问题时别找这个开关**；要看的是 §4.4 的负载偏斜与 EPLB 指标。

### 4.6 Dense 与 MoE 的选型判据

| 维度 | Dense | MoE |
|------|-------|-----|
| 权重显存 | ∝ 总参数（=激活参数） | ∝ 总参数（≫激活参数） |
| 每 Token 算力 | ∝ 总参数 | ∝ 激活参数 |
| 小批量延迟 | 稳定、可预测 | 专家分散读取 + all-to-all，抖动大 |
| 大批量吞吐 | 受算力限制 | 专家复用率高，单位 Token 成本更低 |
| 知识面/多语言 | 同参数量下较弱 | 同激活算力下更强 |
| 运维复杂度 | 低 | EP、all-to-all、EPLB、跨机网络 |
| 适合 | 低延迟、小批量、显存受限 | 高吞吐、大知识面、显存充足 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    Q1{"显存装得下<br/>总参数权重？"} -->|"否"| A["先量化 / 多机 EP<br/>或换小模型"]
    Q1 -->|"是"| Q2{"流量形态？"}
    Q2 -->|"大 batch、吞吐优先"| B["MoE + EP + EPLB"]
    Q2 -->|"小 batch、低延迟"| Q3{"能接受 all-to-all<br/>抖动与运维复杂度？"}
    Q3 -->|"否"| C["Dense 更稳"]
    Q3 -->|"是"| B
```

### 4.7 容量公式修正：权重按总参数，KV 按全部注意力层

```
weights_total   = P_total × bytes_per_param
N_gpu          ≥ ceil(weights_total ÷ (HBM × gpu_memory_utilization))
EP_SIZE         = TP_SIZE × DP_SIZE          // vLLM 官方公式
E_routed       % EP_SIZE == 0                // 每个 EP rank 分整数个专家
kv_per_token    = 2 × L_attn × H_kv × d_head × kv_bytes
concurrency    ≈ (HBM × util − weights_per_gpu − activation) ÷ (kv_per_token × avg_seq_len)
```

两个修正点：**① 权重显存按总参数算**，不是激活参数；**② KV Cache 按全部注意力层算，不随激活专家数缩小**——稀疏性只作用在 FFN 专家上，每个 Token 仍要过每一层注意力（DeepSeek 系用 MLA 压缩 KV，那是另一项架构收益）。把 §5 公式里的"单卡吞吐"换成"MoE 实测的单卡吞吐"即可复用原有流程。

算例：DeepSeek-V3 BF16 权重 ≈1342 GB；8×H200 在 0.9 利用率下可用 ≈1015 GB，**装不下**——要么 FP8（≈671 GB，官方示例的 8 卡形态），要么加卡；若上 FP8，剩余显存才轮到 KV Cache 与并发。与 [教程 20-AIInfra与推理部署/05-KVCache分层卸载与跨实例共享] 的分层卸载组合时，先扣权重这本账，再谈 KV 挪到哪一层；部署形态回到 [教程 20-AIInfra与推理部署/00-vLLM推理服务与SpringAI集成]。

## 5. 容量规划：QPS → 卡数

四步公式（全部可代入自己的数）：

```
① 需求侧：峰值并发流 C（Agent 场景 = 峰值会话数 × 每会话并发请求）
          峰值 tokens/s 输出 T_out = C × 单流生成速度需求
② 供给侧：单卡吞吐 = 基准实测（§6）——7B-INT4 单卡 A100/L40S 常见 2000~6000 output tok/s（大 batch）
③ 卡数（吞吐口径）N₁ = T_out / 单卡吞吐 × 冗余 1.5（毛刺+长尾+故障余量）
④ 卡数（并发口径）N₂ = C / 单卡可并发序列数；取 max(N₁, N₂)
```

**算例**（Agent 平台自建 7B 路由档，[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §3] 分层路由的便宜档）：

```
峰值并发会话 300，每会话 1 请求在途；单流要求 ≥30 tok/s（可读速度）
- 吞吐口径：300 × 30 = 9,000 output tok/s 峰值
- 实测 L40S + 7B-INT4 + 大 batch：≈3,500 tok/s/卡
- N₁ = 9000/3500 × 1.5 ≈ 3.86 → 4 卡
- 并发口径：单卡 max-num-seqs=256 ≥ 300 → N₂ = 2 卡
- 结论：4 卡（吞吐是瓶颈，不是并发）
```

两个必答题：**prefill 也占资源**（输入长的 RAG 场景把 T_in 一并压测，别只测输出）；**解码长度分布**决定吞吐（长输出稀释并发能力——用真实轨迹回放压测，[教程 16-评估与可观测生态/02-评估数据集管理与版本化] 的数据集兼当压测语料）。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    REQ["需求输入：峰值并发 C<br/>+ 单流速度要求"] --> T1["吞吐口径 N₁<br/>= C×速度 ÷ 单卡吞吐 × 1.5"]
    REQ --> T2["并发口径 N₂<br/>= C ÷ 单卡 max-num-seqs"]
    T1 --> MAX{"取 max(N₁, N₂)"}
    T2 --> MAX
    MAX -->|"吞吐是瓶颈"| P1["在线/离线分池<br/>+ 先租后买验证"]
    MAX -->|"并发是瓶颈"| P2["提单卡并发<br/>（KV 余量/量化）优先于加卡"]
```

## 6. 基准测试：先测后买

```bash
# vLLM 自带基准服务（以所引版本为准）
python benchmarks/benchmark_serving.py \
  --backend vllm --model /models/qwen3-7b-int4 \
  --dataset-name sharegpt --random-input-len 2048 --random-output-len 512 \
  --num-prompts 500 --request-rate 20   # 逐步加压，找到 P99 TTFT 拐点
```

纪律：**用自己分布的 payload**（输入/输出长度、前缀共享率——Agent 工具 Schema 的前缀共享是真实收益）；记录 (参数集, 显存水位, 实测吞吐, P99 TTFT/TPOT) 对照表——容量规划的证据是这张表（[教程 07-Kafka事件骨干/05-性能调优与容量规划 §6] 同款方法论）；变更一个参数跑一轮。

## 7. Spring AI 侧的配合

1. **超时对齐**：WebClient/ChatModel 的 read timeout ≥ 最坏 P99（大 batch 下 TTFT 尖刺到 10s+ 很常见）——[教程 11-企业级架构主干/11-容错与弹性设计] 超时预算的推理侧取值来源。
2. **重试与熔断按端点粒度**：自建端点与商用 API 分开熔断（[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §4]），自建的故障形态是排队慢而不是 429。
3. **观测埋点**：vLLM 暴露 Prometheus 指标（num_requests_running/waiting、KV cache usage、token throughput）——与 [教程 00-Agent基础与核心/05-RAG检索增强生成 §4] 的应用侧 gen_ai 指标拼成全链路（应用看到的延迟 ↔ 服务端排队/计算的归因）。
4. **部署**：K8s + GPU Operator；实例池按 §2.4 分流；HPA 用**队列深度指标**而非 GPU 利用率（利用率恒高不代表过载，队列增长才是）——[教程 11-企业级架构主干/15-部署与运维] HPA 误区的推理版。

## 8. GPU 经济性速查（2026 视角，量级参考）

| 卡 | 定位 | 备注 |
|----|------|------|
| H100/H200 | 旗舰训练+高价值推理 | 单位吞吐成本最优（满负载时） |
| A100/A800 | 存量主力 | 70B 级推理仍常用 |
| L40S | 推理甜点卡 | INT8/FP8 推理性价比高，无 NVLink（张量并行受限） |
| RTX 4090/5090 | 开发与小规模 | 24/32GB 显存墙，7B-INT4 单卡可用，密度差 |

**选卡逻辑**：7B~14B 优先 L40S/4090 池（密度换成本），70B 才上 H 系多卡张量并行；**先租后买**（云 GPU 弹性验证容量公式，再决定自购——[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §6] 自建决策的验证步）。

## 9. 适用场景与不适用场景

### 适用场景

- 自建路由档（便宜模型）+ 商用旗舰档的混合供应（[教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面 §8]）
- 评估/嵌入批处理的自有吞吐（离线池）
- 高峰可预测且容量公式经过实测校准的在线服务

### 不适用场景

- 每天几千次调用的长尾应用——卡的钱够买十年 API（[教程 15-架构师进阶/18-多模型协作与供应策略] 自建 vs 商用公式先算）
- 没有实测就拍卡数——§5 公式的每个供给参数都要有基准背书
- 极致低延迟（<200ms TTFT）——vLLM 大 batch 哲学与它冲突，小 batch 专用池或专用推理栈

## 10. 常见误区与反模式

1. **只看 GPU 利用率扩容**——利用率高且队列空 = 健康；队列涨才是过载信号。
2. **`gpu-memory-utilization=0.95` 后又叠长上下文**——`max-model-len` 上限与 KV 余量要联合校验，否则长输入 OOM。
3. **忽略前缀缓存收益**——Agent 的 System Prompt+工具 Schema 是天然共享前缀，不开 prefix caching 白丢 30% TTFT。
4. **量化不评估直接上**——INT4 对中文/结构化输出的影响按任务实测（[教程 15-架构师进阶/10-自我反思与Agent评估] 回归；方式区分/门禁/帕累托完整展开见 §3）。
5. **在线离线混池**——离线批把在线 TTFT 打爆；分流两个池。

## 11. 总结

vLLM 调优一句话：**显存账本决定并发，PagedAttention+连续批处理把并发变吞吐，prefix caching 把 Agent 的共享前缀变成免费加速**。量化一句话：**量化动的是权重不是参数——动它之前先过金标准门禁（§3.3），动它之后按档分级路由（§3.4）**。容量规划一句话：**需求侧 tokens/s ÷ 实测单卡吞吐 × 1.5 冗余，取吞吐与并发口径的 max，先租后买**。与 [00 篇]（部署）、[教程 15-架构师进阶/18-多模型协作与供应策略]（供应决策）、[教程 11-企业级架构主干/13-模型路由与降级]（路由）合成自建推理的完整决策链。

### 合上书自测

1. 显存账本的三笔开销是什么？为什么说「并发数由剩余显存能容纳的 KV Cache 决定」？
2. 吞吐优先与延迟优先两档参数表里，`enable-prefix-caching` 为什么对 Agent 场景收益极大？代价或边界是什么？
3. FP8 与 GPTQ/AWQ（weight-only）的本质区别是什么？为什么 FP8 需要特定硬件？
4. 容量公式的吞吐口径 N₁ 与并发口径 N₂ 各怎么算？为什么最终取 max 且要乘 1.5 冗余？
5. 量化准入的「三项 Agent 命门指标」是哪三个？为什么通用困惑度不能替代它们？

**外部来源**：[vLLM 文档](https://docs.vllm.ai/) · [Efficient Memory Management for LLM Serving with PagedAttention (Kwon et al., 2023)](https://arxiv.org/abs/2309.06180) · [vLLM benchmarks](https://github.com/vllm-project/vllm/tree/main/benchmarks) · [NVIDIA L40S 白皮书](https://www.nvidia.com/en-us/data-center/l40s/) · [vLLM Speculative Decoding](https://docs.vllm.ai/en/latest/features/speculative_decoding.html) · [EAGLE-3 (Li et al., 2025)](https://arxiv.org/abs/2503.01840) · [vLLM Quantized KV Cache](https://docs.vllm.ai/en/latest/features/quantization/quantized_kvcache/) · [LLM Compressor](https://docs.vllm.ai/en/latest/features/quantization/llm_compressor/) · [llm-compressor W4A4 FP4 示例](https://docs.vllm.ai/projects/llm-compressor/en/latest/examples/quantization_w4a4_fp4) · [vLLM issue #35528（ModelOpt MXFP4 checkpoint serve）](https://github.com/vllm-project/vllm/issues/35528) · [NVFP4 RTX PRO 6000 实测（Jarvislabs）](https://jarvislabs.ai/blog/nvfp4-rtxpro-6000)
