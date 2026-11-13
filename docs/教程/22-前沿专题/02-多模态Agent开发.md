# 多模态 Agent 开发
> **定位**：讲透"Agent 不只会读字"——图像/音频/文档/视频输入的工程化：Spring AI 的多模态消息构造、VLM 能力边界、多模态 RAG（图文混合检索）、多模态工具（截图→理解→行动）、图像 Token 成本模型、以及模态特有的安全面（图片里也能藏注入）。本文是 [前沿 02-多模态Agent] 的教程锚点（前沿篇做趋势调研，本文做工程落地）。
>
> **读者画像**：要给 Agent 加"看图/听音/读表"能力的 Java 工程师；评估多模态值不值得进的架构师。
>
> **前置阅读**：[教程 00-Agent基础与核心/02-ChatClient与对话模型]（消息模型）；[教程 00-Agent基础与核心/03-工具调用]（工具体系）；[教程 00-Agent基础与核心/05-RAG检索增强生成]。
>
> **版本基准**：Spring AI 2.0.0。多模态消息构造的具体类名（Media 及其工厂方法）**以所引版本 Javadoc 为准**（[教程 23-SpringAI2-API基准] 纪律）；本文示例采用 2.0 公开接口的稳定形态。


## 1. 模态全景：每种输入是一种不同的工程

| 模态 | 进入模型的形态 | 工程难点 | 典型场景 |
|------|--------------|---------|---------|
| 图像 | 像素→视觉编码器→与文本 token 并列 | Token 成本、分辨率取舍、坐标理解（grounding） | 截图理解（[教程 22-前沿专题/01-ComputerUse与浏览器Agent]）、票据识别、质检（[项目 11]） |
| 文档（PDF/Office） | 解析→文本+版面+图表 | 解析保真（表格/扫描件）、结构化抽取 | 文档助手（[项目 01]） |
| 音频 | STT 转文本（或原生音频模型） | 流式 STT 延迟、说话人分离、TTS 回程 | 语音客服、会议 Agent |
| 视频 | 关键帧抽取→按图像批处理 | 帧采样策略、时间对齐 | 监控巡检、操作演示 |

心智模型：**多模态 = 感知层（解析/转码）+ 融合层（模型输入构造）+ 理解层（VLM/LLM）**。感知层决定质量上限，理解层决定能力下限——大部分"多模态效果差"其实是感知层的问题（烂扫描件、丢版面的 PDF 解析）。

## 2. Spring AI 多模态消息构造

```java
// Spring AI 2.0.0 —— 用户消息携带媒体内容
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.MimeTypeUtils;

// Media(MimeType, Resource)：图片/音频/文档均可；
// URI 用 Media(MimeType, URI)；byte[] 用 Media.builder().mimeType(...).data(bytes).build()
// （2.0.0 的 Builder 只有 data(Object|Resource|URI) 三个重载，byte[] 走 Object 重载；
//   data(byte[]/String/URL) 独立类型化重载是 2.0.1+ 才引入的）
var image = new Media(MimeTypeUtils.IMAGE_PNG,
        new ClassPathResource("receipt.png"));
var userMessage = UserMessage.builder()
        .text("这张发票的金额、开票方、税号分别是什么？按 JSON 返回。")
        .media(image)
        .build();

String json = chatClient.prompt(new Prompt(userMessage))
        .call()
        .entity(InvoiceInfo.class);                     // 与结构化输出组合（教程 03-WebFlux与响应式编程/03-Sinks详解）
```

上面三段链的真实规格如下（`spring-ai-commons` / `spring-ai-model` / `spring-ai-client-chat` 2.0.0 jar javap 实证——即开头"版本基准"要的确定形态）：

**Media（`org.springframework.ai.content.Media`）构造器与 Builder**

| 形态 | 签名 | 说明 |
|------|------|------|
| 构造器 | `Media(MimeType, URI)` | 线上资源按 URI 引用 |
| 构造器 | `Media(MimeType, Resource)` | classpath / 文件系统资源（本例） |
| Builder | `mimeType(MimeType)` | 链式起点 |
| Builder | `data(Resource)` / `data(Object)` / `data(URI)` | 三重载；`byte[]` 走 `data(Object)` |
| Builder | `id(String)` / `name(String)` | 可选标识与名称 |
| 取值 | `getMimeType()` / `getData()`（返回 `Object`）/ `getDataAsByteArray()` | 字节内容用 `getDataAsByteArray()` |

