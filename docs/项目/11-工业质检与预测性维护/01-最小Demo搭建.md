# 项目 11：工业质检与预测性维护 — 01-最小 Demo 搭建

> **定位**：把"传感时序接入 + 统计异常检测"的最小内核跑起来——进程内传感器模拟器、内存滑动窗口、EWMA 统计检测、异常信号事件流。本篇刻意不用 LLM（先让"数据进得来、异常测得准"），后续迭代的视觉质检/PdM 成型/工单全部消费这份检测信号。**本篇是全项目「学习态」的锚点：一个包 `demo.demo11`、单应用、端口 8081、单 profile `demo11`**（与 [00-需求分析与架构设计 §3.1] 一致：MQTT/TDengine 等生产态接入在此以进程内等价物承载）。
>
> **本篇组织 = 步骤流**：5 个步骤，每步一小段代码（每块 ≤50 行，整类替换块除外）+ `✅ 立即验证`（完整 curl + 预期输出原文 + 一行失败排查，内联本步）。**抄完一步、跑一步、看到效果，再进下一步**；所有类只在被使用的步骤出现——检测（步骤 3）、模拟器（步骤 4）互不提前。
>
> 「遇到阻塞？→ [教程 04-企业级架构主干/10-容错与弹性设计 §异常检测]、[教程 01-WebFlux与响应式编程/01-Reactor核心]、[教程 01-WebFlux与响应式编程/03-Sinks详解]；API 真实性以 [附录 05-SpringAI2-API基准] 为准」

---

## 1. 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 传感器时序接入 → 内存滑动窗口 → EWMA 异常检测 → 异常信号事件流（"数据进得来、异常测得准"） |
| **影响了哪些模块** | 全新代码库（这是地基，无历史包袱）——predict 域的接入、窗口、检测、事件流 |
| **架构如何演进** | 零 LLM 的确定性数据管线：传感器模拟器/演练注入 → `SensorIngestService` → `EwmaAnomalyDetector` → `AnomalyEventSink` 事件流 |
| **上一版痛点是什么** | **首迭代豁免**——痛点是**将要暴露的**：质检靠人眼、维护靠事后，后续迭代全部消费这份检测信号 |

### 1.1 本节核对（四问）

- [ ] 第 3 行"架构演进"与 §3 步骤流的类链（模拟器/注入 → SensorIngestService → EwmaAnomalyDetector → AnomalyEventSink）一一对应，无缺件
- [ ] 第 4 行"将要暴露的痛点"三个（质检靠人眼 / CV+LLM 接力未建 / 信号无可读解释）分别指向 02 / 03 迭代，映射一致

## 2. 目标与量化验收

| # | 目标 | 验收 |
|---|------|------|
| 1 | 数据接入 | 读数 100% 进内存滑动窗口（字段不丢，步骤 2 窗口查询可点数） |
| 2 | 检测有效 | 注入已知异常（振动突增），EWMA 触发率 ≥ 95%（步骤 3/5 演练可复现） |
| 3 | 误报可控 | 正常工况误触发率 < 3%（步骤 3 连续正常注入 + §5 回归） |
| 4 | 实时性 | 检测延迟 < 1s（注入 → SSE 信号事件） |
| 5 | 零成本 | 检测全程零 LLM Token（纯统计；日志无任何模型调用） |

**本迭代明确不做**：LLM 解释（03 篇）、视觉质检（02 篇）、工单（05 篇）、边缘部署（04 篇）。

### 2.1 本节核对（目标与量化验收）

- [ ] 五项验收与本迭代明确不做的范围（LLM 解释/质检/工单/边缘）无冲突——v1 全程零 LLM
- [ ] 验收项 1/2/4 都能在步骤 2/3 的 `✅ 立即验证` 里找到对应 curl 判据；项 3/5 在 §5 全篇回归

## 3. 步骤流（抄一步、跑一步）

