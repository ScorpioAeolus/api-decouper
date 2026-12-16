# api-decouper

在 Spring Boot 应用内可靠调用外部 API。业务订单与任务同库提交，事务结束后再访问渠道。宿主通过 infeed-spi 定义调用、核实和结果应用逻辑，组件负责调度、抢占、记录结果和失败恢复。

[接入步骤](#业务项目接入步骤) · [架构](#整体架构) · [执行流程](#任务执行流程) · [游戏充值](#游戏充值案例) · [监控](#监控和告警) · [验收](#业务接入验收) · [运行测试](#验证)

## 如何选择执行模式

| 业务需要 | 事务内提交 | 提交后的首次执行 | 调用方拿到什么 |
| --- | --- | --- | --- |
| 后台完成通知、查单等操作 | `submit` | 可选 MQ 唤醒或数据库扫描 | 任务 ID |
| 本次请求要拿到收银台链接 | `submitSync` | 持有首轮票据的宿主调用 `executeSync` | 已应用的结果、当前状态或等待异常 |

**第一次接入**建议先用单数据源、默认扫描和一个 Handler 跑通任务。已有 MQ 的项目再接入宿主发送器和消费者。需要实时结果的项目请先阅读[同步调用约束](#52-同步获取渠道结果)。

**验证范围**包括 MySQL、进程内消息模拟和本地 HTTP 收银台。真实 Broker、渠道签名、生产负载、跨进程故障和滚动升级仍需在宿主环境验收。请勿直接用示例处理真实资金。

## 整体架构

```mermaid
flowchart TD
    Request["宿主业务请求"] --> Tx["本地事务 A：业务记录 + local_task"]
    Tx -->|提交后| Mode{"执行模式"}
    Mode -->|异步 READY| Queue["有界队列 → 宿主 MQ"]
    Mode -->|同步 SYNC_PENDING| Ticket["首张票据调用 executeSync"]
    Queue --> Consumer["宿主消费者"]
    Scan["多实例扫描，默认间隔 5 秒"] -->|到期任务与故障恢复| Engine
    Consumer --> Engine["共享执行器：容量检查、CAS、令牌和租约"]
    Ticket --> Engine
    Engine --> SPI["按业务类型和版本选择 TaskHandler"]
    SPI --> Remote["事务外 execute 或 recover"]
    Remote -->|明确结果| Result["先持久化 RESULT_READY"]
    Remote -->|结果未知| Unknown["UNKNOWN 等待核实"]
    Unknown --> Scan
    Result --> Local["本地事务 B：applyResult + DONE"]
    Local -->|应用失败| Result
    Local -->|提交成功| Read["同步读取结果或异步完成"]
    Engine -.-> Events["任务事件与运行指标"]
    Events -.-> Alerts["告警规则 → 宿主 TaskAlertSink"]
```

扫描器不会替同步请求首次发起支付。未领取的同步任务到期后进入 EXPIRED。已经发出的调用即使等待超时仍可能完成，后续需要按原操作键核实。

| 层次 | 责任 |
| --- | --- |
| 宿主业务 | 输入快照、业务幂等、渠道协议、结果核实、安全重试决定、状态更新 |
| 通用组件 | 同事务任务提交、双通道驱动、SPI 路由、CAS、租约、结果持久化、补偿及告警 |
| 基础设施 | MySQL 持久化与事务；可选 MQ 提供低延迟唤醒 |

提交后发布 MQ 与数据库提交不是一个分布式原子事务。消息发送失败或进程在提交后退出时，已提交任务仍由扫描驱动。外部调用也不与本地数据库构成原子事务，因此未知结果必须交给业务核实。

## 任务执行流程

```mermaid
flowchart TD
    Pending["SYNC_PENDING"] -->|票据有效并抢占成功| Execute["EXECUTING"]
    Pending -->|未领取且过期| Expired["EXPIRED"]
    Ready["READY 或到期的 RETRY_WAIT"] -->|CAS| Execute
    Execute -->|成功或明确拒绝| Saved["RESULT_READY"]
    Execute -->|超时或未知| Unknown["UNKNOWN"]
    Unknown -->|到期后 CAS| Query["RECOVERING"]
    Query -->|已核实| Saved
    Query -->|稍后再查| Unknown
    Query -->|无法核实| Manual["MANUAL"]
    Execute -->|业务请求重试| Safe{"允许再次发起？"}
    Query -->|业务请求重试| Safe
    Safe -->|异步且业务确认安全| Ready
    Safe -->|同步任务| Manual
    Saved -->|CAS| Apply["APPLYING"]
    Apply -->|本地回滚后退避| Saved
    Apply -->|业务与任务一起提交| Done["DONE"]
```

| 故障位置 | 恢复行为 | 宿主需要做什么 |
| --- | --- | --- |
| 本地创建事务回滚 | 业务记录和任务一起回滚，无唤醒 | 用原业务键重试 |
| 异步发送失败或队列满 | 到期任务仍可被扫描 | 保持扫描运行并监控积压 |
| 请求可能已到达渠道 | 进入 UNKNOWN，调用 recover | 查单或转人工，不按超时推断失败 |
| 已存渠道结果，本地更新失败 | 只补 applyResult | 保持本地更新幂等 |
| 已完成，客户端没收到响应 | 同键同输入可读取原同步结果 | 验证归属、订单状态和链接有效期 |

详细规则见[状态及重试](#状态及重试)。CAS 保护本地执行权，外部业务效果还依赖渠道幂等协议。

## 项目结构

```text
api-decouper/                          # Maven 父项目，packaging=pom
├── api-decouper-starter/               # 组件源码、自动配置、DDL、独立单元测试
└── api-decouper-starter-samples/       # 案例聚合父模块，packaging=pom
    ├── api-decouper-sample-support/    # 公共测试基座、显式数据库配置
    ├── api-decouper-sample-payment/    # 支付 Handler 与订单状态案例
    └── api-decouper-sample-reliability/# 事务、并发、重试、调度及告警验证
```

组件只依赖生产所需库，不依赖 samples。新增案例只需在 samples 父 POM 中注册子模块，依赖 starter；数据库测试按需以 test scope 引入 sample-support，不需要改组件代码或复用其他案例的测试类。

## 运行边界

- Java 8、Spring Boot 2.7、MySQL 8 / InnoDB；使用 Spring JDBC 的 `DataSourceTransactionManager`。
- 业务表与任务表必须同数据源、同事务管理器；组件拒绝无事务、只读事务或绑定错误数据源的提交。
- 外部调用在事务外运行；HTTP 连接、读取和总调用超时由业务网关实现配置。租约不是 HTTP 取消机制。
- 本地结果应用必须同步、只做短数据库操作；禁止 `@Async`、`REQUIRES_NEW`、远程调用或吞掉失败。
- 组件不承诺外部操作恰好一次。进程退出、超时或结果落库失败后，由业务核实外部事实；安全重发要求外部幂等或足够的业务证据。
- “任务完成”表示确定结果已应用本地，不等于支付成功。发起受理与最终到账是不同业务状态。

## 业务项目接入步骤

### 1. 确认接入条件并添加依赖

当前已验证 Java 8、Spring Boot 2.7、MySQL 8 / InnoDB，以及 JDBC 的 `DataSourceTransactionManager`。Spring Boot 3、JPA 事务管理器和跨数据库事务不属于当前已验证范围。业务表和组件任务表必须在同一个数据源、同一个事务管理器中提交。

业务项目添加以下依赖；示例假设宿主使用 Spring Boot 2.7 的依赖版本管理：

```xml
<dependency>
    <groupId>io.github.scorpioaeolus</groupId>
    <artifactId>api-decouper-starter</artifactId>
    <version>1.0-0.RELEASE</version>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
<dependency>
    <groupId>mysql</groupId>
    <artifactId>mysql-connector-java</artifactId>
    <scope>runtime</scope>
</dependency>
```

接入前需确保该版本的 starter 及其父 POM 可从本机或团队 Maven 仓库解析；不能假定当前实现已发布到公共仓库。starter 的 JDBC starter 为 provided，宿主负责 JDBC、连接池和数据库驱动。不需要依赖任何 samples 模块；`infeed-spi` 已由 starter 传递引入。如果业务使用 Jackson 编解码，需由宿主提供 Jackson，已有 Web starter 的项目通常已包含。

### 2. 创建任务表

由宿主通过 Flyway、Liquibase 或数据库发布平台执行 [V1__local_task.sql](api-decouper-starter/src/main/resources/db/mysql/V1__local_task.sql) 和 [V2__sync_delivery.sql](api-decouper-starter/src/main/resources/db/mysql/V2__sync_delivery.sql)，创建 `local_task` 和 `local_task_event`。组件不会自动建表，也不提供旧原型表的自动迁移。

每个业务应用可以使用自己的数据库，无需共享中心任务库。不要在业务环境运行 samples 的测试建表脚本。所有任务时间以数据库生成的 UTC epoch 毫秒存储，不依赖 JVM 时区。

### 3. 配置数据源并启用组件

宿主已有数据源时，在原有配置上添加：

```yaml
api-decouper:
  enabled: true
  data-source-bean: dataSource
  transaction-manager-bean: transactionManager
  poll-interval-millis: 5000
  concurrency: 8
  lease-millis: 30000
  batch-size: 100
  max-scan-tasks: 1000
  scan-budget-millis: 1000
  max-execute-attempts: 5
  max-recover-attempts: 20
  max-apply-attempts: 20
  max-task-age-millis: 86400000
  recovery-delay-millis: 5000
  backoff-millis: 1000
  max-backoff-millis: 60000
```

`data-source-bean` 与 `transaction-manager-bean` 是具体 Bean 名称；必须指向同一个数据源。多数据源项目应显式指定承载业务表和任务表的数据源。事务管理器可以由宿主显式提供：

```java
@Bean("transactionManager")
public DataSourceTransactionManager transactionManager(
        @Qualifier("dataSource") DataSource dataSource) {
    return new DataSourceTransactionManager(dataSource);
}
```

启用后自动装配提交服务、执行器、扫描器和监控服务，不需要额外添加 `@EnableScheduling`。

`scheduling-enabled: false` 可关闭自动轮询/监控，用于宿主自己调用 `scan()` 和 `evaluate()`。每个实例均可扫描，数据库 CAS 决定执行者，无需 Redis 锁或单一调度主节点。

### 4. 实现并注册业务 SPI Handler

下面为接口职责示意，渠道结果分类方法 `classify`、`gateway`、订单服务和 `codec` 由业务实现并注入；完整实现见后面的案例链接。

```java
@Component
@BizSpi(name = "GAME_RECHARGE:v1")
public class PaymentInitHandler implements TaskHandler<PaymentRequest, PaymentReply> {
    public ExecutionResult<PaymentReply> execute(TaskContext ctx, PaymentRequest request)
            throws Exception {
        // operationKey 在全部尝试中固定，按网关协议作为外部幂等键。
        return classify(gateway.initiate(ctx.getOperationKey(), request));
    }
    public RecoveryDecision<PaymentReply> recover(TaskContext ctx, PaymentRequest request)
            throws Exception {
        // 查询只是示意；应按外部协议分类，查询不到不能直接推断可以重发。
        return RecoveryDecision.manual("QUERY_REQUIRED");
    }
    public void applyResult(TaskContext ctx, PaymentRequest request,
                            ExecutionResult<PaymentReply> result) {
        // 同库条件更新，前置状态检查，终态不得被迟到结果覆盖。
    }
    public TaskCodec<PaymentRequest, PaymentReply> codec() {
        return codec; // 显式类型 JSON 编解码，验证输入/结果版本，不启用任意类名反序列化。
    }
}
```

完整可运行示例位于 [PaymentExample.java](api-decouper-starter-samples/api-decouper-sample-payment/src/main/java/com/api/decouper/examples/PaymentExample.java)，配套 [PaymentScenarioIT.java](api-decouper-starter-samples/api-decouper-sample-payment/src/test/java/com/api/decouper/PaymentScenarioIT.java)。示例采用 BigDecimal、明确外部结果分类，并保护 PAID 等终态，不会打包成宿主默认业务 Bean。

Handler 必须通过 `@Component` 或 `@Bean` 注册为 Spring Bean，并位于宿主扫描范围内。samples 的类不会自动成为宿主业务 Bean，复制案例时需自行注册。

| 方法 | 执行环境 | 业务职责 |
| --- | --- | --- |
| `execute` | 事务外 | 调用外部 API，判断明确结果、未知结果或安全重试 |
| `recover` | 事务外 | 主动查单核实，决定继续等待、安全重试或人工处理 |
| `applyResult` | 组件本地事务内 | 条件更新业务状态，与任务 DONE 一起提交 |
| `codec` | 输入与结果编解码 | 校验版本，使用明确类型，保证历史任务可读取 |

`applyResult` 中只做短本地数据库操作，不远程调用、不使用 `@Async` 或 `REQUIRES_NEW`，失败必须向外抛出，以便整个本地事务回滚。

组件自动把 `@BizSpi` Handler 注册进真实 infeed-spi 容器并精确解析 `bizType + ":v" + handlerVersion`。不需要为本组件额外启用 infeed 广播代理。实现缺失、条件不满足和同名冲突明确报错；不允许多实现匹配后广播支付请求。

默认 infeed 容器是 JVM 全局容器；若其他 Spring 上下文已注册任务 Handler，启动会拒绝跨上下文路由。多上下文宿主应显式提供独立的 `ISpiContainer` Bean 或 `HandlerResolver`。旧任务未清理前，应保留对应的 Handler 版本；同名版本的业务语义须保持兼容。

### 5.1 异步提交任务

下面为业务代码示意，输入编码和订单仓储由宿主实现：

```java
@Transactional(transactionManager = "transactionManager")
public long createRecharge(RechargeRequest request) {
    String payload = encodeStablePayload(request);
    long taskId = taskSubmissionService.submit(new TaskRequest(
        "GAME_RECHARGE",                    // 业务类型
        1,                                  // Handler 版本
        request.orderId,                    // 业务订单 ID
        "GAME_RECHARGE:" + request.orderId,  // 全局唯一操作键
        payload,                            // 持久化输入快照
        1                                   // 输入版本
    ));
    rechargeRepository.createIdempotently(request);
    return taskId;
}
```

该方法必须通过 Spring 事务代理调用，同一个类内部自调用不能依赖 `@Transactional` 开启事务。`submit` 强制要求已有可写事务，业务写入和任务任一步失败都会一起回滚。先获取任务行、再操作业务订单，有助于与结果应用保持“任务→业务订单”的加锁顺序。

任务记录中的 `bizType=GAME_RECHARGE` 和 `handlerVersion=1` 精确路由到 `@BizSpi(name="GAME_RECHARGE:v1")`。扫描器读取记录后，通过 `codec` 还原输入，再调用该 Handler 的 `execute` / `recover` / `applyResult`；不需要持久化 Java 方法名或回调对象。

`operationKey` 是区分业务操作的全局唯一幂等键。同键、同路由、同业务 ID、同输入版本及相同输入字符串返回已有任务 ID；不同输入拒绝，组件以 MANDATORY 事务边界标记失败回滚，即使调用方捕获提交冲突，外层事务也不能提交这次业务变更。若 JSON 键序可能变化，宿主提交前先规范化序列化。任务和幂等键不会自动删除。

### 5.2 同步获取渠道结果

需要当次返回收银台链接时，在订单事务中使用 `submitSync`，等最外层事务提交后再调用 `executeSync`。原异步入口 `submit` 保留。

**升级前先执行 [V2 迁移](api-decouper-starter/src/main/resources/db/mysql/V2__sync_delivery.sql)**。新库先执行 V1 再执行 V2，旧数据默认异步。先升级所有执行节点，再启用同步提交。回滚前停止同步提交并处理完同步任务，旧版本无法识别新状态。

```java
// 示例假设无外层事务，订单仓储和事务模板由宿主提供
SyncTicket ticket = transactionTemplate.execute(status -> {
    SyncTicket first = submissionService.submitSync(request, 3000L);
    orders.createIdempotently(order);
    return first;
});
SyncResult<PaymentReply> reply =
    executor.executeSync(ticket, remainingMillis, PaymentReply.class);
```

- 3000 毫秒是从任务创建开始计算的首轮发起窗口。等待预算 remainingMillis 应由宿主根据请求剩余时间计算。超时抛出 TimeoutException，已开始的调用可继续完成。宿主仍须设置 HTTP 总时限，禁止客户端隐式重发。
- 首次提交返回包含执行资格的内部票据，不得记录、序列化给客户端或接受客户端构造的票据。宿主负责鉴权、订单归属、链接有效期与敏感字段保护。同步调用在有界工作线程执行，不能依赖请求线程的 ThreadLocal。
- SYNC_PENDING 不发送 MQ。只有首张票据可竞争首次执行，扫描只将超期未领取任务转 EXPIRED。已领取但调用前检查失败转 MANUAL。重复提交同键同内容可读当前状态，不延长窗口。拒绝执行时处理 RejectedExecutionException，执行错误通过 ExecutionException 传播，中断时保留中断语义。上述异常均不能直接作为渠道拒绝的依据。
- 仅 DONE 提供 outcome 和 value。先检查 SUCCESS 或 FAILURE，再校验链接。其他状态尚无可交付结果。业务按商户协议映射响应。超时后的 UNKNOWN 可查单，RESULT_READY 只补本地应用。同步任务的 RETRY 转人工，不自动再次发起。游戏案例由业务在受理事务中提交独立的 [查单任务](docs/game-recharge-validation.md#同步收银台与通知丢失)，用于通知丢失后的核实。
- 测试见 [TaskExecutionIT](api-decouper-starter-samples/api-decouper-sample-reliability/src/test/java/com/api/decouper/TaskExecutionIT.java)。以下 MQ 首轮驱动说明适用于异步模式。

### 6. 接入 MQ（可选）

可以先不接 MQ，仅靠扫描跑通业务。需要 MQ 时，宿主提供发送器，例如以下伪代码中的 `YourMessageClient` 代表自己的 MQ 客户端：

```java
@Bean
public TaskMessagePublisher taskMessagePublisher(YourMessageClient client) {
    return taskId -> client.send("api-decouper-task", Long.toString(taskId));
}
```

宿主复用已有 Producer、Topic、凭据和消费组。不同应用应隔离 Topic 或校验应用标识。选择一种发布 Bean，同时配置两种会导致启动失败。

- `TaskMessagePublisher` 适用于同步发送，返回时应已收到确认，失败必须抛异常。仅将消息放进客户端缓冲区的调用请使用异步接口。
- `AsyncTaskMessagePublisher.publishAsync(long taskId)` 返回 `CompletionStage<Void>`。宿主将 Broker 确认转换为正常完成，将拒绝或网络错误转换为异常完成。示例中的 `sendConfirmed` 表示宿主已有的确认接口。

```java
@Bean
public AsyncTaskMessagePublisher wakeups(YourMessageClient client) {
    return id -> client.sendConfirmed("api-decouper-task", Long.toString(id));
}
```

```yaml
api-decouper:
  mq-workers: 2
  mq-queue-capacity: 256
  mq-timeout-millis: 3000
```

事务提交后只向有界队列投递 taskId。发送线程独立于请求和扫描线程，每个线程同时等待一个确认。超时从实际开始发送计时，不包含排队。线程中断不能保证中止客户端网络请求，宿主必须配置客户端时限。队列满或应用退出时允许丢弃唤醒，由数据库扫描继续处理。禁用扫描时宿主须自行调度。

`RuntimeSignals` 提供 mqConfirmed、mqFailed、mqTimedOut、mqRejected 计数。失败总数包含超时及拒绝。迟到确认不会把同一次超时改为成功。手工构造 TaskSubmissionService 时应调用 close，Spring 自动装配由容器关闭。生产者生命周期由宿主管理。升级后提交返回时消息可能尚未发出，回滚到旧实现前应切回原同步 Bean。

消费者解析 taskId 后，在业务事务外同步调用 `taskExecutorService.executeTask(taskId)`，根据返回的 `TaskTriggerResult` 执行自己的 ACK/NACK 策略：DONE、ADVANCED、SKIPPED、NOT_FOUND 可确认消息，BUSY 建议退避重投；基础设施异常向外传播，适配器应请求重投。NOT_FOUND 建议宿主记录异常消息，但数据库任务仍为可靠事实来源。重复消息不会绕过任务状态、CAS 或下一次执行时间。

也可以完全不配置 MQ，单靠轮询完成任务。组件不绑定某一 MQ 产品；Kafka、RocketMQ 等发送/消费协议由宿主适配。

### 7. 更新业务结果与最终到账

充值场景需区分两个事实：渠道受理后订单进入 ACCEPTED，任务可以完成，但不能发币；渠道确认支付成功后，核验订单号、金额、币种，再将订单 PAID、入账流水和钱包余额在同一事务更新。

渠道通知可作为主动查单的触发器。通知身份认证、签名验证、渠道查单协议及到账规则由业务负责。重复通知必须幂等，迟到的受理结果不得覆盖 PAID。组件负责可靠驱动，不能替业务判断超时是否允许重新发起支付。

游戏充值完整实现：

- [GameRechargeHandler.java](api-decouper-starter-samples/api-decouper-sample-payment/src/main/java/com/api/decouper/examples/game/GameRechargeHandler.java)：SPI 路由、外部调用、查单核实、结果分类与编解码。
- [GameRechargeService.java](api-decouper-starter-samples/api-decouper-sample-payment/src/main/java/com/api/decouper/examples/game/GameRechargeService.java)：同事务创建订单和任务、终态保护、幂等钱包入账。
- [游戏充值验证](docs/game-recharge-validation.md)：19 个验证场景及模拟渠道边界。

## 游戏充值案例

固定服务端商品为 **10.01 CNY 兑换 1000 游戏币**。案例使用真实 MySQL 和本地 HTTP 渠道模拟器，MQ 用内存队列模拟，不涉及真实资金交易。

### 案例接入流程

```mermaid
flowchart TD
    Dependency[宿主引入 starter、JDBC 与驱动] --> Tables[业务库执行组件 DDL]
    Tables --> Config[启用组件并绑定同一数据源和事务管理器]
    Config --> Model[定义充值单、钱包和唯一入账流水]
    Model --> Handler["注册 GAME_RECHARGE:v1 和 GAME_PAYMENT_QUERY:v1"]
    Handler --> Methods[实现 execute、recover、applyResult 与 codec]
    Methods --> Submit[创建充值单时同事务提交任务与输入快照]
    Submit --> MQChoice{需要 MQ 加速?}
    MQChoice -->|是| MQAdapter[提供发布 Bean 和消费适配器]
    MQChoice -->|否| Poll[使用默认扫描补偿]
    MQAdapter --> Confirm[接入渠道确认流程：认证通知、查单及金额核验]
    Poll --> Confirm
    Confirm --> Alert[接入告警与有鉴权的人工恢复入口]
    Alert --> Verify[验证回滚、超时、并发、通知丢失及幂等入账]
```

`bizType=GAME_RECHARGE`、`handlerVersion=1` 路由至 `@BizSpi(name="GAME_RECHARGE:v1")`。持久化的输入快照提供订单、玩家、商品、金额及游戏币数量，扫描无需知道 Java 回调方法名。

### 充值运行时序

```mermaid
sequenceDiagram
    autonumber
    participant G as 游戏服务
    participant E as 组件与业务 Handler
    participant D as MySQL
    participant C as 模拟支付渠道
    G->>D: 同事务提交订单 NEW 与 SYNC_PENDING
    G->>E: executeSync 首轮票据与等待预算
    E->>D: CAS 领取首轮执行权
    E->>C: 使用固定幂等键创建支付
    alt 渠道受理并返回链接
        C-->>E: ACCEPTED 与收银台链接
        E->>D: 持久化发起结果
        E->>D: 同事务提交 ACCEPTED、发起任务 DONE、查单任务 READY
        E-->>G: 已提交结果
        G->>G: 校验玩家、订单状态、流水号与链接期限
        G->>C: 模拟用户打开收银台并付款
        opt 支付通知到达
            C-->>G: 触发主动核实
            G->>C: 查单
            C-->>G: PAID
            G->>D: 订单行锁下写入唯一流水并发币
        end
        E->>C: 后续查单任务独立核实
        C-->>E: PAID
        E->>D: 幂等入账并完成查单任务
    else 发起结果未知
        E->>D: UNKNOWN
        E->>C: 后台按原订单号核实
        Note over E,C: 不自动再次发起支付
    end
```

支付通知可能早到、重复或丢失。查单任务只查询渠道。若发起或恢复直接确认 PAID，应用结果时即可入账。订单行锁和唯一流水共同防止重复发币。

完整实现及 19 个场景详见 [游戏充值验证](docs/game-recharge-validation.md)。

## 状态及重试

- execute 返回 SUCCESS / FAILURE 为确定结果，先落库再应用本地；FAILURE 同样可最终完成任务。
- 异步 RETRY 必须给出时间和安全原因，同步 RETRY 转 MANUAL；UNKNOWN 和未分类异常进入核实。recover 默认 MANUAL。
- EXECUTING / RECOVERING 租约过期进入 UNKNOWN；APPLYING 租约过期只回 RESULT_READY。
- 执行令牌阻止旧执行者覆盖新状态。结果应用在短事务中锁定任务行、校验所有权，业务状态和 DONE 一起提交。
- 三阶段次数独立；超出预算进入 MANUAL。最大任务年龄限制新外部调用，已产生的外部效果仍可核实和应用。
- 本地结果失败采用指数退避及抖动；业务可返回外部重试时间，组件不会根据异常类型猜测重发安全性。
- `TaskRecoveryService.resume(id, expectedVersion, reason)` 仅供宿主鉴权后的运维入口调用：保留确定结果，无结果则先核实；开启新的核实/应用预算，不清空外部执行次数。事件记录操作原因。没有默认公开 HTTP 接口。

`local_task_event` 记录阶段变更、执行令牌、版本及结果分类。异常仅存稳定代码，不存原始请求、堆栈或密钥；业务提供的原因也应为脱敏稳定代码。输入和结果最大为 65535 字符。

## 监控和告警

`TaskMonitoringService.snapshot()` 返回低基数聚合指标；`RuntimeSignals` 提供 CAS 竞争、MQ 失败和扫描健康信号，可由宿主桥接现有指标系统。

内置规则：BACKLOG、OLD_PENDING、LEASE_EXPIRED、LONG_RUNNING、UNKNOWN_AGE、APPLY_FAILURES、MANUAL、BUDGET_EXHAUSTED、ROUTE_ERROR、MQ_UNAVAILABLE、SCAN_STALLED、WORKER_FAILURE。

```yaml
api-decouper:
  alert-threshold-millis: 60000  # 等待/未知状态和基础设施异常的时间阈值
  alert-window-millis: 10000    # 持续达到条件后告警
  alert-cooldown-millis: 300000 # 聚合去重后的重复提醒间隔
  backlog-threshold: 1000
  alert-count-thresholds:
    APPLY_FAILURES: 3
  disabled-alert-rules: []
```

宿主提供 `TaskAlertSink` Bean 即可接入自己的告警平台，发送器应配置调用超时，避免阻塞监控线程；默认结构化日志，发送异常不影响任务状态。健康恢复后发送恢复事件；数据库查询失败仅更新已观测的基础设施规则，不把未观测的任务规则误判为恢复。LONG_RUNNING 独立于租约，持续续租的卡住任务仍可告警。CAS 正常竞争仅计数。告警在各实例内聚合；多实例部署可在宿主告警平台进一步去重。监控状态重启后重建，不承诺告警外部投递恰好一次。

生产建议对任务表建立保留、归档策略，监控查询和扫描索引成本；不要直接清除唯一幂等键。数据库不可用、执行容量耗尽和业务不可核实等情况会延长恢复时间，“5 秒”是默认轮询间隔，并非完成时间上限。

## 业务接入验收

完成接入后，至少在业务项目中验证：

1. 本地外层事务回滚后，业务单、任务和唤醒消息都不存在。
2. MQ 关闭或发送失败后，扫描仍能执行任务。
3. 重复消息和多实例扫描并发时，不会绕过 CAS 和执行时间限制。
4. 外部超时后先核实，不直接重复发起支付；查询不到也不能直接推断未受理。
5. 本地结果更新失败时，业务更新回滚；后续只补应用已持久化结果，不重复调用外部 API。
6. 重复到账通知不重复发币，迟到结果不覆盖业务终态。
7. 持续失败、未知状态和人工任务能触发宿主告警，人工恢复入口有鉴权和操作原因。

## 验证

默认构建编译全部模块并运行单元测试，不连接数据库：

```bash
mvn clean test
# 只验证组件：
mvn -pl api-decouper-starter -am clean test
```

MySQL 案例只连接用户已经启动的实例，不创建、启动、停止或删除容器。使用专用测试库及仅获该库权限的账号，通过环境变量提供配置：

```bash
export DECOUPER_TEST_JDBC_URL='jdbc:mysql://127.0.0.1:3306/api_decouper_test?serverTimezone=UTC'
export DECOUPER_TEST_USERNAME='<专用测试账号>'
# 通过本机环境/秘密管理器设置 DECOUPER_TEST_PASSWORD，不提交密码。
export DECOUPER_TEST_ALLOW_RESET=true
bash scripts/mysql-test.sh
```

`ALLOW_RESET` 表示允许测试在指定库内重建任务表、清空示例订单表；不会创建数据库或修改账号权限。缺少连接或账号配置时，在连接前失败；没有默认 root、密码或备用数据库。系统数据库会被拒绝。

单独运行某个案例并自动构建其依赖：

```bash
bash scripts/mysql-test.sh -pl api-decouper-starter-samples/api-decouper-sample-payment -am
bash scripts/mysql-test.sh -pl api-decouper-starter-samples/api-decouper-sample-reliability -am
```

测试会重建 local_task、local_task_event，清空 sample_order，并由游戏案例重建 game_wallet、game_recharge_order、game_credit_ledger；仅对专用空测试库使用。SQL 权限需求为该库的 SELECT、INSERT、UPDATE、DELETE、CREATE、DROP、ALTER、INDEX，不需要全局或 root 权限。同一台机器上，公共基座以本地进程锁保护同一测试库的完整测试生命周期，支持 Maven `-T` 或 JUnit 并行调度而不互相重建表；不同机器同时测试则使用各自独立数据库。此锁只在 samples 中，不进入 starter。

验证型 samples 通过 `*IT` 运行；未启用 mysql-it 时不执行数据库案例。组件单元测试、案例支持单元测试、支付案例和可靠性案例分模块隔离。设计与实现计划位于 `docs/superpowers/`，需求验收记录位于 `docs/acceptance.md`。

游戏业务完整案例见 [游戏充值验证](docs/game-recharge-validation.md)：本地订单提交、异步支付发起、超时查单、到账核验及幂等钱包入账。
