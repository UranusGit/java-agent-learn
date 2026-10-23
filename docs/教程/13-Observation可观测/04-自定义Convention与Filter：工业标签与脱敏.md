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

`@Bean` 一个 Convention 即完成替换：Boot 自动装配发现容器里有 `ToolCallingObservationConvention` 类型的 Bean，`Default` 退位（同一类型取你的是否生效取决于装配覆盖规则——实测时若两者并存，用 `@Primary` 明确优先）。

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

## 4.8 适用场景与不适用场景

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

## 4.9 本章总结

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

## 4.10 架构师深水区 I：低基数红线的可执行判据——一个值到底能不能进标签

> §4.2 用 shift 演示了"3 个可枚举值安全、时间戳是禁区"；本节起是给架构师的深水区增补（§4.10~4.13）——把"可枚举"三个字钉成可执行的检查单，评审 Convention 时照单子走。实证来源标注同 02 关 §2.10 口径（sources = 本地 sources jar，"/tmp 实测" = 本机同版本最小程序复现）。

**进低基数的四问检查单**（四问全过才准进 `getLowCardinalityKeyValues`）：

| # | 检查问 | 不合格的典型 | 不合格时的去处 |
|---|---|---|---|
| 1 | 值域**闭合**吗（今天能列出全部取值） | docId/userId/sessionId——运行期才诞生新值 | 高基数 KeyValues（span 属性，随采样留存）或日志 |
| 2 | 总数有**上界**吗（上界是个位到两位数量级） | "部门+城市"组合爆炸、精确到秒的时间戳 | 取整/分桶后再进（hour→班次就是范例），或只进日志 |
| 3 | 新值只在**部署期**出现吗 | 用户自建标签、A/B 实验运行期动态开分支 | 实验名做白名单标签，分支 id 进高基数 |
| 4 | 业务真的要**按它聚合告警**吗 | 只是想"出事时能查到它" | 高基数通道即可，聚合诉求按下表分流 |

**userId/docId 类高基数的标准分流表**（通用判据；检索场景逐项落地见 [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测] §9.11）：

| 你想干的事 | 正确通道 | 为什么不是标签 |
|---|---|---|
| 出事时按 docId 查这条 trace | 高基数 KeyValues（span 属性） | span 属性不进指标序列数，按采样留存 |
| 统计"哪类文档被命中最多" | docId→**文档类型**散列成低基数标签 | 聚合要的是"类"，不是"个" |
| 单用户成本归因 | userId→**租户/套餐**低基数标签，userId 本体进高基数/日志 | 按租户告警，按用户离线对账 |
| 审计"谁在什么时候调了什么" | 日志/事件流（03 关事件收集器） | 审计是逐条留痕，不是聚合 |