> 本篇结束时你会建成的结构总览（**代码按步骤逐步出现，不要提前抄**；落位与 [00-需求分析与架构设计 §3.1 终态树] 的 predict 域 v1 行逐字一致）：
>
> ```
> demo.demo11/
> ├── ApplicationDemo11.java              # 步骤 1：启动类放包根，组件扫描覆盖全部子包
> └── plant/                              # 工厂平台主体（生产态独立服务）：各语义域随迭代长出，本篇只建 predict/
>     └── predict/                        # 语义域·设备预测性维护（01 地基 + 03 成型）
>         ├── controller/
>         │   └── AnomalyController.java  # 步骤 2 骨架（注入+窗口查询）→ 步骤 3 增量（SSE 流+告警台账）
>         ├── config/
>         │   └── SensorIngestConfig.java # 步骤 4：传感器模拟器装配（MQTT 的学习态等价）
>         ├── SensorReading.java          # 步骤 2：时序读数 record
>         ├── SensorIngestService.java    # 步骤 2（接入+内存环形窗口）→ 3 增量（接检测）→ 4 增量（模拟器产数 simulate）
>         ├── EwmaAnomalyDetector.java    # 步骤 3：EWMA 统计异常检测（零 LLM 地基）
>         ├── StatSignal.java             # 步骤 3：统计信号 record
>         └── AnomalyEventSink.java       # 步骤 3：异常事件汇（SSE 出口 + 告警台账）
> ```

### 步骤 1：应用骨架跑起来

**为什么**（三问）：①应用骨架是干什么的？——`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo11.yaml`。②为什么此刻需要、不引入会怎样？——**profile 名必须与配置文件名逐字一致**，否则配置整份不生效（本项目通用缺陷）；启动类放包根，`@SpringBootApplication` 的组件扫描才能覆盖 `plant/` 全部子包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。③为什么这么写？——包根 `demo.demo11` 下只设 `plant/` 一个一级包（平台是内聚的质检维护服务，见 00 篇 §3.1），后续语义域目录在 `plant/` 内长出，启动类一次到位永不挪窝。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  config:
    import: optional:file:.env[.properties]   # 环境变量从 .env 装载（可选文件，缺失不报错）
  profiles:
    active: demo11
```

`src/main/resources/application-demo11.yaml`（业务配置，新建）：

```yaml
spring:
  application:
    name: demo11
  ai:
    openai:
      base-url: https://api.deepseek.com          # v1 未调用 LLM；02 篇起作为默认模型通道
      api-key: ${DEEPSEEK_API_KEY:sk-placeholder} # 环境变量，不落明文；placeholder 避免启动失败
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo11/ApplicationDemo11.java`：

```java
package demo.demo11;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo11 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo11.class, args);
    }
}
```

**工程基线**：pom 由 spring-boot-starter-parent 4.1.0 管理，依赖只要三件——`spring-boot-starter-webflux`（响应式 Web）、`spring-ai-starter-model-openai`（02 篇起复用）、`lombok`，以及 `dependencyManagement` 里的 `spring-ai-bom` 2.0.0。**v1 不新增任何依赖**——MQTT（`spring-integration-mqtt`）与 TDengine（`taos-jdbcdriver`/`spring-boot-starter-jdbc`）是生产态接入件，学习态用进程内等价物承载（见步骤 2 三问与 §4 生产态升级）。

**✅ 立即验证**：

```bash
export DEEPSEEK_API_KEY=sk-xxx            # v1 用不到，但避免启动时占位符告警
mvn spring-boot:run
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo11 in 2.1 seconds
Netty started on port 8081
```

#### 失败排查

端口还是 8080 → profile 没生效，检查 `active: demo11` 与文件名 `application-demo11.yaml` 是否逐字一致。

---

### 步骤 2：传感接入与内存滑动窗口（TDengine 的学习态等价）

**为什么**（三问）：①这两个类是干什么的？——`SensorReading` 是一次读数的不可变 record（设备 + 振动 + 温度 + 时间戳，字段与生产态设备 payload 一致）；`SensorIngestService` 是接入管线：读数进**每设备一条内存环形窗口**（TDengine 时序库的学习态等价——窗口语义即"最近 N 个读数可查"，与生产态查询接口同形）；MQTT/OPC-UA 的学习态等价（进程内传感器模拟器）分两步兑现——本步先立 `POST /ingest` 演练注入端点，模拟器定时产数在步骤 4 与其消费者同到（TDengine 时序库的学习态等价——窗口语义即"最近 N 个读数可查"，与生产态查询接口同形）。②为什么此刻需要？——v1 的第一句验收是"数据进得来"，先立接入与可观察出口（窗口查询端点），下一步的检测才有真值可读；**检测本步不出现**（零提前——它被消费的步骤 3 才登场）。③为什么这么写？——窗口用 `ArrayDeque` 满即弹头（环形语义），查询出口让"库里有几条、字段丢没丢"能被 curl 点数，这正是生产态 `SELECT ... ORDER BY ts DESC LIMIT n` 的接口化等价；`SENSOR|` 结构化日志行是接入侧的 grep 出口。

`demo/demo11/plant/predict/SensorReading.java`：

```java
package demo.demo11.plant.predict;

import java.time.Instant;

