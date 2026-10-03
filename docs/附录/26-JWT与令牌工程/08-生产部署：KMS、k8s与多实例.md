# 附录 26：JWT 与令牌工程 — 08-生产部署：KMS、k8s 与多实例

> **定位**：前七篇的东西在本地都能跑通了。这一篇回答最后一个问题：**怎么把它安全地放到生产环境**。密钥从哪来、k8s 里怎么存、多实例怎么保持一致、时钟对不上会怎样——这些是"线上才会暴露、且暴露时已经很严重"的问题。
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT] 至 [07-多租户与跨服务令牌传递]。**特别是 05 篇 §2**（密钥治理的理论）——本篇是它的**生产落地版**。
>
> **API 口径**：Spring Security 7.1.0（本地 jar `javap` 实证）、Java 21。


## 1. 从"本地能跑"到"生产能跑"，隔着什么

前七篇的代码有一个共同特点：**密钥是从环境变量读的一个字符串**（01 篇 §2.2 定的规矩）。

```text
JWT_SECRET=k7Jx2mP9...    ← 本地这么干没问题
```

**生产环境要求比这高**，因为：

| 本地的假设 | 生产环境的现实 |
|-----------|--------------|
| 只有我在跑 | 有 k8s 集群、CI/CD、监控、日志系统 |
| 环境变量不会泄露 | **环境变量会进崩溃转储、`kubectl describe`、CI 日志** |
| 一台机器 | **多实例**，密钥要一致、吊销要共享 |
| 我的时钟准 | **节点时钟会漂移**，而 JWT 的 `exp` 判断依赖时钟 |
| 密钥不用换 | **要定期轮换**，且不能断服 |

**这一篇按这四个差异逐一处理。**


## 2. 密钥从哪来：三种来源与它们各自的泄露面

05 篇 §2.1 给过一张三档表（明文 ❌ / 环境变量 🟡 / KMS-Vault ✅）。**这一节展开每档的"泄露面到底是什么"**——只有知道了泄露面，才知道该防什么。

### 2.1 环境变量：泄露面比你想的大

| 泄露通道 | 什么时候发生 |
|---------|------------|
| **`kubectl describe pod`** | k8s 里环境变量对**有 pod 读权限的人**可见（不是只有管理员） |
| **崩溃转储 / core dump** | 进程崩溃时环境变量会进转储文件 |
| **CI/CD 日志** | `printenv` 打全量环境变量是常见的调试习惯 |
| **子进程继承** | 你的应用启动的子进程（比如调个命令行工具）会继承全部环境变量 |
| **`/proc/<pid>/environ`** | 同机器上的其他进程（同用户）可以读 |

**结论**：环境变量**比"写在代码里"好，但远不是终点**。它适合**低敏感度**的配置，对签名密钥来说只是**及格线**。

### 2.2 k8s Secret：三个常见错误

k8s 的 `Secret` 资源看起来是"专门存密钥的"，但它**只是"比 ConfigMap 多了一层 base64"**。三个高频误解：

**错误一：以为 base64 是加密**

```bash
# 任何人都能解开
echo 'azdKeDJtUDk...' | base64 -d
# 输出：k7Jx2mP9...      ← 明文
```

**base64 是编码不是加密**（00 篇 §2.1 已经用一整节讲过这件事）。**Secret 的价值不在 base64，而在 k8s 对它的访问控制。**

**错误二：以为 etcd 里是加密的**

> **默认情况下，k8s 的 Secret 在 etcd 里是明文存储的。**

**这意味着**：能访问 etcd（或它的备份/快照/磁盘）的人，**能直接读到所有 Secret**。开启 etcd 加密（EncryptionConfiguration）是运维必须做的一步，**但它不总是默认开启**。

**错误三：RBAC 给太宽**

**默认的 `view` 角色就能读 Secret**（在很多集群配置下）。**结果是"能看 pod 的人就能读密钥"**——这通常远超出你希望的范围。

