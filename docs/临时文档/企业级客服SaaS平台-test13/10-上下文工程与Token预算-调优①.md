# 10. 上下文工程与 Token 预算：账单这个月翻了三倍【调优①】

> **定位**：本篇 = **迭代 10**（30 个迭代中的第 10 篇）。**动手件**：契约 stub 两口先行（V2 播种 + V2 问答）→ TokenEstimator + BudgetAllocateService + HistoryCompactionService + 压缩 Advisor + ContextAssemblyService（V2 stub 整类替换 → 真）。**施工路线 = 契约 stub 先行（前端照 API 总表联调 V2 调优链两口，先看到形态）→ 三个零件（粗估/配额/压缩）纯内部进场 → 统一管线收口真实化（stub 整类替换 → 真，旧链同步挂压缩 Advisor）**。
> **过关判据**：stub 阶段前端联调通（V2 两口：播种回执行 + 调优账形态）；【上下文账】分层报告；>20 条触发摘要；before 40K → after 预算内 8K + 摘要 3600。
> **导航**：[00 篇](00-学习路线卡与开工准备.md)（路线/环境/键域账本/包结构/症状台账）｜上一篇：[09-成本治理与用量计量](09-成本治理与用量计量.md)｜下一篇：[11-评估基线先行-调优②](11-评估基线先行-调优②.md)
> **术语**：「N 篇」= 本文件夹第 N 个文件；「N 篇 §N.M」= 该篇第 N.M 节；「手册」= 31 篇总称。


**迭代四问**（调优版：症状 / 根因 / 调什么 / 调后数字）：

| 症状（00 篇 §0.5 台账 S1 原话） | 根因 |
|---|---|
| 财务月报甩到桌上的原话："**账单这个月翻了三倍**"。翻三倍的不是调用次数（迭代 9 的 calls 才 4），是**每次调用的 token**：会话聊到十几轮后，每一轮都把越滚越大的上下文全量重付一遍 | 上下文**无预算无压缩**：①记忆 Advisor 每轮回灌 20 条窗口原文，最老的消息**硬淘汰**（第 21 条一进来最老一条直接蒸发，订单号/审批单号跟着丢失）；②RAG 命中块有多少拼多少；③没有任何一层知道自己"该花多少 token"——窗口是个没有预算表的钱包 |

| 调什么（一组调优动作） | 调后数字（before → after） |
|---|---|
| **五层拼接**（System→工具 Schema→记忆摘要→RAG→用户输入，稳定度递减/优先级递减/缓存友好）+ **分层预算配额器**（FLOOR 底线层永不裁 / COMPETE 竞争层按比例切同一池子，超配额按层形态裁）+ **三级压缩窗口**（最近 6 轮原样 / 7-20 轮滚动摘要 / 更老只留事实——`MessageWindowChatMemory(maxMessages=20)` 的升级）+ **分层报告账本**（【上下文账】每层裁了什么剩多少） | 同一会话同一问题：**旧装配 ≈2100 token → 新装配 1440 token（-31%）**；历史全量 **1056 → 551 token（-48%）**（老段 738 → 摘要 242，-67%）；RAG 命中 7 块 raw 997 → 配额 850 内装 745（低分两块整块让位）；三轮装配全部落在 8000 预算内，**预算命中率 100%**——数字出自步骤 5 的桩链实测，逐字可复现 |

三个术语先立白话：**五层拼接**（按"稳定→易变"的顺序把系统指令、工具清单、记忆摘要、检索结果、用户输入排进一次请求——排法就是钱：稳定层在前才有缓存命中，易变层在后才不毁前缀）；**预算分配器**（把 8000 token 的输入预算当成一张预算表分给五层——系统提示和用户输入是"保底工资"永不裁，检索和历史是"竞争经费"超了就裁）；**滚动摘要**（老对话不再硬丢，而是压成一段"≤200 字、数字与否定类事实一个不丢"的摘要——`MessageWindowChatMemory` 的窗口从此是压缩的起点而不是信息的坟场）。

**前端可见面速览**（本迭代三类动作对页面的影响——A/B/C 判据见 00 篇 §0.4.2）：

| 类别 | 动作 | 页面上哪里可见 / 前端要不要动 |
|---|---|---|
| A 类·新增端点 | `/test15/v2/seed`（播种）与 `/test15/v2/chat`（V2 问答 + 调优账）——stub 先行（§10.2） | V2 调优链是调优演示口（界面基调「端点 ≠ 页面」：迭代 10 不新增导航项），以页面内组件形态接入与否由型 A 提示词按 IA 落位裁定；无论接不接，curl 永远可验同一契约 |
| B 类·能力升级（契约不变） | 旧链 `/test15/chat` 挂压缩 Advisor（§10.6 ChatConfig 增量）——出口仍是流式纯文本 | **帧形态/出口形态零变化**，前端解析零适配；页面可见变化 = 长会话不再"第 21 条起硬丢最老消息"（订单号/审批单号随摘要保留），token 用量在迭代 9 的计量账上走低；【压缩·旧链】行只进控制台日志、不经流 |
| C 类·纯内部 | TokenEstimator/BudgetAllocateService/HistoryCompactionService/FakeChatModel 桩、V2 内存 Store（§10.3-§10.5） | 无 HTTP 契约变化，前端零改动——验证出口 = 控制台日志（【压缩】【预算分配】【上下文账】【计量】行）+ V2 响应体账本 |

## 10.1 全景时序图

```mermaid
sequenceDiagram
    autonumber
    participant U as 你(curl)
    participant C as ChatV2Controller
    participant A as ContextAssemblyService
    participant H as HistoryCompactionService
    participant B as BudgetAllocateService
    participant S as FakeChatModel桩

    opt before·旧链(迭代 9 形态,对照)
        Note over U: 记忆 Advisor 每轮回灌 20 条全量窗口,滚动硬丢最老消息<br/>RAG 命中块全量拼接——每轮全价重付,无预算无账本
    end
    U->>C: GET /test15/v2/chat?tenantId=acme&sessionId=s-1001&question=…
    C->>A: ask("acme:s-1001", question)
    A->>H: compact(conversationId, 摘要器)
    alt 历史条数 >20 或历史 token >预算 60%
        H->>S: system(摘要指令≤200字) + user(窗口外老段转写)
        S-->>H: 固定摘要(数字/否定类事实/身份/决策/未完成)
        H-->>A: 摘要 v1 + 近 6 轮窗口(历史 1056 → 551 token)
    else 增量 <4 条未达重写线
        H-->>A: 复用摘要 v1(摘要版本化——不重写)
    end
    A->>B: allocate(总预算 8000, 输出预留 800, 六层候选)
    B->>B: 底线层先扣(System 99 + 输入 17) → 竞争池 7084 按比例切
    B->>B: RAG raw 997 > 配额 850 → 整块淘汰 score 0.52/0.68 两块
    B-->>A: Allocation(每层 quota/raw/kept/keptScores + 淘汰日志)
    A->>A: 五层组装 System→工具→摘要→RAG→近6轮→输入<br/>护栏:首 System 尾 User,装配用 kept 文本
    A->>S: prompt(17 条消息).call().chatResponse()
    S-->>A: 桩固定回复(usage null → 判空按 0 记)
    A->>H: append(本轮问答对入存储,下一轮它就是历史)
    A-->>U: 回答 + 调优账(压缩态/新旧对照/【上下文账】/预算事件/层序校验)
```

**看图**：上半段的 opt 框是 before——旧链的记忆与 RAG 两个 Advisor 各干各的，没有任何人回答"这一轮该花多少 token"；下面的主干是 after——**压缩决策先行**（摘要与近 6 轮窗口是装配原料），**预算分配居中**（底线层先扣、竞争层按比例切、超配额整块淘汰），**五层组装收口**（装配用的就是分配后 kept 文本——账上多少、发给模型的就是多少），最后**回合入账**（本轮问答对进存储，下一轮它就是历史）。双链同业务：`/test15/chat`（旧链，真模型）与 `/test15/v2/chat`（新链，桩）并存对照——旧链是 before 的活标本，新链是 after 的确定性实验台。

**本篇施工路线（前端先行流程）**：上图是**终态**。到达它分五拍——**步骤 1 只立契约形状**（V2 两口返回静态形态：播种回执行 + 调优账验收样例同形——前端照 API 总表联调；但历史不进存储、压缩不发生、账本数字是静态样本，行为是假的，这是 stub 阶段的预期）；**步骤 2/3/4 造零件**（粗估器/预算分配器/三级压缩窗口——纯内部动作，前端零改动）；**步骤 5 收口真实化**（统一管线装配，ChatV2Controller 整类替换 stub → 真，账本数字转真；旧链同步挂压缩 Advisor——B 类契约不变）。前端在步骤 1 之后就**零改动**——契约没变，变的只是后端内部（这正是"前端该报错报错、后端跟上就正常"的流程：前端是契约的消费者，不是跟随者）。

## 10.2 步骤 1：契约 stub（前端先行联调）

三问先行：它是干什么的 = 把本迭代 2 个新端点（`/test15/v2/seed` 播种、`/test15/v2/chat` V2 问答）的**契约形状**立起来——controller 返回静态形态（播种回执行 + 调优账多行文本，与真实现逐字同形），不接压缩、不跑预算分配，同时是前端联调的 API 总表事实源（契约事实源唯一，见 00 篇 §0.4.2）；为什么此刻就有 = V2 调优链是本迭代唯一的 HTTP 新面，粗估/配额/压缩这些主角全是纯内部动作（验证出口 = 控制台日志 + 响应体账本），它们等的不是实现，是**契约**——stub 一立，两口立刻真实可调；为什么只返回静态值 = TokenEstimator（步骤 2）、BudgetAllocateService（步骤 3）、HistoryCompactionService（步骤 4）与统一管线收口（步骤 5）才是本迭代的学习内容，本步混进来只会让"形状"和"行为"搅在一起——骨架先行的判据就是入口先活、后续步整类替换闭环。

两口的契约形态都是**纯文本/多行文本不是 JSON**——前端按整行/整块渲染（播种回执行/调优账五行账本），stub 按验收样例同形回静态文本。