/** 一次传感器读数：设备 + 振动 + 温度 + 时间戳（字段名与生产态设备 payload 一致）。 */
public record SensorReading(String deviceId, double vibration, double temp, Instant ts) {}
```

`demo/demo11/plant/predict/SensorIngestService.java`：

```java
package demo.demo11.plant.predict;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;

/** 传感接入：读数进每设备内存环形窗口（TDengine 的学习态等价，窗口查询接口即替换缝）。 */
@Slf4j
@Service
public class SensorIngestService {

    /** 窗口容量：每设备保留最近 120 个读数（生产态 = 时序库按时间窗查询）。 */
    static final int WINDOW_SIZE = 120;

    private final Map<String, Deque<SensorReading>> windows = new ConcurrentHashMap<>();

    /** 接入一条读数：进环形窗口 + 结构化日志（检测在步骤 3 接线）。 */
    public SensorReading ingest(SensorReading r) {
        Deque<SensorReading> window = windows.computeIfAbsent(r.deviceId(), k -> new ArrayDeque<>());
        synchronized (window) {
            window.addLast(r);
            if (window.size() > WINDOW_SIZE) {
                window.removeFirst();
            }
        }
        // SENSOR| 结构化日志行：接入侧唯一 grep 出口（字段不丢可在此核对）
        log.info("SENSOR|ingest device={} vibration={} temp={}", r.deviceId(), r.vibration(), r.temp());
        return r;
    }

    /** 窗口查询：生产态 = SELECT ... ORDER BY ts DESC LIMIT n（接口形态一致）。 */
    public Deque<SensorReading> window(String deviceId) {
        return windows.getOrDefault(deviceId, new ArrayDeque<>());
    }
}
```

`demo/demo11/plant/predict/controller/AnomalyController.java`（薄壳：`POST /ingest` 是**演练注入端点**——生产态由 MQTT 上报触发，学习态用 curl 确定性注入异常做验证；`GET /window/{deviceId}` 是窗口点数出口）：

```java
package demo.demo11.plant.predict.controller;

import java.time.Instant;
import java.util.List;

import demo.demo11.plant.predict.SensorIngestService;
import demo.demo11.plant.predict.SensorReading;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/demo11/predict/anomalies")
public class AnomalyController {

    private final SensorIngestService ingest;

    public AnomalyController(SensorIngestService ingest) {
        this.ingest = ingest;
    }

    /** 演练注入：MQTT 上报的学习态等价（curl 确定性注入，供检测验证）。
     *  ts 服务端兜底——演练注入不必构造时间戳，"上报时刻即 ts"与生产态语义一致。 */
    @PostMapping("/ingest")
    public SensorReading ingest(@RequestBody SensorReading reading) {
        SensorReading normalized = reading.ts() == null
                ? new SensorReading(reading.deviceId(), reading.vibration(), reading.temp(), Instant.now())
                : reading;
        return ingest.ingest(normalized);
    }

    /** 窗口查询：设备最近读数（TDengine 查询的接口化等价，验收项 1 的点数出口）。 */
    @GetMapping("/window/{deviceId}")
    public List<SensorReading> window(@PathVariable String deviceId) {
        return List.copyOf(ingest.window(deviceId));
    }
}
```

**✅ 立即验证**（重启应用 → 注入 3 条读数 → 点数窗口）：

```bash
GW=http://localhost:8081

# 注入 3 条正常读数（vibration 0.40 附近）
for i in 1 2 3; do
  curl -s -X POST "$GW/demo11/predict/anomalies/ingest" -H "Content-Type: application/json" \
    -d '{"deviceId":"pump-01","vibration":0.40,"temp":65.0}'
  echo
done
# 预期输出（3 条，ts 为当次时间戳）：
# {"deviceId":"pump-01","vibration":0.4,"temp":65.0,"ts":"2026-09-11T09:00:01.100200300Z"}
# {"deviceId":"pump-01","vibration":0.4,"temp":65.0,"ts":"2026-09-11T09:00:01.201202300Z"}
# {"deviceId":"pump-01","vibration":0.4,"temp":65.0,"ts":"2026-09-11T09:00:01.302303400Z"}

# 点数窗口：3 条全部落窗、字段不丢
curl -s "$GW/demo11/predict/anomalies/window/pump-01" | grep -o '"deviceId"' | wc -l
# 预期输出：3

