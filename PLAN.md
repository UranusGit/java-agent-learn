# PLAN.md — Java Agent 架构师文档执行轨道
> **⚠️ 当前活跃任务**：**「全项目步骤流整改 · 归档口径返工」**——覆盖 `docs/项目/` 下**所有 32 个项目（00-31）**（05 已封板为样板，其余 31 个「项目 05 阶段告一段落、其它项目暂不启动」）。返工口径 = CLAUDE.md 「实践项目整改规范」**统一代码形态节 + 归档终版口径**（组件级一级包 / controller+service+config+按需角色目录 / 后缀=目录双层结构 / 四层判定顺序 / 铁律九 tree 树语法带类名）。**样板** = `05-企业级Agent中台`（00/01/02/03 篇 = 归档口径步骤流样板）。新会话接续：当前无启动任务，等用户指示；恢复时读进度表取第一个待重做项目、以 05 各篇为样板执行。
>
> **历史批次记录已全部清理（2026-09-06 用户指令）**：Phase 0-22、2026-08-15~09-05 各批次档案均已删除——已完成的工作以 git log 为准，规则以 CLAUDE.md 为准，两者冲突时以 CLAUDE.md 为准。

---

## 任务总览

**用户目标：成为一名非常厉害的 Java Agent 架构师。文档体系的一切内容都为这个目标服务。**

基于 Spring Boot 4.1 + Spring AI 2.0 + WebFlux + Java 21 技术栈，构建一套企业级 Java Agent 架构师文档体系。**核心技术聚焦 Spring AI 2.0**。

### 架构师成长路径

```mermaid
graph TB
    subgraph L0["L0：地基——懂原理"]
        L0A["LLM 基础理论<br/>Transformer / Embedding / Token"]
        L0B["Java 21 / WebFlux<br/>响应式编程底座"]
    end

    subgraph L1["L1：会建造——用框架"]
        L1A["Spring AI 核心API<br/>ChatClient / Tool / Memory"]
        L1B["通信能力<br/>SSE / MCP / 结构化输出"]
    end

    subgraph L2["L2：会设计——懂模式"]
        L2A["推理模式<br/>ReAct / Plan-Execute"]
        L2B["协作模式<br/>多Agent编排 / 任务委派"]
    end

    subgraph L3["L3：会治理——架构师核心"]
        L3A["架构能力<br/>管控分离 / 微服务拆分"]
        L3B["可观测性<br/>全链路Trace / 工具审计"]
        L3C["多租户 / 成本治理<br/>隔离 / Token计量 / 预算"]
    end

    subgraph L4["L4：会运营——生产级"]
        L4A["安全合规<br/>Prompt注入 / 权限 / 持久化"]
        L4B["弹性保障<br/>容错 / 灰度 / HITL"]
        L4C["部署运维<br/>K8s / 模型路由 / 灰度"]
    end

    subgraph L5["L5：会突破——架构师进阶"]
        L5A["上下文工程<br/>五层拼接 / 压缩 / 缓存"]
        L5B["高级RAG<br/>GraphRAG / Agentic RAG"]
        L5C["工作流编排<br/>DAG / 条件分支 / 循环"]
        L5D["评估与优化<br/>反思 / 性能 / 记忆架构"]
    end

    subgraph L6["L6：会避坑——总结反思"]
        L6A["架构反模式<br/>God Agent / 无预算 / 单模型"]
    end

    L0 --> L1 --> L2 --> L3 --> L4 --> L5 --> L6

    style L0 fill:#e8f5e9
    style L1 fill:#e3f2fd
    style L2 fill:#fff9c4
    style L3 fill:#fce4ec
    style L4 fill:#fff3e0
    style L5 fill:#f3e5f5
    style L6 fill:#ffebee
```

**编写顺序对应成长路径**：L0 附录 → L1 基础教程 → L2 进阶教程 → L3 企业级架构教程 → L4 工程实践教程 → L5 架构师进阶教程 → 项目实战
**学习顺序相反**：先从项目实战入手（L1-L2 层），遇到阻塞查教程，教程不够深查附录（L0 层）


---

## 后续方向登记（2026-08-30 第五轮分析收束，用户确认：以工业产品可落地需求为准）

> 主题层缺口经五轮 grep 实证已闭合。后续增值动作三方向，全部以「能不能落地到生产」为筛选标准：

| # | 方向 | 执行口径 | 触发时机 | 状态 |
|---|------|---------|---------|------|
| F1 | **实践驱动补缺** | 用户按 README 学习路线实践项目 04/05，实践中暴露的问题（跑不通/不够细/缺验证）是下一批最真实的缺口来源，优先级高于任何静态分析 | 用户实践开始 | ⏳ 待用户 |
| F2 | **深度质量审计（针对新增批次）** | 对 2026-08-29/30 新增 12 篇 + 增补节做量化体检：字数达标率（≥3000 不含代码）、代码可编译率（抽样提取到 /tmp javac）、交叉引用密度与死链、适用/不适用齐备度；P0 项立修 | 下一批文档任务时 | ⏳ |
| F3 | **时效性锚点维护** | 定期复核：EU AI Act 高风险义务（2026-08-02 已生效——附录 12/03 已标注，需持续跟踪执法细则）、MCP 规范版本演进、Spring AI/Boot 补丁版本 API 基线重跑（javap §20-25 结论随版本升级需复核）、国内 AIGC 标识执法案例 | 季度性 / 用户要求 | ⏳ |
| F4 | P3 候选（低优先，不主动做） | 评测集自动扩增/合成评测数据（附录 11 下钻）、教程层混沌工程（项目 05/12/14 已有载体）、WebRTC（语音篇演进位） | 用户实践中真需要 | ⏳ |


---

# ★ 全项目步骤流整改（2026-09-05 立项，长期任务——支持跨会话断点续做）

> **任务**：把 `docs/项目/` 下**全部 32 个项目（00-31）**的实践文档，按项目 05 的**终态样板（含归档终版口径 + tree 树语法）**整改为「步骤流」形态。**注意：00-04 也在待重做范围（非仅 06-31），任何非 05 项目后续都要按此口径重做**；当前「项目 05 阶段告一段落、其它项目暂不启动」，恢复时以 05（尤其 02/03 篇）为样板、从进度表第一个待做项接续。
> **规范出处**：CLAUDE.md「实践项目整改规范」（统一形态/三问/铁律五·六·六之一·七 **+ 统一代码形态节的双层结构/四层判定/语义主域/tree 语法**）——本表不重复规范条文，整改前必读。
> **样板**：`docs/项目/05-企业级Agent中台/`（00 篇 §3.1 学习态映射 + §8 铁律与时间表；01 篇 = 步骤流样板）。

## 续做协议（新会话冷启动照此执行，不依赖对话历史）

1. **读本表进度表**，找第一个状态非 ✅ 的项目 → 即为续做入口
2. 读该项目的 `00 篇`（全书架构）+ **归档口径样板** = 05 项目 `00 篇 §3.1`（功能目录终版口径）+ `01 篇`（步骤流样板）+ **`02/03 篇`（角色目录集如何随演进篇新增 auth/store/route 等 + tree 树语法样例）**，再读本项目当前待改篇
3. 逐篇整改，**每完成一篇立即 git 提交**，message 前缀：`项目XX步骤流：<篇名>`
4. 每完成一个项目：更新本表该项目行（状态/已完成篇数/续做入口指向下一未完成篇）+ 单独 commit `PLAN.md：项目XX进度更新`
5. **篇级完成判据**（**五项全过才算完**——2026-09-13 增补第 ⑤ 项）：① 正文为步骤流，每步 ≤50 行代码且类只在被用步骤出现（零提前）；② 每步有 ✅ 立即验证（完整 curl + 预期输出原文 + 失败排查），验证只走 curl/日志/actuator 三出口，**单测/ArchUnit 验证 0 残留**；③ 该项目 00 篇有代码引入时间表（若 00 篇未整改，先改 00）；④ `python3 scripts/check-mermaid-audit.py --dir docs/项目/<项目目录>` 0 发现；⑤ `python3 scripts/check-md-structure.py --dir docs/项目/<项目目录>` 0 发现——含四判据 + **java 代码块注释密度 ≥ 25%**（CLAUDE.md「代码注释充实铁律 5.1」：学习文档的注释一定不能少，这是**待回补的存量欠账**）
6. 大项目（14+ 篇）可拆多会话：以"篇"为最小完成单元，提交粒度宁细勿粗

## 进度表（状态释读 + 范围：全 32 项目 00-31 均待按**归档口径**返工；当前无进行中批次；最近完成 = 项目 04「核心逻辑开步校准」（2026-09-28，见下方批次卡））

### 批次卡（已完成）：项目 04「特性驱动排序整改」（2026-09-28 启动，2026-09-28 收官）

**背景**：用户 2026-09-28 立新规「铁律六之二·特性驱动排序」（已入 CLAUDE.md：步骤间排序与步内呈现按"入口点→调用链→缺什么建什么"组织，判据=读者照抄能看见真人节奏；配「大批量整改方法论」临时文档替换制与「条文编写与自主补充纪律」），并指令"根据新规则整改项目 04"。首发样板 = `02-会话模型记忆与落库观测.md`（组件分层铺法最典型）。

**口径（全批次铁规）**：
1. **先分析再动手**：逐篇先做特性分析（入口点/调用链/基础件被推环节），按可独立验证场景切步；分析结论写入该篇变更史。
2. **技术层零回退**：代码块/★标注/curl/预期输出/ADR/四问逐字保留，只动步骤切分/步内顺序/引导文字/步骤号引用；**契约一次建满豁免**（01 篇契约域按用户实码裁定一次给全，不拆散）。
3. **大批量重排走临时文档替换制**：完整新版写临时文档 → 核对 → 替换 → 结构自检 + mermaid 自检 0 发现 → 命令行数量与 HEAD 逐项核对零丢失。
4. **跨篇步骤号引用逐一同步**：00 篇 §8.2 时间表、05 篇代码树注释、09 篇验证锚点、WRITING-STYLE.md 反例引用等，grep `02·步|03·步|04·步` 全量清点后随新步号改写。
5. 行文生动化成果（开场故事/考考它/一问自查/篇末三件套）随步骤重排**原样保留**，只随新步骤位置挪移。

