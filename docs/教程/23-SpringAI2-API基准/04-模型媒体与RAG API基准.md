# Spring AI 2.0 模型、媒体与 RAG API 基准

> **定位**：本篇是全体系的 **模型接口 / ChatOptions / 图像 / 音频 / 审核 / Media / RAG / 评估 API 真实性基准**。只列本地 jar javap 实证过的签名与语义，长教学不在这里展开——ChatOptions 的选型与装配说明见 [教程 05-SpringAI核心机制/00-ChatClient企业级全量样例 §6.6]，RAG 工程教学见 [教程 00-Agent基础与核心/05-RAG检索增强生成]。
>
> **版本锚**：Spring AI 2.0.0（本地 `spring-ai-model` / `spring-ai-commons` / `spring-ai-vector-store` / `spring-ai-openai` 四个 jar，javap 复核于 2026-10-24；2026-11-08 增补复核 `Usage` 缓存方法与 `Media.Builder` 重载）。**前置**：[教程 23-SpringAI2-API基准/00-Advisor与ChatMemory]、[教程 23-SpringAI2-API基准/02-Tool与Observation真实API]。

## 1. 模型接口

```mermaid
classDiagram
    class Model {
        <<interface>>
        +call(TReq) TRes
    }
    class StreamingModel {
        <<interface>>
        +stream(TReq) Flux
    }
    class ChatModel
    class StreamingChatModel
    class EmbeddingModel
    class ImageModel
    class TextToSpeechModel
    class StreamingTextToSpeechModel
    class TranscriptionModel
    class ModerationModel
    Model <|-- ChatModel
    Model <|-- EmbeddingModel
    Model <|-- ImageModel
    Model <|-- TextToSpeechModel
    Model <|-- TranscriptionModel
    Model <|-- ModerationModel
    StreamingModel <|-- StreamingChatModel
    StreamingModel <|-- StreamingTextToSpeechModel
    StreamingChatModel <|-- ChatModel
    StreamingTextToSpeechModel <|-- TextToSpeechModel
```

### 1.1 ChatModel / StreamingChatModel

| 接口方法 | 签名 | 说明 |
|---------|------|------|
| `call` | `ChatResponse call(Prompt)` | 抽象，唯一必须实现的方法 |
| `call` | `default String call(String)` / `default String call(Message...)` | 便捷包装；无结果返回 `""` |
| `stream` | `default Flux<ChatResponse> stream(Prompt)` | 默认抛 `UnsupportedOperationException("streaming is not supported")` |
| `getOptions` | `default ChatOptions getOptions()` | 2.0 新入口；默认空 options |
| `getDefaultOptions` | `default ChatOptions getDefaultOptions()` | **`@Deprecated(forRemoval=true)`**，改用 `getOptions()` |
| `stream(String)` / `stream(Message...)` | `Flux<String>` | `StreamingChatModel` 的便捷包装 |

**常见误用**：仍调用 `getDefaultOptions()`；或在只实现 `ChatModel.call` 的模型上直接 `stream()`——默认实现会抛 `UnsupportedOperationException`。

### 1.2 EmbeddingModel

| 方法 | 签名 | 说明 |
|------|------|------|
| `call` | `EmbeddingResponse call(EmbeddingRequest)` | 抽象 |
| `embed` | `default float[] embed(String)` | 单文本向量 |
| `embed` | `abstract float[] embed(Document)` | 单文档向量（抽象） |
| `embed` | `default List<float[]> embed(List<String>)` | 批量文本 |
| `embed` | `default List<float[]> embed(List<Document>, EmbeddingOptions, BatchingStrategy)` | 批量文档 + 分批策略 |
| `embedForResponse` | `default EmbeddingResponse embedForResponse(List<String>)` | 需要 usage/metadata 时用 |
| `dimensions` | `default int dimensions()` | 探测维度 |
| `getEmbeddingContent` | `default String getEmbeddingContent(Document)` | 取参与嵌入的文本 |

**常见误用**：把 `embed(String)` 当异步返回 `Mono`——它是同步 `float[]`；批量文档嵌入方法**必须显式传** `BatchingStrategy`，VectorStore Builder 的默认实现是 `TokenCountBatchingStrategy`（字节码实证）。

### 1.3 Usage 接口（含缓存命中计量）

`Usage`（`org.springframework.ai.chat.metadata`，spring-ai-model 构件）从 `ChatResponse.getMetadata().getUsage()` 取得，全方法规格（javap 实证 2.0.0）：

