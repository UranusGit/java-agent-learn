# 自定义 Convention 与 Filter：工业标签与内容脱敏

> **定位**：03 关的事件流没有"业务身份"——不知道是哪条产线、哪张工单；而 `log-prompt=true` 打开的内容裸奔在生产环境也不行。这一关用两个扩展点补齐：**Convention 给观测注入工业标签**（产线、工单类型），**Filter 在 stop 前做脱敏**（设备参数里的敏感字段）。这是"自定义什么、什么时候自定义"的决策地图篇。
>
> **前置阅读**：[教程 00-Agent基础与核心/03-工具调用]。


## 4.1 两个扩展点的分工（先立决策表）

| 需求 | 用什么 | 为什么不是另一个 |
|---|---|---|
| 给 span 加统一业务标签（产线/环境/租户） | **Convention** | 标签属于"命名格式"职责；Handler 拿到的 KeyValues 已定型 |
| 对 prompt/工具参数里的敏感值脱敏 | **Filter** | Filter 在 stop 前最后改 Context；Handler 收到时已脱敏 |
| 改 span 名（如工具名带产线前缀） | **Convention**（`getName/getContextualName`） | 同上 |
| 丢弃某类观测（采样/降噪） | **ObservationPredicate**（07 关） | Filter 是"改"，Predicate 是"掐" |

## 4.2 业务上下文怎么进 Convention：先解决"传值"

Convention 被框架回调时，拿到的是领域 Context——业务身份（如班次）从哪来？先把候选通道和坑讲清（**这里是原理辨析，本关最终代码不采用**）：

- **a. Reactor Context**：WebFlux 下的"官方通道"（铁律：禁 ThreadLocal）。但 `chatClient...call()` 是同步阻塞调用，Reactor Context 在这条调用里**取不到**——只有换成 08 关的 `.stream()` 全响应式链路才成立。这是很多团队在 WebFlux + Spring AI 上踩的第一个坑：`.contextWrite()` 写了，工具/Convention 里读不到；
- **b. Spring AI 的 `ToolContext`**：`.prompt().toolContext(Map.of("shift", "morning"))` 把业务身份随提示传给工具执行链——生产推荐，工具回调里能拿到这个 Map；
- **c. 从领域数据解析**：观测发生时自行从可用信息推导业务身份。

本关采用 **c**：给 **LLM 观测**追加 `shift`（班次）低基数标签——按观测发生时刻解析，morning/afternoon/night 恰好是**教科书级的低基数案例**（3 个可枚举取值），对照面就是"把完整时间戳当标签"的高基数灾难（时间戳无限取值，一枚标签炸掉指标系统）。演示的本质不变——**Convention 能基于领域数据动态生成标签**。本关新增文件 `ObsConventionConfig`（完整文件）：

```java
// src/main/java/demo/demo01/config/ObsConventionConfig.java（完整文件）
package demo.demo01.config;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class ObsConventionConfig {

    /**
     * 覆盖默认 ChatModel Convention：追加工业低基数标签 shift（班次）。
     * @Primary：容器里已有自动装配的 DefaultChatModelObservationConvention，
     * 显式声明优先级，确保装配不歧义。
     */
    @Bean
    @Primary
    public ShiftChatModelConvention shiftChatModelConvention() {
        return new ShiftChatModelConvention();
    }

    public static class ShiftChatModelConvention extends DefaultChatModelObservationConvention {

        @Override
        public KeyValues getLowCardinalityKeyValues(ChatModelObservationContext context) {
            return super.getLowCardinalityKeyValues(context).and(shift());
        }

        private KeyValue shift() {
            int hour = java.time.LocalDateTime.now().getHour();
            String shift = hour < 8 ? "morning" : hour < 16 ? "afternoon" : "night";
            return KeyValue.of("shift", shift);   // 3 个可枚举取值 → 低基数，可进指标
        }
    }
}
```

> demo 里"按小时解析班次"够用；生产推荐 `ToolContext` 或从配置中心拿排班表（含调休/倒班的非常规班次日历）。**原理不变：低基数标签必须可枚举**（`morning/afternoon/night` 三种，安全）；完整时间戳、设备编号这类无限取值则永不进低基数。

`@Bean` 一个 Convention 即完成替换：自动装配按**领域接口**收集 Convention Bean（chat = `ObjectProvider<ChatModelObservationConvention>`、tool = `ObjectProvider<ToolCallingObservationConvention>`，autoconfigure sources 实证取到才 `ifAvailable` 换装），`Default` 退位（同一类型取你的是否生效取决于装配覆盖规则——实测时若两者并存，用 `@Primary` 明确优先）。

> **`DefaultChatModelObservationConvention` 方法布局**（spring-ai-model 2.0.0 javap 实证——这张表回答"`ShiftChatModelConvention` 只覆写一个方法为什么够用、被 `super...` 保住的默认标签从哪来"）：

| 方法 | 可见性 | 签名形态（2.0.0 实测） | 职责 |
|---|---|---|---|
| getName / getContextualName | public | `String getName()` / `String getContextualName(ChatModelObservationContext ctx)` | 事件名（`gen_ai.client.operation`，00 关实测）与语境名——本关未动 |
| getLowCardinalityKeyValues | public | `KeyValues getLowCardinalityKeyValues(ChatModelObservationContext ctx)` | 汇总低基数标签（内部逐个调下列 protected 方法）——`ShiftChatModelConvention` 覆写它做 `super` + 追加 |
| aiOperationType / aiProvider / requestModel / responseModel | protected | `KeyValue 方法名(ChatModelObservationContext ctx)`（单参） | 操作类型 / 供应商 / 请求模型 / 响应模型 |
| getHighCardinalityKeyValues | public | `KeyValues getHighCardinalityKeyValues(ChatModelObservationContext ctx)` | 汇总高基数标签 |
| request* / response* / usage* 系列 | protected | `KeyValues 方法名(KeyValues existing, ChatModelObservationContext ctx)`（**双参"往已有 KeyValues 追加"形态**） | 采样参数（温度/topP/maxTokens 等）、finishReasons、响应 id、usage 五组 Token 数（含缓存读/写）——07 关 Token 指标的取数源头 |

## 4.3 Filter：stop 前的收尾加工（审计标记与脱敏范式）

Filter 是**所有 Handler 收到 stop 事件前的最后一道加工口**。TimeTool 的时间/班次结果没有敏感字段，所以本关演示它最典型的另一种用法——**给 Context 附加审计标记**，供下游 Handler 统一消费；敏感字段脱敏是同一个结构（在 Filter 里对 `setToolCallResult(...)` 改写一次，处处生效），范式一并写清。本关新增文件 `ObsFilterConfig`（完整文件）：

```java
// src/main/java/demo/demo01/config/ObsFilterConfig.java（完整文件）
package demo.demo01.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationFilter;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ObsFilterConfig {

    /** 审计标记键：Filter 写入，任何 Handler 在 onStop 里都能读到 */
    public static final String AUDIT_COMPLETE = "audit.complete";

    @Bean
    public ObservationFilter toolAuditFilter() {
        return context -> {
            if (context instanceof ToolCallingObservationContext tc) {
                // 审计完整性标记：参数与结果是否齐备（缺参数或无结果 → 交接/归档时人工复核）
                boolean complete = tc.getToolCallArguments() != null && tc.getToolCallResult() != null;
                context.put(AUDIT_COMPLETE, complete);
            }
            return context;
        };
    }
}
```

> **`ObservationFilter` 与 `Observation.Context` 存取规格**（micrometer-observation 1.17.0 javap 实证——这张表回答"Filter 为什么能写成 lambda、put/get 的返回与空值契约是什么"）：

| 成员 | 签名 | 语义 / 契约 |
|---|---|---|
| `ObservationFilter.map`（SAM） | `Observation.Context map(Observation.Context context)` | stop 前最后加工；**返回值就是后续管线拿到的 Context**——`toolAuditFilter` 原地改完返回同一实例，是最常用形态 |
| `Context.put` | `<T> Observation.Context put(Object key, T value)` | 写入附加字段，返回 Context 自身（链式） |
| `Context.get` | `<T> T get(Object key)` | 读取；**键不存在返回 `null`**——Handler 端读取要做判空 |
| `Context.getRequired` | `<T> T getRequired(Object key)` | 读取；键不存在抛 `IllegalArgumentException`（字节码实证） |
| `Context.containsKey` / `remove` | `boolean containsKey(Object key)` / `Object remove(Object key)` | 存在性判断 / 删除 |

`ObservationFilter` 是单抽象方法接口，所以上面能用 `context -> {...}` lambda 直接当实现；`@Bean` 声明即被 Boot 自动挂载（02 关 §2.3 规格表），同一 Registry 可叠加多个 Filter。

三个决策说明：

1. **收尾加工放 Filter 不放 Handler**：Filter 在所有 Handler 的 stop 消费前执行（02 关时序图），一次加工、处处可见；放 Handler 则每个 Handler 都要重复算，漏一个就不一致。
2. **脱敏是同构范式**：将来工具结果含敏感字段（如员工手机号、工艺参数），就在同一个位置 `tc.setToolCallResult(mask(...))`——Filter 层一次改写，console/事件流/SSE/审计全部拿到脱敏后内容（TimeTool 暂无此需求，故本关先落审计标记这个真实需求）。
3. **demo 用 put/remove 标记，生产脱敏用结构化方案**：JSON 结果用 Jackson 解析后按字段白名单重建——正则脱敏对复杂嵌套不可靠（刻意的工业提醒）。

## 4.4 组件协作全景（本关后你的观测管线）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
graph LR
    subgraph 埋点["Spring AI 埋点"]
        M["ChatModelObservation"]
        T["ToolCallingObservation<br/>（Context 装参数/结果）"]
    end
    M --> CV["ShiftChatModelConvention<br/>追加 shift 标签"]
    T --> F1["ContentObservationFilter<br/>内置：注入内容"]
    F1 --> F2["ToolAuditFilter<br/>本关：审计标记/脱敏位"]
    F2 --> H1["自定义 Handler<br/>→ console"]
    F2 --> H2["AgentEventCollector<br/>03关事件流"]
    F2 --> H3["07关 MeterRegistry"]
```

注意箭头顺序：Convention 决定的是**标签**（旁路），Filter 决定的是**Context 内容**（主线）——两者共同保证"消费侧拿到的都是合规数据"。

## 4.5 什么时候自定义——决策地图（本系列的进阶总纲之一）

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TD
    N{"想改什么？"} -->|名字/标签| C["Convention<br/>继承 Default* 只覆写增量"]
    N -->|Context 内容| F["Filter<br/>stop前最后加工"]
    N -->|消费方式| H["Handler<br/>onStop 抽取"]
    N -->|不要某观测| P["ObservationPredicate<br/>07关"]
    C --> Q{取值可枚举?}
    Q -->|是| LC["低基数 → 可进指标"]
    Q -->|否| HC["高基数 → 只进 trace/日志"]
```

## 4.6 Postman 测试

| 用例 | 请求 | 预期现象 |
|---|---|---|
| 标签生效 | `GET /demo01/chat?prompt=现在几点？当前什么班次？`，看 console 的 `gen_ai.client.operation` 观测 | 两次 LLM span 的 KeyValues 均出现 `shift='morning'`（按你本机时刻显示对应班次） |
| 标签可枚举验证 | 晚上 16 点后重复调用 | `shift='night'`——取值始终只有 3 种，低基数安全 |
| 审计标记生效 | 同上，看 `AgentEventCollector` 输出或 `/demo01/events` | TOOL 事件处理时 Context 可读 `audit.complete=true`（在 Handler 的 onStop 里 `context.get(ObsFilterConfig.AUDIT_COMPLETE)` 验证） |
| 默认行为保留 | 任意工具调用 | `gen_ai.operation.name`、`spring.ai.kind` 等默认标签仍在（继承的增量式覆写没推翻默认） |
| 事件流对照 | `GET /demo01/events` | Filter 先于 Handler 的加工顺序（标记在 Handler 读到时已写入） |

## 4.7 本关沉淀

- Convention 管标签/命名，Filter 管 Context 收尾加工，职责不混；
- 业务身份传值：WebFlux 下禁 ThreadLocal，demo 从领域数据解析，生产用 ToolContext/字典服务；
- 低基数的判据是可枚举：shift（3 值）安全，时间戳/设备编号（无限值）是高基数禁区；
- 增量式覆写（继承 Default）优于推翻重写——默认行为是生态共识，别轻易丢；
- 脱敏/标记必须在 Filter 层一次完成，正则只配 demo，生产用结构化白名单。

**下一关**：事件流已合规，把它推到前端页面实时展示。→ [教程 13-Observation可观测/05-前端展示：SSE推送观测时间线]

## 4.8 企业级应用场景


> **本节做什么**：§4.1-4.7 给了标签与内容合规的完整决策地图——Convention 管标签（低基数通道、命名格式），Filter 管 Context 收口（stop 前加工、脱敏/审计标记）。这些是**机制**；本节把它们装进**标签体系与脱敏合规的行业现场**：互联网医院的 PHI 收口、保险核保的关联键保命、矿山安全的标签评审、跨境电商的出境合规、银行客服的回归门禁、跨国车企的换装反查——六个场景同一件核心事：**让消费侧拿到的每一份观测数据，既聚合得动（标签纪律），又示得了人（脱敏纪律）**。六重分工说清楚：与 §4.9 的分工——那边回答"什么时候该自定义"的选型判断题，本节回答"决定要做之后，各行业怎么落"的行业现场题；与 00/01/02/03 关场景节的分工——00 关是"接入第一天的**看见**"，01 关是"看见之后的**读懂**"，02 关是"读懂之上的**治理**"，03 关是"治理之下的**存证**"，本关是"存证之侧的**合规**"——数据长什么样（标签）、谁能看见什么（脱敏）。六个场景节的速查表行业组合零重复。
>
> **零真实 LLM 声明**：六个场景的"模型行为"由剧本化桩模型扮演（剧本 = 控制器预先塞给桩的响应队列，桩按队列逐轮消费；桩外的 ChatClient、advisor 链、工具循环、观测总线全是框架真件），观测打点、标签注入、脱敏改写、判据裁决、回归判卷全是确定性逻辑——每个 demo 照抄即可独立运行，输出可逐字复现（本批三次冷启动 + 同进程重跑比对逐字节一致）。**脱敏前后值的机器断言是本篇 demo 的天然强项**：引擎输入输出全定死，`maskedConfirmed`/`linkBack`/`leak`/`gate` 这些断言字段逐字可对——"脱了没有、脱对了没有"不靠肉眼，靠字段。

### 4.8.1 场景速查总表（按行业）


