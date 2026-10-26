# Transformer 架构：注意力机制的本质

> 「本文是对 [教程 00-Agent基础与核心/05-RAG检索增强生成 §2] 的深入展开」
>
> **定位**：讲透 Transformer 的注意力机制本质——RAG/Embedding/上下文窗口等一切 LLM 工程概念的数学地基。从"为什么 Spring AI 工程师要懂它"出发，到自注意力、多头机制与位置编码，止于工程视角的启示（上下文窗口为什么贵、KV Cache 为什么可行）。
>
> **读者画像**：想真正理解 LLM 底层原理（而不是只会调 API）的 Java 开发者；无数学前置，公式均配直觉解释。
>
> **前置阅读**：[教程 00-Agent基础与核心/05-RAG检索增强生成 §2]（知道 Embedding/Transformer 在 RAG 里扮演什么角色即可，本篇从零讲机制）。
>
> 技术栈：Spring Boot 4.1 + Spring AI 2.0.0 + WebFlux + Java 21

## 1. 为什么 Spring AI 工程师要懂 Transformer

`ChatClient`、`EmbeddingModel`、`VectorStore` 这些抽象屏蔽了底层模型细节，日常开发并不需要写 attention 代码。但理解 Transformer 的工程师在以下场景拥有显著优势：

- **调参时知道每个参数在改什么**：`temperature` 影响的是 softmax 平滑度，`top_p` 截断的是概率分布尾部，`repetition_penalty` 改的是 logits 缩放——不懂前向过程就只能瞎试。
- **读懂 RAG 失败的原因**：检索片段为什么"明明在文档里却没被采用"？往往与 attention 的远程衰减、上下文窗口的"位置编码截断"有关。
- **架构决策有依据**：选 8K 还是 128K 上下文？是否值得做 KV cache？长文档切分粒度怎么定？这些都需要回到模型工作机制。

本文自底向上拆解 Transformer，重点放在与 Spring AI 应用层直接相关的工作机制上。

## 2. 整体结构：Encoder、Decoder 与三大家族

先回答"为什么需要它"。Transformer（2017）之前的霸主是 RNN/LSTM：句子一个词一个词地读，用一个**隐藏状态**当"中转站"，把前文信息带给后文。这个设计有两个致命伤，同一个长句就能演示第一个：

```mermaid
sequenceDiagram
    autonumber
    participant Cat as 词1「猫」
    participant H as 隐藏状态 h（中转站）
    participant It as 词50「它」

    Cat->>H: 语义写入（浓度 100%）
    Note over H: 每读一个词，旧信息就被新词混合稀释一次
    H->>H: 稀释 ×48
    H->>It: 传到第 50 词时，「猫」只剩零星信号
    Note over It: 「它」指代不清 → 理解走偏
```

这张图是 RNN 的命运：**信息靠"传话"逐站接力，传得越远稀释得越狠**（长程依赖难学），而且必须逐词串行——前一个词没算完，后一个词动不了（训练无法并行）。Transformer 用注意力把"传话"换成"广播"：任意两个词**直接连线**，不再经过中转。

```mermaid
sequenceDiagram
    autonumber
    participant It as 词50「它」
    participant Cat as 词1「猫」
    participant Fish as 词49「鱼」

    It->>Cat: 直接算相关度 Q·K（一步到位，无中转稀释）
    It->>Fish: 也直接算，按分数加权吸收
    Note over It,Fish: 所有词两两直连 → 既看得见 50 词前的主语，也能并行训练
```

"广播取代传话"就是自注意力的本质，§5 拆它的内部机制；下面的谱系图先给出这块地基上长出的三大家族。

Transformer 论文（Attention Is All You Need, 2017）提出的是 Encoder-Decoder 结构。今天的模型分三大谱系：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    T[Transformer]
    T --> E[Encoder-only<br/>BERT / Embedding 模型]
    T --> D[Decoder-only<br/>GPT / Claude / Llama / Qwen]
    T --> ED[Encoder-Decoder<br/>T5 / BART]
    E -->|任务| E1[文本理解<br/>分类/相似度/Embedding]
    D -->|任务| D1[文本生成<br/>对话/补全/Agent]
    ED -->|任务| ED1[序列到序列<br/>翻译/摘要]
```

| 谱系 | 代表模型 | 典型用途 | Spring AI 对应 |
|------|---------|---------|----------------|
| Encoder-only | BERT、bge、e5 | Embedding、分类 | `EmbeddingModel` |
| Decoder-only | GPT-4、Claude、Qwen | 对话、生成、Agent | `ChatModel` |
| Encoder-Decoder | T5、BART | 翻译、摘要 | `ChatModel`（少用） |

**今天 95% 的 LLM 应用是 Decoder-only**——这是 ChatGPT/Claude/Qwen 等大模型的主流架构。本文重点讲 Decoder-only，Encoder-only 留到 [01-Embedding原理] 详述。

## 3. Token：Transformer 的最小单元

模型不直接处理字符，而是处理 **token**。token 由 tokenizer（BPE、WordPiece、SentencePiece）从文本切分得到，介于"字符"和"词"之间。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    A["文本：'Hello, 世界!'"] --> TK[Tokenizer BPE]
    TK --> T1["[15496] Hello"]
    TK --> T2["[11]    ,"]
    TK --> T3["[8886]  世"]
    TK --> T4["[1023]  界"]
    TK --> T5["[0]      !"]
    T1 & T2 & T3 & T4 & T5 --> E[Embedding Layer]
```