```java
// test/test15/chat/controller/ChatV2Controller.java
package test.test15.chat.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * V2 调优链端点(契约 stub 版):播种 + 问答两口。
 * 前端先行流程:先立契约形状——播种回执行与调优账多行文本和真实现逐字同形,
 * V2 调优链照 API 总表联调;本步不接压缩、不跑预算分配——账本数字是静态样本值,
 * 历史不进任何存储(行为是假的,这是 stub 阶段预期,不是缺陷)。
 * 按界面基调「端点 ≠ 页面」:迭代 10 不新增导航项,V2 两口是调优演示口,curl 永远可验。
 */
@RestController
@RequestMapping("/test15/v2")
public class ChatV2Controller {

    /** 播种脚本轮数上限:与步骤 5 接真后的脚本常量同值 12——钳制行为随契约先立起来 */
    private static final int SCRIPT_MAX_TURNS = 12;

    /** 播种 stub:回执行与真实现逐字同形——条数按 turns×2 算(播种本身是纯算术;重复播种的累计语义步骤 5 才接真) */
    @GetMapping("/seed")
    public Mono<String> seed(@RequestParam String tenantId,
                             @RequestParam String sessionId,
                             @RequestParam(defaultValue = "12") int turns) {
        // stub 阶段:历史不落存储,回执行照真实现形状拼出——轮数钳到脚本上限,>20 条提示分支随形状立起来
        int size = Math.min(turns, SCRIPT_MAX_TURNS) * 2;
        return Mono.just("已播种 " + tenantId + ":" + sessionId + ":" + turns + " 轮 " + size + " 条历史"
                + (size > 20 ? "(>20 条,下一问触发滚动摘要)" : "(未达触发线)"));
    }

    /** V2 问答 stub:回答正文 + 五行调优账整块静态(chat#1 验收样例同形)——tenantId/sessionId/question
     *  收下立契约、本轮不消费;真链 chat#2/#3 的账本会随存储变化,stub 恒回 chat#1 形态(步骤 5 接真转真) */
    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String tenantId,
                             @RequestParam String sessionId,
                             @RequestParam String question) {
        // stub 阶段:账本数字是静态样本值——与步骤 5 桩链实测的 chat#1 输出逐字一致(V2 链确定性)
        return Mono.just("[桩回复] 基于预算内的上下文回答:一般咨询 15 分钟内首次响应;您的订单 A1002 未超 7 天,"
                + "可走无条件退款(1500 元属高危,需人工审批,审批单 t-7701 处理中)。(固定文本,非真实模型)\n"
                + "---- 迭代 10 调优账 ----\n"
                + "历史(全量 1056 token)→ 摘要+近 6 轮(551 token),压缩态=SUMMARIZED(v1)\n"
                + "旧装配对照(窗口20条全量+RAG全拼+工具) ≈ 2100 token → 新装配合计 1440 token(预算 8000,余 6560)\n"
                + "【上下文账】System=99/工具=41/摘要=242/RAG=745/输入与近6轮=313/合计=1440/预算=8000\n"
                + "预算事件: RAG 层整块淘汰 score [0.68, 0.52];近6轮历史 层配额内全量装入\n"
                + "层序校验: 装配 17 条消息,首 SYSTEM 尾 USER;桩视角层序 17 条,双列一致");
    }
}
```

**✅ 立即验证**（stub 阶段的验收 = **前端联调 + curl 两连**；播种不落存储、账本恒静态——都是 stub 阶段预期，不是缺陷）：

```bash
curl -s -G "http://127.0.0.1:8082/test15/v2/seed" \
  --data-urlencode "tenantId=acme" --data-urlencode "sessionId=s-1001" --data-urlencode "turns=12"
curl -s -G "http://127.0.0.1:8082/test15/v2/chat" \
  --data-urlencode "tenantId=acme" --data-urlencode "sessionId=s-1001" \
  --data-urlencode "question=那我的发票抬头改完了吗?"
```

```
已播种 acme:s-1001:12 轮 24 条历史(>20 条,下一问触发滚动摘要)
[桩回复] 基于预算内的上下文回答:一般咨询 15 分钟内首次响应;您的订单 A1002 未超 7 天,可走无条件退款(1500 元属高危,需人工审批,审批单 t-7701 处理中)。(固定文本,非真实模型)
---- 迭代 10 调优账 ----
历史(全量 1056 token)→ 摘要+近 6 轮(551 token),压缩态=SUMMARIZED(v1)
旧装配对照(窗口20条全量+RAG全拼+工具) ≈ 2100 token → 新装配合计 1440 token(预算 8000,余 6560)
【上下文账】System=99/工具=41/摘要=242/RAG=745/输入与近6轮=313/合计=1440/预算=8000
预算事件: RAG 层整块淘汰 score [0.68, 0.52];近6轮历史 层配额内全量装入
层序校验: 装配 17 条消息,首 SYSTEM 尾 USER;桩视角层序 17 条,双列一致
```

（两段输出与步骤 5 接真后的 chat#1 验收输出**逐字一致**——这正是契约先行的意义；差别只在行为：此刻再连问两枪，账本仍是这一份静态文本，存储/压缩/预算分配都没发生。）

**前端页面操作序列**（按界面基调「端点 ≠ 页面」：迭代 10 不新增导航项——V2 调优链是调优演示口，以页面内组件形态接入与否由型 A 提示词按 IA 落位裁定；无论接不接，curl 永远可验同一契约。刷新后逐项看）：

| 操作 | 看到什么 | 它验证了契约的哪一段 |
|---|---|---|
| 播种口（或 curl）：填租户/会话、轮数 12 点「播种」 | 回执行「已播种 acme:s-1001:12 轮 24 条历史(>20 条,下一问触发滚动摘要)」 | `/v2/seed` 回执行契约（轮数钳 12 + >20 条提示分支） |
| 播种口换轮数 5 再播一次 | 回执行变「…5 轮 10 条历史(未达触发线)」 | turns 参数契约 + 未达触发线分支文案 |
| V2 问答口（或 curl）：任意问题提问 | 回答正文 + 「---- 迭代 10 调优账 ----」五行账本整块（压缩态/新旧对照/【上下文账】/预算事件/层序校验） | `/v2/chat` 多行调优账契约 |
| 连问三枪再看账本 | **三枪账本一字不差**——存储/压缩/预算分配都没接（预期红灯的镜像：行为未实现的"绿"） | 契约通、行为未接 |

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| V2 两口报「HTTP 404」 | ChatV2Controller 没写/没启动 | 检查类在 `chat/controller/`，应用是否重启 |
| seed 报 HTTP 400 | 必填参数没带全（tenantId/sessionId） | curl 用 `-G --data-urlencode` 带全参数 |
| 回执行条数不是 2×轮数 | turns 超过 12 被钳到脚本上限（与真实现同形的行为） | turns 用 ≤12，或按钳制语义解读回执行 |
| 播种后问答的账本没变化 | stub 阶段预期——压缩与预算分配在步骤 2-5 才接 | 不是缺陷；按 §10.6 的三枪验证重演 |

## 10.3 步骤 2：TokenEstimator——先把"多少 token"变成可计算的

三问先行：它是干什么的 = 一个零依赖的确定性 token 粗估器，给后面所有"裁不裁"的决策供数；为什么此刻就有 = 预算分配、压缩收益、旧链对照，每个数字都出自它——没有度量就没有调优；为什么用粗估不上真 tokenizer = 预算分配只做"哪层保留/哪层裁掉"的**区间决策**，估算偏差 20% 只影响裁多少、不影响裁谁——**决策精度要求决定度量精度投入**。

**机制框·窗口三硬约束与中间丢失（15 夹 00 篇 §1/§1.1）**：上下文窗口是 LLM 的 RAM，三个约束都是硬的——**容量**（128K/200K/1M，超了直接报错）、**费用线性**（每轮按全量输入计价，这就是 S1"翻三倍"的计费机理）、**注意力衰减**（窗口中段的内容被模型忽略——Lost in the Middle：关键信息放中间等于没放）。由此推出五层排布的铁则：**System 最前、关键指令最后、参考文档中间且精简**；"Top 3 精准 > Top 10 模糊"——检索回 10 块模糊内容，不如 3 块高分的。本工程在迭代 2 就把 `VectorStoreDocumentRetriever` 显式设成 `topK(3)/similarityThreshold(0.5)`（覆盖默认 topK=4/threshold=0.0 全收——默认值是给原型用的，生产必须显式覆盖），那时是为了答得准，今天看它还是省 token 的一线岗位。

```java
// test/test15/chat/service/TokenEstimator.java —— 确定性 Token 粗估器(零依赖、零 LLM)
package test.test15.chat.service;

/**
 * 粗估公式:汉字 1 字 ≈ 1.5 token、英文/数字连串 1 词 ≈ 1.3 token、标点与空白记 0。
 * 为什么用粗估不上真 tokenizer:预算分配只做"哪层保留/哪层裁掉"的区间决策,
 * 估算偏差 20% 只影响裁多少、不影响裁谁——决策精度要求决定度量精度投入。
 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double tokens = 0;
        boolean inWord = false;          // 连续的字母/数字/下划线算一个"词",进词内不再累加
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                tokens += 1.5;           // CJK 统一表意文字区:一字一计
                inWord = false;
            } else if (Character.isLetterOrDigit(c) || c == '_') {
                if (!inWord) {
                    tokens += 1.3;       // 词首才计一次,A1002 这种长串也只算 1 词
                    inWord = true;
                }
            } else {
                inWord = false;          // 标点/空白:断词,零成本
            }
        }
        return (int) Math.ceil(tokens);
    }
}
```

**✅ 立即验证**（本步无独立端点——它的账在步骤 5 的 curl 里逐字兑现：【上下文账】里 System=99/工具=41 每个数字都是 `estimate()` 算出来的，改一个字重跑就会变）。

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| 粗估数与 DeepSeek 账单的 prompt_tokens 差得远 | 粗估是区间决策的度量，不是计费口径——计费以迭代 9 的 Usage 为准 | 两个口径各管各的岗位：预算器用粗估，账本用 Usage |
| 中英混排的串估出来偏低 | 词首才计一次是近似——长英文词实际不止 1.3 token | 对英文占比高的层留更大安全余量（竞争池 20% 余量的用途之一） |

## 10.4 步骤 3：BudgetAllocateService——底线层永不裁，竞争层按比例切

三问先行：它是干什么的 = 把 8000 token 的输入预算按"底线层 + 竞争层"两档分给五层候选，超配额的层按自己的形态裁（块层整块淘汰、文本层尾部截断）；为什么此刻就有 = 压缩解决了"历史怎么变小"，但"这一轮每层各配多少"还没人管——没有预算表的裁剪是乱剪；为什么分两档 = 系统提示锚定身份与约束、用户输入是本轮任务的唯一权威，**谁裁谁死**；RAG 与历史是可重检索、可摘要的"可逆信息"——**压缩可逆信息优先丢弃，不可逆信息保底**（15 夹 00 篇 §8.3 纪律）。

**机制框·预算占比基线与逐层对策（15 夹 00 篇 §3.1）**：拿 128K 窗口的模型说事，预算表长这样（本工程把它压到输入侧 8K，比例不变、口径换轨）：

| 层 | 预算占比 | 超预算怎么办 | 本工程落点 |
|----|---------|-------------|-----------|
| System Prompt | 1-2% | 压缩措辞 | FLOOR，永不裁 |
| 工具 Schema | 1-3% | 按场景禁用工具 | COMPETE 0.08（真实链由 ChatClient 按注册工具注入） |
| 记忆摘要 | 1-3% | 更激进地摘要 | COMPETE 0.08（v1 摘要 ≈242 token） |
| RAG 结果 | 5-15% | **减 topK、做二级摘要** | COMPETE 0.12，超了整块淘汰低分块 |
| 用户输入 + 历史 | 10-30% | 滑动窗口 + 历史压缩 | 输入 FLOOR；近 6 轮 COMPETE 0.52（**客服重记忆**——8 篇 §8.4 场景化倾斜） |
| 输出预留 | 2-5% | 设 max_tokens | 先扣 800 再谈输入 |

