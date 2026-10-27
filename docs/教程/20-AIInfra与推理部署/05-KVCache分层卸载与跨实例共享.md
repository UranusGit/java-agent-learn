# KV Cache 分层卸载与跨实例共享

> **定位**：[教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §2.2] 教你打开了 `enable-prefix-caching`——但它只管"还在显存里的前缀"。本文讲下一层：**KV Cache 分层卸载（HBM → CPU → NVMe → 对象存储）与跨实例共享（LMCache / Mooncake）**——把共享前缀从"显存里的临时产物"升级成"进程外存活的集群资产"，顺带根治 [教程 20-AIInfra与推理部署/02-GPU调度与K8s部署 §4] 的"换版 prefix cache 归零"痛点。商用 API 侧的对应能力（OpenAI/Anthropic Prompt Caching）在 [教程 15-架构师进阶/02-Prompt缓存与KVCache]——本篇是自建栈的等价物，且多出"跨实例"与"跨进程"两个供应商侧不用你操心的能力。
>
> **读者画像**：已按 [00 篇] 把 vLLM 跑起来、按 [01 篇] 做完调优，现在被"长上下文 × 并发 × 会话驻留"顶到显存墙、或被滚动发版的 TTFT 尖刺反复骚扰的工程师/架构师。初学者先吃透 §1 的账本与类比，§3–§5 的工程细节可按需跳读。
>
> **前置阅读**：[教程 20-AIInfra与推理部署/00-vLLM推理服务与SpringAI集成 §2]（PD 分离定性）、[教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §1/§2.2]（显存账本与 prefix caching）、[教程 15-架构师进阶/02-Prompt缓存与KVCache §2]（KV Cache 机制与命中条件）。
>
> **版本基准**：vLLM 1.x KV Connector 体系、LMCache、Mooncake（本领域演进快——**全部以所引版本文档为准**，文中逐处标注来源 URL）；Spring AI 2.0.0（本地 jar javap 实证）。无法本地跑通的配置示例一律标注「概念配置」。

## 1. 从 HBM 容量墙到分层：KV Cache 为什么装不下

### 1.1 三重乘法把 KV Cache 推出显存

先立术语：**KV Cache**（键值缓存）是注意力机制为已处理 token 缓存的中间向量——每个 token 一份，后续每生成一个 token 都要拿全量历史来对账，所以它必须常驻"离计算最近的地方"。**HBM**（High Bandwidth Memory，显存）就是那个"最近的地方"——快，但小。

[01 篇 §1] 的显存账本给了第一层认知：总显存 − 模型权重 − 激活 = 能养多少并发序列。本篇把账算细一步——KV Cache 的需求侧是个**三重乘法**，而供给侧是固定的 HBM 容量。拿 Llama-3.1-8B（FP16，32 层、8 个 KV 头、头维 128）算一笔量级账：

- **乘数一 · 长上下文**：每 token 的 KV ≈ 2(K 和 V) × 32 层 × 8 头 × 128 维 × 2 字节 = **128 KiB/token**。单条 32K 上下文的请求 ≈ **4 GiB**。
- **乘数二 · 并发**：80GB H100 装完权重（约 16 GB）、按 `gpu-memory-utilization=0.90` 留出余量，KV 可用约 55 GB——32K 长序列满打满算 **约 13~14 路并发**（量级估算，激活还要再占一块）。
- **乘数三 · 会话驻留**：`enable-prefix-caching` 打开后，System Prompt + 工具 Schema 这些共享前缀的 KV 会**长期占着显存块**（这正是它的价值），于是留给"新请求"的余量比账面更紧。

三个乘数是相乘关系：Agent 平台的典型负载（超长 System Prompt + 几十个工具 Schema + 多轮历史 + 多会话同时在线）恰恰三个全占——**这就是 Agent 负载比普通聊天机器人更容易撞墙的原因**。

撞墙了怎么办？常规答案只有两条：加卡（横向扩供给），或砍并发/砍上下文（压缩需求）。本文讲第三条路，也是本篇的核心转念：

> **核心转念：显存不是 KV Cache 唯一的合法住所。** KV Cache 是"重算很贵的中间产物"，不是用完即弃的垃圾——既然贵，就值得搬出显存存起来。卸载（offloading）把它从消耗品变成资产。

一个贯穿全文的类比：**把推理集群想成一座图书馆**。HBM 是阅览室的桌面——取用最快，但桌面就那么大，而且**闭馆（换进程）就清桌**；往下每一层 Storage 都在拿"取用速度"换"容量与成本"。这个类比会一路用到 §4。