关键工程含义：

- **中文与英文的 token 效率不同**：中文常 1 字 = 1~2 token，英文 1 词 ≈ 1.3 token。同样的 token 预算，中文承载的信息密度更低。
- **代码 token 昂贵**：缩进、括号、关键字都会消耗 token。给 Agent 喂大段代码时务必做摘要。
- **token 数直接决定成本与延迟**：OpenAI 按 input+output token 计价；延迟与生成长度近似线性。Spring AI 的 `Usage` 对象能读出这些字段，应进入 Observability 指标。

## 4. Embedding：从 token 到向量

每个 token 通过一个可学习的 embedding 矩阵映射为 d 维向量（d=4096/8192 等模型规格）。这一层本质是"查表"：`embedding = W[token_id]`。

但这只是**静态 embedding**——同一个词在任何句子里都是同一个向量。Transformer 的核心创新是在此基础上叠加**多层动态上下文**，让每个 token 的表示随周围 token 变化。

```
"苹果" 在 "吃了一个苹果" 和 "苹果发布了 iPhone" 里
静态 embedding 相同
经过多层 attention 后的表示截然不同
```

这就是为什么 `EmbeddingModel`（只用静态 embedding 或浅层 encoder）对多义词效果差，而完整 LLM 不存在这个问题。

## 5. 自注意力：Transformer 的核心机制

### 5.1 直觉

对序列中的每个 token，注意力机制问三个问题：

- **Query（Q）**：我（当前 token）想找什么样的信息？
- **Key（K）**：我（其他 token）能提供什么样的信息？
- **Value（V）**：如果我（其他 token）被选中，我会贡献什么内容？

最终输出 = softmax(Q·K^T / √d) · V。这是一个**加权平均**：当前 token 对每个其他 token 算一个"相关度分数"，然后按分数加权求和。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph token["当前token 计算'它'的输出"]
        Q1[Query: '它'要找指代对象] --> S1
        K2[Key: '猫'是名词/主语] --> S1
        K3[Key: '鱼'是名词/宾语] --> S1
        S1["分数 = Q·K"] --> W1[Softmax 权重]
        W1 -->|0.7| V2[Value: '猫'的内容]
        W1 -->|0.3| V3[Value: '鱼'的内容]
        V2 --> OUT[输出: 含义≈'那只猫']
        V3 --> OUT
    end
```

例：句子 "猫吃了鱼，它很满足" 中的 "它"，attention 分数会偏向 "猫"（主语、语义匹配），最终 "它" 的表示被注入了 "猫" 的语义。

### 5.2 多头注意力（Multi-Head Attention）

单一 attention 只能学一种"关注模式"。多头并行多个 attention，每个头学不同模式：有的头专门看句法依赖、有的看指代消解、有的看实体关系。最终拼接所有头的输出做线性变换。

```
head_1: 语法角色（主谓宾）
head_2: 共指消解（"它"→"猫"）
head_3: 实体关系（"苹果"→"公司"）
...
head_h: 长距离依赖
```

层数（depth）和头数（heads）共同决定模型的"理解力"。GPT-4 / Claude 这类模型通常 32~96 层，每层 32~128 头。

### 5.3 因果掩码（Causal Mask）：Decoder 的关键约束

Decoder-only 模型生成文本时**只能看到左侧 token**，不能看右侧（否则训练时就泄露了答案）。为什么非要一道"掩码"？看一次没有它会发生的事——训练目标是"每个位置用左侧预测下一个词"，而无掩码时右侧答案就摆在眼前：

```mermaid
sequenceDiagram
    autonumber
    participant T3 as 未来词 t3「满足」
    participant T2 as 当前词 t2「很」
    participant Pred as 预测任务

    Note over T3,Pred: 训练目标：t2 只用左侧预测 t3
    T3->>T2: ✗ 无掩码时 t2 直接看见 t3（答案本尊）
    T2->>Pred: 拿着答案去"预测"答案 → 100% 命中
    Note over Pred: 损失虚低，模型学到的是"抄答案"不是"做预测"
