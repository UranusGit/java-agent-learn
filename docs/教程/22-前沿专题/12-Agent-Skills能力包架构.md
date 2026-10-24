# Agent Skills 能力包架构：渐进式披露与能力组织

> **定位**：讲 Agent Skills（技能包）范式的工程落地——把"怎么完成某类任务"的程序性知识打成**可分发的能力包**（元数据 + 指令正文 + 附属资源），Agent 平时只背一张几十 token 的能力目录，命中任务才把对应技能的正文与资源加载进上下文。重点在工程：它与工具/MCP 的语义边界、三层渐进披露的加载架构、Spring AI 主线的最小实现、description 调优这个成败关键。读者画像：已掌握工具调用与上下文工程的架构师。前置阅读：[教程 15-架构师进阶/00-上下文工程 §3]（Token 预算——渐进披露正是预算技术）、[教程 00-Agent基础与核心/03-工具调用]（工具底座）。

> **一句话定位**：工具（Function Calling）给 Agent **动作**，MCP 给动作**标准接口**，技能包给 Agent **"何时做、怎么做"的程序性知识**——三者叠加才是完整的能力栈。Anthropic 的 Agent Skills 规范（2025 推出）把这件事标准化了：技能 = 一个带 YAML frontmatter 的 `SKILL.md` 目录包。2026 年它已是跨框架的能力组织共识，Java 主线没有理由缺席。


## 1. 概念：技能包是什么、不是什么

**定义**：技能包 = 一组文件的目录，核心是 `SKILL.md`——YAML frontmatter（`name` + `description` 等元数据）+ Markdown 正文（操作指令/领域知识/流程约定），目录里可再挂**附属资源**（参考文档、模板、可执行脚本）。Agent 启动时只加载全部技能的**元数据**（每个几十 token），运行中判定某技能与当前任务相关，才加载其正文，正文引用到附属资源再读资源。

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph l1["第①层：元数据常驻（每技能 ~50 token）"]
        direction TB
        M["name + description<br/>50 个技能 ≈ 2.5K token 常驻"]
    end
    subgraph l2["第②层：正文按需加载（命中才读）"]
        direction TB
        S["SKILL.md 正文<br/>操作步骤 + 领域纪律"]
    end
    subgraph l3["第③层：资源更深按需"]
        direction TB
        R["附属资源<br/>模板 / 参考文档 / 脚本"]
    end
    T["当前任务"] -->|"语义匹配"| M
    M -->|"命中技能"| S
    S -->|"正文引用到"| R
    style M fill:#c8e6c9
    style S fill:#fff9c4
    style R fill:#bbdefb
```

**三层渐进披露的账**：50 个技能若全量注入正文，按每技能 2K token 算是 100K——多数模型窗口直接爆掉，剩下的预算也装不下任务本身。渐进披露后常驻成本只有 ~2.5K（元数据目录），正文按单次任务最多命中一两个计算——**能力数量与常驻成本解耦**，这是技能包与"把所有 SOP 塞进 System Prompt"的本质区别。

**三个"不是"**（语义边界，选型时最容易混）：

- **不是工具的替代**——工具是原子动作（`send_email`、`query_db`），技能是**组合动作的程序性知识**（"季度汇报怎么写：先拉三个数据源、图表规范如下、口径校验三步"）。技能正文里**引用**工具，不实现工具
- **不是 MCP 的替代**——MCP 解决"工具怎么标准化接入"（协议层），技能解决"知识怎么组织分发"（知识层）。技能可以放在 MCP server 里分发（资源形态），但两者维度不同
- **不是 RAG 的替代，但共享一个灵魂**——RAG 检索知识回填上下文，技能目录的语义匹配在机制上就是一次小型检索；区别在**单位**：RAG 检索知识**片段**，技能加载**完整程序包**（正文+资源+纪律是不可拆的编排单元）


## 2. 什么时候值得上技能包（选型判据）

| 信号 | 判断 |
|------|------|
| System Prompt 已经长到挤占任务预算（>5K token 的固定指令） | 该拆了——固定指令按领域拆成技能包 |
| 同一套流程知识要在**多个 Agent/多个工程**间复用 | 技能包天然可分发（目录即包） |
| 领域流程经常变化（SOP 月度迭代） | 技能改文件即上线，不动代码——**知识发布与代码发布解耦** |
| 只是几个简单工具调用，无流程性知识 | 不用——技能包是给"有流程的领域"准备的 |
| 流程知识必须强一致（金融合规审批路径） | 慎用——技能正文是模型可读的"软约束"，硬约束要落在代码与权限层（[教程 11-企业级架构主干/12-安全与权限控制]） |


## 3. Spring AI 主线最小实现

**三问先行**：① 它是干什么的——把技能目录变成 ChatClient 可用的动态能力：启动扫描建目录、请求时匹配、命中注入。② 为什么此刻需要——没有这一层，SKILL.md 只是一堆静态文件，范式落不了地。③ 为什么这么写——三层披露的**每一层都是一个独立决策点**，代码里把三层做成显式步骤而不是一次性拼接，才可观测可调优（第 5 节的调优点全部挂在层边界上）。

```java
// demo/skills/SkillRegistry.java（模式讲解代码：启动期——第①层）
package demo.skills;

