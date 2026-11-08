# 项目 07：跨国多租户 SaaS Agent 平台 — 01-最小 Demo：单租户雏形

> **定位**：单租户 SaaS 雏形——租户注册、成员登录（JWT）、SSE 流式对话。**刻意只支持一个租户**——多租户隔离在下一迭代以"真实痛点驱动"的方式引入，避免一上来就过度设计。**本篇是全项目「学习态」的锚点：一个包 `demo.demo07`、单应用、端口 8081、单 profile `demo07`**（与 [00-需求分析与架构设计 §5] 一致）。
>
> **本篇组织 = 步骤流**：6 个步骤，每步一小段代码（≤50 行）+ `✅ 立即验证`（完整 curl + 预期输出）。**抄完一步、跑一步、看到效果，再进下一步**。所有类只在被使用的步骤出现。
>
> **学习态口径**：注册/登录的租户存储用**内存 Map**；R2DBC/PostgreSQL/Flyway 本篇不引入（蓝图见 §5「生产态升级」，v2 篇实际落地）。唯一新增依赖是 jjwt（以「pom.xml 追加依赖」块给出）。
>
> 「遇到阻塞？→ [教程 00-Agent基础与核心/01-Spring-AI框架入门]、[教程 00-Agent基础与核心/02-ChatClient与对话模型]、[教程 05-SpringAI核心机制/08-SSE流式通信]、[教程 11-企业级架构主干/07-多租户隔离与资源治理]；API 真实性以 [教程 23-SpringAI2-API基准] 为准」


## 1. 为什么最小 Demo 是"单租户雏形"而不是直接上多租户隔离

### 1.1 四问（首迭代豁免）

| 问 | 答 |
|----|----|
| **新增了什么需求** | 一个最小可运行的 SaaS 雏形：租户注册、成员登录（JWT）、SSE 流式对话 |
| **影响了哪些模块** | 全新代码库（地基篇，无历史包袱） |
| **架构如何演进** | 单体：WebFilter（认证上下文）→ Controller → ChatClient；存储为内存 Map（生产态 = PostgreSQL schema 隔离，见 §5） |
| **上一版痛点是什么** | **首迭代豁免**——驱动力是"把 SaaS 的三件套（身份/对话/伏笔）先跑起来" |

### 1.2 演进策略：埋接缝、不建隔离（ADR-231）

1. **隔离推到 v2**：v1 只有一个租户，任何隔离代码都没有真实对手——先让"租户互为不可信方"这条 SaaS 铁律以**行为方式**预演（步骤 5 的租户前缀会话键），物理隔离等第二家客户签约再建
2. **伏笔从第一天埋**：所有实体带 `tenantId` 字段、会话键带租户前缀——v2 换 PostgreSQL 时这些字段就是 `tenant_id` 列与租户 schema 的映射基础，业务代码零改动
3. **上下文收敛**：请求级身份只从 `AuthContext` 一个入口取（Reactor Context 传递），v2 在过滤器里追加租户绑定即可，业务链路不动

**领域模型（伏笔的可视化）**：下面的关系在学习态就是几个 record 的字段，在生产态就是表与列——`tenant_id` 从第一天就在每个实体上：

```mermaid
erDiagram
    TENANT ||--o{ SAAS_USER : "has"
    TENANT ||--o{ CONVERSATION : "has"
    SAAS_USER ||--o{ CONVERSATION : "starts"

    TENANT {
        uuid tenant_id PK "注册即生成"
        string name
        string plan "v1 恒为 FREE，v3 起被配额消费"
    }
    SAAS_USER {
        uuid user_id PK
        uuid tenant_id FK "多租户伏笔：未来所有业务实体的标配字段"
        string email "唯一键（登录名）"
        string password_hash "PBKDF2 非明文"
    }
    CONVERSATION {
        uuid tenant_id FK "会话键的租户前缀来源"
        string session_id "前端传入，键为 tenant_id:session_id"
    }
```

> v1 边界：**只做三件事**（注册/登录/对话）。不做多租户隔离（v2）、配额限流（v3）、模型路由（v4）、计费（v5）——这些属于"第二个租户出现后才会疼"的问题，本篇不预支复杂度。

## 2. 本篇建成的结构总览

代码按步骤逐步出现，**不要提前抄**：

```
demo.demo07
├── ApplicationDemo07.java        # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
├── identity/                     # 身份域：注册、登录、JWT 签发与验签
│   ├── controller/               # 步骤 2/3：AuthController（/demo07/auth 的注册/登录/租户清单端点）
│   └── service/                  # 步骤 2/3：TenantStore（内存租户存储）+ PasswordHasher + AuthService + JwtService
├── tenant/                       # 租户上下文：认证主体在响应式链路上的传递
│   ├── AuthContext.java          # 步骤 4：认证主体 record（由 JWT 解析而来）
│   └── AuthContextFilter.java    # 步骤 4：WebFilter——验签、拦截、写 Reactor Context
└── chat/                         # 对话域：SSE 流式对话 + 会话记忆
    ├── controller/               # 步骤 5：ChatController（/demo07/chat SSE 端点）
    ├── service/                  # 步骤 5：ChatService（对话业务）+ AgentEvent（事件协议）
    └── config/                   # 步骤 5：ChatConfig（ChatMemory Bean 装配）
```

## 3. 动手前：工程基线确认（2 分钟）