| 方法 | 签名 | 说明 |
|------|------|------|
| `getPromptTokens` | `Integer getPromptTokens()`（abstract） | 输入 token 数 |
| `getCompletionTokens` | `Integer getCompletionTokens()`（abstract） | 输出 token 数 |
| `getTotalTokens` | `default Integer getTotalTokens()` | 默认 = prompt + completion |
| `getNativeUsage` | `Object getNativeUsage()`（abstract） | 供应商原生用量对象；**多轮累计后为 `null`**（见下） |
| `getCacheReadInputTokens` | `default Long getCacheReadInputTokens()` | 缓存命中的输入 token 数；**供应商不报时返回 `null`**（2.0 新增） |
| `getCacheWriteInputTokens` | `default Long getCacheWriteInputTokens()` | 写入缓存的输入 token 数；**供应商不报时返回 `null`**（2.0 新增） |

缓存计量的供应商支持面（官方 usage-handling 文档实证；详细明细走 `getNativeUsage()`）：

| 供应商 | Cache Read | Cache Write |
|--------|-----------|-------------|
| Anthropic | 有 | 有（`cacheCreationInputTokens`） |
| AWS Bedrock | 有 | 有 |
| OpenAI | 有（`cachedTokens`） | 无 |
| Google Gemini | 有（`cachedContentTokenCount`） | 无 |
| DeepSeek / Mistral / Ollama | 无 | 无 |

**常见误用**：对返回值不做 null 判断直接拆箱——不支持缓存（如本仓 DeepSeek 兼容端点）时两个缓存方法返回 `null` 而不是 0，`long t = usage.getCacheReadInputTokens()` 会抛 NPE；以及从多步 `ChatClient` 交换的响应里读 `getNativeUsage()`——工具循环累计后它就是 `null`，原生明细只能从单次 `ChatModel.call()` 读（累计语义与 `UsageCalculator` 见 [教程 23-SpringAI2-API基准/03-ChatClient与消息API基准 §3.3]）。

## 2. ChatOptions 族

### 2.1 ChatOptions

| 成员 | 签名 |
|------|------|
| getter（8 个） | `getModel()` / `getFrequencyPenalty()` / `getMaxTokens()` / `getPresencePenalty()` / `getStopSequences()` / `getTemperature()` / `getTopK()` / `getTopP()`，全部可空 |
| 复制 | `ChatOptions.Builder<?> mutate()` |
| 静态 | `static ChatOptions.Builder<?> builder()`（返回 `DefaultChatOptionsBuilder`） |
| Builder | `clone()` / `model(String)` / `frequencyPenalty(Double)` / `maxTokens(Integer)` / `presencePenalty(Double)` / `stopSequences(List<String>)` / `temperature(Double)` / `topK(Integer)` / `topP(Double)` / `combineWith(ChatOptions.Builder<?>)` / `build()` |

### 2.2 ToolCallingChatOptions

| 成员 | 签名 |
|------|------|
| getter | `List<ToolCallback> getToolCallbacks()`、`Map<String,Object> getToolContext()` |
| 复制/静态 | `mutate()`、`static builder()` |
| 静态工具 | `mergeToolCallbacks(List, List)`、`mergeToolContext(Map, Map)`、`validateToolCallbacks(List)` |
| Builder | `toolCallbacks(List<ToolCallback>)` / `toolCallbacks(ToolCallback...)` / `toolContext(Map)` / `toolContext(String,Object)` + 继承 2.1 全部方法 |

`DefaultToolCallingChatOptions` 是默认实现：`builder()` 返回 `Builder<?>`，方法集与上面 Builder 接口一致（javap 实证）。

**常见误用**：并非所有 `ChatOptions` 都实现 `ToolCallingChatOptions`——需要工具字段时先做 `instanceof` 判断或直接使用 Provider Builder，禁止盲目强转。

### 2.3 OpenAiChatOptions（`org.springframework.ai.openai`）

实现 `ToolCallingChatOptions` + `StructuredOutputChatOptions`；`DEFAULT_CHAT_MODEL = ChatModel.GPT_5_MINI.asString()`（源码实证，这里的 `ChatModel` 是 OpenAI SDK 的 `com.openai.models.ChatModel`）。构造器 `protected`，新建用 `OpenAiChatOptions.builder()`，实例复制用 `mutate()`。