| 篇 | 状态 |
|---|---|
| 02-会话模型记忆与落库观测（**首发样板**：组件分层 8 步 → 特性场景步） | ✅（4 场景 12 步，临时文档替换制，跨篇 36 处步号引用同步） |
| 03-工具可视化与审批落库（步骤 1-2 地基铺法并入挂起/裁决场景） | ✅（核验：顺序已合格，补场景分析表+标题归属+场景自查） |
| 04-断线恢复配额与预取（步骤 2 用量计量半组件铺法重排） | ✅（核验：顺序已合格——每步单特性闭合段，补三场景分析表+标题归属） |
| 01-最小Demo与流式链路（评估：绿地骨架 + 契约一次建满豁免，预计维持） | ✅（核验：绿地首迭代豁免，判断落痕见该篇变更史） |
| 06/07/08（评估：已特性驱动或步骤极少，预计维持） | ✅（核验：各步均为单特性闭合段——06 造数端点、07 追赶/幂等各自入口顺链、08 限流分支；无跨特性组件铺法，零改动） |
| 收官：跨篇引用终验（grep 死步号清零）+ PLAN 收官注记 | ✅（死步号 0 残留；新号抽查 00/05/11 共 14 处在位） |

**★ 批次收官（2026-09-28）**：项目 04 特性驱动排序整改完成。**唯一结构性重排 = 02 篇**（组件分层 8 步 → 4 特性场景 12 步：会话留存 4 步 / 记忆+半截 5 步 / 工具双写 2 步 / 观测 1 步；共用基建按"跟第一个需要它的特性走"拆分：落库三件随场景一、mapstruct 随 Conv、观测两件随场景四），走临时文档替换制，双自检 0 发现，curl 真命令 19 条零丢失，跨篇步号引用 36 处同步（00 时间表/05 代码树/11 默写手册/01 注释/WRITING-STYLE 反例）。03/04/01/06/07/08 经逐场景分析**顺序已合格**，仅补场景分析表与归属标注（结论落各篇变更史）。新规则已入 CLAUDE.md（铁律六之二 + 大批量整改方法论 + 条文编写与自主补充纪律）；02 篇为后续项目重排基准。**教训沉淀**：改验证区的 Edit 的 old_string 绝不含 bash 行（本批次七次失误后修复，全部经数量核对归零）。

### 批次卡（已完成）：项目 04「核心逻辑开步校准」（2026-09-28 启动即收官）

**背景**：用户复核 02 篇首发样板后指出：场景一开步仍是"依赖+建表"基建（"上来就先做无关紧要的代码，读者不知道要干什么"），要求补通用判据——**核心逻辑开步**（接口先 controller 后 service/mapper/entity，其余入口形态按触发器顺链具体分析），并要求规则保持通用性可移植性。

**改动**：① CLAUDE.md 铁律六之二增补「核心逻辑开步」段（入口形态无关：REST 显式示例 + 事件/消息/定时/CLI 同理顺链 + 基建块禁作场景开篇步 + 骨架先行闭环手法 + 中段基建步"前有缺口声明、后有闭环收益"豁免）；② 02 篇二次重排（python 行号提取脚本，代码块逐字搬运零回退）：场景一改为 1 入口骨架→2 持久件→3 柜与翻译→4 落库闭环，场景二改为 5 出口骨架→6 底单柜→7 服务台转正→8 读侧→9 写侧（原样）；步号 12 个全部保持；新增两个骨架版 service（SessionService/HistoryService），步 4/7 落库版整类替换补 ★ 22 处（相对骨架基线）；curl 17 条（+2）、psql 8 条（+2）逐项核对；③ 跨篇步号引用 20 处随新步主题同步（00 时间表 6 + 05 代码树 6 + 11 默写手册 8）。双自检 0 发现。**技巧沉淀**：结构性重排用"python 按行号提取原块+新写引导文字"拼装临时文档，比整篇重写更能保零回退；annotate 函数对"同一行内容多次出现"按出现序号匹配插入（首版 break 提前导致 2 处 ★ 丢失，数量核对兜住）。

### 批次卡（已完成）：项目 04「行文生动化改版」（2026-09-27 启动，2026-09-27 收官）

**背景**：B 路线实码对齐批次收官后，用户裁定行文层改版（2026-09-27）：① "叙述和行文逻辑太过冰冷，初学者很难学会——要先讲明白到底是做什么的，然后循序渐进展开细节，行文中增加有意思的例子、类比"；② 追加痛点"看着看着就不想看了，后面草草结束，精力集中不了很长时间"——要求搜索论文找解决方案一起改；③ 追加"语言也要幽默风趣一点，兼容知识的严谨性"（→ S19 幽默律）；④ 追加"题材不限于生活场景——盗墓、科幻、悬疑、寓言、童话、古装等都可，其他自行补充"（→ S20 题材化叙事律 + §6.3 叙事题材库，含西游记/金庸武侠/三国/水浒等文学名著系）、"题材可重复但例子桥段必须全新"（→ S20-③ + §6.3 已用桥段台账）与"mermaid 图不能少，横版简洁大气详细、业务流程优先、均匀分布"（→ S21 横版图律）。已确认决策：**重档·场景故事**（每篇场景故事开场贯穿、概念拟人化=真实组件一一映射，接受篇幅 +30%）/ **项目 04 完整样板轮**（教程与其他项目后续再议）/ 模板沉淀仓库根 `WRITING-STYLE.md`。论文调研（Mayer 认知负荷与分段/信号原则、Harp & Mayer 1998 诱惑性细节效应、Roediger & Karpicke 2006 测试效应、Gloria Mark 注意力衰减）已全部转化为条文。

**口径（全批次铁规）**：
1. **叙述层改版、技术层零回退**：代码块/★标注/curl/预期输出/文件路径标注/量化验收/ADR 卡/四问内容全部原样（零回退基线 = git HEAD 版本）。
2. 规范唯一来源 = 仓库根 `WRITING-STYLE.md`（§0 红线 / §1 篇型结构模板 / §2 条文 S01-S21 / §3 十步操作序列 / §4 自检 16 项 / §5 类比登记表 / §6 素材库与叙事题材库）；与 CLAUDE.md 冲突时 CLAUDE.md 优先。**既有篇锚点冻结规律（01 样板沉淀）**：章节号被跨篇引用时（01 §3 被 00 引用、01 §5 被 09 引用），原 §1-§N 编号冻结不动，开场故事以**无编号章**插在定位块之后；步骤号（01·步N）永不改。**桥段不重复（S20-③，2026-09-27 用户补充）**：题材宇宙可贯穿、每篇桥段必须全新——落笔前查 §6.3 已用桥段台账，交付前回填。
3. 每篇按 §3 十步操作；交付 = 三件套（md-structure + mermaid）0 发现 + §4 风格自检 14 项 + §5 登记表回填；提交前缀 `项目04行文改版：`。
4. **豁免**：11-全景默写手册不动（工具书零撒糖区，仅术语律）；ADR 卡/验收表不撒糖。
5. **门槛**：批次 1 的 01 篇（首发样板）完成后**停下交用户过目**，用户确认后才继续 00/03 与批次 2。

| 批次 | 篇 | 状态 |
|---|---|---|
| 0 立规矩 | WRITING-STYLE.md 新建 + CLAUDE.md 行文规范条目 + 本批次卡 | ✅ |
| 1 样板 | 01-最小Demo与流式链路（首发样板 → 用户已放行整改） | ✅ 463079e |
| 1 样板 | 00-需求分析与生产态架构（需求篇样板，含黑话表） | ✅ 9580be9 |
| 1 样板 | 03-工具可视化与审批落库（校准篇） | ✅（本提交） |
| 2 铺开 | 02-会话模型记忆与落库观测 | ✅ f0c9ee7 |
| 2 铺开 | 04-断线恢复配额与预取 | ✅ 4b0298e |
| 2 铺开 | 05-核心代码讲解（复盘型：每卡加"换一种写法会怎样"反事实段） | ✅ f18ff22 |
| 2 铺开 | 09-ADR架构决策记录（篇首决策地图叙事，卡片零撒糖） | ✅ 005e3df |
| 2 铺开 | 10-工业前沿与演进方向 | ✅ 9227b9d |
| 2 铺开 | 06-性能基线与造数 | ✅ 78670dd |
| 2 铺开 | 07-多端同步与离线幂等 | ✅ 80792bc |
| 2 铺开 | 08-可访问性国际化与前端统一生成 | ✅ b316f54 |
| 2 铺开 | 注释密度欠账回补（前批次记录的 7 篇/34 块，随各篇改版顺带核） | ✅（本批次只动叙述层，代码注释未触碰——零回退基线内不回补，欠账仍归原步骤流批次） |
| — | 11-全景默写手册 | 豁免不动 |
| 收官 | PLAN.md 批次收官注记 + 用户抽读验收 | ✅（2026-09-27 收官，见下注） |
| **后续批次（用户 2026-09-27 指令）** | **项目 05「企业级Agent中台」行文改版**（项目 04 收官后启动；按 WRITING-STYLE.md 移植三步曲先登记：§5 B 区项目 05 概念类比分区 + §6.3 主线题材行，再逐篇改版） | ⬜ |