### 1.2 分层谱系：每一层拿什么换什么

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph MUL["HBM 容量墙：三重乘法（接 01 篇 §1 显存账本）"]
        F1["乘数一：长上下文<br/>KV ∝ token 数"]
        F2["乘数二：并发<br/>同时在线序列数"]
        F3["乘数三：会话驻留<br/>prefix cache 长期占块"]
    end
    F1 & F2 & F3 -->|"KV 需求 = 三者乘积，远超<br/>HBM 固定 80–141GB/卡"| WALL["撞墙：前缀被挤出、新请求排队<br/>换进程则全归零"]
    WALL -->|"卸载增量：HBM miss 后逐层下探取回"| L0["L0 GPU HBM<br/>~TB/s · 最贵 · 80–141GB/卡"]
    L0 -->|"LMCache local_cpu"| L1["L1 CPU 内存（页锁定）<br/>~百 GB/s 级 · ms 级延迟"]
    L1 -->|"LMCache local_disk"| L2["L2 本地 NVMe<br/>GB/s 级 · 几–几十 ms"]
    L2 -->|"Mooncake Store / S3 / 共享文件系统"| L3["L3 分布式/对象存储池<br/>容量近无限 · 跨实例共享"]
    style WALL fill:#ffcdd2
    style L3 fill:#c8e6c9
```

| 层级 | 典型载体 | 容量档位 | 读取延迟档位 | 单位容量成本 | 谁来管 |
|------|----------|----------|--------------|--------------|--------|
| L0 GPU HBM | vLLM PagedAttention 块 | 几十 GB/卡 | 命中 ≈ 0（数据在原位） | 最贵 | vLLM 内建 |
| L1 CPU 内存 | 页锁定（pinned）内存 | 数百 GB–TB 级/机 | ms 级（走 PCIe 取回） | 约低一个数量级 | LMCache / vLLM offloading connector |
| L2 本地 NVMe | 本地盘 | 数 TB/机 | 几–几十 ms | 再低 | LMCache 等 |
| L3 分布式/对象存储 | Mooncake Store / S3 / 共享文件系统 | 集群级、近乎无限 | 几十 ms 起（受网络与并发影响） | 最低 | Mooncake / llm-d / S3 |

表中延迟与成本均为**量级参考**（随硬件代际、网络与实现浮动，决策前以自己的基准实测为准）。这张表的读法是"拿什么换什么"：每下一层，容量上一个数量级、成本低一个数量级，延迟也慢一个数量级——**分层卸载的工程本质，就是让"热的前缀"留在上层、"冷的前缀"沉到下层，使绝大多数命中发生在可接受的延迟档里**。

考考它：如果一次命中要从 L3 取回 4 GiB 的前缀 KV，而这次请求的 prefill 本来只要几十毫秒——这层卸载还划算吗？（先自己算，§7 误区 1 给判据。）

## 2. 单实例基础：prefix caching 与"卸载"的增量

### 2.1 已会的：`enable-prefix-caching`（一段复习，不重讲）

[01 篇 §2.2] 已给完整口径：开启后，共享前缀（System Prompt + 工具 Schema）的 KV 块直接复用，同租户同工具集的首 Token 延迟（TTFT，Time To First Token）可降 30% 以上。机制在 [教程 15-架构师进阶/02-Prompt缓存与KVCache §2]：前缀逐字相同才命中，差一个字全部失效。

但注意它默认工作的**领地只有 L0**：vLLM 不开卸载时，prefix cache 的块就放在 HBM 的 KV 空间里，受两件事支配——

1. **容量支配**：显存满了，旧前缀块被新请求的块挤掉（逐出），下次同前缀请求只能整段重算；
2. **生命周期支配**：块属于进程。进程一死（滚动更新、扩容、崩溃重启），块全体陪葬。

### 2.2 卸载解决的两个新问题

分层卸载相对单实例 prefix caching 的**增量**，恰好对着上面两条支配：

| | 只有 prefix caching | 加上分层卸载 |
|---|---|---|
| **HBM 装不下的前缀** | 装不下就逐出，命中受"显存里还留着"限制 | miss 后到 L1/L2/L3 逐层找，前缀池可以远大于 HBM |
| **换进程** | prefix cache 归零，新实例从冷启动预热（[02 篇 §4.1] 的 TTFT 尖刺） | 前缀存在进程外（CPU 内存/盘/远端池），新进程起来接着用 |

一句话：**prefix caching 让前缀在显存里免费；卸载让前缀在显存外存活**。§3–§4 讲的就是"存活"的两个级别——单实例存活（LMCache 本地层）与集群级存活（Mooncake 共享池）。

## 3. LMCache 实战：vLLM 引擎侧现行形态

### 3.1 KV Connector：vLLM 的"KV 收发插槽"

vLLM 的 V1 引擎开放了一个扩展点叫 **KV Connector**（KV 连接器）：引擎把"KV Cache 的收与发"外包给外部系统，官方归纳的三大用途正是——KV cache 感知路由、PD 分离（disaggregated prefill）、分层 KV 缓存（hierarchical caching）（[vLLM KV Connector 文档](https://docs.vllm.ai/en/latest/features/kv_connector.html)）。本篇 §3/§4 走第三条用途，§5 走第二条——**一个插槽，两篇故事**。

考考它：为什么 vLLM 不把卸载做成内置开关，而要设计成连接器？（提示：卸载到哪、怎么去重、要不要跨实例，各家路线差异极大——插槽化才能让生态各自演进。）

### 3.2 LMCacheConnectorV1：进程内模式（概念配置）

**LMCache** 是 vLLM 生产栈团队与 LMCache 团队协作开发的 KV 缓存服务扩展（[vLLM 官方 LMCache 文档站](https://docs.vllm.ai/projects/lmcache/en/latest/)、[LMCache 文档](https://docs.lmcache.ai/)）。在 vLLM 侧启用的方式是通过 `--kv-transfer-config` 指定连接器名与角色（以下为引擎启动形态示意，**概念配置**，以所引版本文档为准）：

```bash
# 概念配置：vLLM 启动参数（示意，以所引版本文档为准）
# kv_role 三取值：kv_producer（只产出/卸载）、kv_consumer（只取回）、kv_both（双向）
--kv-transfer-config '{"kv_connector":"LMCacheConnectorV1","kv_role":"kv_both"}'
```

对应离线推理的等价写法（源自 [LMCache 官方 KV cache offloading 指南](https://docs.lmcache.ai/getting_started/kv_cache_offloading.html)）：

```python
# 概念配置：离线推理形态（源自 docs.lmcache.ai，以所引版本文档为准）
from vllm import LLM
from vllm.config import KVTransferConfig