| 行业/业务线 | 现场：标签与内容合规要做的事 | 卡点：为什么"随手一脱/随手一打"不成立 | 落点：本篇哪个机制接住 |
|---|---|---|---|
| 互联网医院·用药随访 | 随访 Agent 查用药记录，患者姓名/手机号/身份证随工具结果进观测管道 | 观测留存 30 天以上、消费面宽（APM/看板/数仓），PHI 进管道 = 泄漏面大于业务库 | 层 1 Filter + Jackson 字段白名单重建，直读 Handler 也拿脱敏值（§4.3/§4.12，场景一） |
| 人寿保险·智能核保 | 核保结论含保单号+证件号，审计要留、排障要反查 | 全脱 = trace 关联不上保单（脱过头事故）；不脱 = PII 落 APM | 字段判据表四类处置机器版：三条策略一台机器对照（§4.12，场景二） |
| 矿山安全·井下作业问答 | 评审"矿井编号进标签"的提案，想按矿聚合告警 | 运行期新增矿井 = 值域不闭合，序列数连乘万倍打爆 TSDB | 四问检查单裁决器 + 连乘账 + 哈希实验（§4.11，场景三） |
| 跨境电商·多语客服（欧盟用户） | 会话观测随客服数据出境，GDPR 要留存最小化 | 开关默认关 ≠ 安全：自定义 Handler 直读字段不经开关 | 层 0 管辖边界实验 + 层 1 收口对照（§4.12，场景四） |
| 银行·信用卡智能客服 | 脱敏规则上线前要过合规回归门禁 | 按值形状盲扫：11 位工单号被误伤，姓名/证件号漏脱 | 回归门禁机器版：误伤+漏脱一起判（§4.13 事故②，场景五） |
| 跨国车企·远程诊断 | region 标签写完不生效，三个区域节点都查无此标签 | Convention 是"被咨询"角色，三条静默路径零报错 | 事故③反查演练机器版（§4.13，场景六） |
| 钢铁·连铸产线工艺问答 | 按班次/机组聚合工艺问答的调用量与故障 | 拿完整出钢时间戳当标签，取值无限 = 高基数禁区 | shift 三值低基数范式 + 分桶去处（§4.2/§4.11） |
| 化工·装置巡检问答 | 工单号要关联 trace，装置参数要按密级分级 | 工单号是关联键 = 排障生命线，全脱就是脱过头 | 判据表"关联键"行 + 分流表去处（§4.12/§4.11） |
| 基因检测·报告解读 | 想统计"哪类样本被问最多"，把样本编号进标签 | 样本号逐单新生成；哈希后基数一个没少 | 四问①值域闭合 + docId→docType 散列范式（§4.11，场景三同款） |
| 高校·教务问答 | 按校区/学籍状态聚合，学号不进指标 | 学号无限取值；查"谁问的"是 trace 的事不是标签的事 | 分流表两通道分工（§4.11） |
| 民航·值机改签助手 | 护照号在工具参数里，票号要留痕 | 直接标识符必脱不可逆；关联键（票号）保留 | 判据表第一行 + Filter 一次改写处处生效（§4.12/§4.3） |
| 征信查询·授权核查 | "谁在什么时候查了谁"要逐笔留痕 | 审计是逐条留痕不是聚合——塞进标签两头不讨好 | 分流表"审计"行：日志/事件流（§4.11） |
| 快递·面单客服 | 面单手机号必脱，按大区分维统计咨询量 | 大区可枚举（低基数）与手机号（必脱）同场景并存，判据不同 | 低基数散列 + 直接标识符必脱同场落地（§4.11/§4.12） |
| 出海直播·审核 Agent | 第三方埋点带的字段不经官方开关 | 层 0 只管官方注入组件，层 1 是管道内唯一收口 | 三层防线表（§4.12，场景四同款） |
| 全行业·数据出境合规评审 | 观测数据出境前过合规评审，判据要可执行 | "要脱敏"三个字不可执行，评审无单子可走 | 四问检查单 + 判据表进评审清单（§4.11/§4.12） |

### 4.8.2 重点场景 × 基础 demo：照抄就能跑


六个落地形态共用同一个 demo 工程：场景一/四/六走容器真总线（ChatClient + 工具循环 + 容器层 1 Filter），场景二与场景四的实验台侧走裸 `ObservationRegistry` 小总线，场景三/五是纯判据逻辑——一个 Boot 应用一次冷启、六条 curl 全跑完。全部场景**零真实 LLM 调用**："模型行为"由剧本化桩模型扮演，观测打点、标签注入、脱敏改写、判据裁决、回归判卷是纯确定性逻辑，输出可逐字复现。确定性有三道保险：真总线场景的端点先复位 Handler 快照再触发（重复 curl 逐字相同）；输出 Map 一律 `LinkedHashMap`（JSON 键序跨冷启动漂移是已知坑）；脱敏引擎输入输出全定死，断言字段逐字可对。

> **demo 工程约定（四处逐字自洽）**：包根 `test.test164`、启动类 `ApplicationTest164`、路由前缀 `/test164/**`、profile 名与配置文件名 `application-test164.yaml` 逐字一致；工程号本身可以换（本篇 = **test164**），自洽不能破。端口写 `0` 由系统随机分配——启动日志出现 `INFO Netty started on port 54370 (http)` 后，执行 `export PORT=54370`，下文 curl 统一用 `http://localhost:$PORT/...`（54370 是本批实跑值，你的端口几乎必然不同，以你的启动日志为准；同一台机器可同时跑多个 demo 工程互不抢端口）。

骨架目录树（六个场景共用这一个工程）：

```text
test164/
├── pom.xml                                            # 公共件给出全文:Boot 4.1 parent + Spring AI BOM + webflux + actuator + client-chat
└── src/main/
    ├── java/test/test164/
    │   ├── ApplicationTest164.java                    # 启动类:挂 profile test164(骨架节给出全文)
    │   ├── config/
    │   │   ├── AgentStackConfig.java                  # 公共件:桩模型 Bean + Convention 装配 + 架在桩上的 ChatClient
    │   │   └── MaskingObservationFilterConfig.java    # 公共件:容器级层 1 脱敏 Filter(场景一/四的真总线走它)
    │   ├── controller/
    │   │   ├── HospitalFollowupController.java        # 场景一:随访脱敏机器证据 + 业务面/观测面分离
    │   │   ├── ClaimLinkageController.java            # 场景二:三条脱敏策略一台机器对照(双向代价)
    │   │   ├── TagReviewController.java               # 场景三:四问检查单裁决器 + 连乘账 + 哈希实验
    │   │   ├── CrossBorderGateController.java         # 场景四:层 0 管辖边界实验 + 层 1 收口对照
    │   │   ├── MaskRegressionController.java          # 场景五:脱敏规则回归门禁(误伤+漏脱一起判)
    │   │   └── ConventionTriageController.java        # 场景六:Convention 静默不生效三路反查
    │   ├── mask/
    │   │   └── FieldMaskEngine.java                   # 公共件:字段判据表引擎(judged/shape/naive 三策略)
    │   ├── obs/
    │   │   ├── RegionChatModelConvention.java         # 公共件:正确姿势 Convention(增量覆写 + region 低基数标签)
    │   │   ├── DirectReadHandler.java                 # 公共件:直读 Handler(开关管不到的消费方,场景一/四)
    │   │   └── TagCaptureHandler.java                 # 公共件:抓标签 Handler(chat/tool 标签双快照,场景六)
    │   ├── stub/
    │   │   └── FakeChatModel.java                     # 公共件:剧本化桩模型(显式 Convention 与 OpenAiChatModel 同构)
    │   └── tool/
    │       ├── MedRecordTool.java                     # 公共件:用药记录查询(PHI 结果,场景一认领)
    │       ├── OverseasTicketTool.java                # 公共件:跨境工单查询(出境数据,场景四认领)
    │       └── DiagCodeTool.java                      # 公共件:故障码查询(纯文本结果,场景六认领)
    └── resources/
        └── application-test164.yaml                   # profile 配置(骨架节给出全文)
```

工程 pom.xml 全文（新建工程第一步；BOM 管理 Spring AI 2.0.0 全家桶版本）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>test</groupId>
    <artifactId>test164</artifactId>
    <version>1.0-SNAPSHOT</version>

    <!-- Boot 4.1 parent:统一依赖版本与 Java 21 编译基线,六个场景共用这一个工程 -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.0</version>
        <relativePath/>
    </parent>

    <properties>
        <java.version>21</java.version>
        <spring-ai.version>2.0.0</spring-ai.version>
    </properties>

    <!-- Spring AI BOM:2.0.0 全家桶版本管理,下面的依赖一律不写版本号 -->
    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <!-- WebFlux 栈:六个场景的 HTTP 出口全在这一个容器里(响应式栈,非 MVC) -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-webflux</artifactId>
        </dependency>
        <!-- Actuator:观测的钥匙——自动装配 ObservationRegistry,事件流水 Handler 才有真总线可听 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- Spring AI 客户端栈:ChatClient + advisor 链 + 桩模型所在 ChatModel SPI,BOM 管版本 -->
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 六个场景都是 HTTP 出口:打成可执行 jar 直接跑 Boot 应用 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

profile 配置全文（无关自动配置全部关掉，上下文才起得来；exclude 的类不在 classpath 时 Boot 静默忽略，不报错）：

```yaml
server:
  port: 0        # 随机端口:启动日志出现 Netty started on port <端口> 后取实际值,禁止写死 8081(同机多 demo 不抢端口)
spring:
  autoconfigure:
    exclude:
      # 本 demo 不连数据库/Redis,也刻意不用真实模型供应商(模型由桩替身扮演)——
      # 把无关自动配置关掉,上下文才起得来;exclude 的类不在 classpath 时 Boot 静默忽略,不报错
      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration
      - org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
      - org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
      - org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
  ai:
    tools:
      observations:
        include-content: false   # 层 0 源头开关(默认就是 false,这里显式写出便于对照):它只管官方"注入组件"——
                                 # 自定义 Handler 直读 getToolCallResult() 不经此开关(场景四的实验正证这一点)
# 场景六:跨国车企按部署区域立 region 标签——区域是部署期常量,四问检查单全过(§4.11),低基数安全
test164:
  region: EU
```

启动类全文：

```java
// test/test164/ApplicationTest164.java —— 启动类:挂 profile test164,与 application-test164.yaml 逐字自洽
package test.test164;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication   // 组件扫描覆盖 test.test164 全部子包:config/controller/mask/obs/stub/tool 全被收进来
public class ApplicationTest164 {
    // main 只做两件事:挂 profile、启动——启动类里不写业务,可运行的最小入口就是最好的入口
    public static void main(String[] args) {
        // 用代码方式挂 profile 而非写进 yaml:profile 名与配置文件名互为镜像,谁也不会漏。
        // 这样 yaml 里的 server.port: 0 等键只在 test164 profile 生效,不污染同一工程里的其他 demo
        SpringApplication app = new SpringApplication(ApplicationTest164.class);
        app.setAdditionalProfiles("test164");
        app.run(args);
    }
}
```

**公共件（七组，六个场景共用的地基——装配必须一次编译通过，所以先于场景一次给全，各场景只认领其中一份）**

**件 1｜剧本化桩模型：`test164/stub/FakeChatModel.java`**。与 00/01/02/03 关同款：只覆写 ChatModel 唯一抽象方法 `call(Prompt)`（javap 实证）与 `getOptions()`，每轮 call 包一层 ChatModel 观测。本篇升级一处：观测包裹与 OpenAiChatModel sources 逐行同构——**显式 Convention 恒非空**（字段默认 Default + setter 换装，OpenAiChatModel L151/276-277 同款），这是场景六"三条静默路径"的复刻基础。

```java
// test/test164/stub/FakeChatModel.java —— 剧本化桩模型:替身替我们固定"模型行为",桩外全是真的
// 只覆写 ChatModel 唯一抽象方法 call(Prompt)(javap 实证 spring-ai-model 2.0.0)与 getOptions()。
// 与 00/01/02/03 关的队列剧本同款:控制器按场景把整份 ChatResponse 队列塞进来,按入队顺序逐轮消费。
// 本篇升级一处:观测包裹与 OpenAiChatModel sources 逐行同构——显式 Convention 恒非空
// (字段默认 Default + setter 换装,OpenAiChatModel L151/276-277 同款),这是场景六"三条静默路径"
// 的复刻基础:换 Convention = 换"装配期选中了谁"这个启动期事实,demo 把它变成可翻转的运行期变量。
package test.test164.stub;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationConvention;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.util.Assert;

public class FakeChatModel implements ChatModel {

    /** 注入容器里那支真 ObservationRegistry:桩发出的模型观测才进真总线,直读/抓标签 Handler 才收得到 */
    private final ObservationRegistry registry;

    /** Jackson 3 映射器:工具入参 JSON 由 record 序列化产出(线格式),不手写 JSON 字符串 */
    private final tools.jackson.databind.json.JsonMapper mapper = tools.jackson.databind.json.JsonMapper.builder().build();

    /** 剧本队列:控制器 scenario 前置 script(...),call 每进一轮弹一个;弹完兜底文字答复(防御) */
    private final Deque<ChatResponse> script = new ArrayDeque<>();

    /** 工具调用 id 计数器:多轮工具的 call id 逐个递增,协议层身份不重号(确定性演示数据) */
    private final AtomicInteger callSeq = new AtomicInteger();

    /** 显式 Convention:OpenAiChatModel 同构——字段默认 Default(装配解析出 Bean 就 setObservationConvention 换装) */
    private ChatModelObservationConvention observationConvention = new DefaultChatModelObservationConvention();

    /** registry 由装配方传入:桩自己不取 Bean,保持"可脱离容器单测"的纯度 */
    public FakeChatModel(ObservationRegistry registry) {
        this.registry = registry;
    }

    /** 与 OpenAiChatModel.setObservationConvention 同款:非空断言 + 整体换装(场景六实验用它翻转"装配选中了谁") */
    public void setObservationConvention(ChatModelObservationConvention convention) {
        Assert.notNull(convention, "observationConvention cannot be null");
        this.observationConvention = convention;
    }

    /** 设剧本:整份替换(先清再入队)——每个场景自带完整剧本,重复 curl 同一端点输出逐字相同 */
    public void script(List<ChatResponse> responses) {
        script.clear();
        script.addAll(responses);
    }

    /** 剧本件①:纯文字答复(直答轮/汇总轮共用) */
    public ChatResponse text(String content) {
        AssistantMessage message = new AssistantMessage(content);
        // 用量不在本篇场景的收集面里(那是 07 关指标的主题),metadata 留空、读取侧防御判空
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder().build());
    }

    /** 剧本件②:发一个零参 tool_calls 决定(参数线格式 = 空对象,由 record 序列化产出) */
    public ChatResponse toolCall(String toolName) {
        return toolCall(toolName, new EmptyArgs());
    }

    /** 剧本件②':发一个带参 tool_calls 决定——参数由调用方给 record,经映射器序列化成线格式 */
    public ChatResponse toolCall(String toolName, Object argsRecord) {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(
                // 四参构造(id/type/name/arguments):arguments 必须是合法 JSON,工具执行器要反序列化它
                "call_" + String.format("%04d", callSeq.incrementAndGet()), "FUNCTION", toolName,
                mapper.writeValueAsString(argsRecord));
        AssistantMessage decision = AssistantMessage.builder()
                .content("")                       // 工具轮 content 是空串:协议层的正常表现(00 关实测)
                .toolCalls(List.of(call))
                .build();
        return new ChatResponse(List.of(new Generation(decision)), ChatResponseMetadata.builder().build());
    }

    /** 桩模型的唯一行为入口:每进一次 call 就是一轮 LLM 往返,观测包裹写在 call 里与 OpenAiChatModel 同构 */
    @Override
    public ChatResponse call(Prompt prompt) {
        ChatModelObservationContext obsContext = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("fake")                     // 标签里的供应商位:桩就是桩,如实叫 fake
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                // 首参 = 显式 Convention(恒非空:OpenAiChatModel sources 同款)——全局通道因此不参与,
                // 这正是"把 Convention 挂 registry 全局通道对 Spring AI 观测是死通道"的复刻基础(§4.13 事故③路径②)
                .observation(this.observationConvention, new DefaultChatModelObservationConvention(),
                        () -> obsContext, this.registry)
                .observe(() -> {
                    ChatResponse response = nextScripted();
                    obsContext.setResponse(response);  // 响应侧信息 stop 前写入,与真模型行为一致
                    return response;
                });
        return obsContext.getResponse();
    }

    /** 返回可装工具的选项基座:ChatClient 组装请求时以它为底座 mutate,defaultTools 的工具回调
     *  才会被并进 ToolCallingChatOptions,工具循环顾问(ToolCallingAdvisor)才接管执行 */
    @Override
    public ChatOptions getOptions() {
        return DefaultToolCallingChatOptions.builder().build();
    }

    /** 弹剧本:队列为空时兜底一条文字答复——防御性出口,正常场景剧本永远先于请求就位 */
    private ChatResponse nextScripted() {
        ChatResponse next = script.poll();
        if (next != null) {
            return next;
        }
        return text("（剧本已耗尽，桩兜底答复）");
    }

    /** 零参工具的入参契约 record:序列化产物就是空对象线格式 */
    public record EmptyArgs() {
    }
}
```

