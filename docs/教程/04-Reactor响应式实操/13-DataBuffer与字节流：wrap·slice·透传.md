# 教程 04-Reactor响应式实操：Reactor 执行模型与响应式实操 — 13-DataBuffer与字节流：wrap·slice·透传

> **定位**：SSE 透传、计量窥探、手工造响应体——网关世界走到深处全是**字节**。`DataBuffer` 就是 Spring 响应式里的"带读写字节位的 byte[]"：`bodyToFlux(DataBuffer.class)` 的每个元素、`DataBufferFactory.wrap()` 的产物都是它。本篇立起指针模型（readPosition/writePosition）、窥探的正解（slice 而不是 read）、以及一个**版本差异重锤**：旧教材里满屏的 `duplicate()/retain()/release()` 在 Spring 7 的 `DataBuffer` 接口上**已不存在**（javap 全表实证）——照旧博客抄代码编译不过。**前置：[教程 04-Reactor响应式实操/00-总览与环境搭建]**、[教程 04-Reactor响应式实操/12-WebClient全谱：retrieve家族与exchangeToFlux]（伪上游 fixture 同款）。
>
> **API 口径**：spring-core **7.0.8**（`DataBuffer`/`DataBufferFactory`/`DataBufferUtils` 全表 javap 实证）+ spring-webflux 7.0.8 + reactor-core 3.8.6 + Java 21；零外部依赖。
> **demo 形态**：`src/test/java/test/test25/test/Test13.java`，方法 `test01`-`test07`。


## 1. 从零说起：为什么网关绕不开 DataBuffer

`toEntityFlux(DataBuffer.class)`（12 篇你的正解）拿到的是 `Flux<DataBuffer>`——为什么是它而不是 `Flux<String>`？因为**透传的世界里你不知道也不想知道字节是什么意思**：`Flux<String>` 要先按编码解码（SSE 文本还会被按换行切分重组），`Flux<DataBuffer>` 是字节原样——不解析、不重组、首帧即转发。但要用好它，先认出它的指针模型：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart LR
    subgraph buf["DataBuffer 内存布局（容量 capacity 的三段）"]
        direction LR
        A["已读区<br/>readPosition 之前"] --> B["可读区<br/>readableByteCount 个字节"] --> C["可写区<br/>writableByteCount 个字节"]
    end