**★ 批次收官（2026-09-27）**：项目 04 全 12 篇行文改版完成（11 篇改版 + 11-默写手册豁免），共 17 个提交（模板 4 + 样板 3 + 铺开 10 含 PLAN 更新），每篇三件套自检 0 发现 + 命令行数量与 HEAD 逐项核对零丢失。**风格要素全项目落地**：11 篇各带餐厅宇宙新桥段开场（01 点单/02 档案柜/03 经理签字/04 回看按钮水表/06 模拟客流/07 扫码枪特辑/08 全世界点菜；05/09/10 复盘台账地图篇轻改）+ 4 张自证表级"本节核对"全清零（转节末一问自查与篇末合上书自测）+ 考考它场景句全覆盖 + 篇末金句/自测/钩子三件套 + 图表横版业务化与均匀分布。**模板沉淀**：仓库根 WRITING-STYLE.md（条文 S01-S21 + 16 项自检 + 类比登记 A/B 分区 + 叙事题材库 + 桥段台账），CLAUDE.md 已挂路由。**遗留**：① 注释密度欠账（7 篇/34 块）未回补——本批次技术层零回退，欠账仍归原步骤流批次；② 05 项目行文改版为下一批次（移植三步曲先行）。

### 批次卡（已完成）：项目 04「B 路线实码对齐重构」（2026-09-27 启动，2026-09-27 收官）

**背景**：用户盘上 demo04 已完成事件契约整改并评审通过（`mvn clean compile` 0 错误 + 契约 round-trip 6/6 PASS）。用户实码落定**方案②变体契约**（与 2026-09-16 文档 v2 的结构化事件流口径不同代），并裁定 **B 路线**（保持 role+chunk 形态演进，不向文档结构化帧对齐）+ **HITL 用 TimeTools 替身先走流程**（OrderTools 后补）。用户指令（2026-09-27）："根据我的代码实现，还有我的分析重新修改项目04的文档"。前一批次「生产态基线全面重构」的 12 篇 ✅ 状态只代表 v2 口径完稿，不代表实码对齐。

**口径裁定清单（全部经对话确认，写文档照此执行）**：
1. **契约形态（实码事实源）**：`dto/` 包 `AgentEvent` 空接口（无 sealed、无 @JsonTypeInfo/@JsonSubTypes）+ 6 record（UserAgentEvent/AssistantAgentEvent/StopAgentEvent/ErrorAgentEvent/ToolCallAgentEvent/ToolAgentEvent）各带 `toMessage()`；**判别器外置**——DB `role` 列 + Redis Stream `role` 字段做单态反序列化/信封分发，chunk JSON 不带 type；线格式 = `StreamEvent(content, type)` 信封（content=纯文本或契约 JSON 串，type=role 字符串）；无 id/ts/roundId（B 路线：04/07 动手时补 SSE id 行，坐标=Redis Stream entry id）。03 篇扩员 `ApprovalRequestEvent(approvalId, action, riskLevel, reason)`（不喂模型，无 toMessage）。
2. **契约纪律改写**：废止 v2"sealed+10 record 一次建满+注解自动 type"口径；新口径 = 空接口 + record 被用到才建 + 判别器外置；`getMessages` 六角色白名单 filter + 枚举 switch 单态反序列化 → toMessage（approval/event 白名单挡掉）。
3. **存储**：学习态直接 **PostgreSQL**（localhost:5432/demo currentSchema=demo04，H2 移除）；表 `history`/`session`（用户已建，无 demo04_ 前缀、schema 隔离）+ `approval`（03 新建 9 列：id/session_id/run_id/action/args/status/comment/create_time/resolve_time）。
4. **Redis 形态（实码）**：`utils/RedisUtils`（ReactiveStringRedisTemplate + StreamReceiver）；key 无 demo04: 前缀（`chunk:%s:%s` / `runner:%s:%s`（本地 Map 键非 Redis key）/ `semaphore:control:stop`（Pub/Sub）/ END=`##END##`）；write(role,chunk 双字段)/writeEnd(END 帧+10min TTL)/subscribe(fromStart+takeUntil END+filter+timeout 30s+doOnComplete 删 key)/stopRunner Pub/Sub/@PostConstruct 监听 + @PreDestroy 收尾。v2 的 `demo04:chat:*`/`demo04:control:*` key 空间表与 `store/SessionStreamStore` 废止（实码无此类）。
5. **工具与 HITL（B 路线，03 篇全重写）**：学习态只用 `TimeTools`（@Component）；ChatConfig 摘 defaultTools+ToolCallingAdvisor（模型管道纯对话；ToolCallingHistoryManager 装饰器 bean 闲置不删、生产态升级回归）；演示规则关键词分线（含"退款"→挂起 / 含"时间"→低危直通 runToolAndContinue）；审批三段式：**挂起**=落台账 pending + 发挂起帧(role=approval) + 状态 awaiting_approval + writeEnd 流终止（不启动生成流）/ **裁决**=POST /demo04/chat/approval 盖章 → @ResponseStatus 202 + ResumeResp(status, resumeEndpoint)/ **恢复**=GET /demo04/chat/resume CAS markResumed（updateByQuery where status in approved,rejected）→ 新 runId 新流 → executeAction 映射缝（action=refund_order 占位、getCurrentTime 替身、Mono.fromCallable+boundedElastic）→ tool_call/tool 成对双写 → continueChat（.messages 带 getMessages 历史重建、不带 .user）续写；状态机 pending→approved/rejected→resumed(+expired 惰性 30min)；GONE 统一文案（Result.error 410 需把 Result.error 改 public / 恢复流内 error 帧）。
6. **会话/历史现状（02 篇对齐）**：SessionService 全量列表+status+rename（游标分页+DELETE 为后续迭代保留教学）；HistoryService 全量 histories+addHistory（TODO 缓存=用户自留）；HistoryController 缺前导 `/`、ObservationConfig 的 ChatClient handler 缺 @Bean、ChatService default 与注释矛盾、SessionController System.out.println、createSession 死 runId/初始 running —— 均列 02 篇「盘上对齐清单」。
7. **观测**：tracing 依赖 / 日志 pattern traceId / management 暴露 = 02 篇增量教学（现状未接）。
8. **04/06/07/08 篇**：功能教学保留（重放/配额/预取/造数/幂等/追赶/RATE_LIMITED），按 B 路线形态重述；断线重放坐标 = SSE id 行（届时补）。**MyBatis-Flex 实证补充（javap 1.11.8）**：`BaseMapper.updateByQuery(T,QueryWrapper)`/`QueryWrapper.and(QueryCondition)` 存在；**`QueryConditionBuilder.in(Object...)` 为可变参数**——CAS 写法 `.in("approved", "rejected")`，禁 `.in(List.of(...))`（编译不过）。

**范围与口径**：改写篇序 **00 → 03 → 01 → 02 → 04 → 06 → 07 → 08 → 05 → 09 → 11 → 10 → PLAN.md 收官**（03 优先：用户正按 B 路线细案手写 HITL）；每篇 git commit（`项目04步骤流：`前缀）；三件套自检（md-structure/mermaid/死链）每篇全绿；各篇锚点编号（§6.5/§6.2.1/§8.2 等）保持不变、内容按新口径改写；09 篇补 ADR（B 路线契约 / 演示规则接管工具触发 / 挂起=结束流+落台账）。

| 篇 | 状态 |
|----|------|
| 00-需求分析与生产态架构（B 路线实码口径全量改写） | ✅ 87faaec |
| 03-工具可视化与审批落库（B 路线 HITL 全重写） | ✅ 92e85f1（含实证修正：in 可变参数/ResponseEntity 202+410） |
| 01-最小Demo与流式链路（契约 dto 形态 + 信封流对齐） | ✅ 473e434（含 00 篇 SessionStatus 时间表联动修正） |
| 02-会话模型记忆与落库观测（PG/实码对齐 + 盘上对齐清单） | ✅ 97b8090（含观测三小修进步骤8/盘上对齐清单6条） |
| 04-断线恢复配额与预取（SSE id 行重放坐标 B 路线化） | ✅ b42f2ac（含 03 GONE 帧回填/00 预取口径三处联动） |
| 06-性能基线与造数（形态核对） | ✅ 7510657（flex onInsertValue 实证→原生@Insert 批量特权） |
| 07-多端同步与离线幂等（幂等回放=该轮坐标 B 路线化） | ✅ a0d260c（三件套全绿：跳号消除） |
| 08-可访问性国际化与前端统一生成（提示词按新契约改） | ✅ 4064002（ErrorNoticeEvent 分离/提示词按信封契约重写） |
| 05-核心代码讲解（按实码重写） | ✅ 97f6c2a（代码地图实码树/易错八处/v2 残留搜索清单） |
| 09-ADR架构决策记录（补 B 路线 ADR） | ✅ f4603f5（台账 20 条：16 Accepted+4 废止式；04-04/05/12~18 空缺保留） |
| 11-全景默写手册（终态全码按实码重生成） | ✅ 80188af（逐文件终态全码/ChatService 终态合并/12 条 curl/错位表 10 条/白板十问） |
| 10-工业前沿与演进方向（联动核对，预计小改） | ✅ 3d57c3d（8 处引用漂移定点修正） |

**★ 批次收官（2026-09-27）**：12 篇全量改写完成，每篇 git 提交、三件套自检（md-structure 0 发现 + mermaid 0 发现）全绿。项目 04 文档体系至此与盘上 demo04 实码（B 路线）完全对齐。**遗留事项**：① 文档与实码的少数有意分歧已写进 02 篇「盘上对齐清单」（6 条：chat.timeout 无效属性/SessionController println/createSession 初始 running/HistoryController 前导斜杠/CHANNEL_KEY/ObservationConfig @Bean——用户手抄时逐条对齐）；② 死链检查未单跑（本次全量引用改写均来自批次内已存在篇目，跨项目教程锚点未动）。