**件 2｜Agent 装配：`test164/config/AgentStackConfig.java`**。桩是容器里唯一的 ChatModel Bean（yaml 已排除 OpenAI 自动配置）；Convention 装配行与 OpenAiChatAutoConfiguration sources L64/L89 逐行同构——`ObjectProvider<ChatModelObservationConvention>` 按领域接口取 Bean，`ifAvailable` 才换装：容器里的 `RegionChatModelConvention`（件 5）由此上岗，"装配期选中了谁"由此决定。

```java
// test/test164/config/AgentStackConfig.java —— Agent 装配:桩模型 Bean + 架在桩上的 ChatClient + 三个行业工具
// 客户端栈(advisor 链、消息封装、工具循环)全是真的,只有"模型行为"由桩扮演。
// Convention 装配行与 OpenAiChatAutoConfiguration sources L64/L89 逐行同构:
// ObjectProvider<ChatModelObservationConvention> 按领域接口取 Bean,ifAvailable 才换装——
// 类型不符(只 implements ObservationConvention)取不到,默认 Convention 继续上岗(§4.13 事故③路径①的机制)。
package test.test164.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.observation.ChatModelObservationConvention;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test164.stub.FakeChatModel;
import test.test164.tool.DiagCodeTool;
import test.test164.tool.MedRecordTool;
import test.test164.tool.OverseasTicketTool;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class AgentStackConfig {

    /** Jackson 3 映射器:全工程共用一支——工具返回 JSON、脱敏引擎读写全走它(线格式由序列化产出) */
    @Bean
    public JsonMapper jsonMapper() {
        return JsonMapper.builder().build();
    }

    /** 桩是本应用唯一的 ChatModel Bean:yaml 已排除 OpenAI 自动配置,容器里不存在真实供应商——
     *  "零真实 LLM 调用"是结构保证,不靠自觉。Convention 装配与 OpenAiChatAutoConfiguration 同构:
     *  容器里有 ChatModelObservationConvention 类型 Bean(本工程 = RegionChatModelConvention)则换装,
     *  没有/类型不符则桩保持 Default——"装配期选中了谁"由此决定(场景六用它做三路对照实验) */
    @Bean
    public FakeChatModel fakeChatModel(ObservationRegistry registry,
            ObjectProvider<ChatModelObservationConvention> conventionProvider) {
        FakeChatModel stub = new FakeChatModel(registry);
        conventionProvider.ifAvailable(stub::setObservationConvention);   // autoconfigure sources L89 同款
        return stub;
    }

    /** ChatClient 架在桩上:registry 挂进客户端观测与工具观测,工具循环顾问
     *  (ToolCallingAdvisor,链上自动注册的唯一 ToolAdvisor)拿观测版 manager 执行 @Tool 并发工具观测 */
    @Bean
    public ChatClient chatClient(FakeChatModel stub, ObservationRegistry registry, JsonMapper mapper) {
        ToolCallingManager manager = ToolCallingManager.builder()
                .observationRegistry(registry)     // 工具观测(spring.ai.tool)从这里发进真总线
                .build();
        return ChatClient.builder(stub, registry, null, null,
                        ToolCallingAdvisor.builder().toolCallingManager(manager))
                // 三件工具一次挂齐:场景一 medRecord / 场景四 overseasTicket / 场景六 diagCode
                .defaultTools(ToolCallbacks.from(new MedRecordTool(mapper),
                        new OverseasTicketTool(mapper), new DiagCodeTool()))
                .build();
    }

}
```

**件 3｜容器级层 1 脱敏 Filter：`test164/config/MaskingObservationFilterConfig.java`**。§4.3 范式的生产形态：Jackson 解析后按字段白名单重建（决策 3），`setToolCallResult` 在 stop 中段改写一次——直读 Handler、抓标签 Handler、未来的 SSE 推送/审计 Handler 全部拿到同一份脱敏后内容；非 JSON 结果跳过（白名单重建的前提是结构化）。

```java
// test/test164/config/MaskingObservationFilterConfig.java —— 容器级层 1 脱敏 Filter:stop 前一次改写,处处生效
// 本工程所有走真总线的工具观测都过这一道(§4.3 范式):Filter 在所有 Handler 的 stop 消费前,
// 把 JSON 结果按字段判据表重建一遍(setToolCallResult 改写)——直读 Handler、抓标签 Handler、
// 未来的 SSE 推送/审计 Handler 全部拿到同一份脱敏后内容。非 JSON 结果(如场景六的纯文本)不在处理范围。
package test.test164.config;

import io.micrometer.observation.ObservationFilter;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import test.test164.mask.FieldMaskEngine;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class MaskingObservationFilterConfig {

    /** Filter 是否已动手的状态键:消费方可从 Context 里读它判断"这份结果过没过层 1"(put 进状态袋,§4.3 规格表) */
    public static final String MASK_APPLIED = "mask.filter.applied";

    /** 层 1 收口点:原地改写 + 返回同一实例(§4.3 最常用形态;返回新实例 = 后续管线拿到的是另一个 Context,坑) */
    @Bean
    public ObservationFilter piiMaskingFilter(JsonMapper mapper) {
        return context -> {
            if (context instanceof ToolCallingObservationContext tc) {
                String result = tc.getToolCallResult();
                // 只处理 JSON 结果:非 JSON(纯文本工具)跳过——白名单重建的前提是"结构化"(§4.3 决策 3)
                if (result != null && result.trim().startsWith("{")) {
                    tc.setToolCallResult(FieldMaskEngine.judged(result, mapper));
                    context.put(MASK_APPLIED, true);
                }
            }
            return context;   // 必须返回同一实例:Filter 链与 Handler 拿到的才是同一个 Context
        };
    }
}
```

**件 4｜字段判据表引擎：`test164/mask/FieldMaskEngine.java`**。§4.12 判据表的可执行版：`judged`（按字段名分级处置，正解）、`shape`（按值形状盲扫，事故②反面教材）、`naive`（整体全脱，脱过头事故）三条策略一台机器——场景二让它们同场对照，场景五拿它们过回归门禁。

```java
// test/test164/mask/FieldMaskEngine.java —— 字段判据表脱敏引擎:三条策略一台机器,输出可逐字对照
// judged(判据表) = §4.12 的正解:按字段名分级处置——直接标识符必脱,关联键/业务字段保留(排障生命线);
// shape(值形状盲扫) = §4.13 事故②的反面教材:正则按"11 位数字当手机号"扫全串,误伤 11 位工单/保单号、
//                    漏掉不匹配形状的真 PII(姓名/18 位证件号)——两头都输;
// naive(整体全脱) = §4.12"脱过头"事故:连关联键一起没了,trace 关联不上业务单,排障时间翻倍。
// 场景二(保单三策略对照)、场景五(回归门禁)共用本引擎;场景一/四的容器 Filter 走 judged 同一条代码路径。
package test.test164.mask;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

public final class FieldMaskEngine {

    /** 判据表第一行"直接标识符"字段名清单:按字段名判,不按值形状扫(名字清单是部署期常量,白名单可评审) */
    private static final Set<String> DIRECT_IDENTIFIERS = Set.of(
            "patientName", "holderName", "customerName",   // 人名三类(患者/投保人/客户)
            "phone", "idCardNo", "email");                 // 通讯与证件

    /** 工具类不实例化:纯函数入口,三策略都是无状态静态方法 */
    private FieldMaskEngine() {
    }

    /** 策略一 naive:整体全脱——演示"脱过头":连保单号关联键一起没,排障断链 */
    public static final String NAIVE_WHOLE_MASKED = "[整体脱敏]";

    /** 策略二 shape:按值形状盲扫——"连续 11 位数字"当手机号打码;\\b 词边界让 18 位证件号恰好漏网 */
    public static String shape(String raw) {
        return raw.replaceAll("\\b\\d{11}\\b", "****");
    }

    /** 策略三 judged:按字段名走判据表——直接标识符脱,其余字段(关联键/金额/结论)原样保留 */
    public static String judged(String json, JsonMapper mapper) {
        // 读成 LinkedHashMap:Jackson 3 把 JSON object 反序列化成 Map——保持字段顺序,重建后才逐字节可复现
        Map<String, Object> fields = mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
        });
        Map<String, Object> masked = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            // 只脱"直接标识符清单里的字符串字段"——关联键(policyNo/orderNo)、金额、自由文本不在清单,原样保留
            if (DIRECT_IDENTIFIERS.contains(key) && value instanceof String s) {
                masked.put(key, maskByStyle(key, s));
            }
            else {
                masked.put(key, value);
            }
        }
        return mapper.writeValueAsString(masked);
    }

    /** judged 的单字段版:场景五回归门禁按 case 逐字段喂——与 judged(JSON) 走同一个 maskByStyle */
    public static String judgedValue(String field, String value) {
        if (DIRECT_IDENTIFIERS.contains(field)) {
            return maskByStyle(field, value);
        }
        return value;
    }

    /** 按字段名选掩码样式:样式本身也是判据表的一部分(留首尾几位是排障/对账的最小可读性) */
    private static String maskByStyle(String field, String value) {
        return switch (field) {
            case "phone" -> value.substring(0, 3) + "****" + value.substring(value.length() - 4);
            case "idCardNo" -> value.substring(0, 6) + "********" + value.substring(value.length() - 4);
            case "email" -> value.charAt(0) + "****" + value.substring(value.indexOf('@'));
            case "patientName", "holderName", "customerName" -> value.charAt(0) + "**";
            default -> "****";   // 清单扩充新字段时的保守兜底:全掩
        };
    }

    /** 场景五回归门禁的判卷规则:误伤 = 不该动的被改了;漏脱 = 该脱的原文还在——同一张测试的两面 */
    public static boolean passesGate(boolean mustMask, String raw, String masked) {
        return mustMask ? !masked.contains(raw) : masked.equals(raw);
    }

    /** 场景二"泄漏点"检测:脱敏后串里还找得到原文,即一个泄漏点(身份证/姓名逐个点数) */
    public static Map<String, Boolean> leakPoints(String maskedJson) {
        Map<String, Boolean> leaks = new HashMap<>();
        leaks.put("idCardNo", maskedJson.contains("110101199003077512"));
        leaks.put("holderName", maskedJson.contains("王秀兰"));
        return leaks;
    }
}
```

**件 5｜正确姿势的 Convention：`test164/obs/RegionChatModelConvention.java`**。§4.2 的 shift 范式换到行业现场：继承 Default* 只覆写 `getLowCardinalityKeyValues`（super 保住 gen_ai.* 默认标签再 `and` 追加），region 从部署环境读取——区域是部署期常量，§4.11 四问全过，低基数安全。

```java
// test/test164/obs/RegionChatModelConvention.java —— 场景六"正确姿势":领域接口 + 增量覆写的 region 标签 Convention
// 继承 Default* 只覆写关心的方法(super 保住 gen_ai.* 默认标签,再 and 追加)——§4.2 的 shift 范式换到行业现场。
// region 从部署环境读取:区域是部署期常量、可枚举、部署期不变——§4.11 四问检查单全过,低基数安全。
// 它是容器里唯一的 ChatModelObservationConvention Bean:AgentStackConfig 的 ObjectProvider 解析后换装到桩上。
package test.test164.obs;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RegionChatModelConvention extends DefaultChatModelObservationConvention {

    /** 部署区域标签值:yaml 键 test164.region(demo 默认 EU)——按部署实例定型,运行期从不新增取值 */
    private final String region;

    public RegionChatModelConvention(@Value("${test164.region:EU}") String region) {
        this.region = region;
    }

    /** 增量覆写:super 的 gen_ai.* 默认标签一个不丢,and 追加 region——推翻式重写会丢生态共识标签(§4.2 规格表) */
    @Override
    public KeyValues getLowCardinalityKeyValues(ChatModelObservationContext context) {
        return super.getLowCardinalityKeyValues(context).and(KeyValue.of("region", region));
    }
}
```

**件 6｜两个消费 Handler：`test164/obs/DirectReadHandler.java` 与 `test164/obs/TagCaptureHandler.java`**。直读 Handler 复刻生产里最常见的一类消费方（onStop 里 `getToolCallResult()` 一读了事）——场景一证"Filter 改写一次直读也拿脱敏值"、场景四证"层 0 开关管不到直读"；抓标签 Handler 把 chat/tool 两类观测的低基数标签在 stop 快照下来——场景六 expC 的机器断言全靠它。

```java
// test/test164/obs/DirectReadHandler.java —— 直读 Handler:不经过任何开关,直接读 Context 字段的消费方
// 它复刻的是生产里最常见的一类 Handler(审计/前端推送/自定义收集器):onStop 里 getToolCallResult() 一读了事。
// 场景一用它证"Filter 改写一次,直读 Handler 拿到的也是脱敏后值";场景四用它证"层 0 开关管不到直读"——
// 同一个 Handler,管道里有层 1 就拿脱敏值,没有层 1 就拿原文:层 1 是管道内唯一收口(§4.12 管辖边界)。
package test.test164.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

@Component
public class DirectReadHandler implements ObservationHandler<ToolCallingObservationContext> {

    /** 最近一次读到的工具结果初值占位:每个场景端点先 reset 再触发,读到谁就是谁(demo 单线程,无并发竞争) */
    private volatile String lastResult = "（尚未捕获）";

    /** 类型化认领:只认领工具观测——chat 观测从 Handler 旁边过,互不干扰(§2.5/§2.6 认领纪律) */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    /** stop 时字段已定型(Filter 已在中段改写):直读即终值——这正是"Handler 只读终值"的消费姿势 */
    @Override
    public void onStop(ToolCallingObservationContext context) {
        this.lastResult = String.valueOf(context.getToolCallResult());
    }

    /** 取走并复位:每个场景端点先取后读,重复 curl 输出逐字相同(与请求顺序、冷启动次数无关) */
    public String takeLastResult() {
        String seen = lastResult;
        lastResult = "（尚未捕获）";
        return seen;
    }
}
```

```java
// test/test164/obs/TagCaptureHandler.java —— 抓标签 Handler:把 chat/tool 两类观测的低基数标签快照存下来
// 场景六 expC 用它做机器断言:同一轮请求里,chat 观测带 region=EU(领域接口对上了)、
// tool 观测没有 region(chat 的 Convention 不认领工具 Context,supportsContext instanceof 路由)——
// "两类观测各持各的 Convention"从源码论断变成两个可对照的字符串。
package test.test164.obs;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

@Component
public class TagCaptureHandler implements ObservationHandler<Observation.Context> {

    /** 最近一次 chat 观测的标签快照:KeyValues.toString 渲染成 {k=v, ...} 形态(与 02 关账本同款) */
    private volatile String lastChatTags = "（无）";

    /** 最近一次 tool 观测的标签快照 */
    private volatile String lastToolTags = "（无）";

    /** 认领一切:抓标签 Handler 要同时看 chat 与 tool 两类,分类写在 onStop 的 instanceof 里 */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return true;
    }

    /** stop 时标签已由 Convention 注入完毕:此刻快照 = 消费方真实所见 */
    @Override
    public void onStop(Observation.Context context) {
        if (context instanceof ChatModelObservationContext) {
            this.lastChatTags = context.getLowCardinalityKeyValues().toString();
        }
        else if (context instanceof ToolCallingObservationContext) {
            this.lastToolTags = context.getLowCardinalityKeyValues().toString();
        }
    }

    /** 复位两个快照:每个场景端点先复位再触发,重复 curl 输出逐字相同 */
    public void reset() {
        lastChatTags = "（无）";
        lastToolTags = "（无）";
    }

    public String lastChatTags() {
        return lastChatTags;
    }

    public String lastToolTags() {
        return lastToolTags;
    }
}
```