**正确做法**：

| 措施 | 做什么 |
|------|--------|
| **独立 Namespace** | 密钥与业务分离，RBAC 按 namespace 收窄 |
| **专用 ServiceAccount** | 只有需要密钥的 Pod 用它，且 `automountServiceAccountToken` 按需 |
| **限制 `get/list watch secrets`** | 这是读 Secret 需要的权限组合——**只在必要时授予** |
| **开启 etcd 加密** | 运维基线 |
| **用 external-secrets 从 KMS 同步** | **Secret 里不存真实密钥**，只存"从哪取"的引用 |

### 2.3 KMS / Vault：正确的形态

**理想形态是"密钥根本不落盘"**：

```mermaid
sequenceDiagram
    autonumber
    participant POD as 你的 Pod
    participant IDP as 集群身份（ServiceAccount / IAM Role）
    participant KMS as KMS / Vault

    POD->>IDP: 我是这个 ServiceAccount（自动注入的 token）
    IDP->>KMS: 验证身份
    KMS->>KMS: 审计记录：谁在何时取了哪把密钥
    KMS-->>POD: 返回密钥（内存中，不落盘）
    Note over POD: 只用内存里的密钥，不写磁盘、不写日志
```

**为什么这是最安全的**：

| 特性 | 价值 |
|------|------|
| **不落盘** | 没有文件可以被偷、被备份、被误提交 |
| **取用有审计** | KMS 记录"谁在什么时候取了哪把密钥"——**异常取用能被发现** |
| **支持自动轮换** | KMS 能直接帮你换密钥 |
| **可与 `kid` 映射** | KMS 的密钥版本号可以直接当 `kid`（§4.2） |

**代价是引入一个新依赖**，所以要处理"KMS 不可达"——见 §2.4。

### 2.4 一条纪律：KMS 不可达时启动失败

**这是 01 篇 §2.3 那条纪律的延伸**，但在这里尤其重要：

```java
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

@Component
public class KmsKeyLoader {

    private final WebClient kmsClient;

    public KmsKeyLoader(WebClient.Builder builder) {
        this.kmsClient = builder
                .baseUrl("${kms.endpoint}")
                .build();
    }

    /**
     * 启动时加载签名密钥。
     * ★ 不可达时：重试若干次后【让启动失败】，绝不用缓存/默认值兜底。
     */
    public byte[] loadSigningKey(String keyId) {
        return kmsClient.get()
                .uri("/v1/keys/{id}", keyId)
                .retrieve()
                .bodyToMono(String.class)
                .retryWhen(Retry.backoff(5, Duration.ofSeconds(2))     // 重试 5 次，指数退避
                        .maxBackoff(Duration.ofSeconds(30)))
                .map(java.util.Base64.getDecoder()::decode)
                .block(Duration.ofSeconds(60));      // ★ 启动期允许 block（此时还没进入 EventLoop 服务阶段）
        // 重试耗尽后抛异常 → Spring 启动失败 → k8s 看到 CrashLoopBackOff → 运维介入
        // ★ 这正是我们想要的行为：宁可起不来，也不要带着不确定的密钥服务
    }
}
```

**为什么"启动失败"是正确行为**：

> **一个"起得来但用的密钥不对"的服务，会静默地拒绝所有用户的 token（或更糟：接受不该接受的 token）。** 而 CrashLoopBackOff 是**立即、响亮、可见**的故障。

**注意 `block()` 在这里是合法的**——它发生在**启动阶段**（还没开始处理请求，没有 EventLoop 在服务）。**但在运行期绝不能 block**（03 篇 §5.2 的铁律）。**这是一个容易搞混的边界，值得单独记一笔。**


## 3. 多实例：三条路的成本不一样

05 篇 §4.1 给过一张表，这里展开生产细节。