ktc = KVTransferConfig.from_cli(
    '{"kv_connector": "LMCacheConnectorV1", "kv_role": "kv_both"}'
)
llm = LLM(model="meta-llama/Meta-Llama-3.1-8B-Instruct", kv_transfer_config=ktc)
```

LMCache 生态另有独立 server / 多进程（MP）等形态，连接方式与配置键随版本演进——**以所引版本文档为准**；本篇以"嵌在 vLLM 进程内"这一形态展开，它最接近"给已有 vLLM 部署加一层"的增量改造路径。KServe 的 vLLM 后端也内置了这条路线的部署指引（[KServe KV Cache Offloading 指南](https://kserve.github.io/website/docs/model-serving/generative-inference/kvcache-offloading)），K8s 化时可直接参考。

### 3.3 关键参数表（规格参考）

LMCache 支持两种配置形态：**YAML 配置文件**（路径由 `LMCACHE_CONFIG_FILE` 指向，推荐）或**环境变量**（[Configuring LMCache](https://docs.lmcache.ai/api_reference/configurations.html)）。工程上最常动的几个：

| 配置键（YAML / 环境变量） | 类型 | 默认值 | 作用与教学备注 |
|---|---|---|---|
| `chunk_size` / `LMCACHE_CHUNK_SIZE` | int | 256 | **每个 KV chunk 的 token 数——存与取的最小粒度**。大 chunk：长前缀取回次数少、效率高，但短前缀命中粒度粗；小 chunk 反之。官方默认 256（同上来源） |
| `local_cpu` / `LMCACHE_LOCAL_CPU` | bool | True | 是否启用 CPU 内存卸载层（L1）。默认即开 |
| `max_local_cpu_size` / `LMCACHE_MAX_LOCAL_CPU_SIZE` | float（GB） | 内置默认值 | CPU 卸载缓冲总容量（每 vLLM 实例）。**拼写错误不会报错、会静默落到默认值**（[LMCache issue #939](https://github.com/LMCache/LMCache/issues/939)）——K8s 里务必与 Pod 内存请求对账，见 §7 误区 4 |
| `local_disk` / `LMCACHE_LOCAL_DISK` | str（URI） | 无 | 本地盘层（L2），如 `file:///mnt/nvme/lmcache`（[本地盘后端文档](https://docs.lmcache.ai/kv_cache/local_storage.html)） |
| `remote_url` / `LMCACHE_REMOTE_URL` | str（URI） | 无 | 远端层（L3）：`redis://host:port`、`s3://bucket` 等（[远端后端文档](https://docs.lmcache.ai/kv_cache/storage_backends/s3.html)）。新版 server 架构下 S3 改走 L2 adapter 配置——**以所引版本文档为准** |
| `remote_serde` / `LMCACHE_REMOTE_SERDE` | str | 以文档为准 | 远端序列化格式（`na` = 自带格式；`safetensors` 常见于 S3 场景） |
| `LMCACHE_USE_EXPERIMENTAL` | bool | True | 进程内模式下的**跨实例 sharing 开关**：使用同一配置且 sharing 开启的多个 vLLM 实例自动共享缓存；置 False 退回单实例私有（[KV cache offloading 指南](https://docs.lmcache.ai/getting_started/kv_cache_offloading.html)） |

### 3.4 CPU/本地盘/S3 三层配置（概念配置）

把 §1.2 的分层谱系落到一个 LMCache 配置文件上（**概念配置**——本机无 GPU 集群无法跑通，键名与形态以所引版本文档为准）：

```yaml
# 概念配置：LMCache 三层卸载（L1 CPU + L2 本地盘 + L3 S3）
chunk_size: 256
local_cpu: True
max_local_cpu_size: 20
local_disk: "file:///mnt/nvme/lmcache"
remote_url: "s3://my-agent-kv-pool"
remote_serde: "safetensors"
```

工作机制是理解这张配置的灵魂（对照下图）：LMCache 把前缀 KV 按 `chunk_size`（默认 256 token）切段，**每段以内容寻址**（对 token 序列做哈希）命名后逐层下沉——首请求正常 prefill，完成后按 chunk 卸载；后续请求 HBM miss 时按哈希逐层找，找到就整段取回、只重算未命中的尾部。**内容寻址是贯穿单实例与跨实例的同一根主轴：§4 的跨实例复用、§7 的"差一字全失效"，都由它一肩挑起。**

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    REQ["请求到达<br/>（长 System Prompt + 工具 Schema + 多轮历史）"] --> CHK{"前缀块还在 HBM？"}
    CHK -->|"命中"| REUSE["直接复用<br/>跳过整段 prefill"]
    CHK -->|"未命中（被挤出 / 新进程）"| LOOK{"LMCache 按内容哈希逐层找 chunk"}
    LOOK -->|"L1/L2/L3 命中"| LOAD["整段取回 HBM<br/>只重算未命中尾部"]
    LOOK -->|"全 miss（首请求）"| PREFILL["正常 prefill<br/>完成后按 256-token chunk 逐层卸载"]
    REUSE --> GEN["decode 逐 Token 生成"]
    LOAD --> GEN
    PREFILL --> GEN
    style REUSE fill:#c8e6c9
    style LOAD fill:#fff9c4
```

§2.2 的两笔增量在这里兑现：前缀池可以长到远超 HBM（沉到 L1–L3 的部分不再占显存），进程重启后 L1 层若在同一台机的内存里、或 L2/L3 在盘与远端，**新进程挂着同一份配置起来，前缀就还在**。

考考它：`kv_role` 该选 `kv_producer`、`kv_consumer` 还是 `kv_both`？只读场景（如纯预热的离线回放管道）该选哪个？

## 4. Mooncake 与跨实例复用：换版不再归零

### 4.1 从"进程内缓冲"到"集群资产"

LMCache 进程内模式下的跨实例 sharing（§3.3 最后一行）已经摸到"共享"的边，但它是同配置实例间的实验性共享。生产级的独立方案是 **Mooncake**——月之暗面为 Kimi 服务的 KVCache 中心化分离架构（[论文 arXiv 2407.00079，发表于 USENIX FAST 2025](https://arxiv.org/abs/2407.00079)；[开源实现 kvcache-ai/Mooncake](https://github.com/kvcache-ai/Mooncake)）。三件组成：

| 组件 | 角色 | 类比（接 §1.2 图书馆） |
|---|---|---|
| **Mooncake Store** | 分布式 KV 缓存池，专收集群里**富余的 CPU DRAM 与 SSD** 当池容量 | 全城图书馆联盟的联合书库 |
| **Transfer Engine** | 基于 RDMA 的高性能 KV 搬运引擎（§5 的主角之一） | 馆际物流车 |
| **KVCache 中心调度器** | 以 KV 复用最大化为目标做请求调度 | 采购与调配策略 |

vLLM 官方提供了对接它的连接器 **MooncakeStoreConnector**：把 vLLM 内容寻址的 KV chunk 转成 Mooncake 对象存进分布式池（[vLLM MooncakeStoreConnector 使用指南](https://docs.vllm.ai/en/latest/features/mooncake_store_connector_usage)、[Mooncake 侧部署指南](https://kvcache-ai.github.io/Mooncake/deployment/integrations/vllm/kv-cache-storage.html)、[llm-d 架构文档对它的机制注解](https://llm-d.ai/docs/dev/architecture/advanced/kv-management/kv-offloader)）。启用形态与 §3.2 同构——`--kv-transfer-config` 换连接器名、外加指向 Mooncake 服务的连接配置（**概念配置**，具体连接参数以所引版本文档为准，见官方使用指南）。关键机制是**基于哈希的去重：多个 vLLM 实例共用同一个池，同一前缀只存一份、处处可命中**（[设计动机见 vLLM issue #38474](https://github.com/vllm-project/vllm/issues/38474)：本地 prefix caching 只能单实例复用，连接器补的正是跨实例这块）。

### 4.2 它独有解决的场景：换版/扩容/重启，prefix cache 不归零

现在回收 [02 篇 §4] 埋的痛点。[02 篇 §4.1] 给过结论：vLLM 换权重 = 换进程，而滚动更新、双 Deployment 灰度、排空缩容**全都是换进程**——每次换版，实例内 prefix cache 归零，放量前要回放预热，否则 TTFT 尖刺、容易被误判"新模型变慢了"。

进程外 KV 池把这页翻过去了：

**旧形态**——prefix cache 活在进程里，滚动更新就是灾难：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    V1["vLLM 旧版本实例<br/>prefix cache 在 HBM"] -->|"滚动更新 = 换进程"| DEAD["cache 归零<br/>TTFT 尖刺 + 回放预热"]
```

02 篇 §4 的痛点在这里被放大：prefix cache 存在实例进程的 HBM 里，滚动更新换进程的瞬间缓存归零——TTFT 尖刺 + 用回放流量重新预热，一轮发布就疼一次。

**新形态**——集群级 KV 池（Mooncake Store）把缓存搬出进程：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    V2["新版本实例"] -->|"启动即接入"| POOL["进程外分布式 KV 池<br/>内容寻址 · 不随进程生死"]
    V3["灰度期并存的另一版本实例"] -->|"同一前缀哈希 → 直接命中"| POOL
```

KV 池活在进程外、内容寻址——新版本实例启动即接入即可复用历史前缀；灰度期新旧两个版本实例并存，同一前缀哈希直接命中同一份池内缓存。换版、扩容、重启都不再触发缓存归零——这正是 02 篇 §4 痛点在新形态下的解法。

三个具体兑现：

1. **滚动换版**：新实例起来就挂同一个池，老用户的长前缀（System Prompt + 工具 Schema）按哈希直接命中——预热回放从"必做动作"降级为"池子冷启动时才需要"。
2. **灰度双跑**：新旧两版实例**共享同一份前缀池**（权重没变、只是版本号变/行为微调时，KV 语义一致），灰度期的 TTFT 不因分流而劣化。
3. **扩容与崩溃恢复**：扩出来的新副本立即继承全池；实例崩溃重启也不带走任何资产。

**这是本篇对 Agent 平台最值钱的结论**：Agent 的 TTFT 收益高度押在共享前缀上（[01 篇 §2.2] 那笔 30%+ 的账），而发布频率越高、这笔账被清零得越勤——跨实例 KV 池等于给"缓存收益"上了发布保险。

一条硬边界现在就要画：**KV 是"这套权重、这个位宽"算出来的中间态**——换基座模型、换量化位宽，旧池的 KV 与新权重语义不符，**不能跨权重复用**，池要按模型版本隔离。§7 误区 3 展开。

### 4.3 与会话亲和路由的配合

跨实例共享解决"miss 了去哪找"，**会话亲和路由**（session affinity：同一会话的请求尽量打同一实例）解决"怎么让命中发生在最快的 L0"——两者是互补不是替代（官方对 KV Connector 三用途的归纳里，cache-aware routing 独立成项，[vLLM KV Connector 文档](https://docs.vllm.ai/en/latest/features/kv_connector.html)）：

- **亲和命中**：同前缀请求反复打同一实例，该前缀在它的 HBM 里保持热度——零传输成本。
- **池兜底**：亲和被打破（实例缩容、故障转移、发版重排）时，请求落到新实例，池把代价从"整段重算"降到"跨池取回"。

类比收口：会话亲和是"常去那家分馆，你要的书都在桌上"；跨实例池是"万一那家闭馆，全城联盟通借通还"。只有前者是单点脆弱，只有后者是每次都付物流成本——**两个一起上，才是完整方案**。应用侧怎么配合亲和，§6.2 落到 Spring AI。

## 5. PD 分离的 KV 传输：另一条 KV 高速路

[00 篇 §2] 给过 PD 分离的定性：Prefill 吃算力、Decode 吃显存带宽，负载特征相反，分离后各自独立扩缩容。那里留了一个伏笔——分离之后，**Prefill 算出来的 KV 必须搬到 Decode 实例**，否则 Decode 拿什么接着逐 Token 生成？这条搬运通道就是 PD 分离的工程核心：

```mermaid
sequenceDiagram
    autonumber
    participant App as Java 应用（Spring AI）
    participant P as Prefill 实例
    participant TE as 传输层<br/>（Mooncake Transfer Engine / NIXL）
    participant D as Decode 实例
    App->>P: OpenAI 兼容请求（长 prompt，经调度器路由）
    P->>P: prefill 计算 prompt 的 KV
    P->>TE: 按层推送 KV（RDMA 直传显存）
    TE->>D: 对端按层接收、就位
    D->>App: decode 逐 Token 生成，流式响应（SSE）
```

现行主流通路两条（本领域演进快，**以所引版本文档为准**）：

| 通路 | 出品方 | 形态 | 出处 |
|------|--------|------|------|
| **Mooncake Transfer Engine** | Mooncake（月之暗面开源） | RDMA 搬运引擎，感知多网卡拓扑；在 llm-d 中作为受支持的传输后端之一 | [Mooncake 开源仓库](https://github.com/kvcache-ai/Mooncake) · [llm-d 网络层博客](https://llm-d.ai/blog/networking-for-distributed-inference-llm-d) |
| **NIXL**（NVIDIA Inference Xfer Library） | NVIDIA | 面向推理的端到端 KV 传输库；vLLM 侧对应 `NixlConnector`，支持异步收发 | [ai-dynamo/nixl](https://github.com/ai-dynamo/nixl) |

辨析一个易混点（也是 §7 误区 5）：**卸载与 PD 传输不是一回事**。卸载是"存起来复用"——跨请求、省的是重复 prefill；PD 传输是"流水线分工"——每个请求都要搬一次、省的不是计算而是**算力解耦带来的资源利用率**。两者的底层物流能力（RDMA 引擎）可以共用，所以 Mooncake 一家同时在 §4（Store 当池）和 §5（Engine 当物流）出场，不是巧合。

考考它：PD 分离里为什么传输的是 KV 而不是把 prompt 重发给 Decode 实例让它自己 prefill？（提示：那样 Decode 就得再吃一遍最贵的算力，分离的意义归零。）

## 6. 收益测算与 Spring AI 侧配合

### 6.1 收益量级：16.8× 的适用前提

给个可引用的锚点：llm-d 的 KV 卸载器新增文件系统后端（KV 落 NFS/Lustre 等 POSIX 共享存储、跨副本复用）后，实测 **TTFT 最高改善 16.8 倍**（[llm-d 官方博客，2026-02](https://llm-d.ai/blog/native-kv-cache-offloading-to-any-file-system-with-llm-d)；架构见 [llm-d KV offloader 文档](https://llm-d.ai/docs/dev/architecture/advanced/kv-management/kv-offloader)）。

**但这个数字强负载依赖，外推前先对三个前提**：

1. **前缀长且高度共享**——Agent 负载的 System Prompt + 工具 Schema + few-shot 恰好是（短、随机、互不重复的流量则无此红利）；
2. **prefill 是 TTFT 的主导项**——输入越长该前提越成立，短输入的 TTFT 瓶颈在排队与调度，卸载帮不上；
3. **多副本/多轮次给了命中机会**——单实例、单轮次、每条 prompt 只见一次的场景，命中率趋零。

三条全占时，量级改善可信；占不全时，用你自己的基准（[01 篇 §5] 先测后买的纪律）实测命中率与 TTFT 再下结论。供应商侧的同类收益口径（缓存折扣与 TTFT 降幅）在 [教程 15-架构师进阶/02-Prompt缓存与KVCache §1.2/§3]——自建与商用两侧的账本可以互相对照。

### 6.2 应用层两根杠杆（Spring AI 零专属 API）

先把结论钉死：**Spring AI 2.0.0 没有任何 KV 卸载/跨实例共享的专属 API**——`enable-prefix-caching`、`kv-transfer-config`、Mooncake 连接参数全是**推理端启动配置**，不属于每请求的 API 面（这不是 Spring AI 的缺失，而是架构位置使然：缓存池在引擎与基础设施层）。应用层真正能动的只有两根杠杆：

**杠杆一 · 会话亲和的路由配合**。若前端有自建网关做亲和路由（§4.3），应用要提供稳定的亲和键。Spring AI 侧的 per-request 通道是 `OpenAiChatOptions` 的 **`customHeaders`**（本地 spring-ai-openai 2.0.0 jar javap 实证：`public Map<String, String> getCustomHeaders()`，随每请求合并生效）——把会话/租户标记放进自定义头，供网关做一致性哈希路由。模型选择与端点路由的既有口径见 [教程 11-企业级架构主干/13-模型路由与降级]。

**杠杆二 · Prompt 结构设计意识**。内容寻址缓存的命中判据与供应商侧完全一致：**前缀逐字稳定**（[教程 15-架构师进阶/02-Prompt缓存与KVCache §5.1] 固定内容放前面、[§8.1] 差一字全失效）。自建栈把这个纪律变得更"硬"——哈希寻址下连"近似相同"都不存在。超长 System Prompt 与几十个工具 Schema 本来就是 Agent 架构的常态，**把它们设计成稳定前缀，等于把本篇所有层级的收益同时点亮**；这也是供应商侧 Prompt Caching（[同篇 §3/§4]）与自建栈共享的同一份 Prompt 结构纪律。

顺带交代一个容易找错方向的点：`OpenAiChatOptions` 上确实存在通用透传通道 **`extraBody`**（javap 实证：`public Map<String, Object> getExtraBody()`）——但本篇的全部开关都在引擎启动参数里，不经由请求体；`extraBody` 的用途是承载引擎侧**按请求**消费的扩展字段。想在请求级调 KV 行为之前，先确认目标引擎真的提供了这样的请求级开关（多数没有——缓存策略是实例级的，这是设计而非缺陷）。

§6 自查一问：如果把 16.8× 写进汇报而负载前提只有第一条成立，你会怎么被质疑？（答：命中率与 prefill 占比两个数字拿不出来，结论不成立——回去按 [01 篇 §5] 实测。）

## 7. 常见误区与反模式

1. **卸载 ≠ 免费**。命中收益 = 省下的 prefill 时间 − 取回延迟 − 管理开销。§1.2 的延迟阶梯决定了这笔账必须逐层算：HBM 内命中近零成本；L1 取回 ms 级；L3 取回几十 ms 起。**小前缀不值得卸载的判据**：前缀短到"重算时间与取回时间同量级"（几百 token 的前缀在 8B 模型上重算也就毫秒到几十毫秒），prefix caching 的 HBM 内命中就够用，卸载的价值区在"前缀长到 HBM 装不下/留不住"与"需要跨进程存活"两处——先确认你在价值区。
2. **共享池不是命中率保险**。内容寻址的前提是前缀**逐字相同**——前缀里混进时间戳、随机 ID、每次浮动的元数据，哈希就变，命中率崩塌（与 [教程 15-架构师进阶/02-Prompt缓存与KVCache §8.1/§8.3] 供应商侧的教训同源）。自建栈没有"供应商帮你容错"这层缓冲，Prompt 结构纪律要执行得更严。
3. **跨权重复用 KV 池**。KV 是特定权重与位宽的函数值——换基座、换量化位宽后旧池全部作废，混用会产生错误结果而不是慢。池的命名空间必须按"模型 + 版本 + 位宽"隔离；[02 篇 §4.1] 的 LoRA 热加载是例外（基座不变，行为后缀可换）。
4. **卸载内存白拿**。`max_local_cpu_size` 圈走的是页锁定内存——它不能被操作系统回收、和 JVM 及同机其他进程硬碰硬；K8s 部署时必须计入 Pod 内存请求与 Limits（[02 篇 §3.1] 的资源声明纪律在 CPU 侧同样生效）。配置键拼错会**静默**落回默认值（[LMCache issue #939](https://github.com/LMCache/LMCache/issues/939)）——上线核对清单里加一条"实际生效容量打印核对"。
5. **把 PD 传输当缓存**。PD 分离每个请求都要搬一次 KV，它是算力解耦的代价而非收益来源；指望"搬过去就存下来复用"是混淆了 §4 与 §5——复用靠 Store（池），流动靠 Engine（物流）。
6. **复杂度阶梯跳级**。正确的升级路径是：先开 `enable-prefix-caching`（一个开关，[01 篇 §2.2]）→ 不够再上单实例卸载（LMCache 进程内）→ 出现"多实例共享/换版不归零"的真实需求才上 Mooncake/llm-d 这类集群级方案。跳级意味着把分布式一致性、运维与故障面的成本提前付清，而收益还没影。

## 8. 适用场景与不适用场景

### 适用场景

- 自建 vLLM 集群跑 **Agent 类负载**：超长 System Prompt + 大量工具 Schema 的高度共享前缀（§1.1 三重乘法全占）
- **滚动发版/灰度频繁**，prefix cache 反复归零、TTFT 尖刺反复出现（[02 篇 §4] 痛点的根治）
- 长上下文 × 并发已顶到显存墙，加卡前想先榨"前缀不占显存"的空间（§2.2 增量一）
- **PD 分离生产化**：需要 KV 跨实例搬运的传输通道（§5）
- 多副本实例间的前缀复用与冷启动加速（§4 跨实例池）

### 不适用场景

- **商用 API 为主**的架构——缓存能力已在供应商侧（[教程 15-架构师进阶/02-Prompt缓存与KVCache §3/§4]），先做 Prompt 结构优化那半边，别急着自己建池
- **短会话、低重复**流量——命中率撑不起卸载与共享池的复杂度（§7 误区 6）
- **单实例、HBM 够用**——一个 `enable-prefix-caching` 开关的事，不需要本文其余部分
- 流量长尾（每天几千次调用）——先按 [教程 20-AIInfra与推理部署/01-vLLM调优与GPU容量规划 §8] 的口径算"该不该自建"，再谈自建栈内部优化

## 9. 总结

四句话收束全文，正好是能力递进：**prefix caching 让前缀在显存里免费（[01 篇 §2.2]）；分层卸载让前缀在显存外存活（LMCache，L1→L3）；跨实例共享让前缀成为集群资产（Mooncake Store，换版/扩容/重启不归零）；PD 传输让前缀在实例间流动（Transfer Engine/NIXL）**。对 Agent 平台，最值钱的是第三句——发布保险。Spring AI 侧记两根杠杆：会话亲和的路由配合（`customHeaders` 传亲和键）、Prompt 结构的稳定前缀纪律；其余一切开关都在推理端——**应用层管结构，基础设施层管存活**。

与既有篇目的分工：供应商侧缓存（[教程 15-架构师进阶/02-Prompt缓存与KVCache]）、语义缓存（[教程 15-架构师进阶/01-语义缓存实现]，缓存的是"答案"不是 KV——三者别混）、自建决策与容量规划（[01 篇]）、部署与换版（[02 篇]）、PD 分离定性（[00 篇 §2]）——本篇补齐自建栈 KV 维度的最后一块。

### 合上书自测

1. §1.1 的三重乘法是哪三个乘数？为什么 Agent 负载比普通聊天机器人更容易撞上 HBM 容量墙？
2. 分层卸载相对单实例 prefix caching 的两笔增量是什么？分别对应 §2.1 末尾的哪条"支配"？
3. `chunk_size=256` 是什么的最小单位？把 chunk 调大与调小各得到什么、失去什么？
4. 为什么"换版不归零"必须靠进程外 KV 池？换基座模型后旧池还能复用吗（§7 误区 3）？
5. 16.8× 的三个负载前提是什么？Spring AI 的两根应用层杠杆是什么？为什么说"Spring AI 零专属 API"是架构位置使然而非功能缺失？

**外部来源**：[vLLM KV Connector 文档](https://docs.vllm.ai/en/latest/features/kv_connector.html) · [LMCache 官方文档（KV cache offloading / Configuring / 存储后端各页）](https://docs.lmcache.ai/) · [vLLM 官方 LMCache 文档站](https://docs.vllm.ai/projects/lmcache/en/latest/) · [vLLM MooncakeStoreConnector 使用指南](https://docs.vllm.ai/en/latest/features/mooncake_store_connector_usage) · [Mooncake 部署指南（KVCache Storage with vLLM）](https://kvcache-ai.github.io/Mooncake/deployment/integrations/vllm/kv-cache-storage.html) · [Mooncake 论文（arXiv 2407.00079，USENIX FAST 2025）](https://arxiv.org/abs/2407.00079) · [Mooncake 开源仓库](https://github.com/kvcache-ai/Mooncake) · [NIXL（ai-dynamo/nixl）](https://github.com/ai-dynamo/nixl) · [llm-d 网络层博客](https://llm-d.ai/blog/networking-for-distributed-inference-llm-d) · [llm-d 文件系统后端博客（16.8×）](https://llm-d.ai/blog/native-kv-cache-offloading-to-any-file-system-with-llm-d) · [llm-d KV offloader 架构文档](https://llm-d.ai/docs/dev/architecture/advanced/kv-management/kv-offloader) · [KServe KV Cache Offloading 指南](https://kserve.github.io/website/docs/model-serving/generative-inference/kvcache-offloading) · [LMCache issue #939](https://github.com/LMCache/LMCache/issues/939) · [vLLM issue #38474（Mooncake Store Connector 动机）](https://github.com/vllm-project/vllm/issues/38474)