# 应用控制台（mvn spring-boot:run 前台输出）应出现接入日志行，形如：
# SENSOR|ingest device=pump-01 vibration=0.4 temp=65.0  （注入 3 条则有 3 行）
```

#### 失败排查

404 → 启动类不在 `demo.demo11` 包根（组件扫描没盖住 `plant/`）；窗口点数为 0 → `POST /ingest` 返回体是否 400（请求体字段名与 `SensorReading`（deviceId/vibration/temp）不一致，`ts` 不用传——服务端兜底）。

---

### 步骤 3：EWMA 统计检测 + 异常信号事件流（零 LLM 地基）

**为什么**（三问）：①这三个类是干什么的？——`EwmaAnomalyDetector` 是"统计预筛"层（EWMA 残差监控，CPU 上持续跑零 Token；依据 [调研 工业质检 2026 §PdM 双轨制]：轻量统计持续跑，统计显著事件才触发 LLM——03 篇）；`StatSignal` 是统计显著事件 record（03 篇 LLM 唤醒、05 篇工单都消费它）；`AnomalyEventSink` 是事件汇（`Sinks.Many` 多播，SSE 出口 + 最近告警台账）。②为什么此刻需要？——v1 第二句验收"异常测得准"，`SensorIngestService` 的接入链在窗口落行后**唯一缺的下游就是检测**：每条读数过一遍 EWMA，超 3σ 才发信号。③为什么这么写？——双 Map（EWMA 值 + 方差）按设备键控，等价于"每设备一条检测状态"，与生产态逐设备模型一致；基线方差初始化 `0.01` 防首点除零；`AnomalyEventSink` 同时是 SSE 源与"最近告警"台账（容量 100 的有界队列）——`GET /recent` 让"触发了几次"不订阅流也能点数。

`demo/demo11/plant/predict/StatSignal.java`：

```java
package demo.demo11.plant.predict;

import java.time.Instant;

/** 统计显著事件——03 篇的 LLM 唤醒、05 篇的工单都消费它。 */
public record StatSignal(String deviceId, double value, double zScore, Instant ts) {}
```

`demo/demo11/plant/predict/EwmaAnomalyDetector.java`：

```java
package demo.demo11.plant.predict;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 双轨制的"统计预筛"层：EWMA 残差监控（CPU 上持续跑，零 Token）。
 * 依据 [调研 工业质检 2026 §PdM 双轨制]：轻量统计持续跑，统计显著事件才触发 LLM（03 篇）。
 */
@Component
public class EwmaAnomalyDetector {

    private static final double LAMBDA = 0.1;      // EWMA 平滑因子
    private static final double Z_THRESHOLD = 3.0; // 3σ 触发

    private final Map<String, Double> ewma = new ConcurrentHashMap<>();
    private final Map<String, Double> variance = new ConcurrentHashMap<>();

    /** 每点判断：残差超 3σ → 统计显著事件（供 03 篇 LLM 唤醒）。 */
    public Optional<StatSignal> onReading(SensorReading r) {
        String key = r.deviceId();
        double prev = ewma.getOrDefault(key, r.vibration());
        double newEwma = LAMBDA * r.vibration() + (1 - LAMBDA) * prev;
        double diff = Math.abs(r.vibration() - newEwma);
        ewma.put(key, newEwma);

        double var = variance.getOrDefault(key, 0.01);
        double z = diff / Math.sqrt(var);
        variance.put(key, LAMBDA * diff * diff + (1 - LAMBDA) * var);

        return z > Z_THRESHOLD
                ? Optional.of(new StatSignal(r.deviceId(), r.vibration(), z, r.ts()))
                : Optional.empty();
    }
}
```

`demo/demo11/plant/predict/AnomalyEventSink.java`：

```java
package demo.demo11.plant.predict;

import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/** 异常信号事件汇：Sinks.Many 多播（SSE 出口）+ 最近告警台账（GET /recent 的点数出口）。 */
@Component
public class AnomalyEventSink {

    private static final int RECENT_LIMIT = 100;

    private final Sinks.Many<StatSignal> sink =
            Sinks.many().multicast().onBackpressureBuffer();
    private final Deque<StatSignal> recent = new ConcurrentLinkedDeque<>();

    public void emit(StatSignal signal) {
        recent.addLast(signal);
        while (recent.size() > RECENT_LIMIT) {
            recent.pollFirst();
        }
        sink.tryEmitNext(signal);
    }

    public Flux<StatSignal> stream() {
        return sink.asFlux();
    }

    /** 最近告警台账（有界 100 条，晚到者可点数不必订阅）。 */
    public List<StatSignal> recent() {
        return List.copyOf(recent);
    }
}
```

`demo/demo11/plant/predict/SensorIngestService.java` **整类替换为**（增量：注入检测器 + 事件汇；接入链在窗口落行后接检测——其余与步骤 2 逐字一致）：

```java
package demo.demo11.plant.predict;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;