```

因果掩码就是切断这条作弊通道的物理手段：在 attention 分数矩阵上把"看右侧"的位置强制置为 -∞，softmax 之后权重精确为 0——未来 token 不是"少看一点"，是**完全不可见**。

这条约束有一个直接的工程后果：**Decoder 推理无法并行**——生成第 N 个 token 必须等前 N-1 个生成完。这是 LLM 流式逐字输出、且长文本延迟随长度增加的根本原因。

## 6. 位置编码：让模型知道顺序

attention 本身是**置换不变的**（打乱 token 顺序结果不变）。为了让模型感知顺序，必须在输入里注入位置信息。

| 方案 | 代表模型 | 特点 |
|------|---------|------|
| 正弦位置编码 | 原始 Transformer | 绝对位置，外推性差 |
| 可学习位置编码 | GPT-2、BERT | 训练长度固定，超出失效 |
| ALiBi | BLOOM | 偏置随距离衰减，可外推 |
| RoPE（旋转位置编码） | Llama、Qwen、DeepSeek | 通过旋转变换编码相对位置，外推性强 |

今天主流大模型几乎都用 **RoPE**。它的关键性质：

- 编码的是**相对位置**（两个 token 的距离），而非绝对位置。
- 通过旋转矩阵作用在 Q 和 K 上，attention 内积天然变成"距离的函数"。
- **外推性**：训练时见过的最大长度之外，仍能给出合理（虽非完美）的位置信号——这就是为什么很多模型支持"扩展上下文"（如 32K → 128K）。

理解 RoPE 后，下面两个工程问题就有答案：

- **为什么模型有"最大上下文长度"**：训练时 RoPE 见过的距离有上限，超出后位置编码失真。
- **为什么长上下文不一定效果好**：虽然有外推，但 attention 的远程信号本就稀薄（详见 §7），扩展窗口 ≠ 提升远程理解。

**★ 原理修正（2026-10-22 深化补）：RoPE 的"外推"口径要收窄**。上表"外推性强"的表述容易让初学者以为"RoPE 天生能把窗口开到训练长度之外"——业界共识恰好相反：RoPE **直接硬外推**的效果很差，超出训练长度后困惑度会急剧劣化（ALiBi 论文用实验实证了旋转位置编码直接外推失败，Press et al. 2022, [Train Short, Test Long](https://arxiv.org/abs/2208.10446)）。今天模型"32K → 128K"的窗口扩展，工程上靠的是**对 RoPE 做插值或缩放、再用长文本微调**：Position Interpolation 把位置坐标线性压缩回训练范围（Chen et al. 2023, [Extending Context Window of Large Language Models via Positional Interpolation](https://arxiv.org/abs/2306.15595)）；NTK-aware 缩放与 YaRN 则按频段差异化缩放旋转角（Peng et al. 2023, [YaRN](https://arxiv.org/abs/2309.00071)）。所以 RoPE 的准确读法是：**它是"可插值、可缩放"的相对位置编码——这个性质让它成为一切窗口扩展方案的标准底座**，而不是"天生外推强"。上表"外推性强"一行按此口径理解。

#### 新手第一坑①：把上下文窗口当成"模型的记忆"

初学者最常见的问法是："模型不是有 128K 的记忆吗，为什么记不住我昨天说的话？"直觉边界在这里：**窗口不是记忆，是注意力的工作台面**。窗口外的信息不是"忘了"，是**这一轮请求里根本没进过模型**——"忘了"意味着信息进来过、后来丢了；窗口截断是推理期的硬边界，模型对"窗口外发生过什么"没有留下任何本轮可用的信号。所以"让模型记住"的唯一途径不是等它回忆，而是**把内容重新取回来装进窗口**——这正是记忆系统（会话历史裁剪、摘要压缩）和 RAG 在架构上干的事。

再往深一层：进了窗口也只保证"**能被看见**"，不保证"**会被看见**"——§7 的远程衰减意味着窗口中段的信息照样可能被忽略。完整的心智模型是两道门：先过窗口这道硬门（token 计数问题），再过注意力这道软门（摆放位置问题）。

→ [教程 01-LLM基础与Prompt工程/02-上下文窗口与Token §2]（窗口构成与超限行为）；"取回来"的工程形态见 [教程 00-Agent基础与核心/04-记忆与会话管理]。

## 7. 注意力的"远程衰减"与长上下文困境

实验观察：标准 attention 对**近距离 token**的关注权重远高于远距离。这有数学根源——softmax 归一化后，分数会被"赢家"主导，远处弱信号几乎被忽略。以长序列第 1000 个 token 为例，它的注意力权重分布大致是：位置 1-100 累计约 80%，位置 100-500 累计约 15%，位置 500-1000 合计只剩约 5%——窗口远端的最后一段几乎"看不见"。

这条性质落到 RAG 场景，就是同一次请求的两种命运。关键片段明明检索对了，摆放位置不对也会翻车：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant S as Agent（RAG）
    participant M as LLM

    U->>S: 「退款手续费怎么算？」
    S->>S: 检索 10 个片段，全部相关
    Note over S: 关键片段恰好排在第 5 位——正中间
    S->>M: 10 个片段全量塞入上下文
    Note over M: 注意力集中在开头与结尾，中段被忽略
    M-->>S: 「未找到手续费相关说明」❌
    Note over S: 事实明明在窗口里，却没被看见
```