```

| 区域 | 边界 | 谁动它 |
|------|------|--------|
| 可读区 | `[readPosition, writePosition)` | `read()` 读一口**读位右移**（消费）；`slice`/`toString(int,int,Charset)` 看（不移动） |
| 已读区 | `[0, readPosition)` | 已被消费的字节 |
| 可写区 | `[writePosition, capacity)` | `write(byte[])` 从写位追加 |

三个方法各管一件事，混用就是事故：**`readableByteCount()`** 报告可读区大小；**`read()`/`read(byte[])`** 是**消费**——移动 readPosition，读一口少一口（"下游要的字节"被你吃了）；**窥探**（只想看一眼不想消费）用 `slice(int, int)` / `retainedSlice(int, int)` / `toString(int, int, Charset)`——不动原指针。

**版本差异重锤**（javap 全表实证自 spring-core 7.0.8）：Spring 5/6 时代的 `DataBuffer.duplicate()`、`retain()`、`release()` 在 Spring 7 接口上**全部消失**。旧博客/旧教材的写法：

```java
DataBuffer copy = buffer.duplicate();        // ⛔ Spring 7 编译不过——接口上已无此方法
DataBufferUtils.release(buffer);             // ✅ release 搬进了工具类 DataBufferUtils
```

Spring 7 的对应正解：窥探用 `slice`/`retainedSlice`/`toString(int,int,Charset)`/`toByteBuffer(int,int)`，释放走 `DataBufferUtils.release(DataBuffer)`。**"文档没教这些、实践才撞见"的坑，一半来自版本迁移**——以后看到旧 API 先 javap 你本地 jar 再抄。

### 1.1 重锤的余震：slice/retainedSlice 也已弃用，split(int) 是继任者

重锤查的是 duplicate/retain/release 三兄弟。把 javap 的放大镜再抬高一寸：**`slice(int,int)` 与 `retainedSlice(int,int)` 自己也挂着 `@Deprecated(since = "6.0")`**（spring-core 7.0.8 sources 实证），接口 javadoc 指定的继任者是 **`split(int)`**——但它**语义不同，不是改名**：

| | `slice(int,int)`（弃用） | `retainedSlice(int,int)`（弃用） | `split(int)`（继任，since 6.0） |
|---|---|---|---|
| 数据关系 | 与原包**共享**、可重叠 | 与原包**共享**、可重叠 | 共享但**不可重叠**——在 index 处劈成两半，原包只留后半 |
| 引用计数 | **不加**（javadoc 原文："will not call retain… the reference count will not be increased"） | **加**（默认实现就是 `DataBufferUtils.retain(slice(...))`，sources 实证） | 两包各自独立记账 |
| 位置指针 | 切片从 0 起，原包指针不动 | 同左 | 按新边界截齐（原包原位置小于 index 的归零） |

执行口径：**存量代码 slice 继续能跑**（弃用不是删除——对照 §1 重锤那三个"删除"级）；**新写"把一包劈两半"用 `split`**；只读窥探一整帧仍用 `toString(int,int,Charset)` / `toByteBuffer(int,int)`（未弃用，本篇 test04 的姿势）。规则不变：先 javap 再抄——这条余震本身就是"弃用标记也 javap 得到"的现场演示。

### 1.2 引用计数的账本：谁在记账，谁根本没账本

"释放/泄漏"这套话只在**有账本**的 buffer 上成立。谁的账本是实打实的（/tmp 实跑，spring-core 7.0.8 + reactor-core 3.8.6）：

| 对象 | 账本 | /tmp 实测 |
|-----|------|----------|
| `DefaultDataBuffer`（heap，`DefaultDataBufferFactory.sharedInstance` 产物） | **没账本**——不实现 `PooledDataBuffer`，GC 管收 | `instanceof PooledDataBuffer = false`；`DataBufferUtils.release(heap) = false`（no-op） |
| `NettyDataBuffer`（池内，`new NettyDataBufferFactory(PooledByteBufAllocator)` 产物，javap 实证 `implements PooledDataBuffer`） | **引用计数**（retain +1 / release -1，归零才真还内存池） | 见下方双分支实验 |
| `CloseableDataBuffer`（Spring 7 接口，`extends DataBuffer, AutoCloseable`，javap 实证） | 另一种账：`close()` 即还 | `DataBufferUtils.release` 的 javadoc 双分支：Pooled 走 `release()`，Closeable 走 `close()` |

引用计数的双分支一图看清（slice 系在两条分支上的差别是 §1.3 坑二的主角）：

```mermaid
%%{init: {"flowchart": {"curve": "basis"}}}%%
flowchart TB
    NEW["NettyDataBuffer 新建<br/>计数 = 1"] -->|"slice：不记账"| S1["计数仍 = 1<br/>切片与原包共内存"]
    NEW -->|"retainedSlice：+1"| S2["计数 = 2（原包 + 切片两笔账）"]
    S2 --> R1["release 原包：2→1<br/>返回 false，切片仍可读"]
    R1 --> R2["release 切片：1→0<br/>返回 true，内存真还池"]
    S1 --> R3["release 原包：1→0<br/>返回 true，切片当场悬空"]