```java
// test/test15/chat/service/BudgetAllocateService.java —— 分层预算配额器(15 夹 00 篇 §3.2/§8.2/§8.4)
// —— 同一文件,分两段展示 ——
package test.test15.chat.service;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import static test.test15.chat.service.TokenEstimator.estimate;

@Service
public class BudgetAllocateService {

    private static final Logger log = LoggerFactory.getLogger(BudgetAllocateService.class);

    /** 层类型用枚举而不是布尔:第三种形态(如"按需层")出现时不用改方法签名 */
    public enum LayerKind { FLOOR, COMPETE }

    /** 一条块:score 决定淘汰顺序——分数最低的块先让位(相关性弱/最老的信息最先出局) */
    public record RagChunk(String text, double score) { }

    /** 一层候选:kind=FLOOR 时 ratio 必为 0;文本层填 text、块层填 chunks(二选一) */
    public record BudgetLayer(String name, LayerKind kind, double ratio, String text, List<RagChunk> chunks) { }

    /** 每层分配报告:quota=分到多少 / raw=原始要多少 / kept=实际进上下文多少 / trimmed=有没有裁;
     *  keptScores=存活块的 score 列表(文本层为空)——调用方按它把保留块映射回原始对象 */
    public record LayerReport(String name, LayerKind kind, int quotaTokens, int rawTokens,
                              int keptTokens, boolean trimmed, String keptText, String note,
                              List<Double> keptScores) { }

    /** 分配总账:used 只算 keptTokens——没用满的配额不产生账单 */
    public record Allocation(List<LayerReport> layers, int usedTokens, int totalBudget, int reserveForOutput) { }

    public Allocation allocate(int totalBudget, int reserveForOutput, List<BudgetLayer> layers) {
        // 可用预算 = 总预算 - 输出预留:输出空间先扣,再谈输入怎么装(reservedForOutput 先扣,3 篇 §3.2)
        int available = totalBudget - reserveForOutput;

        // 第一轮:底线层无条件先拿——系统提示与用户输入永不裁(8 篇 §8.2 两条底线的代码化)
        int floorTokens = 0;
        List<LayerReport> reports = new ArrayList<>();
        for (BudgetLayer l : layers) {
            if (l.kind() == LayerKind.FLOOR) {
                int t = estimate(l.text());
                floorTokens += t;
                reports.add(new LayerReport(l.name(), LayerKind.FLOOR, t, t, t, false, l.text(),
                        "底线层:永不裁", List.of()));
            }
        }
        if (floorTokens > available) {
            // 底线层本身超预算:护栏报警,不静默裁(8 篇 §8.2——宁可如实报错,不可悄悄丢指令)
            throw new IllegalStateException("底线层已超预算:底线 " + floorTokens + " > 可用 " + available);
        }
        // 竞争池只有一份:各竞争层分的是同一个池子,一层的配额就是别的层的成本
        int competePool = available - floorTokens;

        // 第二轮:竞争层按声明顺序切配额——先切者对剩余无感知(3 篇 §3.2 高优先级层先消耗)
        for (BudgetLayer l : layers) {
            if (l.kind() == LayerKind.COMPETE) {
                reports.add(allocateCompete(l, competePool));
            }
        }
        int used = reports.stream().mapToInt(LayerReport::keptTokens).sum();
        return new Allocation(reports, used, totalBudget, reserveForOutput);
    }
```

```java
// ……接上段(同一文件):竞争层分配与截断
    /** 竞争层分配:先按比例算配额,再看装不装得下;装不下按层形态选裁剪策略 */
    private LayerReport allocateCompete(BudgetLayer layer, int competePool) {
        // (int) 强转 = 向下取整:宁可少算一格配额,也不许层间总配额悄悄越过竞争池
        int quota = (int) (competePool * layer.ratio());
        if (layer.chunks() != null && !layer.chunks().isEmpty()) {
            // 块层:从分数最低的块开始整块淘汰,丢到装下为止——不劈半块
            List<RagChunk> kept = new ArrayList<>(layer.chunks());
            while (!kept.isEmpty() && kept.stream().mapToInt(c -> estimate(c.text())).sum() > quota) {
                RagChunk dropped = kept.remove(kept.size() - 1);
                // 淘汰走日志不走响应体:报告给调用方,淘汰流水给运维——两个受众两条出口(8 篇 §8.6)
                log.info("【预算分配】{} 层整块淘汰:score={} 腾出 {} token",
                        layer.name(), dropped.score(), estimate(dropped.text()));
            }
            int keptTokens = kept.stream().mapToInt(c -> estimate(c.text())).sum();
            int rawTokens = layer.chunks().stream().mapToInt(c -> estimate(c.text())).sum();
            String keptText = kept.stream().map(RagChunk::text)
                    .reduce((a, b) -> a + "\n" + b).orElse("(全部淘汰)");
            boolean trimmed = keptTokens < rawTokens;
            // 存活块的 score 原样带回:score 是调用方塞进来的语义(检索分/原始下标),淘汰粒度由它还原
            List<Double> keptScores = kept.stream().map(RagChunk::score).toList();
            return new LayerReport(layer.name(), LayerKind.COMPETE, quota, rawTokens, keptTokens,
                    trimmed, keptText, trimmed ? "整块淘汰低分块,未劈半块" : "配额内全量装入", keptScores);
        }
        // 文本层:超配额时尾部截断——头部是主题句,保头弃尾,省略号明示"裁过"
        int rawTokens = estimate(layer.text());
        if (rawTokens <= quota) {
            return new LayerReport(layer.name(), LayerKind.COMPETE, quota, rawTokens, rawTokens,
                    false, layer.text(), "配额内全量装入", List.of());
        }
        String keptText = trimToFit(layer.text(), quota);
        return new LayerReport(layer.name(), LayerKind.COMPETE, quota, rawTokens, estimate(keptText),
                true, keptText, "文本超配额,尾部截断(保头弃尾)", List.of());
    }

    /** 比例初裁 + 逐字回退:先一刀砍到预算附近,再退字符直到粗估不超——确定性、可复现 */
    private String trimToFit(String text, int quota) {
        int raw = estimate(text);
        int cut = Math.max(1, (int) (text.length() * quota / (double) raw));
        String t = text.substring(0, Math.min(cut, text.length()));
        while (!t.isEmpty() && estimate(t) > quota) {
            t = t.substring(0, t.length() - 1);
        }
        return t + "…";
    }
}
```

**✅ 立即验证**（本步无独立端点——分配报告在步骤 5 响应体的"预算事件"行与【上下文账】行逐字兑现；控制台同步出现 `【预算分配】RAG 层整块淘汰:score=0.52 腾出 94 token` 与 `score=0.68 腾出 158 token` 两行淘汰流水）。

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| 启动即抛"底线层已超预算" | 底线层(system+输入)本身吃掉了可用预算——护栏在报警而不是裁剪 | 加大 TOTAL_BUDGET 或给 System Prompt 减肥；**禁止**静默裁底线层 |
| keptTokens 之和 > 总预算 | 配额比例改成 (int) 之外的进位写法 | 保持向下取整——一格配额的误差换层间永不越池 |
| 淘汰把高分块丢了 | 块列表不是 score 降序（淘汰从列表尾部走） | 入参前按 score 降序排（预置块/检索结果都要保序） |

## 10.5 步骤 4：HistoryCompactionService——20 条不是终点，是摘要的起点

三问先行：它是干什么的 = 三级压缩窗口的落地——最近 6 轮原样、窗口外老段滚动成摘要、摘要按会话版本化连用；为什么此刻就有 = `MessageWindowChatMemory(maxMessages=20)` 是**硬淘汰**：第 21 条一进来，最老一条直接蒸发——订单号、审批单号、"未确认的扣费不生效"这类否定类事实随窗口滚动丢失，压缩是它的升级而非替代；为什么摘要要版本化 = 每轮重写摘要 = 每轮多一次 LLM 调用 + 前缀漂移毁缓存——**同一版摘要连用多轮**，未覆盖段新增 ≥4 条才升级 v2。

**机制框·三级压缩窗口与触发时机（15 夹 00 篇 §4.1/§4.3）**：

| 级 | 窗口 | 形态 | 本工程落点 |
|---|---|---|---|
| 第 1 级 | 最近 6 轮 | 原样保留（时间越近越完整） | `RAW_MESSAGES=12` 条消息，整条进窗口 |
| 第 2 级 | 7-20 轮 | 滚动摘要 | 窗口外老段 → ≤200 字摘要（v1/v2 版本化） |
| 第 3 级 | 20 轮以前 | 只留事实三元组 | 滚动进下一版摘要（教学链实现两级，第三级是更老会话的延伸位） |

| 触发条件 | 阈值 | 本工程取用 |
|---------|------|-----------|
| 消息条数 | >20 条 | ✅ `TRIGGER_MESSAGES=20`（简单可靠） |
| Token 数 | >预算的 60% | ✅ `TOKEN_CEILING=4800`（窗口没满但 token 已爆的胖会话由它兜住） |
| 时间间隔 / 话题切换 | 每 10 分钟 / 检测转折 | 认知锚——需要定时器与意图识别，超长会话**异步后台压缩**再上 |

```java
// test/test15/chat/service/HistoryCompactionService.java —— 三级压缩窗口(15 夹 00 篇 §4.1-§4.3)
// —— 同一文件,分两段展示 ——
package test.test15.chat.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;

import static test.test15.chat.service.TokenEstimator.estimate;

@Service
public class HistoryCompactionService {

    /** 触发线一:消息 >20 条(素材 4 篇 §4.3 触发阈值表第一行——简单可靠) */
    public static final int TRIGGER_MESSAGES = 20;
    /** 最近 6 轮原样保留(每轮 user+assistant 两条) */
    public static final int RAW_MESSAGES = 12;
    /** 摘要重触发增量:未覆盖段新增 ≥4 条才重写摘要——摘要版本化,频繁重写 = 重复烧钱 + 前缀漂移 */
    public static final int RESUMMARY_DELTA = 4;
    /** 触发线二:历史段 token > 预算 8000 的 60%(素材 4 篇 §4.3 第二行) */
    public static final int TOKEN_CEILING = 4800;
    /** 摘要指令:≤200 字,保留数字与否定类事实/身份/决策/未完成(素材 4 篇 §4.2) */
    public static final String SUMMARY_INSTRUCTION =
            "你是会话压缩器(历史摘要任务)。将对话压缩为不超过 200 字的关键事实摘要,"
            + "保留:数字与否定类事实、用户身份、决策结论、未完成事项;丢弃寒暄与重复内容。";

    /** 压缩结果:kind = NONE(未触发) / SUMMARIZED(本次新摘要) / REUSED(复用上一版摘要) */
    public record CompactOutcome(String summary, int version, List<Message> rawWindow,
                                 String kind, int rawHistoryTokens, int compactedTokens) { }

    /** 会话存储:可变小类(单机演示态;消息只追加,摘要字段随压缩推进覆写) */
    private static final class Store {
        final List<Message> messages = new ArrayList<>();
        String summary = "";
        int version = 0;
        int covers = 0;      // 摘要已覆盖到第几条(下标,不含)
    }

    private final Map<String, Store> conversations = new ConcurrentHashMap<>();

    /** 播一段脚本对话进存储:返回当前消息总数(教学种子,真实系统里历史来自 Redis 历史域) */
    public int seed(String conversationId, List<String[]> turns) {
        Store st = conversations.computeIfAbsent(conversationId, k -> new Store());
        for (String[] turn : turns) {
            // 每轮 = user 问 + assistant 答两条;脚本文本即"当时真实发生过的话"
            st.messages.add(new UserMessage(turn[0]));
            st.messages.add(new AssistantMessage(turn[1]));
        }
        return st.messages.size();
    }
```