同样的片段，只改摆放位置：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant S as Agent（RAG）
    participant M as LLM

    U->>S: 同一个问题
    S->>S: 重排：最相关片段放最前，次相关放最后
    S->>M: 头尾摆放后的上下文
    M-->>S: 「手续费为原价 3%，7 天内免收」✅
```

两图对比就是本节的全部工程结论——**检索决定"进没进窗口"，摆放决定"会不会被看见"**：

- **"lost in the middle"**：长上下文里，中间位置的信息被忽略——把关键事实放在上下文开头或结尾时模型表现显著好于中间（Liu et al. 2023, [Lost in the Middle: How Language Models Use Long Contexts](https://arxiv.org/abs/2307.03172)）。
- **检索片段排序很重要**：把最相关的片段放在 prompt 头尾而非中间。
- **RAG 优于无检索长 prompt**：与其塞 100K 文档让 attention 自己找，不如先检索 top-5 精准喂入。

## 8. 前向传播的完整数据流

先把"一次生成请求从进到出"的全流程走一遍——前文所有机制（token、embedding、注意力、解码）在这条链上各就各位：

```mermaid
sequenceDiagram
    autonumber
    participant P as Prompt 文本
    participant TK as Tokenizer
    participant L as N 层 Decoder（32~96 层）
    participant LM as LM Head
    participant S as 采样器

    P->>TK: 切分成 token 序列
    TK->>L: 查 embedding 表 + 注入位置信息
    L->>L: 每层：注意力（看见其他 token）→ FFN → 残差
    L->>LM: 最后一层输出 → 词表 logits
    LM->>S: 解码策略选出下一个 token
    Note over S,P: 新 token 拼回序列，回到第 3 步——直到终止符或长度上限
```

读图要点：整条链是一个**循环**——第 3~6 步每生成一个 token 就整体跑一遍，这就是 §5.3"无法并行"与 §10 KV Cache 价值所在的位置；其中第 3 步单个 Decoder 层的内部结构如下拆解：

一个 Decoder 层的内部：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    IN[输入: d维向量] --> N1[Layer Norm 1]
    N1 --> ATT[Multi-Head Causal Attention]
    ATT --> ADD1["+ 残差"]
    IN --> ADD1
    ADD1 --> N2[Layer Norm 2]
    N2 --> FFN[Feed-Forward Network<br/>两层 MLP 中间扩展 4x]
    FFN --> ADD2["+ 残差"]
    ADD1 --> ADD2
    ADD2 --> OUT[输出: d维向量 → 下一层]
    style ATT fill:#e1f5ff
    style FFN fill:#fff5e1
```

要点：

1. **残差连接**：每层输出 = 输入 + 子层变换，使深层网络可训练（梯度能直通）。
2. **Pre-LN**：现代模型用 Pre-LN（先归一化再进子层），训练更稳定。
3. **FFN 是参数量大头**：两个线性层中间夹 GELU/SwiGLU，中间维度通常是 d 的 4 倍。整个 Transformer 70%+ 参数在 FFN。
4. **层叠**：上述结构重复 L 次（L=32/64/96），最后一层输出经 LM head（线性层 + softmax）得到下一个 token 的概率分布。

## 9. 解码策略：从 logits 到 token

模型每一步输出的是一个**词表大小的 logits 向量**，需要"解码策略"把它变成最终 token：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    L[Logits 形状 V] --> SC[缩放: logits / temperature]
    SC --> TC{解码策略}
    TC -->|贪心| G[argmax 取最大]
    TC -->|top_k| K[只保留 k 个最大 其余 -inf]
    TC -->|top_p| P[累计概率 p 内的 token 其余 -inf]
    K --> SM[Softmax 概率]
    P --> SM
    G --> SM
    SM --> S[采样]
    S --> TOK[下一个 token]