/** 传感接入：读数进每设备内存环形窗口 + 统计检测接线（TDengine 的学习态等价，窗口查询接口即替换缝）。 */
@Slf4j
@Service
public class SensorIngestService {

    /** 窗口容量：每设备保留最近 120 个读数（生产态 = 时序库按时间窗查询）。 */
    static final int WINDOW_SIZE = 120;

    private final Map<String, Deque<SensorReading>> windows = new ConcurrentHashMap<>();
    // ★ 本步新增：检测器与事件汇两个依赖（步骤 2 版本没有它们）
    private final EwmaAnomalyDetector detector;
    private final AnomalyEventSink eventSink;

    // ★ 本步修改：构造器从无参改为两参注入（步骤 2 版本没有任何构造器）
    public SensorIngestService(EwmaAnomalyDetector detector, AnomalyEventSink eventSink) {
        this.detector = detector;
        this.eventSink = eventSink;
    }

    /** 接入一条读数：进环形窗口 + 结构化日志 + 触发统计预筛（零 LLM 的检测层）。 */
    public SensorReading ingest(SensorReading r) {
        Deque<SensorReading> window = windows.computeIfAbsent(r.deviceId(), k -> new ArrayDeque<>());
        synchronized (window) {
            window.addLast(r);
            if (window.size() > WINDOW_SIZE) {
                window.removeFirst();
            }
        }
        // SENSOR| 结构化日志行：接入侧唯一 grep 出口（字段不丢可在此核对）
        log.info("SENSOR|ingest device={} vibration={} temp={}", r.deviceId(), r.vibration(), r.temp());
        // ★ 本步新增：检测接线——每条读数过 EWMA，超 3σ 发统计显著事件（步骤 2 版本到此为止）
        detector.onReading(r).ifPresent(signal -> {
            log.info("PREDICT|signal device={} value={} zScore={}", signal.deviceId(), signal.value(), String.format("%.2f", signal.zScore()));
            eventSink.emit(signal);
        });
        return r;
    }

    /** 窗口查询：生产态 = SELECT ... ORDER BY ts DESC LIMIT n（接口形态一致）。 */
    public Deque<SensorReading> window(String deviceId) {
        return windows.getOrDefault(deviceId, new ArrayDeque<>());
    }
}
```

`demo/demo11/plant/predict/controller/AnomalyController.java` **整类替换为**（增量：注入 `AnomalyEventSink` + SSE 流与最近告警两个查询出口；`ingest` 的 ts 兜底与窗口查询与步骤 2 逐字一致保留）：

```java
package demo.demo11.plant.predict.controller;

import java.time.Instant;
import java.util.List;

import demo.demo11.plant.predict.AnomalyEventSink;
import demo.demo11.plant.predict.SensorIngestService;
import demo.demo11.plant.predict.SensorReading;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo11/predict/anomalies")
public class AnomalyController {

    private final SensorIngestService ingest;
    // ★ 本步新增：事件汇依赖（步骤 2 版本没有）
    private final AnomalyEventSink eventSink;

    // ★ 本步修改：构造器增加 eventSink 参数（步骤 2 版本只有 ingest 一个参数）
    public AnomalyController(SensorIngestService ingest, AnomalyEventSink eventSink) {
        this.ingest = ingest;
        this.eventSink = eventSink;
    }

    /** 演练注入：MQTT 上报的学习态等价（curl 确定性注入，供检测验证）。
     *  ts 服务端兜底——演练注入不必构造时间戳，"上报时刻即 ts"与生产态语义一致。（步骤 2 逐字保留） */
    @PostMapping("/ingest")
    public SensorReading ingest(@RequestBody SensorReading reading) {
        SensorReading normalized = reading.ts() == null
                ? new SensorReading(reading.deviceId(), reading.vibration(), reading.temp(), Instant.now())
                : reading;
        return ingest.ingest(normalized);
    }

    /** 窗口查询：设备最近读数（TDengine 查询的接口化等价，验收项 1 的点数出口）。（步骤 2 逐字保留） */
    @GetMapping("/window/{deviceId}")
    public List<SensorReading> window(@PathVariable String deviceId) {
        return List.copyOf(ingest.window(deviceId));
    }

    // ★ 本步新增：以下 SSE 流与最近告警两个出口（步骤 2 版本没有）
    /** SSE 异常事件流——03 篇的 LLM 唤醒、05 篇的工单都订阅它。 */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<StatSignal> stream() {
        return eventSink.stream();
    }