**件 7｜行业工具三件套**（每个十余行、零业务逻辑，经 `ToolCallbacks.from(...)` 挂进 ChatClient 的 defaultTools）：场景一 `medRecord`（PHI 结果）、场景四 `overseasTicket`（出境数据）、场景六 `diagCode`（故意返回纯文本——演示层 1 Filter 的 JSON 边界）。

```java
// test/test164/tool/MedRecordTool.java —— 场景一:互联网医院用药随访,查"用药记录"的 PHI 工具
// 返回 JSON 里带患者姓名/手机号/身份证号——观测管道里绝不允许出现原文(层 1 Filter 负责收口)。
// 返回值线格式由 record + Jackson 序列化产出,不手拼 JSON 字符串(铁律);真实系统这串来自 HIS 查询结果。
package test.test164.tool;

import org.springframework.ai.tool.annotation.Tool;

import tools.jackson.databind.json.JsonMapper;

public class MedRecordTool {

    private final JsonMapper mapper;

    public MedRecordTool(JsonMapper mapper) {
        this.mapper = mapper;
    }

    /** 工具入参契约 record:患者编号——线格式 JSON 由桩的映射器序列化产出 */
    public record MedArgs(String patientId) {
    }

    /** 用药记录出参契约 record:前三个字段是直接标识符(判据表第一行),后三个是业务字段(保留) */
    public record MedRecord(String patientName, String phone, String idCardNo,
            String medication, String dosage, String followUpDate) {
    }

    @Tool(description = "按患者编号查询用药与随访记录")
    public String medRecord(MedArgs args) {
        // 演示数据定死:脱敏前后值可逐字对照;真实系统从 HIS 拉取后序列化
        MedRecord record = new MedRecord("陈建国", "13901234567", "310101196512045519",
                "阿莫西林胶囊", "0.25g 每日三次", "2026-11-28");
        return mapper.writeValueAsString(record);
    }
}
```

```java
// test/test164/tool/OverseasTicketTool.java —— 场景四:跨境电商跨境客服,查"工单详情"的出境数据工具
// 客户在欧盟:姓名/邮箱是直接标识符必脱,订单号是关联键必须保留(排障生命线,§4.12 判据表第 2 行)。
// 场景四用它做"层 0 开关管不到直读 Handler"与"层 1 收口"的正反对照。
package test.test164.tool;

import org.springframework.ai.tool.annotation.Tool;

import tools.jackson.databind.json.JsonMapper;

public class OverseasTicketTool {

    private final JsonMapper mapper;

    public OverseasTicketTool(JsonMapper mapper) {
        this.mapper = mapper;
    }

    /** 工具入参契约 record:跨境工单号 */
    public record TicketArgs(String ticketNo) {
    }

    /** 工单出参契约 record:姓名/邮箱必脱,订单号保留,留言是业务自由文本(本 demo 不含 PII,保留) */
    public record CareTicket(String customerName, String email, String orderNo, String message) {
    }

    @Tool(description = "按工单号查询跨境客服工单详情")
    public String overseasTicket(TicketArgs args) {
        // 演示数据定死:层 1 Filter 过一遍后 = {"customerName":"L**","email":"l****@carexport.eu",
        // "orderNo":"CB-88231","message":"请周二上午回电跟进清关进度"}——订单号在,可反查
        CareTicket ticket = new CareTicket("Lukas Meyer", "lukas.wong@carexport.eu",
                "CB-88231", "请周二上午回电跟进清关进度");
        return mapper.writeValueAsString(ticket);
    }
}
```

```java
// test/test164/tool/DiagCodeTool.java —— 场景六:跨国车企远程诊断,查"故障码处置建议"的工具
// 故意返回纯文本(非 JSON):容器层 1 Filter 的 JSON 白名单重建跳过它——顺带演示 Filter 的处理边界。
// 场景六 expC 用它发一次工具观测,对照 chat 观测的 region 标签:chat 的 Convention 管不到工具观测。
package test.test164.tool;

import org.springframework.ai.tool.annotation.Tool;

public class DiagCodeTool {

    /** 工具入参契约 record:车架号(VIN)——工具观测的高基数参数里,vin 不在本 demo 的收集面 */
    public record DiagArgs(String vin) {
    }

    @Tool(description = "按车架号查询故障码与处置建议")
    public String diagCode(DiagArgs args) {
        // 纯文本结果:层 1 Filter 只处理 JSON,原样通过——观测记录与业务返回一致,无需脱敏
        return "故障码 P0301：三缸失火，建议检查火花塞与点火线圈";
    }
}
```


**场景一：互联网医院·用药随访——层 1 脱敏收口，直读 Handler 也拿脱敏值**

**业务现场**：随访 Agent 按患者编号查用药记录，工具返回的 JSON 里姓名/手机号/身份证号俱全——观测管道要留痕（排障要复现参数与结果），但 PHI（受保护健康信息）进了 trace 就等于进了 APM、跨团队看板和数仓导出，而 trace 的留存期常配 30 天以上、消费面比业务库还宽。**痛点**：让每个 Handler 各自脱敏 = 每个消费方各脱一遍还可能漏；指望 `log-prompt=false`/`include-content=false` 兜底 = 管不住直读字段的消费方（§4.12 管辖边界，场景四机器实证）。**落点**：层 1 Filter（§4.3）——Jackson 解析后按字段白名单重建（§4.3 决策 3 的生产形态），`setToolCallResult` 改写一次，直读 Handler 也拿到脱敏后值。**设计要点**：掩码样式按字段名选（姓名留首字、手机号留 3+4、证件号留 6+4）——留尾码是排障对账的最小可读性；`answer`（业务面）与 `observedByDirectReadHandler`（观测面）同场对照，两层分离看得见。

先看脱敏的落点时序（这张图回答"谁看见原文、谁看见脱敏值"）：

```mermaid
sequenceDiagram
    participant T as 工具 medRecord
    participant C as 观测 Context(字段)
    participant F as 层 1 Filter(stop 中段)
    participant H as 直读 Handler(onStop)
    participant M as 模型第 2 轮(业务面)
    T->>C: setToolCallResult(原文 JSON:陈建国/13901234567/3101...)
    F->>C: Jackson 白名单重建→setToolCallResult(脱敏 JSON:陈**/139****4567)
    H->>C: 读 getToolCallResult()→拿到的是脱敏后
    M->>M: 工具原始返回照常喂回模型(answer 里仍是陈建国)
    Note over C,M: Filter 只改观测记录,不动业务数据流——业务面/观测面分离
```

这张图读完应得出：Filter 的改写发生在所有 Handler 的 stop 消费之前——管道内没有人在原文这一层消费；而模型第二轮拿到的是工具原始返回，业务数据流一毫秒都没被观测层碰。

场景一的端点全文：

```java
// test/test164/controller/HospitalFollowupController.java —— 场景一:互联网医院用药随访——层 1 脱敏的机器证据
// 一轮工具调用:直读 Handler 在 stop 读到的结果 = Filter 改写后的脱敏 JSON(机器断言 maskedConfirmed);
// 桩剧本里的答复是"业务面"——模型第二轮拿到的仍是工具原始返回(Filter 只改观测记录,不改业务数据流)。
package test.test164.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test164.obs.DirectReadHandler;
import test.test164.stub.FakeChatModel;
import test.test164.tool.MedRecordTool;

@RestController
@RequestMapping("/test164")
public class HospitalFollowupController {

    private final ChatClient client;
    private final FakeChatModel model;
    private final DirectReadHandler directReadHandler;

    public HospitalFollowupController(ChatClient client, FakeChatModel model, DirectReadHandler directReadHandler) {
        this.client = client;
        this.model = model;
        this.directReadHandler = directReadHandler;
    }

    @GetMapping("/care/hospital-followup")
    public Map<String, Object> hospitalFollowup() {
        // 复位直读 Handler:重复 curl 输出逐字相同
        directReadHandler.takeLastResult();

        // 一轮工具的标准剧本:第 1 轮模型发 tool_calls 查用药,第 2 轮汇总——答复是"业务面"(模型见原文)
        model.script(List.of(
                model.toolCall("medRecord", new MedRecordTool.MedArgs("P-1024")),
                model.text("陈建国的用药记录已核对：阿莫西林胶囊 0.25g 每日三次，随访已约 2026-11-28")));
        String answer = client.prompt().user("P-1024 的用药与随访安排帮我看一下").call().content();

        // 机器证据:直读 Handler 在 stop 读到的字符串——层 1 Filter 已在中段把 JSON 按白名单重建过
        String observed = directReadHandler.takeLastResult();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answer", answer);
        body.put("observedByDirectReadHandler", observed);
        body.put("maskedConfirmed", observed.contains("陈**") && observed.contains("139****4567"));
        body.put("rawNeverSeenByPipeline", !observed.contains("陈建国") && !observed.contains("13901234567"));
        body.put("lesson", "Filter 只改观测记录——answer 里仍有原文(业务面),管道里只有脱敏值(观测面)");
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test164/care/hospital-followup"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"answer":"陈建国的用药记录已核对：阿莫西林胶囊 0.25g 每日三次，随访已约 2026-11-28","observedByDirectReadHandler":"{\"patientName\":\"陈**\",\"phone\":\"139****4567\",\"idCardNo\":\"310101********5519\",\"medication\":\"阿莫西林胶囊\",\"dosage\":\"0.25g 每日三次\",\"followUpDate\":\"2026-11-28\"}","maskedConfirmed":true,"rawNeverSeenByPipeline":true,"lesson":"Filter 只改观测记录——answer 里仍有原文(业务面),管道里只有脱敏值(观测面)"}
```

判读要点：

1. **`maskedConfirmed=true`、`rawNeverSeenByPipeline=true`**——直读 Handler 在 stop 读到的 JSON 已是 `陈**`/`139****4567`/`310101********5519`：它自己没做任何脱敏，改写发生在 Filter（所有 Handler stop 消费前的最后一道口，§4.3）——"脱敏收口在 Filter，消费方只读终值"的机器证据；
2. **`answer` 里仍是"陈建国"**——模型第二轮拿到的是工具原始返回：Filter 只改观测记录，不动业务数据流。想让模型也只看脱敏值？那是工具实现层（业务面）的脱敏工序，与观测面脱敏是两道独立的工序，别混为一谈；
3. **容器 Filter 只处理 JSON 结果**（`result` 以 `{` 开头才动手）——场景六的纯文本工具 `diagCode` 会原样通过：白名单重建的前提是"结构化"（§4.3 决策 3 的正道），正则盲扫的反面教材在场景二/五；
4. **掩码样式本身也在判据表评审范围内**——留首字/留 3+4/留 6+4 是"脱而不废"的最小可读性，全掩成 `****` 与场景二的 naive 全脱只有一步之遥。


**场景二：人寿保险·智能核保——三条脱敏策略一台机器对照（双向代价）**

**业务现场**：核保 Agent 查保单核保结论，结果里保单号是审计与排障的关联键，投保人姓名/证件号是直接标识符——合规团队在争论"到底脱多狠"：有主张全部打码的，有主张上正则扫数字的，有主张按字段分级处置的。**痛点**：§4.12 讲了脱敏失误是**双向**的（脱过头 = 排障断链，脱不够 = PII 落管道），但"双向代价"停留在文字层，评审会上谁也说服不了谁。**落点**：字段判据表机器版（§4.12）——三条策略各起一条裸 Registry 管道（各自挂一条策略 Filter + 一个 stop 读终值的 Handler），同一条保单 JSON 流过去，`linkBack`（关联键保命）与泄漏点当场出数。**设计要点**：三条管道唯一的差异点是 Filter 里的策略——差异全部来自脱敏策略本身，对照才成立；保单号故意取 11 位数字（`90123456789`），正好是"11 位数字当手机号"盲扫规则的误伤靶子。

场景二的端点全文（裸 Registry 实验台：与 02 关场景五/六同款方法论，机制结论与真总线同时成立）：

```java
// test/test164/controller/ClaimLinkageController.java —— 场景二:保险核保——三条脱敏策略一台机器对照(双向代价)
// 各起 ObservationRegistry.create() 独立小总线(与 02 关场景五/六同款方法论),各自挂一条策略 Filter
// + 一个 stop 读终值的 Handler:同一条保单 JSON 流过三条管道,机器断言 linkBack(关联键保命)与泄漏点。
package test.test164.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.observation.Observation;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test164.mask.FieldMaskEngine;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/test164")
public class ClaimLinkageController {

    /** 演示保单:保单号恰好 11 位数字(值形状盲扫的"误伤靶子"),证件号 18 位(盲扫的"漏网鱼") */
    private static final String POLICY_NO = "90123456789";

    private final JsonMapper mapper;

    public ClaimLinkageController(JsonMapper mapper) {
        this.mapper = mapper;
    }

    /** 核保结论出参契约 record:保单号=关联键(保留),姓名/证件号=直接标识符(必脱),金额/结论=业务字段(保留) */
    public record ClaimRecord(String policyNo, String holderName, String idCardNo,
            String insuredAmount, String decision) {
    }

    /** 工具入参契约 record:查询保单号 */
    public record QueryArgs(String policyNo) {
    }

    /** inputSchema 骨架 record:实验台 ToolDefinition 的 schema 由它序列化产出,不手拼 JSON 字符串 */
    public record SchemaBone(String type) {
    }

    @GetMapping("/compliance/claim-linkage")
    public Map<String, Object> claimLinkage() {
        // 原始结果:与真实工具返回同构(线格式由序列化产出)
        String raw = mapper.writeValueAsString(new ClaimRecord(
                POLICY_NO, "王秀兰", "110101199003077512", "128000.00", "重疾险-标准体承保"));

        // 三条管道各跑一遍:策略不同,输入相同——差异全部来自脱敏策略本身
        Map<String, Object> naive = runPipeline("naive", raw);
        Map<String, Object> shape = runPipeline("shape", raw);
        Map<String, Object> judged = runPipeline("judged", raw);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rawResult", raw);
        body.put("naive", naive);
        body.put("shape", shape);
        body.put("judged", judged);
        body.put("lesson", "脱过头=排障断链,盲扫=误伤+漏脱两头输,判据表=关联键保命且零泄漏");
        return body;
    }

    /** 单条策略管道:裸 Registry + 策略 Filter + stop 读终值 Handler——Filter 改写发生在 Handler 读之前 */
    private Map<String, Object> runPipeline(String policy, String raw) {
        ObservationRegistry registry = ObservationRegistry.create();
        // 策略 Filter:stop 中段把工具结果按策略改写——三条管道唯一的差异点
        registry.observationConfig().observationFilter(context -> {
            if (context instanceof ToolCallingObservationContext tc && tc.getToolCallResult() != null) {
                tc.setToolCallResult(applyPolicy(policy, tc.getToolCallResult()));
            }
            return context;
        });
        List<String> seenAtStop = new ArrayList<>();
        // 消费 Handler:stop 读终值——它拿到什么,审计/排障就拿到什么
        registry.observationConfig().observationHandler(new ObservationHandler<ToolCallingObservationContext>() {
            @Override
            public boolean supportsContext(Context c) {
                return c instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStop(ToolCallingObservationContext c) {
                seenAtStop.add(c.getToolCallResult());
            }
        });

        // 实验台工具观测:与 DefaultToolCallingManager 发出的同构(toolDefinition + 参数 + stop 前回填结果)
        ToolCallingObservationContext tc = ToolCallingObservationContext.builder()
                .toolDefinition(ToolDefinition.builder()
                        .name("queryClaim").description("按保单号查询核保结论")
                        .inputSchema(mapper.writeValueAsString(new SchemaBone("object")))
                        .build())
                .toolCallId("call_0001")
                .toolCallArguments(mapper.writeValueAsString(new QueryArgs(POLICY_NO)))
                .build();
        Observation.createNotStarted("spring.ai.tool", () -> tc, registry)
                .observe(() -> {
                    tc.setToolCallResult(raw);   // 恒 setToolCallResult:Manager 执行完工具的固定动作(sources 实证)
                    return raw;
                });

        // 机器断言:Handler 读到的终值——关联键还在吗(按保单号反查 trace 能不能成)、原文漏了几处
        String after = seenAtStop.get(seenAtStop.size() - 1);
        boolean linkBack = after.contains("\"policyNo\":\"" + POLICY_NO + "\"");
        Map<String, Boolean> leaks = FieldMaskEngine.leakPoints(after);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resultAfter", after);
        out.put("linkBackByPolicyNo", linkBack);
        out.put("idCardNoLeak", leaks.get("idCardNo"));
        out.put("holderNameLeak", leaks.get("holderName"));
        out.put("verdict", switch (policy) {
            case "naive" -> "脱过头:证件号没漏,但保单号也没了——trace 关联不上业务单,排障断链";
            case "shape" -> "误伤+漏脱:11 位保单号被打码,18 位证件号与姓名漏网——两头都输(§4.13 事故②)";
            default -> "正解:保单号保留可反查,姓名/证件号已脱,零泄漏";
        });
        return out;
    }

    /** 策略分发:naive 整体掩 / shape 值形状盲扫 / judged 字段判据表(与容器层 1 Filter 同一条代码路径) */
    private String applyPolicy(String policy, String raw) {
        return switch (policy) {
            case "naive" -> FieldMaskEngine.NAIVE_WHOLE_MASKED;
            case "shape" -> FieldMaskEngine.shape(raw);
            default -> FieldMaskEngine.judged(raw, mapper);
        };
    }
}
```

