# GPU 调度与 K8s 部署

> **定位**：本文是 [00-vLLM推理服务与SpringAI集成] 的运维侧续篇：推理服务在 Kubernetes 上的资源调度、弹性伸缩、模型热加载换版与高可用设计。读者画像：需要把自建推理推向生产的架构师。前置阅读：[教程 11-企业级架构主干/15-部署与运维]、[教程 11-企业级架构主干/11-容错与弹性设计]、本夹上一篇。


## 1. GPU 调度与 CPU 调度的本质差异

Java 工程师熟悉 K8s 的 CPU/内存调度，但 GPU 调度有三个新约束：

| 维度 | CPU 调度 | GPU 调度 |
|------|----------|----------|
| 共享性 | 时间片共享，多租户天然隔离 | **整卡分配**为主，碎片化严重 |
| 扩容速度 | 秒级拉起新 Pod | 拉起慢（驱动初始化 + 模型加载可达数分钟） |
| 成本结构 | 弹性便宜 | 卡贵且供给紧张，闲置浪费巨大 |

因此推理平台的调度核心目标是：**提高卡利用率（拼载/批处理）+ 缩短扩容反应时间（预热池）+ 削峰（溢出到商用 API）**。

## 2. 生产部署拓扑

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    subgraph k8s["K8s 集群"]
        subgraph gw["入口层"]
            I["Ingress<br/>(SSE 长连接超时调优)"]
            R["推理路由器<br/>(按模型/租户分片)"]
        end
        subgraph pool["GPU 节点池"]
            N1["节点 A<br/>label: gpu=A100-80G"]
            N2["节点 B<br/>label: gpu=A100-80G"]
            subgraph pod["推理 Pod（每 Pod 独占整卡）"]
                V1["vLLM 副本 1"]
                V2["vLLM 副本 2"]
            end
        end
        HPA["HPA + 自定义指标<br/>(queue_depth / batch_util)"]
        SP["缩容保护<br/>(稳态窗口 + 预热池)"]
    end
    O["溢出路由：商用 API"]
    I --> R
    R --> V1
    R --> V2
    HPA -.-> pool
    R -->|"队列积压且卡满"| O
    style k8s fill:#dff,color:#036
    style O fill:#ffd,color:#660
```

## 3. 关键配置要点

### 3.1 Pod 资源声明（独占整卡）

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: vllm-deepseek
spec:
  replicas: 2
  selector:
    matchLabels: { app: vllm }
  template:
    metadata:
      labels: { app: vllm }
    spec:
      containers:
        - name: vllm
          image: vllm/vllm-openai:latest   # 生产固定到具体 tag（可回滚、可复现），不要用 latest
          args: ["--model", "/models/deepseek-r1-distill-qwen-32b",
                 "--max-model-len", "16384",
                 "--gpu-memory-utilization", "0.90"]
          resources:
            limits:
              nvidia.com/gpu: 1   # 整卡分配，避免共享干扰
            requests:
              nvidia.com/gpu: 1
              cpu: "8"
              memory: 32Gi
          startupProbe:            # 首次启动：模型加载/编译完成前，别让 liveness 把 Pod 重启掉
            httpGet: { path: /health, port: 8000 }
            periodSeconds: 10
            failureThreshold: 60   # 最多等 600s；按模型大小与存储带宽调
          readinessProbe:          # 就绪才接流量（/health 返回成功才算模型可服务）
            httpGet: { path: /health, port: 8000 }
            periodSeconds: 5
          livenessProbe:           # 存活：进程卡死才重启；阈值放宽，避免把慢加载当故障
            httpGet: { path: /health, port: 8000 }
            periodSeconds: 30
            failureThreshold: 5
```

上面这份 YAML 里有三处**K8s 对 GPU 这类扩展资源（extended resource）的硬语义**，写错不会被宽容：