    /** 最近告警台账（有界 100 条）：不订阅流也能点数触发次数。 */
    @GetMapping("/recent")
    public List<StatSignal> recent() {
        return eventSink.recent();
    }
}
```

> 该控制器引用的 `StatSignal` 与 01 篇正文同一包（`demo.demo11.plant.predict`），无需 import。

**✅ 立即验证**（重启应用 → 灌基线 → 注入突增 → SSE 与台账双出口核对）：

```bash
GW=http://localhost:8081

# ① 后台订阅 SSE 事件流（保持挂着）
curl -N "$GW/demo11/predict/anomalies/stream" > /tmp/signals.sse &
SSE_PID=$!

# ② 灌 30 条正常基线（0.40；EWMA 收敛、方差极小）
for i in $(seq 1 30); do
  curl -s -o /dev/null -X POST "$GW/demo11/predict/anomalies/ingest" -H "Content-Type: application/json" \
    -d '{"deviceId":"pump-01","vibration":0.40,"temp":65.0}'
done

# ③ 注入振动突增 0.85（已知异常）
curl -s -X POST "$GW/demo11/predict/anomalies/ingest" -H "Content-Type: application/json" \
  -d '{"deviceId":"pump-01","vibration":0.85,"temp":65.0}'
# 预期输出（ts 为当次时间戳；zScore 数值随基线方差，量级 >10）：
# {"deviceId":"pump-01","vibration":0.85,"temp":65.0,"ts":"2026-09-11T09:05:00.100200300Z"}

sleep 1
kill $SSE_PID
grep -c "data:" /tmp/signals.sse
# 预期输出：1（SSE 秒级收到 1 条信号，延迟 < 1s）

curl -s "$GW/demo11/predict/anomalies/recent"
# 预期输出：1 条信号台账（deviceId=pump-01、value=0.85）：
# [{"deviceId":"pump-01","value":0.85,"zScore":5.23,"ts":"2026-09-11T09:05:00.100200300Z"}]
# （zScore ≈ 0.45/sqrt(0.01·0.99^30) ≈ 5.2，随基线灌入条数变化；显著 > 3.0 即 PASS）

# ④ 误报核对：再灌 100 条正常读数，台账不再增长
for i in $(seq 1 100); do
  curl -s -o /dev/null -X POST "$GW/demo11/predict/anomalies/ingest" -H "Content-Type: application/json" \
    -d '{"deviceId":"pump-01","vibration":0.40,"temp":65.0}'
done
curl -s "$GW/demo11/predict/anomalies/recent" | grep -o '"deviceId"' | wc -l
# 预期输出：1（仍只有刚才那 1 条——正常读数零误触发）
```

#### 失败排查

SSE 无事件且台账为空 → 基线没灌够（EWMA 尚未收敛，先跑 30 条正常注入再试突增）；zScore 偏小 → 基线混入了大幅抖动读数（重啟应用清状态后重灌）。

---

### 步骤 4：传感器模拟器上线（MQTT 的学习态等价，自动灌基线）

**为什么**（三问）：①模拟器是干什么的？——`SensorIngestConfig`（predict 域自己的 `config/`，配置类跟随所属语义域）用 `@Scheduled` 定时对演示设备产正常读数，等价于生产态"设备经 MQTT 持续上报"。②为什么此刻需要？——步骤 3 的验证靠手动 curl 灌基线，这是演练手段不是常态；有了模拟器，应用一启动检测状态就自动热身（EWMA 收敛），突增演练不必再手动预热。③为什么这么写？——`@Scheduled` 需要 `@EnableScheduling`（放在启动类上，本步整类替换一次到位，后续篇目复用不再加）；模拟周期 1s、只对 `demo` 前缀设备产数（演练注入的真实设备如 `pump-01` 不受干扰）；定时线程是 Spring 调度线程非 EventLoop，调用 `ingest`（内部同步内存操作）不违反 WebFlux 铁律。

`demo/demo11/plant/predict/SensorIngestService.java` **类内追加 `simulate` 方法**（模拟器产数本步才被 `SensorIngestConfig` 消费，零提前；插入位置任意，与既有方法平级）：

```java
    // ★ 本步新增：模拟器产数方法（正常工况振动在 0.40 附近小幅抖动；MQTT 上报的学习态等价，
    //   消费者是本步的 SensorIngestConfig 定时任务）
    public SensorReading simulate(String deviceId) {
        double vibration = 0.40 + ThreadLocalRandom.current().nextDouble(-0.005, 0.005);
        return ingest(new SensorReading(deviceId, vibration, 65.0 + ThreadLocalRandom.current().nextDouble(-0.5, 0.5), Instant.now()));
    }