你已有单工程仓库（pom 由 spring-boot-starter-parent 4.1.0 管理，完整 pom 见 [00-需求分析与架构设计 §5.1]）。确认 `pom.xml` 的 `<dependencies>` 中有：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webflux</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-model-openai</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <optional>true</optional>
</dependency>
```

以及 `dependencyManagement` 里的 `spring-ai-bom` 2.0.0（没有就补上）。**学习态不需要** R2DBC/PostgreSQL/Flyway/Redis——pom 里若抄了旧版残留，删掉。

## 4. 步骤流（抄一步、跑一步）

### 步骤 1：应用骨架跑起来

**为什么**：`application.yaml` 只放全局骨架（`.env` 导入 + profile 激活），业务配置放 `application-demo07.yaml`——**profile 名必须与配置文件名一致**，否则配置整份不生效。启动类放包根，`@SpringBootApplication` 的组件扫描才能覆盖全部子包（放错层级 = 兄弟包 Bean 全失踪，单工程多包组织最常见翻车点）。

`src/main/resources/application.yaml`（全局骨架）：

```yaml
spring:
  application:
    name: demo07
  config:
    import: optional:file:.env[.properties]   # 环境变量从 .env 导入，不落明文
  profiles:
    active: demo07                      # 业务配置在 application-demo07.yaml（profile 名与文件名逐字自洽）
```

`src/main/resources/application-demo07.yaml`（业务配置，新建；学习态无数据源）：

```yaml
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
server:
  port: 8081
```

`demo/demo07/ApplicationDemo07.java`：

```java
package demo.demo07;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApplicationDemo07 {
    static void main(String[] args) {
        SpringApplication.run(ApplicationDemo07.class, args);
    }
}
```

**✅ 立即验证**：

```bash
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run
```

预期启动日志出现（端口是 8081 而非默认 8080，说明 profile 生效）：

```
Started ApplicationDemo07 in 2.3 seconds
Netty started on port 8081
```

失败排查：端口还是 8080 → profile 没生效，检查 `active: demo07` 与文件名 `application-demo07.yaml` 是否逐字一致。


### 步骤 2：注册端点（租户 + 管理员落内存存储）

**为什么**：SaaS 的第一入口是"企业客户注册"——一次注册产生**一个租户 + 一个管理员成员**。它此刻需要三个类：`TenantStore` 是学习态的内存存储（`ConcurrentHashMap`，生产态换 PostgreSQL 时整个类替换为仓库层，见 §5）；`PasswordHasher` 用纯 JDK 的 PBKDF2 做密码哈希（**零新依赖**，注册与登录共用）；`AuthController` 是 `/demo07/auth` 的最薄壳（只做参数接收与转发，业务在 `AuthService`）。命名纪律：挂 `@RestController` 的类一律叫 `XxxController`；**service 单实现直接写类，禁止 interface+impl**。

`demo/demo07/identity/service/TenantStore.java`（实体 record 的字段就是 §1.2 领域模型的列——`tenantId` 伏笔在字段层面已就位）：

```java
package demo.demo07.identity.service;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 租户/成员内存存储（学习态）：重启即清空；生产态换 PostgreSQL schema 隔离（§5）。 */
@Component
public class TenantStore {

    /** 租户账户（生产态 tenant 表的一行）。plan v1 恒为 FREE，v3 起升级为分级枚举。 */
    public record TenantAccount(UUID tenantId, String name, String plan) {}

    /** 成员账户（生产态 saas_user 表的一行）。tenantId 是多租户伏笔：未来所有业务实体的标配字段。 */
    public record UserAccount(UUID userId, UUID tenantId, String email, String passwordHash) {}

    /** 注册结果：一次注册同时产生租户 + 管理员。 */
    public record TenantRegistration(TenantAccount tenant, UserAccount admin) {}

    private final Map<UUID, TenantAccount> tenants = new ConcurrentHashMap<>();
    private final Map<String, UserAccount> usersByEmail = new ConcurrentHashMap<>();

    /** 注册：一个租户 + 管理员原子落账。email 唯一约束先行（已存在返回 null，避免孤儿租户）。 */
    public TenantRegistration register(String companyName, String adminEmail, String passwordHash) {
        UserAccount admin = new UserAccount(UUID.randomUUID(), UUID.randomUUID(),
                adminEmail, passwordHash);
        if (usersByEmail.putIfAbsent(adminEmail, admin) != null) {
            return null;
        }
        TenantAccount tenant = new TenantAccount(admin.tenantId(), companyName, "FREE");
        tenants.put(tenant.tenantId(), tenant);
        return new TenantRegistration(tenant, admin);
    }

    /** 已注册租户清单（GET /demo07/auth/tenants 的数据源，存储内容的接口可观察出口）。 */
    public List<TenantAccount> allTenants() {
        return List.copyOf(tenants.values());
    }
}
```

`demo/demo07/identity/service/PasswordHasher.java`（纯 JDK PBKDF2，零新依赖；`MessageDigest.isEqual` 是常数时间比较，防时序侧信道）：

```java
package demo.demo07.identity.service;

import org.springframework.stereotype.Component;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** 密码哈希：PBKDF2WithHmacSHA256，12 万次迭代。存"算法:盐:哈希"，永不存明文。 */
@Component
public class PasswordHasher {

    private static final int ITERATIONS = 120_000;
    private static final int KEY_LENGTH = 256;

    private final SecureRandom random = new SecureRandom();

    public String hash(String rawPassword) {
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        byte[] hash = pbkdf2(rawPassword.toCharArray(), salt, ITERATIONS);
        return ITERATIONS + ":" + Base64.getEncoder().encodeToString(salt)
                + ":" + Base64.getEncoder().encodeToString(hash);
    }

    public boolean matches(String rawPassword, String stored) {
        String[] parts = stored.split(":");
        byte[] salt = Base64.getDecoder().decode(parts[1]);
        byte[] expected = Base64.getDecoder().decode(parts[2]);
        byte[] actual = pbkdf2(rawPassword.toCharArray(), salt, Integer.parseInt(parts[0]));
        return MessageDigest.isEqual(expected, actual);   // 常数时间比较
    }