```bash
curl -s "http://localhost:$PORT/test164/compliance/claim-linkage"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"rawResult":"{\"policyNo\":\"90123456789\",\"holderName\":\"王秀兰\",\"idCardNo\":\"110101199003077512\",\"insuredAmount\":\"128000.00\",\"decision\":\"重疾险-标准体承保\"}","naive":{"resultAfter":"[整体脱敏]","linkBackByPolicyNo":false,"idCardNoLeak":false,"holderNameLeak":false,"verdict":"脱过头:证件号没漏,但保单号也没了——trace 关联不上业务单,排障断链"},"shape":{"resultAfter":"{\"policyNo\":\"****\",\"holderName\":\"王秀兰\",\"idCardNo\":\"110101199003077512\",\"insuredAmount\":\"128000.00\",\"decision\":\"重疾险-标准体承保\"}","linkBackByPolicyNo":false,"idCardNoLeak":true,"holderNameLeak":true,"verdict":"误伤+漏脱:11 位保单号被打码,18 位证件号与姓名漏网——两头都输(§4.13 事故②)"},"judged":{"resultAfter":"{\"policyNo\":\"90123456789\",\"holderName\":\"王**\",\"idCardNo\":\"110101********7512\",\"insuredAmount\":\"128000.00\",\"decision\":\"重疾险-标准体承保\"}","linkBackByPolicyNo":true,"idCardNoLeak":false,"holderNameLeak":false,"verdict":"正解:保单号保留可反查,姓名/证件号已脱,零泄漏"},"lesson":"脱过头=排障断链,盲扫=误伤+漏脱两头输,判据表=关联键保命且零泄漏"}
```

判读要点：

1. **naive 全脱 = 脱过头**：`idCardNoLeak=false` 但 `linkBackByPolicyNo=false`——"证件号没漏"的代价是保单号也死了：按保单号反查 trace 这条排障生命线断掉。§4.12 判据表"关联键 = 排障的生命线，全脱就是脱过头事故"的机器版；
2. **shape 盲扫两头都输**：11 位保单号 `90123456789` 恰好长得像手机号被打码（误伤），18 位证件号与姓名不匹配"11 位数字"这个形状、原样漏网（漏脱）——`idCardNoLeak=true`、`holderNameLeak=true` 同时成立。同一把尺子，误伤与漏脱一起发生：这正是事故②"规则只有形状黑名单、没有字段白名单"的结构缺陷；
3. **judged 判据表两头都对**：按字段名处置——`policyNo` 保留可反查、`王**`/`110101********7512` 已脱、金额与核保结论原样——`linkBackByPolicyNo=true` 且双 leak=false；
4. **脱敏收口在 Filter、策略可替换**的架构位置价值：三条管道消费 Handler 读到的终值不同，改策略 = 换一条 Filter，业务代码与消费方零改动（§4.3 范式的直接收益）；
5. **实验台口径**：手工 `ToolCallingObservationContext` 复刻 DefaultToolCallingManager 执行完工具恒 `setToolCallResult(...)` 的字段现实（sources 实证），裸 Registry 与 Boot 装配的 Registry 走同一套 SimpleObservation 机制——机制结论两边同时成立，且不污染容器里的其他场景。


**场景三：矿山安全·井下作业问答——四问检查单裁决器 + 连乘账 + 哈希实验**

**业务现场**：矿山安全问答 Agent 的平台组收到一批标签提案（班次/大区/矿井编号/实验分支/秒级时间戳……），想按矿聚合告警、按班次看故障分布。**痛点**：§4.11 把"可枚举"三个字钉成了四问检查单，但评审会上没人真拿着单子逐键过——"矿井编号加个哈希总行了吧"这类问题（哈希不降基数）每次都要重新解释一遍。**落点**：§4.11 的三个判据一次机器化——①四问检查单逐键裁决（每条 HIGH_GO 写明去处）；②序列数连乘账（混进一个高基数键的代价当场算清）；③哈希实验（哈希前后 distinct 计数相等）。**设计要点**：候选键的四个布尔就是四问的答案，裁决逻辑 = 四问按 ①→④ 顺序问、第一问不过即出局——与 §4.11 表格"不合格时的去处"逐行对应。

场景三的端点全文（纯判据逻辑，无观测依赖，确定性天然）：

```java
// test/test164/controller/TagReviewController.java —— 场景三:矿山安全问答——四问检查单裁决器 + 连乘账 + 哈希实验
// 把 §4.11"低基数红线"的三个判据一次机器化:①四问检查单逐键裁决;②序列数连乘账(加一个高基数键的代价);
// ③哈希不降基数实证(userId 哈希前后 distinct 相同——哈希解决"不可识别",不解决"基数")。
package test.test164.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test164")
public class TagReviewController {

    /** 候选标签提案 record:四个布尔 = 四问检查单的四个检查问(§4.11 表格的代码化) */
    public record TagCandidate(String tag, boolean domainClosed, boolean boundedSmall,
            boolean newOnlyAtDeploy, boolean aggregationNeeded) {
    }

    @GetMapping("/safety/tag-review")
    public Map<String, Object> tagReview() {
        // 平台组收到的七条提案:三个低基数合格、三个高基数禁区、一个分桶范例——逐键过四问
        List<TagCandidate> candidates = List.of(
                new TagCandidate("shift", true, true, true, true),            // 班次 3 值:教科书级低基数(§4.2)
                new TagCandidate("region", true, true, true, true),           // 大区 4 值:部署期定型
                new TagCandidate("docType", true, true, true, true),          // 文档类型:docId 散列成类(§4.11 分流表)
                new TagCandidate("hourOfDay", true, true, true, true),        // 0-23:取整/分桶后的产物(四问②的去处)
                new TagCandidate("mineId", false, false, false, true),        // 矿井编号:运行期新增矿井,值域不闭合
                new TagCandidate("abBranch", true, true, false, true),        // 实验分支:运行期动态开分支(四问③不过)
                new TagCandidate("exactSecondTs", false, false, false, true)); // 秒级时间戳:无限取值(高基数禁区)

        // 逐键裁决:四问按 ①→④ 顺序问,第一问不过即出局——出局键写明去处(与 §4.11 表格"不合格时的去处"对应)
        List<Map<String, String>> verdicts = new ArrayList<>();
        for (TagCandidate c : candidates) {
            Map<String, String> v = new LinkedHashMap<>();
            v.put("tag", c.tag());
            if (!c.domainClosed()) {
                v.put("verdict", "HIGH_GO");
                v.put("where", "高基数通道(span 属性/日志)——值域不闭合,运行期才诞生新值(四问①)");
            }
            else if (!c.boundedSmall()) {
                v.put("verdict", "HIGH_GO");
                v.put("where", "取整/分桶后再进(hourOfDay 就是范例),或只进日志(四问②)");
            }
            else if (!c.newOnlyAtDeploy()) {
                v.put("verdict", "HIGH_GO");
                v.put("where", "实验名做白名单标签,分支 id 进高基数(四问③:新值只在部署期出现)");
            }
            else if (!c.aggregationNeeded()) {
                v.put("verdict", "HIGH_GO");
                v.put("where", "高基数通道即可——只是想「出事能查到」,不是要按它聚合告警(四问④)");
            }
            else {
                v.put("verdict", "LOW_OK");
                v.put("where", "低基数标签(可进指标分维聚合)");
            }
            verdicts.add(v);
        }

        // 连乘账:基线三键(env 3 值 × region 4 值 × shift 3 值 = 36 条序列)的安全区,
        // 混进 mineId(1200 个矿井)直接 1200 倍——§4.11"数量级账"的机器版
        int before = 3 * 4 * 3;
        int mineIdValues = 1200;
        int after = before * mineIdValues;

        // 哈希实验:8 个 userId 哈希前后 distinct 计数——哈希不降基数(§4.11 一问自查的机器版)
        List<String> userIds = List.of("u-001", "u-002", "u-003", "u-004", "u-005", "u-006", "u-007", "u-008");
        Set<String> rawDistinct = new LinkedHashSet<>(userIds);
        Set<String> hashedDistinct = new LinkedHashSet<>();
        for (String id : userIds) {
            hashedDistinct.add(sha256Short(id));
        }

        // 连乘账的输出桶:LinkedHashMap 保序(JSON 键序跨冷启动漂移是已知坑,Map.of 禁用于输出)
        Map<String, Object> series = new LinkedHashMap<>();
        series.put("base", "env(3)×region(4)×shift(3)");
        series.put("before", before);
        series.put("afterWithMineId", after);
        series.put("multiplier", after / before);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("verdicts", verdicts);
        body.put("series", series);
        Map<String, Object> hash = new LinkedHashMap<>();
        hash.put("rawDistinct", rawDistinct.size());
        hash.put("hashedDistinct", hashedDistinct.size());
        hash.put("hashNoReduceCardinality", hashedDistinct.size() == rawDistinct.size());
        hash.put("note", "哈希解决'不可识别',不解决'基数'——TSDB 负担一个没少(§4.11 一问自查)");
        body.put("hash", hash);
        return body;
    }

    /** SHA-256 前 16 个 hex 字符:哈希演示只需"取值个数不变"这一事实,截短即可 */
    private String sha256Short(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed).substring(0, 16);
        }
        catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
```

```bash
curl -s "http://localhost:$PORT/test164/safety/tag-review"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"verdicts":[{"tag":"shift","verdict":"LOW_OK","where":"低基数标签(可进指标分维聚合)"},{"tag":"region","verdict":"LOW_OK","where":"低基数标签(可进指标分维聚合)"},{"tag":"docType","verdict":"LOW_OK","where":"低基数标签(可进指标分维聚合)"},{"tag":"hourOfDay","verdict":"LOW_OK","where":"低基数标签(可进指标分维聚合)"},{"tag":"mineId","verdict":"HIGH_GO","where":"高基数通道(span 属性/日志)——值域不闭合,运行期才诞生新值(四问①)"},{"tag":"abBranch","verdict":"HIGH_GO","where":"实验名做白名单标签,分支 id 进高基数(四问③:新值只在部署期出现)"},{"tag":"exactSecondTs","verdict":"HIGH_GO","where":"高基数通道(span 属性/日志)——值域不闭合,运行期才诞生新值(四问①)"}],"series":{"base":"env(3)×region(4)×shift(3)","before":36,"afterWithMineId":43200,"multiplier":1200},"hash":{"rawDistinct":8,"hashedDistinct":8,"hashNoReduceCardinality":true,"note":"哈希解决'不可识别',不解决'基数'——TSDB 负担一个没少(§4.11 一问自查)"}}
```

判读要点：

1. **七条提案四问裁决**：`shift`/`region`/`docType`/`hourOfDay` 过（`LOW_OK`），`mineId`（运行期新增矿井、值域不闭合）与 `exactSecondTs`（无限取值）四问①出局，`abBranch` 四问③出局（运行期动态开分支）——每条 `HIGH_GO` 都写明去处，评审从"感觉不安全"变成"按单子走"；
2. **连乘账 36→43200（1200 倍）**：`env(3)×region(4)×shift(3)` 本是几百条序列的安全区，混进一个 1200 取值的 `mineId` 直接千倍级——§4.11"序列数 = 各标签取值数连乘"的数量级账不用再心算，混进两个高基数键就是两个乘数相乘；
3. **`hashNoReduceCardinality=true`**：8 个 userId 经 SHA-256 哈希后 distinct 仍是 8——哈希解决"不可识别"，不解决"基数"，TSDB 负担一个没少：§4.11 一问自查的机器答案；
4. **`hourOfDay` 的 `LOW_OK` 顺便演示了四问②的"去处"**：秒级时间戳（`exactSecondTs`）取整/分桶成 0-23 小时就能进——"取整/分桶后再进"不是口号，是候选键换一个形态重新过四问。


**场景四：跨境电商·多语客服——层 0 管辖边界实验 + 层 1 收口对照**

**业务现场**：欧盟用户的客服工单由 Agent 处理，观测数据随客服数据出境——GDPR 口径的留存最小化要求"该脱的必须脱"，而平台默认配置 `include-content=false`（层 0 源头开关关着），团队据此认为"我们没开内容观测，是安全的"。**痛点**：§4.12 管辖边界段讲过——开关只管官方"注入组件"，而 Context 字段本身在工具执行后就有值，直读 `getToolCallResult()` 的 Handler **绕过了开关**；这句 sources 实证的论断，没有实验数据时同样说服不了安全团队。**落点**：§4.12 三层防线的机器版——expA 在无层 1 的实验台上证"层 0 关着、直读照样见原文"；expB 在容器真总线（挂着层 1 Filter Bean）上证"同一个直读 Handler 只见脱敏值、订单号保留可反查"。**设计要点**：两段实验用**同一个** DirectReadHandler（件 6）——变量只剩"管道里有没有层 1"，对照才成立。

场景四的端点全文：