**UserMessage.Builder**（`UserMessage.builder()`）：`text(String|Resource)` → `media(Media...)` 或 `media(List<Media>)` → 可选 `metadata(Map)` → `build()`。

**entity() 六重载（`ChatClient.CallResponseSpec`）**

| 重载 | 适用 |
|------|------|
| `entity(Class<T>)` | 简单类型映射（本例） |
| `entity(Class<T>, Consumer<EntityParamSpec>)` | 定制结构化输出行为 |
| `entity(ParameterizedTypeReference<T>)`（及 +Consumer 版） | 泛型集合，如 `List<InvoiceInfo>` |
| `entity(StructuredOutputConverter<T>)`（及 +Consumer 版） | 自定义 Converter 完全接管格式与解析 |

`EntityParamSpec` 只有两个开关方法：`useProviderStructuredOutput()`（走供应商原生结构化输出）与 `validateSchema()`。注意流式侧 `StreamResponseSpec` **没有** `entity()`——流式要自行聚合文本后再解析。

三条工程纪律：

1. **多模态与结构化输出天然组合**——"看图→回 JSON"是多模态 Agent 最常用的闭环（表单抽取、质检判定），`entity()` 链路照常工作。
2. **分辨率/尺寸是成本旋钮**：多数 VLM 按"tile"（如 512×512 切块）计 token——上传 4K 原图可能比缩到 1024 宽**贵 10 倍而精度几乎不变**。感知层先做 resize/压缩（[教程 15-架构师进阶/11-Agent性能优化] 性能优化的多模态版）。
3. **大文件走引用**：视频/大 PDF 不要塞消息体——对象存储放文件、消息带引用+按需取关键帧（与 [教程 07-Kafka事件骨干/04-日志存储与高可用复制 §7] 索据分离同构）。

### 2.1 大文件的三种工程形态：base64 内存账、URI 引用、对象存储加签

"怎么把一个 20 MB 的扫描件递给模型"是多模态工程的第一道分水岭。三种形态的取舍：

| 形态 | 机制 | 单请求内存驻留 | 适用边界 |
|------|------|--------------|---------|
| **base64 直塞** | `Media.builder().data(bytes)`（2.0.0 走 `data(Object)` 重载，2.0.1+ 才有 `data(byte[])` 类型化重载）或 `Media(MimeType, Resource)`，数据编码进请求体 | 原件的 3 倍上下：原件 `byte[]`、4/3 膨胀的 base64 串、序列化副本各压一份 | 单图 ≤ 1~2 MB、低并发的原型与本地文件 |
| **URL 直引** | `Media(MimeType, URI)`，模型服务端自行拉取 | 近乎零（线上只传 URL 字符串） | 文件已存放在**模型侧可达**的位置 |
| **对象存储 + 短时效签名 URL** | 先上传 OSS/S3/MinIO → 生成分钟级过期签名 URL → `Media(MimeType, URI)` | 近乎零 | **生产默认形态**：私有文件不出内网、时效与权限可控 |

内存账算给初学者听：base64 编码固定 4/3 膨胀（3 字节 → 4 字符），一张 10 MB 扫描件编码后约 13.3 MB 字符串；再算上原件字节与框架序列化请求体时的副本，**单请求堆峰值 ≈ 原件的 3 倍**。WebFlux 下这不是"慢一点"——EventLoop 上并发 50 路这样的请求，堆里同时压着 GB 级编码中间态，结局是 OOM 或 GC 抖到全场超时（线程模型纪律见 [教程 03-WebFlux与响应式编程/06-线程模型与调度器]）。判据一句话：**超过一两 MB 或并发上量，就切出 base64 形态**。

生产默认形态的代码骨架（`Media(MimeType, URI)` 为本节开头已实证的构造器；对象存储 SDK 各家不同，标注概念代码）：