```java
// ……接上段(同一文件):压缩决策与回合入账
    /** 压缩决策:返回"当前摘要(连用版) + 近 6 轮原文窗口"——V2 装配第 3 层与第 5 层的原料 */
    public CompactOutcome compact(String conversationId, Function<String, String> summarizer) {
        Store st = conversations.get(conversationId);
        if (st == null) {
            return new CompactOutcome("", 0, List.of(), "NONE", 0, 0);
        }
        int size = st.messages.size();
        List<Message> rawWindow = size <= RAW_MESSAGES
                ? List.copyOf(st.messages)
                : List.copyOf(st.messages.subList(size - RAW_MESSAGES, size));
        if (size <= TRIGGER_MESSAGES) {
            // 未触发:窗口没到 20 条,老段为空,无摘要可言
            return new CompactOutcome(st.summary, st.version, rawWindow, "NONE",
                    estimate(transcript(st.messages)), estimate(transcript(rawWindow)));
        }
        int olderEnd = size - RAW_MESSAGES;
        int beforeTokens = estimate(transcript(st.messages));
        boolean firstTime = st.covers == 0;
        boolean grownEnough = (olderEnd - st.covers) >= RESUMMARY_DELTA;
        if (firstTime || grownEnough) {
            // 新写/重写摘要:覆盖"窗口外的全部老段"(滚动式——老段整体是原料,旧摘要在上一版里)
            String summary = summarizer.apply(transcript(st.messages.subList(0, olderEnd)));
            st.summary = summary;
            st.version = st.version + 1;
            st.covers = olderEnd;
            List<Message> window = List.copyOf(st.messages.subList(olderEnd, size));
            int afterTokens = estimate(summary) + estimate(transcript(window));
            return new CompactOutcome(summary, st.version, window, "SUMMARIZED", beforeTokens, afterTokens);
        }
        // 增量没到重写线:原样复用上一版摘要(v1 连用)——这就是摘要版本化的字面兑现
        List<Message> window = List.copyOf(st.messages.subList(size - RAW_MESSAGES, size));
        int afterTokens = estimate(st.summary) + estimate(transcript(window));
        return new CompactOutcome(st.summary, st.version, window, "REUSED", beforeTokens, afterTokens);
    }

    /** 回合入账:本轮问答对追加进存储(下一轮它就是历史) */
    public void append(String conversationId, String question, String answer) {
        Store st = conversations.computeIfAbsent(conversationId, k -> new Store());
        st.messages.add(new UserMessage(question));
        st.messages.add(new AssistantMessage(answer));
    }

    /** 当前会话消息总数(V2 端点的播种回执用) */
    public int size(String conversationId) {
        Store st = conversations.get(conversationId);
        return st == null ? 0 : st.messages.size();
    }

    /** 只读快照(旧装配对照要用"存了什么";调用方不得改写) */
    public List<Message> snapshot(String conversationId) {
        Store st = conversations.get(conversationId);
        return st == null ? List.of() : List.copyOf(st.messages);
    }

    /** 转写:消息列表 → "user: …/assistant: …" 文本(摘要器与粗估的统一原料) */
    public static String transcript(List<Message> messages) {
        StringBuilder sb = new StringBuilder();
        for (Message m : messages) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(m.getMessageType().getValue()).append(": ").append(m.getText());
        }
        return sb.toString();
    }
}
```

**机制框·压缩技术路线三条：抽象 / 删除 / 结构化（15 夹 00 篇 §4.4）**：同样叫压缩，三条路线的机制完全不同——是否生成新内容、能否回退、质量风险落在谁头上：

| 维度 | A 抽象式（本步摘要） | B token 级删除（LLMLingua 一族） | C 结构化（改视图不改数据） |
|------|---------------------|--------------------------------|--------------------------|
| 机制 | LLM 重写，输出是"理解" | 小模型逐 token 打分删低分，输出是输入**子集** | 规则改写为 schema+关键行+聚合+句柄，毫秒级确定性 |
| 压缩比 | 不定 | 论文口径 20×（LLMLingua）/ 2-5× 快 3-6×（LLMLingua-2） | **200 条订单 30K → 300 token，两个数量级**；但**短块撑不起固定开销**（一句话长的块压缩视图反而贵 3%——反例） |
| 风险 | 有损不可控：悄悄改数字、丢否定词 | 语法与指代被剪断——不适合代码/合同/数字密集文本 | schema 设计漏字段 |
| 落地口径 | Spring AI 内可写 | Spring AI 2.x **无 token 级压缩 API**——挂独立服务（Python 推理+HTTP），Java 侧只调用与降级 | 纯规则代码 |
| 必留原文四情形 | —— | —— | 用户要据此精确操作 / 审计合规留证 / 下游还要精确计算 / 原文本身是交付物 |

> **教程 demo 实证数字（认知锚，15 夹 00 篇 §10）**：420/100 的预算分配实验（底线层 105 + 竞争池 215，实际装配 used 255）；检索结果结构化压缩 1281 → 616 token **省 52%**（schema+聚合+句柄，最高分两块原文一字不动）；缓存联算实例里方案 A（压得狠，50K→30K）净省 2000 而方案 B（压得浅）倒亏、盈亏平衡点 32000 token——本工程的数字一律以自己桩链的实测为准（§10.6 三发 curl），教程数字当作"量级感"的锚。

**路线 A 的摘要质量三验证**（不能只看"读起来像不像"）：①**关键事实保留率**——数字与否定类事实 100% 保留（步骤 4 的摘要桩文本五类事实逐条可对）；②**下游任务准确率 A/B**——同一评测集分别用原始历史与摘要历史跑，差 ≤2pp 才允许上线；③**摘要忠实度**——用 `FactCheckingEvaluator` 逐句核对摘要不出现原文没有的事实（评估器就是迭代 11 的主角）。**组合顺序 C → B → A**：越靠前越便宜、越可逆，结构化信息一旦被摘要改写就回不来——本工程对话历史用路线 A 为主，路线 C 留给工具大载荷（订单列表/日志段）。

**机制框·压缩与缓存联算：`H′ < H − P·(1−r)`（15 夹 00 篇 §4.4——迭代 13 的伏笔，本迭代只立判据）**：任何改动前缀的压缩都会让该位置之后的缓存全部失效。算账（输入单价记 1、缓存读取价记 r）：不压缩成本 ≈ `P·r + (H−P)`，压缩后 ≈ `H′`——**压缩划算的条件是 `H′ < H − P·(1−r)`**。实例（r=0.1）：20K 稳定前缀在缓存里，30K 历史压到 10K（省 20K），但压缩点动了前缀 → 20K 缓存全失效，赔 `20K×0.9=18K`，净赚仅 2K；只省 5K 就是倒亏。三条对策：**①只压动态尾部**（本工程的压缩点永远在历史层，System/工具/摘要头不动）；**②降频**（摘要版本化 = 10 轮才重写一次，换 9 轮前缀稳定）；**③摘要版本化**（同版连用）。压缩触发因此不是纯 token 账，是"token 账 + 缓存账"的联合决策——KV 前缀布局（System 固定/工具按场景固定/摘要先注入/RAG 最后/前缀禁时间戳）与 Prompt Cache 的 `cache_read_input_tokens`/`cache_creation_input_tokens` 分开监控，全在迭代 13 展开。

```java
// test/test15/chat/stub/FakeChatModel.java —— V2 链的剧本化桩模型(零真实 LLM、零费用、零编造模型回复)
package test.test15.chat.stub;

import java.util.List;
import java.util.stream.Collectors;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import reactor.core.publisher.Flux;

import static test.test15.chat.service.TokenEstimator.estimate;

/**
 * ChatModel 接口唯一 abstract 方法是 call(Prompt)(javap 实证,spring-ai-model-2.1.0),
 * 桩覆写它 + 顺手覆写 stream(默认实现抛 UOE,不覆写会埋雷)。按提示词标记词分派:
 * 提示词含"历史摘要"(压缩器系统指令独有词)→ 回固定摘要;其余 → 回固定问答。
 *
 * <p>桩【不注册为容器 Bean】:工程里还活着真模型的 ChatClient,第二个 ChatModel Bean 会让
 * 自动装配的候选歧义化。ContextAssemblyService 自建自持——"V2 链零真实调用"是结构保证,
 * 不靠自觉。(独立纯桩工程才用 yaml 排除 OpenAI 自动配置族,让桩成为唯一 ChatModel。</p>
 */
public class FakeChatModel implements ChatModel {

    /** 最近一次 call 收到的消息类型序列(装配层序的"模型视角"对照) */
    private List<String> capturedTypes = List.of();

    @Override
    public ChatResponse call(Prompt prompt) {
        List<Message> instructions = prompt.getInstructions();
        this.capturedTypes = instructions.stream()
                .map(m -> m.getMessageType().getValue() + "|" + estimate(m.getText()))
                .collect(Collectors.toList());
        String full = instructions.stream()
                .map(m -> m.getText() == null ? "" : m.getText())
                .collect(Collectors.joining("\n"));
        // 分派:压缩器的系统指令带"历史摘要"标记词 → 回固定摘要(≤200 字,数字/否定/身份/决策/未完成齐)
        if (full.contains("历史摘要")) {
            return reply("[摘要桩] 用户(租户 acme)12 轮咨询围绕订单 A1002 退款与计费展开:"
                    + "① 退款结论:A1002 未超 7 天,走无条件退款,金额 1500 元属高危已提交人工审批(审批单 t-7701,未完成);"
                    + "② SLA 口径:一般咨询 15 分钟首响应,复杂工单 2 个工作小时,超时自动升级;"
                    + "③ 计费口径:按 token 计量,月消费超预算线 80% 平台预警(该租户已触发 1 次);"
                    + "④ 否定类事实:未经用户确认的扣费不生效;"
                    + "⑤ 未完成:发票抬头拟改为苏州工业园区云匠科技有限公司,尚未办理。");
        }
        // 问答:固定文本与五层原料呼应,让"基于预算内上下文回答"在文本上可读
        return reply("[桩回复] 基于预算内的上下文回答:一般咨询 15 分钟内首次响应;您的订单 A1002 未超 7 天,"
                + "可走无条件退款(1500 元属高危,需人工审批,审批单 t-7701 处理中)。(固定文本,非真实模型)");
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        // 桩的流式 = 同一回复单帧吐出;真实链的流式 Usage/压缩语义见迭代 29
        return Flux.just(call(prompt));
    }

    private ChatResponse reply(String text) {
        // 回包构造链:ChatResponse(List<Generation>) → Generation(AssistantMessage)
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    /** 模型视角层序(供装配服务做"装配序 vs 桩收到序"的双列对照) */
    public List<String> capturedTypes() {
        return capturedTypes;
    }
}
```

**✅ 立即验证**（压缩与摘要随步骤 5 的 curl 逐字兑现：chat#1 触发摘要 v1、chat#2 复用 v1、chat#3 升级 v2——三种压缩态一轮演示全见）。

**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| 每轮都打"摘要 v 新写"日志 | 未覆盖段的增量判定没生效（covers 没随摘要推进覆写） | 检查 `st.covers = olderEnd` 是否被删——版本化的机关就在这一行 |
| 摘要把订单号压没了 | 摘要指令没写"保留数字与否定类事实"，或换了不带约束的摘要器 | 指令五类事实齐全 + 迭代 11 的忠实度评估器把这道关 |
| 重启后 V2 会话丢了 | 演示态存储在 JVM 内存 | 真实接入 = 换迭代 5 的 Redis 历史域做 Store，算法零改动 |