### 批次卡（已完成）：项目 04「生产态基线全面重构」（2026-09-16 启动，用户指令）

**背景**：项目 04 于 2026-09-13/14 完成归档口径返工 + 习惯重生成 + 架构复审（F1-F5）。用户（2026-09-16）提出四项技术升级想法并裁定**全面重构**：① **Redis 做管控分离**；② **预取/预消费链路**（用户原话"冷链提前消费"，经确认=预取/预消费）；③ **Micrometer Observation/OTel 可观测**；④ **PG/H2 + MyBatis-Flex 结构化数据**。明确"想法由 Claude 自行完善设计"。

**设计定稿（Claude 完善后口径）**：
1. **Redis 管控分离**：单工程内以 **key 空间分离 + 服务无状态**表达——控制面 `demo04:control:*`（会话索引/配额 INCR/审批挂起 TTL），数据面 `demo04:chat:*`（事件流）；断线重放源由内存 `SessionBufferStore` → **Redis Stream**（`ReactiveStreamOperations.add(key, Map)` → `Mono<RecordId>`，Stream ID 天然单调游标，javap 实证 spring-data-redis 4.1.0）；架构讲解控制面/数据面分离，真正多进程拆分保留生产态升级小节并指向项目 05（避免与 05 的组件级拆分主题重复）。依赖 `spring-boot-starter-data-redis-reactive:4.1.0`（本地实证 ✓），04 篇引入。
2. **PG/H2 + MyBatis-Flex**：学习态 **H2 文件模式**（零安装；com.h2database:h2 本机未下载，文档标注「首次 mvn 联网拉取」）；PG `org.postgresql:postgresql:42.7.11`（本地实证 ✓）走各篇「生产态升级」小节；`com.mybatis-flex:mybatis-flex-spring-boot4-starter:1.11.8`（本地实证 ✓ 含 sources；javap 实证 `BaseMapper.insert/deleteById/updateByQuery/selectOneByQuery`、`@Table(value,camelToUnderline)`、`@Id(keyType=KeyType.Auto)`、`QueryWrapper.create().select/where/orderBy/limit`、`Page.of`、自动装配类 `com.mybatisflex.spring.boot.v4.MybatisFlexAutoConfiguration`，@Mapper 自动扫描）。**WebFlux 铁律重点**：MyBatis-Flex 是同步 JDBC，DAO 调用一律 `.subscribeOn(Schedulers.boundedElastic())`。表：`demo04_session`/`demo04_message`（02）、`demo04_approval`（03）、`demo04_usage`（04）；新增目录 `entity/`（@Table 实体）+ `mapper/`（BaseMapper）。02 篇引入。
3. **预取/预消费**：新增 `service/PrefetchService`（04 篇）——① 启动预热（Redis 连接 + 热会话上下文）；② 会话切换历史预取；③ 对话前预消费（记忆窗口预组装 + 工具结果缓存先查）；④ 首 token 延迟掩盖（RoundStart 提前发 + prompt 预构建）。工具结果缓存雏形 03 篇先落（OrderTools 结果 Redis 缓存 TTL 60s——**改为 03 只落内存 Map 缓存雏形、04 篇随 Redis 引入迁 Redis**，守零提前）。
4. **Observation/OTel**：`org.springframework.boot:spring-boot-micrometer-tracing-opentelemetry:4.1.0`（本地实证 ✓）+ `spring-boot-starter-actuator`（本机未下载，标注）；ChatClient 原生 observation（配置键基准 `spring.ai.chat.observations.log-prompt|log-completion|include-error-logging`）；自定义 Observation：预取命中率/重放帧数/审批等待时长；生产态 OTel Collector（标注需部署）。02 篇接入。
5. **依赖节奏（守铁律五）**：01 只含 webflux+AI+lombok；02 +flex+h2+observation 三件；04 +redis-reactive。**工程骨架 pom 分迭代增量展示**（推翻旧 00 §6.1"一次给全 pom"——00 篇 pom 段改为分迭代依赖清单表）。

**范围与口径**：全 11 篇重写（含 11-全景默写手册终态全码重生成）；既有 F1-F5 修订 baked-in；用户盘上 demo04 代码（25 行最小实现）保持不动（文档先行，用户按新篇重写）；每篇 git commit（`项目04步骤流：`前缀）；三件套自检（md-structure/mermaid/死链）每篇全绿。**序：00 → 01 → 02 → 03 → 04 → 05 → 06 → 07 → 08 → 09 → 10 → 11 → PLAN.md 收官更新**。

| 篇 | 状态 |
|----|------|
| 00-需求分析与生产态架构（新主线：生产态基线） | ✅ |
| 01-最小Demo与流式链路 | ✅ |
| 02-会话模型记忆与落库观测（+Flex/H2/Observation） | ✅ |
| 03-工具可视化与审批落库（+审批落库/结果缓存） | ✅ |
| 04-断线恢复配额与预取（+Redis Stream/配额/Prefetch） | ✅ |
| 05-核心代码讲解 | ✅ |
| 06-性能基线与造数 | ✅ |
| 07-多端同步与离线幂等 | ✅ |
| 08-可访问性国际化与前端统一生成 | ✅ |
| 09-ADR架构决策记录 | ✅ |
| 10-工业前沿与演进方向 | ✅ |
| 11-全景默写手册 | ✅ |

> **批次收官（2026-09-16）**：全 12 篇重写/对齐完成并逐篇提交；**篇名同步整改**（00-需求分析与生产态架构 / 01-最小Demo与流式链路 / 02-会话模型记忆与落库观测 / 03-工具可视化与审批落库 / 04-断线恢复配额与预取 / 06-性能基线与造数 / 07-多端同步与离线幂等 / 08-可访问性国际化与前端统一生成；05/09/10/11 保持），内部互链 0 死链；ADR 编号体系重建为 04-01~04-23（唯一 Superseded 链 04-11→04-17）。三件套全绿。**待办移交**：① 用户按新篇重写盘上 demo04 代码（现 25 行最小实现）；② F1-F5 复审待办已 baked-in 本批次（07 篇 F1 精确回放、03 篇 F2/F4/F5），PLAN.md 旧「架构复审批批」待同步条目视为关闭。



> ⚠️ **00-04 的范围释读（重要）**：00-04 的 ✅ 标注记录的是**早期"终版规则/三层 controller-service-config 口径"全量落地**，**不代表已合 2026-09-06 归档口径**（双层结构/角色聚合目录如 auth/store/route 等 + tree 树语法）。**00-04 五出（11/10/11/10/11 篇）后续仍需按归档口径重做**，只在接到启动指令后开工；06-31 同理。05 已封板、为新口径样板。

| 项目 | 篇数 | 状态 | 已完成 | 续做入口 |
|------|------|------|--------|---------|
| 05-企业级Agent中台 | 15 | ✅ 完成（新包结构返工全量落地，2026-09-06） | 00-14 共 15 篇按「组件级一级包+功能目录平铺」返工完成：platform/gateway/controlplane/toolhub/ops/open 全平铺、Da/Cs/Km/Hr 前缀类平铺、ToolRegistryService 改名、ChatClient Bean 形态、跨篇基线链归一（10 篇曾误定位 07 基线，打回重定位 08 终态 d736734）、★ 改动点行内标注全批次收官（2026-09-06，commit e90a8ad；口径=每篇「★ 本步新增/修改」**代码标注行数**，basis 见 CLAUDE.md 铁律八「★ 三态判据」。终态实数：00:0/01:10/02:36/03:52/04:77/05:14/06:11/07:34/08:39/10:42/11:19/12:13，09/13/14 无代码替换块计 0）；本批=02 原只 6 处漏标的重审计（漏两类：方法体内语义改行、既有类上增量新方法整段）+ 03-12 全篇同类漏标扫修，**「★ 三态判据」已入 CLAUDE.md 铁律八**，三态样板在 02(`unauthorized`整新增/既有类)/04(体改行逐★)/绿地类)；本子任务**收官**，无遗留待办 | 其余 31 项目(00-04、06-31)返工起步时，阅读顺序须含 CLAUDE.md 铁律八「★ 三态判据」 |
| 00-智能客服系统 | 11 | ✅ 完成（终版规则全量落地） | 11 篇全改：demo.demo00 统一形态/步骤流/接口验证/内存先行/记忆挂载铁律修正（mermaid 0 发现 + grep 清零） | — |
| 01-智能文档助手 | 10 | ✅ 完成（终版规则全量落地） | 10 篇全改：demo.demo01 统一形态/步骤流/QaService 显式三步编排/接口验证（mermaid 0 发现 + grep 清零） | — |
| 02-多Agent协作平台 | 11 | ✅ 完成（终版规则全量落地） | 00-10 共 11 篇完成（08 篇半成品补全至 7 步+群体反思/回归闸门/拓扑实验+ADR 002-19；09 篇 ADR 总账 21 条对齐；10 篇口径锁定；mermaid 0 发现 + grep 清零） | — |
| 03-MCP工具网关 | 10 | ✅ 完成（终版规则全量落地） | 10 篇全改：demo.demo03/学习态起步 pom/教学替身授权服务/Map 透传 inputSchema（commit c8f8e6a） | — |
| 04-React-Agent控制台 | 11 | ✅ 完成（归档口径返工 2026-09-13 + **生产态基线全面重构 2026-09-16**：Redis 管控分离/预取预消费/Observation/MyBatis-Flex+H2，12 篇全量重写并改名，见活跃批次卡收官注记） | 00-10 共 11 篇完成（归档口径返工：00 篇新增 §6.2.1 后端包结构终态树+铁律1改双层落位+§8.2 时间表步级细分；落位裁定两条——`tool/`→`tools/`（*Tools 固定后缀）、`SessionBuffer`→`store/SessionBufferStore`（四层判定④改名挂靠，全链 11 篇同步含 05 终态树/09 ADR）；01-08 ★ 三态标注全量补齐（00:0 绿地豁免/01:5/02:71/03:56/04:51/05:0/06:23/07:15/08:5，合计 226 处）；结构总览树层级注释、ChatService 01→08 基线链逐篇对齐；mermaid 0 发现 + 旧名引用 grep 清零。收官回填 commit bc369cf）；**2026-09-13 追加方案 B 裁定**：前端改为构建产物直出 `resources/static/demo04/` 由 Boot 单进程同源托管（vite base+outDir / yaml file:static-locations / HashRouter / 04 篇步骤 7 改 Boot 静态托管冒烟、Nginx 降生产态升级；commits c210ce9、4e63439），5173/代理/npm run dev 引用全清零；**同日追加前端分工裁定（终版口径）**：用户只手写后端、前端在 08 篇收官**统一生成一次**（CLAUDE.md「前端分工铁律」）——01-07/09/10 **零前端内容**（前端架构节/验收表/代码块/ADR 卡全部清除或废止式一行带过；vite.config 与 events.ts 亦删），08 篇保留唯一一份**前端统一生成提示词**（合并 v1-v7：工程形态/契约/七层功能要求/总验收九条，复制即用）；配套「后端即时反馈铁律」：每步 curl 完整命令+预期输出原文；**追加「文档结构完整性自检铁律」+ `scripts/check-md-structure.py`**（2026-09-13 项目 04 实伤：批量删段留下孤立围栏把标题/引用吞进代码块，肉眼难察）——自查项升级为三件套：md-structure + mermaid-audit + 死链，全 0 发现才交付；**2026-09-13 再追加「代码注释充实铁律」（CLAUDE.md 5.1）**：学习文档的注释一定不能少——java 代码块注释行占比 ≥ 25%，只写"为什么"不写"是什么"；结构脚本新增第 ⑤ 判据后实测**7 篇 / 34 个 java 块不达标**（全项目纯代码 1036 行 / 注释 106 行 = 9.3%，其中 02·SessionService 6%、03·事件契约 0%、04·QuotaService 0%），**列为项目 04 的存量欠账待回补**）