```java
// test/test164/controller/CrossBorderGateController.java —— 场景四:跨境电商客服——三层防线与开关管辖边界实验
// expA(实验台,无层 1):include-content=false(层 0 关)时官方内容键零注入,但直读 Handler 照样读到原文——
//                      "开关只管官方注入组件,管不到直读字段"的机器证据;
// expB(容器真总线,有层 1):同一个直读 Handler,读到的是 Filter 改写后的脱敏 JSON,订单号保留可反查。
package test.test164.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.observation.Observation;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test164.obs.DirectReadHandler;
import test.test164.stub.FakeChatModel;
import test.test164.tool.OverseasTicketTool;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/test164")
public class CrossBorderGateController {

    private final ChatClient client;
    private final FakeChatModel model;
    private final DirectReadHandler directReadHandler;
    private final JsonMapper mapper;

    public CrossBorderGateController(ChatClient client, FakeChatModel model,
            DirectReadHandler directReadHandler, JsonMapper mapper) {
        this.client = client;
        this.model = model;
        this.directReadHandler = directReadHandler;
        this.mapper = mapper;
    }

    /** inputSchema 骨架 record:实验台 ToolDefinition 的 schema 由它序列化产出,不手拼 JSON 字符串 */
    public record SchemaBone(String type) {
    }

    @GetMapping("/compliance/crossborder")
    public Map<String, Object> crossborder() {
        // ---- expA:实验台管道(只有 Manager 恒 setToolCallResult 的字段现实,没有任何层 1 Filter)----
        ObservationRegistry bare = ObservationRegistry.create();
        List<String> seenAtStop = new ArrayList<>();
        List<Integer> highCardKeyCounts = new ArrayList<>();
        bare.observationConfig().observationHandler(new ObservationHandler<ToolCallingObservationContext>() {
            @Override
            public boolean supportsContext(Context c) {
                return c instanceof ToolCallingObservationContext;
            }

            @Override
            public void onStop(ToolCallingObservationContext c) {
                // 双断言一起抓:官方内容键计数(层 0 管辖面) + 字段原文(层 0 管辖面之外)
                highCardKeyCounts.add(countKeys(c.getHighCardinalityKeyValues().toString()));
                seenAtStop.add(c.getToolCallResult());
            }
        });
        ToolCallingObservationContext tc = ToolCallingObservationContext.builder()
                .toolDefinition(ToolDefinition.builder()
                        .name("queryOverseasTicket").description("按工单号查询跨境客服工单详情")
                        .inputSchema(mapper.writeValueAsString(new SchemaBone("object")))
                        .build())
                .toolCallId("call_0042")
                .toolCallArguments(mapper.writeValueAsString(new OverseasTicketTool.TicketArgs("CB-88231")))
                .build();
        Observation.createNotStarted("spring.ai.tool", () -> tc, bare)
                .observe(() -> {
                    tc.setToolCallResult(mapper.writeValueAsString(new OverseasTicketTool.CareTicket(
                            "Lukas Meyer", "lukas.wong@carexport.eu", "CB-88231", "请周二上午回电跟进清关进度")));
                    return "ok";
                });
        String rawSeen = seenAtStop.get(seenAtStop.size() - 1);

        Map<String, Object> layer0 = new LinkedHashMap<>();
        layer0.put("includeContent", false);
        layer0.put("officialContentKeys", highCardKeyCounts.get(highCardKeyCounts.size() - 1));
        layer0.put("directReadRawSeen", rawSeen);
        layer0.put("directReadRawLeak", rawSeen.contains("Lukas Meyer") && rawSeen.contains("lukas.wong"));

        // ---- expB:容器真总线(容器里挂着层 1 piiMaskingFilter Bean)----
        directReadHandler.takeLastResult();   // 复位直读 Handler
        model.script(List.of(
                model.toolCall("overseasTicket", new OverseasTicketTool.TicketArgs("CB-88231")),
                model.text("工单 CB-88231 已核实：清关资料齐全（固定答复）")));
        String answer = client.prompt().user("CB-88231 这张跨境工单处理到哪一步了？").call().content();
        String observed = directReadHandler.takeLastResult();

        Map<String, Object> layer1 = new LinkedHashMap<>();
        layer1.put("directReadMaskedSeen", observed);
        layer1.put("maskedConfirmed", observed.contains("L**") && observed.contains("l****@carexport.eu"));
        layer1.put("orderNoKeptForLinkBack", observed.contains("CB-88231"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("layer0_noFilterExperiment", layer0);
        body.put("layer1_withFilter", layer1);
        body.put("answer", answer);
        body.put("lesson", "层 0 关着,直读 Handler 照样见原文;层 1 在管道里,同一个 Handler 只见脱敏值——层 1 是管道内唯一收口");
        return body;
    }

    /** 数高基数标签里的键个数:官方注入在 include-content=false 时缺席 → 计数 0(层 0 在管) */
    private int countKeys(String keyValuesToString) {
        if (keyValuesToString == null || keyValuesToString.length() <= 2) {
            return 0;
        }
        // KeyValues.toString 渲染成 {k=v, k2=v2}:顶层逗号计数即键数(标签值里不含顶层逗号形态,demo 数据可控)
        int commas = 0;
        for (int i = 1; i < keyValuesToString.length() - 1; i++) {
            if (keyValuesToString.charAt(i) == ',') {
                commas++;
            }
        }
        return commas + 1;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test164/compliance/crossborder"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"layer0_noFilterExperiment":{"includeContent":false,"officialContentKeys":0,"directReadRawSeen":"{\"customerName\":\"Lukas Meyer\",\"email\":\"lukas.wong@carexport.eu\",\"orderNo\":\"CB-88231\",\"message\":\"请周二上午回电跟进清关进度\"}","directReadRawLeak":true},"layer1_withFilter":{"directReadMaskedSeen":"{\"customerName\":\"L**\",\"email\":\"l****@carexport.eu\",\"orderNo\":\"CB-88231\",\"message\":\"请周二上午回电跟进清关进度\"}","maskedConfirmed":true,"orderNoKeptForLinkBack":true},"answer":"工单 CB-88231 已核实：清关资料齐全（固定答复）","lesson":"层 0 关着,直读 Handler 照样见原文;层 1 在管道里,同一个 Handler 只见脱敏值——层 1 是管道内唯一收口"}
```

判读要点：

1. **expA（实验台，无层 1）**：`officialContentKeys=0` 证明层 0 在管（`include-content=false`，官方注入组件缺席、高基数标签零内容键），但 `directReadRawSeen` 里 `Lukas Meyer`/`lukas.wong@carexport.eu` 原文俱在、`directReadRawLeak=true`——"开关只管官方注入组件，管不到直读字段"（§4.12 管辖边界）的机器版，这正是层 1 必须存在的原因；
2. **expB（容器真总线，有层 1）**：同一个直读 Handler，读到的是 `L**`/`l****@carexport.eu`——`maskedConfirmed=true` 且 `orderNoKeptForLinkBack=true`（订单号 CB-88231 保留，境外团队排障照样能反查，判据表关联键行）；层 1 收口后，"管道内所有消费方看到的就是脱敏后"（§4.12 三层防线表层 1 行）落地；
3. **`answer` 是业务面**——模型第二轮照常拿到原始返回：观测合规（脱敏）与业务合规（给模型/给客服看什么）是两道工序，场景一判读 2 的同款纪律；
4. **跨境语境的增量要求是"按判据表脱"，不是"凭感觉多脱"**：留存最小化不等于把订单号也脱掉——否则境外团队排障同样断链。出境评审清单 = §4.12 判据表 + §4.11 四问，速查表最后一行的"全行业·数据出境合规评审"落点就在这。


**场景五：银行·信用卡智能客服——脱敏规则回归门禁（事故②防复发机器版）**

**业务现场**：信用卡客服 Agent 的脱敏规则要上线，合规团队要求"规则变更必须过回归门禁"——§4.13 事故②防复发写的"脱敏规则配回归测试：正常样本断言不变、敏感样本断言已脱"，落地形态就是一组固定样本 + 一台判卷机。**痛点**：人工评审看几条样例就签字，规则改一条（比如盲扫正则从 11 位放宽到 8 位）谁也说不清误伤面扩大了多少。**落点**：§4.13 事故②的防复发机器版——同一组样本喂两条引擎（值形状盲扫 vs 字段判据表），误伤（不该动的被改）与漏脱（该脱的原文还在）一起判，任一非零即 `BLOCK`。**设计要点**：样本组本身就是合规验收标准——`mustMask=false` 的两条正常样本里，11 位工单号 `75210498376` 是盲扫规则的误伤靶子（与场景二同一把尺子）。

场景五的端点全文：

```java
// test/test164/controller/MaskRegressionController.java —— 场景五:银行信用卡客服——脱敏规则回归门禁(事故②防复发)
// 误伤与漏脱是同一张测试的两面:同一组样本喂两条引擎(值形状盲扫 vs 字段判据表),
// 机器判卷:不该动的被改 = 误伤;该脱的原文还在 = 漏脱。任一非零 = 门禁 BLOCK。
package test.test164.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test164.mask.FieldMaskEngine;

@RestController
@RequestMapping("/test164")
public class MaskRegressionController {

    /** 回归样本 record:field 按字段名判(判据表的正道),mustMask 声明合规预期——样本即验收标准 */
    public record GateCase(String field, String raw, boolean mustMask) {
    }

    @GetMapping("/compliance/mask-regression")
    public Map<String, Object> maskRegression() {
        // 样本组:两条"不能动"的正常样本(11 位工单号是盲扫引擎的误伤靶子)+ 三条"必须脱"的敏感样本
        List<GateCase> cases = List.of(
                new GateCase("workOrderNo", "75210498376", false),
                new GateCase("amount", "12800.50", false),
                new GateCase("phone", "13812345678", true),
                new GateCase("holderName", "王秀兰", true),
                new GateCase("idCardNo", "110101199003077512", true));

        List<Map<String, Object>> rows = new ArrayList<>();
        int shapeFalsePositive = 0;   // 盲扫引擎误伤数
        int shapeMissedLeak = 0;      // 盲扫引擎漏脱数
        int judgedFalsePositive = 0;
        int judgedMissedLeak = 0;

        for (GateCase c : cases) {
            String shapeResult = FieldMaskEngine.shape(c.raw());
            String judgedResult = FieldMaskEngine.judgedValue(c.field(), c.raw());
            boolean shapeOk = FieldMaskEngine.passesGate(c.mustMask(), c.raw(), shapeResult);
            boolean judgedOk = FieldMaskEngine.passesGate(c.mustMask(), c.raw(), judgedResult);
            // 判卷:正常样本被改 = 误伤;敏感样本原文还在 = 漏脱
            if (!shapeOk) {
                if (c.mustMask()) {
                    shapeMissedLeak++;
                }
                else {
                    shapeFalsePositive++;
                }
            }
            if (!judgedOk) {
                if (c.mustMask()) {
                    judgedMissedLeak++;
                }
                else {
                    judgedFalsePositive++;
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("field", c.field());
            row.put("raw", c.raw());
            row.put("mustMask", c.mustMask());
            row.put("shapeResult", shapeResult);
            row.put("shapeOk", shapeOk);
            row.put("judgedResult", judgedResult);
            row.put("judgedOk", judgedOk);
            rows.add(row);
        }

        // 门禁裁决:误伤红线(排障断链)与泄漏红线(PII 落管道)任一非零即 BLOCK——两条引擎两条命运
        Map<String, Object> shapeGate = new LinkedHashMap<>();
        shapeGate.put("误伤", shapeFalsePositive);
        shapeGate.put("漏脱", shapeMissedLeak);
        shapeGate.put("gate", (shapeFalsePositive > 0 || shapeMissedLeak > 0) ? "BLOCK" : "PASS");
        Map<String, Object> judgedGate = new LinkedHashMap<>();
        judgedGate.put("误伤", judgedFalsePositive);
        judgedGate.put("漏脱", judgedMissedLeak);
        judgedGate.put("gate", (judgedFalsePositive > 0 || judgedMissedLeak > 0) ? "BLOCK" : "PASS");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cases", rows);
        body.put("shapeGate", shapeGate);
        body.put("judgedGate", judgedGate);
        body.put("lesson", "误伤与漏脱是同一张测试的两面——正常样本断言不变、敏感样本断言已脱,规则改一条门禁当场现形");
        return body;
    }
}
```

```bash
curl -s "http://localhost:$PORT/test164/compliance/mask-regression"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"cases":[{"field":"workOrderNo","raw":"75210498376","mustMask":false,"shapeResult":"****","shapeOk":false,"judgedResult":"75210498376","judgedOk":true},{"field":"amount","raw":"12800.50","mustMask":false,"shapeResult":"12800.50","shapeOk":true,"judgedResult":"12800.50","judgedOk":true},{"field":"phone","raw":"13812345678","mustMask":true,"shapeResult":"****","shapeOk":true,"judgedResult":"138****5678","judgedOk":true},{"field":"holderName","raw":"王秀兰","mustMask":true,"shapeResult":"王秀兰","shapeOk":false,"judgedResult":"王**","judgedOk":true},{"field":"idCardNo","raw":"110101199003077512","mustMask":true,"shapeResult":"110101199003077512","shapeOk":false,"judgedResult":"110101********7512","judgedOk":true}],"shapeGate":{"误伤":1,"漏脱":2,"gate":"BLOCK"},"judgedGate":{"误伤":0,"漏脱":0,"gate":"PASS"},"lesson":"误伤与漏脱是同一张测试的两面——正常样本断言不变、敏感样本断言已脱,规则改一条门禁当场现形"}
```

判读要点：

1. **shape 盲扫引擎在门禁下现形**：误伤=1（11 位工单号 `75210498376` 被当手机号打掉）+ 漏脱=2（`王秀兰`/18 位证件号原样通过）→ `gate=BLOCK`——两条红线（误伤断链/泄漏落管道）任一非零即挡下，事故②的"防复发"从一句要求变成一台机器；
2. **judged 判据表引擎 0 误伤 0 漏脱 → `gate=PASS`**——同一组样本、换引擎不改样本：门禁的价值在"规则改一条，当场现形"，人工评审做不到这个确定性；
3. **误伤与漏脱是同一张测试的两面**（§4.13 事故②防复发原文）——正常样本断言不变、敏感样本断言已脱，一张测试同时看住两头；
4. **场景二与场景五是一套上下游**：同一个 shape 策略，场景二看它的现场输出（双向代价），场景五看它的门禁裁决（上线拦截）——"评审不过就不上线"的闭环就在这两场景之间。


**场景六：跨国车企·远程诊断——Convention 静默不生效三路反查（事故③机器版）**

**业务现场**：远程诊断 Agent 按部署区域立 `region` 标签（EU/CN/US 三区域各自部署），区域节点想在指标里按 region 分维聚合——但某个节点升级后，`region` 标签从输出里消失了，**无任何报错**。**痛点**：§4.13 事故③讲过 Convention 是"被咨询"角色，三条静默路径（类型不对/通道走错/观测类型不对）全部安静跳过——文字层的三条根因，现场工程师没有可操作的分辨手段。**落点**：事故③反查演练机器版——expA 复刻"类型错"（Bean 建了、装配选不中）、expB 复刻"全局通道死/活对照"、expC 复刻"chat 的 Convention 管不到 tool 观测"，三组字段一 curl 出齐。**设计要点**：桩模型的显式 Convention 与 OpenAiChatModel sources 同构（恒非空 + setter 换装），"装配期选中了谁"这个启动期事实被变成可翻转的运行期变量（与 02 关换装同款演示法）；expA/expB 的裸 Registry 实验台各挂一个守门 Handler——没有 Handler 的总线 isNoop()=true，全部观测静默变 Noop（本场景实跑抓出的实验台纪律，见判读 4）。

场景六的端点全文：