| 机制 | 多实例下的成本 | 生产要点 |
|------|--------------|---------|
| **JWT 校验** | ✅ **免费** | 各实例用同一套密钥/JWKS，**无需共享任何状态** |
| **吊销名单** | ⚠️ 需要**共享 Redis** | 必须所有实例指向同一份；单机缓存会导致"登出后换个实例又活了" |
| **密钥轮换** | ⚠️ 需要**协调** | 滚动重启期间新旧实例并存（05 篇 §2.7） |

### 3.1 吊销 Redis 的可用性设计

**关键认知**：**Redis 挂了不应该让整个系统瘫痪。**

```java
/**
 * 吊销检查在 Redis 不可达时的降级。
 * ★ 这是一个需要显式决策的取舍，不是"随便 catch 一下"。
 */
public Mono<Boolean> isRevoked(String userId, Instant issuedAt) {
    return registry.isUserTokenRevoked(userId, issuedAt)
            .timeout(Duration.ofMillis(200))        // 快速失败，不拖慢请求
            .onErrorReturn(RevocationPolicy.REDIS_DOWN_DECISION);
}
```

**`REDIS_DOWN_DECISION` 该是 `true` 还是 `false`？** 这是一个**显式策略**，取决于业务：

| 选择 | 含义 | 适用 |
|------|------|------|
| `false`（放行） | Redis 挂了时**放弃吊销能力**，正常校验照常 | 大多数业务——**可用性优先** |
| `true`（拒绝） | Redis 挂了时**拒绝所有请求** | 高安全场景——**安全优先** |

**为什么大多数业务选"放行"**：因为 **05 篇 §1.1 那条原则**——

> **时限是第一道防线，吊销是第二道。** Redis 挂了，**短时效还在保护你**（15 分钟内 token 自然过期）。

**但必须显式写出来并且告警**，不能"随手 catch 掉"——否则你永远不知道吊销机制曾经失效过。

### 3.2 多实例下的一致性问题

| 问题 | 症状 | 解法 |
|------|------|------|
| **密钥不一致** | 部分实例签发、部分实例验不过 | 密钥来自同一来源（KMS/同一个 Secret），**启动时校验 `kid` 集合一致** |
| **吊销不一致** | 登出后换个实例又活了 | 共享 Redis（§3.1） |
| **时钟不一致** | 部分实例判过期、部分判有效 | **见 §5** |
| **JWKS 缓存不一致** | 部分实例认识新 `kid`、部分不认识 | 正常（06 篇 §3.2 的"未命中就重拉"会自愈）；但要监控重拉频率 |

**`kid` 一致性检查值得单独做一个健康检查**：

```java
/** 启动后自检：本实例能处理的 kid 集合，暴露到 actuator 便于多实例对照 */
@Bean
public HealthIndicator jwtKeyHealthIndicator(JWKSet jwkSet) {
    return () -> {
        var kids = jwkSet.getKeys().stream()
                .map(k -> k.getKeyID())
                .toList();
        return Health.up()
                .withDetail("keyCount", jwkSet.size())
                .withDetail("kids", kids)          // ★ 多实例对照时看这个
                .build();
    };
}
```

**用法**：滚动发布后，**逐个实例 curl `/actuator/health` 比对 `kids`**——确认所有实例的密钥集一致。这是 03 篇"验证一律用接口"的一个具体应用。


## 4. 密钥版本化与轮换的生产编排

05 篇 §2.6 讲了四阶段轮换的**原理**。这一节讲**怎么在生产环境执行它**。

### 4.1 密钥库的结构

```text
生产密钥库（KMS 或 JCEKS 文件）
├── k-2026-09     ← 旧密钥（仍在"校验接受"清单里，等待自然淘汰）
│                   状态：verify-only
└── k-2026-10     ← 新密钥
                    状态：sign + verify
```

**每把密钥有两个属性**：