| 分组 | Builder 方法（参数类型） |
|------|--------------------------|
| 连接/身份 | `baseUrl(String)` `apiKey(String\|ApiKey)` `credential(Credential)` `organizationId(String)` `deploymentName(String)` `azure(Boolean)` `microsoftFoundry(Boolean)` `gitHubModels(Boolean)` `azureOpenAIServiceVersion(AzureOpenAIServiceVersion)` `microsoftFoundryServiceVersion(...)` `timeout(Duration)` `maxRetries(Integer)` `proxy(Proxy)` `customHeaders(Map)` |
| 采样 | `model(String)` `maxTokens(Integer)` `maxCompletionTokens(Integer)` `n(Integer)` `temperature(Double)` `topP(Double)` `frequencyPenalty(Double)` `presencePenalty(Double)` `stop(List<String>)` `seed(Integer)` `logitBias(Map)` `logprobs(Boolean)` `topLogprobs(Integer)` |
| 输出/高级 | `streamUsage(boolean)` `streamOptions(StreamOptions)` `responseFormat(ResponseFormat)` `outputModalities(List)` `outputAudio(AudioParameters)` `toolChoice(Object)` `parallelToolCalls(Boolean)` `store(Boolean)` `user(String)` `metadata(Map)` `reasoningEffort(String)` `verbosity(String)` `serviceTier(String)` `promptCacheKey(String)` `extraBody(Map)` `outputSchema(String)` |
| 工具 | `toolCallbacks(List<ToolCallback>)` / `toolCallbacks(ToolCallback...)` / `toolContext(Map)` / `toolContext(String,Object)` |
| 继承 | `clone()` / `combineWith(ChatOptions.Builder)` / `build()` |

getter 与字段同名（`getBaseUrl` / `getApiKey` / `getCredential` / `getModel` / `getDeploymentName` / `getOrganizationId` / `isMicrosoftFoundry` / `isGitHubModels` / `getTimeout` / `getMaxRetries` / `getProxy` / `getCustomHeaders` / `getFrequencyPenalty` / `getLogitBias` / `getLogprobs` / `getTopLogprobs` / `getMaxTokens` / `getMaxCompletionTokens` / `getN` / `getOutputModalities` / `getOutputAudio` / `getPresencePenalty` / `getResponseFormat` / `getStreamOptions` / `getSeed` / `getStop` / `getStopSequences` / `getTemperature` / `getTopP` / `getToolChoice` / `getUser` / `getParallelToolCalls` / `getStore` / `getMetadata` / `getReasoningEffort` / `getVerbosity` / `getServiceTier` / `getPromptCacheKey` / `getExtraBody` / `getToolCallbacks` / `getToolContext` / `getTopK` / `getOutputSchema`)。

**常见误用**：用 `ChatOptions.builder()` 配 OpenAI 专有字段——它只产出 8 个通用字段；OpenAI 的 `reasoningEffort`/`responseFormat`/`extraBody` 等必须用 `OpenAiChatOptions.builder()`。`getTopK()` 在 OpenAI 实现里返回 `Integer`，但 OpenAI 官方 API 不保证支持该字段。

## 3. Image API

| 类型 | 成员 |
|------|------|
| `ImageModel` | `ImageResponse call(ImagePrompt)`；继承 `Model<ImagePrompt, ImageResponse>` |
| `ImagePrompt` | 构造器 `(List<ImageMessage>)` / `(List<ImageMessage>, ImageOptions)` / `(ImageMessage, ImageOptions)` / `(String, ImageOptions)` / `(String)`；`getInstructions()` / `getOptions()`（`ImageMessage` 构造 `(String)` / `(String, Float weight)`） |
| `ImageResponse` | `getResults()` / `getResult()` / `getMetadata()` |
| `ImageGeneration` | `(Image)` / `(Image, ImageGenerationMetadata)`；`getOutput()` / `getMetadata()` |
| `Image` | `(String url, String b64Json)`；`getUrl()` / `setUrl()` / `getB64Json()` / `setB64Json()`（可变） |
| `ImageOptions` | `getN()` / `getModel()` / `getWidth()` / `getHeight()` / `getResponseFormat()` / `getStyle()` |
| `ImageOptionsBuilder` | `builder()` → `n/model/responseFormat/width/height/style` → `build()` |

**常见误用**：`Image` 与 `Media` 是两套类型——生成结果用 `Image.getUrl()/getB64Json()`，多模态输入用 `Media`。

## 4. Audio API

### 4.1 TTS（文本转语音）