```java
// test/test164/controller/ConventionTriageController.java —— 场景六:跨国车企远程诊断——Convention 静默不生效三路反查
// 事故③(§4.13)的机器版:三条静默路径各给一组可对照字段——
// expA 类型错:Bean 建了但装配按 ObjectProvider<ChatModelObservationConvention> 取,类型不符取不到;
// expB 全局通道:Spring AI 埋点显式 Convention 恒非空——registry 全局通道是死通道;自建观测才走全局;
// expC 观测类型各持各的:chat 的 region 标签管不到 tool 观测(supportsContext instanceof 路由)。
package test.test164.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.GlobalObservationConvention;
import io.micrometer.observation.Observation;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation;
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import test.test164.obs.RegionChatModelConvention;
import test.test164.obs.TagCaptureHandler;
import test.test164.stub.FakeChatModel;
import test.test164.tool.DiagCodeTool;

@RestController
@RequestMapping("/test164")
public class ConventionTriageController {

    private final ChatClient client;
    private final FakeChatModel model;
    private final RegionChatModelConvention regionConvention;
    private final TagCaptureHandler tagCaptureHandler;

    public ConventionTriageController(ChatClient client, FakeChatModel model,
            RegionChatModelConvention regionConvention, TagCaptureHandler tagCaptureHandler) {
        this.client = client;
        this.model = model;
        this.regionConvention = regionConvention;
        this.tagCaptureHandler = tagCaptureHandler;
    }

    @GetMapping("/diag/convention-triage")
    public Map<String, Object> conventionTriage() {
        Map<String, Object> body = new LinkedHashMap<>();

        // ---- expA 类型错:只 implements ObservationConvention(领域接口的"泛型影子"),装配取不到 ----
        // 实验台纪律:裸 Registry 必须至少挂一个 Handler——没有 Handler 的总线 isNoop()=true,
        // 所有观测静默变 Noop(SimpleObservationRegistry sources 实证),标签一个都不会注入
        ObservationRegistry bareA = ObservationRegistry.create();
        bareA.observationConfig().observationHandler(new AcceptingHandler());
        ObservationConventionShape wrongBean = new ObservationConventionShape();
        // 真装配 = ObjectProvider<ChatModelObservationConvention> 解析:wrongBean 不在那个类型上,解析结果为空,
        // 桩保持 Default Convention——demo 用 setObservationConvention 把"解析出空"这个启动期事实显式摆出来
        model.setObservationConvention(new DefaultChatModelObservationConvention());
        ChatModelObservationContext ctxA = ChatModelObservationContext.builder()
                .prompt(new Prompt("region 标签在吗?"))
                .provider("fake")
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                .observation(new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                        () -> ctxA, bareA)
                .observe(() -> "ok");
        Map<String, Object> expA = new LinkedHashMap<>();
        expA.put("wrongBeanConstructed", wrongBean != null);   // Bean 已构造:构造器日志会打,但打没打只回答"建没建"
        expA.put("observedTags", ctxA.getLowCardinalityKeyValues().toString());
        expA.put("regionTag", ctxA.getLowCardinalityKeyValues().toString().contains("region=EU"));
        expA.put("meaning", "Bean 在、装配选不中——provider 按领域接口取,类型不符取不到,Default 继续上岗(路径①)");

        // ---- expB 全局通道:同一支裸 Registry,全局 Convention 只对"框架无关的自建观测"活 ----
        ObservationRegistry bare = ObservationRegistry.create();
        bare.observationConfig().observationHandler(new AcceptingHandler());
        // 全局通道收 GlobalObservationConvention 类型:ChatModelObservationConvention 不继承它,
        // 想"把 Spring AI 的 Convention 挂全局"连编译都过不了——能挂进来的只有自建 Convention
        bare.observationConfig().observationConvention(new GlobalChannelConvention());
        // (a) Spring AI 埋点形态:显式 Convention 恒非空(OpenAiChatModel sources L276-277 同款)→ 全局被跳过
        ChatModelObservationContext ctxB = ChatModelObservationContext.builder()
                .prompt(new Prompt("全局通道能接住我吗?"))
                .provider("fake")
                .build();
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
                .observation(new DefaultChatModelObservationConvention(), new DefaultChatModelObservationConvention(),
                        () -> ctxB, bare)
                .observe(() -> "ok");
        // (b) 框架无关自建观测:createNotStarted(名, Context::new, registry)——显式 Convention 为空,全局被咨询
        Observation selfObs = Observation.createNotStarted("self.biz.diag", Context::new, bare).start();
        selfObs.stop();
        Map<String, Object> expB = new LinkedHashMap<>();
        expB.put("springAiShapedTags", ctxB.getLowCardinalityKeyValues().toString());
        expB.put("springAiShapedGotChannelTag",
                ctxB.getLowCardinalityKeyValues().toString().contains("channel=global"));
        expB.put("selfBuiltTags", selfObs.getContext().getLowCardinalityKeyValues().toString());
        expB.put("selfBuiltGotChannelTag",
                selfObs.getContext().getLowCardinalityKeyValues().toString().contains("channel=global"));
        expB.put("meaning", "显式 Convention 非空 → 根本不查注册表:全局通道对 Spring AI 观测是死通道(路径②)");

        // ---- expC 观测类型各持各的:正确换装后,chat 观测有 region、tool 观测没有 ----
        model.setObservationConvention(regionConvention);   // 复位成容器"正确姿势"的 Convention(增量覆写范式)
        tagCaptureHandler.reset();
        model.script(List.of(
                model.toolCall("diagCode", new DiagCodeTool.DiagArgs("LFV-TEST-0001")),
                model.text("故障码 P0301 已给出处置建议（固定答复）")));
        String answer = client.prompt().user("车架号 LFV-TEST-0001 的故障怎么处理？").call().content();
        Map<String, Object> expC = new LinkedHashMap<>();
        expC.put("chatObsTags", tagCaptureHandler.lastChatTags());
        expC.put("toolObsTags", tagCaptureHandler.lastToolTags());
        expC.put("chatHasRegion", tagCaptureHandler.lastChatTags().contains("region=EU"));
        expC.put("toolHasRegion", tagCaptureHandler.lastToolTags().contains("region=EU"));
        expC.put("meaning", "chat 的 Convention 管不到 tool 观测——两类观测各持各的 Convention 字段(路径③)");

        body.put("expA_typeWrong", expA);
        body.put("expB_globalChannel", expB);
        body.put("expC_typeTarget", expC);
        body.put("answer", answer);
        body.put("firstAction", "反查口诀:构造器日志回答'Bean 建没建',标签在不在回答'被咨询没被咨询',chat/tool 双快照回答'咨询对了目标没有'");
        return body;
    }

    /** 实验台守门 Handler:裸 Registry 至少要有一个 Handler 才不是 Noop 总线(isNoop 实证)——本体零动作 */
    static class AcceptingHandler implements io.micrometer.observation.ObservationHandler<Context> {
        @Override
        public boolean supportsContext(Context context) {
            return true;
        }
    }

    /** "类型错的 Bean":只实现 ObservationConvention<ChatModelObservationContext>,不实现领域接口——
     *  它会被构造(构造器日志打得出),但 ObjectProvider<ChatModelObservationConvention> 看不见它 */
    static class ObservationConventionShape
            implements io.micrometer.observation.ObservationConvention<ChatModelObservationContext> {
        ObservationConventionShape() {
            // 构造器日志位:真工程在这里打一行启动日志——"建没建"是反查第一问(事故③第一动作)
        }

        @Override
        public boolean supportsContext(Context context) {
            return context instanceof ChatModelObservationContext;
        }

        @Override
        public KeyValues getLowCardinalityKeyValues(ChatModelObservationContext context) {
            return KeyValues.of(KeyValue.of("region", "EU"));   // 标签逻辑写在也不会被咨询——静默
        }
    }

    /** 全局通道的自建 Convention:实现 GlobalObservationConvention 才挂得进 registry 全局通道 */
    static class GlobalChannelConvention implements GlobalObservationConvention<Context> {
        @Override
        public boolean supportsContext(Context context) {
            return true;   // 自建观测不挑类型:任何 Context 都认领(对照 Spring AI 显式 Convention 的跳过行为)
        }

        @Override
        public KeyValues getLowCardinalityKeyValues(Context context) {
            return KeyValues.of(KeyValue.of("channel", "global"));
        }
    }
}
```

```bash
curl -s "http://localhost:$PORT/test164/diag/convention-triage"
```

预期输出（单行 JSON 原文，逐字对照）：

```text
{"expA_typeWrong":{"wrongBeanConstructed":true,"observedTags":"[keyValue(gen_ai.operation.name=chat),keyValue(gen_ai.request.model=none),keyValue(gen_ai.response.model=none),keyValue(gen_ai.system=fake)]","regionTag":false,"meaning":"Bean 在、装配选不中——provider 按领域接口取,类型不符取不到,Default 继续上岗(路径①)"},"expB_globalChannel":{"springAiShapedTags":"[keyValue(gen_ai.operation.name=chat),keyValue(gen_ai.request.model=none),keyValue(gen_ai.response.model=none),keyValue(gen_ai.system=fake)]","springAiShapedGotChannelTag":false,"selfBuiltTags":"[keyValue(channel=global)]","selfBuiltGotChannelTag":true,"meaning":"显式 Convention 非空 → 根本不查注册表:全局通道对 Spring AI 观测是死通道(路径②)"},"expC_typeTarget":{"chatObsTags":"[keyValue(gen_ai.operation.name=chat),keyValue(gen_ai.request.model=none),keyValue(gen_ai.response.model=none),keyValue(gen_ai.system=fake),keyValue(region=EU)]","toolObsTags":"[keyValue(gen_ai.operation.name=execute_tool),keyValue(gen_ai.system=spring_ai),keyValue(spring.ai.kind=tool_call),keyValue(spring.ai.tool.definition.name=diagCode),keyValue(spring.ai.tool.type=FUNCTION)]","chatHasRegion":true,"toolHasRegion":false,"meaning":"chat 的 Convention 管不到 tool 观测——两类观测各持各的 Convention 字段(路径③)"},"answer":"故障码 P0301 已给出处置建议（固定答复）","firstAction":"反查口诀:构造器日志回答'Bean 建没建',标签在不在回答'被咨询没被咨询',chat/tool 双快照回答'咨询对了目标没有'"}
```

判读要点：

1. **expA（路径①类型错）**：`observedTags` 只有 `gen_ai.*` 四个默认标签、`regionTag=false`——"Bean 建了（`wrongBeanConstructed=true`）、装配选不中"是路径①的完整画像：构造器日志打得出只证明 Bean 存在，`ObjectProvider<ChatModelObservationConvention>` 按领域接口取（autoconfigure sources L64/L89），类型不符取不到，Default 继续上岗；
2. **expB（路径②全局通道死/活对照）**：同一支裸 Registry 挂了全局 Convention——Spring AI 埋点形态（显式 Convention 恒非空，OpenAiChatModel sources L276-277 同款）的标签里没有 `channel=global`（`springAiShapedGotChannelTag=false`），框架无关的自建观测 `self.biz.diag` 的标签里有（`selfBuiltGotChannelTag=true`）；而且全局通道只收 `GlobalObservationConvention` 类型——`ChatModelObservationConvention` 不继承它，想挂全局连编译都过不了：**双机制的死通道**（§4.13 事故③路径②坐实）；
3. **expC（路径③观测类型各持各的）**：`chatObsTags` 带 `region=EU`（正确姿势生效：领域接口 + 增量覆写换装），`toolObsTags` 没有 region——两类观测各持各的 Convention 字段（`DefaultToolCallingManager` 自持默认），"给 chat 写的 Convention 顺带管 tool"不成立，tool 观测要标签得另写 `ToolCallingObservationConvention`（换装走 manager 的 setter，02 关场景一的机制）；
4. **最容易踩的实验台坑（本场景实跑抓出）**：裸 `ObservationRegistry.create()` 不挂 Handler 时 `isNoop()=true`（SimpleObservationRegistry sources 实证）——全部观测静默变 Noop、标签一个不注入，三条路径"全部不生效"成了假阴性。裸 Registry 实验台必须至少挂一个 Handler，这条纪律与 02 关场景五/六"先挂 Handler 再做实验"的做法对上了；
5. **反查口诀（`firstAction` 字段）**：构造器日志回答"建没建"、标签在不在回答"被咨询没被咨询"、chat/tool 双快照回答"咨询对了目标没有"——三问联用，三条静默路径一条也藏不住。


❓ **一问自查**：六个场景各自把"标签还是内容"的哪条纪律钉成了机器证据？（判据：场景一 → 层 1 Filter 的 Jackson 白名单重建 + "一次改写处处生效"，业务面/观测面分离；场景二 → 字段判据表 vs 全脱/盲扫的双向代价，关联键保命；场景三 → 四问检查单 + 连乘账 + 哈希不降基数，低基数红线可执行；场景四 → 层 0 管辖边界（开关管不到直读）与层 1 唯一收口；场景五 → 误伤与漏脱同测，回归门禁 BLOCK/PASS；场景六 → Convention 三条静默路径的反查机器版。一句话收束：**标签纪律（可枚举才进低基数）与脱敏纪律（按字段名不按形状、Filter 收口）在这六个场景里是同一件事的两面——让消费侧拿到的每一份数据既聚合得动，又示得了人。**）

## 4.9 适用场景与不适用场景

**✅ 适用场景**：

- 给 span 注入统一业务标签（班次/产线/租户）且取值可枚举——Convention 低基数通道，可直接进指标分维度聚合；
- 观测内容含敏感字段需脱敏——Filter 在所有 Handler 消费前一次改写，console/事件流/SSE/审计全部拿到脱敏后内容；
- 给 Context 补审计标记等派生字段——Filter 一次加工下游统一消费（`audit.complete` 范式），避免每个 Handler 重复计算；
- 改 span 命名规范（如工具名加产线前缀）——Convention 的 getName/getContextualName 职责；
- 业务身份要进观测——WebFlux 下从领域数据解析（本关姿势）或生产用 ToolContext/排班字典服务。

**❌ 不适用场景**：

- 标签取值不可枚举（完整时间戳/设备编号）——高基数禁区，只进 trace/日志，强行进标签会被 07 关 MeterFilter deny；
- 在同步 `call()` 链路里指望 Reactor Context 传业务身份——取不到，需 `.stream()` 全响应式链路或改用 ToolContext；
- 用正则对复杂嵌套 JSON 脱敏——不可靠，生产用 Jackson 解析后按字段白名单重建；
- 想丢弃某类观测——Filter 是"改"，Predicate 才是"掐"（07 关）；
- 推翻默认 Convention 重写全部标签——默认标签是生态共识，增量覆写（super...and(...)）优于推翻。

## 4.10 本章总结

| 核心概念 | 一句话要点 |
|---|---|
| Convention | 命名与标签的"格式"职责：继承 Default* 只覆写增量，@Primary 解决装配歧义 |
| Filter | Context 内容的"主线"职责：所有 Handler stop 消费前最后一道加工口 |
| ObservationPredicate | "掐"的职责：源头降噪，与 Filter 的"改"分工不同 |
| 低基数判据 | 取值可枚举且总数有限才进标签：shift 3 值安全，时间戳/设备编号是禁区 |
| 业务传值通道 | WebFlux 禁 ThreadLocal：领域数据解析（本关）/ ToolContext（生产推荐）/ Reactor Context（仅全响应式链路） |
| 一次加工处处生效 | Filter 层 setToolCallResult 改写一次，console/事件流/SSE/审计全部拿到改写后内容 |
| 增量式覆写 | super.getLowCardinalityKeyValues().and(...) 保留默认标签再追加，别推翻生态共识 |

**合上书自测**（卡住再回对应小节，规格细节优先自查）：

1. Convention 与 Filter 的职责边界一句话；脱敏为什么放 Handler 就"晚了"？（§4.1/§4.3）
2. `@Primary` 在本关解决什么问题？什么情况下必须加？（§4.2）
3. `ObservationFilter.map` 的返回值意味着什么？`Context.get` 与 `getRequired` 的空值契约差别？（§4.3 规格表）
4. `shift` 进低基数安全、完整时间戳永远进高基数——判据是什么？（§4.2）
5. `super.getLowCardinalityKeyValues(context).and(shift())` 保住了什么、追加了什么？推翻式重写会丢掉哪些默认标签？（§4.2 规格表）

## 4.11 架构师深水区 I：低基数红线的可执行判据——一个值到底能不能进标签

> §4.2 用 shift 演示了"3 个可枚举值安全、时间戳是禁区"；本节起是给架构师的深水区增补（§4.11~4.14）——把"可枚举"三个字钉成可执行的检查单，评审 Convention 时照单子走。实证来源标注同 02 关 §2.11 口径（sources = 本地 sources jar，"/tmp 实测" = 本机同版本最小程序复现）。

**进低基数的四问检查单**（四问全过才准进 `getLowCardinalityKeyValues`）：

| # | 检查问 | 不合格的典型 | 不合格时的去处 |
|---|---|---|---|
| 1 | 值域**闭合**吗（今天能列出全部取值） | docId/userId/sessionId——运行期才诞生新值 | 高基数 KeyValues（span 属性，随采样留存）或日志 |
| 2 | 总数有**上界**吗（上界是个位到两位数量级） | "部门+城市"组合爆炸、精确到秒的时间戳 | 取整/分桶后再进（hour→班次就是范例），或只进日志 |
| 3 | 新值只在**部署期**出现吗 | 用户自建标签、A/B 实验运行期动态开分支 | 实验名做白名单标签，分支 id 进高基数 |
| 4 | 业务真的要**按它聚合告警**吗 | 只是想"出事时能查到它" | 高基数通道即可，聚合诉求按下表分流 |

**userId/docId 类高基数的标准分流表**（通用判据；检索场景逐项落地见 [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测] §9.12）：