import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** 技能注册表：启动扫描 skills/ 目录，只解析 frontmatter 元数据（第①层披露） */
@Component
public class SkillRegistry {

    /** 元数据轻量记录：name + description + 磁盘位置（正文懒加载） */
    public record SkillMeta(String name, String description, Path dir) {}

    private final Map<String, SkillMeta> catalog = new ConcurrentHashMap<>();

    @PostConstruct
    public void scan() throws IOException {
        // 约定：classpath:/skills/<技能名>/SKILL.md，frontmatter 只认 name/description 两键——
        // 元数据层必须便宜：解析逻辑也要最小化，别在这里做重活
        try (Stream<Path> dirs = Files.list(Path.of("src/main/resources/skills"))) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                Path skillFile = dir.resolve("SKILL.md");
                if (Files.exists(skillFile)) {
                    try {
                        String full = Files.readString(skillFile);
                        // 只解析 frontmatter（首个 --- 对之间的头部）：元数据层必须便宜——
                        // 启动期不做向量化/全文索引，目录规模在几十个，线性匹配足够
                        String head = full.substring(0, Math.min(512, full.length()));
                        String name = extractField(head, "name");
                        String desc = extractField(head, "description");
                        if (name != null && desc != null) {
                            catalog.put(name, new SkillMeta(name, desc, dir));
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("技能解析失败: " + dir, e);
                    }
                }
            });
        }
    }

    /** 目录文本：注入 System Prompt 的常驻部分（50 技能 ≈ 2.5K token） */
    public String catalogText() {
        StringBuilder sb = new StringBuilder("可用技能目录（任务相关时才要求加载对应技能正文）：\n");
        catalog.values().forEach(m ->
                sb.append("- ").append(m.name()).append("：").append(m.description()).append('\n'));
        return sb.toString();
    }

    /** 第②层：命中后加载正文 */
    public String loadBody(String name) throws IOException {
        SkillMeta meta = catalog.get(name);
        if (meta == null) {
            throw new IllegalArgumentException("未知技能: " + name);
        }
        // 跳过 frontmatter 取正文（--- 分隔的尾部）
        String full = Files.readString(meta.dir().resolve("SKILL.md"));
        int bodyStart = full.indexOf("---", full.indexOf("---") + 3);
        return bodyStart > 0 ? full.substring(bodyStart + 3).trim() : full;
    }

    private String extractField(String frontmatter, String field) {
        for (String line : frontmatter.split("\n")) {
            if (line.startsWith(field + ":")) {
                return line.substring(field.length() + 1).trim();
            }
        }
        return null;
    }
}
```

```java
// demo/skills/SkillInjectionAdvisor.java（模式讲解代码：运行期——第②层触发的两条路）
package demo.skills;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

/** 技能注入 Advisor：目录常驻 + 模型自主点单 或 系统预判，二选一 */
public class SkillInjectionAdvisor implements CallAdvisor {