**2026-09-13 晚间「用户编程习惯重生成」批次（commits 4dc6ebb→5a215f9，共 7 个提交）**：用户按文档手写后 demo04 盘上代码与文档口径出现系统性偏差，经用户三项裁定后全 11 篇重生成——① **契约一次建满**（01·步2 建 11 文件=接口+10 record，审批 2 个 03·步4 扩员为全项目唯一扩员；ADR 04-01 记第三轮修订：一次写全→增量长出→一次建满，推翻同日早间"契约不许提前铺满"裁定）；② **Thought 修名**（盘上 Though* 为拼写笔误，文档+type 字符串统一 thought_start 等，改名步骤入 03 篇「盘上对齐清单」）；③ **演示规则口径保持**（ChatConfig 摘除 defaultTools——挂管道会让模型在管道内直接执行 refund_order 绕过 HITL 挂起流，教学语义失真；ToolCallingManager 装饰器留生产态升级）。全链习惯化：ChatConfig 统一装配 ChatClient Bean（取代 MemoryConfig+Builder 注入）、ChatService 注入 client、private record 请求体内嵌、event.* 通配 import、UUID createId、wrap() 统一包帧、String.valueOf(e.getMessage())、02 篇文件改名「会话模型与记忆」（原名"流式对话界面"为前端清洗遗留错位）；03 篇步骤 2「ChatService 事件编排」★ 标注基线直接锚定用户盘上代码，篇首附 7 项盘上对齐清单（Thought 改名/deno04 路由/nextCurse/createAt/HashMap→ConcurrentHashMap/list() 空实现/println）。注释欠账同步清零：全 11 篇 java 块密度补足 25%（40+ 处补"为什么"注释）；**脚本⑤判据对齐 CLAUDE.md 5.1 原文口径**（注释行占比≥25%；原实现"≥4 行连续无注释"系超纲加码，连 37% 密度块也报，已改）。三件套全绿：md-structure 0 发现（11 文件）+ mermaid 0 发现 + 死链 0。**续做入口：用户从 03 篇「动手前：工程基线确认+盘上对齐清单」起步 → 步骤 1 摘 defaultTools → 步骤 2 事件编排** | — |
**2026-09-14「全景默写手册」新增**：项目 04 目录追加 `11-全景默写手册.md`（用户要求：不直接操作，读一篇总结文档即可默写全项目代码）——终态能力全景+端点总表、分层架构 flowchart、12 事件类图与总表、五条核心流程图（对话编排时序/tailFlow 三分支/审批挂起恢复时序/断线重放时序/请求三岔路）、终态目录树（tree 语法）、逐文件终态全码 18+1 文件（口径 = 01-07 篇演进终态 + 03 篇对齐清单七项修正 baked-in）、12 条验收 curl 序列与高频默写错位对照表；三件套全绿（md-structure 0/mermaid 0/本地链接目标全部存在）。 |
**2026-09-14 项目 04「架构复审批次」**：11-全景默写手册新增 §12（10 选型点备选对比 + 三处真缺陷修订，ADR 04-17/18/19）与 §2.3 需求拆分（M1-M6）——**F1** 幂等命中由全量会话回放改为 Map<key,roundStartId> 精确回放该轮；**F2** 审批批准后恢复流必须真实执行 refund_order（tool 三连 success 入流），废止"模型叙事已执行"的假闭环；**F3** 事件缓冲加 MAX_BUFFER(500) 有界窗口 + 空洞可感知进协议（首帧 id>fromEventId+1 → 客户端整轮刷新）。**待同步**：03/04/07 篇正文与盘上 demo04 代码按 F1-F3 修订；09 篇 ADR 补 04-17~04-19。**复审追加（同日）**：**F4**（ADR 04-20）审批挂起惰性 TTL——PendingApproval 增 createdAt，require 超时即 resolve+抛"审批已超时"（状态机终态边补全）；**F5**（ADR 04-21）恢复流 require 后校验 pending.sessionId 与请求 sessionId 一致（定位标识≠归属证明）；新增手册 §13 架构师视角（能力映射表+10 道白板自测）。待同步范围扩为 F1-F5 |
| 06-金融风控Agent系统 | 14 | ✅ 完成（终版规则全量落地） | 00-13 共 14 篇完成（AuditHashChain 唯一审计门面/Builder 现取现建；09 篇实时流式 9 步骤流；10 篇五驳回 curl 剧本；11 篇 11 步协同含 3 处 javap 实证修正；12 篇 ADR 36 条对齐+重号修复；13 篇收官；mermaid 0 发现 + grep 清零。已知瑕疵：06 篇终态 ChatService 注入 canary 无类内使用点，属冗余无害） | — |
| 07-跨国多租户SaaS-Agent平台 | 17 | ✅ 完成（终版规则全量落地） | 00-16 共 17 篇完成（06→07→08→09 ChatService 基线链归一：三参 resolve/Prompt 灰度/观测上报；SOC2 AES-GCM 自检端点替代单测；DR 双进程两区 fencing；多币种裁定 3 项；ADR 总账 54 编号核对；mermaid 0 发现 + grep 清零。遗留待办：ADR-235 一号两用需 03/04 篇重编号根治） | — |
| 08-Agent供应链安全网关 | 15 | ✅ 完成（归档口径返工全量落地，2026-09-11） | 00-14 共 15 篇完成（02-08/10-12 步骤流化：gateway 下 14 语义域 admission/mcp/behavior/inject/policy/incident/ha/dependency/mesh/aisupply 等+12 controller/4 service；goLive 基线链归一 02→04→10→11（ToolEndpoint 两参→egressAllowed→SBOM 校验→SPIFFE 锚定）；ADR 总账 32 条 301-332 对账无重号空号（322/323 顺延史+332 补录）；09 篇按 05-09 样板重写代码地图；14 篇收官盘点含终态全景树+12 行全链路回归验收；单测/curl 三出口替换 0 残留；★ 标注 02:25/03:21/04:18/05:22/06:17/07:30/08:22/10:21/11:51/12:29；mermaid 0 发现+死链 0+半成品检测全过。收官回填 commit 441ef48） | — |
| 09-智能运维AIOps平台 | 15 | ✅ 完成（归档口径返工全量落地，2026-09-11） | 00-14 共 15 篇完成（00 篇返工为 aiops/ 单包+10 语义域+~100 类 v11 终态树+§5.4 时间表步级细分；01-08/10-12 步骤流化：alert/rca/remediate/inspection/knowledge/capacity/resilience/topology/elasticity/selfheal 十域；03 篇 sampleRunbooks→06 篇 HTTP 检索接缝兑现、10 篇 graphTriage 整方法替换接缝、跨域 HTTP 零 Java 依赖+嵌套视图承接全链贯彻；ADR 总账 35 条 400-434 对账（10 篇 427 误占顺延 434 入账）；09 篇按 05-09 样板七域代码地图；14 篇收官盘点十域全景树+11 行回归验收；mermaid 0 发现+死链 0+半成品检测全过+跨域 import 0。收官回填 commit b3969bb） | — |
| 10-数据智能分析平台 | 16 | ✅ 完成（归档口径返工全量落地，2026-09-11） | 00-15 共 16 篇完成（00 篇返工为 dataplat/ 单包+11 语义域+92 类 v12 终态树+§8.2 时间表 41 行步级细分；01-09/11-13 步骤流化：query/guard/semantic/perm/catalog/report/cost/quality/gray/eval/lineage 十一域；跨域 HTTP 零 Java 依赖+嵌套视图全链贯彻（执行唯一通道 ADR-507 贯穿 02-13）；UserContext/TenantContext 跨域共享契约 00 树背书；ADR 总账 43 条 500-542 对账（509a/515 消号史登记）；10 篇按 05-09 样板九域代码地图+跨域契约图 13 边；15 篇收官盘点 11 域全景树+11 行回归验收；mermaid 0 发现+死链 0+半成品检测全过。收官回填 commit 9582d38） | — |
| 11-工业质检与预测性维护 | 15 | ✅ 完成（归档口径返工全量落地，2026-09-11） | 00-14 共 15 篇完成（00 篇返工为 plant/ 单包+9 语义域+~82 类 v11 终态树+§8.2 时间表 25 行步级细分；01-08/10-12 步骤流化：predict/vision/edge/workorder/process/isolation/resilience/fusion/modelmgmt 九域；确定性可心算数值验证贯穿（EWMA zScore/RUL 最小二乘/峭度/PSI 0.8789/lift 6.2）；边缘断网(04 网络层)与平台降级(08 依赖层)层次区分；ADR 总账 31 条 011-00~011-30 对账（011-00 语义根治为 EWMA 统计）；09 篇按 05-09 样板七域代码地图；14 篇收官盘点 9 域全景树+11 行回归验收；mermaid 0 发现+死链 0+半成品检测全过+00/14 两树 diff 空。收官回填 commit 20e8c61） | — |
| 12-研发效能DevOps平台 | 15 | ✅ 完成（归档口径返工全量落地，2026-09-11） | 00-14 共 15 篇完成（00 篇返工为 devops/ 单包+11 语义域+~100 类 v11 终态树+§8.1 时间表 46 行步级细分；01-08/10-12 步骤流化：index/qa/review/testgen/ci/workflow/eval/security/graph/debate/healing 十一域；index 公共地基复用线与服务型域零 Java 依赖两条纪律线贯穿；GitApi→LocalGitApi 消解、CodeIndexService 03→05 归一等基线链裁定全兑现；ADR 总账 36 条 700-735 对账（编号史登记表+规则5编号冲突即顺延）；09 篇按 05-09 样板九域代码地图；14 篇收官盘点 11 域全景树+11 行回归验收；mermaid 0 发现+死链 0+半成品检测全过+00/14 两树 diff 空。收官回填 commit 4fcf4bf） | — |
| 13-事件溯源Agent运行时平台 | 15 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 14-企业级多微服务管控Agent平台 | 36 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 15-企业级Agent操作系统内核 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 16-企业级Agent服务网格 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 17-企业级实时多模态交互Agent平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 18-企业级Agent数据与知识中枢 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 19-企业级Agent信任与评测平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 20-企业级Agent经济与结算平台 | 17 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 21-企业级Agent仿真与数字孪生平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 22-企业级Agent会话引擎 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 23-企业级Agent意图路由网关 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 24-企业级长任务工作流引擎 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 25-企业级Agent记忆中枢 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 26-企业级Agent数据飞轮平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 27-企业级Agent协作平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 28-企业级Agent统一可观测平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 29-企业级边缘Agent部署平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 30-企业级Agent可解释与透明平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |
| 31-企业级Agent上下文管理平台 | 14 | ⏸ 未开工（00 篇已完成统一形态+铁律+账本） | 00 篇完成 | 01 篇 |