## 10.6 步骤 5：ContextAssemblyService + ChatV2Controller——五层组装与【上下文账】

三问先行：它是干什么的 = 统一上下文服务（V2 调优链）：压缩决策 → 预算分配 → 五层组装 → 桩调用 → 回合入账 → 账本回显，**一个管线、一份预算、一套优先级**；为什么此刻就有 = 前面各步的零件（粗估/配额/压缩/桩）都齐了，收口才能演示"模型到底看到了什么"；为什么装配用分配后的 kept 文本 = 账实一致——【上下文账】说 RAG 只剩 745 token，发给模型的就必须是 745 token 的那 5 块，账上裁掉的块绝不偷渡进 Prompt。

**机制框·五层拼接的排序三原则（15 夹 00 篇 §2.1/§2.2）**：层序不是品味问题，是三个可论证的原则——**稳定度递减**（从不变到每轮都变：System→工具→摘要→RAG→输入）；**优先级递减**（身份 > 能力 > 历史背景 > 本次依据 > 本次诉求）；**缓存友好**（稳定前缀在前最大化 KV Cache 命中——**层序设计 = 缓存设计**）。加上 1 篇 §1.1 的 Lost in the Middle：关键指令放首尾、参考文档居中且精简。**Advisor 分层注入正是这套层序的落地机制**：`defaultSystem`（第 1 层）/`defaultTools`（第 2 层，Schema 由框架生成）/`defaultAdvisors`（第 3/4 层——本工程迭代 4/5 挂的 `MessageChatMemoryAdvisor` 与迭代 2 挂的 `RetrievalAugmentationAdvisor`）/`.user()`（第 5 层）；真实的"MemoryAdvisor.builder().mode(SUMMARY)"是虚构 API——摘要记忆由本迭代的业务层压缩实现。

**机制框·Advisor Order 段位与链位对照（05 夹 03 篇 §5.4 段位表 + 05 夹 02 篇 §3）**：Advisor extends Ordered，数值越小越外层、先执行（洋葱模型去程按 Order 升序、回程降序，图解见 05 夹 02 篇 §2.3-§2.4）。工程上给自定义 Advisor 选段位按表入座，避免全挤默认值互相踩：

| Order 段位 | 用途 | 本工程占用 |
|-----------|------|-----------|
| 1-50 | 安全/认证（可能短路） | 迭代 3 限流（Controller 前置，同思想） |
| 50-100 | 缓存 | 迭代 12 语义缓存预留 |
| 100-200 | 路由/选择 | 迭代 23 模型路由预留 |
| 200-500 | 内容增强（检索/上下文注入） | RAG Advisor（order 0 属默认段）+ 记忆 Advisor **HP+200** + **压缩 Advisor HP+210（本迭代新增）** |
| 500+ | 后置处理（可观测） | 迭代 29 观测收拢预留 |

压缩 Advisor 排记忆 Advisor **之后**（HP+210 = 更内层）：先让记忆 Advisor 注入历史，压缩 Advisor 才有得压——这就是"**Advisor 分层注入 = 五层拼接的运行时**"的实证：层序写在 Order 里，不写在心情里。两个配套口径：①**context 两份语义**（05 夹 03 篇 §4.2）——请求 context 链内共享（put 一次下游可见），响应 context 是另一份、不回写请求；②**流式边界**（05 夹 09 篇 §1）——只实现 `adviseCall` 的 Advisor 在 stream() 路径**根本不被调用**，本迭代压缩只挂同步链，SSE 链留迭代 29 一并落。

```java
// test/test15/chat/service/ContextAssemblyService.java —— 统一上下文服务(V2 调优链)
// —— 同一文件,分四段展示 ——
package test.test15.chat.service;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import test.test15.chat.service.BudgetAllocateService;
import test.test15.chat.service.BudgetAllocateService.Allocation;
import test.test15.chat.service.BudgetAllocateService.BudgetLayer;
import test.test15.chat.service.BudgetAllocateService.LayerKind;
import test.test15.chat.service.BudgetAllocateService.LayerReport;
import test.test15.chat.service.HistoryCompactionService;
import test.test15.chat.service.HistoryCompactionService.CompactOutcome;
import test.test15.chat.stub.FakeChatModel;

import static test.test15.chat.service.TokenEstimator.estimate;

@Service
public class ContextAssemblyService {

    private static final Logger log = LoggerFactory.getLogger(ContextAssemblyService.class);

    /** 输入预算 8000 + 输出预留 800(10%):输出空间先扣,再谈输入怎么装 */
    public static final int TOTAL_BUDGET = 8000;
    public static final int RESERVE_OUTPUT = 800;

    private final HistoryCompactionService compaction;
    private final BudgetAllocateService allocator;
    private final FakeChatModel stub;
    private final ChatClient v2Chat;   // 架在桩上的 V2 客户端:客户端栈真实,模型行为是桩

    public ContextAssemblyService(HistoryCompactionService compaction, BudgetAllocateService allocator) {
        this.compaction = compaction;
        this.allocator = allocator;
        this.stub = new FakeChatModel();
        this.v2Chat = ChatClient.create(stub);
    }

    // ---- 第 1 层:System(全会话不变 → 前缀缓存最愿意缓存它,5 篇 §5.2 前缀禁时间戳) ----
    private static final String SYSTEM_TEXT =
            "你是智能客服平台助手。规则:只基于参考资料与对话历史回答;不确定就回复需要人工确认;"
            + "高危操作(退款超一千元)必须提示走人工审批;禁止承诺赔偿或改价。";
    // ---- 第 2 层:工具 Schema(按场景固定;真实链由 ChatClient 按注册工具自动注入,此处一条消息代表其位置) ----
    private static final String TOOLS_TEXT =
            "已启用工具:query-order 查订单、apply-refund 发起退款(高危,需审批)、query-session 查会话时效。";
```

```java
// ……接上段(同一文件):第 4 层检索块与播种脚本(数据常量区)
    // ---- 第 4 层 RAG:预置命中块(score 降序;生产态替换为 vectorStore.similaritySearch(...),预算代码零改动) ----
    //   块总量故意超过 RAG 配额——"RAG 爆炸压 RAG"的现场:低分块整块让位,高分块一字不动
    private static final List<BudgetAllocateService.RagChunk> RAG_CHUNKS = List.of(
            new BudgetAllocateService.RagChunk("平台服务等级承诺(SLA):一般咨询类问题,客服平台承诺 15 分钟内给出首次响应;"
                    + "涉及人工处理的复杂工单,承诺 2 个工作小时内给出处理方案。超出承诺时限的工单自动升级,由值班主管跟进并向用户致歉,"
                    + "升级工单每 2 小时向用户同步一次进展,直至方案给出。", 0.93),
            new BudgetAllocateService.RagChunk("退款总则:用户购买的服务,自付款之日起 7 天内可以申请无条件退款,超过 7 天按已使用量折算。"
                    + "单笔退款金额超过一千元的属于高危操作,必须经过人工审批后才能执行,审批单 30 分钟内无人处理自动作废;"
                    + "审批通过后款项原路退回,到账时效以支付渠道为准,平台不做加急承诺。", 0.90),
            new BudgetAllocateService.RagChunk("计费说明:平台按对话消耗的 token 数量计量费用,模型调用与知识库检索分开计价。"
                    + "账单按自然月出具,每月 1 日推送上月账单。单租户月消费超过预算线的 80% 时平台会发送预警通知,"
                    + "连续两个月超线的租户进入配额复核流程。", 0.87),
            new BudgetAllocateService.RagChunk("会话规则:每个会话的对话历史默认保留 7 天,到期自动清理。同一账号支持网页端与移动端同时在线,"
                    + "两端的消息实时同步。会话超时时间为 30 分钟,超时后需要重新开始会话,但历史记录仍可查询,查询入口在工单详情页。", 0.82),
            new BudgetAllocateService.RagChunk("处理案例:用户投诉物流延迟,客服核对订单 A1032 后确认超 72 小时,按延迟补偿规则发放 20 元券,"
                    + "并在工单备注了补偿依据;同类咨询先查订单实际签收时间,再对照承诺时限判定是否补偿,不要凭用户口头描述直接承诺补偿。", 0.75),
            new BudgetAllocateService.RagChunk("高频问题口径:忘记密码的用户通过登录页的找回入口自助重置,无需联系人工;账号被锁定的用户在 30 分钟"
                    + "冷却后自动解锁;登录收不到验证码时先检查垃圾短信箱,仍未收到可切换语音验证码。三类问题应引导自助处理,不创建工单,"
                    + "避免占用人工坐席。", 0.68),
            new BudgetAllocateService.RagChunk("历史公告(2025-11):双 11 期间物流查询类咨询量激增,平台曾临时放宽首响应时限至 30 分钟;"
                    + "该临时口径已失效,现行 SLA 仍以 15 分钟为准,引用前务必核对时效。", 0.52));

    /**
     * 12 轮脚本对话(播种用):前 6 轮刻意写厚(它们落在压缩的"老段",摘要省多少钱由它们决定),
     * 后 6 轮刻意写薄(它们是"近 6 轮原文窗口",本来就要原样保留)。五类事实(数字/否定/身份/决策/未完成)
     * 集中在前 6 轮——摘要桩的固定文本逐条可对。
     */
    static final List<String[]> SCRIPT_TURNS = List.of(
            new String[]{"我的订单 A1002 到货了,但屏幕有划痕,能退吗?",
                    "可以。按退款总则,付款之日起 7 天内可申请无条件退款;您的订单 A1002 仍在时限内,我为您登记退款申请,"
                            + "登记后生成退款工单,后续每一步都在工单里留痕。"},
            new String[]{"这单 1500 元也能退吗?",
                    "单笔退款超过一千元属于高危操作,必须经过人工审批后才能执行。已为您提交审批单 t-7701,"
                            + "30 分钟内无人处理会自动作废;审批结果以站内信通知,批准后款项原路退回。"},
            new String[]{"审批要等多久?",
                    "一般咨询类问题承诺 15 分钟内首次响应;涉及人工处理的复杂工单,承诺 2 个工作小时内给出处理方案;"
                            + "超时自动升级由值班主管跟进,升级工单每 2 小时同步一次进展。"},
            new String[]{"平台怎么收费的?",
                    "平台按对话消耗的 token 数量计量费用,模型调用与知识库检索分开计价,账单按自然月出具,"
                            + "每月 1 日推送上月账单;逐日明细在租户控制台的账单页。"},
            new String[]{"我上个月好像被扣了很多钱",
                    "单租户月消费超过预算线的 80% 时平台会发送预警通知。查到您的租户本月已触发 1 次预警,"
                            + "明细可在月账单逐条核对,每一笔都标注了是哪次会话消耗的。"},
            new String[]{"我没同意这笔扣费;另外把发票抬头改成苏州工业园区云匠科技有限公司",
                    "两件事分开说:① 未确认的扣费不会生效——确认后才会计费(否定类事实),可对该笔发起争议,"
                            + "7 天无条件退款政策同样适用,争议期间费用冻结;② 发票抬头变更已登记,线下流程尚未办理完成,办结即通知。"},
            new String[]{"会话和聊天记录会保存多久?",
                    "历史默认保留 7 天;会话超时 30 分钟,超时重新开始,但历史记录仍可查询。"},
            new String[]{"手机和网页能同时登录吗?",
                    "可以,同一账号两端同时在线,消息实时同步。"},
            new String[]{"我忘记密码了",
                    "登录页找回入口自助重置,无需人工;账号被锁 30 分钟冷却后自动解锁。"},
            new String[]{"退款什么时候到账?",
                    "审批通过后原路退回,时效以支付渠道为准;您的 t-7701 仍在处理中。"},
            new String[]{"复杂工单的处理时限是多久?",
                    "复杂工单承诺 2 个工作小时内给出处理方案。"},
            new String[]{"刚才说的发票,办好了吗?",
                    "尚未办理,办结后第一时间通知您。"});

    /** 播种脚本对话(turns 上限 12):V2 存储不设窗口上限——>20 条的触发才有原料 */
    public int seed(String conversationId, int turns) {
        int n = Math.min(turns, SCRIPT_TURNS.size());
        return compaction.seed(conversationId, SCRIPT_TURNS.subList(0, n));
    }
```