| 属性 | 含义 |
|------|------|
| **能不能签**（sign） | 只有当前密钥能签 |
| **能不能验**（verify） | 新旧都能验（这是 §5 篇 §2.6"共存"阶段） |

**⚠️ 这里有一个必须注意的陷阱**：

> **`JWKSet.toPublicJWKSet()` 会把密钥集里所有公钥都发出去。**

这意味着**只要旧密钥还在密钥集里（哪怕它只用于 verify），它的公钥就会出现在你的 JWKS 端点上**。

**这通常没问题**（公钥本来就公开，而且旧 token 需要它来验）。**但要注意**：

| 场景 | 该怎么做 |
|------|---------|
| **正常轮换** | 旧密钥留在集合里直到旧 token 全部过期（05 篇 §2.6 阶段 2） |
| **密钥泄露应急** | **必须立刻移除**（05 篇 §2.9）——哪怕会让部分 token 失效 |

**"泄露应急"和"正常轮换"在这一点上是刻意相反的**（05 篇 §2.9 已指出）：正常轮换求不断服，应急轮换求最快切断。

### 4.2 KMS 密钥版本 ↔ `kid` 的映射

**这是调研确认的一个空白点。** 用 KMS 时，KMS 自己有版本概念（比如 AWS KMS 的 key version、Vault 的 version）。**你需要在两套编号之间建立映射**：

```java
/**
 * KMS 密钥版本 → JWT 的 kid。
 * 用 KMS 的版本号直接当 kid 是最省心的方式 —— 避免维护额外的映射表（映射表一定会漂移）。
 */
public String kidFor(String kmsKeyVersion) {
    return "kms-v" + kmsKeyVersion;      // 例：kms-v7
}
```

**纪律：映射规则要**单一来源**。** 05 篇 §2.5 也强调过 `kid` 的取值惯例——**关键是"签名时的 kid"和"验签时查找的 kid"用的是同一套规则**。

**如果 KMS 不给你版本号**（有些平台的版本是内部的不暴露），那就**在你自己的密钥库里加一个别名**（05 篇 §5.2 的 `KeyStoreLoader` 就是这个做法：**密钥库别名直接当 `kid`**）。

### 4.3 轮换的运维编排

把 05 篇 §2.6 的四阶段翻译成**运维可执行的动作**：

| 阶段 | 运维动作 | 验证 |
|------|---------|------|
| **0 准备** | 在 KMS 生成新密钥 `k2` | 确认 k2 存在 |
| **1 共存** | 把 k2 加入"校验接受"清单（k1 仍可签可验） | 各实例 health 的 `kids` 包含 k1 与 k2 |
| **2 切换** | 把"签发密钥"指向 k2 | **新签的 token 的 `kid` 是 k2**（解码验证） |
| **2 等待** | **等待 ≥ 旧 token 最大有效期 + 时钟余量** | 建议 20 分钟（15 分钟 token + 5 分钟余量） |
| **3 收敛** | 把 k1 移出清单 | 各实例 `kids` 只剩 k2 |

**阶段 2 的等待期不能省**，这是 05 篇 §2.6 强调的硬约束。**生产上建议把它写成一个带显式等待的 runbook，而不是"记得等一会儿"。**

### 4.4 灰度发布密钥：能不能只让部分实例先换

**可以，而且推荐**：

```mermaid
flowchart LR
    subgraph G1["第一批（1 个实例）"]
        A1["签发 k2<br/>校验 k1+k2"]
    end
    subgraph G2["第二批（其余实例）"]
        A2["签发 k1<br/>校验 k1+k2"]
    end
    A1 -->|"观察 10 分钟"| OK{"有异常吗？"}
    A2 --> OK

    OK -->|"无"| NEXT["推进：全部切 k2"]
    OK -->|"有"| ROLLBACK["回滚：A1 改回签 k1"]

    style A1 fill:#ffe0b2
    style ROLLBACK fill:#ffcdd2
    style NEXT fill:#c8e6c9
```