    private final SkillRegistry registry;
    /** match 模式 = 系统预判（请求进来先做一次语义匹配，预注入最相关技能正文）；
     *  demand 模式 = 模型自主点单（目录常驻，配一个 load_skill 工具让模型按需取正文） */
    private final Mode mode;

    public enum Mode { MATCH, DEMAND }

    public SkillInjectionAdvisor(SkillRegistry registry, Mode mode) {
        this.registry = registry;
        this.mode = mode;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 目录（第①层）无条件常驻：augmentSystemMessage(String) 是 2.0.0 实证的官方
        // system 追加方法（Prompt 自带）——ChatClientRequest 不可变，改写链 =
        // mutate().prompt(新 Prompt).build()；注意 Builder.context 只有双参形态，
        // 它是 Advisor 间传值用的，不进模型上下文，别误当注入入口
        ChatClientRequest enriched = request.mutate()
                .prompt(request.prompt().augmentSystemMessage(registry.catalogText()))
                .build();
        // MATCH 模式的预判注入发生在进 Advisor 链之前（用一次轻量检索选技能，正文拼入）；
        // DEMAND 模式则把 load_skill 注册为工具（见下文两种模式对比）——
        // 本 Advisor 只负责"目录常驻"这一层，层与层之间保持可观测的边界
        return chain.nextCall(enriched);
    }

    @Override
    public String getName() {
        return "SkillInjectionAdvisor";
    }

    @Override
    public int getOrder() {
        // 在业务 Advisor（RAG 检索、记忆注入）之后、最终调用前——
        // 技能目录属于"能力上下文"，晚于记忆与检索的预算竞争（优先级见
        // [教程 15-架构师进阶/00-上下文工程 §8.2] 两条底线）
        return 100;
    }
}
```

**两种触发模式的选型**（这是落地的第一个架构决策）：

| | MATCH（系统预判注入） | DEMAND（模型自主点单） |
|---|---|---|
| 机制 | 请求进来用向量匹配选 top1-2 技能，正文直接拼上下文 | 目录常驻 + `load_skill(name)` 工具，模型判定相关才调用 |
| 延迟 | 一次匹配，正文必达 | 多一次模型往返（点单→正文回灌） |
| 误加载 | 匹配错了正文也进了预算（浪费） | 模型不点单就零浪费 |
| 适用 | 技能少（<20）且边界清晰 | 技能多（50+）、边界模糊、任务多样 |

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    A["任务请求进入"] --> B["第①层常驻：注入技能目录<br/>（每技能仅 name + description）"]
    B --> C{"技能规模与边界"}
    C -- "少且边界清晰" --> D["MATCH 系统预判<br/>一次匹配选 top1-2 正文"]
    C -- "多且边界模糊" --> E["DEMAND 模型自主点单<br/>注册 load_skill 工具"]
    C -- "跨多个领域" --> F["先按领域分组目录<br/>再在领域内匹配技能"]
    F --> D
    F --> E
    D --> G["正文拼入上下文<br/>（第②层）"]
    E --> H{"模型判定相关"}
    H -- "是" --> I["load_skill(name) 回灌正文<br/>（第②层）"]
    H -- "否" --> J["零加载<br/>（只付目录的常驻成本）"]
    G --> K["正文引用附属资源时<br/>再读第③层"]
    I --> K
```

读图引导：先看第①层目录无条件常驻，再从判断节点分出三条装载路——少而清晰走 MATCH（正文一次到位），多而模糊走 DEMAND（多一次模型往返但可零加载），跨域则先领域分组再落到前两者之一；DEMAND 的「否」分支正是它相对 MATCH 省下的那部分预算。

技能多到跨域时，两条路都叠一层**分层目录**（目录按领域分组，先匹配领域再匹配技能）——这正是 RAG 的层级检索思想在能力组织上的复用。

**附属资源（第③层）的加载**：技能正文里写清资源路径与读取时机，资源读取复用既有能力——文件类资源给 Agent 配一个受限的 `read_skill_resource` 工具（路径白名单锁死在技能目录内，沙箱纪律同 [教程 12-Agent安全深度/04-沙箱与隔离机制]）；模板类资源在正文里直接内联（几百 token 以内不值得二次加载）。