| 规则 | 官方语义（Kubernetes v1.37 文档） | 工程含义 |
|---|---|---|
| GPU 由 device plugin 广告 | GPU 是 device plugin（DaemonSet）向 kubelet 注册的扩展资源，资源名形如 `nvidia.com/gpu`（[Schedule GPUs](https://kubernetes.io/docs/tasks/manage-gpus/scheduling-gpus/)） | 节点没装驱动 + device plugin，`nvidia.com/gpu` 就不存在，Pod 永远 Pending |
| 只能写整数、不可超卖 | 扩展资源数量必须是整数；**request 与 limit 必须相等**（只写 limit 时 limit 当 request 用）；不可 overcommit（[Resource Management](https://kubernetes.io/docs/concepts/configuration/manage-resources-containers/)） | 不能写 `0.5` 卡；也不能像 CPU 那样 request 1、limit 2 |
| 调度器只数"卡数"，不看显存 | 调度只看 `status.allocatable` 里的数量，不知道卡上还剩多少显存 | 两个 Pod 各申请 1 卡可以落在两张卡上，但每张卡内部仍可能 OOM——显存账要自己算（§3.6） |

这也解释了为什么 YAML 用 `requests == limits == 1`：这不是风格，是扩展资源的硬约束。`--gpu-memory-utilization` 留出的余量是**一张卡内部的显存余量**（给 activation/碎片留空间），K8s 调度器对此一无所知。

### 3.2 节点池、标签与污点：先把 GPU 节点"圈起来"

GPU 节点比通用节点贵一个数量级，第一件事是**不让普通 Pod 占坑**。三层配合（官方：[Assigning Pods to Nodes](https://kubernetes.io/docs/concepts/scheduling-eviction/assign-pod-node/)、[Taints and Toleration](https://kubernetes.io/docs/concepts/scheduling-eviction/taint-and-toleration/)）：

1. **节点池按卡型分**：A100-80G、L40S、H100 各自成池；GPU Feature Discovery 会打 `nvidia.com/gpu.product` 一类标签（值形如 `A100-SXM4-80GB`、`TESLA-T4`，[device plugin 文档](https://github.com/NVIDIA/k8s-device-plugin)）。
2. **污点挡住闲人**：`kubectl taint nodes <gpu-node> nvidia.com/gpu=present:NoSchedule`——没有对应 toleration 的 Pod 不会落上来。
3. **推理 Pod 用 nodeSelector/affinity + toleration 反向选择**：既容忍污点，又用标签锁定卡型（避免"要 A100 却落到 L40S"）。

```yaml
spec:
  template:
    spec:
      nodeSelector:
        nvidia.com/gpu.product: A100-SXM4-80GB   # 锁卡型；值以你的 GFD 标签为准
      tolerations:
        - key: nvidia.com/gpu
          operator: Equal
          value: present
          effect: NoSchedule
      containers:
        - name: vllm
          resources:
            limits:
              nvidia.com/gpu: 2                  # 2 卡张量并行 → 同一 Pod、同一节点
```

三个效果判据：**污点没配** → 普通业务 Pod 会落到 GPU 节点上白占 CPU/内存；**nodeSelector 没锁卡型** → 同一个 Deployment 混跑不同代际的卡，`--tensor-parallel-size` 与显存账全乱；**多卡 Pod 要同节点** → `nvidia.com/gpu: N` 的语义是"这个 Pod 要 N 张卡"，调度器会把它们放在同一节点（跨节点张量并行需要另一套多节点方案，不在本节范围）。

### 3.3 弹性伸缩：HPA 能做什么、不能做什么

先说结论：**HPA 不是推理服务弹性的主手段**——它能扩 Pod 数量，但扩不出 GPU 节点，也追不上 token 级流量的秒级变化。推理服务的弹性主力是"容量规划 + 预热池 + 准入控制"，HPA 只在外面做一层粗调。

**为什么 CPU HPA 一定错**：推理瓶颈在 GPU；CPU 利用率可能在 GPU 已经打满时仍很低（也可能被 tokenize/网络线程打高），拿它做扩缩容信号，方向和幅度都不可信。

**为什么"自定义指标 HPA"也只能当粗调**（这不是指标选得对不对的问题，是控制回路的结构问题）：

| 结构约束 | 官方语义 | 对推理的影响 |
|---|---|---|
| 控制回路默认 15s 一轮 | HPA 控制器按 `--horizontal-pod-autoscaler-sync-period` 周期采样，默认 15 秒（[HPA 文档](https://kubernetes.io/docs/concepts/workloads/autoscaling/horizontal-pod-autoscale/)） | 一轮采样 + 指标聚合 + 调度 + 拉镜像 + 加载模型，分钟级才见效；秒级尖峰根本来不及 |
| 指标是"平均/滑动值" | 按 Pod 平均值计算，默认 10% tolerance 内不动作；还有 stabilization window 防抖 | 队列刚开始涨时不扩，等平均值越过阈值已经积压 |
| HPA 只扩 Pod，不扩节点 | HPA 修改 workload 的 replicas；节点由 Cluster Autoscaler 等组件另管 | 没有空闲 GPU 节点时，新 Pod 直接 Pending；节点扩容还要再等几分钟 |
| 新 Pod 冷启动极慢 | 驱动初始化 + 镜像拉取 + 权重加载 + CUDA graph/编译，分钟量级（§1） | 新副本还没 Ready，流量高峰已经过去；缩容又会把预热好的 prefix cache 丢掉 |
| token 吞吐不是固定产能 | 连续批处理下吞吐与延迟互相挤压；队列深、batch 大时单副本吞吐高但 TTFT 差 | "按吞吐扩副本"会把延迟目标与容量目标混为一谈 |

因此正确姿势是分层：

| 层 | 手段 | 作用 |
|---|---|---|
| 容量层（主） | 按 §3.6 与 [01 篇 §5] 的容量公式定副本数 + 预留 N+1 预热池 | 保证峰值有卡可用，不靠临时扩 |
| 准入层（主） | 网关按租户/优先级限流，超限返回 429 + `Retry-After` | 过载时保护已接入的请求，而不是让队列无限涨 |
| 粗调层（辅） | HPA 挂 `vllm:num_requests_waiting`、`vllm:time_to_first_token_seconds`、`vllm:kv_cache_usage_perc`，配长 stabilization window 与 `minReplicas` | 处理"持续数分钟以上"的趋势性负载 |
| 节点层（辅） | GPU 节点池 + Cluster Autoscaler | 给 HPA 扩出来的 Pod 提供落点；没有它，HPA 扩了也 Pending |

指标名以 vLLM 官方 metrics 文档为准（[vLLM Metrics](https://docs.vllm.ai/en/latest/design/metrics.html)）：`vllm:num_requests_running` / `_waiting` / `_swapped`、`vllm:kv_cache_usage_perc`、`vllm:time_to_first_token_seconds`（直方图）、`vllm:request_queue_time_seconds`。这些指标需经 custom metrics adapter 暴露给 HPA；别用"批利用率"这类没有稳定官方指标名的说法——要扩缩容，先确认指标真实存在。

各指标的水位示例判据（数字为工程经验起步值，上线后按真实流量校准）：

| 指标 | 水位判据（示例） | 判据出处逻辑 |
|------|----------------|-------------|
| `vllm:num_requests_waiting` | 超过 `--max-num-seqs` 的 10% 且持续 1 分钟 → 扩容 | 排队数超过单副本一个调度批容量的十分之一，说明现有副本一批消化不完、队列在趋势性增长——这是"卡真的满了"的直接信号 |
| TTFT P99 | 持续超目标 SLA（如交互类 2s 量级、批处理类放宽到 10s 量级，以业务 SLA 为准）→ 扩容 | 队列深度是因、TTFT 是果——用户只感知果，SLA 持续违约是扩容的最终判据，与队列指标互为对冲 |
| 缩容方向 | 低负载持续 **15 分钟**（长稳态窗口）才缩 | 窗口短于流量抖动周期就会反复扩缩：扩容还没生效又被缩掉、调度风暴连环触发——振荡 = 资源浪费与稳定性双输，宁慢缩勿振荡 |

### 3.4 多模型混部

卡供给紧张时用**分时复用**：白天在线推理、夜间跑批量评测/微调任务——不是"切换 Deployment 的权重"，而是给在线 Deployment 与批量 Job 打不同的 PriorityClass：夜间缩在线副本、扩批量 Job，高峰到来时高优先级 Pod 抢占低优先级批量 Pod（官方：[Pod Priority and Preemption](https://kubernetes.io/docs/concepts/scheduling-eviction/pod-priority-preemption/)）。混部的前提是两类负载的显存/卡型账能对上，且批量任务有 checkpoint、能承受被抢占（呼应 [教程 11-企业级架构主干/07-多租户隔离与资源治理] 的资源池思想）。

### 3.5 GPU 共享：MIG、时间片与 MPS

整卡独占是最稳的默认，但小模型/低峰时段会浪费显存。共享有三条路，隔离强度与适用边界完全不同：

| 方式 | 隔离级别 | Kubernetes 暴露方式 | 适用 | 风险 |
|---|---|---|---|---|
| **MIG**（Multi-Instance GPU，硬件分区） | 显存与计算单元**硬隔离**；A100 最多 7 个实例（[NVIDIA MIG 文档](https://docs.nvidia.com/datacenter/cloud-native/kubernetes/latest/index.html)） | device plugin `--mig-strategy`：`none`（不分，按整卡）、`single`（MIG 设备仍叫 `nvidia.com/gpu`）、`mixed`（按 `nvidia.com/mig-<slice>g.<mem>gb` 分型号暴露） | 小模型、多租户、需要稳定显存边界 | 分区固定，长上下文/大 batch 可能放不下；不是所有卡型支持 |
| **时间片**（CUDA time-slicing） | 仅时间复用，**无显存/故障隔离**——同一张卡上的工作负载共享显存与故障域，一个崩全崩（[device plugin 文档](https://github.com/NVIDIA/k8s-device-plugin)） | 配置 `sharing.timeSlicing.resources[].replicas`：一张物理卡广告成 N 份 | 开发/测试、低优先级批处理、模型很小且显存可控 | 互相抢显存与算力；对 TTFT SLA 是灾难；生产在线池慎用 |
| **MPS**（Multi-Process Service） | 空间分区，限制每个 client 的显存与计算份额 | device plugin `sharing.mps`（官方标注 experimental；与 MIG 不兼容） | 需要比时间片更强的隔离、又不想切 MIG | 兼容性与运维复杂度；不是所有场景稳定 |

**判据**：共享只在"模型 + KV Cache 能舒服装进一份切片，且 SLA 能容忍邻居干扰"时成立。在线主池优先 MIG（硬隔离）或整卡；时间片只给开发/批处理；MPS 先小范围验证。共享配置是**节点级**的（同一节点所有 GPU 用同一种共享方式），不能按卡单独配——这意味着节点池要按"共享策略"再分一层。共享后 `nvidia.com/gpu` 的"1"不再等于"一整张卡"，容量公式（§3.6）里的 HBM 要按切片显存算；`--gpu-memory-utilization` 也只能在切片内部再留余量。

### 3.6 显存与上下文容量账：一个 Pod 能装多少并发

副本数不是拍脑袋定的，先算**单卡/单 Pod 能装多少 token 的 KV Cache**。公式与完整推导见 [01 篇 §4.7/§5]，这里给部署侧可直接代入的版本：

```text
weights_bytes      = 参数量 × 每参数字节          // BF16=2, FP8=1, INT4≈0.5 + 量化开销
kv_bytes_per_token = 2 × L_attn × H_kv × d_head × kv_bytes   // 2 = K 和 V
kv_pool_bytes      ≈ HBM × gpu_memory_utilization − weights_bytes − activation/workspace
并发序列上限       ≈ kv_pool_bytes ÷ (kv_bytes_per_token × 平均上下文token数)
```

算例（**假设值，仅演示推导**）：32B 稠密模型、80GB 卡、`--gpu-memory-utilization 0.90`、`L_attn=32`、`H_kv=8`、`d_head=128`、KV 用 FP16（2 字节）、activation/workspace 预留 4GB、平均上下文 8K token。

| 权重精度 | 权重显存 | 可用于 KV | 每 token KV | KV 可容纳 token | 8K 上下文下并发序列 |
|---|---|---|---|---|---|
| BF16 | 64GB | 72 − 64 − 4 = **4GB** | 2×32×8×128×2 = 128KiB | 4GiB ÷ 128KiB ≈ 32,768 | ≈ 4 |
| FP8 | 32GB | 72 − 32 − 4 = **36GB** | 同上（KV 仍 FP16） | ≈ 294,912 | ≈ 36 |

两个反直觉点：

1. **权重精度直接决定并发**——不是"量化只省显存"，而是"省下来的每一 GB 都变成 KV 容量"，并发近似线性放大（前提是算力没先成为瓶颈）。
2. **上下文长度是分母**——同一份 KV 池，平均上下文从 8K 涨到 32K，并发掉到 1/4。产品上"支持 128K 上下文"和"128K 下还能扛多少并发"是两个问题；`--max-model-len` 设得越大，单序列可占的 KV 上限越高，调度器越难凑出大 batch。

部署侧三个旋钮：**权重量化**（[01 篇 §3.4] 的准入评估）、**KV Cache 量化**（`--kv-cache-dtype fp8`，KV 字节数减半，容量近似翻倍）、**张量并行 TP**（权重与 KV 池按卡分摊，但卡间通信有代价）。prefix caching 命中率高时，等效容量还会再放大——它省的是"重复前缀的 KV"，不是"每个 token 的 KV"（[01 篇 §2.2]、[05 篇]）。

### 3.7 PD 分离的部署形态：两套池子 + 一条 KV 通道

[00 篇 §2] 给了 PD 分离的定性（Prefill 吃算力、Decode 吃带宽），[05 篇 §5] 讲了 KV 怎么搬。落到 K8s，形态是**两套独立的工作负载 + 一个路由/代理**：

| 组件 | 形态 | 调度要点 |
|---|---|---|
| Prefill 池 | 独立 Deployment（或 StatefulSet），vLLM 开 KV connector（如 `--kv-transfer-config` 指定 `NixlConnector` 等） | 偏算力，按 prompt token 速率扩；与 Decode 池同卡型/同高速网络域 |
| Decode 池 | 独立 Deployment，接收 prefill 传来的 KV 后继续逐 token 生成 | 偏显存带宽，按运行序列数/KV 占用扩；需要更大的 KV 池 |
| 代理/路由 | 能把请求拆成 prefill + decode 两跳的网关（vLLM 官方示例用 proxy） | 负责 KV 传输参数、失败回退；是新的单点，要做高可用 |

两条官方边界必须写进设计文档：**① 该特性在 vLLM 文档中标注为 experimental**；**② 官方明确"Disaggregated prefill DOES NOT improve throughput"**——它买的是 TTFT 与 ITL 的解耦、尾延迟可控，代价是 KV 跨实例传输与更复杂的部署（[vLLM Disaggregated Prefilling](https://docs.vllm.ai/en/latest/features/disagg_prefill.html)）。所以判据是"长 prompt + 对 TTFT/ITL 有独立 SLA"，不是"想提吞吐"。K8s 侧还要给 KV 通道留带宽：同节点用 NVLink/PCIe，跨节点走 RDMA/IB；把两池放在同一可用区/机架，别让 KV 传输绕远路。

### 3.8 滚动更新、探针与优雅退出：SSE 流不能"一刀切"

GPU 推理的滚动更新比普通服务多三个约束：**新 Pod 起得慢、GPU 节点不够 surge、SSE 连接是长连接**。

**探针分工**（官方：[Pod Lifecycle - Container probes](https://kubernetes.io/docs/concepts/workloads/pods/pod-lifecycle/#container-probes)）：

| 探针 | 管什么 | 推理服务的配法 |
|---|---|---|
| `startupProbe` | 启动是否完成；成功前 liveness/readiness 都不跑 | 探 `/health`，`periodSeconds: 10`、`failureThreshold: 60`（最多等 10 分钟，按模型大小调）——**这是替代 `initialDelaySeconds` 的正解** |
| `readinessProbe` | 能否接流量；失败则从 EndpointSlice 摘除 | 探 `/health`；vLLM 的 `/health` 在引擎可用时才返回成功（源码 `vllm/entrypoints/serve/instrumentator/health.py` 的 `check_health`） |
| `livenessProbe` | 进程是否卡死；失败则重启容器 | 阈值放宽（如 30s×5），别把"模型还在加载/一次长 GC"误判成死亡——有 startupProbe 兜底后，liveness 不需要很激进 |

**滚动更新的两个 GPU 特有坑**：

- `maxSurge` 默认 25%（官方：[Deployment](https://kubernetes.io/docs/concepts/workloads/controllers/deployment/)）——对 GPU 来说，surge 出来的新 Pod 需要**额外的整卡**。节点池没有空卡时，新 Pod 会 Pending，滚动卡住。要么预留 1 张卡的 surge 空间，要么显式设 `maxSurge: 0` + `maxUnavailable: 1`（接受短暂容量下降）。
- `minReadySeconds` 默认 0；建议设几十秒，让新 Pod 在 Ready 后再稳定一会儿才被算作可用，避免"刚 Ready 就被判定成功、随即因显存/编译问题崩溃"的假成功。`progressDeadlineSeconds` 要大于"拉镜像 + 加载模型 + minReadySeconds"的总预算，否则 Deployment 会误报 `ProgressDeadlineExceeded`。

**优雅退出**：Pod 删除时默认 `terminationGracePeriodSeconds` 30 秒（官方：[Pod Termination](https://kubernetes.io/docs/concepts/workloads/pods/pod-lifecycle/#pod-termination-flow)）；先跑 `preStop`，再发 SIGTERM，同时控制面把 Pod 从 EndpointSlice 摘除。推理 Pod 的退出预算要覆盖"排空在途 SSE 流"的时间——要么把 grace 调到大于最长生成时间，要么在 `preStop` 里主动停止接收新请求并给在途流一个上限。**不要**让 30 秒默认值把长回答拦腰截断：前端看到的是"流突然结束"，后端日志里却是正常的 SIGTERM。

## 4. 模型热加载与换版不重启

先说结论：**vLLM 没有进程内权重热加载**——权重在启动时一次性载入显存，"换权重"在 vLLM 语境里就是"换进程"。所以"换模型版本不重启（Java 应用）"的正确实现位置不在推理进程内，而在**部署层（K8s）与 Java 路由层（Spring AI）的接缝上**。

### 4.1 vLLM 场景的有限做法

| 做法 | 本质 | 适用边界 |
|------|------|---------|
| K8s 滚动更新 | 新 Pod（新权重）过 readiness `/health` 门控（§3.8）就绪后，旧 Pod 摘除——**新进程替换旧进程**，Service 负载均衡挡在前面，Java 侧无感 | 常规发版，无需流量对照 |
| 双 Deployment + 权重切换 | 新旧两套 Deployment 并存，路由层按权重切流量，旧版排空后缩容（金丝雀/蓝绿在 GPU 域的投影） | 量化版准入（[01 篇 §3.3] 门禁）、微调产物上量前的对照灰度 |
| LoRA 动态加载 | `--enable-lora` 启动后，经 vLLM API **运行中**加载/卸载 LoRA 适配器——唯一真正"进程内热换"的官方能力 | 只换行为不换基座（[教程 20-AIInfra与推理部署/03-微调与数据回流决策] LoRA 路线的产物）；换基座/换量化位宽不适用 |

三个做法共享一条隐含代价：**任何换进程都让 prefix cache 归零**——[01 篇 §2.2] 那笔 Agent 场景的 TTFT 收益（System Prompt+工具 Schema 前缀复用）在新实例上暂时消失，放量前先预热（回放一批真实请求），否则换版瞬间表现为 TTFT 尖刺，容易被误判为"新模型变慢了"。

### 4.2 Java 侧的正确姿势：多端点注册 + 健康探测 + 权重切换

Spring AI 侧不要试图"进程内换权重"——那是把推理引擎的能力面误当 Java 的能力面。2.0.0 的正确抽象是**一个模型版本 = 一个 vLLM 端点 = 一个 `ChatModel` 实例**（`OpenAiChatModel.builder()` 为 2.0.0 真实 API，实例构造走自动装配同款链路：`openAiClient(base-url/api-key)` → `builder().options(...).build()`，字节码实证沉淀于 `scripts/api-baseline-spring-ai-2.0.0.md`），"换版"由此降维成路由表换一个条目：

```java
// Spring AI 2.0.0 —— 模型版本端点注册表（架构示意）
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.ai.chat.model.ChatModel;

public class ModelVersionRegistry {

    record Endpoint(String baseUrl, ChatModel model) {}

    private final Map<String, Endpoint> endpoints;               // "v7b-fp16" / "v7b-int4" / ...
    private final AtomicReference<String> active = new AtomicReference<>("v7b-fp16");

    /** 业务侧唯一入口：换版 = 换一个原子引用，Java 进程零重启 */
    public ChatModel current() {
        return this.endpoints.get(this.active.get()).model();
    }
    // 健康探测：vLLM 原生 GET {base-url}/health，WebClient + Reactor 定时探活、
    // DOWN 即摘除——[教程 11-企业级架构主干/13-模型路由与降级] 的降级思想平移到实例层；
    // 探测调度禁止阻塞 EventLoop（[教程 03-WebFlux与响应式编程/06-线程模型与调度器]）
}
```

上面注册表依赖的 `OpenAiChatModel` 构造入口规格如下（铁律 0 实证，来源 spring-ai-openai 2.0.0）：

| 成员 | 完整签名 | 说明 |
|------|---------|------|
| 静态工厂 | `public static OpenAiChatModel.Builder builder()` | 无参静态工厂；连接信息经自动装配的 `OpenAiClient(base-url/api-key)` 注入，再链 `options(...)` 设默认选项、`build()` 出实例——每端点一个实例，即注册表里的一条 `Endpoint` |
| 默认选项 | `OpenAiChatOptions.builder()` → `.model(String)` 等 → `build()` | 传入 `options(...)` 的选项对象；`.model(String)` 声明在 `ChatOptions.Builder` 契约、由 `DefaultChatOptionsBuilder` 实现（javap 实证） |

这个姿势把两套既有教程能力直接接到推理侧：**路由降级**（[教程 11-企业级架构主干/13-模型路由与降级]——端点即路由条目，探测失败自动摘除）与**灰度发布**（[教程 11-企业级架构主干/10-灰度发布与版本管理]——权重切换就是流量切分，1%→10%→100% 每档跑一遍 [01 篇 §3.3] 的金标准对照，量化版上量即闭环）。

```mermaid
sequenceDiagram
    autonumber
    participant K as K8s
    participant R as Java 路由层<br/>（端点注册表）
    participant V1 as vLLM v1（现役）
    participant V2 as vLLM v2（新版本）
    K->>V2: 滚动部署新版本<br/>（readiness /health 门控）
    R->>V2: 健康探测通过 →<br/>注册进端点表（权重 0%）
    R->>V2: 灰度放量 1%→10%<br/>（金标准集在线对照）
    Note over R: 三项指标达标：JSON 合法率 /<br/>工具成功率 / 业务任务分
    R->>V2: 切换 100%（原子引用换 active）
    R->>V1: 摘除端点、排空在途请求
    K->>V1: 缩容下线旧版本
    Note over R,V2: V2 的 prefix cache 已随灰度流量预热，TTFT 恢复稳态
```

反模式一条：**改模型目录里的权重文件后期望运行中生效**——这在 vLLM 能力面上不存在，等价于"带着缓存不一致风险的重启"；部署侧老老实实滚动，Java 侧老老实实切引用。

## 5. 可观测与成本归因

监控要分三层：**GPU 硬件层用 DCGM Exporter，推理服务层用 vLLM 指标，应用层用 Micrometer**——三者不是一套东西，别指望 Micrometer 直接采到 GPU 指标。

**GPU 硬件层**：NVIDIA DCGM Exporter 以 DaemonSet 方式暴露 Prometheus 指标（[DCGM Exporter](https://github.com/NVIDIA/dcgm-exporter)、字段定义见 [default-counters.csv](https://github.com/NVIDIA/dcgm-exporter/blob/main/etc/default-counters.csv)）。最常用的几个：

| 指标 | 含义 | 用它判断什么 |
|---|---|---|
| `DCGM_FI_DEV_GPU_UTIL` | GPU 利用率（%，采样周期内有 kernel 活跃的时间占比） | 低 → 没喂饱（batch 太小/CPU 瓶颈）；**高不等于高效**，它不告诉你 SM 占用率或显存带宽是否打满 |
| `DCGM_FI_DEV_FB_USED` / `_FREE` | 显存已用/空闲（MiB） | 逼近上限 → OOM 风险；与 vLLM 的 KV 指标对照看 |
| `DCGM_FI_DEV_MEM_COPY_UTIL` | 显存拷贝利用率（%） | Decode 阶段偏高是正常的（逐 token 读写 KV） |
| `DCGM_FI_DEV_POWER_USAGE` / `_GPU_TEMP` | 功耗/温度 | 降频、散热与机架容量 |
| `DCGM_FI_DEV_XID_ERRORS` | 最近的 XID 错误码 | 非 0 → 节点硬件/驱动异常，考虑隔离节点 |
| `DCGM_FI_DEV_NVLINK_BANDWIDTH_TOTAL` | NVLink 总带宽 | 多卡 TP/PD 分离时判断卡间通信是否成为瓶颈 |

**推理服务层**：vLLM 的 `/metrics` 给的是"请求视角"——`vllm:num_requests_running/_waiting/_swapped`、`vllm:kv_cache_usage_perc`、`vllm:time_to_first_token_seconds`、`vllm:request_queue_time_seconds`、`vllm:prefix_cache_hits/queries`（[vLLM Metrics](https://docs.vllm.ai/en/latest/design/metrics.html)）。硬件指标回答"卡累不累"，服务指标回答"用户等多久"——扩容判据以后者为主、前者为辅（§3.3）。

**应用层**：Spring AI 侧的 Token 计量、租户标签、工具调用耗时用 Micrometer 埋点（[教程 11-企业级架构主干/03-全链路可观测性]），与上面两层在 Prometheus/Grafana 查询层汇合。**归因的关键接缝**：DCGM 不知道租户，vLLM 不知道业务租户——租户/模型维度的成本必须由网关或应用层在请求入口打标，再把 token 数 join 到卡时账上。

**成本账**：`每百万 token 成本 = (单卡时价 × 副本数 × 小时数) ÷ (同期输出 token 数 ÷ 10^6)`。等价的单副本形式是 `单卡时价 ÷ (tokens/s × 3600) × 10^6`。三个立刻能用的判据：

- **卡时利用率**：`实际输出 token 数 ÷ 理论峰值 token 数` 低 → 先查 batch/上下文/prefix cache，别急着加卡（[01 篇 §2]）。
- **闲置成本**：预热池的 N+1 副本是保险，不是浪费；但要按月核对"保险成本 vs 冷启动事故成本"。
- **共享降本**：小模型用 MIG/时间片把一张卡拆给多个租户（§3.5）；在线主池别为了省钱上时间片，TTFT 抖动会把省下的钱吐回去。

「想深入评估工具链？→ [教程 16-评估与可观测生态/00-Langfuse与Ragas集成]」

## 适用场景

- 自建推理已过 POC 验证、需要上 K8s 做生产部署与弹性伸缩的阶段
- 多模型版本并行灰度（量化版准入、微调产物对照）需要换版不重启 Java 应用
- GPU 供给紧张、需要分时复用与削峰（溢出到商用 API）的平台化运营

## 不适用场景

- 开发机/边缘单机跑模型——没有 K8s 与 GPU 池的语境，直接看 [教程 20-AIInfra与推理部署/04-Ollama本地模型部署与SpringAI集成]
- 期望推理进程内热换权重——vLLM 能力面上不存在（§4 的结论），换进程才是正确路径
- 单实例低流量推理——预热池/自定义指标 HPA 的治理成本收不回来

## 6. 小结

GPU 调度的思维模型一句话：**把"卡"当成最贵的资源池来治理**——独占分配防干扰、容量公式定盘 + 预热池防冷启动、准入控制削峰、分时复用/共享提利用率；HPA 只是外圈粗调，不是弹性主力。换版一句话：**vLLM 没有进程内热加载——换版是 K8s 滚动 + Java 路由切引用，不是推理进程内换权重**。这些全部是 Java 架构师已有的治理能力向 GPU 域的平移，与 [教程 11-企业级架构主干/00-管控分离架构] 的 Control Plane 视角天然契合：推理平台本身就是 Agent 中台的 Data Plane 底座。

### 合上书自测

1. GPU 调度与 CPU 调度的三个本质差异是什么？由此推出推理平台调度核心目标的三个关键词。
2. `nvidia.com/gpu` 的 requests/limits 有什么硬约束？为什么调度器看到"1 卡"不等于"这张卡还有显存"？
3. MIG、时间片、MPS 的隔离级别各是什么？在线主池为什么优先 MIG/整卡而不是时间片？
4. 用 KV Cache 公式算：32B BF16 模型在 80GB 卡（util 0.90、activation 4GB、KV FP16、平均 8K 上下文）大约能扛多少并发？换 FP8 权重后为什么并发会涨？
5. HPA 为什么不能挂 GPU 利用率？即使挂自定义指标，它的五条结构约束是什么？推理弹性的主力手段是什么？
6. PD 分离在 K8s 里是什么形态？官方对"它提升吞吐"这件事的明确表态是什么？
7. startupProbe、readinessProbe、livenessProbe 在推理 Pod 上各管什么？滚动更新时 `maxSurge` 为什么会把 GPU 集群卡住？
8. DCGM 的 `DCGM_FI_DEV_GPU_UTIL` 高，为什么不等于"推理效率高"？租户成本归因要在哪一层打标？