| 你想干的事 | 正确通道 | 为什么不是标签 |
|---|---|---|
| 出事时按 docId 查这条 trace | 高基数 KeyValues（span 属性） | span 属性不进指标序列数，按采样留存 |
| 统计"哪类文档被命中最多" | docId→**文档类型**散列成低基数标签 | 聚合要的是"类"，不是"个" |
| 单用户成本归因 | userId→**租户/套餐**低基数标签，userId 本体进高基数/日志 | 按租户告警，按用户离线对账 |
| 审计"谁在什么时候调了什么" | 日志/事件流（03 关事件收集器） | 审计是逐条留痕，不是聚合 |

类比：低基数标签像**工牌**（部门可枚举、全公司就那几个部门，挂在大厅看板按部门统计成立）；高基数像**指纹**（人人不同，适合"确认你是你"，不适合挂告示板上做统计）。数量级账（"一次观测多少钱"的总账在 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.12）：序列数 = 各标签取值数**连乘**——个位数标签的组合是几百条序列的安全区；混进一个上万取值的键就是万倍序列，熔断保险丝在 [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5。

> **一问自查**："把 userId 哈希之后再进低基数"行不行？（不行——哈希不降基数，取值个数一个没少，TSDB 负担照旧；哈希解决的是"不可识别"，不解决"基数"。）

## 4.12 架构师深水区 II：脱敏的双向代价——判据表与三层防线

脱敏的失误是**双向**的：**脱过头**（马赛克打太厚——trace 关联不上工单、参数复现不了，排障时间翻倍）与**脱不够**（打太薄——PII 进观测管道）。后者更难补救：观测数据的**留存期长**（trace 常配 30 天以上）、**消费面宽**（APM SaaS、跨团队看板、导出数仓）——泄漏面远大于业务库本身。类比：脱敏像给病历打码——全打码医生没法会诊（脱过头），不打码病历一丢就是隐私事故（脱不够）。

**字段判据表**（Filter 里对每个字段先归档再动手）：

| 字段类别 | 例子 | 处置 |
|---|---|---|
| 直接标识符 | 手机号/身份证/邮箱/姓名 | 必脱，观测管道内不留可逆形态 |
| 关联键（业务 id） | 工单号/会话 id/订单号 | 保留或带盐哈希——**排障的生命线**，全脱就是"脱过头"事故 |
| 敏感非标识 | 薪资/工艺配方/金额 | 按合规分级；多进高基数属性并收紧采样与查看权限 |
| 自由文本 | prompt/completion/工具参数 | 默认不进管道；开了内容开关必须过 Filter 白名单 |

**源头开关**（层 0 的现状——sources 实证默认值，键名总表在 [教程 13-Observation可观测/11-深度整合：SpringAI2与Observation的完整结合面]）：

| 开关 | 默认 | 开了意味着 |
|---|---|---|
| `spring.ai.chat.observations.log-prompt` / `log-completion` | false（ChatObservationProperties sources 实证） | 完整 prompt/completion 进观测——必须配 Filter 白名单 |
| `spring.ai.tools.observations.include-content` | false（ToolCallingProperties sources 实证） | 工具参数+结果进观测高基数属性；Spring AI 在 jar 常量池里留了官方警告原话："...with the risk of exposing sensitive or private information. Please, be careful!" |

注意开关的**管辖边界**（sources 实证）：开关管的是官方"注入组件"（内置 `ToolCallingContentObservationFilter` 只负责把内容**注入**高基数标签、不负责脱敏）写不写观测输出；但 Context 字段本身在工具执行后就有值——`DefaultToolCallingManager` 恒调 `setToolCallResult(...)`（sources），自定义 Handler 直接读 `getToolCallResult()` 就**绕过了开关**。这正是层 1 必须存在的原因：Filter 改写 `setToolCallResult` 一次，直接读字段的 Handler 也拿到脱敏后值（§4.3 的正道）。

**三层防线表**：

| 层 | 位置 | 拦什么 | 本仓落点 |
|---|---|---|---|
| 层 0 源头不生成 | 埋点开关（默认 false） | 根本不产生内容数据 | 上表配置键 |
| 层 1 观测层脱敏 | Filter（stop 前） | 管道内**所有**消费方看到的就是脱敏后 | 本关 §4.3（Jackson 按字段白名单重建） |
| 层 2 采集端脱敏 | 导出链路（如 OTel Collector 的属性处理器） | 兜住你控制不了的第三方埋点、层 1 漏网、跨服务传出去的数据 | 概念口径，按 [OpenTelemetry 官方文档](https://opentelemetry.io/docs/concepts/signals/traces/)，需引入该组件后再实证 |

判据一句话：**按字段名脱（结构化白名单），禁止按值形状盲扫（正则全文替换）**——盲扫正是下面事故②的根。类比：三层防线像饮用水保障——水源地保护（源头不产污水）→ 净水器（Filter）→ 水厂末端检测（采集端）；只装末端检测，前面漏进管道的全都要靠事后追回。

> **一问自查**：`log-prompt=false` 时还需要层 1 脱敏吗？（要——层 0 只管官方注入组件这几个键；你自己的工具返回值、第三方埋点带的字段不经这些开关，层 1 是管道内唯一收口点。）

## 4.13 架构师深水区 III：生产事故反查三例——写码纪律视角

（承接 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.11 的反查风格；与 07 关的分工——那边讲"熔断怎么兜"，本节讲"码怎么写才不出事"。每例按症状→根因→第一动作→防复发。）

**事故① 标签基数爆炸，TSDB 被打爆**

- **症状**：Prometheus 内存爬坡、查询越来越慢直至超时；TSDB 状态接口的 cardinality 排行里自家某指标的 series 数（时间序列条数）曲线陡增（概念口径，[Prometheus TSDB Stats](https://prometheus.io/docs/prometheus/latest/querying/api/#tsdb-stats)）；最重时 OOM 重启循环。
- **根因**：自定义 Convention 把 docId/sessionId/orderId 放进了 `getLowCardinalityKeyValues`——每来一个新 id = 新增一条时间序列，序列数按取值数连乘（§4.11 数量级账）。写码纪律失守在先，07 关 §7.5 的 MeterFilter 熔断是后置保险丝。
- **第一动作**：先止血——按 07 关 §7.5 把该指标 deny 或限到安全水位；再断根——从 Convention 低基数通道摘除该键，按 §4.11 分流表迁去高基数/日志；已写入 TSDB 的存量序列等保留期滚动或运维主动清理（概念口径，同上链接）。
- **防复发**：标签进 code review checklist（§4.11 四问）；预发压测看"新增序列数/请求量"曲线——线性挂钩即红灯。

**事故② 脱敏规则误伤正常标签**

- **症状**：排障时发现 trace 里工单号/订单号全变成 `***`；事件流对不上业务系统，客户报障定位不到具体订单——**观测还在跑，但已经没法用**。
- **根因**：正则按**值形状**盲扫（如"连续 11 位数字当手机号"）——工单号恰好也是 11 位数字；或 Filter 对所有 KeyValues 无差别跑正则，把高基数属性里的关联键一并改写。结构缺陷：规则只有"形状黑名单"，没有"字段白名单"。
- **第一动作**：拿一条已知正常的观测做脱敏前后 diff，锁定误伤字段集合；把规则改写成按字段名（非 JSON 纯值按 key 判名，嵌套 JSON 走 §4.3 决策 3 的 Jackson 白名单重建）。
- **防复发**：脱敏规则配回归测试（[教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.1-10.2：正常样本断言不变、敏感样本断言已脱）——**误伤与漏脱是同一张测试的两面**；关联键去留过 §4.12 判据表评审。

**事故③ Convention 写了没生效（三条静默路径）**

- **症状**：自定义标签从不出现在输出里，span 名也没变——**无任何报错**。Convention 是"被咨询"角色，没被咨询就安静跳过。
- **根因三选一**（全部实证）：① **接口类型不对**——只 `implements ObservationConvention<ChatModelObservationContext>` 而没实现领域接口：Spring AI 装配按 `ObjectProvider<ChatModelObservationConvention>`（chat）/ `ObjectProvider<ToolCallingObservationConvention>`（tool）取 Bean（spring-ai 2.0.0 javap 实证两处参数类型），类型不符 = 取不到 = 默认 Convention 继续上岗；② **注册通道走错**——把 Convention 挂到 `registry.observationConfig().observationConvention(...)` 全局通道：Spring AI 埋点走 `ObservationDocumentation.observation(显式Convention, 默认Convention, ...)` 重载（OpenAiChatModel/DefaultToolCallingManager sources 实证），而 micrometer 的 `createNotStarted` 在显式 Convention **非空时根本不查注册表**（sources 实证）——全局通道对 Spring AI 观测是死通道，只对框架无关的自建观测有效；③ **观测类型不对**——给 chat 写的 Convention 想顺带管 tool：`ChatModelObservationConvention.supportsContext` 默认实现是 `instanceof ChatModelObservationContext`（sources 实证），tool 观测静默不认；两类观测各持各的 Convention 字段（`DefaultToolCallingManager` 内部自持 `DEFAULT_OBSERVATION_CONVENTION`，sources 实证）。
- **第一动作**：在自定义 Convention 构造器打一行启动日志——**没打印 = Bean 没被选中（①②），打印了 = 类型/通道问题（③）**；再跑 §4.6 用例表对照验证。
- **防复发**：领域接口 + `@Primary`（§4.2）+ 构造器日志三件套；标签变更在预发跑一遍 §4.6 再放量。

> **一问自查**：事故③根因②里，"全局通道"什么时候才真的有用？（框架无关的自建观测走 `createNotStarted(名, context, registry)` 时——注册表全局 Convention 才会被咨询；Spring AI 埋点走显式 Convention，不经过这条路。）

## 4.14 架构师深水区 IV：分工地图——本篇边界外的事

| 要深挖 | 去哪 | 分工声明（本篇不抢） |
|---|---|---|
| Handler 完整实现（事件收集器/自造领域 Context） | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流] | 本篇定"标签与内容的格式职责"；消费端实现在 03 |
| 指标出口/SLO/基数**熔断机制** | [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5 | 事故①的止血工具在 07；本篇管写码纪律（不出事），07 管出事后的兜底 |
| 检索观测的属性分流（chunk 往哪放） | [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测] §9.12 | 同一判据的检索场景实例；本篇给通用判据表 |
| 全组件反查/观测量化账/采样决策 | [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.11-1.14 | 通用手法正本；本篇是 Convention/Filter 专属纪律 |
| 观测代码的测试（脱敏回归/标签断言） | [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.1-10.2 | 事故②防复发的载体正本 |

总判据一句话：**Convention 决定"数据长什么样"（标签纪律），Filter 决定"谁能看见什么"（脱敏纪律）——两者都是写码时的一次决策；事后治理（07 关）只是保险丝，别拿保险丝当代码评审。**

**下一篇**：[教程 13-Observation可观测/05-前端展示：SSE推送观测时间线]——把合规的事件流实时推给前端页面。

## 变更史

- **2026-11-21 企业级应用场景补充**：新增 §4.8 企业级应用场景（15 行行业速查总表〔互联网医院用药随访/人寿保险智能核保/矿山安全井下问答/跨境电商欧盟客服/银行信用卡客服/跨国车企远程诊断/钢铁连铸产线/化工装置巡检/基因检测报告解读/高校教务问答/民航值机改签/征信查询授权核查/快递面单客服/出海直播审核/全行业数据出境合规评审——行业+落点组合与 00/01/02/03 关场景节零重复，视角 = 标签与脱敏的行业合规：标签体系（低基数四问）+ 脱敏三层防线〕+ 6 场景 × test164 单 Boot 工程一次冷启 6 条 curl 全 HTTP：①互联网医院用药随访——层 1 Filter 的 Jackson 白名单重建（姓名留首字/手机号 3+4/证件号 6+4），直读 Handler 也拿脱敏值 + answer（业务面原文）/observed（观测面脱敏值）同场对照 + 1 张脱敏落点时序图（Filter 只改观测记录不动业务数据流）；②人寿保险智能核保——三条脱敏策略一条保单流三管道对照：naive 全脱（脱过头：linkBack=false 排障断链）/shape 值形状盲扫（11 位保单号被误伤+18 位证件号与姓名漏脱，两头都输）/judged 字段判据表（关联键保命且零泄漏）——§4.12 双向代价机器版，保单号故意取 11 位数字当盲扫误伤靶子；③矿山安全标签评审——四问检查单裁决器（7 提案 4 LOW_OK 3 HIGH_GO 各写明去处）+ 连乘账 36→43200（1200 倍）+ SHA-256 哈希不降基数实证（8→8）；④跨境电商欧盟客服——层 0 管辖边界实验（include-content=false 时 officialContentKeys=0 但直读 Handler 原文俱在 leak=true）+ 层 1 收口对照（同一个直读 Handler 只见脱敏值、订单号保留可反查）；⑤银行信用卡客服——脱敏规则回归门禁：同组样本两引擎判卷，shape 误伤=1+漏脱=2→BLOCK、judged 0/0→PASS（事故②防复发机器版，与场景二一套上下游）；⑥跨国车企远程诊断——事故③三条静默路径反查机器版：expA 类型错（Bean 建了装配选不中，observedTags 仅 gen_ai.*）、expB 全局通道死/活对照（Spring AI 埋点显式 Convention 恒非空→无 channel 标签，自建观测→有）、expC chat/tool 双快照（chat 有 region=EU、tool 无——两类观测各持各的 Convention）；全部零真实 LLM——FakeChatModel 剧本桩（只覆写 call(Prompt) 唯一 abstract〔javap 实证〕+ getOptions() 返回 DefaultToolCallingChatOptions，观测包裹升级为与 OpenAiChatModel sources L151/276-277 逐行同构：显式 Convention 恒非空 + setter 换装）；输出实跑取证：三次冷启动（54220/54339/54370）+ 同进程重跑输出逐字节一致；21 个代码块（pom/yaml/启动类/7 公共件+工具三件/6 场景控制器）与 /tmp/test164 盘上文件程序化逐字节 diff 全 MATCH，6 个输出块与 curl 实存原文逐字节一致；铁律 0 javap/sources 补证：ChatModelObservationConvention（default supportsContext = instanceof ChatModelObservationContext）、ToolCallingObservationContext.Builder 六方法（toolDefinition 必填 Assert.notNull、toolCallArguments 缺省 "{}"）、ObservationRegistry.ObservationConfig.observationConvention 只收 GlobalObservationConvention、Observation.createNotStarted 四参选型序（custom 非空→全局不查，sources）、OpenAiChatAutoConfiguration L64/L89 ObjectProvider.ifAvailable 换装、DefaultChatModelObservationConvention 方法面——均先实证后入文；**本篇实证新知两条**：⑴ micrometer 1.17.0 裸 Registry 不挂 Handler 即 Noop 总线（SimpleObservationRegistry.isNoop(): 无 Handler 即 true——场景六首跑实抓：三条静默路径实验全部假阴性，补挂守门 Handler 后重验），实验台纪律与 02 关场景五/六做法互证；⑵ 顺带精化 §4.2 装配段一句：Convention Bean 收集按领域接口（chat = ObjectProvider<ChatModelObservationConvention>、tool = ObjectProvider<ToolCallingObservationConvention>，autoconfigure sources 实证），原句误写为只提 ToolCallingObservationConvention；原 §4.8-4.13 顺移 §4.9-4.14（篇内自引 5 处定点同步：深水区引言 range 锚 §4.10~4.13→§4.11~4.14、事故①两处 §4.10 引用、§4.10 四问、事故②防复发 §4.11 判据表→§4.12）；跨篇对本篇引用同步 2 篇 5 处（05 篇 3 处 §4.11→§4.12；12 篇 2 处：自检问 5 §4.10→§4.11、自检问 11 §4.12→§4.13）；结构自检与 mermaid audit/parse 见本批检查记录；篇尾补建变更史（本篇原无）