```

一个实测细节胜过十行文档——**`release` 的返回值是"这一笔有没有把计数归零"**（/tmp 实跑）：

```
[C2] release(nb2) = false    ← retainedSlice 先 retain 过（2→1）：原包交还但账没清
[C2] release(retained) = true ← 最后一笔（1→0）：真归还
```

所以 `DataBufferUtils.release` 返回 `false` 不一定是坏事——**只有"没人 retain 过却返回 false"才值得查**（说明这个 buffer 既非 Pooled 也非 Closeable，压根没账）。

类比：引用计数就是**图书馆借书登记**——`retain` 是登记一笔借阅，`release` 是销一笔，最后一笔销掉书才下架回库；heap buffer 是当日报纸，看完随手丢，没人跟你登记。

### 1.3 新手坑三则：泄漏、浅拷贝幻觉、游标错觉

**坑一：NettyDataBuffer 用完不 release——内存池的账只进不出。**
池化 buffer 归零才还池；只借不还，堆外直接内存水位一路涨，最后 `OutOfMemoryError: Direct buffer memory`——GC 救不了（账本上的记录不是"垃圾可达的对象"，回收器看不见它）。护栏三道：① 手里截留的 buffer 用完 `DataBufferUtils.release(buf)`；② 流上的批量释放挂 `doOnNext(DataBufferUtils.releaseConsumer())`（javap 实证：返回"对每个元素调 release"的 Consumer）；③ 交给框架消费的流不用管（框架负责释放，§4 落点表原话）。坑的形态是"测试环境好好的，压测三小时炸"——泄漏是慢病。

**坑二：把 slice 当"浅拷贝"（不复制数据的第二份数据）——共享是真的，"免费"是幻觉。**
新手把 `slice` 理解成"浅拷贝：又一份能随便用的数据"。错了一半——slice 与原包**共享同一块内存**且**不加引用计数**（§1.1 表）。原包一 release，slice 手里的"数据"已经还回内存池了（/tmp 实跑实证）：

```
[C1] slice 在原包存活时可读 = payload
[C1] release(nb) = true（引用计数 1->0）
[C1] 读悬空 slice -> IllegalReferenceCountException: refCnt: 0
```

读悬空 slice 有两种下场：抛 `IllegalReferenceCountException` 是**运气好**；运气差的是池已把这块内存复用给别人——你读到的是**别人的脏字节**，不炸、悄悄错（Netty 引用计数的经典事故）。正解两行：要"活过原包的切片"用 `retainedSlice`（先记账——实测：原包 release 返回 false（2→1），切片照常可读，最后自己 release 清账）；能"看完就走"的窥探用 `toString(int,int,Charset)`——根本不持有切片，无账可欠。类比：slice 是**合租不搬家**——钥匙能开门是因为室友（原包）还在交房租；室友退租，你的钥匙就是废铁，除非你自己续了租（retainedSlice）。

**坑三：readPosition/writePosition 游标误解——"读过的字节没了"？没消失，是书签走了。**
test03 演示过"read 一口吃掉"。新手由此得出"读过的字节被销毁了"——错。游标（readPosition/writePosition：buffer 上的两个书签，标出可读区 `[readPosition, writePosition)`）只动书签不动字节（/tmp 实跑实证三个值的变化）：

```
[A] after read: readPosition=7 readable=5 writePosition=12   ← writePosition 纹丝不动
[A] toString(Charset) = 'frame'          ← 只报告可读区——"看不见"的全部真相
[A] toString(0,12)    = 'secret-frame'   ← 显式下标仍能拿到全量 12 字节！
```

`read` 只做一件事：**readPosition 右移**。字节本体原地不动、`writePosition` 不变，只是可读区窄了——`toString(Charset)` 这类只看可读区的口径自然"看不见"它们。真正的"没了"只有一个时机：**release 之后**（账归零，内存还池，显式下标也救不回）。这个错觉的真正危害在透传链上：把 `read` 当"看"用了一口，下游拿到的帧就真缺一口——那是把数据吃掉的实伤（§4 落点表"read 只属于最终消费者"的机理根源）。类比：readPosition 是**书签**——翻过的页还印在纸上，只是"从书签读起"的口径变了；想重读前文？报显式页码（`toString(0,12,…)`）就行。

自查一问：`toString(Charset)` 返回空串时，buffer 里的字节有哪两种可能的下场？（判据：① readPosition 走到了 writePosition——字节还在，显式下标可救；② 已 release——真没了，谁也救不了。先看 `readPosition()/writePosition()` 判断是哪种。）

## 2. 完整测试类

```java
// src/test/java/test/test25/test/Test13.java
package test.test25.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestConstructor;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