    private byte[] pbkdf2(char[] password, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_LENGTH);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 计算失败", e);
        }
    }
}
```

`demo/demo07/identity/service/AuthService.java`（注册业务：哈希 + 落账 + 唯一约束转 409）：

```java
package demo.demo07.identity.service;

import demo.demo07.identity.service.TenantStore.TenantRegistration;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 身份业务：注册/登录的编排逻辑全在这（Controller 只转发）。 */
@Service
public class AuthService {

    private final TenantStore store;
    private final PasswordHasher hasher;

    public AuthService(TenantStore store, PasswordHasher hasher) {
        this.store = store;
        this.hasher = hasher;
    }

    public TenantRegistration register(String companyName, String adminEmail, String rawPassword) {
        TenantRegistration reg = store.register(companyName, adminEmail, hasher.hash(rawPassword));
        if (reg == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该邮箱已注册");
        }
        return reg;
    }
}
```

`demo/demo07/identity/controller/AuthController.java`（步骤 2 版：只有注册与租户清单）：

```java
package demo.demo07.identity.controller;

import demo.demo07.identity.service.AuthService;
import demo.demo07.identity.service.TenantStore;
import demo.demo07.identity.service.TenantStore.TenantRegistration;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/demo07/auth")
public class AuthController {

    private final AuthService authService;
    private final TenantStore store;

    public AuthController(AuthService authService, TenantStore store) {
        this.authService = authService;
        this.store = store;
    }

    public record RegisterRequest(String companyName, String adminEmail, String password) {}

    public record RegisterResponse(UUID tenantId, UUID userId) {}

    @PostMapping("/register")
    public Mono<RegisterResponse> register(@RequestBody RegisterRequest req) {
        // PBKDF2 是 CPU 密集操作（12 万次迭代），切 boundedElastic 执行，不占 Netty EventLoop
        return Mono.fromCallable(() -> {
                    TenantRegistration reg = authService.register(
                            req.companyName(), req.adminEmail(), req.password());
                    return new RegisterResponse(reg.tenant().tenantId(), reg.admin().userId());
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 租户清单：内存存储的接口可观察出口（验证注册是否真实落账）。 */
    @GetMapping("/tenants")
    public List<TenantStore.TenantAccount> tenants() {
        return store.allTenants();
    }
}
```

**✅ 立即验证**：

```bash
curl -s -X POST "http://localhost:8081/demo07/auth/register" \
  -H "Content-Type: application/json" \
  -d '{"companyName":"Acme","adminEmail":"admin@acme.io","password":"s3cret-Pass"}'
# 预期输出（UUID 随机）：
# {"tenantId":"5f0c2a1e-8b3d-4c6a-9e2f-1a7b8c9d0e1f","userId":"9c1b3e5a-2d4f-4a6b-8c0e-3f5a7b9d1c2e"}

curl http://localhost:8081/demo07/auth/tenants
# 预期输出（租户真实落账）：
# [{"tenantId":"5f0c2a1e-8b3d-4c6a-9e2f-1a7b8c9d0e1f","name":"Acme","plan":"FREE"}]

curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo07/auth/register" \
  -H "Content-Type: application/json" \
  -d '{"companyName":"Acme","adminEmail":"admin@acme.io","password":"s3cret-Pass"}'
# 预期输出：409（email 唯一约束生效）
```

失败排查：404 → Controller 没被扫到（启动类是否在 `demo.demo07` 包根）；409 不出现 → `putIfAbsent` 抄成了 `put`。


### 步骤 3：登录端点（JWT 签发，jjwt 依赖追加块）

**为什么**：SaaS 的登录要发一个**自包含凭证**——后续每个受保护请求凭它自证身份，服务端不用存会话状态（为 v12 全球接入的无状态亲和打地基）。JWT 三段式（头.载荷.签名）里塞进 `tenant_id`/`plan`/`email`：下游（v3 配额、v4 路由）直接从凭证读租户档位，不用每请求查库。此刻才引入 jjwt 依赖（**铁律五：什么时候被用到什么时候才出现**）。`JwtService` 本步只写**签发**——解析在步骤 4 验签时才需要。

**需在 pom.xml 中添加依赖**（jjwt 0.12.6，坐标真实；本地 Maven 仓库暂无该 jar，下列链式 API 为 jjwt 0.12.x 官方签名，引入依赖后编译即实证）：

```xml
<!-- v1 认证：JWT 签发与验签（需在 pom.xml 中添加依赖） -->
<dependency>
    <groupId>io.jsonwebtoken</groupId>
    <artifactId>jjwt-api</artifactId>
    <version>0.12.6</version>
</dependency>
<dependency>
    <groupId>io.jsonwebtoken</groupId>
    <artifactId>jjwt-impl</artifactId>
    <version>0.12.6</version>
    <scope>runtime</scope>
</dependency>
<dependency>
    <groupId>io.jsonwebtoken</groupId>
    <artifactId>jjwt-jackson</artifactId>
    <version>0.12.6</version>
    <scope>runtime</scope>
</dependency>
```

`src/main/resources/application-demo07.yaml` **整文件替换为**（新增 `app.jwt.secret`；其余同步骤 1）：

```yaml
spring:
  ai:
    openai:
      base-url: https://api.deepseek.com          # DeepSeek 兼容 OpenAI 协议
      api-key: ${DEEPSEEK_API_KEY}                # 环境变量，不落明文
      chat:
        model: deepseek-chat          # Spring AI 2.0.0：无 options 中缀，参数直挂
app:
  jwt:
    secret: ${JWT_SECRET:dev-only-change-me-in-prod-please-32bytes}   # HMAC 密钥，须 ≥32 字节
server:
  port: 8081
```

`demo/demo07/identity/service/JwtService.java`（步骤 3 版：只有签发）：

```java
package demo.demo07.identity.service;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/** JWT 签发：载荷自带租户身份，下游（v3 配额/v4 路由）直接消费，不查库。 */
@Component
public class JwtService {

    private final SecretKey key;

    public JwtService(@Value("${app.jwt.secret}") String secret) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    /** 1 小时有效；tenant_id/plan/email 进载荷（自包含凭证）。 */
    public String issue(UUID tenantId, UUID userId, String email, String plan) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(userId.toString())
                .claim("tenant_id", tenantId.toString())
                .claim("email", email)
                .claim("plan", plan)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(3600)))
                .signWith(key)
                .compact();
    }
}
```

`demo/demo07/identity/service/TenantStore.java` **整类替换为**（新增 `findByEmail`/`findTenant` 两方法供登录使用；其余与步骤 2 一致）：

```java
package demo.demo07.identity.service;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 租户/成员内存存储（学习态）：重启即清空；生产态换 PostgreSQL schema 隔离（§5）。 */
@Component
public class TenantStore {