| 类型 | 成员 |
|------|------|
| `TextToSpeechModel` | `TextToSpeechResponse call(TextToSpeechPrompt)`；`default byte[] call(String)`；`getOptions()`；`getDefaultOptions()`（`@Deprecated(forRemoval=true)`） |
| `StreamingTextToSpeechModel` | `Flux<byte[]> stream(String)` / `stream(String, TextToSpeechOptions)` / `Flux<TextToSpeechResponse> stream(TextToSpeechPrompt)` |
| `TextToSpeechPrompt` | `(String)` / `(String, TextToSpeechOptions)` / `(TextToSpeechMessage)` / `(TextToSpeechMessage, TextToSpeechOptions)` |
| `TextToSpeechResponse` | `getResults()` / `getResult()` / `getMetadata()` |
| `Speech` | `(byte[])`；`getOutput()` |
| `TextToSpeechOptions` | `getModel()` / `getVoice()` / `getFormat()` / `getSpeed()`；`static builder()` → `model/voice/format/speed/build` |

Provider 实现：`OpenAiAudioSpeechOptions implements TextToSpeechOptions`（含 `DEFAULT_SPEECH_MODEL/DEFAULT_VOICE/DEFAULT_RESPONSE_FORMAT/DEFAULT_SPEED` 常量）。

### 4.2 ASR（语音转文本）

| 类型 | 成员 |
|------|------|
| `TranscriptionModel` | `AudioTranscriptionResponse call(AudioTranscriptionPrompt)`；`default String transcribe(Resource)` / `transcribe(Resource, AudioTranscriptionOptions)` |
| `AudioTranscriptionPrompt` | `(Resource)` / `(Resource, AudioTranscriptionOptions)` |
| `AudioTranscriptionResponse` | `(AudioTranscription)` / `(AudioTranscription, AudioTranscriptionResponseMetadata)`；`getResult()` / `getResults()` / `getMetadata()` |
| `AudioTranscription` | `(String)`；`getOutput()` / `getMetadata()` / `withTranscriptionMetadata(...)` |
| `AudioTranscriptionOptions` | 接口只有 `getModel()`；Provider 实现 `OpenAiAudioTranscriptionOptions` |

**命名纠错（审计发现的批量虚构）**：`AudioSpeechModel`、`AudioTranscriptionModel`、`SpeechPrompt`、`TranscriptionPrompt` **均不存在**；对应真名是 `TextToSpeechModel`、`TranscriptionModel`、`TextToSpeechPrompt`、`AudioTranscriptionPrompt`。

## 5. Moderation API

| 类型 | 成员 |
|------|------|
| `ModerationModel` | `ModerationResponse call(ModerationPrompt)` |
| `ModerationPrompt` | `(ModerationMessage, ModerationOptions)` / `(String, ModerationOptions)` / `(String)` |
| `ModerationResponse` | `(Generation)` / `(Generation, ModerationResponseMetadata)`；`getResult()` / `getResults()` / `getMetadata()` |
| `Moderation` | `getId()` / `getModel()` / `List<ModerationResult> getResults()` |
| `ModerationResult` | `isFlagged()` / `getCategories()` / `getCategoryScores()` |
| `Categories` | 16 个 `boolean`：`isSexual/isHate/isHarassment/isSelfHarm/isSexualMinors/isHateThreatening/isViolenceGraphic/isSelfHarmIntent/isSelfHarmInstructions/isHarassmentThreatening/isViolence/isDangerousAndCriminalContent/isHealth/isFinancial/isLaw/isPii` |
| `CategoryScores` | 同名 16 个 `double` getter |
| `ModerationOptions` | 接口只有 `getModel()`；`ModerationOptionsBuilder.builder().model(...).build()` |

**常见误用**：`ModerationOptions` 没有分数阈值属性——阈值判断在业务层做；Provider 实现是 `OpenAiModerationOptions`。

## 6. Media

| 类型 | 成员 |
|------|------|
| `Media` | 构造器 `(MimeType, URI)` 与 `(MimeType, Resource)`；`builder()`；`getMimeType()` / `getData()` / `getDataAsByteArray()` / `getId()` / `getName()` |
| `Media.Builder` | `mimeType(MimeType)` / `data(Resource)` / `data(Object)` / `data(URI)` / `id(String)` / `name(String)` / `build()` |
| `MediaContent` | `List<Media> getMedia()`，继承 `Content` |
| `Media.Format` | 静态 MIME 常量：`DOC_PDF/DOC_CSV/DOC_DOC/DOC_DOCX/DOC_XLS/DOC_XLSX/DOC_HTML/DOC_TXT/DOC_MD`、`VIDEO_MKV/VIDEO_MOV/VIDEO_MP4/VIDEO_WEBM/VIDEO_FLV/VIDEO_MPEG/VIDEO_MPG/VIDEO_WMV/VIDEO_THREE_GP`、`IMAGE_PNG/IMAGE_JPEG/IMAGE_GIF/IMAGE_WEBP` |