```

> 追加后该类需同步补两个 import：`java.time.Instant` 与 `java.util.concurrent.ThreadLocalRandom`。

`demo/demo11/plant/predict/config/SensorIngestConfig.java`：

```java
package demo.demo11.plant.predict.config;

import demo.demo11.plant.predict.SensorIngestService;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Configuration;

/** 传感器模拟器装配：MQTT/OPC-UA 的学习态等价（生产态替换缝 = 删本类，接入改 MQTT 适配器）。 */
@Configuration
public class SensorIngestConfig {

    private final SensorIngestService ingest;

    public SensorIngestConfig(SensorIngestService ingest) {
        this.ingest = ingest;
    }

    /** 每秒对演示设备产 1 条正常读数（应用启动即热身检测基线）。 */
    @Scheduled(fixedRate = 1000)
    void feedDemoDevice() {
        ingest.simulate("demo-line-a");
    }
}
```

`demo/demo11/ApplicationDemo11.java` **整类替换为**（增量：`@EnableScheduling`——步骤 4 的 `@Scheduled` 才用到，零提前；其余与步骤 1 逐字一致）：

```java
package demo.demo11;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling   // ★ 本步新增：开启 @Scheduled 调度（步骤 4 模拟器需要；步骤 1 版本没有此注解）
public class ApplicationDemo11 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo11.class, args);
    }
}
```

**✅ 立即验证**（重启应用 → 等 5 秒 → 演示设备窗口自动增长，`pump-01` 不受干扰）：

```bash
GW=http://localhost:8081
sleep 5

curl -s "$GW/demo11/predict/anomalies/window/demo-line-a" | grep -o '"deviceId"' | wc -l
# 预期输出：4~6（模拟器每秒 1 条，sleep 5 后窗口内有约 5 条）

sleep 3
curl -s "$GW/demo11/predict/anomalies/window/demo-line-a" | grep -o '"deviceId"' | wc -l
# 预期输出：7~9（继续增长——模拟器持续产数）