## 4. description：技能包成败的单一关键点

技能命中率的全部数学都在 `description` 上——它是第①层里唯一的检索信号（MATCH 模式的向量输入、DEMAND 模式里模型点单的依据）。写法判据：

1. **写"触发场景"而不是"功能清单"**——差：`处理数据导出`；好：`当用户要求导出报表/数据/明细为 Excel 或 CSV，或询问历史数据下载方式时使用`。description 要能回答"用户的哪句话该点这个技能"
2. **带上否定边界**——`不用于即时查询结果（那是 query_db 工具）；仅导出历史数据`。负例信号显著降低误命中
3. **控制在 1024 token 内但别太短**——太短（<30 token）匹配信息不足，是"技能装了永远不命中"的头号原因
4. **用真实查询调优**——拿线上真实用户问句做命中回归集（机制同 [教程 15-架构师进阶/04-高级RAG与AgenticRAG §7] 的评估闭环）：不命中 → description 缺触发词；误命中 → 缺否定边界。description 的迭代与 Prompt 同等对待（版本化，见 [教程 01-LLM基础与Prompt工程/04-Prompt模板管理]）

**常见误区**：① 把技能当第二个工具箱（把原子动作写成技能——那会退化成"用自然语言调工具"，多一层间接还丢了参数校验）；② 技能粒度切太细（一个流程拆五个技能，命中一个丢四个——技能的加载单位应该是**完整可执行的一次任务流程**）；③ 元数据层做了重活（扫描期做向量化/全文索引——启动慢且没必要，目录匹配规模在几十个，线性扫都够）；④ 正文里写死了工具名（技能应引用**能力**而非具体工具实现，工具换名正文就失效）。


## 5. 适用场景与不适用场景

**适用场景**：领域流程知识沉淀（SOP/规范/操作手册）需要被 Agent 执行；同一套流程知识多 Agent 复用；System Prompt 膨胀需要按需拆分；知识迭代频率高于代码发布频率（知识发布解耦）。

**不适用场景**：纯原子动作能力（直接写工具，[教程 00-Agent基础与核心/03-工具调用]）；需要硬约束的合规流程（技能正文是软约束，硬约束落代码与权限层）；技能数少到两个系统提示就能装下（别为范式而范式）。**判据一句话**：有"流程性知识"且"知识规模在增长"，才值得引入技能包；没有流程知识只有动作，工具加 MCP 就是完整答案。


## 6. 总结

1. **技能包 = 元数据 + 正文 + 资源的三层渐进披露包**，能力数量与常驻上下文成本解耦——这是它与"大 System Prompt"的本质区别
2. **与工具/MCP 的分工**：工具给动作，MCP 给接口标准，技能给程序性知识——叠加使用，不互相替代
3. **两条触发路**：MATCH 预判注入（技能少边界清）与 DEMAND 模型点单（技能多边界糊），跨域时叠分层目录
4. **description 是成败关键**：写触发场景、带否定边界、用真实问句回归调优
5. **硬约束不进技能**：技能正文是模型可读的软知识，合规与权限的硬边界永远落在代码层

### 合上书自测

1. 50 个技能全量注入与渐进披露的常驻成本各是多少量级？渐进披露省的是什么、没省的是什么？
2. MATCH 与 DEMAND 两种触发模式各自的浪费形态是什么？你的场景（预估 60 个技能、跨三个领域）选哪条路，为什么？
3. 技能 `description` 写"功能清单"为什么会导致"装了永远不命中"？写出你最近一个流程知识的触发场景式 description。
4. 为什么合规审批路径不能写进技能正文？软约束与硬约束的边界判据是什么？
5. 技能粒度切分的最小单位是什么？把"季度汇报"拆成"取数技能+制图技能+排版技能"三个包会出什么问题？

下一篇接 [教程 22-前沿专题/11-CodeAct与代码执行环境]——技能包给知识，CodeAct 给表达力，两者叠加是 2026 年 Agent 能力栈的完整形态。