**语义细节**（源码实证）：`Media(MimeType, URI)` 把 URI 存成字符串，`getDataAsByteArray()` 对 URI 数据会抛 `IllegalStateException("Media data is not a byte[]")`；未给 `name` 时自动生成 `media-{mimeSubtype}-{UUID}`。

**版本边界（`data(...)` 重载面，javap 实证）**：2.0.0 恰好三个重载——`data(Object)` / `data(Resource)` / `data(URI)`，**`data(Object)` 是兜底形态，byte[]/String/URL 都从它走**。类型化重载 `data(byte[])` / `data(String)` / `data(URL)` 是 **⚠2.0.1+ 形态**（官方 upgrade-notes「Typed data() Overloads Replace data(Object)」；该版本同时把 `data(Object)` 删除——静态类型为 `Object` 的实参将编译不过，需先窄化到具体类型）。2.0.0 代码写 `data(Object)` 合法且必要，不要预写 2.0.1 的窄化重载。

**常见误用**：类名是 `Media.Format`，不是 `MediaFormat`；`Media.Format` 里**没有音频 MIME 常量**，音频要自己 `MimeType.valueOf("audio/mpeg")`。

## 7. RAG API

```mermaid
classDiagram
    class VectorStore {
        <<interface>>
        +getName()
        +add(List~Document~)
        +delete(Filter.Expression)
        +similaritySearch(SearchRequest)
    }
    class DocumentWriter {
        <<interface>>
        +accept(List~Document~)
    }
    class VectorStoreRetriever {
        <<interface>>
        +similaritySearch(SearchRequest)
    }
    class SearchRequest {
        +builder() Builder
        +getQuery()
        +getTopK()
        +getSimilarityThreshold()
        +getFilterExpression()
    }
    class Document {
        +builder() Builder
        +getId()
        +getText()
        +getScore()
        +getMetadata()
    }
    class Filter_Expression["Filter.Expression"] {
        +type()
        +left()
        +right()
    }
    DocumentWriter <|-- VectorStore
    VectorStoreRetriever <|-- VectorStore
    VectorStore ..> Document : 写入与返回
    VectorStore ..> SearchRequest : 检索参数
    SearchRequest ..> Filter_Expression : filterExpression
```

读图引导：`VectorStore` 同时继承写入侧 `DocumentWriter` 与检索侧 `VectorStoreRetriever`，两条能力分别对应 `add/accept` 与 `similaritySearch`；检索参数集中在 `SearchRequest`，过滤条件再下沉到 `Filter.Expression`，文档载荷统一是 `Document`（`getScore()` 只在检索命中时才有值）。

### 7.1 VectorStore

| 成员 | 签名 |
|------|------|
| 继承 | `extends DocumentWriter, VectorStoreRetriever` |
| `getName` | `default String getName()` |
| 写入 | `abstract void add(List<Document>)`；`default void accept(List<Document>)` |
| 删除 | `abstract void delete(List<String>)`；`abstract void delete(Filter.Expression)`；`default void delete(String)` |
| 检索 | `List<Document> similaritySearch(SearchRequest)`（来自 `VectorStoreRetriever`）；`default List<Document> similaritySearch(String)` |
| 原生客户端 | `default <T> Optional<T> getNativeClient()` |
| Builder | `VectorStore.Builder`：`observationRegistry(...)` / `customObservationConvention(...)` / `batchingStrategy(...)` / `build()` |

`SimpleVectorStore`（内存实现）：`static builder(EmbeddingModel)`，另可 `save(File)` / `load(File)` / `load(Resource)`。

**常见误用**：`vectorStore.add(document)` 单条不存在——只收 `List<Document>`；删除单条用 `delete(String id)`。

### 7.2 SearchRequest

| 成员 | 签名 |
|------|------|
| 字段 | `getQuery()` / `getTopK()` / `getSimilarityThreshold()` / `getFilterExpression()` / `hasFilterExpression()` |
| 静态 | `builder()`；`from(SearchRequest)`（复制） |
| 常量 | `SIMILARITY_THRESHOLD_ACCEPT_ALL = 0.0`；`DEFAULT_TOP_K = 4`（字节码实证） |
| Builder | `query(String)` / `topK(int)` / `similarityThreshold(double)` / `similarityThresholdAll()` / `filterExpression(Filter.Expression)` / `filterExpression(String)` / `build()` |

**审计纠错**：`SearchRequest.SimilarityThreshold` **不存在**（javap 找不到该类）；"接受全部"用常量 `SIMILARITY_THRESHOLD_ACCEPT_ALL` 或 Builder 的 `similarityThresholdAll()`。

### 7.3 Document