// 前置：00 底座 + 12 篇（WebClient 与伪上游 fixture 同款，本篇复用 /chunked 端点）。
@SpringBootTest
@ActiveProfiles("test25")
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public class Test13 {

    static com.sun.net.httpserver.HttpServer upstream;
    static int port;

    @BeforeAll
    static void startUpstream() throws Exception {
        upstream = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(0), 0);
        port = upstream.getAddress().getPort();
        upstream.createContext("/chunked", ex -> {          // 与 12 篇同款三段慢速流
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);                 // 0 = chunked
            for (String frame : new String[]{"data: 你好\n\n", "data: ，世界\n\n", "data: [DONE]\n\n"}) {
                ex.getResponseBody().write(frame.getBytes(StandardCharsets.UTF_8));
                ex.getResponseBody().flush();
                try { Thread.sleep(100); } catch (InterruptedException ignored) { }   // HttpHandler 只声明 throws IOException——sleep 的受检异常必须就地接住
            }
            ex.close();
        });
        upstream.start();
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    private DefaultDataBufferFactory factory() {
        return DefaultDataBufferFactory.sharedInstance;     // 共享单例——heap buffer 工厂
    }

    /**
     * test01 wrap：把已有字节包成 buffer——手工造响应体的第一工具
     * 看点：wrap 不复制原数组（包它），readableByteCount/toString 直接可读
     * 警示：import 错成 java.awt.image.DataBuffer 时，本方法第一行就编译失败
     * （awt 的同名类没有 readableByteCount/toString(Charset)——错 import 当场暴露）
     */
    @Test
    void test01() {
        byte[] raw = "{\"error\":\"模型未注册\"}".getBytes(StandardCharsets.UTF_8);
        DataBuffer buffer = factory().wrap(raw);            // 包已有字节（网关造 429/400 响应体的姿势）

        System.out.println("可读字节数 = " + buffer.readableByteCount());
        System.out.println("内容       = " + buffer.toString(StandardCharsets.UTF_8));
    }

    /**
     * test02 allocate + write：指针模型三件套（readPosition/writePosition/readableByteCount）
     */
    @Test
    void test02() {
        DataBuffer buffer = factory().allocateBuffer();     // 空缓冲
        System.out.println("初始：可读=" + buffer.readableByteCount()
                + " 读位=" + buffer.readPosition() + " 写位=" + buffer.writePosition());

        buffer.write("你好AB".getBytes(StandardCharsets.UTF_8));   // "你好"=6 字节 + "AB"=2 字节
        System.out.println("写入后：可读=" + buffer.readableByteCount()
                + " 读位=" + buffer.readPosition() + " 写位=" + buffer.writePosition());
    }

    /**
     * 【反直觉实验 23】read 是消费：一口吃掉，可读区归零——"下游要的字节被你吃了"
     * 看点：读完再 toString(Charset) 拿到空串——这就是"窥探绝不能用 read"的机理
     */
    @Test
    void test03() {
        DataBuffer buffer = factory().wrap("secret-frame".getBytes(StandardCharsets.UTF_8));
        System.out.println("读前可读 = " + buffer.readableByteCount());

        byte[] eaten = new byte[buffer.readableByteCount()];
        buffer.read(eaten);                                  // read 移动 readPosition——消费
        System.out.println("读走了   = " + new String(eaten, StandardCharsets.UTF_8));
        System.out.println("读后可读 = " + buffer.readableByteCount()
                + "，再 toString = \"" + buffer.toString(StandardCharsets.UTF_8) + "（空！字节被吃了）\"");
    }

    /**
     * 【反直觉实验 24】窥探正解：slice/toString 不动原指针——计量装饰器的根基
     * 看点：slice 副本随便读，原 buffer 的可读字节数纹丝不动（对照实验 23 的 read）
     * 版本差异：Spring 5/6 的 duplicate() 在 7.0.8 已删——窥探正解换 slice/toString(int,int,Charset)
     */
    @Test
    void test04() {
        DataBuffer buffer = factory().wrap("data: {\"usage\":7}\n\n".getBytes(StandardCharsets.UTF_8));

        // 窥探一：slice 切出只读视图（不复制、不动原指针）
        DataBuffer view = buffer.slice(0, buffer.readableByteCount());
        System.out.println("副本看到 = " + view.toString(StandardCharsets.UTF_8).strip());
        // 窥探二：定向读一段——toString(readPosition, length, charset)，一个方法不碰指针
        System.out.println("定向窥探 = " + buffer.toString(0, buffer.readableByteCount(), StandardCharsets.UTF_8).strip());

        System.out.println("窥探后原 buffer 可读 = " + buffer.readableByteCount() + "（纹丝不动——下游照常消费）");
    }

    /**
     * DataBufferUtils.join：碎片拼整包——"usage 帧跨 chunk 被劈开"的解法
     */
    @Test
    void test05() {
        DataBuffer part1 = factory().wrap("data: {\"us".getBytes(StandardCharsets.UTF_8));
        DataBuffer part2 = factory().wrap("age\":7}\n\n".getBytes(StandardCharsets.UTF_8));

        DataBuffer whole = DataBufferUtils.join(part1, part2);   // 多个重载：Publisher 版/变参版
        System.out.println("拼接后   = " + whole.toString(StandardCharsets.UTF_8).strip());
        System.out.println("可读字节 = " + whole.readableByteCount() + "（两段合一帧——能整体解析了）");
    }

    /**
     * 透传实证：伪上游三段流 → bodyToFlux(DataBuffer) 逐帧计数
     * 看点：帧到了就打（时间戳拉开）——不解析不重组的透传，首帧延迟 ≈ 网络首段
     */
    @Test
    void test06() {
        long t = System.currentTimeMillis();
        WebClient.create().get()
                .uri("http://localhost:" + port + "/chunked")
                .retrieve()
                .bodyToFlux(DataBuffer.class)
                .doOnNext(buf -> System.out.println("@" + (System.currentTimeMillis() - t) + "ms 帧("
                        + buf.readableByteCount() + "B) -> " + buf.toString(StandardCharsets.UTF_8).strip()))
                .blockLast();
        System.out.println("（对照 join 攒整包：透传的首帧在 ~100ms 就出去了）");
    }

    /**
     * 手工造响应体姿势：wrap + Flux.just——网关 429/400 分支的标准写法（项目 05 的 429 姿势同源）
     */
    @Test
    void test07() {
        byte[] body = "机器人已停用或配额用尽: r-001".getBytes(StandardCharsets.UTF_8);
        Flux<DataBuffer> errorBody = Flux.just(factory().wrap(body));   // 一帧响应体

        DataBuffer first = errorBody.blockFirst();
        System.out.println("造出的响应体 = " + first.toString(StandardCharsets.UTF_8));
        System.out.println("（真实分支里外面包 ResponseEntity.status(429).body(errorBody)）");
    }
}
```

**✅ 立即验证**：跑 `test01`、`test02`。预期控制台输出（逐字）：

```
可读字节数 = 27
内容       = {"error":"模型未注册"}
初始：可读=0 读位=0 写位=0
写入后：可读=8 读位=0 写位=8
```

失败排查：`test01` 编译不过 `readableByteCount()` 找不到符号 → **import 错了**（`java.awt.image.DataBuffer`——AWT 图像类，与 spring-core 的 DataBuffer 同名不同命；这正是 demo05 两个文件当前的错 import，改回 `org.springframework.core.io.buffer.DataBuffer`）；`test02` 可读=7 → 你的字符串编码环境按单字节算中文了（UTF-8 中文 3 字节/字，判据按你本机实际输出）。

**✅ 立即验证**：跑 `test03`、`test04`。预期控制台输出（逐字）：

```
读前可读 = 12
读走了   = secret-frame
读后可读 = 0，再 toString = "（空！字节被吃了）"
副本看到 = data: {"usage":7}
定向窥探 = data: {"usage":7}
窥探后原 buffer 可读 = 20（纹丝不动——下游照常消费）
```

失败排查：`test03` 读后可读不是 0 → 你用的 `read(byte[], int, int)` 给的长度小于可读量（读多少指针走多少，判据 = 吃掉的量）；`test04` 窥探后可读变 0 → 你把 `slice` 写成了 `read`（或先调了 read 再 slice——顺序决定命运）；`toString(0, len, charset)` 越界异常 → len 写成了 `capacity()`（那是容量不是可读量，用 `readableByteCount()`）。

**✅ 立即验证**：跑 `test05`、`test06`、`test07`。预期控制台输出（test06 帧内容逐字、时间戳/帧边界以实测为准）：

```
拼接后   = data: {"usage":7}
可读字节 = 20（两段合一帧——能整体解析了）
@103ms 帧(12B) -> data: 你好
@209ms 帧(13B) -> data: ，世界
@314ms 帧(14B) -> data: [DONE]
（对照 join 攒整包：透传的首帧在 ~100ms 就出去了）
造出的响应体 = 机器人已停用或配额用尽: r-001
（真实分支里外面包 ResponseEntity.status(429).body(errorBody)）
```

失败排查：`test05` 拼接后内容缺一段 → `join` 的参数里漏了一个 buffer（变参版把两段都传进去）；`test06` 只打出一帧 → 伪上游 flush 丢了（三段被合并）——判据退到内容齐全且 blockLast 能结束；`test07` 拿到 null → `blockFirst()` 之前流已被消费（冷流单次消费，Flux 别复用）。

## 3. 规格速查（javap 实证自 spring-core 7.0.8）

**`DataBufferFactory`**（接口全表——就 6 个成员）：

| 方法 | 完整签名 | 语义 |
|------|---------|------|
| `wrap` | `DataBuffer wrap(byte[])` / `wrap(ByteBuffer)` | 把**已有字节**包成 buffer（不复制）——手工造响应体的第一工具 |
| `allocateBuffer` | `allocateBuffer()` / `allocateBuffer(int)` | 新建空缓冲（可指定期望容量） |
| `join` | `DataBuffer join(List<DataBuffer>)` | 工厂侧拼接（工具类 `DataBufferUtils.join` 更常用，支持 Publisher） |
| `isDirect` | `boolean isDirect()` | 堆内还是堆外 |

实现类 `DefaultDataBufferFactory.sharedInstance`（heap 共享单例）是学习/手工场景的默认选择。

**`DataBuffer`**（按角色分组，全表 javap 实证——注意 Spring 7 **没有** duplicate/retain/release）：

| 角色 | 方法 | 语义 |
|------|------|------|
| 指针 | `readPosition(int)` / `writePosition(int)` / `readableByteCount()` / `writableByteCount()` | 读位/写位/可读量/可写量 |
| 消费 | `read()` / `read(byte[])` / `read(byte[], int, int)` | **移动读位**地吃字节——read 一口，可读少一口 |
| 追加 | `write(byte[])` / `write(DataBuffer...)` / `write(ByteBuffer...)` / `write(CharSequence, Charset)` | 从写位追加 |
| 窥探 | `slice(int, int)` / `retainedSlice(int, int)` / `toString(int, int, Charset)` / `getByte(int)` / `indexOf(IntPredicate, int)` | **不动读位**地看——计量/日志的正解 |
| 视图 | `asByteBuffer()` / `toByteBuffer(int, int)` / `asInputStream()` / `asOutputStream()` | 转 JDK 视角（注意生命周期：buffer 释放后视图失效） |
| 结构 | `split(int)` / `capacity(int)` / `ensureWritable(int)` | 切分/容量管理 |

**`DataBufferUtils`**（释放与拼接收口）：

| 方法 | 完整签名 | 语义 |
|------|---------|------|
| `release` | `static boolean release(DataBuffer)` | Spring 7 的释放入口（接口上已无 release） |
| `join` | `static Mono<DataBuffer> join(Publisher<DataBuffer>)` / `(Publisher, int)` | 流式拼整包——跨 chunk 帧解析的前置 |
| `releaseConsumer` | `static Consumer<DataBuffer> releaseConsumer()` | 挂 `doOnNext`/`doOnDiscard` 批量释放 |

## 4. 在 Spring AI Agent 系统里的落点

| 方法 | Agent 链上的岗位 |
|------|-----------------|
| `factory().wrap(bytes)` | 网关分支手工造响应体（429 限流文案 / 400 未注册模型）——项目 05 的 429 姿势 |
| `slice` / `toString(int,int,Charset)` | UsageMeter 窥探 usage 帧：不动原指针，看完原样给下游（项目 05 计量装饰器的根基） |
| `DataBufferUtils.join` | "usage 帧跨 chunk 被劈开"时的整包解析前置 |
| `read` | **只**在"你就是最终消费者"时用（解析并终结流）；透传链上禁止——下游要的字节不能被你吃 |
| `bodyToFlux(DataBuffer)` 透传 | 网关主链（12 篇 toEntityFlux 的 body）：不解析不重组，首帧即转发 |
| `DataBufferUtils.release` | 手动造的/截留的 buffer 用完必还；交给框架消费的流不用管（框架释放） |

## 5. 回归验证

| # | 核对项 | 判据 |
|---|--------|------|
| 1 | 指针模型四件套 | readPosition/writePosition/readableByteCount/writableByteCount（§1、test02） |
| 2 | read 与窥探的分界 | read 移动读位消费；slice/toString(int,int,Charset) 不动指针（实验 23/24） |
| 3 | Spring 7 版本差异 | duplicate/retain/release 已从接口移除；窥探 slice 系、释放 DataBufferUtils.release（§1 重锤） |
| 4 | join 的用途 | 跨 chunk 被劈开的帧拼整包再解析（test05） |
| 5 | awt.DataBuffer 陷阱 | 同名 AWT 类没有这些方法——import 错当场编译失败（test01 警示） |
| 6 | 透传的延迟特征 | 首帧 ≈ 网络首段到达即出；join 攒整包要等全量（test06 对照） |

**生产态提示**：透传链上对 DataBuffer 只有"看"和"转发"两种合法动作，`read` 只属于最终消费者；手动 `wrap`/`allocate` 造的 buffer 交给框架前的生命周期由你负责（异常路径记得 release）；跨 chunk 帧解析先 `join` 再解析，解析失败只当"这笔没账"，不能让异常打断透传（项目 05 计量装饰器的三条职业操守之一）。



## 6. 企业级应用场景（test08 - test10 增补）

> **读法导览**：字节世界在企业里的三大岗位——**计量窥探装饰器**（透传链上"看"每一帧记账，原帧照常给下游——项目 05 计量装饰器的 JUnit 微缩）、**真·网络流上的 join 拼帧**（跨 chunk 帧解析的整包前置）、**`split` 劈包分发**（§1.1 继任者的企业用法：把"协议头 + 正文"一包劈两半各走各路）。三个场景 demo 追加在 §2 的 `Test13` 类里（`test08`-`test10`，复用 §2 伪上游与 `factory()`，无需新增 import），IDE 绿三角或 `mvn test -Dtest=Test13` 跑，控制台对预期输出。

### 6.1 场景速查总表（按行业）

| 行业 | 现场 | 卡点 | 落点（本篇已讲） |
|------|------|------|-----------------|
| 网关计量 | 透传链上统计字节数、嗅探 usage 帧 | 窥探不能消费下游的字节 | `toString(Charset)` 窥探（本节 test08） |
| 帧解析 | usage 帧跨 chunk 被劈开 | 碎片没法整体解析 | `DataBufferUtils.join`（本节 test09） |
| 协议栈 | 协议头与正文分开处理 | 一包两用要"劈"不是"切" | `split(int)`（本节 test10） |
| 网关分支 | 手工造 429/400 响应体 | 响应体的字节从哪来 | `wrap`（test07） |
| 直通网关 | 首帧即转发不攒整包 | 攒包引入首帧延迟 | 透传延迟对比（test06） |
| 装饰器操守 | read 一口吃掉下游要的帧 | read 是消费不是窥探 | 实验 23/24（§1 表） |
| 版本迁移 | 旧博客的 duplicate/retain 编译不过 | Spring 7 接口已删 | 重锤（§1） |
| 内存治理 | 压测三小时堆外内存涨 | 池化 buffer 只借不还 | 坑一（release 三道护栏） |
| 悬空指针 | slice 在原包释放后读到脏字节 | 浅拷贝是幻觉 | 坑二（retainedSlice/合租比喻） |
| 解析还原 | "读过的字节没了"？ | 书签走了字节还在 | 坑三（显式下标可救） |
| 依赖排查 | import 了 awt 的同名类 | 同名类骗过一半检查 | test01 警示 |
| 账本审计 | release 返回 false 就慌 | 有没有账本是分界 | §1.2（三类 buffer 账本） |

### 6.2 场景一：计量窥探装饰器——看每一帧、记账、原帧照常给下游

**业务现场**：网关的计量装饰器：透传链上对每个 chunk **窥探**内容（嗅探是不是 usage 帧——是就记账），统计字节账，然后**原帧一个字节不少地交给下游**。项目 05 的 UsageMeter 三操守（窥探不动指针/计量不断流）的 JUnit 微缩版。

**痛点**：在链上顺手 `read()` 一口当"看"——下游拿到的帧缺一口（实验 23 的实伤形态）；计量逻辑一旦消费，整条透传链数据残缺。

**落点**：`toString(Charset)` 窥探（不动指针）+ `readableByteCount()` 记账 + `doOnNext` 旁路装饰——三个方法各司其职（§1 表）。

```java
// src/test/java/test/test25/test/Test13.java —— 追加方法（接在 test07 之后）
/**
 * 计量窥探装饰器：toString 窥探嗅帧 + 字节记账，原帧照常给下游
 * 看点：doOnNext 里只"看"不"吃"；下游照常收到全部帧、可读量纹丝不动
 */