```

| 参数 | 作用 | 调小 | 调大 |
|------|------|------|------|
| `temperature` | 缩放 logits | 更确定、保守、重复 | 更随机、多样、发散 |
| `top_p` | 核采样截断 | 候选更少、更确定 | 候选更多、更多样 |
| `top_k` | 截断候选数 | 同上 | 同上 |
| `max_tokens` | 生成长度上限 | 短回答 | 长回答，可能截断 |
| `frequency_penalty` | 抑制已出现 token | 重复多 | 重复少 |
| `presence_penalty` | 抑制已出现过的主题 | 主题集中 | 主题发散 |

工程经验：

- **代码生成 / 工具调用**：`temperature=0~0.3`，`top_p=0.9`，求稳定。
- **创意写作 / 头脑风暴**：`temperature=0.8~1.2`，求多样。
- **Eval 评估**：`temperature=0`（贪心），保证可复现。
- **生产环境避免极端值**：`temperature>1.5` 经常产生乱码，`top_p<0.1` 容易死循环。

Spring AI 通过 `ChatOptions` / `OpenAiChatOptions` / `DeepSeekChatOptions`（本体系经 `spring-ai-starter-model-openai` 走 DeepSeek 兼容通道）暴露这些参数，建议把它们做成**按场景预设的 profile**，而不是让业务代码每次手填。

#### 新手第一坑③：把 temperature 当成"模型的一部分"

新手直觉常是："temperature=0.2 的模型更聪明，temperature=1.0 的模型更笨。"——这把**采样参数**误当成了**模型能力**。

架构事实：temperature 不在 Transformer 网络里，不碰任何权重。它在整条流水线的**最后一站**生效——LM head 吐出词表 logits **之后**、softmax **之前**，对每个 logits 做一次除法（logits ÷ temperature）。分布的形状是模型算出来的，从分布里怎么选 token 是采样管的——**分布由模型给，选择由采样管**，两者是流水线上前后两站。（工程口径补一句：这套采样发生在模型服务端，Spring AI 侧的 `temperature(0.2)` 只是作为参数随请求发过去，本机不做任何计算。）

为什么这个区分值钱：排查"输出质量差"时先切一刀——**分布本身烂**（该想到的根本没想过：prompt 缺上下文、模型能力不够）→ 调采样救不了；**分布正常但选择歪**（总抽到长尾候选、答案飘忽）→ 这才是 temperature / top_p 的活。两把刀混着挥，你永远不知道哪次改动作数。

→ [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制 §1]（"掷骰子"的完整机制与八旋钮规格）。

## 10. KV Cache：推理加速的关键

生成第 N 个 token 时，前面 N-1 个 token 的 K、V 矩阵可以**复用**——它们在前一步已经算过且不依赖当前位置。先看没有缓存时每一步的真实开销：

```mermaid
sequenceDiagram
    autonumber
    participant R as 生成第 N 步
    participant F as 模型前向

    R->>F: 生成 t1 → 算 K1 V1
    R->>F: 生成 t2 → K1 V1 重算一遍 + 算 K2 V2
    R->>F: 生成 t3 → K1 V1 K2 V2 再重算 + 算 K3 V3
    Note over R,F: 没有"记住上一步"的机制，每步都把历史 K/V 全部重算
```

图上可见：每生成一个新 token，之前所有 token 的 K、V 都要陪着重算一遍——生成越长，浪费越大。KV Cache 的思路就是给前向挂一个"记事本"：

```mermaid
sequenceDiagram
    autonumber
    participant R as 生成第 N 步
    participant F as 模型前向
    participant KV as KV Cache

    R->>F: 生成 t1 → 算 K1 V1
    F->>KV: 存入 K1 V1
    R->>F: 生成 t2 → 只算新的 K2 V2
    KV-->>F: 取出 K1 V1 直接拼接
    R->>F: 生成 t3 → 只算新的 K3 V3
    KV-->>F: 取出 K1 V1 K2 V2 拼接
    Note over R,KV: 历史算一次存一次，每步只付"增量"
```

两张图对比即 KV Cache 的价值：把"每步全量重算"变成"每步只算增量"。它是 LLM 推理的核心优化，但也带来两个工程问题：

- **显存占用随上下文线性增长**：128K 上下文的 KV cache 可能比模型权重还大。这是长上下文推理昂贵的根本原因。
- **批处理冲突**：不同请求的 KV cache 不能混。这就是为什么 batch 推理对长上下文收益有限。

主流推理框架（vLLM、SGLang、TensorRT-LLM）的核心创新几乎都围绕 KV cache 的管理（PagedAttention 等）。详见 [教程 15-架构师进阶/02-Prompt缓存与KVCache]。

## 11. 训练阶段：预训练 → SFT → RLHF/DPO

| 阶段 | 数据 | 目标 | 产出 |
|------|------|------|------|
| 预训练 | 海量无标注文本 | 学语言规律 | Base 模型（只会续写） |
| SFT | 指令-回答对 | 学会"按指令回答" | Instruct 模型 |
| RLHF / DPO | 偏好对比数据 | 对齐人类价值观 | Chat 模型 |

**Spring AI 开发者通常直接用 Chat 模型**，但理解这个谱系能解释：

- **为什么 Base 模型不能直接做 Agent**：没经过 SFT，不会遵循指令。
- **为什么相同模型不同版本行为差异大**：SFT/RLHF 数据变化导致对齐方向改变。
- **为什么开源模型工具调用能力弱**：很多开源模型 SFT 数据里没有 function calling 格式，需要自己微调或用强约束 prompt。

#### 新手第一坑②：把幻觉当"bug"——它是训练目标的直接产物

看到模型一本正经地编造不存在的 API、编造参考文献，初学者的第一反应是"这模型有 bug"或"对齐没做好"。架构级的直觉是：**幻觉不是故障，是"下一 token 预测"这个训练目标的直接产物**。

回看上表：预训练的目标是**在海量文本上把"下一个最像的 token"预测好**——它优化的是**语言模式上的连贯**，不是**事实上的真伪**。对预测误差来说，"统计上接得顺"和"事实上为真"是同一件事：一段编造的参考文献在语言模式上完美（作者名格式对、期刊名风格像、年份合理），恰恰说明模型学到的是模式——而它没有内建"查证"机制来区分两者。所以模型"自信地编"不是异常：**流畅是它被训练去优化的东西，真实不是**。

SFT/RLHF 为什么只能缓解不能根除：对齐阶段教会模型"不确定就说不知道"的**新模式**（本质上仍是模式学习），但没给它事实校验器；权重里压着的参数化知识还会过时、记混。所以事实性从来不靠模型自觉，靠**架构外的两道防线**：让事实随窗口进来（RAG——检来的文本是模型本轮真正"看得见"的事实来源），和让幻觉被系统性抓出来（评估——把事实性当指标持续测）。

→ [教程 00-Agent基础与核心/05-RAG检索增强生成]（第一道防线）；[教程 16-评估与可观测生态/01-LLM-as-Judge工程化]（第二道防线）。

## 12. 解码参数在 Spring AI 中的落地

理解了 §9 的解码策略后，下面看它如何映射到 Spring AI 2.0 的 `ChatOptions`。不同任务场景应使用不同的参数 profile，而不是每次手填。

```java
/**
 * 按场景预设解码参数 profile。
 * 每个方法返回 Options Builder，供 ChatClient.prompt().options(...) 直接消费
 * （2.0 的 options 接收的是 ChatOptions$Builder，不是构建好的实例）。
 */