    /** 租户账户（生产态 tenant 表的一行）。plan v1 恒为 FREE，v3 起升级为分级枚举。 */
    public record TenantAccount(UUID tenantId, String name, String plan) {}

    /** 成员账户（生产态 saas_user 表的一行）。tenantId 是多租户伏笔：未来所有业务实体的标配字段。 */
    public record UserAccount(UUID userId, UUID tenantId, String email, String passwordHash) {}

    /** 注册结果：一次注册同时产生租户 + 管理员。 */
    public record TenantRegistration(TenantAccount tenant, UserAccount admin) {}

    private final Map<UUID, TenantAccount> tenants = new ConcurrentHashMap<>();
    private final Map<String, UserAccount> usersByEmail = new ConcurrentHashMap<>();

    /** 注册：一个租户 + 管理员原子落账。email 唯一约束先行（已存在返回 null，避免孤儿租户）。 */
    public TenantRegistration register(String companyName, String adminEmail, String passwordHash) {
        UserAccount admin = new UserAccount(UUID.randomUUID(), UUID.randomUUID(),
                adminEmail, passwordHash);
        if (usersByEmail.putIfAbsent(adminEmail, admin) != null) {
            return null;
        }
        TenantAccount tenant = new TenantAccount(admin.tenantId(), companyName, "FREE");
        tenants.put(tenant.tenantId(), tenant);
        return new TenantRegistration(tenant, admin);
    }

    /** 登录用：按 email 找成员；不存在返回 null（由上层转 401）。 */
    public UserAccount findByEmail(String email) {
        return usersByEmail.get(email);
    }

    /** 登录用：取成员所属租户（plan 进 JWT 载荷）。 */
    public TenantAccount findTenant(UUID tenantId) {
        return tenants.get(tenantId);
    }

    /** 已注册租户清单（GET /demo07/auth/tenants 的数据源，存储内容的接口可观察出口）。 */
    public List<TenantAccount> allTenants() {
        return List.copyOf(tenants.values());
    }
}
```

`demo/demo07/identity/service/AuthService.java` **整类替换为**（新增 `login`；其余与步骤 2 一致）：

```java
package demo.demo07.identity.service;

import demo.demo07.identity.service.TenantStore.TenantRegistration;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 身份业务：注册/登录的编排逻辑全在这（Controller 只转发）。 */
@Service
public class AuthService {

    private final TenantStore store;
    private final PasswordHasher hasher;
    private final JwtService jwt;

    public AuthService(TenantStore store, PasswordHasher hasher, JwtService jwt) {
        this.store = store;
        this.hasher = hasher;
        this.jwt = jwt;
    }

    public TenantRegistration register(String companyName, String adminEmail, String rawPassword) {
        TenantRegistration reg = store.register(companyName, adminEmail, hasher.hash(rawPassword));
        if (reg == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该邮箱已注册");
        }
        return reg;
    }

    /** 登录：验密码 → 取租户档位 → 签发 JWT。任何一环不匹配都是同一个 401（不泄露哪个环节错）。 */
    public String login(String email, String rawPassword) {
        TenantStore.UserAccount user = store.findByEmail(email);
        if (user == null || !hasher.matches(rawPassword, user.passwordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "邮箱或密码错误");
        }
        TenantStore.TenantAccount tenant = store.findTenant(user.tenantId());
        return jwt.issue(user.tenantId(), user.userId(), user.email(), tenant.plan());
    }
}
```

`demo/demo07/identity/controller/AuthController.java` **整类替换为**（新增登录端点；其余与步骤 2 一致）：

```java
package demo.demo07.identity.controller;

import demo.demo07.identity.service.AuthService;
import demo.demo07.identity.service.TenantStore;
import demo.demo07.identity.service.TenantStore.TenantRegistration;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/demo07/auth")
public class AuthController {

    private final AuthService authService;
    private final TenantStore store;

    public AuthController(AuthService authService, TenantStore store) {
        this.authService = authService;
        this.store = store;
    }

    public record RegisterRequest(String companyName, String adminEmail, String password) {}

    public record RegisterResponse(UUID tenantId, UUID userId) {}

    public record LoginRequest(String email, String password) {}