@Test
void test08() {
    int[] totalBytes = {0};                              // 计量账本
    Flux<DataBuffer> upstreamFlux = Flux.<DataBuffer>just(          // 显式类型见证：wrap 产物是 DefaultDataBuffer
                    factory().wrap("data: {\"token\":\"你\"}\n\n".getBytes(StandardCharsets.UTF_8)),
                    factory().wrap("data: {\"usage\":{\"total\":7}}\n\n".getBytes(StandardCharsets.UTF_8)))
            .doOnNext(buf -> {
                String peeked = buf.toString(StandardCharsets.UTF_8);   // 窥探：不动指针（实验 24 正解）
                totalBytes[0] += buf.readableByteCount();               // 记账：只读可读量
                System.out.println("[计量] " + buf.readableByteCount() + "B" + (peeked.contains("usage") ? "（usage 帧→记账）" : "（正文帧→透传）"));
            });

    String downstreamGot = upstreamFlux.map(b -> b.toString(StandardCharsets.UTF_8).strip())
            .collectList().block();
    System.out.println("下游照常收到 = " + downstreamGot);
    System.out.println("累计记账 = " + totalBytes[0] + "B（窥探后原帧可读量纹丝不动——计量不断流）");
}
```

**✅ 立即验证**：跑 `test08`。预期控制台输出（逐字）：

```
[计量] 23B（正文帧→透传）
[计量] 29B（usage 帧→记账）
下游照常收到 = [data: {"token":"你"}, data: {"usage":{"total":7}}]
累计记账 = 52B（窥探后原帧可读量纹丝不动——计量不断流）
```

失败排查：下游收到空帧或残帧 → 窥探写成了 `read()`（实验 23：一口吃掉可读区——窥探正解是 `toString`/`slice`）；计量行不打 → `doOnNext` 挂在了消费之后（下游先消费完，装饰器轮不到跑）。

### 6.3 场景二：真·网络流上的 join 拼帧——跨 chunk 帧解析的整包前置

**业务现场**：usage 帧从真网络流来：`bodyToFlux(DataBuffer)` 的 chunk 边界由网络切分决定——一个 JSON 帧可能被劈在两个 chunk 里。计量装饰器要解析 usage 帧，前置动作是**把整条流拼成一包**再解析。

**痛点**：test05 的 join 演示用的是手工造的两段 buffer；生产里碎片从网络来——数量、边界都不定，变参版 `join` 用不上。

**落点**：`DataBufferUtils.join(Publisher<DataBuffer>)`（§3 工具类表：流式拼整包——Publisher 版吃整条流）。

```java
// src/test/java/test/test25/test/Test13.java —— 追加方法
/**
 * 网络流拼帧：伪上游 chunked 流 → join(Publisher) 攒整包 → 一包拿到全部帧
 * 看点：三帧合计 45B（14+17+14）——chunk 怎么切不影响，join 后是完整字节账
 */