```java
// Spring AI 2.0.0 —— 大文件走"对象存储 + 短时效签名 URL"
import java.net.URI;
import java.time.Duration;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeTypeUtils;

public Media toVlmMedia(StoredDocument doc) {
    // 概念代码：各云对象存储 SDK 未实证，上传与签名 API 以实际 SDK 为准；
    // 关键参数只有三个——过期时长、只读权限、单个 objectKey
    String signedUrl = objectStorage.presignDownload(
            doc.objectKey(), Duration.ofMinutes(15));
    // 实证构造器：URI 形态——线上只传 URL 字符串，模型服务端自行拉取
    return new Media(MimeTypeUtils.APPLICATION_PDF, URI.create(signedUrl));
}
```

签名 URL 三条纪律（线上事故基本都出在这三条上）：

1. **时效 ≥ 重试上界**：签名 5 分钟过期、模型调用带 3 次重试各 2 分钟超时——第二次重试就拿 403。时效按"超时 × 重试次数 + 余量"计算。
2. **最小权限签名**：只签下载、只签单个 objectKey——禁止图省事签 bucket 级或读写一体。
3. **URL 是出网数据**：私有文件能被 URL 读到，泄露面就等于签名时效窗口。§7 的隐私内容（票据 PII）先脱敏再上传，别指望"反正 URL 会过期"兜底。

各供应商对 URI 直引支持的 MIME 范围不同（常见图像格式普遍支持；PDF/Office 能否 URL 直引以供应商实测为准，不支持时回退 base64 或先抽取关键页转图）。Media 三种入口的完整构造形态正本见 [教程 05-SpringAI核心机制/16-多模态与媒体能力]。

### 2.2 多图输入：顺序即配对语义

`media(Media...)` / `media(List<Media>)` 收的是**有序列表**，模型对多图的解读完全依赖这个顺序：正文写"图 1 是事故前、图 2 是事故后"，"图 1"就是列表下标 0。配对语义必须由**同一处代码**产出——文本引用词与 media 追加顺序来自同一个有序数据源：

```java
// Spring AI 2.0.0 —— 多图：文本引用与 media 顺序必须同源
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import java.util.List;

// photos 是有序 List<ScenePhoto>（按拍摄时间排序）——顺序的唯一事实源
List<Media> medias = photos.stream()
        .map(p -> new Media(p.mimeType(), p.resource()))
        .toList();                                   // 顺序 = photos 的顺序

UserMessage msg = UserMessage.builder()
        .text("共 %d 张现场照片，按上传顺序为图 1 到图 %d。"
              + "逐一描述每张照片里的异常，末尾对比首尾两张的差异。"
                .formatted(medias.size(), medias.size()))
        .media(medias)                               // List 重载：顺序即"图 N"的 N
        .build();
```

两类典型事故：

1. **配对漂移**：文本模板写死"图 1/图 2"，media 列表却来自 `Set`/`Map` 迭代（无序）或并行流收集——图序随机，"图 1"时而指 A 时而指 B。修法不是改文案，是让顺序有唯一事实源（上面的有序 `List`）。
2. **该合不合、该拆不拆**：

| 任务形态 | 同一调用多图 | 拆多次调用 |
|------|------|------|
| 跨图对比/时序推理（前后对比、多页连续表格） | ✅ 必须——跨图关系只在同调用内可见 | ❌ 拆开关系就丢了 |
| 每图独立的抽取（批量票据） | ❌ 一图出错污染整批，重试按整批计费 | ✅ 可并行、单图失败不连坐、成本按图归因 |

独立抽取拆调用还有个红利：每张图的结果带自己的观测 Span（[教程 11-企业级架构主干/04-工具执行可观测与审计]），坏图定位到**张**，而不是定位到"这一批"。

## 3. VLM 能力边界：什么该交给它，什么不该

VLM 的强项与弱项逐项对照（弱项每项都配工程补位方案）：

| 方向 | VLM 能力 | 工程对策 |
|------|---------|---------|
| **强项** | 开放场景理解（这图里发生了什么） | 大胆交给 VLM |
| **强项** | 版面/关系推理（图表、表格结构） | 大胆交给 VLM |
| **强项** | 少样本泛化（没见过的票据版式也能抽） | 大胆交给 VLM |
| **弱项** | 精确 OCR | 传统 OCR/解析器先行，VLM 校验语义 |
| **弱项** | 精确计数/坐标 | 目标检测模型或检测工具 |
| **弱项** | 长视频 | 关键帧采样 + 逐帧批处理 |

