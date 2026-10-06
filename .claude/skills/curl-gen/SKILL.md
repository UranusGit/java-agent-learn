---
name: curl-gen
description: 读取 Spring Boot controller 源码，为指定接口方法生成可直接导入 Postman 的 curl 命令。触发词如「生成 xxx 的 curl」「给这个接口出个 curl」「导入 postman 测一下」等。凡用户给出 controller 方法（如 demo.demo05.platform.controller.RobotController#robots）要求生成 curl，一律先用本 skill。只读源码，不改任何文件。
---

# Controller → Postman 可导入 curl 命令生成

核心信念：**curl 是 controller 真实签名的镜像**——URL、HTTP 方法、参数形态全部从源码实证拼接，禁止凭记忆或猜字段名。生成结果必须能直接粘进 Postman（Import → Raw text）或终端执行。

**★ 强制收尾（本 skill 的组成部分，不是可选项）**：每次生成 curl 后，**必须执行 `pbcopy` 把命令体写入剪切板并告知用户「已复制」**，然后本轮才算完成——只输出 curl 文本不送剪切板 = 任务没做完。此步与"生成"同时发生，禁止延后或省略（历史上曾因漏跑此步被用户纠正，2026-10-06 升格为强制条文）。

## 0. 硬边界

- **只读** `src/main/java/demo/demoXX/**` 源码，不改任何文件。
- 字段名、类型、必填性以真实代码为准——`@RequestBody` 的 record 必须打开读它的组件定义，嵌套 record 一路递归读到底，禁止猜。
- 输出精简：只带 `--request`、`--url`、`--header 'Content-Type: application/json'`（有 body 时）与 `--data`。不堆 `User-Agent`/`Accept-Encoding` 等噪音头（Postman 自己会加）。

## 1. 拼接流程

1. **定位方法**：读 controller 类，取类级 `@RequestMapping` 前缀 + 方法级 `@GetMapping`/`@PostMapping`/`@PutMapping`/`@DeleteMapping`/`@RequestMapping(method=...)` 路径，拼出完整 URL。端口默认 `8081`（本项目约定），host `127.0.0.1`。
2. **判 HTTP 方法**：注解决定；类/方法都无映射时按 Spring 默认（全部 method 接受）→ 提示用户确认，默认按 POST 处理。
3. **判参数形态**（对每个方法参数）：
   - **`@RequestBody Record req`** → 打开该 record 读组件，生成 JSON body（见 §2）。
   - **`@RequestParam`**（含无注解的简单类型参数，如 `String robotId`）→ 拼到 query string：`--url 'http://127.0.0.1:8081/...?robotId=test'`。必填（`required=true` 默认）给样例值；可选的省略并加注释说明。
   - **`@PathVariable`** → 替换路径中的 `{var}` 占位。
   - **`@RequestHeader`** → 转 `--header`。
   - **无参数** → 无 body，`--data` 整段省略。
4. **特殊注意——GET + `@RequestBody` 是合法的**（如 `@GetMapping("/robots")` 配 `@RequestBody`）：curl 照常带 `--data`，但要在输出旁用一行注释提醒读者「GET 带 body，浏览器地址栏测不了，只能 curl/Postman」。

## 2. JSON body 生成规则（record 递归展开）

- **字段名 = record 组件名**（Jackson 默认按组件名序列化，本项目 record 无 `@JsonProperty` 改名；若个别 record 有，以注解为准）。
- **样例值按类型给**，保证 Postman 导入后直接能发：
  - `String` → 有语义的占位值（`robotId` → `"test"`，`message` → `"你好"`）；枚举 → 取第一个枚举常量。
  - `int`/`long`/`Integer` → `0`（分页类字段如 `page`/`count` 给 `1`/`10` 更贴近真实用法）。
  - `boolean` → `true`。
  - `LocalDateTime`/`Instant`/日期 → ISO 字符串（`"2026-01-01T00:00:00"`）。
  - **嵌套 record** → 递归展开成 `{...}`，内部字段同样按类型给值。
  - **`List<Record>` / 数组** → `[ { 一个元素 } ]`。
  - **`Map<String, X>`** → `{"key": <X 的样例值>}`。
- **顶层用多行缩进 JSON**（照用户样例的 `--data '{...}'` 形态，单引号包裹，字段每行一个），便于 Postman 导入后阅读修改。
- record 组件若超过 ~8 个，值可精简但**字段一个不能少**（少字段可能 400/校验失败）。

## 3. 输出格式

对每个方法输出一段：

```bash
# RobotController#robots —— GET /demo05/platform/robots（GET 带 body：仅 curl/Postman 可测）
curl --request GET \
  --url http://127.0.0.1:8081/demo05/platform/robots \
  --header 'Content-Type: application/json' \
  --data '{
    "page": 1,
    "count": 10
}'
```

- 首行注释 = `类#方法 —— METHOD 完整路径`（+ 特殊提醒）。
- **一次只生成一个**：用户点名哪个方法就只给哪个；没点名时先问清楚，不要批量。
- **★ 生成后必须送剪切板（强制，见文首强制收尾条文）**（macOS 用 `pbcopy`）：把去掉首行注释、可直接粘贴的 curl 命令体写入临时文件再 `pbcopy < /tmp/curl-gen.txt`，并告知用户「已复制，去 Postman 里 Import → Raw text 直接粘贴」。注意首行 `# 注释` **不进剪切板**（Postman 导入 raw curl 不认注释），注释只在对话中展示。
- 用户明确要求落盘时写到仓库根 `curls/` 目录，不碰 `src/`；默认不落盘。

## 4. 自检（生成后逐条过）

1. URL 前缀拼接正确（类级 + 方法级，无重复 `/`、无漏段）。
2. HTTP 方法与注解一致。
3. body 字段与 record 组件**逐字一致**（含嵌套）——这是最容易错的一步，必须回看源码核对。
4. 无 body 的请求不带 `--data`；GET+body 已加提醒注释。
5. 单引号内的 JSON 无转义破损（命令可直接在 zsh 粘贴执行）。
6. **已执行 `pbcopy` 送剪切板并告知用户**——没跑这步就回去补跑，输出文本不算完成。