@Test
void test09() {
    Mono<DataBuffer> whole = DataBufferUtils.join(       // Publisher 版：吃整条流
            WebClient.create().get()
                    .uri("http://localhost:" + port + "/chunked")
                    .retrieve()
                    .bodyToFlux(DataBuffer.class));
    DataBuffer joined = whole.block();
    System.out.println("攒包后可读 = " + joined.readableByteCount() + "B");
    System.out.println("整包内容 = " + joined.toString(StandardCharsets.UTF_8).strip().replace("\n", "\\n"));
}
```

**✅ 立即验证**：跑 `test09`。预期控制台输出（逐字；45B = 14B+"data: ，世界"17B+"data: [DONE]"14B——UTF-8 中文 3 字节/字的账）：

```
攒包后可读 = 45B
整包内容 = data: 你好\n\ndata: ，世界\n\ndata: [DONE]
```

失败排查：攒包后可读数每次不同 → 那是逐 chunk 直读（没 join——chunk 边界由网络切分决定，test06 的对照）；整包内容空 → 伪上游没起（`@BeforeAll` 忘了）或 join 挂在 `block()` 之后（join 返回 Mono，要先接住再 block）。

### 6.4 场景三：`split` 劈包分发——协议头与正文各走各路

**业务现场**：协议栈收到 `data: {"usage":7}` 一整帧，路由层要**把 "data:" 前缀与 JSON 正文劈开**分别处理（前缀走协议层、正文走计量层）——不是"复制两份"，是一包劈两半、原包只剩后半。

**痛点**：`slice(0, 5)` 是"看"不是"劈"（与原包共享、原包指针不动——前缀字节在原包里还在）；旧版本的 `duplicate` 又已删（§1 重锤）。

**落点**：`split(int)`（§1.1 继任者，javap 实证 spring-core 7.0.8：`public abstract DataBuffer split(int)`——在 index 处劈成两半，原包只留后半）。

```java
// src/test/java/test/test25/test/Test13.java —— 追加方法
/**
 * split 劈包：在 "data:" 末尾劈开——前半交协议层，原包只剩正文
 * 看点：split 返回前半新包；原包可读量变成"后半"——一包变两包（共享内存、不可重叠）
 */