## 项目05批次：注册制重构 + 2026-09-13 新铁律达标（2026-09-25 立项）

- **双动机**：① 用户审计：05 封板于 09-06，未达 09-13 三条新铁律——check-md-structure 3 发现（00 篇表格）、mermaid 4 WARN（同行多级链）、java 注释密度 12%（要求 ≥25%）；② 用户新需求（2026-09-25）：**注册制重构**——业务线 90% 代码同构（01 篇步骤 7/8 da/cs/km 三件套手抄复制、11 篇 hr 线再复制），改为**业务线经注册对接 controlplane + 抽取统一公共组件**，每线只实现真正不同的业务层/表现层（系统提示词、工具集），后续扩展互相解耦。
- **重构目标形态（分析稿，待用户确认）**：平台侧建**业务线宿主公共组件**——泛化工具端点（一个参数化 controller 服务全部线 `/demo05/business/{line}/tools/**`）+ 通用工具执行 service（按注册的工具执行器分发）+ 自注册装配公共化；业务线降为**声明式定义**（线名 + System Prompt + 工具描述/Schema + 执行函数），启动时经 HTTP 注册进 controlplane 统一运维；新增一条线 = 一份声明，零公共代码复制。
- **涉及篇目**：00（架构图/演进叙述补"注册制"主线）、01（重写步骤 2/7/8：三件套手抄 → 公共组件+声明式注册）、02-08/10-12（业务线相关增量的基线链调整）、09（代码地图/决策复盘补"为什么公共组件而非复制"）、11（hr 线 + open 域对接）、13/14（仅交叉引用核对）。
- **已完成（本批第一批，commit 45746fb + f222e63）**：
  - 结构/图表闸门全清：00 篇 ADR 表 3 行补列（check-md-structure 0 发现）；mermaid 4 处同行多级链拆行（00/12/14 篇，audit 0 error 0 warn）
  - **01 篇重写为注册制基线（45746fb）**：business 侧 = 公共宿主三件（`LineToolController` 泛化端点 `/demo05/business/{line}/tools/**`、`LineToolService` 执行分发、`LinePublishService` 公共自注册）+ `definition/` 目录每线一个声明类（`LineDefinition` record 契约 + `Da/Cs/KmLineDefinition`，执行器用方法引用挂接）+ `schema/JsonSchemas`（Schema 实体化构造）；platform 注册载荷携带 `systemPrompt`，`ChatService.resolveSystemPrompt` 的 switch 在步骤 6 删除改为注册表取——提示词从代码变注册数据；步骤 7/8 从"三件套手抄"改为"一份声明类"，新增验收项 6「注册制红利」；注释密度 28% 达标
  - **02 篇 ✅ 25%**、09 篇 ✅ 38%；03 篇基线口径修正（ChatService 提示词来源 = "01 步骤 6 注册表 → 03 控制面版本库"）+ 注释回补至 22%（进行中）
- **续做清单（2026-09-27 全部完成，本卡收口）**：
  1. ~~03/05/06/00/04 基线/09 地图~~ ✅（commit 45746fb、f222e63、e70d0c0 及后续）
     - 2026-09-27 密度复测曾修正：03=22%/04=19%/05=24% 未达——均已回补至 ≥25%
  2. ~~07 篇~~ ✅ 25%（commit 25aef71，注册制基线链核查通过）；~~03~~ ✅（132ce48）；~~05~~ ✅（256abeb）
  3. ~~08 篇~~ ✅ **27%**（2026-09-27 续补：FaultController record 契约/幂等清除/RouteHealthTracker 三态判定与滑窗/探活自限性/tryRoute 候选链/doForward 三动作同帧/simulateFault 2KB 断言锚/RecoverableStreamException）
  4. ~~10 篇~~ ✅ **27%**（2026-09-27 续补：TaskTierClassifier 嗅探/proxy 归因上下文/两级路由 applyRoutes 拷贝合并/KeyPool 全套（轮询游标/滑窗读写分离/摘除退避/半开复位/借出轨迹）/候选链 v9/CostLongTailMonitor 长尾口径/continueChain 429 分叉）
  5. ~~11 篇~~ ✅ **29%**（2026-09-27 补 ~118 行：AccessorRegistry 哈希查表/ApiKeyAuthWebFilter 双轨汇合/OpenAccessConfig 种子/CapabilityDirectory 存在性判定与卡片组装/7 卡种子角色注释/OpenCapabilityService 三段编排（校验→换证→透传）/OpenCredentialService HMAC 与 fail-closed 验签/SDK 三件套/HrAssistantController/SlaPolicy 三档/治理面吊销/评分闭环五出口）；**hr 过时对照已修**：L116/L117/L125 三处（"与 Da/Cs/Km Controller 同层并列"→ 注册制下无独立 Controller、公共宿主泛化承接；"Da/Cs/Km 既有业务服务类"→ LineToolService/LinePublishService 公共宿主）——其余 4 处"前缀纪律"类引用经核对与注册制基线一致，保留
  6. ~~12 篇~~ ✅ **25%**（commit ed1828b + 2026-09-27 续补 4 行精确达线：染色边界约定/取数替换缝/watchdog 依赖面/容量门薄壳）
  7. ~~09 篇 §2 复盘~~ ✅ 补 §2.8「为什么业务线用公共宿主+声明制而非按线复制」（锚 ADR-001 + 01 篇注册制基线；原核对节顺移 §2.9"八个决策"并同步 §2 标题/收尾/验收表三处"七个"→"八个"）
  8. ~~双自检 + 密度终测~~ ✅（2026-09-27）：密度 **15 篇全部 ≥25%、整体 26.8%**（01=29/02=27/03=25/04=26/05=26/06=26/07=26/08=27/09=44/10=27/11=29/12=25）；check-md-structure 15 文件 **0 发现**；check-mermaid-audit 15 文件 **0 error/0 warning**。**提交方式变更：用户手动提交（2026-09-27 指令"最后我要自己手动提交到代码仓"），本会话遗留改动全部停在工作区未 commit**
- **密度口径工具**：`/tmp/density05.py`（会话级，丢失重建：排除 package/import 行、行尾 `//` 计入、per-file + 合计；**精确匹配 ` ```java ` 围栏——前缀匹配会误吞 ` ```javascript ` 块（12 篇 k6 脚本曾误计）**）
- **验收门槛（每篇）**：check-md-structure 0 发现 + check-mermaid-audit 0 发现 + java 注释密度 ≥25%（排除 package/import 行、含行尾注释的口径，/tmp/density05.py）+ ★ 标注与铁律八既有口径不变。
- **状态**：✅ **收官（2026-09-27）**——15 篇密度全部 ≥25% + 双自检 0 发现 + 基线链核查完成（11 篇过时对照已修）+ 09 篇复盘补齐。改动停在工作区待用户手动提交（建议 commit message 前缀沿用 `项目05注册制：`）。用户可继续按 01 篇起步实践 demo05。