    @PostMapping("/register")
    public Mono<RegisterResponse> register(@RequestBody RegisterRequest req) {
        // PBKDF2 是 CPU 密集操作（12 万次迭代），切 boundedElastic 执行，不占 Netty EventLoop
        return Mono.fromCallable(() -> {
                    TenantRegistration reg = authService.register(
                            req.companyName(), req.adminEmail(), req.password());
                    return new RegisterResponse(reg.tenant().tenantId(), reg.admin().userId());
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping("/login")
    public Mono<Map<String, String>> login(@RequestBody LoginRequest req) {
        // 登录含 PBKDF2 校验，同样切 boundedElastic
        return Mono.fromCallable(() -> Map.of("token", authService.login(req.email(), req.password())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 租户清单：内存存储的接口可观察出口（验证注册是否真实落账）。 */
    @GetMapping("/tenants")
    public List<TenantStore.TenantAccount> tenants() {
        return store.allTenants();
    }
}
```

**✅ 立即验证**：

```bash
# 注册（重启过就先重新注册——内存存储重启即清空）
curl -s -X POST "http://localhost:8081/demo07/auth/register" \
  -H "Content-Type: application/json" \
  -d '{"companyName":"Acme","adminEmail":"admin@acme.io","password":"s3cret-Pass"}'

TOKEN=$(curl -s -X POST "http://localhost:8081/demo07/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"email":"admin@acme.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')
echo "$TOKEN"
# 预期输出：eyJhbGciOiJIUzM4NCJ9.eyJzdWIiOiI5YzFi...（三段式 JWT）

# 载荷核对：中间段 base64 解码，应含 tenant_id/email/plan/sub/exp
echo "$TOKEN" | cut -d. -f2 | base64 -d 2>/dev/null; echo
# 预期输出（键齐全，值随注册而异）：
# {"sub":"9c1b...","tenant_id":"5f0c...","email":"admin@acme.io","plan":"FREE",...}

curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo07/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"email":"admin@acme.io","password":"wrong"}'
# 预期输出：401
```

失败排查：登录 500 且日志有 `WeakKeyException` → `JWT_SECRET` 不足 32 字节；载荷里没有 `plan` → `issue()` 的 claim 行抄漏。


### 步骤 4：认证过滤器（受保护边界 + Reactor Context）

**为什么**：除了注册/登录，所有端点都要"先验身份再办事"。在 WebFlux 里这件事的形态是 **WebFilter**：请求进来先验签 JWT，通过则把 `AuthContext` 写进 **Reactor Context** 放行，不通过直接 401。**为什么不用 ThreadLocal**：响应式链路的执行线程会在算子间切换，ThreadLocal 在切换点必然丢/串号（这是 WebFlux 铁律，也是 ADR-232）——Reactor Context 随信号传播，是唯一正确的请求上下文载体。`AuthContext` 是全链路唯一的身份入口：v2 在这个过滤器里追加租户绑定（RLS），业务代码零改动。

`demo/demo07/tenant/AuthContext.java`：

```java
package demo.demo07.tenant;

/** 认证主体：由 JWT 解析得到，随请求写入 Reactor Context（全程禁 ThreadLocal）。 */
public record AuthContext(String tenantId, String userId, String email, String plan) {}
```

`demo/demo07/identity/service/JwtService.java` **整类替换为**（新增 `parse` 与 `TokenClaims`，供过滤器验签；其余与步骤 3 一致）：

```java
package demo.demo07.identity.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/** JWT 签发与验签：载荷自带租户身份，下游（v3 配额/v4 路由）直接消费，不查库。 */
@Component
public class JwtService {

    private final SecretKey key;

    public JwtService(@Value("${app.jwt.secret}") String secret) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    /** 1 小时有效；tenant_id/plan/email 进载荷（自包含凭证）。 */
    public String issue(UUID tenantId, UUID userId, String email, String plan) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(userId.toString())
                .claim("tenant_id", tenantId.toString())
                .claim("email", email)
                .claim("plan", plan)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(3600)))
                .signWith(key)
                .compact();
    }

    /** 验签 + 解析：签名不符/过期/格式错误都抛异常，由过滤器统一转 401。 */
    public TokenClaims parse(String token) {
        Claims claims = Jwts.parser().verifyWith(key).build()
                .parseSignedClaims(token).getPayload();
        return new TokenClaims(
                claims.get("tenant_id", String.class),
                claims.getSubject(),
                claims.get("email", String.class),
                claims.get("plan", String.class));
    }

    public record TokenClaims(String tenantId, String userId, String email, String plan) {}
}
```

`demo/demo07/tenant/AuthContextFilter.java`（白名单 = 注册/登录/actuator；其余一律验签）：

```java
package demo.demo07.tenant;

import demo.demo07.identity.service.JwtService;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

import java.util.Set;

/** 认证过滤器：JWT 验签 → AuthContext 写 Reactor Context 放行；失败一律 401。 */
@Component
public class AuthContextFilter implements WebFilter {

    /** Reactor Context 的 key，Controller 侧用 Flux.deferContextual 读取。 */
    public static final String AUTH_CONTEXT_KEY = "authContext";

    private static final Set<String> WHITELIST_PREFIXES = Set.of("/demo07/auth/", "/actuator/");

    private final JwtService jwtService;

    public AuthContextFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (WHITELIST_PREFIXES.stream().anyMatch(path::startsWith)) {
            return chain.filter(exchange);           // 注册/登录/健康检查放行
        }

        String header = exchange.getRequest().getHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }

        return Mono.fromCallable(() -> jwtService.parse(header.substring(7)))
                .map(c -> new AuthContext(c.tenantId(), c.userId(), c.email(), c.plan()))
                .flatMap(auth -> chain.filter(exchange)
                        // 上下文随信号传播：下游任何算子都能读，线程切换不丢
                        .contextWrite(ctx -> ctx.put(AUTH_CONTEXT_KEY, auth)))
                .onErrorResume(e -> {
                    exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
                    return exchange.getResponse().setComplete();
                });
    }
}
```

**✅ 立即验证**（`/demo07/chat` 端点下一步才建——此刻对它请求，401 来自过滤器而非路由，恰好证明"边界先于业务"）：

```bash
curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo07/chat" \
  -H "Content-Type: application/json" -d '{"sessionId":"s1","message":"hi"}'
# 预期输出：401（无 Authorization 头即被拒）

curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo07/chat" \
  -H "Authorization: Bearer not-a-jwt" \
  -H "Content-Type: application/json" -d '{"sessionId":"s1","message":"hi"}'
# 预期输出：401（验签失败走 onErrorResume）

curl -s -o /dev/null -w "%{http_code}\n" -X POST "http://localhost:8081/demo07/auth/login" \
  -H "Content-Type: application/json" -d '{"email":"admin@acme.io","password":"s3cret-Pass"}'
# 预期输出：200（白名单路径不受过滤器拦截）
```

失败排查：白名单路径也 401 → `WHITELIST_PREFIXES` 前缀抄错（必须 `/demo07/auth/`）；合法 token 也 401 → 签发与验签的 `app.jwt.secret` 不一致。


### 步骤 5：SSE 对话（ChatClient 显式挂记忆 + 租户前缀会话键）

**为什么**：对话是平台的主业务。四个小类各司其职：`AgentEvent` 是返回给前端的事件协议（sealed interface = 编译期穷尽所有事件类型）；`ChatConfig` 装配 `ChatMemory` Bean（官方 `spring-ai-model` 核心包仅内置内存仓库——builder 默认即 `InMemoryChatMemoryRepository`，javap 实证；另有官方 JDBC 仓储模块已实证可用，但本平台多租户列需求强，生产态自研或官方模块二选一，见 [教程 05-SpringAI核心机制/05-ChatMemory持久化与工业级记忆存储 §4.5]）；`ChatService` 持有对话业务——**必须显式挂 `MessageChatMemoryAdvisor`**（2.0.0 的自动配置只装配 `ChatMemory` Bean、不会自动挂 advisor，javap 实证），并且**会话键带租户前缀**（`tenantId:sessionId`——不同租户的"会话 1"互不可见，这是 v2 租户键前缀隔离的行为级预演）；`ChatController` 是最薄壳，从 Reactor Context 读身份。

```mermaid
sequenceDiagram
    autonumber
    participant C as 前端/curl
    participant F as AuthContextFilter
    participant CC as ChatController
    participant CS as ChatService
    participant M as MessageChatMemoryAdvisor
    participant LLM as DeepSeek