| 成员 | 签名 |
|------|------|
| 构造器 | `(String text)` / `(String, Map)` / `(String id, String text, Map)` / `(Media, Map)` / `(String id, Media, Map)` |
| Builder | `idGenerator(IdGenerator)` / `id(String)` / `text(String)` / `media(Media)` / `metadata(Map)` / `metadata(String,Object)` / `score(Double)` / `build()` |
| 读取 | `getId()` / `getText()` / `isText()` / `getMedia()` / `getMetadata()` / `getScore()` / `getContentFormatter()` / `getFormattedContent(...)` |
| 复制 | `mutate()` → `Document.Builder` |

**常见误用**：`getScore()` 默认 `null`——只有检索命中的结果才带分数，自己 `new Document` 不会自动算分；无参构造器不存在。

### 7.4 过滤表达式

| 类型 | 成员 |
|------|------|
| `Filter.Expression`（record） | `(ExpressionType, Operand left)` 一元；`(ExpressionType, Operand left, Operand right)` 二元；`type()` / `left()` / `right()` |
| `Filter.ExpressionType` | `AND OR EQ NE GT GTE LT LTE IN NIN NOT ISNULL ISNOTNULL`（13 个，javap 计数） |
| `Filter.Key` / `Filter.Value` | 两个 record，分别包 `String key()` 与 `Object value()` |
| `FilterExpressionBuilder` | `eq/ne/gt/gte/lt/lte(String,Object)`、`and/or(Op,Op)`、`in/nin(String, Object...)`、`in/nin(String, List)`、`isNull/isNotNull(String)`、`group(Op)`、`not(Op)` |
| `FilterExpressionBuilder.Op` | `build()` → `Filter.Expression`；`expression()` → `Filter.Operand` |

**常见误用**：类名不是 `FilterExpression`——表达式类型是 `Filter.Expression`，构造器是 `FilterExpressionBuilder`；`SearchRequest.filterExpression(String)` 收的是文本表达式（如 `"tenant == 't1'"`），不是 DSL 对象。

### 7.5 ETL：Reader / Transformer / Splitter

| 类型 | 签名 |
|------|------|
| `DocumentReader` | `extends Supplier<List<Document>>`；`default List<Document> read()`（委托 `get()`） |
| `DocumentTransformer` | `extends Function<List<Document>, List<Document>>`；`default List<Document> transform(List<Document>)` |
| `TextSplitter`（abstract） | `apply(List<Document>)` / `split(List<Document>)` / `split(Document)` / `isCopyContentFormatter()` / `setCopyContentFormatter(boolean)` / `protected abstract splitText(String)` |
| `TokenTextSplitter` | 全部 5 个公开构造器自 2.0.0-M3 起 `@Deprecated(forRemoval=true)`；唯一基准 `static builder()` |
| `TokenTextSplitter.Builder` | `withEncodingType(EncodingType)` / `withChunkSize(int)` / `withMinChunkSizeChars(int)` / `withMinChunkLengthToEmbed(int)` / `withMaxNumChunks(int)` / `withKeepSeparator(boolean)` / `withPunctuationMarks(List<Character>)` / `build()` |

**常见误用**：`DocumentReader.read(Resource)` 带参形态不存在（见 [23/02 §4]）；`TextSplitter` 是抽象类，直接 `new TextSplitter()` 编译不过。

## 8. 评估 API

| 类型 | 成员 |
|------|------|
| `Evaluator`（函数式接口） | `EvaluationResponse evaluate(EvaluationRequest)`；`default String doGetSupportingData(EvaluationRequest)`（把 `getDataList()` 的文本按换行拼接） |
| `EvaluationRequest` | `(String userText, String responseContent)` / `(List<Document>, String)` / `(String, List<Document>, String)`；`getUserText()` / `getDataList()` / `getResponseContent()` |
| `EvaluationResponse` | `(boolean pass, float score, String feedback, Map)` / `(boolean pass, String feedback, Map)`；`isPass()` / `getScore()` / `getFeedback()` / `getMetadata()` |
| `RelevancyEvaluator` | `(ChatClient.Builder)`；`static builder()` → `chatClientBuilder(...)` / `promptTemplate(PromptTemplate)` / `build()`；模型回答 `yes` 时 pass=true、score=1（源码实证） |
| `FactCheckingEvaluator` | `forBespokeMinicheck(ChatClient.Builder)`；`static builder(ChatClient.Builder)` → `evaluationPrompt(String)` / `build()` |

**审计纠错**：`EvaluationResult` 类型不存在——评估结论就装在 `EvaluationResponse` 的 `pass/score/feedback/metadata` 四个分量里。

## 9. 全局替换规则