## 批次规划（建议执行顺序，可按用户指令跳批）

- **批次 A（小项目热身，验证整改流水线）**：00→04（各 10-11 篇；04 涉及 React 前端，验证以接口+文档说明为主，前端代码仍不生成文件）
- **批次 B（大型项目，规则最重）**：06→13（各 14-17 篇；管控分离/多租户/灰度等主题与 05 同构，接口缝范式可大量复用）
- **批次 C（超大项目 14）**：36 篇，单独一批，建议按其内部迭代顺序分段
- **批次 D（14-31 专题项目）**：各 14-17 篇，按编号顺序；可多项目并行派代理（每项目一个代理，参照 2026-09-05 第五~九波的并行派工方式）

## 整改通用动作清单（每项目固定流程）

1. 读全项目目录 + 每篇首尾，产出**该项目代码引入时间表**（先改 00 篇，含学习态/生产态映射 + 四铁律引用）
2. 重写 01 篇为步骤流样板（后续篇可派代理并行，代理必读：05 项目 01 篇样板 + 本项目 00 篇时间表）
3. 逐篇步骤流化：小步代码 + ✅接口验证内联 + 单测清零 + 生产态升级小节保留
4. 每篇一 commit；项目完成后 mermaid audit + 死链扫描 + 进度表更新

## 附录批次：25-Reactor响应式实操（2026-09-25 立项，用户读附录20 遇 `Mono.zip(d0,d1,d2)` 自觉 WebFlux 未系统学过，点名"成体系附录教程，参考附录20 和 test20"）

- **动机与定位**：附录 00-24 无 Reactor 操作符成体系系列（`zipWhen` 全附录 0 命中；21-ReactorSink 是 Sink 窄专题）；教程 01-WebFlux 系列是概念教材但 zipWhen/zipWith/collectList/reduce/scan/window 零覆盖。新系列定位 = **Reactor 操作符实操演练场**：教程答"是什么/为什么"，本系列答"我写了这行代码它实际会怎样"——每篇一个 TestNN 测试类跑真代码看真实输出，核心资产 20 条反直觉行为实验。
- **用户两项裁定（2026-09-25 AskUserQuestion）**：① 12 篇完整版；② 配套测试类由 Claude 直接生成到 src/test/test25/ → **随后用户中途改口"不许生成 src 下任何代码，代码只放文档中"（以最新指令为准）**——实际执行为：代码全部写入文档块，验证在 /tmp/test25-lab 最小工程实跑（webflux/redis-reactive/spring-ai/actuator 与主工程同依赖面），预期输出全部来自真实运行。
- **技术基线（javap 实证）**：reactor-core **3.8.6**（reactor-bom 2025.0.6，Boot 4.1.0 所带；jar+sources 在本地仓库）；注意 collectList/reduce/scan/window/buffer 声明在 Flux 类上（javap 目标类写 Flux）；附录21/00 旧口径 3.7.0 已顺带修正为 3.8.6。
- **篇目（00-11 共 12 篇）**：00总览与环境搭建 / 01创建与惰性求值 / 02变换与flatMap三兄弟 / 03组合上zip家族与短路（用户痛点入口）/ 04组合下merge·concat·combineLatest / 05聚合与规约（教程零覆盖区）/ 06错误处理家族 / 07时间与超时 / 08调度器与线程实操（block死锁+EventLoop冻结实验）/ 09冷热流与多订阅者 / 10Reactor Context实操 / 11综合实战迷你工具编排。
- **批次进度**：批次1 00+01+02 ✅ → 批次2 03+04（痛点优先）✅ → 批次3 05+06 ✅ → 批次4 07+08 ✅ → 批次5 09+10 ✅ → 批次6 11+联动收尾 ✅。
- **写作形态**：对齐附录20 样板（定位块五要素/从零说起/完整测试类代码块/✅立即验证=实跑输出原文+失败排查三条/回归验证表+生产态提示+Agent落点+延伸阅读）；验证三闸门 = check-md-structure 0 发现 + check-mermaid-audit 0 error + /tmp 实跑输出逐字比对。
- **实测发现的语义细节（已写入对应篇）**：concatMap 只声明在 Flux 上；timeout 在 block 处抛 Exceptions$ReactiveException 包装 TimeoutException；share/refCount 对同步瞬间完成的流形同虚设（引用随完成归零）；cache 连 error 信号都缓存重放；publishOn 紧贴 fromCallable 时源可能直接在目标调度器执行（内部调度优化，勿依赖默认线程假设）；fromCallable 返回 null → 空 Mono → 下游全静默跳过。
- **联动改动（全部完成）**：附录20 四篇（00/03/12/14）加「想深入」反向引用；README 三处（L6 规模 665→677/附录72→84、L44 目录树、L265 索引表补 23/24/25 三行——23/24 为历史遗漏顺带补全）；教程 01-Reactor核心 篇尾加配套实操入口；附录21/00 版本口径修正。
- **状态**：✅ 收官（2026-09-25，12 篇全落盘；12 个测试类 79 个 @Test 方法全部在 /tmp/test25-lab 实跑通过；scripts 双自检 0 发现；用户可从 00 篇按序学习，把文档测试类抄到主工程 src/test/java/test/test25/ 即跑——yaml 需一并抄 application-test25.yaml；注意命令行 mvn 需 JDK 21，JDK 23+ 会因隐式注解处理禁用导致 lombok 失效，IDE 不受影响）

## 附录批次：20-RedisReactive技术·全量重构（2026-09-24 立项，22 篇 → 17 篇）

- **动机（用户确认）**：① demo 形态错位——文档假设不存在的 `demo/test20` 主工程（Controller+curl），用户实际实践是 `src/test/java/test/test20/` 测试类（Test01 五种类型已写完、Test02 Stream 进行中），15-17/21 篇验证段失效；② 场景包装过重；③ 19-21 企业化铺陈过重；④ 六处内容缺陷（02§4 截断代码、13 `keys=?` 占位、16 warmUp 硬伤、15↔19 副本读口径矛盾、08 验证输出笔误、10 用 KEYS 自毁禁令）。
- **用户四项裁定（2026-09-24）**：demo 对齐 test20 测试类形态（`.block()` 学习态 + System.out）；重组精简篇目；15-17 压成一篇深化专题（选读）、19-21 压成一篇上生产最小集；朴素 demo + 篇末 Agent 落点指引。**★ 最高原则：整改后的知识点不能少**——合并/缩编篇必须附「旧→新知识点落点核对表」。
- **新旧编号映射**：新00←旧00（就地覆盖）/ 新01←旧18（整合前置）/ 新02←旧01 / 新03←旧05 / 新04←旧02+04（合并）/ 新05←旧03 / 新06←旧06（就地）/ 新07←旧07（就地）/ 新08←旧08（就地）/ 新09←旧09（就地）/ 新10←旧10（就地）/ 新11←旧11（就地）/ 新12←旧12（就地）/ 新13←旧13（就地）/ 新14←旧14 / 新15←旧15+16+17 / 新16←旧19+20+21。批次 10 删旧 01-05/14-21 共 13 个旧文件。
- **批次进度**：批次1 骨架（新00+新01+本卡）✅ → 批次2 新02+新03 ✅ → 批次3 新04合并 ✅ → 批次4 新05+新06 ✅ → 批次5 新07-09 ✅ → 批次6 新10-13 ✅ → 批次7 新14 ✅ → 批次8 新15三合一 ✅ → 批次9 新16三合一 ✅ → 批次10 切换收尾 ✅（删旧13文件、README L6篇数/L265索引、附录23/00 引用改新01 §1、附录22 两处改新04/新05、本卡收官）
- **统一规范**：demo=测试类形态（@SpringBootTest+@ActiveProfiles("test20")+@TestConstructor+构造器注入+.block()+System.out）；验证=跑测试看控制台输出/redis-cli/actuator；场景朴素化；篇末「Agent 落点」小节；「生产态升级」砍至 ≤3 行；注释 ≥25% 只留"为什么"；API 只沿用已实证签名；依赖限用户 pom 真实清单（新依赖标「需在 pom.xml 添加」）。
- **状态**：✅ 收官（2026-09-24，22→17 篇；终态 00-16：00总览 / 01Boot整合底座 / 02五种类型 / 03扩展结构 / 04Stream与消费者组 / 05PubSub与键空间 / 06锁 / 07缓存三防 / 08韧性 / 09限流 / 10通知 / 11仓储 / 12批量 / 13诊断 / 14综合实战 / 15深化选读 / 16上生产最小集；三份合并/缩编篇均附旧→新知识点落点核对表；scripts 双自检 0 发现；用户可从新 00 篇重新按序学习，TestNN 测试类逐篇递增）
- **增补（2026-09-25 陪学实证回填，04 篇五处）**：① §2.1 写入侧裁剪——TrimOptions 全面迁移（`approximateTrimming` @Deprecated since 4.0 javadoc 实证；`maxLen/minId × approximate/exact` javap 实证）+ `~ 1` 一条不裁活体案例（XLEN=8 / max-deleted-entry-id=0-0 / radix-tree-keys=1，Redis 8.8.0 实测；验证用 exact、生产 approximate + 业务大值）+ 有界化四手段与可重放窗口；② §5 组名/消费者名稳定性——随机三坑（死账/僵尸组/位移丢失），正解 = 前缀 + 实例固有标识；③ §6.1 无组直读——`read(StreamReadOptions,...)` / `receive(StreamOffset)` 非组重载 javap 实证、自管游标三策略、无组 vs 专属组对比表 + test06 对照实验 + Disposable import 补漏；④ §12 回归表补 10-12 三行；⑤ 头部 demo 计数 test01-06。双自检 0 发现。
- **增补二（2026-09-25 配置下发闭环回填，04 篇 §6.2）**：策略组织方式 = PolicySnapshot record（三类配置同框 + 单调版本 + 整份原子替换 + 配额"设定值/运行时扣减"分岗 + JsonMapper）；test07 双写发布（先权威 SET 整份快照 + 后事件轻信号 + §2.1 正路裁剪形态）；test08 回源收敛闭环（回源 → 无组直读收增量 → 版本比对幂等 → 整体替换 → 故意补发旧版看拒绝）+ 预期输出三行各对应一知识点；版本堆积分账（权威永不堆积/事件流裁剪收口）与重启恢复 = 回源非重放（贵/脆/绕）；通知 vs 状态复制判据 + 三件套 mermaid 图（Store 权威 + Stream Push + 回源 Pull，Pub/Sub 可选加速）+ 05 篇 §9 缝合线；§10 生产态提示对齐 §2.1 正路形态；头部 demo 计数 test01-08、回归表补 13-14 两行。零章节顺延（外部引用零改动）；双自检 0 发现。