```java
// ……接上段(同一文件):主流程上 半——压缩决策与预算分配
    /** V2 问答:压缩决策 → 预算分配 → 五层组装 → 桩调用 → 回合入账 → 账本回显 */
    public Mono<String> ask(String conversationId, String question) {
        return Mono.fromCallable(() -> assembleAndAnswer(conversationId, question))
                // 预算/装配/粗估是纯 CPU 毫秒级,但摘要器桩调用与整体链风格与 V1 对齐:出事件循环
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String assembleAndAnswer(String conversationId, String question) {
        // ① 压缩决策(先于装配:摘要与近 6 轮都是五层的原料)
        CompactOutcome co = compaction.compact(conversationId, t -> summarize(t));
        if ("SUMMARIZED".equals(co.kind())) {
            log.info("【压缩】{} 历史 {} token → 摘要+近 6 轮 {} token(摘要 v{} 新写,≤200 字保留数字/否定/身份/决策/未完成)",
                    conversationId, co.rawHistoryTokens(), co.compactedTokens(), co.version());
        } else if ("REUSED".equals(co.kind())) {
            log.info("【压缩】复用摘要 v{}(增量未达 {},摘要版本化——每轮重写=重复烧钱+前缀漂移)",
                    co.version(), HistoryCompactionService.RESUMMARY_DELTA);
        }

        // ② 近 6 轮窗口 → 块形态交预算器:score 携带原始下标,整条淘汰最老消息(对话原子,不劈半条)
        List<BudgetAllocateService.RagChunk> windowChunks = new ArrayList<>();
        for (int i = 0; i < co.rawWindow().size(); i++) {
            windowChunks.add(new BudgetAllocateService.RagChunk(co.rawWindow().get(i).getText(), i));
        }

        // ③ 六层预算分配:System/输入是 FLOOR,工具/摘要/RAG/近 6 轮按比例竞争
        //   配额按客服场景倾斜(8 篇 §8.4 场景化:客服重记忆——历史层拿最大配额)
        Allocation alloc = allocator.allocate(TOTAL_BUDGET, RESERVE_OUTPUT, List.of(
                new BudgetLayer("System", LayerKind.FLOOR, 0, SYSTEM_TEXT, null),
                new BudgetLayer("输入", LayerKind.FLOOR, 0, question, null),
                new BudgetLayer("工具Schema", LayerKind.COMPETE, 0.08, TOOLS_TEXT, null),
                new BudgetLayer("记忆摘要", LayerKind.COMPETE, 0.08,
                        co.summary().isEmpty() ? "(无摘要——窗口未触发)" : co.summary(), null),
                new BudgetLayer("RAG", LayerKind.COMPETE, 0.12, "", RAG_CHUNKS),
                new BudgetLayer("近6轮历史", LayerKind.COMPETE, 0.52, "", windowChunks)));
        int system = kept(alloc, "System"), tools = kept(alloc, "工具Schema"), summary = kept(alloc, "记忆摘要");
        int rag = kept(alloc, "RAG"), historyTok = kept(alloc, "近6轮历史"), input = kept(alloc, "输入");
```

```java
// ……接上段(同一文件):主流程下半——五层组装、桩调用与账本回显
        // ④ 五层组装:装配用分配后的 kept 文本(账上多少,发给模型的就是多少)
        //   层序 = 稳定度递减/优先级递减/缓存友好(2 篇 §2.1):System→工具→摘要→RAG→近 6 轮→输入
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(keptText(alloc, "System")));
        messages.add(new SystemMessage(keptText(alloc, "工具Schema")));
        messages.add(new SystemMessage("历史摘要(v" + co.version() + "): " + keptText(alloc, "记忆摘要")));
        messages.add(new SystemMessage("参考资料:\n" + keptText(alloc, "RAG")));
        // 近 6 轮按 keptScores(原始下标)回填 Message——被整条淘汰的最老消息不出现,保持 user/assistant 交替
        List<Double> keptIdx = keptScores(alloc, "近6轮历史");
        for (int i = 0; i < co.rawWindow().size(); i++) {
            final int idx = i;
            // Double 装箱比较必须比值:d.intValue() == idx(d == idx 会自动拆箱,但显式写出更防呆)
            if (keptIdx.stream().anyMatch(d -> d.intValue() == idx)) {
                messages.add(co.rawWindow().get(idx));
            }
        }
        messages.add(new UserMessage(question));
        // 护栏左移:层序错了这里先炸,别等模型回答跑偏才发现
        if (!(messages.get(0) instanceof SystemMessage) || !(messages.get(messages.size() - 1) instanceof UserMessage)) {
            throw new IllegalStateException("组装顺序违规:System 必须在最前、User 必须在最后");
        }

        // ⑤ 桩调用(chatResponse 出口——迭代 9 纪律;桩无 Usage,判空按 0 记)
        ChatResponse resp = v2Chat.prompt(new Prompt(messages)).call().chatResponse();
        String answer = resp == null || resp.getResult() == null ? "(空回答)" : resp.getResult().getOutput().getText();
        Usage usage = resp != null && resp.getMetadata() != null ? resp.getMetadata().getUsage() : null;
        Integer total = usage == null ? null : usage.getTotalTokens();
        log.info("【计量】V2 桩调用 usage total={}(桩无 Usage,判空按 0 记——判空纪律与 V1 同源)", total);

        // ⑥ 回合入账:下一轮它就是历史
        compaction.append(conversationId, question, answer);

        // ⑦ 旧装配对照(迭代 9 形态):窗口 20 条全量 + RAG 全部块全拼 + 工具 + System,每轮全价重付
        int legacyTokens = legacyAssemblyTokens(conversationId, question);
        int inputAndHistory = input + historyTok;
        log.info("【上下文账】System={}/工具={}/摘要={}/RAG={}/输入与近6轮={}/合计={}/预算={}",
                system, tools, summary, rag, inputAndHistory, alloc.usedTokens(), TOTAL_BUDGET);
        // 预算事件随响应体带走:哪层整块淘汰了谁(score 即身份),淘汰流水与日志同源
        List<Double> ragScores = RAG_CHUNKS.stream().map(BudgetAllocateService.RagChunk::score).toList();
        List<Double> windowScores = windowChunks.stream().map(BudgetAllocateService.RagChunk::score).toList();

        // ⑧ 响应体 = 回答 + 账本(响应体给读者,日志给运维——双出口同源)
        String orderNote = "装配 " + messages.size() + " 条消息,首 SYSTEM 尾 USER;桩视角层序 "
                + stub.capturedTypes().size() + " 条,双列一致";
        return answer + "\n---- 迭代 10 调优账 ----\n"
                + "历史(全量 " + co.rawHistoryTokens() + " token)→ 摘要+近 6 轮(" + co.compactedTokens() + " token)"
                + ",压缩态=" + co.kind() + "(v" + co.version() + ")\n"
                + "旧装配对照(窗口20条全量+RAG全拼+工具) ≈ " + legacyTokens + " token → 新装配合计 "
                + alloc.usedTokens() + " token(预算 " + TOTAL_BUDGET + ",余 " + (TOTAL_BUDGET - alloc.usedTokens()) + ")\n"
                + "【上下文账】System=" + system + "/工具=" + tools + "/摘要=" + summary + "/RAG=" + rag
                + "/输入与近6轮=" + inputAndHistory + "/合计=" + alloc.usedTokens() + "/预算=" + TOTAL_BUDGET + "\n"
                + "预算事件: " + evictions(alloc, "RAG", ragScores) + ";" + evictions(alloc, "近6轮历史", windowScores) + "\n"
                + "层序校验: " + orderNote;
    }

    /** 淘汰明细:全量 score 里不在 keptScores 里的就是被整块淘汰的块(score 是调用方塞的身份) */
    private String evictions(Allocation alloc, String name, List<Double> allScores) {
        List<Double> kept = keptScores(alloc, name);
        List<String> evicted = new ArrayList<>();
        for (Double s : allScores) {
            // Double 装箱后 == 比的是引用——必须比值(d.doubleValue()),否则全判成"被淘汰"
            if (kept.stream().noneMatch(d -> d.doubleValue() == s.doubleValue())) {
                evicted.add(String.valueOf(s));
            }
        }
        return evicted.isEmpty() ? name + " 层配额内全量装入" : name + " 层整块淘汰 score " + evicted;
    }

    /** 旧装配对照:迭代 9 形态 = 20 条窗口全量 + RAG 全部块全拼 + 工具 + System(每轮全价,无摘要) */
    private int legacyAssemblyTokens(String conversationId, String question) {
        List<Message> store = compaction.snapshot(conversationId);
        int from = Math.max(0, store.size() - 19);   // 旧链窗口 20 条含当前问题,历史取前 19 条
        String windowText = HistoryCompactionService.transcript(store.subList(from, store.size()));
        String ragAll = RAG_CHUNKS.stream().map(BudgetAllocateService.RagChunk::text)
                .collect(Collectors.joining("\n"));
        return estimate(SYSTEM_TEXT) + estimate(TOOLS_TEXT) + estimate(ragAll) + estimate(windowText) + estimate(question);
    }

    /** V2 摘要器:同一根桩,按"历史摘要"标记词分派——摘要文本固定,整链确定性 */
    private String summarize(String transcript) {
        ChatResponse resp = v2Chat.prompt()
                .system(HistoryCompactionService.SUMMARY_INSTRUCTION)
                .user(transcript)
                .call()
                .chatResponse();
        return resp == null || resp.getResult() == null ? "(摘要为空)" : resp.getResult().getOutput().getText();
    }

    private int kept(Allocation alloc, String name) {
        return alloc.layers().stream().filter(r -> r.name().equals(name))
                .findFirst().map(LayerReport::keptTokens).orElse(0);
    }

    private String keptText(Allocation alloc, String name) {
        return alloc.layers().stream().filter(r -> r.name().equals(name))
                .findFirst().map(LayerReport::keptText).orElse("");
    }

    private List<Double> keptScores(Allocation alloc, String name) {
        return alloc.layers().stream().filter(r -> r.name().equals(name))
                .findFirst().map(LayerReport::keptScores).orElse(List.of());
    }
}
```