public class DecodeProfiles {

    /** 代码生成 / 工具调用：求稳定，低温度 */
    public static OpenAiChatOptions.Builder codeGeneration() {
        return OpenAiChatOptions.builder()
            .temperature(0.2)            // 2.0 Builder 方法无 1.x 的 with 前缀
            .topP(0.9)
            .maxTokens(4096)
            .frequencyPenalty(0.0);
    }

    /** 创意写作：求多样，高温度 */
    public static OpenAiChatOptions.Builder creativeWriting() {
        return OpenAiChatOptions.builder()
            .temperature(0.9)
            .topP(0.95)
            .frequencyPenalty(0.5)       // 抑制重复用词
            .presencePenalty(0.3);       // 鼓励主题发散
    }

    /** Eval 评估：贪心，可复现 */
    public static OpenAiChatOptions.Builder eval() {
        return OpenAiChatOptions.builder()
            .temperature(0.0)            // 贪心解码
            .topP(1.0)
            .seed(42);                   // 固定随机种子（Integer）
    }
}

// 使用示例：options(...) 接收 Builder
@Service
public class CodeAgentService {
    private final ChatClient client;

    public String generateCode(String spec) {
        return client.prompt()
            .user(spec)
            .options(DecodeProfiles.codeGeneration())
            .call()
            .content();
    }
}
```

这张表回答：`OpenAiChatOptions.Builder` 上解码相关方法的真实签名与参数类型——写 profile 前先对表，2.0 的 Builder 方法全部无 1.x 的 `with` 前缀（spring-ai-openai 2.0.0 `javap` 实证）。

继承链：`OpenAiChatOptions.Builder` → `DefaultToolCallingChatOptions.Builder` → `ChatOptions.Builder`——解码参数声明在顶层 `ChatOptions.Builder` 接口上，OpenAI 子类只做协变收窄。

| Builder 方法 | 参数类型 | 语义 |
|--------------|---------|------|
| `temperature(Double)` | `Double` | 缩放 logits 的温度系数；`null` = 不设置（透传模型默认） |
| `topP(Double)` | `Double` | 核采样概率截断 |
| `maxTokens(Integer)` | `Integer` | 生成长度上限 |
| `frequencyPenalty(Double)` | `Double` | 按出现频次惩罚，抑制重复用词 |
| `presencePenalty(Double)` | `Double` | 按"是否出现过"惩罚，鼓励新主题 |
| `seed(Integer)` | `Integer` | 固定随机种子，配 `temperature=0` 提升可复现性 |
| `model(String)` | `String` | 模型名（解码 profile 常与模型绑定一并预设） |

消费入口：`ChatClient.ChatClientRequestSpec` 只有一个泛型重载 `options(B optionsBuilder)`（`B extends ChatOptions.Builder<?>`）——**传 Builder，不传构建好的实例**（`javap` 实证：无 `options(ChatOptions)` 重载）。顶层接口上还有 `topK(Integer)`、`stopSequences(List<String>)` 等，签名形态与上表一致。

| Profile | temperature | top_p | 适用 |
|---------|-------------|-------|------|
| codeGeneration | 0.2 | 0.9 | 代码、工具调用、SQL |
| creativeWriting | 0.9 | 0.95 | 文案、头脑风暴 |
| eval | 0.0 | 1.0 | 评估测试、CI 回归 |
| 客服对话 | 0.5 | 0.9 | 日常对话 |

**生产环境禁忌**：`temperature > 1.5`（乱码）、`top_p < 0.1`（死循环）、`max_tokens` 不设上限（成本失控）。

## 适用场景与不适用场景

**适用场景**：想在调参时知道「为什么」（温度/重复惩罚/上下文截断背后是注意力与解码机制）；排查 RAG 质量问题时需要机制级归因（lost-in-the-middle、分块粒度影响召回）；读前沿论文（KV Cache/长上下文方案）需要的概念地基。
**不适用场景**：只想快速把 ChatClient 用起来（→ [教程 00-Agent基础与核心/01-Spring-AI框架入门]，本篇是原理地基不是上手教程）；训练/微调自己的模型（→ [教程 20-AIInfra与推理部署/03-微调与数据回流决策]，本篇只讲推理侧机制）；面试前的术语速记（本篇的深度在「能解释现象」，背结论没意义）。

## 13. 总结

Transformer 的核心是**多头自注意力**，它让序列中每个位置都能"看见"其他位置并加权融合信息。围绕这个核心，工程师必须建立以下心智模型：

1. **Token 是最小单元**：所有成本与延迟以 token 计，中文与英文效率不同。
2. **Attention 有远程衰减**：长上下文中中间信息容易丢失，RAG 检索 + 头尾摆放比超长 prompt 更可靠。
3. **RoPE 决定上下文上限**：训练时见过的最大长度外推能力有限，扩窗口 ≠ 改能力。
4. **解码策略直接影响输出**：`temperature/top_p` 是工程可调旋钮，按场景预设 profile。
5. **KV Cache 是推理加速命脉**：理解它才能解释为什么长上下文昂贵、为什么 batch 长请求收益差。
6. **训练谱系决定能力边界**：Base / Instruct / Chat 三档对应不同可用性，Agent 必须用 Chat 模型。

这些知识会在 [01-Embedding原理]（向量表示的几何性质）和 [02-上下文窗口与Token]（token 计数与窗口管理）继续延伸，并在 [教程 00-Agent基础与核心/05-RAG检索增强生成] 中被反复印证。理解了 Transformer，再回到 Spring AI 的 `ChatModel.call(prompt)` 时，那行代码背后发生的事情就有了形状。

## 14. 进阶衔接地图：原理学完，工程怎么接

本篇是原理地基——地基的价值要靠楼来兑现。下表把本篇每个机制接到它**最先兑现的工程决策域**：在哪类问题面前它会直接帮你做判断，以及体系内继续深入的去处。表中所有篇目均与本篇互补不重复，按需跳转即可。

| 本篇原理（出处） | 直接解释的工程问题 | 继续深入 |
|-----------------|-------------------|---------|
| Token 与分词（§3） | 计费、窗口预算、中英文密度差 | [教程 01-LLM基础与Prompt工程/02-上下文窗口与Token] |
| Embedding 与上下文表示（§4） | 多义词向量、检索质量 | [教程 01-LLM基础与Prompt工程/01-Embedding原理] |
| 自注意力与远程衰减（§5、§7） | RAG 片段摆放、lost in the middle | [教程 00-Agent基础与核心/05-RAG检索增强生成]；检索工程深水区见 [教程 15-架构师进阶/06-索引与检索工程深度] |
| 位置编码与上下文上限（§6） | 选 8K 还是 128K、窗口扩展的真实代价 | [教程 15-架构师进阶/02-Prompt缓存与KVCache] |
| 下一 token 预测与训练谱系（§5、§11） | 幻觉从哪来、推理模型为什么"多想再答" | [教程 11-企业级架构主干/14-推理模型与思考预算编程] |
| 解码策略与采样（§9、§12） | 参数 profile、Eval 可复现 | [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制] |
| Base/Instruct/Chat 谱系（§11） | 什么问题才轮到微调出手 | [教程 20-AIInfra与推理部署/03-微调与数据回流决策] |
| 幻觉的架构级直觉（坑②） | 事实性怎么验收、LLM 当裁判 | [教程 16-评估与可观测生态/01-LLM-as-Judge工程化] |

其中"推理模型"一行值得专门说一句，因为它最容易被初学者神化：今天的推理模型（OpenAI o1、DeepSeek-R1 一类）**并没有换架构**——还是本篇讲的 Decoder-only 自回归生成，只是通过强化学习让模型先产出一段很长的"思考" token 再给最终答案（业界称 test-time compute：用推理时的更多计算换答案质量）。多花的那段思考，走的仍是 §5 的注意力、§9 的解码、§10 的 KV Cache——本篇原理对推理模型同样成立，一层都没变。

### 合上书自测

1. `.options(...)` 接收的是构建好的 `ChatOptions` 实例还是 Builder？2.0 与 1.x 在这一点上有什么差异？
2. `temperature` 与 `maxTokens` 在 Builder 上的参数类型分别是什么？这对你从配置文件读值再传入时意味着什么？
3. `seed(42)` 解决什么问题？为什么评估场景必须配 `temperature=0` 才有效？
4. 生产环境的三个参数禁忌是什么？各自的症状是什么？
5. RoPE 的"外推性"能解释哪两个工程现象？（提示：最大上下文长度、长上下文 ≠ 好效果；补一问：直接硬外推为什么不行，工程上靠什么方案扩窗口？）
6. 上一轮对话被裁剪出窗口后，模型是"忘了"还是"根本没进"？这个区分决定了你会去调"记忆"还是去调"召回"——为什么？
7. temperature 在前向传播的哪一站生效？用"分布由模型给、选择由采样管"解释：为什么 prompt 写得差时，调低 temperature 救不了输出质量？
8. 幻觉为什么说是"训练目标的直接产物"而非 bug？工程上的两道防线分别是什么、各自锚定哪个组件？

## 本夹知识地图（6 篇）

本夹是原理地基：00 讲模型内部发生了什么，01-02 讲模型与上下文的两笔硬账，03-05 讲把话说对、把模板管住、把采样旋钮拧准。用法：第 2 列判断现在要不要读；第 3 列给最能把问题讲透的入口节；第 4 列只登记可独立检索的深水与新手坑。

**与相邻夹的分工**：本夹只讲「为什么」，不替代 [教程 05-SpringAI核心机制] 的工程装配与 [教程 23-SpringAI2-API基准] 的 javap 签名正本；遇到 API 编译问题先去 23 夹。

| 篇 | 一句话学什么 | 卡住先跳 | 深水区（已深化标注） |
|----|-------------|---------|---------------------|
| [00] | 注意力、位置编码与解码：模型内部发生了什么 | §5 自注意力机制 | §6 RoPE 外推口径（Pi/YaRN）；§7 lost-in-the-middle |
| [01] | 向量表示、相似度与 Embedding 工程 | §3 向量空间与相似度 | §6.3 MRL 截断红线；§9.4-9.6 新手三坑 |
| [02] | Token 计数、窗口构成与上下文管理 | §2 上下文窗口构成 | §1.3/§2.4/§6.3 三坑（估算/隐藏账/平方账） |
| [03] | Zero/Few-shot、CoT、多路投票与 ReAct | §2 Zero-shot 与 Few-shot | ——（未做深水增补） |
| [04] | PromptTemplate、版本管理与 A/B 测试 | §2 PromptTemplate 基础 | ——（未做深水增补） |
| [05] | 八个采样参数、seed 与 logit_bias | §2 八参数规格表 | §4 seed 与 logit_bias（本轮增补） |

**六篇怎么排**：
1. 00 → 02 → 05 是 Agent 工程师主线：模型怎么算 → 窗口怎么算账 → 参数怎么拧。
2. 01 是 RAG 前置：只会用 VectorStore 而不懂相似度与维度，检索调优只能靠猜。
3. 03 → 04 是 Prompt 交付线：先学模式，再学模板版本化；两篇都不碰模型内部。

**按症状查**：

| 你遇到的现象 | 先跳 |
|---|---|
| 中文按「字符数 ÷ 4」估算，预算总是爆 | [02] §1.3 |
| 只发一句话却报上下文超限 | [02] §2.4 |
| 多轮对话成本随轮数平方上涨 | [02] §6.3 |
| 检索答非所问，分数换个模型就不可比 | [01] §3、§9.5 |
| 入库和查询用了两个不同的嵌入模型 | [01] §9.4 |
| 调低 temperature 仍答非所问 | [00] §12（temperature 在前向传播哪一站生效） |
| 评估每次结果都不一样 | [05] §4.1 |
| 想让模型永不输出某些词/强制某 token | [05] §4.2 |

**先记住两笔账**：窗口账（Token 计数与窗口构成，[02]）决定「能不能装下」；注意力账（[00] §7 的远程衰减）决定「装下了能不能被看见」。两笔账混在一起，就会把「窗口够大」误当「模型会记住」。

**三条硬判据（原理落到工程）**：
1. 看到「模型记不住」，先分「没进窗口」还是「进了没被看见」——前者调记忆/召回，后者调片段摆放（§6/§7）。
2. 看到「检索不准」，先查是否同一嵌入模型、分数是否同空间，再谈阈值与重排（§3/§9.4-9.5）。
3. 看到「输出不稳」，先查 temperature 与 seed 是否被误当质量旋钮——它们只改选择，不改模型能力（§9/§12）。
4. 看到「长上下文效果差」，先区分窗口够不够与远程信号稀不稀薄——扩窗口不解决 lost in the middle（§6/§7）。

**延伸阅读（可选，非前置）**：RAG 工程全链 → [教程 00-Agent基础与核心/05-RAG检索增强生成]；上下文工程 → [教程 11-企业级架构主干] 与 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §5]；推理模型 → [教程 11-企业级架构主干/14-推理模型与思考预算编程]。

**读法提醒**：原理篇不需要背公式，抓住「窗口账 / 注意力账 / 分布与选择」三组心智模型即可；公式推导留给真要改模型的场景。

**一问自查**：评估要复现，`seed(42)` 加 `temperature(0)` 够不够？（判据：[05] 深水区 §4.1——seed 是尽力而为的确定采样，不承诺跨版本/跨后端可复现。）