**能这么做的关键前提**：**所有实例的"校验接受"清单里都已经有 k2**（阶段 1 已完成）。这样"哪个实例签 k2"只是签发侧的选择，**不影响校验**。

**回滚为什么简单**：因为**校验侧从来没变**（一直接受 k1 和 k2）。把签发改回 k1 即可——**这就是"先扩校验、后改签发"这个顺序的价值**。

**这个顺序值得记死**：

> **换密钥的正确顺序永远是"先让所有人都能验新的，再开始签新的"。** 反过来（先签新的、再让其他人接受新的）会造成一个"新 token 别人验不过"的窗口。


## 5. 时钟偏差：多实例的隐形杀手

**这是调研确认的体系薄弱点之一，而且它是"静默故障"的典型。**

### 5.1 为什么它是隐形的

回顾 02 篇 §3.2：JWT 的 `exp` 判断依赖**绝对时间**。

```text
token 里的 exp = 10:15:00
实例 A 的时钟 = 10:14:50  →  判定：还有 10 秒，有效
实例 B 的时钟 = 10:15:30  →  判定：已过期 30 秒，拒绝
```

**同一秒发出的请求，打到 A 成功、打到 B 失败。**

**这就是"隐形"的原因**：

> **它不是持续失败，而是随机的**——取决于负载均衡把请求打到哪个实例。**"偶尔 401、重试就好"是最容易被忽略、也最难排查的症状。**

**而 Spring Security 默认容忍 60 秒**（02 篇 §3.2），**所以只有当节点间偏差超过 60 秒时才会暴露**——而 60 秒的偏差在长期运行的机器上并不罕见（尤其是容器环境）。

### 5.2 生产环境的三条要求

| 要求 | 做法 |
|------|------|
| **所有节点同步时钟源** | 都指向同一组 NTP 服务器（或云厂商的内部时钟服务） |
| **监控节点时钟偏移** | 用 `chronyc tracking` / `ntpq -p` 采集偏移量，**超阈值告警** |
| **容器里不要装自己的 NTP** | 容器**共享宿主机时钟**，在容器里跑 NTP 只会添乱 |

**监控阈值建议**：**偏移超过 30 秒就告警**（留出 60 秒容忍度的一半作为缓冲）。

**一个容易被忽略的点**：**k8s 节点的时钟漂移通常是虚拟化环境更常见**（CPU 被抢占导致时钟跳变）。**如果你们的服务在云上、且用了可突发实例，时钟问题会更明显。**

### 5.3 按业务调整容忍度

**默认 60 秒不一定适合你**。可以用 `javap` 实证的构造器调整：

```java
import java.time.Duration;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;      // ★ javap 实证

// 默认：容忍 60 秒
JwtTimestampValidator defaultTolerance = new JwtTimestampValidator();

// 收紧：容忍 10 秒（要求时钟非常准）
JwtTimestampValidator tight = new JwtTimestampValidator(Duration.ofSeconds(10));

// 放宽：容忍 120 秒（时钟不准但可接受）
JwtTimestampValidator loose = new JwtTimestampValidator(Duration.ofSeconds(120));
```

**这里有一个必须做的权衡**：

```mermaid
flowchart TD
    Q["容忍度设多少？"] --> T1{"节点时钟准吗？<br/>（有 NTP 监控）"}
    T1 -->|"准"| N1["收紧到 10~30 秒<br/>→ 缩小'过期后仍可用'的窗口"]
    T1 -->|"不准 / 不确定"| N2["放宽到 120 秒<br/>→ 避免随机 401，但接受更长窗口"]

    style N1 fill:#c8e6c9
    style N2 fill:#fff9c4
```

**容忍度的两面**：

| | 收紧 | 放宽 |
|---|------|------|
| 好处 | 过期 token 的可用窗口更小（更安全） | 不会出现随机 401（更可用） |
| 代价 | 时钟稍有偏差就误判 | **过期后还能再用一段时间**（安全性变差） |