# 应用控制台应持续出现（每秒 1 条，产数节律的 grep 出口）：
# SENSOR|ingest device=demo-line-a vibration=0.40xxx temp=64.xx
```

#### 失败排查

窗口恒为 0 → `@EnableScheduling` 漏了（`@Scheduled` 不生效，回查启动类整类替换）；`pump-01` 窗口混入 0.4x 抖动读数 → 模拟器设备名误写成 `pump-01`（只准 `demo` 前缀）。

---

### 步骤 5：验收矩阵与全篇回归

| # | 验收项 | 标准 | 验证出口 |
|---|--------|------|---------|
| 1 | 数据接入 | 注入/模拟的读数 100% 进窗口、字段不丢 | `GET /window/{deviceId}` 点数 + `SENSOR\|` 日志行 |
| 2 | 检测有效 | 基线后注入振动突增，EWMA 触发（zScore 显著） | 步骤 3 验证 ①~③：SSE 1 条 + `/recent` 台账 |
| 3 | 误报可控 | 100 条正常读数零误触发（< 3% 判据的演练化） | 步骤 3 验证 ④：台账仍为 1 条 |
| 4 | 实时性 | 注入 → SSE 信号事件延迟 < 1s | 步骤 3 验证 ③（sleep 1 内已收到） |
| 5 | 模拟器热身 | 重启后演示设备窗口自动增长 | 步骤 4 验证 |
| 6 | 零成本 | 全程无模型调用日志、无 Token 消耗 | grep 启动与运行日志无 LLM 请求记录；本篇全部 curl 均未触发模型 |

**人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] 无 JUnit/单测（验证只走 curl / `SENSOR|`/`PREDICT|` 日志行 / SSE+台账出口三出口）
- [ ] 全部端点带 `/demo11` 前缀；`@RestController` 类名以 `Controller` 结尾、接入类以 `Service` 结尾、装配类以 `Config` 结尾
- [ ] 无 ThreadLocal、无 EventLoop 上的阻塞（`@Scheduled` 跑在调度线程，`ingest` 为内存操作）
- [ ] 代码零手写 JSON 字符串（读数是 record，curl 载荷属测试命令不受此限）
- [ ] 本篇引入的 7 个类与 [00-需求分析与架构设计 §3.1 终态树] predict 域 v1 行逐字一致，无多建目录、无提前引入 02 篇及以后的类

**全篇回归**（任何时候重跑）：重启应用 → 步骤 3 验证 ①~④ 全序列（突增触发 1 条 + 100 条正常零误触发）→ 步骤 4 验证（模拟器热身）→ 六项验收全 PASS。

#### 失败排查

触发率不稳定 → `Z_THRESHOLD=3.0` 过严或基线方差初始化（`0.01`）偏小放大早期抖动；字段丢失 → 注入体字段名与 `SensorReading`（deviceId/vibration/temp）不一致。

## 4. 生产态升级（v1 学习态不落地的部分）

| 生产态元素 | 学习态等价（本篇已落地） | 替换缝 | 需在 pom.xml 添加依赖 |
|-----------|------------------------|--------|---------------------|
| MQTT/OPC-UA 设备接入 | 演练注入端点 + `@Scheduled` 模拟器（`SensorIngestConfig`） | 删模拟器装配类，接入改 MQTT 适配器（`IntegrationFlow` + `MqttPahoMessageDrivenChannelAdapter`——本地未下载，未 javap 实证，引入后以 javap 输出为准） | `org.springframework.integration:spring-integration-mqtt` |
| TDengine 时序库 | 每设备内存环形窗口（`SensorIngestService.window`） | 窗口查询方法内部改 JDBC 落库/查询（`RecentSignalStore` 于 03 篇成型为独立台账类） | `org.springframework.boot:spring-boot-starter-jdbc` + `com.taosdata.jdbc:taos-jdbcdriver:3.2.7`（驱动版本以厂方最新为准） |
| 网关/负载均衡下的设备直连 | 单端点 `POST /ingest` | 上报侧接入网关路由（应用零改动） | — |

> TDengine 建库 DDL（生产态参考，学习态不执行）：超表 `sensor_reading(ts TIMESTAMP, vibration DOUBLE, temp DOUBLE) TAGS(device_id NCHAR(32))`，子表按设备自动创建。**学习态内存窗口与该 Schema 字段一一对应**，迁移时只换 `SensorIngestService` 的落行与查询实现。

## 5. 本迭代的 ADR

### ADR-011-00：v1 时序检测用统计（EWMA）而非 LLM（00 篇预录，本篇落地）

- **决策**：检测层用 EWMA 残差监控（确定性、零成本），LLM 解释留给 03 篇
- **取舍理由**：检测是每点实时判定的地基，统计在 CPU 上持续跑零 Token；LLM 只对"统计显著事件"做叙事解释（双轨制），Token 降 12 倍
- **本篇落点**：步骤 3 `EwmaAnomalyDetector`（Z_THRESHOLD=3.0 触发 `StatSignal`）+ 步骤 5 验收项 6（零 Token）
- **参考**：[调研 工业质检 2026 §PdM 双轨制]、[教程 04-企业级架构主干/10-容错与弹性设计 §异常检测]

### 5.1 本节核对（本迭代 ADR）

- [ ] ADR-011-00 的"检测层用统计而非 LLM"与步骤 3 `EwmaAnomalyDetector` 实现、§1 四问第 3 行"零 LLM 的确定性数据管线"三处口径一致
- [ ] 该 ADR 与 [13-ADR架构决策记录] 的 ADR-011-00 编号衔接、无重复

## 6. 验收对照

| 验收项 | 标准 | 状态 |
|--------|------|------|
| 数据接入 | 读数 100% 进内存窗口、字段不丢（§2-1，步骤 2/5） | ☐ |
| 检测有效 | 注入已知异常 EWMA 触发（§2-2，步骤 3/5） | ☐ |
| 误报可控 | 正常读数零误触发（< 3%）（§2-3，步骤 3/5） | ☐ |
| 实时性 | 注入 → SSE 信号延迟 < 1s（§2-4，步骤 3） | ☐ |
| 零成本 | 检测全程零 LLM Token（§2-5，步骤 5） | ☐ |

## 7. 验收与已知痛点

**验收**：读数 100% 进窗口、注入异常 EWMA 触发、正常零误触发、检测延迟 < 1s、零 Token、模拟器热身。

**已知痛点（驱动下一迭代）**：
1. 时序异常能测了，但**质检靠人眼**——注塑件气孔/缺料漏检多、判级不一
2. 边缘 CV 快筛（YOLO）与多模态 LLM 精判的接力架构还没建
3. 检测信号只有数值，没有可读解释（03 篇解决）

> **定位回顾**：v1 立住"感知层"——数据进得来、异常测得准。下一站 [02-视觉质检多模态.md](02-视觉质检多模态.md)。