    C->>F: POST /demo07/chat（Bearer JWT）
    F->>F: jjwt 验签 → AuthContext
    F->>CC: contextWrite 写入 Reactor Context 后放行
    CC->>CS: chat(auth, sessionId, message)
    CS->>M: CONVERSATION_ID = tenantId:sessionId
    M->>LLM: system + 历史消息 + 本轮 user 消息
    LLM-->>C: SSE 流式 delta（包装为 AgentEvent）
```

`demo/demo07/chat/service/AgentEvent.java`：

```java
package demo.demo07.chat.service;

/** Agent 事件协议（v1 最小形态：增量 token / 完成）。 */
public sealed interface AgentEvent {

    record TokenDelta(String delta) implements AgentEvent {}

    record Done() implements AgentEvent {}
}
```

`demo/demo07/chat/config/ChatConfig.java`：

```java
package demo.demo07.chat.config;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatConfig {

    @Bean
    public ChatMemory chatMemory() {
        // Spring AI 2.0.0 官方仅内存仓库，builder 默认即 InMemoryChatMemoryRepository（javap 实证）；
        // 持久化是 v2 生产态升级（PG schema 隔离）的一部分
        return MessageWindowChatMemory.builder()
                .maxMessages(20)
                .build();
    }
}
```

`demo/demo07/chat/service/ChatService.java`：

```java
package demo.demo07.chat.service;

import demo.demo07.tenant.AuthContext;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

/** 对话业务：身份来自 Reactor Context，会话键带租户前缀（v2 租户隔离的行为级预演）。 */
@Service
public class ChatService {

    private final ChatClient.Builder chatClientBuilder;
    private final ChatMemory chatMemory;

    public ChatService(ChatClient.Builder chatClientBuilder, ChatMemory chatMemory) {
        this.chatClientBuilder = chatClientBuilder;
        this.chatMemory = chatMemory;
    }