**判据**：**容忍度必须显著小于 token 有效期**（02 篇 §3.2 讲过的约束）。**15 分钟的有效期配 60 秒容忍是合理的；但如果你把有效期设成 30 秒，60 秒容忍就没意义了。**

### 5.4 一个测试手段：`setClock`

`javap` 实证 `JwtTimestampValidator` 有 `setClock(Clock)`——**它让你在测试里"操纵时间"**：

```java
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;

/** 测试用：把校验器的时钟固定在某一个时刻，验证边界行为 */
JwtTimestampValidator validator = new JwtTimestampValidator(Duration.ofSeconds(30));
validator.setClock(Clock.fixed(Instant.parse("2026-10-03T10:00:00Z"), ZoneOffset.UTC));
// ★ 现在 validate() 会以这个固定时间为"当前时间"
//   用它验证"恰好过期时"、"过期 29 秒时"、"过期 31 秒时"的三种行为
```

**为什么这个能力重要**：**时钟相关的边界行为用真实时间测极难**（你总不能等 15 分钟看它过期）。**`setClock` 让这些边界变成可测的。**


## 6. 验证：四个实验

### 6.1 实验一：确认 k8s Secret 的真实形态

```bash
# ① 看 Secret 是不是"只是 base64"
kubectl get secret jwt-secret -o jsonpath='{.data.JWT_SECRET}' | base64 -d
# 预期：直接打出密钥明文 —— ★ 证明 base64 不是加密（§2.2 错误一）

# ② 检查默认角色能不能读 Secret
kubectl auth can-i get secrets --as=system:serviceaccount:default:default -n default
# 预期：多数集群返回 yes —— ★ 这就是"RBAC 过宽"（§2.2 错误三）

# ③ 如果有 etcd 访问权限，检查加密是否开启
# （具体命令依集群而定，关键是确认 EncryptionConfiguration 存在）
```

### 6.2 实验二：多实例密钥一致性

```bash
# 滚动发布或轮换之后，逐实例比对
for pod in $(kubectl get pods -l app=agent -o name); do
  echo -n "$pod: "
  kubectl exec "$pod" -- curl -s localhost:8081/actuator/health | python3 -c "
import sys,json
d=json.load(sys.stdin)
print(d.get('components',{}).get('jwtKey',{}).get('details',{}).get('kids'))
"
done
# 预期：所有实例输出的 kids 列表一致
# ★ 不一致 = 有实例没加载到新密钥（§3.2）
```

### 6.3 实验三：时钟偏差的实际影响

```bash
# ① 看节点时钟偏移
kubectl exec <pod> -- chronyc tracking
# 预期：看到 "System time" 一行的偏移量

# ② 人为制造偏差做实验（在测试环境）
#    用一个过期的 token（exp 在过去 30 秒）反复请求
for i in $(seq 1 20); do
  curl -s -o /dev/null -w "%{http_code} " http://localhost:8081/api/me \
    -H "Authorization: Bearer $EXPIRED_TOKEN"
done
# ★ 如果多实例间容忍度设置不一致，你会看到 200 和 401 混杂出现
#   这正是 §5.1 说的"随机失败" —— 也是它难排查的原因
```

### 6.4 实验四：轮换顺序的正确性

```bash
# 验证 §4.4 的"先扩校验、后改签发"
# ① 阶段 1 完成后：所有实例都应该能验证 k2 签的 token
curl -i http://localhost:8081/api/me -H "Authorization: Bearer $TOKEN_SIGNED_BY_K2"
# 预期：200（即使当前签发还是 k1）

# ② 阶段 2 完成后：新签的 token 应该带 k2
TOKEN=$(curl -s -X POST http://localhost:8081/auth/token -d '...' | python3 -c "import sys,json;print(json.load(sys.stdin)['access_token'])")
echo "$TOKEN" | cut -d. -f1 | base64 -d 2>/dev/null | python3 -c "import sys,json;print('kid =',json.load(sys.stdin).get('kid'))"
# 预期：kid = k2
```