类比：低基数标签像**工牌**（部门可枚举、全公司就那几个部门，挂在大厅看板按部门统计成立）；高基数像**指纹**（人人不同，适合"确认你是你"，不适合挂告示板上做统计）。数量级账（"一次观测多少钱"的总账在 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.11）：序列数 = 各标签取值数**连乘**——个位数标签的组合是几百条序列的安全区；混进一个上万取值的键就是万倍序列，熔断保险丝在 [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5。

> **一问自查**："把 userId 哈希之后再进低基数"行不行？（不行——哈希不降基数，取值个数一个没少，TSDB 负担照旧；哈希解决的是"不可识别"，不解决"基数"。）

## 4.11 架构师深水区 II：脱敏的双向代价——判据表与三层防线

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

## 4.12 架构师深水区 III：生产事故反查三例——写码纪律视角

（承接 [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.10 的反查风格；与 07 关的分工——那边讲"熔断怎么兜"，本节讲"码怎么写才不出事"。每例按症状→根因→第一动作→防复发。）

**事故① 标签基数爆炸，TSDB 被打爆**

- **症状**：Prometheus 内存爬坡、查询越来越慢直至超时；TSDB 状态接口的 cardinality 排行里自家某指标的 series 数（时间序列条数）曲线陡增（概念口径，[Prometheus TSDB Stats](https://prometheus.io/docs/prometheus/latest/querying/api/#tsdb-stats)）；最重时 OOM 重启循环。
- **根因**：自定义 Convention 把 docId/sessionId/orderId 放进了 `getLowCardinalityKeyValues`——每来一个新 id = 新增一条时间序列，序列数按取值数连乘（§4.10 数量级账）。写码纪律失守在先，07 关 §7.5 的 MeterFilter 熔断是后置保险丝。
- **第一动作**：先止血——按 07 关 §7.5 把该指标 deny 或限到安全水位；再断根——从 Convention 低基数通道摘除该键，按 §4.10 分流表迁去高基数/日志；已写入 TSDB 的存量序列等保留期滚动或运维主动清理（概念口径，同上链接）。
- **防复发**：标签进 code review checklist（§4.10 四问）；预发压测看"新增序列数/请求量"曲线——线性挂钩即红灯。

**事故② 脱敏规则误伤正常标签**

- **症状**：排障时发现 trace 里工单号/订单号全变成 `***`；事件流对不上业务系统，客户报障定位不到具体订单——**观测还在跑，但已经没法用**。
- **根因**：正则按**值形状**盲扫（如"连续 11 位数字当手机号"）——工单号恰好也是 11 位数字；或 Filter 对所有 KeyValues 无差别跑正则，把高基数属性里的关联键一并改写。结构缺陷：规则只有"形状黑名单"，没有"字段白名单"。
- **第一动作**：拿一条已知正常的观测做脱敏前后 diff，锁定误伤字段集合；把规则改写成按字段名（非 JSON 纯值按 key 判名，嵌套 JSON 走 §4.3 决策 3 的 Jackson 白名单重建）。
- **防复发**：脱敏规则配回归测试（[教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.1-10.2：正常样本断言不变、敏感样本断言已脱）——**误伤与漏脱是同一张测试的两面**；关联键去留过 §4.11 判据表评审。

**事故③ Convention 写了没生效（三条静默路径）**

- **症状**：自定义标签从不出现在输出里，span 名也没变——**无任何报错**。Convention 是"被咨询"角色，没被咨询就安静跳过。
- **根因三选一**（全部实证）：① **接口类型不对**——只 `implements ObservationConvention<ChatModelObservationContext>` 而没实现领域接口：Spring AI 装配按 `ObjectProvider<ChatModelObservationConvention>`（chat）/ `ObjectProvider<ToolCallingObservationConvention>`（tool）取 Bean（spring-ai 2.0.0 javap 实证两处参数类型），类型不符 = 取不到 = 默认 Convention 继续上岗；② **注册通道走错**——把 Convention 挂到 `registry.observationConfig().observationConvention(...)` 全局通道：Spring AI 埋点走 `ObservationDocumentation.observation(显式Convention, 默认Convention, ...)` 重载（OpenAiChatModel/DefaultToolCallingManager sources 实证），而 micrometer 的 `createNotStarted` 在显式 Convention **非空时根本不查注册表**（sources 实证）——全局通道对 Spring AI 观测是死通道，只对框架无关的自建观测有效；③ **观测类型不对**——给 chat 写的 Convention 想顺带管 tool：`ChatModelObservationConvention.supportsContext` 默认实现是 `instanceof ChatModelObservationContext`（sources 实证），tool 观测静默不认；两类观测各持各的 Convention 字段（`DefaultToolCallingManager` 内部自持 `DEFAULT_OBSERVATION_CONVENTION`，sources 实证）。
- **第一动作**：在自定义 Convention 构造器打一行启动日志——**没打印 = Bean 没被选中（①②），打印了 = 类型/通道问题（③）**；再跑 §4.6 用例表对照验证。
- **防复发**：领域接口 + `@Primary`（§4.2）+ 构造器日志三件套；标签变更在预发跑一遍 §4.6 再放量。

> **一问自查**：事故③根因②里，"全局通道"什么时候才真的有用？（框架无关的自建观测走 `createNotStarted(名, context, registry)` 时——注册表全局 Convention 才会被咨询；Spring AI 埋点走显式 Convention，不经过这条路。）

## 4.13 架构师深水区 IV：分工地图——本篇边界外的事

| 要深挖 | 去哪 | 分工声明（本篇不抢） |
|---|---|---|
| Handler 完整实现（事件收集器/自造领域 Context） | [教程 13-Observation可观测/03-自定义Handler：收集Agent阶段事件流] | 本篇定"标签与内容的格式职责"；消费端实现在 03 |
| 指标出口/SLO/基数**熔断机制** | [教程 13-Observation可观测/07-指标治理：Token计量、SLO与基数熔断] §7.5 | 事故①的止血工具在 07；本篇管写码纪律（不出事），07 管出事后的兜底 |
| 检索观测的属性分流（chunk 往哪放） | [教程 13-Observation可观测/09-Advisor与RAG观测：检索质量可观测] §9.11 | 同一判据的检索场景实例；本篇给通用判据表 |
| 全组件反查/观测量化账/采样决策 | [教程 13-Observation可观测/01-读懂输出：span树与观测生命周期] §1.10-1.13 | 通用手法正本；本篇是 Convention/Filter 专属纪律 |
| 观测代码的测试（脱敏回归/标签断言） | [教程 13-Observation可观测/10-观测测试与跨服务传播：TestObservationRegistry与trace透传] §10.1-10.2 | 事故②防复发的载体正本 |

总判据一句话：**Convention 决定"数据长什么样"（标签纪律），Filter 决定"谁能看见什么"（脱敏纪律）——两者都是写码时的一次决策；事后治理（07 关）只是保险丝，别拿保险丝当代码评审。**

**下一篇**：[教程 13-Observation可观测/05-前端展示：SSE推送观测时间线]——把合规的事件流实时推给前端页面。