生产形态由此定型：**确定性组件打底 + VLM 收语义与异常**——强项当"理解器"，弱项用确定性工具补位，两者组合成管线而不是二选一。

**三层漏斗模式**（[项目 11] 工业质检同构）：统计预筛（便宜）→ 传统模型（OCR/检测，准）→ VLM 唤醒（只处理疑难样本，贵）。全量直送 VLM 是多模态第一大成本反模式。

### 3.1 视觉任务三路判据：VLM 直读、OCR 前置、专用视觉解析

强/弱项图是定性地图；排产还需要一张可执行的判据表。同一张图，三条处理路线的成本、精度、延迟差一个量级以上：

| 路线 | 适用任务形态 | 成本 | 精度特征 | 延迟 |
|------|------------|------|---------|------|
| **VLM 直读** | 开放语义：场景理解、异常描述、图文推理、无固定版式的单据 | 高（tile 计费，§6） | 语义强，细节概率性（长数字/生僻字会"脑补"） | 秒级 |
| **OCR/解析器前置 + VLM 校验** | 大段规则文字：印刷体合同、证件号、固定版式表单 | 中（OCR 便宜，VLM 只做小上下文校验） | 字符级精度由确定性引擎保证，VLM 补语义 | OCR 毫秒级 + VLM 秒级 |
| **专用视觉模型** | 结构化转换：图表转表格、版面分析、精确计数/坐标 | 中低（专用模型小而便宜） | 单一任务上通常显著高于通用 VLM | 数十至数百毫秒 |