### 6.5 失败排查

| 现象 | 最可能的原因 |
|------|------------|
| 随机 401，重试就好 | **节点时钟偏差**（§5）——先查 `chronyc tracking` |
| 某实例签发的 token 其他实例验不过 | 密钥集不一致（§3.2）——比对各实例 health 的 `kids` |
| 轮换后部分用户突然掉线 | 阶段 2 等太短，旧 token 还没过期就把 k1 撤了（§4.3） |
| KMS 不可达时服务照常启动但校验全失败 | 用了缓存/默认值兜底（§2.4）——应改成启动失败 |
| 登出后换个实例又活了 | 吊销 Redis 没共享（§3.1） |
| Secret 泄露 | base64 不是加密（§2.2）+ RBAC 过宽 |


## 7. 我们走到了哪

**这一篇你学到了**：

| 概念 | 一句话 |
|------|--------|
| **环境变量的泄露面** | `kubectl describe`、崩溃转储、CI 日志、子进程继承、`/proc/pid/environ` |
| **k8s Secret 的三个误解** | base64 不是加密 / etcd 默认明文 / 默认角色就能读 |
| **KMS 的价值** | 不落盘 + 取用有审计 + 支持自动轮换 + 版本号可当 `kid` |
| **KMS 不可达** | **重试后启动失败**——宁可 CrashLoop 也不要静默用错密钥 |
| **启动期 vs 运行期** | 启动期可以 `block()`，运行期绝不能（容易混淆的边界） |
| **多实例三条路** | 校验免费 / 吊销要共享 Redis / 轮换要协调 |
| **Redis 挂了** | 显式策略（放行 or 拒绝）+ 告警，**不能随手 catch**；短时效仍是第一道防线 |
| **`kid` 一致性自检** | 暴露到 actuator，滚动发布后逐实例比对 |
| **轮换顺序铁律** | **先扩校验、后改签发**——反过来会造成"新 token 别人验不过"的窗口 |
| **灰度换钥** | 靠"校验清单已提前扩好"实现，回滚=把签发改回去 |
| **时钟偏差是隐形杀手** | 症状是"随机 401、重试就好"，**只在偏差超容忍度时暴露** |
| **时钟三要求** | 同步 NTP / 监控偏移（>30 秒告警）/ 容器不要装自己的 NTP |
| **容忍度权衡** | 收紧更安全但要时钟准；放宽避免随机 401 但窗口变长 |
| **`setClock(Clock)`** | 让时间相关的边界行为变得可测 |

### 三个确认问题

不看上文，试着回答：

1. k8s Secret 的三个常见误解是什么？base64 能不能保护密钥？（§2.2）
2. KMS 不可达时为什么必须启动失败？带着缓存的旧密钥运行有什么风险？（§2.4）
3. 换密钥的正确顺序是什么？反过来会出什么问题？（§4.4）
4. 为什么时钟偏差问题"隐形"？它的症状长什么样？（§5.1）
5. 容忍度设 60 秒，而 token 有效期只有 30 秒——有什么问题？（§5.3 / 02 篇 §3.2）

**下一篇**：[09-攻击面与应急处置](09-攻击面与应急处置.md) — 这套体系会被怎么打、泄露了怎么办、上线前该核对什么。


> **想深入？→ [附录 08-Agent安全深度/03-Agent机器身份与OAuth §5.2]**：令牌在 Redis 中的存储实现（`ReactiveStringRedisTemplate` 的完整用法）。
> **想深入？→ [教程 04-企业级架构主干/13-部署与运维]**：k8s 部署、Secret 管理、健康探针、HPA 的完整工程实践。
