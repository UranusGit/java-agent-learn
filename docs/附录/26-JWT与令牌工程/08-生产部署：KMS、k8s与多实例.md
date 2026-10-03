# 附录 26：JWT 与令牌工程 — 08-生产部署：KMS、k8s 与多实例

> **定位**：前七篇的东西在本地都能跑通了。这一篇回答最后一个问题：**怎么把它安全地放到生产环境**。密钥从哪来、k8s 里怎么存、多实例怎么保持一致、时钟对不上会怎样——这些是"线上才会暴露、且暴露时已经很严重"的问题。
>
> **前置**：[附录 26/00-从"怎么记住我"到JWT] 至 [07-多租户与跨服务令牌传递]。**特别是 05 篇 §2**（密钥治理的理论）——本篇是它的**生产落地版**。
>
> **怎么看到结果**：本篇的代码在 `src/test/java/test/test26/test/Test08.java`，**每个能跑的知识点一个 `@Test` 方法**。**跑哪个方法、该看到什么，每一步都写明了。**
>
> | 项 | 说明 |
> |----|------|
> | **跑法** | IDE 里点方法左边绿三角；或 `mvn test -Dtest='test.test26.test.Test08#test01'` |
> | **看输出** | 方法里的 `System.out.println` 打在控制台 |
> | **API 口径** | Spring Security 7.1.0（本地 jar `javap` 实证）、Java 21 |
> | **依赖** | 需要 `spring-boot-starter-oauth2-resource-server`（加法见 [03 篇 §2](03-接进SpringBoot项目.md)） |
> | **跑不了的部分** | **k8s / KMS / NTP 是运维侧的东西**（`kubectl`、`keytool`、`chronyc`）——它们留在各节的**命令块**里，标明"在集群上执行"；**代码侧能验证的部分**（base64 不是加密、`kid` 一致性、轮换顺序、时钟容忍度）全部写成 `@Test` |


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

**先跑一遍，看它到底"加密"了没有**。**建 `Test08.java`**（文件路径：`src/test/java/test/test26/test/Test08.java`）：

```java
package test.test26.test;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import reactor.core.publisher.Flux;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

@SpringBootTest
@ActiveProfiles("test26")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test08 {

    @Test
    void test01() {
        String secret = "k7Jx2mP9QvL3nR8tW1yZ6aB4cD5eF0gH2iJ3kL4mN5o=";

        // k8s Secret 的 data 字段就是这个形态：base64 编码后的字符串
        String stored = Base64.getEncoder().encodeToString(secret.getBytes());
        System.out.println("Secret 里存的（base64 形态）= " + stored);
        System.out.println("任何人 base64 -d 一下就能拿到明文 = "
                + new String(Base64.getDecoder().decode(stored)));
        System.out.println("明文和原来完全一样? "
                + secret.equals(new String(Base64.getDecoder().decode(stored))));
    }
}
```

**跑 `test01`，你会看到**（实测输出）：

```text
Secret 里存的（base64 形态）= azdKeDJtUDlRdkwzblI4dFcxeVo2YUI0Y0Q1ZUYwZ0gyaUoza0w0bU41bz0=
任何人 base64 -d 一下就能拿到明文 = k7Jx2mP9QvL3nR8tW1yZ6aB4cD5eF0gH2iJ3kL4mN5o=
明文和原来完全一样? true
```

**第 2 行就是结论**：**`base64 -d` 是无损还原，不是解密**（00 篇 §2.1 已经用一整节讲过 Base64 的本质）。

> **`Secret` 的价值不在 base64，而在 k8s 对它的访问控制。** 谁拿到了 `Secret` 对象，谁就拿到了密钥原文。

**错误二：以为 etcd 里是加密的**

> **默认情况下，k8s 的 Secret 在 etcd 里是明文存储的。**

**这意味着**：能访问 etcd（或它的备份/快照/磁盘）的人，**能直接读到所有 Secret**。开启 etcd 加密（EncryptionConfiguration）是运维必须做的一步，**但它不总是默认开启**。

**错误三：RBAC 给太宽**