```java
// test/test15/chat/controller/ChatV2Controller.java —— 整类替换:stub → 真(注入统一上下文服务)
package test.test15.chat.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import test.test15.chat.service.ContextAssemblyService;

/**
 * V2 调优链端点(与旧链 /test15/chat 双链对照)——终态:两口全真。
 * ★ 本步修改:注入 ContextAssemblyService 替换 stub 静态形态——播种真进存储、
 *   问答真跑压缩/预算/五层组装管线,调优账数字转真(响应体形状与 stub 逐字一致,前端零改动)。
 * 按界面基调「端点 ≠ 页面」:迭代 10 不新增导航项,V2 两口是调优演示口,curl 永远可验。
 */
@RestController
@RequestMapping("/test15/v2")
public class ChatV2Controller {

    private final ContextAssemblyService assembly;   // ★ 本步新增:统一上下文服务(替换 stub 静态形态)

    // ★ 本步修改:构造器无参变一参(少写赋值 = assembly 为 null,第一枪就 NPE)
    public ChatV2Controller(ContextAssemblyService assembly) {
        this.assembly = assembly;
    }

    /** 播种脚本对话(turns 上限 12):返回当前消息总数,>20 即满足压缩触发条件 */
    @GetMapping("/seed")
    public Mono<String> seed(@RequestParam String tenantId,
                             @RequestParam String sessionId,
                             @RequestParam(defaultValue = "12") int turns) {
        String conversationId = tenantId + ":" + sessionId;
        // ★ 本步修改:算术回执 → 真播种(脚本对话进存储,>20 条的触发原料从这里来)
        int size = assembly.seed(conversationId, turns);
        return Mono.just("已播种 " + conversationId + ":" + turns + " 轮 " + size + " 条历史"
                + (size > 20 ? "(>20 条,下一问触发滚动摘要)" : "(未达触发线)"));
    }

    /** V2 问答:响应体 = 回答 + 调优账(压缩态/新旧装配对照/【上下文账】分层报告/预算事件/层序校验) */
    @GetMapping("/chat")
    public Mono<String> chat(@RequestParam String tenantId,
                           @RequestParam String sessionId,
                           @RequestParam String question) {
        String conversationId = tenantId + ":" + sessionId;
        // ★ 本步修改:静态账本 → 真管线(压缩决策/预算分配/五层组装在 service 内,账本数字由桩链实测产出)
        return assembly.ask(conversationId, question);
    }
}
```

（与 stub 版对照，本拍变了三处：注入 `ContextAssemblyService`、构造器无参变一参、seed/chat 从静态形态换成真服务调用；回执行与调优账的**形状一个字没变**——这正是前端零改动的契约承诺。）

旧链（真模型）也同步升级——**ChatConfig 增量**：压缩 Advisor 挂默认链、排在记忆 Advisor 之后。摘要器走真实 ChatClient（摘要文本以实际返回为准，形态档）；确定性演示走 V2 桩链，两条链共用同一套压缩算法：

```java
// test/test15/chat/config/ChatConfig.java —— 增量:压缩 Advisor 挂默认链(排记忆 Advisor 之后)
// —— 在既有 ChatConfig 上追加(import 新增 org.springframework.core.Ordered 不需要——order 常量在 Advisor 类内;
//    新增 import test.test15.chat.advisors.HistoryCompactionAdvisor 与 HistoryCompactionService 两行) ——

    // ★ 本步新增:压缩 Advisor——排记忆 Advisor(HP+200)之后(order 数值更大=更内层):
    //   记忆 Advisor 注入完历史,这里才有得压。摘要器用真实 ChatClient(生产链,摘要文本以实际返回为准)
    @Bean
    public HistoryCompactionAdvisor historyCompactionAdvisor(ChatClient.Builder builder) {
        ChatClient summarizer = builder.build();
        return new HistoryCompactionAdvisor(
                transcript -> summarizer.prompt()
                        .system(HistoryCompactionService.SUMMARY_INSTRUCTION)
                        .user(transcript)
                        .call()
                        .content());
    }

**机制框·摘要调用的三件生产账（2026-12-09 架构评审立锚）**：上面这个 summarizer 是挂在问答主链内的**内联同步 LLM 调用**，学习态三件事要知道：①**无超时**——摘要挂起直接传导到主链 TTFT（触发压缩那一次问答多付一次 LLM 往返，延迟无账）；②**无降级**——摘要失败 = 整条问答失败（压缩是优化不是正确性，生产态应包 timeout + 失败降级为「不压直接发」——CompactOutcome 走 REUSED 形态）；③**摘要 token 不进计量**——summarizer 是独立 ChatClient，不经迭代 9 的 recordUsage 出口，三账对平排查时「摘要调用」要单列行目（23 篇「有调用绕过唯一出口」判据的已知例外，立此存照免假警报）。

    // ★ 本步修改:chatClient(...) 整方法替换——挂链区两行原样,只在末尾再挂一行 + 构造加参。
    //   改前 = 迭代 4 版:ragAdvisor/memoryAdvisor 两参两行挂链;漏改构造参数,Advisor 注入不进来,
    //   启动即 NoSuchBeanDefinitionException——"只加一行"的坑就在参数表上
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, RetrievalAugmentationAdvisor ragAdvisor,
                          MessageChatMemoryAdvisor memoryAdvisor,
                          HistoryCompactionAdvisor historyCompactionAdvisor) {   // ★ 本步修改:参数 +1
        return builder
                .defaultAdvisors(ragAdvisor)
                .defaultAdvisors(memoryAdvisor)
                // ★ 本步新增:压缩 Advisor 排记忆 Advisor(HP+200)之后(HP+210 = 更内层)——先注入才有得压
                .defaultAdvisors(historyCompactionAdvisor)
                .build();
    }
```

```java
// test/test15/chat/advisors/HistoryCompactionAdvisor.java —— 旧链(V1)的压缩 Advisor(同一文件,分两段)
package test.test15.chat.advisors;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.Ordered;

import static test.test15.chat.service.TokenEstimator.estimate;

/**
 * 旧链(V1)的压缩 Advisor——排记忆 Advisor(默认 HP+200)之后(order 数值更大 = 更内层):
 * 记忆 Advisor 注入完历史,这里才有得压。
 *
 * <p>触发两条件任一(素材 4 篇 §4.3 触发阈值表):历史段 >20 条 / 历史段 token > 预算 60%(4800)。
 * 压法与 V2 同一套:窗口外老段摘要 + 最近 6 轮原样。ChatClientRequest 没有 messages() 写法——
 * 改历史 = 重建整个 Prompt 再 mutate(05 夹 09 篇 §4 实证口径)。</p>
 *
 * <p>范围边界:只实现 adviseCall——只实现它的 Advisor 在 stream() 路径根本不被调用
 * (05 夹 09 篇 §1),SSE 链的压缩留迭代 29 可观测收拢时一并落。</p>
 */
public class HistoryCompactionAdvisor implements CallAdvisor {

    private static final Logger log = LoggerFactory.getLogger(HistoryCompactionAdvisor.class);

    /** 摘要器:transcript → 摘要文本(生产链由 ChatConfig 用真实 ChatClient 装配;摘要文本以实际返回为准) */
    private final Function<String, String> summarizer;

    public HistoryCompactionAdvisor(Function<String, String> summarizer) {
        this.summarizer = summarizer;
    }

    @Override
    public String getName() {
        return "HistoryCompactionAdvisor";
    }

    @Override
    public int getOrder() {
        // 记忆 Advisor = HP+200;本类 HP+210 = 更内层:先让记忆注入,再做压缩
        return Ordered.HIGHEST_PRECEDENCE + 210;
    }
```

```java
// ……接上段(同一文件):adviseCall——切三段、判触发、压老段、重建 Prompt
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        List<Message> all = request.prompt().getInstructions();
        // 切三段:前导 System(不动) + 中段历史(压缩对象) + 末条当前输入(不动)
        int lead = 0;
        while (lead < all.size() && all.get(lead).getMessageType() == MessageType.SYSTEM) {
            lead++;
        }
        int last = all.size() - 1;
        if (last - lead < HistoryCompactionService.RAW_MESSAGES) {
            return chain.nextCall(request);   // 历史段不足一个窗口:无老段可压(首轮/分类调用直达这里)
        }
        List<Message> history = all.subList(lead, last);
        int tokens = estimate(HistoryCompactionService.transcript(history));
        boolean triggered = history.size() > HistoryCompactionService.TRIGGER_MESSAGES
                || tokens > HistoryCompactionService.TOKEN_CEILING;
        if (!triggered) {
            return chain.nextCall(request);
        }
        // 压缩:窗口外老段摘要 + 最近 6 轮原样保留(三级窗口的前两级)
        int olderEnd = history.size() - HistoryCompactionService.RAW_MESSAGES;
        List<Message> older = history.subList(0, olderEnd);
        List<Message> raw = history.subList(olderEnd, history.size());
        String summary = summarizer.apply(HistoryCompactionService.transcript(older));
        int afterTokens = estimate(summary) + estimate(HistoryCompactionService.transcript(raw));
        log.info("【压缩·旧链】历史段 {} 条/{} token → 摘要+近 6 轮 {} token", history.size(), tokens, afterTokens);
        // 重建整个 Prompt:前导 System + 摘要 + 近 6 轮 + 当前输入,options 原样携带
        List<Message> rebuilt = new ArrayList<>(all.subList(0, lead));
        rebuilt.add(new SystemMessage("历史摘要(v1): " + summary));
        rebuilt.addAll(raw);
        rebuilt.add(all.get(last));
        ChatClientRequest mutated = request.mutate()
                .prompt(new Prompt(rebuilt, request.prompt().getOptions()))
                .build();
        return chain.nextCall(mutated);
    }
}
```

**前端可见面（B 类·契约不变）**：旧链 `/test15/chat` 挂上压缩 Advisor 后，页面上能看到的变化只有一处——长会话的回答不再丢早期事实（第 21 条起最老消息不再硬蒸发，订单号/审批单号/否定类事实随摘要保留）。帧形态零变化：出口仍是迭代 4 立下的流式纯文本，前端解析器零适配；`【压缩·旧链】`行是控制台日志出口，不经流。前端早已按既有契约联调，后端跟上即转绿——这正是"能力升级不走 stub"的形态（A/B/C 判据见篇首速览表；V1 链压缩是兜底岗位——多数会话不达触发线，要现场看它，把 V1 会话喂胖到 token 超线再问一轮）。

**✅ 立即验证**（stub 行为转真点：步骤 1 里播种只算回执、问答只回静态账本——从本拍起播种真进存储、压缩三态 v1/REUSED/v2 真实发生。重启 → 播种 12 轮 → 连问三枪，三种压缩态与预算事件一次看全）：

```bash
curl -s -G "http://127.0.0.1:8082/test15/v2/seed" \
  --data-urlencode "tenantId=acme" --data-urlencode "sessionId=s-1001" --data-urlencode "turns=12"
```

预期输出（播种回执）：

```
已播种 acme:s-1001:12 轮 24 条历史(>20 条,下一问触发滚动摘要)
```

```bash
curl -s -G "http://127.0.0.1:8082/test15/v2/chat" \
  --data-urlencode "tenantId=acme" --data-urlencode "sessionId=s-1001" \
  --data-urlencode "question=那我的发票抬头改完了吗?"
```

预期输出（chat#1：触发摘要 v1 + 预算分配 + 五层账本，逐字对照）：