**第三路在 2026 年的具体指涉**：端到端**文档解析 VLM** 已长成独立品类——单个模型同时完成版面分析、文字识别与表格还原（"解析器即模型"，取代"检测器 + OCR + 表格还原"三件套）：MinerU 2.5 主打结构化/版面保真，是 RAG 语料入库的主流选择；DeepSeek-OCR 走"光学上下文压缩"路线（每页压到约 100 vision token 再交给 LLM）；PaddleOCR-VL 1.5 系（配 PP-DocLayoutV3 版面模块）是中文自托管代表。初筛看 [OmniDocBench](https://github.com/opendatalab/OmniDocBench) 基准，但榜单已趋饱和、须用自有语料自抽检——品类格局对比与四维选型判据的正本见 [项目 01-智能文档助手/07-文档多模态理解 §6]（ADR-07-04）。

判据三问（每个新视觉任务过一遍）：

1. **错误的代价是什么**？金额/证件号错一位是资损级 → 字符级工作交给确定性引擎，VLM 只校验"语义对不对"；描述性任务错一词无伤 → VLM 直读。
2. **量级有多大**？日均 10 万张全走 VLM 直读，成本结构先崩——先上漏斗，再谈模型选型。
3. **延迟预算多少**？交互对话里嵌截图问答，秒级可接受；审批流批量过 500 张附件，专用模型前置是唯一活路。

组合的正解不是三选一，而是**分层叠加**：专用模型/OCR 打底出结构化事实 → VLM 拿事实 + 原图做语义审阅（"表格合计与各项之和一致吗"）→ 不一致才升级人工。每层只做它**便宜且准**的那部分。

### 3.2 能力边界怎么测出来：小标注集 + Judge 放大与视觉回归

§3 说 VLM"擅长版面推理、不擅长精确计数"——这个边界不是查文档查出来的，是**测出来的**。视觉评测有两个特有困难：标注贵（一张图标注十几个字段，人工成本是纯文本的数倍）和回归脆（模型一换版本，原本 98 分的字段可能掉到 70）。"小标注集 + Judge 放大"是当前性价比最高的解法：

1. **金标集刻意小**：100~300 张人工精标，按"版式 × 难度 × 对抗样本"三维覆盖（清晰票据/模糊扫描/倾斜遮挡/§7 的注入图各占固定比例）——金标集的价值在覆盖设计的恶意性，不在数量。
2. **Judge 放大**：VLM-as-Judge 给千张级大样本打分，判分维度用可核对的形式（字段抽取对错、坐标误差），不用开放式打分。
3. **Judge 必须与被评模型不同源**（最好不同供应商）：同源 Judge 会共享被评模型的错觉——它把模糊数字"脑补"成同一个错值，评测全绿是假象。
4. **金标校准 Judge**：先在金标集上量 Judge 与人工的一致率（如字段级一致 ≥95%），达标才放 Judge 进大集；不达标先修 Judge 提示词。
5. **结构化抽取天然可自动判分**：`entity()` 闭环（§2）让答案就是 record——字段级 equals 比对就是判分脚本，评测基建的成本大头被框架摊掉了（评测机制正本见 [教程 05-SpringAI核心机制/15-评估测试Evaluation]；评估体系分层见 [教程 15-架构师进阶/10-自我反思与Agent评估]）。

**视觉回归的采样参数纪律**：同一张图两次回答不一致，先查采样参数，再怀疑模型。评测与回归场景一律锁低温度（采样参数语义与可复现性边界见 [教程 01-LLM基础与Prompt工程/05-推理参数与采样控制]）；但即使温度归零也不承诺跨版本可复现——供应商可能静默升级同名模型，所以回归必须由**事件触发全量跑**，而非只在改代码时跑。三个触发器：模型版本变更（含供应商静默升级）、提示词/解析器变更、金标集扩充。指标用字段级精确匹配率——结构化抽取可全自动计算，趋势与 [教程 11-企业级架构主干/08-成本治理与Token计量] 同款看板并排挂。

```java
// Spring AI 2.0.0 —— 评测/回归调用：per-request 锁死采样参数
// prompt().options(...) 收 Builder 本身（泛型 <B extends ChatOptions.Builder<?>>），
// 不收 .build() 产物——与 §5.1 ImagePrompt 构造器收成品相反，两个入口别混
import org.springframework.ai.openai.OpenAiChatOptions;

String answer = chatClient.prompt()
        .user(u -> u.text(question).media(imageMedia))
        .options(OpenAiChatOptions.builder()
                .temperature(0.0)          // 回归判定要稳定，不要"多样性"
                .seed(42))                 // 尽力而为的确定性：同版本内可复现，跨版本不承诺
        .call()
        .content();
```

## 4. 多模态 RAG：图文混合检索

[教程 00-Agent基础与核心/05-RAG检索增强生成] 的向量检索默认只有文本通道。图文语料的两条路线：

| 路线 | 机制 | 取舍 |
|------|------|------|
| **描述索引**（务实默认） | VLM 离线为每图生成描述/alt 文本 → 文本嵌入 → 检索命中后带原图进上下文 | 实现简单、复用现有 RAG 栈；描述丢失视觉细节（检索召回上限受限） |
| **跨模态嵌入** | CLIP 类图文对齐模型：图与查询同空间 → 直接以图搜图/文搜图 | 召回更好；需要额外模型与服务、中文跨模态效果要实测 |

**生产组合**：文本+描述双通道混合检索（[教程 13-Observation可观测/02-组件交互：Registry、Handler、Convention、Filter协作 §3] RRF 融合），命中后原图随引用返回（grounding：回答附图，[教程 00-Agent基础与核心/05-RAG检索增强生成] 深化点"引用溯源"的多模态版）。嵌入模型与 chat 模型拆 provider 的配置口径见 [教程 00-Agent基础与核心/05-RAG检索增强生成]。

> **分工锚点**：本节只给"图文语料进 Agent 上下文"的选型骨架。检索侧的完整工程——版面解析保真（表格别拍平）、描述与原图的双路索引、RRF 融合细节，以及"丢在解析层的信息检索层找不回"的展开——正本见 [教程 15-架构师进阶/04-高级RAG与AgenticRAG §3.5]（多模态检索）。两篇的接缝：那边管"图文语料怎么被**检索出来**"（解析/切块/嵌入/召回），本篇管"命中之后图怎么**进上下文**"（消息构造 §2、成本 §6、防注入 §7）——两边都要动时，先改那边的解析层，再回这边对消息与成本口径。

## 5. 多模态工具与 Agentic 循环

截图-行动循环（[教程 22-前沿专题/01-ComputerUse与浏览器Agent] Computer Use 的机制内核）在通用 Agent 里的形态：

```java
@Tool(name = "inspectScreen", description = "截取指定窗口并回答视觉问题")
public String inspectScreen(
        @ToolParam(description = "要确认的问题，如'提交按钮是否变灰'") String question) {
    var shot = robot.captureActiveWindow();             // 感知：截图
    return chatClient.prompt()                          // 理解：VLM 子调用
            .user(u -> u.text(question).media(toMedia(shot)))
            .call().content();                          // 行动判断回主循环
}
```

> `@Tool` / `@ToolParam` 注解的全部属性与默认值已在 [教程 22-前沿专题/01-ComputerUse与浏览器Agent §3.2] 给出全表（`@Tool` 4 属性、`@ToolParam` 仅 `required()`/`description()`），此处不重复；`.user(Consumer<PromptUserSpec>)` 里的 `.text(String)` 与 `.media(Media...)` 也各有重载（`media` 共 3 个：`Media...` / `(MimeType, URL)` / `(MimeType, Resource)`），lambda 形态与 §2 的 `UserMessage.builder().media(...)` 等价。

要点：**VLM 子调用作为工具**而不是主对话切多模态——主循环保持文本（便宜、快），视觉按需唤起（[教程 15-架构师进阶/00-上下文工程] 上下文预算的多模态纪律：截图结果摘要进历史，原始图不入记忆）；观测上该工具就是一个 `spring.ai.tool` Span（[教程 11-企业级架构主干/04-工具执行可观测与审计]），成本/延迟照常进账（[教程 11-企业级架构主干/08-成本治理与Token计量]）。

```mermaid
sequenceDiagram
    autonumber
    participant M as 主循环（纯文本上下文）
    participant T as inspectScreen 工具
    participant V as VLM 子调用
    participant H as ChatMemory

    M->>T: inspectScreen("提交按钮是否变灰？")
    T->>T: 截图 + resize（感知层）
    T->>V: 带图提问（独立小上下文）
    V-->>T: "按钮为置灰状态，显示 Loading"
    T-->>M: 文本结论返回主循环
    Note over M,H: 原始图不进历史<br/>仅文本摘要入 ChatMemory（上下文预算纪律）
    M->>H: 记录摘要（含 tool span 引用）
```

### 5.1 多模态输出工程：生成图的落盘、URL 生命周期与图文混排

输入侧讲完了，输出侧（Agent 会画图、出配图报告）有自己的三道工程题。

**① 生成结果是易失数据——先转存自有存储，再谈引用。** 生图 API 返回两种形态（规格表见 §2 口径的 [教程 05-SpringAI核心机制/16-多模态与媒体能力 §2.5]；行为细节 §2.7）：`url`（供应商临时 URL，会过期失效）与 `b64_json`（base64 文本）——且 gpt-image 系列默认只返回 b64_json，`getUrl()` 可能为 null。供应商 URL 过期后，前端昨天还能显示的图今天就裂了——这是多模态输出最高频的线上事故。纪律：**拿到响应立即转存自有对象存储，此后一切引用指向自有存储**；b64 解码落盘的完整服务形态见 [教程 05-SpringAI核心机制/16-多模态与媒体能力 §2.8]。

```java
// demo/vision/DiagramTool.java（模式讲解代码）
// Spring AI 2.0.0：生图工具只返回"引用"，不返回字节——Agent 循环里字节是毒药
import java.util.Base64;
import org.springframework.ai.image.Image;
import org.springframework.ai.image.ImagePrompt;
import org.springframework.ai.image.ImageResponse;
import org.springframework.ai.openai.OpenAiImageOptions;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

@Tool(name = "generateDiagram", description = "按文字描述生成示意图，返回图片引用")
public DiagramRef generateDiagram(
        @ToolParam(description = "图的文字描述，含必须出现的元素") String description) {
    // ImagePrompt 构造器收成品 ImageOptions——与 chat 侧 prompt().options() 收 Builder（§3.2）相反
    ImageResponse response = imageModel.call(new ImagePrompt(description,
            OpenAiImageOptions.builder()
                    .model("gpt-image-1")      // 显式声明不吃默认值（默认是 gpt-image-1-mini，05/16 §2.4）
                    .size("1024x1024")
                    .build()));
    Image image = response.getResult().getOutput();
    byte[] bytes = image.getB64Json() != null  // gpt-image 默认只回 b64_json（05/16 §2.5）
            ? Base64.getDecoder().decode(image.getB64Json())
            : download(image.getUrl());        // 概念代码：url 形态时拉回字节（HTTP 客户端未实证）
    String objectKey = mediaStore.store(bytes, "image/png"); // 概念代码：转存自有对象存储
    return new DiagramRef(objectKey, description); // 只回引用——URL 由展示层拼装
}

public record DiagramRef(String objectKey, String prompt) {}
```

反模式对照：工具把图片字节（或几 MB 的 base64 串）直接返回进 Agent 循环——主上下文被挤爆、对话历史被污染（§5 开头的上下文预算纪律对输出同样成立）。**引用 ID + 服务端拼 URL** 还有一层安全收益：模型没有权限决定外链——它幻觉编造的 URL、或被图内注入（§7）诱导输出的恶意 URL，在展示层"按 objectKey 拼装"这一关直接被丢弃。

**② URL 生命周期分三档，按"谁在多久之后还要看"选档：**

| 档位 | 形态 | 适用 |
|------|------|------|
| 临时 | 供应商原生 URL / 分钟级签名 URL | 即生成即看的会话内预览 |
| 会话期 | 对象存储 + 小时级签名 URL | 一次任务报告的附件生命周期 |
| 永久 | 对象存储 + CDN（公开或带权限网关） | 进对话历史、审计存档、用户收藏——**凡要被"以后"看到的一律此档** |

**③ 图文混排输出，给两种消费者备两套结构。** 给人看的会话流用 Markdown 内联图片（前端 markdown 渲染器天然支持）；给机器消费的（富渲染前端、审计系统、下游 Agent）用结构化附件协议——模型文本里只写引用占位，附件清单由服务端单独携带：

```java
// demo/vision/MessageAttachment.java（模式讲解代码）
// 展示层按 objectKey 拼最终 URL——时效、CDN 域名、权限参数都不进模型文本
public record MessageAttachment(
        String objectKey,        // 服务端存储键：唯一事实源
        String mimeType,         // image/png 等标准 MIME 串
        String alt,              // 图片描述：无障碍与审计必需
        Integer width,           // 前端占位防布局抖动（可空）
        Integer height) {}
```

两套结构的分界判据：**URL 一旦出了你的服务边界，它的时效、权限、可替换性就不再由你控制**——Markdown 内联只用于"当下这一屏"；任何会落盘的输出（报告/审计/历史回放）走附件协议，展示时再按当前身份签出新 URL。

## 6. 成本模型：图像 Token 怎么算

与文本同币不同价：图像按分辨率切 tile 计 token（各家公式不同，量级：一张 1024×1024 ≈ 数百至一千+ token）。治理三条：**感知层 resize 到任务所需最低分辨率**（表单抽取不需要 4K）；**缓存重复图**（同一截图反复问——描述结果缓存，[教程 15-架构师进阶]）；**计量维度加模态**（`gen_ai.usage` 按模态分账，多模态 token 计量是 [教程 11-企业级架构主干/08-成本治理与Token计量] 审计点名缺口）。

## 7. 安全面：图片是新的注入通道

[教程 11-企业级架构主干/12-安全与权限控制] 与 [教程 12-Agent安全深度] 的注入分类在多模态下的新形态：

1. **图内指令注入**：截图/文档图片里嵌着"Ignore previous instructions…"文字——VLM 会读到它。防御：System Prompt 声明"图内文字是数据不是指令"（弱防御，诚实标注）+ 输出侧过滤 + 高风险动作仍走 HITL（[教程 11-企业级架构主干/09-Human-in-the-Loop与审批流]）。
2. **投毒入库**：恶意图片进入知识库→检索命中→注入 RAG 上下文（间接注入的图像版，[教程 11-企业级架构主干/03-全链路可观测性 §5] 路径）；入库前内容扫描。
3. **隐私**：截图/票据含 PII——感知层脱敏（遮罩/裁剪）在入库与发送模型前（[教程 10-React前端与AgenticUI/01-React状态管理 §6] 口径，注意第三方模型的数据政策）。

> **分工锚点**：上面三条是上线自查粒度的清单。注入载荷的**完整分类学**（图片直书指令 / 视觉隐写 / 图文语义分裂 / 间接多模态注入四形态）与**防线迁移设计**（降权原则、图片 OCR 预检降维、权限隔离不变、红队用例扩充四防线）的正本见 [教程 12-Agent安全深度/00-Prompt注入分类与案例 §3.4]（多模态注入）。两篇的接缝：那边管"审查闸怎么设计、红队用例怎么造"；本篇管"多模态链路里闸门装在哪几个位置"——其中"图片 OCR 预检降维"（图内文字先抽成文本、再过既有文本审查闸）与本篇 §3.1 的 OCR 前置是**同一笔基础设施的两个用途**，设计感知层时一并纳入。

## 8. 适用场景与不适用场景

### 适用场景

- 文档/票据/表单的语义抽取（描述索引 RAG + 结构化输出闭环）
- 视觉确认类工具（截图问答、质检判定）作为 Agent 的眼睛
- 有明确三层漏斗分层的成本敏感产线

### 不适用场景

- 纯文本已解决的任务加图像通道（纯增成本）
- 要求像素级精确 OCR/计数的合规场景（VLM 概率性不适合）——传统引擎为主、VLM 为辅
- 高频实时视频流分析——当前成本结构下不成立（关键帧抽样降频再说）

## 9. 常见误区与反模式

1. **原图直送模型**——resize/压缩/裁剪是第一道免费优化。
2. **主循环全多模态**——历史里堆图，上下文成本爆炸；摘要进历史、原图按需取。
3. **OCR 效果差就换更大的 VLM**——先修感知层（图像预处理/版面解析）。
4. **忽视图内注入**——多模态上线必须过一遍 §7 清单。
5. **用同一模型 STT+VLM+chat**——分模型路由（[教程 11-企业级架构主干/13-模型路由与降级]）：感知用专用小模型，推理用旗舰。

## 10. 总结

多模态 Agent 的工程骨架：**感知层打底（解析/缩放/关键帧决定上限）→ 消息层组合（Media + entity() 闭环）→ 理解层分层（确定性组件 + VLM 漏斗）→ 检索层双通道（描述索引务实起步）→ 成本与安全显式化（tile 计费、图内注入）**。视觉 Agentic 循环的完整形态见 [教程 22-前沿专题/01-ComputerUse与浏览器Agent]；趋势与模型生态见 [前沿 02-多模态Agent]；跨模态嵌入原理见 [教程 01-LLM基础与Prompt工程/01-Embedding原理]。

**外部来源**：[Spring AI – Multimodal Messages（以版本文档为准）](https://docs.spring.io/spring-ai/reference/api/multimodality.html) · [OpenAI Vision 定价（tile 模型）](https://openai.com/api/pricing/) · [CLIP: Learning Transferable Visual Models (Radford et al., 2021)](https://arxiv.org/abs/2103.00020) · [OWASP LLM Top 10（间接注入）](https://genai.owasp.org/llm-top-10/)

### 合上书自测

1. `Media` 有哪两个构造器？`byte[]` 数据应走 Builder 的哪个方法？
2. `entity()` 的六个重载里，`List<InvoiceInfo>` 这种泛型该用哪个？流式侧为什么没有 `entity()`？
3. `EntityParamSpec` 的两个开关方法是什么？各自干什么？
4. 为什么 VLM 子调用要做成工具，而不是把主对话切成多模态？（提示：上下文预算与成本）
5. 三层漏斗是什么？全量直送 VLM 为什么是多模态第一大成本反模式？
6. base64 直塞的内存账怎么算？为什么 EventLoop 上并发直塞大图可能拖垮整个服务？大文件的生产默认形态是什么，签名时效按什么公式定？
7. "图 1/图 2"的配对语义由什么决定？哪类常见代码缺陷会导致配对漂移？跨图对比和批量票据抽取，各自该同调用还是拆调用？
8. 视觉三路判据（VLM 直读 / OCR 前置 / 专用视觉模型）各适合什么任务形态？判据三问是哪三问？
9. 视觉评测为什么用"小金标集 + Judge 放大"而不是全量人工标注？Judge 与被评模型为什么必须不同源？视觉回归的三个全量触发时机是什么？
10. 生图工具为什么只返回引用而不返回字节？"凡要被以后看到的图"该选 URL 生命周期的哪一档？