**默认的 `view` 角色就能读 Secret**（在很多集群配置下）。**结果是"能看 pod 的人就能读密钥"**——这通常远超出你希望的范围。

**下面三条命令在集群上跑**（运维侧，需要 `kubectl`）：

```bash
# ① 看 Secret 是不是"只是 base64"（对照 test01 的输出）
kubectl get secret jwt-secret -o jsonpath='{.data.JWT_SECRET}' | base64 -d
# 实测会直接打出密钥明文 —— 证明 base64 不是加密（§2.2 错误一）

# ② 检查默认角色的读密钥权限
kubectl auth can-i get secrets --as=system:serviceaccount:default:default -n default
# 实测多数集群返回 yes —— 这就是"RBAC 过宽"（§2.2 错误三）

# ③ 检查 etcd 加密是否开启（具体命令依集群而定）
#    关键是确认 EncryptionConfiguration 存在
```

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
// 文件：demo/demoX/config/KmsKeyLoader.java
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.util.retry.Retry;

@Component
public class KmsKeyLoader {

    private final WebClient kmsClient;

    public KmsKeyLoader(WebClient.Builder builder) {
        this.kmsClient = builder.baseUrl("${kms.endpoint}").build();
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
                .block(Duration.ofSeconds(60));   // ★ 启动期允许 block（此时还没进入 EventLoop 服务阶段）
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

### 3.2 跑一次：多实例的 `kid` 一致性自检

| 问题 | 症状 | 解法 |
|------|------|------|
| **密钥不一致** | 部分实例签发、部分实例验不过 | 密钥来自同一来源（KMS/同一个 Secret），**启动时校验 `kid` 集合一致** |
| **吊销不一致** | 登出后换个实例又活了 | 共享 Redis（§3.1） |
| **时钟不一致** | 部分实例判过期、部分判有效 | **见 §5** |
| **JWKS 缓存不一致** | 部分实例认识新 `kid`、部分不认识 | 正常（06 篇 §4.3 的"未命中就重拉"会自愈）；但要监控重拉频率 |

**"`kid` 集合一致"这件事可以做成一个健康检查项**。**先跑一次看它输出什么**——**在 `Test08` 里加方法**：

```java
    @Test
    void test02() throws Exception {
        RSAKey k1 = newRsaKey("k-2026-09");        // 旧密钥（验签接受、不再签发）
        RSAKey k2 = newRsaKey("k-2026-10");        // 新密钥

        // 模拟两个实例各自的密钥集：A 还没加载到新密钥，B 已经加载了
        JWKSet instanceA = new JWKSet(List.of(k1));
        JWKSet instanceB = new JWKSet(List.of(k1, k2));

        System.out.println("实例 A 的 health.kids = [" + kidsOf(instanceA) + "]  keyCount=" + instanceA.size());
        System.out.println("实例 B 的 health.kids = [" + kidsOf(instanceB) + "]  keyCount=" + instanceB.size());
        System.out.println("两个实例一致? " + kidsOf(instanceA).equals(kidsOf(instanceB))
                + "   ← 不一致 = 有实例没加载到新密钥");
    }

    /** 造一把带 kid 的 RSA 密钥：公钥 + 私钥 + 用途 */
    private static RSAKey newRsaKey(String kid) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        return new RSAKey.Builder((RSAPublicKey) kp.getPublic())   // ★ javap 实证
                .privateKey((RSAPrivateKey) kp.getPrivate())       // ★ javap 实证
                .keyID(kid)                                        // ★ 这个 kid 就是健康检查里比对的
                .keyUse(KeyUse.SIGNATURE)
                .build();
    }

    /** 把密钥集里的 kid 排好序拼成一行 —— 多实例对照时看的就是它 */
    private static String kidsOf(JWKSet set) {
        return set.getKeys().stream().map(k -> k.getKeyID()).sorted().collect(Collectors.joining(", "));
    }
```

**跑 `test02`，你会看到**（实测输出）：

```text
实例 A 的 health.kids = [k-2026-09]  keyCount=1
实例 B 的 health.kids = [k-2026-09, k-2026-10]  keyCount=2
两个实例一致? false   ← 不一致 = 有实例没加载到新密钥
```

**把这个输出接到 `/actuator/health`**——生产里就是这么做的：

```java
// 文件：demo/demoX/config/JwtKeyHealthConfig.java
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

**用法**（在集群上跑）：滚动发布后，**逐个实例比对 `kids`**——确认所有实例的密钥集一致。这是 03 篇"验证一律用接口"的一个具体应用。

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
# 预期：所有实例输出的 kids 列表一致（格式就是 test02 里那一行）
# ★ 不一致 = 有实例没加载到新密钥（§3.2）
```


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
| **能不能验**（verify） | 新旧都能验（这是 05 篇 §2.6"共存"阶段） |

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

**纪律：映射规则要单一来源。** 05 篇 §2.5 也强调过 `kid` 的取值惯例——**关键是"签名时的 kid"和"验签时查找的 kid"用的是同一套规则**。

**如果 KMS 不给你版本号**（有些平台的版本是内部的不暴露），那就**在你自己的密钥库里加一个别名**（06 篇 §6.2 的 `KeyStoreLoader` 就是这个做法：**密钥库别名直接当 `kid`**）。

### 4.3 轮换的运维编排

把 05 篇 §2.6 的四阶段翻译成**运维可执行的动作**（这一节是 runbook，在集群/KMS 上执行）：

| 阶段 | 运维动作 | 验证 |
|------|---------|------|
| **0 准备** | 在 KMS 生成新密钥 `k2` | 确认 k2 存在 |
| **1 共存** | 把 k2 加入"校验接受"清单（k1 仍可签可验） | 各实例 health 的 `kids` 包含 k1 与 k2（§3.2 的输出） |
| **2 切换** | 把"签发密钥"指向 k2 | **新签的 token 的 `kid` 是 k2**（解码验证） |
| **2 等待** | **等待 ≥ 旧 token 最大有效期 + 时钟余量** | 建议 20 分钟（15 分钟 token + 5 分钟余量） |
| **3 收敛** | 把 k1 移出清单 | 各实例 `kids` 只剩 k2 |

**阶段 2 的等待期不能省**，这是 05 篇 §2.6 强调的硬约束。**生产上建议把它写成一个带显式等待的 runbook，而不是"记得等一会儿"。**

### 4.4 跑一次：轮换顺序为什么必须是"先扩校验、后改签发"

**可以灰度发布密钥，而且推荐**：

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

**把顺序反过来的后果——跑一次看**。**在 `Test08` 里加方法**：

```java
    @Test
    void test03() throws Exception {
        RSAKey k1 = newRsaKey("k-2026-09");
        RSAKey k2 = newRsaKey("k-2026-10");
        Instant now = Instant.now();
        String t1 = sign(k1, now.minusSeconds(60), now.plusSeconds(900));
        String t2 = sign(k2, now.minusSeconds(60), now.plusSeconds(900));

        System.out.println("阶段 1 后（各实例校验清单 = [k1, k2]）:");
        var both = decoderOf(new JWKSet(List.of(k1, k2)));          // 见下方辅助方法
        System.out.println("  k1 签的 token -> " + verify(both, t1));
        System.out.println("  k2 签的 token -> " + verify(both, t2));

        System.out.println("如果反过来——先让新实例签 k2、其他实例校验清单还只有 [k1]:");
        var onlyK1 = decoderOf(new JWKSet(List.of(k1)));
        try {
            onlyK1.decode(t2).block();
            System.out.println("  k2 签的 token -> 通过（不应发生）");
        } catch (Exception e) {
            System.out.println("  k2 签的 token -> " + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "   ← ★ 这就是验不过的窗口");
        }
        System.out.println("  k1 签的 token -> " + verify(onlyK1, t1));
    }

    /** 用某把 key 签一条 token，有效期由调用方给（便于构造边界） */
    private static String sign(RSAKey key, Instant iat, Instant exp) {
        var encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
        return encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).keyId(key.getKeyID()).build(),
                JwtClaimsSet.builder().issuer("https://auth.example.com").subject("user-1001")
                        .issuedAt(iat).expiresAt(exp).build())).getTokenValue();
    }

    /** 用一组固定密钥造 decoder —— 代表"某个实例当前的校验清单" */
    private static NimbusReactiveJwtDecoder decoderOf(JWKSet set) {
        return NimbusReactiveJwtDecoder.withJwkSource(jwt -> Flux.fromIterable(set.getKeys())).build();
    }

    private static String verify(NimbusReactiveJwtDecoder d, String token) {
        try {
            return "通过（sub=" + d.decode(token).block().getSubject() + "）";
        } catch (Exception e) {
            return "拒绝（" + e.getClass().getSimpleName() + "）";
        }
    }
```

**跑 `test03`，你会看到**（实测输出）：

```text
阶段 1 后（各实例校验清单 = [k1, k2]）:
  k1 签的 token -> 通过（sub=user-1001）
  k2 签的 token -> 通过（sub=user-1001）
如果反过来——先让新实例签 k2、其他实例校验清单还只有 [k1]:
  k2 签的 token -> BadJwtException: Failed to validate the token   ← ★ 这就是验不过的窗口
  k1 签的 token -> 通过（sub=user-1001）
```

**第 3 行就是那个事故现场**：**新 token 已经发出去了，其他实例却验不过**——用户看到的是"随机 401"，而运维在日志里只看到一句 `Failed to validate the token`（**它不会告诉你"少了一把 kid=k-2026-10 的密钥"**）。

**回滚为什么简单**：因为**校验侧从来没变**（一直接受 k1 和 k2）。把签发改回 k1 即可——**这就是"先扩校验、后改签发"这个顺序的价值**。

**这个顺序值得记死**：

> **换密钥的正确顺序永远是"先让所有人都能验新的，再开始签新的"。** 反过来（先签新的、再让其他人接受新的）会造成一个"新 token 别人验不过"的窗口。


## 5. 时钟偏差：多实例的隐形杀手

**这是调研确认的体系薄弱点之一，而且它是"静默故障"的典型。**

### 5.1 为什么它是隐形的（这个实验不用等时间：把时钟"按住"）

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

**用 `setClock` 把"现在"钉在任意时刻，这个边界一秒就能测完**。**在 `Test08` 里加方法**：

```java
    @Test
    void test04() throws Exception {
        RSAKey k = newRsaKey("k-2026-10");
        Instant exp = Instant.parse("2026-10-03T10:15:00Z");       // 固定 exp，输出可复现
        String token = sign(k, exp.minusSeconds(900), exp);

        System.out.println("token 的 exp = " + exp + "，容忍度 = 60 秒");
        long[] offsets = {0, 30, 59, 60, 61, 120};
        for (long off : offsets) {
            // ★ 把校验器看到的"现在"固定成 exp + off
            JwtTimestampValidator v = new JwtTimestampValidator(Duration.ofSeconds(60));
            v.setClock(Clock.fixed(exp.plusSeconds(off), ZoneOffset.UTC));
            var d = decoderOf(new JWKSet(k));
            d.setJwtValidator(v);
            String r;
            try {
                d.decode(token).block();
                r = "通过";
            } catch (Exception e) {
                r = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            System.out.println("  现在 = exp + " + off + " 秒 -> " + r);
        }
    }
```

**跑 `test04`，你会看到**（实测输出）：

```text
token 的 exp = 2026-10-03T10:15:00Z，容忍度 = 60 秒
  现在 = exp + 0 秒 -> 通过
  现在 = exp + 30 秒 -> 通过
  现在 = exp + 59 秒 -> 通过
  现在 = exp + 60 秒 -> 通过
  现在 = exp + 61 秒 -> JwtValidationException: Jwt expired at 2026-10-03T10:15:00Z
  现在 = exp + 120 秒 -> JwtValidationException: Jwt expired at 2026-10-03T10:15:00Z
```

**边界精确地落在 60 秒上**：

| 现在 = exp + | 结果 | 说明 |
|-------------|------|------|
| 0 / 30 / 59 秒 | 通过 | 还没过期 |
| **60 秒** | **通过** | ★ **刚好等于容忍度，还没越过** |
| **61 秒** | **拒绝** | ★ 越过容忍度 1 秒就被拦 |
| 120 秒 | 拒绝 | —— |

**这就是"隐形"的数学解释**：**容忍度 60 秒意味着"过期后还能再用 60 秒"**。而反过来，**时钟慢 60 秒的实例会把"已经过期"的 token 判成有效**——**只有当偏差跨过 60 秒，两台实例才会给出不同答案**。

> **`setClock(Clock)` 为什么这么重要**：**时钟相关的边界行为用真实时间测几乎不可能**（你总不能等 15 分钟看它过期）。`setClock` 让这些边界**变成一次毫秒级的测试**。

### 5.2 生产环境的三条要求

| 要求 | 做法 |
|------|------|
| **所有节点同步时钟源** | 都指向同一组 NTP 服务器（或云厂商的内部时钟服务） |
| **监控节点时钟偏移** | 用 `chronyc tracking` / `ntpq -p` 采集偏移量，**超阈值告警** |
| **容器里不要装自己的 NTP** | 容器**共享宿主机时钟**，在容器里跑 NTP 只会添乱 |

**监控阈值建议**：**偏移超过 30 秒就告警**（留出 60 秒容忍度的一半作为缓冲）。

**采集偏移量**（在节点/Pod 上跑）：

```bash
# ① 看节点时钟偏移
kubectl exec <pod> -- chronyc tracking
# 实测会看到 "System time" 一行的偏移量，例如：
#   System time     : 0.000123456 seconds slow of NTP time
# ★ 这一行的绝对值超过 30 秒就该告警（§5.2）

# ② 没有 chrony 时用 ntpq
ntpq -p
# 看 reach 列全是 377、offset 列（毫秒）稳定在小值
```

**一个容易被忽略的点**：**k8s 节点的时钟漂移通常是虚拟化环境更常见**（CPU 被抢占导致时钟跳变）。**如果你们的服务在云上、且用了可突发实例，时钟问题会更明显。**

### 5.3 跑一次：按业务调整容忍度

**默认 60 秒不一定适合你**。可以用 `javap` 实证的构造器调整。**在 `Test08` 里加方法**：

```java
    @Test
    void test05() throws Exception {
        RSAKey k = newRsaKey("k-2026-10");
        Instant exp = Instant.parse("2026-10-03T10:15:00Z");
        String token = sign(k, exp.minusSeconds(900), exp);

        // ① 同一个时刻（过期后 30 秒），四种容忍度各是什么结果
        for (long tolerance : new long[]{0, 10, 60, 120}) {
            JwtTimestampValidator v = new JwtTimestampValidator(Duration.ofSeconds(tolerance));
            v.setClock(Clock.fixed(exp.plusSeconds(30), ZoneOffset.UTC));
            var d = decoderOf(new JWKSet(k));
            d.setJwtValidator(v);
            String r;
            try {
                d.decode(token).block();
                r = "通过";
            } catch (Exception e) {
                r = "拒绝";
            }
            System.out.println("容忍度 = " + tolerance + " 秒，现在 = exp + 30 秒 -> " + r);
        }

        // ② 反向的坑：容忍度远大于有效期
        Instant iat = exp.minusSeconds(30);        // ★ 有效期只有 30 秒
        String shortToken = sign(k, iat, exp);
        JwtTimestampValidator v = new JwtTimestampValidator(Duration.ofSeconds(60));
        v.setClock(Clock.fixed(exp.plusSeconds(45), ZoneOffset.UTC));   // exp 之后 45 秒
        var d = decoderOf(new JWKSet(k));
        d.setJwtValidator(v);
        String r;
        try { d.decode(shortToken).block(); r = "通过"; } catch (Exception e) { r = "拒绝"; }
        System.out.println("30 秒有效期的 token，过期后 45 秒（容忍 60 秒）-> " + r
                + "   ← ★ 它比自身有效期还多活了 45 秒");
    }
```

**跑 `test05`，你会看到**（实测输出）：

```text
容忍度 = 0 秒，现在 = exp + 30 秒 -> 拒绝
容忍度 = 10 秒，现在 = exp + 30 秒 -> 拒绝
容忍度 = 60 秒，现在 = exp + 30 秒 -> 通过
容忍度 = 120 秒，现在 = exp + 30 秒 -> 通过
30 秒有效期的 token，过期后 45 秒（容忍 60 秒）-> 通过   ← ★ 它比自身有效期还多活了 45 秒
```

**前四行是"容忍度就是过期后的宽限窗口"的直接证据**。**最后一行是那个必须避免的配置**：

> **容忍度必须显著小于 token 有效期**（02 篇 §3.2 讲过的约束）。
>
> 一个有效期 30 秒、容忍度 60 秒的系统，**名义上"30 秒就失效"，实际能用 90 秒**——而且这 90 秒里它还**时而有效时而无效**（取决于实例时钟）。**15 分钟的有效期配 60 秒容忍是合理的；30 秒的有效期配 60 秒容忍等于没设过期。**

**容忍度的两面**：

| | 收紧 | 放宽 |
|---|------|------|
| 好处 | 过期 token 的可用窗口更小（更安全） | 不会出现随机 401（更可用） |
| 代价 | 时钟稍有偏差就误判 | **过期后还能再用一段时间**（安全性变差） |

```mermaid
flowchart TD
    Q["容忍度设多少？"] --> T1{"节点时钟准吗？<br/>（有 NTP 监控）"}
    T1 -->|"准"| N1["收紧到 10~30 秒<br/>→ 缩小'过期后仍可用'的窗口"]
    T1 -->|"不准 / 不确定"| N2["放宽到 120 秒<br/>→ 避免随机 401，但接受更长窗口"]

    style N1 fill:#c8e6c9
    style N2 fill:#fff9c4
```

### 5.4 `JwtTimestampValidator` 的完整规格（`javap` 实证）

`test04` / `test05` 用到的就是这一个类，把它的全部能力列清楚：

```text
// ★ javap 实证（spring-security-oauth2-jose-7.1.0.jar）
public final class JwtTimestampValidator implements OAuth2TokenValidator<Jwt> {
    JwtTimestampValidator()                              // 默认容忍 60 秒
    JwtTimestampValidator(Duration clockSkew)            // 自定义容忍度
    void setClock(Clock)                                 // ★ 让"现在"可注入（测试用）
    void setAllowEmptyExpiryClaim(boolean)               // 没有 exp 的 token 是否放行（默认 false）
    void setAllowEmptyNotBeforeClaim(boolean)            // 没有 nbf 的 token 是否放行
    OAuth2TokenValidatorResult validate(Jwt)
}
```

| 参数 | 类型 | 默认值 | 含义 / 约束 |
|------|------|--------|------------|
| `clockSkew` | `Duration` | **60 秒** | 容忍的时钟偏差；**必须显著小于 token 有效期**（§5.3） |
| `setClock` 的入参 | `Clock` | `Clock.systemUTC()` | 判定"现在"用的时钟；**测试里用 `Clock.fixed(...)` 造边界** |
| `setAllowEmptyExpiryClaim` | `boolean` | `false` | **保持默认**——允许"无 `exp` 的 token 通过"等于允许永不过期（09 篇清单第 11 项） |

**返回与异常**：`validate` 返回 `OAuth2TokenValidatorResult`（含 failures 列表，不抛异常）；**但 decoder 会把 failures 包成 `JwtValidationException` 抛给调用方**——这就是 `test04` 里打印出 `JwtValidationException: Jwt expired at ...` 的来源。


## 6. 失败排查

| 现象 | 最可能的原因 |
|------|------------|
| 随机 401，重试就好 | **节点时钟偏差**（§5）——先查 `chronyc tracking` |
| 某实例签发的 token 其他实例验不过 | 密钥集不一致（§3.2）——比对各实例 health 的 `kids`（格式见 `test02` 输出） |
| 轮换后部分用户突然掉线 | 阶段 2 等太短，旧 token 还没过期就把 k1 撤了（§4.3） |
| 轮换刚开始，新 token 就有人验不过 | **顺序反了**（§4.4 `test03` 第 3 行）——先扩校验、后改签发 |
| 容忍度设了却没效果 | 容忍度 ≥ token 有效期（§5.3 `test05` 最后一行） |
| KMS 不可达时服务照常启动但校验全失败 | 用了缓存/默认值兜底（§2.4）——应改成启动失败 |
| 登出后换个实例又活了 | 吊销 Redis 没共享（§3.1） |
| Secret 泄露 | base64 不是加密（§2.2 `test01`）+ RBAC 过宽 |


## 7. 我们走到了哪

**这一篇你学到了**（每个都对应一个你跑过的方法或一段命令）：

| 概念 | 一句话 | 哪个方法 |
|------|--------|---------|
| **环境变量的泄露面** | `kubectl describe`、崩溃转储、CI 日志、子进程继承、`/proc/pid/environ` | §2.1 |
| **k8s Secret 的三个误解** | base64 不是加密 / etcd 默认明文 / 默认角色就能读 | `test01` |
| **KMS 的价值** | 不落盘 + 取用有审计 + 支持自动轮换 + 版本号可当 `kid` | §2.3 |
| **KMS 不可达** | **重试后启动失败**——宁可 CrashLoop 也不要静默用错密钥 | §2.4 |
| **启动期 vs 运行期** | 启动期可以 `block()`，运行期绝不能（容易混淆的边界） | §2.4 |
| **多实例三条路** | 校验免费 / 吊销要共享 Redis / 轮换要协调 | §3 |
| **Redis 挂了** | 显式策略（放行 or 拒绝）+ 告警，**不能随手 catch**；短时效仍是第一道防线 | §3.1 |
| **`kid` 一致性自检** | 暴露到 actuator，滚动发布后逐实例比对 | `test02` |
| **轮换顺序铁律** | **先扩校验、后改签发**——反过来就是 `test03` 那个"验不过的窗口" | `test03` |
| **灰度换钥** | 靠"校验清单已提前扩好"实现，回滚=把签发改回去 | §4.4 |
| **时钟偏差是隐形杀手** | 症状是"随机 401、重试就好"，**只在偏差跨过容忍度时暴露** | `test04` |
| **60 秒边界** | 实测：exp+60 秒通过、exp+61 秒拒绝 | `test04` |
| **时钟三要求** | 同步 NTP / 监控偏移（>30 秒告警）/ 容器不要装自己的 NTP | §5.2 |
| **容忍度权衡** | 收紧更安全但要时钟准；**但必须显著小于有效期** | `test05` |
| **`setClock(Clock)`** | 让时间相关的边界行为变得可测——不用真的等 | `test04` / `test05` |

### 合上书自测

不看上文，试着回答：

1. k8s Secret 的三个常见误解是什么？base64 能不能保护密钥？（§2.2）
2. KMS 不可达时为什么必须启动失败？带着缓存的旧密钥运行有什么风险？（§2.4）
3. 换密钥的正确顺序是什么？**`test03` 的哪一行输出演示了反过来会出什么问题**？（§4.4）
4. 为什么时钟偏差问题"隐形"？**`test04` 里边界落在哪一秒？**（§5.1）
5. 容忍度设 60 秒，而 token 有效期只有 30 秒——有什么问题？**`test05` 最后一行给出了什么证据**？（§5.3）
6. `setClock` 解决了什么测试难题？（§5.4）

**下一篇**：[09-攻击面与应急处置](09-攻击面与应急处置.md) — 这套体系会被怎么打、泄露了怎么办、上线前该核对什么。


> **想深入？→ [附录 08-Agent安全深度/03-Agent机器身份与OAuth §5.2]**：令牌在 Redis 中的存储实现（`ReactiveStringRedisTemplate` 的完整用法）。
> **想深入？→ [教程 04-企业级架构主干/13-部署与运维]**：k8s 部署、Secret 管理、健康探针、HPA 的完整工程实践。