```
[桩回复] 基于预算内的上下文回答:一般咨询 15 分钟内首次响应;您的订单 A1002 未超 7 天,可走无条件退款(1500 元属高危,需人工审批,审批单 t-7701 处理中)。(固定文本,非真实模型)
---- 迭代 10 调优账 ----
历史(全量 1056 token)→ 摘要+近 6 轮(551 token),压缩态=SUMMARIZED(v1)
旧装配对照(窗口20条全量+RAG全拼+工具) ≈ 2100 token → 新装配合计 1440 token(预算 8000,余 6560)
【上下文账】System=99/工具=41/摘要=242/RAG=745/输入与近6轮=313/合计=1440/预算=8000
预算事件: RAG 层整块淘汰 score [0.68, 0.52];近6轮历史 层配额内全量装入
层序校验: 装配 17 条消息,首 SYSTEM 尾 USER;桩视角层序 17 条,双列一致
```

同时应用控制台出现四行日志（与响应体同源，【预算分配】两行的 94/158 就是 0.52/0.68 两块的粗估）：`【压缩】acme:s-1001 历史 1056 token → 摘要+近 6 轮 551 token(摘要 v1 新写,…)`、`【预算分配】RAG 层整块淘汰:score=0.52 腾出 94 token`、`【预算分配】RAG 层整块淘汰:score=0.68 腾出 158 token`、`【上下文账】System=99/工具=41/摘要=242/RAG=745/输入与近6轮=313/合计=1440/预算=8000`。

```bash
curl -s -G "http://127.0.0.1:8082/test15/v2/chat" \
  --data-urlencode "tenantId=acme" --data-urlencode "sessionId=s-1001" \
  --data-urlencode "question=审批单 t-7701 现在什么状态?" | tail -6
curl -s -G "http://127.0.0.1:8082/test15/v2/chat" \
  --data-urlencode "tenantId=acme" --data-urlencode "sessionId=s-1001" \
  --data-urlencode "question=复杂工单的处理时限是多久?" | tail -6
```

预期输出（chat#2 复用摘要 v1——回答行与 chat#1 逐字相同，桩固定文本，只看账本变化；chat#3 增量过线升级 v2）：

```
---- 迭代 10 调优账 ----
历史(全量 1317 token)→ 摘要+近 6 轮(747 token),压缩态=REUSED(v1)
旧装配对照(窗口20条全量+RAG全拼+工具) ≈ 2248 token → 新装配合计 1636 token(预算 8000,余 6364)
【上下文账】System=99/工具=41/摘要=242/RAG=745/输入与近6轮=509/合计=1636/预算=8000
预算事件: RAG 层整块淘汰 score [0.68, 0.52];近6轮历史 层配额内全量装入
层序校验: 装配 17 条消息,首 SYSTEM 尾 USER;桩视角层序 17 条,双列一致
```

```
---- 迭代 10 调优账 ----
历史(全量 1578 token)→ 摘要+近 6 轮(961 token),压缩态=SUMMARIZED(v2)
旧装配对照(窗口20条全量+RAG全拼+工具) ≈ 2367 token → 新装配合计 1852 token(预算 8000,余 6148)
【上下文账】System=99/工具=41/摘要=242/RAG=745/输入与近6轮=725/合计=1852/预算=8000
预算事件: RAG 层整块淘汰 score [0.68, 0.52];近6轮历史 层配额内全量装入
层序校验: 装配 17 条消息,首 SYSTEM 尾 USER;桩视角层序 17 条,双列一致
```

**怎么读这三枪**：①qa#1 的历史 1056 = 老段 738 + 近 6 轮 296 + 转写前缀——摘要把 738 压成 242（-67%），窗口 296 原样全保，这是"时间越近越完整、越远越抽象"的兑现；②qa#2 只多了一对问答就**不再重写摘要**（REUSED）——摘要版本化省下的就是"每轮一次摘要调用 + 一次缓存作废"；③qa#3 增量过 4 条线升级 v2；④三轮 RAG 层都是 997 raw 压进 850 配额装 745——**RAG 爆炸压 RAG**，0.93/0.90/0.87/0.82/0.75 五块高分块一字未动；⑤三轮装配合计 1440/1636/1852 全部在预算 8000 内。**失败排查**：

| 症状 | 根因 | 处置 |
|---|---|---|
| 启动失败：ChatModel 缺 Bean 或候选歧义 | 桩注册成了 Bean（与真模型 OpenAiChatModel 冲突） | 桩只在 ContextAssemblyService 内 `new`——它是自建自持的，不进容器 |
| chat 响应与上文数字不一致 | 播种的 turns 不是 12（脚本被截短，老段/窗口比例变了） | turns 用默认 12；脚本与前六轮文案是数字的"产地"，改文案必改数字 |
| 重启后 seed 报 24 条、chat 却没触发摘要 | V2 存储在内存，重启即清——seed 与 chat 之间隔了一次重启 | 重启后先 seed 再 chat；生产态换 Redis 历史域后此坑消失 |
| 旧链(V1)的压缩没动静 | 历史段没过触发线(>20 条或 >4800 token)——窗口才 20 条，多数会话不达标 | V1 链压缩是兜底岗位；要现场看它，把 V1 会话喂胖到 token 超线再问一轮 |

**机制框·统一上下文服务的收口纪律与反模式（15 夹 00 篇 §8/§9）**：本迭代把散装装配收成一个管线，五条纪律一次立齐——

| 纪律 | 内容 | 本工程落点 |
|------|------|-----------|
| 一个管线一份预算 | 十处拼 Prompt = 十处各自截断、预算无人管、缓存必失效 | ContextAssemblyService 唯一装配点 |
| 两条底线 | **系统提示与用户输入永不裁**——前者锚身份与约束，后者是本轮唯一权威 | FLOOR 两档，超了报警不裁 |
| 分层配额场景化 | 客服重记忆、分析重 RAG——配额在基线上按场景倾斜 | 近 6 轮层 0.52 最大配额 |
| 层序 = 缓存序 | 稳定层在前 + 检索缓存（相同 query 复用检索结果，知识更新时失效） | 层序护栏 + 检索缓存留迭代 12/15 |
| 裁剪可观测 | 每次裁剪记录"裁了什么剩多少"——成本审计对账 + 解释"模型为什么没看到那段" | 【上下文账】+ 预算事件行 |

五条反模式逐条对号（9 篇 原文五条）：**全量塞入**（旧链 RAG 全拼——本迭代配额化）；**无压缩**（旧链窗口硬淘汰——本迭代滚动摘要）；**前缀漂移**（System 含时间戳——本工程 System 静态常量，5 篇 §5.2 前缀禁时间戳）；**信息放中间**（关键指令埋在 RAG 中间——五层序 System 首输入尾）；**缓存不分租户**（迭代 12 语义缓存的租户隔离预锚——`conversationId = tenantId:session` 从第一天就是组合键）。

## 10.7 迭代 10 收尾六件套

**① 自检四问**：

1. 为什么 RAG 爆炸压 RAG 不砍 System？（→ §10.4 机制框：两条底线——System 锚身份与约束、用户输入是本轮唯一权威，裁了就是"模型忘了自己是谁/用户问了什么"；RAG 是本轮依据，**可重检索 = 可逆信息优先丢弃**；再叠加 Lost in the Middle——关键指令必须占首尾，中间位置本来就记不住）
2. 近 6 轮为什么按"整条淘汰"而不是文本截断？（→ §10.5：对话原子不劈半条——半句 user 配半句 assistant 等于给模型一段断头对话；尾部截断留给摘要/描述类文本层，两种裁剪粒度按层形态分流）
3. 摘要版本化省的是什么钱？（→ §10.5 机制框：重写 = 一次摘要 LLM 调用 + 前缀漂移引发的缓存全失效——v1 连用、增量 ≥4 才 v2，这是 4 篇 §4.4 联算判据的三对策之二，第三条"只压动态尾部"由压缩点永远落在历史层兑现）
4. V2 链为什么敢零真实 LLM？（→ §10.4 桩：结构保证不靠自觉——桩自建自持不进容器，确定性输出才配写"预期输出原文"；对照旧链真模型走形态档）

**② 键清单**：Redis 键域**零新增**（V2 会话存储是演示态内存 Store，真实接入换迭代 5 的 Redis 历史域——键域账本不动）；Kafka 零新增。新增日志标签：`【压缩】`/`【压缩·旧链】`/`【上下文账】`/`【预算分配】`/`【计量】`（V2 桩调用行）。

**③ 工程结构盘点**：chat 微服务新增上下文/缓存优化角色类（service 3 类：TokenEstimator/BudgetAllocateService/HistoryCompactionService + advisors 1 类：HistoryCompactionAdvisor + stub 1 类：FakeChatModel）；chat 微服务 +2 类（service/ContextAssemblyService、controller/ChatV2Controller——controller 经步骤 1 stub 立契约、步骤 5 整类替换为真）；ChatConfig 增量 1 Bean。共 **50 类 + 启动类**（48 + 03 篇 PlatformApiClient + 08 篇 ApprovalApiClient）。00 篇 §0.4 地图核对：ChatV2Controller/ContextAssemblyService/BudgetAllocateService 三个名字与地图一致；chat 微服务的调优角色新增 advisors/ 与 stub/ 两个角色目录与 TokenEstimator/HistoryCompactionService/HistoryCompactionAdvisor 三个地图外类、chat/service 的 ContextAssemblyService 与地图一致——**地图偏差一处（调优角色类名清单），收官对账并入**。

**④ 坐标系回报**：**控制面** = chat 微服务的调优角色 5 类（预算/压缩是典型控制面岗位：不推理，只决定"模型看到什么、花多少"）；**数据面** = chat 微服务长出 V2 调优链（数据面为控制面的预算决策供数——各层 raw/kept 数字全部由数据面原料产生）；**状态后端** = 键域零变更（V2 会话存储演示态在内存，Redis 历史域是它的生产态落点）。归因链新增一环：迭代 9 的账回答"花了多少"，本迭代的【上下文账】回答"**花在哪一层**"——S1 的第一张诊断表落地。

**⑤ 量化验收**（before/after，桩链实测逐字可复现）：

| 指标 | before（迭代 9 形态） | after（本迭代） | 变化 |
|------|----------------------|-----------------|------|
| 单轮上下文 Token 账（chat#1 同会话同问题） | 旧装配 ≈2100 token（窗口 20 条全量+RAG 全拼+工具） | 新装配合计 1440 token | **-31%** |
| 历史膨胀账 | 无压缩，窗口滚动硬丢（第 21 条起最老消息蒸发） | 历史全量 1056 → 摘要+近 6 轮 551 token | **-48%**，且零硬丢（订单号/审批单/否定类事实全在摘要里） |
| RAG 层 | 命中块全量拼接（raw 997） | 配额 850 内装 745（低分两块 94+158 整块让位） | 高分 5 块一字未动 |
| 预算命中率 | 无预算概念 | 三轮装配 1440/1636/1852，全部 ≤8000 | **100%**（0 次超预算） |
| 摘要调用次数 | —— | 三轮问答只发生 2 次（v1/v2），chat#2 复用 | -33% 摘要调用 |

**⑥ 痛点预告**：账压下来了、层序有账本了——但财务的下一个问题立刻接上："**压缩了 48%，答案质量有没有被摘要伤到？凭什么说变好了？**"（00 篇 §0.5 台账 S2 正式立案）。-48% 是 token 账，不是质量账：摘要丢了关键事实怎么办？改了预算比例答案会不会漂？没有度量就没有调优——调优段的每一刀都需要同一个裁判来验伤。迭代 11 立**评估基线**：评测集资产 + LLM 裁判与规则裁判 + 回归门禁三红线，从此"变好了"三个字必须带 ADMIT 报告。

---