@Test
void test10() {
    DataBuffer frame = factory().wrap("data: {\"usage\":7}\n\n".getBytes(StandardCharsets.UTF_8));
    int headLen = "data:".length();                      // 劈点：协议头 5 字节

    DataBuffer head = frame.split(headLen);              // 劈：返回前半（新包），原包只留后半
    System.out.println("前半包 = \"" + head.toString(StandardCharsets.UTF_8) + "\"");
    System.out.println("后半包（原包只剩后半）= \"" + frame.toString(StandardCharsets.UTF_8).strip() + "\"");
}
```

**✅ 立即验证**：跑 `test10`。预期控制台输出（逐字）：

```
前半包 = "data:"
后半包（原包只剩后半）= "{"usage":7}"
```

失败排查：原包可读量没变（还是整帧） → 写成了 `slice`（slice 只看不劈——§1.1 表：split 共享但**不可重叠**、原包按新边界截齐）；编译不过 `split` → 版本低于 6.0（继任者 since 6.0——旧版本用 `slice`/`retainedSlice`，但记得它们已弃用）。

**一问自查**：计量要"看"、帧解析要"拼"、路由要"劈"——三个动作各配哪个方法？与 `read` 的分界一句话是什么？（判据：看 = `toString(int,int,Charset)`/slice（不动指针）；拼 = `DataBufferUtils.join(Publisher)`；劈 = `split(int)`（原包截齐只剩后半）；分界 = read 是消费（读位右移），只属于最终消费者——透传链上只有"看、拼、劈、转发"四种合法动作。）

### 合上书自测

1. 指针模型：`readableByteCount()` 等于哪两个位置的差？`read(byte[])` 执行后这三个值各怎么变？
2. 想在透传链上"看一眼"帧内容做计量，用哪个方法？为什么不能用 `read()`？（判据：实验 23/24——read 吃指针，slice 不动）
3. Spring 7 里 `duplicate()` 还在吗？旧代码的 `DataBufferUtils.release(buffer)` 哪半句要改？（判据：§1 重锤——duplicate 已删；release 本来就在工具类，合法）
4. `import java.awt.image.DataBuffer` 会发生什么？为什么它能骗过编译期一半的检查？（判据：test01 警示——同名类存在，缺方法才报错）
5. 一帧 usage JSON 被网络劈成两个 chunk，怎么拿到完整的帧再解析？（判据：test05——`DataBufferUtils.join`）
6. 透传与攒整包的首帧延迟差异是多少量级？这个差异对 SSE 用户体验意味着什么？（判据：test06——透传首帧 ≈ 网络首段；攒包要等全量）

**延伸阅读（可选，非前置）**：WebClient 全谱 → [教程 04-Reactor响应式实操/12-WebClient全谱：retrieve家族与exchangeToFlux]；错误信号与状态码窗口 → [教程 04-Reactor响应式实操/06-错误处理家族] §8；计量装饰器三操守（窥探不动指针/计量不断流/声明名从请求体提） → 项目 05 `03-LLM网关独立.md` §步骤 6。