| 从（旧/虚构） | 到（2.0.0 基准） |
|--------------|-----------------|
| `getDefaultOptions()` | `getOptions()`（旧方法 `forRemoval`） |
| `ChatOptions.builder()` 配专有字段 | `<Provider>ChatOptions.builder()`（如 `OpenAiChatOptions.builder()`） |
| `AudioSpeechModel` / `SpeechPrompt` | `TextToSpeechModel` / `TextToSpeechPrompt` |
| `AudioTranscriptionModel` / `TranscriptionPrompt` | `TranscriptionModel` / `AudioTranscriptionPrompt` |
| `MediaFormat` | `Media.Format` |
| `SearchRequest.SimilarityThreshold` | 常量 `SIMILARITY_THRESHOLD_ACCEPT_ALL` / `similarityThresholdAll()` |
| `FilterExpression` 类 | `Filter.Expression` + `FilterExpressionBuilder` |
| `EvaluationResult` | `EvaluationResponse`（pass/score/feedback/metadata） |
| `vectorStore.add(document)` | `add(List<Document>)` / `accept(List<Document>)` |

## 附：官方 ETL 页能力对照——元数据富化 Transformer 与 JsonReader JSON Pointer

> **定位**：官方 ETL 文档（etl-pipeline）用两整节讲的两个 `DocumentTransformer`（LLM 给文档块补关键词/摘要元数据），以及 `JsonReader` 的 JSON Pointer 定位读取，本仓此前零覆盖——本节按铁律 0 以本地 jar + sources 实证补齐（2026-11-08）。承接 §7.5 的 ETL 三件套表；两个 Transformer 正是"检索前给块补检索性元数据"的标准件。

### 附.1 包位移警示（1.x → 2.0.0）

| 类 | 1.x 位置（凭记忆 import 必错） | 2.0.0 真实位置（jar 实证） |
|----|------------------------------|---------------------------|
| `KeywordMetadataEnricher` / `KeywordMetadataEnricher.Builder` | `org.springframework.ai.transformer`（spring-ai-commons） | `org.springframework.ai.model.transformer`（**spring-ai-model** 构件） |
| `SummaryMetadataEnricher` / `SummaryMetadataEnricher.SummaryType` | 同上 | 同上 |

`JsonReader` 无包位移（`org.springframework.ai.reader`，spring-ai-commons，2.0.0 沿用 jackson 3.x `tools.jackson`）。

### 附.2 KeywordMetadataEnricher（关键词富化）

| 成员 | 签名（javap + sources 实证） | 说明 |
|------|------------------------------|------|
| metadata 键 | 常量 `EXCERPT_KEYWORDS_METADATA_KEY = "excerpt_keywords"` | 抽取结果写入文档 metadata 的键 |
| 构造器① | `(ChatModel chatModel, int keywordCount)` | `keywordCount` 必须 ≥1（`Assert.isTrue`，违者 `IllegalArgumentException`） |
| 构造器② | `(ChatModel chatModel, PromptTemplate keywordsTemplate)` | 自带模板时占位符须含 `context_str`（常量 `CONTEXT_STR_PLACEHOLDER`） |
| 静态工厂 | `static Builder builder(ChatModel)` → `keywordCount(int)`（≥1）/ `keywordsTemplate(PromptTemplate)` / `build()` | 模板与 keywordCount 同给时 **keywordCount 被忽略并打 warn** |
| 内置模板 | 常量 `KEYWORDS_TEMPLATE = "{context_str}. Give %s unique keywords for this document. Format as comma separated. Keywords: "` | `%s` 被 keywordCount 替换 |
| 行为 | `apply(List<Document>)`：每文档取全文填 `context_str` 调一次 LLM，返回的逗号分隔关键词串写入 `excerpt_keywords` | LLM 返回 null 则该文档不写此键 |

### 附.3 SummaryMetadataEnricher（摘要富化，前后相邻共享）

| 成员 | 签名（javap + sources 实证） | 说明 |
|------|------------------------------|------|
| 构造器① | `(ChatModel chatModel, List<SummaryType> summaryTypes)` | 等价于模板取默认、`metadataMode` 取 `MetadataMode.ALL` |
| 构造器② | `(ChatModel, List<SummaryType>, String summaryTemplate, MetadataMode metadataMode)` | `summaryTemplate` 不得为空白（`Assert.hasText`） |
| 枚举 | `SummaryType.{ PREVIOUS, CURRENT, NEXT }` | 摘要类型三选（可组合传 List） |
| metadata 键 | `section_summary` / `prev_section_summary` / `next_section_summary`（私有常量，非公开 API） | 对应 CURRENT / PREVIOUS / NEXT |
| 边界 | 首块**不写** `prev_section_summary`、末块**不写** `next_section_summary`（`i>0` / `i<size-1` 才写） | 传了 PREVIOUS/NEXT 但块不够时静默缺键 |
| 默认值 | `summaryTypes` 传空 → 只做 `CURRENT` | — |
| 内置模板 | 常量 `DEFAULT_SUMMARY_EXTRACT_TEMPLATE`（"Here is the content of the section: … Summarize the key topics and entities…"） | 占位符 `context_str` 填 `getFormattedContent(metadataMode)` 后的文本 |