## 附录批次：20-RedisReactive技术（2026-09-23 收官，00-21 共 22 篇全落盘；已被 2026-09-24 全量重构取代，见上卡）

- **范围**：`docs/附录/20-RedisReactive技术/`——00 总览 / 01-03 基础（数据类型·Stream·PubSub）/ 04-11 进阶应用（阻塞消费·扩展结构·锁·缓存三防·韧性·限流·过期事件·仓储）/ 12-14 性能运维与综合实战 / 15-17 深化专题（连接工程·脚本工程·信号量）/ 18 Boot 整合主线 / **19-21 企业化收束三篇（上生产三步：配得对→拆得清→看得见止得住）**
- **本会话补完（2026-09-23）**：19-企业级生产化基线（四基线 + 三份 yaml 模板 + read-from yaml 入口实证，修正 15 篇 §5 蓝图结论）、20-企业级场景架构与容量规划（十场景矩阵 + 三实例制 + 三条容量公式 + 拓扑决策树）、21-生产监控与故障处置手册（两条指标路线 + 告警阈值表 + 五类故障剧本）
- **实证基线（Boot 4.1.0 / lettuce-core 7.5.2，/tmp/test20 实测）**：① `LettuceObservationAutoConfiguration` 在 starter 的 AutoConfiguration.imports 内，方法体只做 `ClientResources.Builder.tracing(new MicrometerTracing(registry,"Redis"))`——零配置即有 `lettuce`/`lettuce.active` 指标，标签为 OTel 语义约定（db.system/db.operation/net.sock.peer.*/error）；② 命令级细分 `lettuce.command.completion`/`.firstresponse`（+`.percentile`）**需手动**挂 `MicrometerCommandLatencyRecorder`（经 `ClientResourcesBuilderCustomizer`，由 `LettuceConnectionConfiguration.lettuceClientResources()` 收集）；③ `DataRedisProperties$Lettuce` 只有 shutdownTimeout/readFrom/pool/cluster——**无任何 metrics 配置项**；④ INFO clients/stats/memory/replication 四 section 字段原文（含 `blocked_clients`=BLOCK 消费占用、`rejected_connections`=连接耗尽证据、命中率看增量）
- **状态**：✅ 完成（2026-09-23，21 篇全落盘；commit ff0cd80 / a12e9ba；mermaid audit + check-md-structure 22 文件 0 发现；00 总览与 18 篇已联动至二十一篇口径与"上生产三步"地图）
- **样板留存**：`/tmp/test20`（Boot 4.1 实证工程：actuator + 指标开关 `demo.redis.command-metrics` + Observation 探针 + `/test20/probe/info/{section}`），用完即清

## 附录批次：24-补三（2026-09-23，用户选 A + 点名要求 multiagent/agent teams 使用说明）

- **范围**：`docs/附录/24-Agent工程工具实战/` 续写 08-指尖操作与诊断面板 / 09-多Agent与AgentTeams实操
- **口径**：08 收指尖级操作（!/@@/Esc双击/图片粘贴/诊断面板 /context /cost /doctor/statusline/IDE 扩展），版本敏感操作标注；09 分层讲多 Agent（会话内子代理→自定义子代理→agent teams 实验特性→headless 编排→Agent SDK），实验特性如实标注状态与官方文档指针
- **状态**：✅ 完成（2026-09-23，2 篇落盘 commit b7f4a43；结构自检 + mermaid audit 10 文件 0 发现；全夹终态 00-09 共 10 篇；09 篇 agent teams 按实验特性如实标注：心智模型给足、开启方式指向官方文档）

## 附录批次：24-补二（2026-09-23，用户选 B/C/D，强调实际操作经验与好用配置）

- **范围**：`docs/附录/24-Agent工程工具实战/` 续写 05-实战剧本与prompt模板库 / 06-长任务与断点续做实操 / 07-安全红线与Desktop深用
- **口径**：每篇以可直接复制的 prompt 模板、具体命令、具体配置段为主体；版本敏感 flag 标注以 `claude --help`/官方文档为准
- **状态**：✅ 完成（2026-09-23，3 篇落盘 commit 8277e4b；结构自检 + mermaid audit 8 文件 0 发现；全夹终态 00-07 共 8 篇）

## 附录批次：24-Agent工程工具实战（2026-09-23 立项，用户点名"工程使用角度总结 Agent 工具实用方法/经验/心得 + 高阶配置"）

- **范围**：新建 `docs/附录/24-Agent工程工具实战/`（Claude Code CLI + Claude Desktop 双端），00-总览与双端定位 / 01-上下文工程与CLAUDE规则 / 02-权限模型与settings分层 / 03-MCP与hooks高阶自动化 / 04-headless工程化与多端协同（后经补二/补三扩至 00-09 共 10 篇，终态篇名见目录）
- **口径**：经验心得导向（非手册复读）；行为性结论优先本机实证（如 fullscreen 滚轮插曲→/tui default、CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN）；hooks 事件名/settings 分层/技能与子代理机制等为通用稳定面，版本敏感处标注「以官方 changelog 为准」；与附录 14/02-claude-code 源码架构夹互补（那边讲实现原理，本夹讲工程用法）
- **状态**：✅ 完成（2026-09-23，5 篇全落盘，commit ea91aba；物理命名主题名无内部连字符歧义；结构自检 + mermaid audit 5 文件 0 发现；字数 3741/2852/3205/3721/3171 字符；含实测沉淀：滚轮插曲→/tui default、权限分层泄露半径复盘、headless 三闭包模板、四件套组合流水线）

## 附录批次：23-SpringBoot-SDK开发（2026-09-23 立项，用户点名"从零学习 Spring Boot 4.1.0 SDK 开发"）

- **范围**：新建 `docs/附录/23-SpringBoot-SDK开发/`（自定义 Starter/自动装配 SDK 口径，用户已确认），00-总览与SDK形态 / 01-自动配置机制 / 02-ConfigurationProperties与配置元数据 / 03-自定义Starter实战，共 4 篇
- **实证基线（2026-09-23，本地 4.1.0 jar）**：@AutoConfiguration(before/after/afterName/beforeName)、@ConditionalOnClass/OnMissingBean/OnProperty(havingValue/matchIfMissing)、imports SPI 文件 `META-INF/spring/…AutoConfiguration.imports`（jar 内实证）、配置键 `spring.boot.enableautoconfiguration`/`spring.autoconfigure.exclude`（字节码实证）、@DefaultValue **@Target=PARAMETER 仅限构造参数/record 组件（字段标它编译报错——/tmp 实编译踩中）**；最小 Greeter starter 已 /tmp 编译+打包+运行全链路验证（imports 加载→条件→属性绑定 uppercase/retries 生效）。样板工程留存 `/tmp/sdklab/`
- **状态**：✅ 完成（2026-09-23，4 篇全落盘；mermaid 0 发现 + check-md-structure 0 发现；字数 6852/10050/7725/9340 字符均超 3000 字标准；01 篇两处 javap 块注释密度按脚本回补至 ≥25%）
- **进阶批次状态**：✅ 完成（2026-09-23，04-08 共 5 篇新落盘；07 篇物理文件名按用户提醒去内部连字符改为 `07-SpringAI生态SDK化收官.md`；mermaid 0 发现 + check-md-structure 9 文件 0 发现；字数 5792/5038/6821/5288/3698 字符；B 篇宽松绑定/Duration/Map 已运行实证，C 篇自测半篇按本地缺 spring-boot-test 标注「需引入依赖后实证」）实证基线：NestedConditions 构造收 ConfigurationPhase(PARSE_CONFIGURATION/REGISTER_BEAN)、**AnyNestedCondition 单数 vs All/NoneNestedConditions 复数命名不对称（jar tf 实证）**、ConditionalOnBooleanProperty、AutoConfigurationImportFilter.match、processor 只产 spring-configuration-metadata.json 不产 autoconfigure-metadata（strings 实证）、@DeprecatedConfigurationProperty(reason/replacement/since)、宽松绑定/Duration/Map 运行实证（DEMO_GREETER_PREFIX=hi→HI, FLEX；timeout=9→PT9S；labels→{tier=pro, team=agent}）、ObservationRegistry/Observation.start/stop/scoped/observe、spring-ai-starter-model-openai jar **无 imports 文件=纯聚合 pom 样本**（依赖 spring-ai-autoconfigure-model-openai + Boot4 细分 starter webclient/restclient）、spring-boot-test(-autoconfigure) 本地缺失（自测半篇标注「需引入依赖后实证」）