    public Flux<ServerSentEvent<AgentEvent>> chat(AuthContext auth, String sessionId, String message) {
        return chatClientBuilder.build()
                .prompt()
                .system("你是客户支持助手。回答要简洁、基于事实；不知道就明说不知道。")
                .advisors(a -> a
                        // ⚠ 记忆 Advisor 必须显式挂载：2.0.0 自动配置只装配 ChatMemory Bean，
                        // 不会自动把 MessageChatMemoryAdvisor 挂到 ChatClient（javap 实证）
                        .advisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                        // 租户前缀会话键：tenantId:sessionId，不同租户同 sessionId 记忆互不可见
                        .param(ChatMemory.CONVERSATION_ID, auth.tenantId() + ":" + sessionId))
                .user(message)
                .stream()
                .content()                                        // Flux<String> 增量 token
                .<AgentEvent>map(AgentEvent.TokenDelta::new)
                .concatWithValues(new AgentEvent.Done())
                .map(ev -> ServerSentEvent.<AgentEvent>builder(ev).build());
    }
}
```

`demo/demo07/chat/controller/ChatController.java`：

```java
package demo.demo07.chat.controller;

import demo.demo07.chat.service.AgentEvent;
import demo.demo07.chat.service.ChatService;
import demo.demo07.tenant.AuthContext;
import demo.demo07.tenant.AuthContextFilter;

import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/demo07/chat")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    public record ChatRequest(String sessionId, String message) {}

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> chat(@RequestBody ChatRequest req) {
        // WebFlux 铁律：请求上下文从 Reactor Context 读，禁 ThreadLocal
        return Flux.deferContextual(ctx -> {
            AuthContext auth = ctx.get(AuthContextFilter.AUTH_CONTEXT_KEY);
            return chatService.chat(auth, req.sessionId(), req.message());
        });
    }
}
```

**✅ 立即验证**：

```bash
TOKEN=$(curl -s -X POST "http://localhost:8081/demo07/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"email":"admin@acme.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

curl -s -N -X POST "http://localhost:8081/demo07/chat" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","message":"用一句话介绍你自己"}'
# 预期输出（SSE 流，delta 内容因模型而异）：
# data:{"delta":"我是"}
# data:{"delta":"客户支持"}
# data:{"delta":"助手。"}

# 二轮记忆：同租户同 sessionId 追问
curl -s -N -X POST "http://localhost:8081/demo07/chat" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","message":"记住数字 42"}' > /dev/null
curl -s -N -X POST "http://localhost:8081/demo07/chat" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","message":"我刚才让你记住的数字是多少？"}' | grep -c 42
# 预期输出：1（第一轮被记住了）
```

失败排查：404 → Controller 没被扫到；401 → `$TOKEN` 为空（先登录）或过期（1 小时）；答不出 42 → `MessageChatMemoryAdvisor` 没挂（只传 param 不挂 advisor 记忆不生效）。

**隔离性补测（本篇最重要的伏笔验证）**：注册第二家租户、同 sessionId 问同样的问题——

```bash
curl -s -X POST "http://localhost:8081/demo07/auth/register" \
  -H "Content-Type: application/json" \
  -d '{"companyName":"Globex","adminEmail":"admin@globex.io","password":"s3cret-Pass"}' > /dev/null

TOKEN2=$(curl -s -X POST "http://localhost:8081/demo07/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"email":"admin@globex.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

curl -s -N -X POST "http://localhost:8081/demo07/chat" \
  -H "Authorization: Bearer $TOKEN2" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","message":"我刚才让你记住的数字是多少？"}' | grep -c 42
# 预期输出：0（Globex 租户的 s1 与 Acme 租户的 s1 是两个会话——租户前缀生效）
```

失败排查：Globex 也答出 42 → 会话键没拼 `auth.tenantId() + ":"`（两个租户共用了同一个记忆键）。


### 步骤 6：验收收口（冒烟 + 人工核对清单）

**为什么**：此刻全链路（过滤器 → 上下文 → 对话 → 记忆隔离）已成型，但没有任何东西**阻止**下一个改动把它弄脏。学习态不引入 ArchUnit/单测（那不属于接口验证），改用**一项接口可观察的冒烟** + **一份人工核对清单**。

① **启动即全量冒烟**：重启应用（内存存储清空），按序执行——任何一环断裂（Bean 缺失/过滤器拦截/前缀丢失）都会在对应行暴露：

```bash
# 1. 注册两家租户
curl -s -o /dev/null -w "register1=%{http_code} " -X POST "http://localhost:8081/demo07/auth/register" \
  -H "Content-Type: application/json" -d '{"companyName":"Acme","adminEmail":"a@acme.io","password":"s3cret-Pass"}'
curl -s -o /dev/null -w "register2=%{http_code} " -X POST "http://localhost:8081/demo07/auth/register" \
  -H "Content-Type: application/json" -d '{"companyName":"Globex","adminEmail":"a@globex.io","password":"s3cret-Pass"}'
# 2. 租户清单（存储出口）
curl -s http://localhost:8081/demo07/auth/tenants | grep -o "FREE" | wc -l
# 3. 双租户登录 + 各自对话 + 记忆隔离
T1=$(curl -s -X POST "http://localhost:8081/demo07/auth/login" -H "Content-Type: application/json" -d '{"email":"a@acme.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')
T2=$(curl -s -X POST "http://localhost:8081/demo07/auth/login" -H "Content-Type: application/json" -d '{"email":"a@globex.io","password":"s3cret-Pass"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')
curl -s -o /dev/null -w "chat1=%{http_code} " -X POST "http://localhost:8081/demo07/chat" \
  -H "Authorization: Bearer $T1" -H "Content-Type: application/json" -d '{"sessionId":"s","message":"hi"}'
curl -s -o /dev/null -w "chat2=%{http_code} " -X POST "http://localhost:8081/demo07/chat" \
  -H "Authorization: Bearer $T2" -H "Content-Type: application/json" -d '{"sessionId":"s","message":"hi"}'
curl -s -o /dev/null -w "noauth=%{http_code}\n" -X POST "http://localhost:8081/demo07/chat" \
  -H "Content-Type: application/json" -d '{"sessionId":"s","message":"hi"}'
echo; echo "预期：register1=200 register2=200 / tenants grep FREE 计数=2 / chat1=200 chat2=200 noauth=401"
```

② **人工核对清单**（验收前过一遍，违反任意一条即回改）：

- [ ] pom.xml 无 R2DBC/PostgreSQL/Flyway/Redis/spring-boot-starter-test 依赖（学习态口径，git 可证）
- [ ] 所有 `@RestController` 类名以 `Controller` 结尾；所有端点带 `/demo07` 前缀
- [ ] 全链路上下文只经 Reactor Context（代码中零 `ThreadLocal`）
- [ ] 代码零手写 JSON 字符串（请求/响应载荷全 record + Spring 自动序列化；curl 里的 JSON 字面量不算）
- [ ] 无 JUnit/Mockito 测试目录与 `mvn test` 验证步骤（验证只走 curl/日志/actuator 三出口）

**✅ 立即验证**：上面的冒烟命令即本步验证（全绿 = 认证边界、对话链路、租户前缀在运行期全部成立）。

失败排查：`chat*=500` 且日志有 `NoSuchBeanDefinitionException` → 某注入无实现 Bean（回查步骤 5 的 `ChatConfig`）；`noauth` 非 401 → 过滤器白名单抄宽了（`/demo07/` 整个前缀被放行是典型错误）。

## 5. 生产态升级：内存 Map → PostgreSQL schema 隔离（蓝图，v2 篇落地）

> 本节**学习态不执行**——只给替换蓝图。v2 篇按此把 `TenantStore` 替换为仓库层，并叠加 schema-per-tenant + 事务级 RLS。所有新依赖届时以「pom.xml 追加依赖」块引入。

**需在 pom.xml 中添加依赖**（v2 才加）：

```xml
<!-- 数据访问（v2 生产态：R2DBC + PostgreSQL + Flyway） -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-r2dbc</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>r2dbc-postgresql</artifactId>
</dependency>
<dependency>
    <groupId>org.flywaydb</groupId>
    <artifactId>flyway-core</artifactId>
</dependency>
<dependency>
    <groupId>org.flywaydb</groupId>
    <artifactId>flyway-database-postgresql</artifactId>
</dependency>
```

**`application-demo07.yaml` 追加的配置块**（v2 才加）：

```yaml
spring:
  r2dbc:
    url: r2dbc:postgresql://${DB_HOST:localhost}:5432/saas
    username: ${DB_USER:saas}
    password: ${DB_PASSWORD:change-me}
  flyway:
    enabled: true
```

**`db/migrations/V1__init.sql`**（与 §1.2 领域模型一一对应；v2 把业务表迁入每租户 schema + 事务级 RLS）：

```sql
-- v1：单租户，全部表在 public schema
CREATE EXTENSION IF NOT EXISTS pgcrypto;   -- gen_random_uuid()

CREATE TABLE tenant (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name        TEXT NOT NULL,
    plan        TEXT NOT NULL DEFAULT 'FREE',
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE saas_user (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     UUID NOT NULL REFERENCES tenant(id),
    email         TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (email)
);

CREATE TABLE conversation (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  UUID NOT NULL REFERENCES tenant(id),
    user_id    UUID NOT NULL REFERENCES saas_user(id),
    session_id TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

**替换映射**（学习态类 → 生产态归宿）：

| 学习态（本篇） | 生产态（v2 篇） |
|----------------|-----------------|
| `TenantStore`（ConcurrentHashMap） | `TenantRepository` / `UserRepository`（R2DBC `DatabaseClient`，SQL 经 Flyway 迁移建表） |
| record `TenantAccount`/`UserAccount` | 同名 record 保留——字段即表列，业务代码零改动 |
| 会话键 `tenantId:sessionId`（ChatMemory 内存键） | 会话持久化到 `conversation` 表 + 租户 schema，RLS 兜底"漏写 where 也安全" |
| `AuthContextFilter` 验签后直接放行 | 同位置追加 `set_config` 租户绑定（RLS 的"事务级"就发生在这） |

## 6. 验收标准（v1 收口）

| # | 验收项 | 标准 |
|---|--------|------|
| 1 | 注册登录 | 注册 200 返回 tenantId + userId；重复 email 409；登录 200 返回 JWT（1 小时过期，载荷含 tenant_id/plan/email）；错误密码 401（步骤 2/3 验证） |
| 2 | 对话与记忆 | SSE 流式（多段 `data:` 增量到达，非一次性）；同租户同 sessionId 二轮追问记得（步骤 5 验证） |
| 3 | 伏笔就位 | 换租户同 sessionId 记忆互不可见（`grep -c` 为 0，行为级隔离预演）；上下文全链路 Reactor Context 无 ThreadLocal（步骤 4/5 验证） |
| 4 | 无过度设计 | 无 R2DBC/PG/Flyway/Redis 依赖；无配额/计费/灰度代码；无 JUnit 测试目录（冒烟 + 清单，步骤 6） |

## 7. ADR 决策

| # | 决策 | 理由 |
|---|------|------|
| ADR-231 | v1 允许"正确架构缺席"，但埋两个接缝 | ① 一切实体带 `tenantId` 字段 + 会话键带租户前缀（v2 隔离的伏笔，行为级已可验证）② 请求上下文收敛到 `AuthContext`（v2 在过滤器追加租户绑定，业务零改动） |
| ADR-232 | 上下文走 Reactor Context 而非 ThreadLocal | WebFlux 铁律——ThreadLocal 在响应式线程切换下必然串号 |

## 8. v1 的痛点（演进的真实驱动力）

跑通之后真实痛点浮现：

1. **隔离只是伏笔不是边界**：`tenantId` 躺在 record 里、会话键前缀只挡住了"记忆"，第二家客户签约后，任何漏写租户条件的数据访问都是越权读写——SaaS 的信任前提是"租户互为不可信方"，隔离必须是**硬边界**而不是"代码自觉"
2. **存储重启即失**：内存 Map 扛不住真实客户——注册数据、对话记忆都要持久化与审计留存
3. **plan 是死字符串**：FREE 写死在注册逻辑里，v3 的配额、v4 的模型路由都无处着力的
4. **无任何用量计量**：SaaS 的计费是营收，此刻连"谁用了多少 token"都答不上

→ 第 1 条最致命（信任问题），它指向**租户数据硬隔离**。[02-多租户数据隔离.md](02-多租户数据隔离.md)