### 附.4 最小用例

```java
// 用法示意（2.0.0 真实 API；文件级 imports 供照抄）：
// import java.util.List;
// import org.springframework.ai.document.Document;
// import org.springframework.ai.chat.model.ChatModel;
// import org.springframework.ai.model.transformer.KeywordMetadataEnricher;
// import org.springframework.ai.model.transformer.SummaryMetadataEnricher;
// import org.springframework.ai.model.transformer.SummaryMetadataEnricher.SummaryType;
List<Document> enrich(List<Document> docs, ChatModel chatModel) {
    // 关键词富化：Builder 形态，每文档一次 LLM 调用，结果进 metadata["excerpt_keywords"]
    KeywordMetadataEnricher keywords = KeywordMetadataEnricher.builder(chatModel)
            .keywordCount(5)                                   // 必须 ≥1，违者 IllegalArgumentException
            .build();
    List<Document> withKeywords = keywords.apply(docs);

    // 摘要富化：本节 + 下一节两路；首块无 prev、末块无 next（边界静默缺键）
    SummaryMetadataEnricher summaries = new SummaryMetadataEnricher(
            chatModel, List.of(SummaryType.CURRENT, SummaryType.NEXT));
    return summaries.apply(withKeywords);
}
```

### 附.5 JsonReader 的 JSON Pointer 定位读取

| 成员 | 签名（javap + sources 实证） | 说明 |
|------|------------------------------|------|
| 构造器① | `(Resource resource)` | 不带 keys，正文无键可拼 → Document text 退为整条记录 Map 的 toString |
| 构造器② | `(Resource resource, String... jsonKeysToUse)` | 命中键以"键: 值"行拼为 text；**全不命中则退回整个 Map 的 toString** |
| 构造器③ | `(Resource, JsonMetadataGenerator, String...)` | 自定义 metadata 生成器（默认 `EmptyJsonMetadataGenerator`） |
| 全量读取 | `List<Document> get()` | 根节点是数组 → 每元素一个 Document；否则单个 Document |
| **Pointer 读取** | `List<Document> get(String pointer)` | `pointer` 为 **RFC 6901 JSON Pointer**（如 `/customers`、`/data/items`），经 `at(pointer)` 定位子树后再按上面规则拆 Document |
| 失败语义 | 定位落空（`isMissingNode`）→ `IllegalArgumentException("Invalid JSON Pointer: " + pointer)`；JSON 解析失败 → `RuntimeException` | 不存在静默空列表这回事，指针写错当场抛 |

**与 `jsonKeysToUse` 的分工**：构造器的 keys 管"取哪些字段当正文"，`get(pointer)` 管"大 JSON 只取哪棵子树"——两者正交，可同用。

## 10. 总结与自测

| 概念 | 一句话 |
|------|--------|
| 模型接口 | `Model<TReq,TRes>.call()` + `StreamingModel.stream()`；各模态以 `XxxModel` 独立接口收口 |
| ChatOptions | 通用 8 字段；Provider 专有字段必须用 Provider Builder |
| Usage | 六方法接口；缓存读/写是 default Long、供应商不报返回 `null`；多轮累计后 `getNativeUsage()` 为 null |
| Media | MIME + URI/Resource/byte[]；媒体常量在 `Media.Format`；`data(...)` 2.0.0 仅 Object/Resource/URI 三重载 |
| RAG | `VectorStore` + `SearchRequest` + `Document` + `Filter.Expression` 四件套 |
| 评估 | `Evaluator.evaluate(EvaluationRequest)` → `EvaluationResponse`，无 `EvaluationResult` |

**合上书自测**：

1. TTS/ASR 的真实接口名分别是什么？审计中的四个虚构类名各对应谁？
2. `SearchRequest` 的默认 `topK` 与"接受全部"常量值是多少？`SearchRequest.SimilarityThreshold` 存在吗？
3. `EvaluationResponse` 的四个分量是什么？为什么找不到 `EvaluationResult`？
