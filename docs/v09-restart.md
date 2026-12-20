# V09 / V10 发布与消费进程中断演练

## 可验证的范围

在同一组全新 PostgreSQL、Redis 服务上顺序启动四个工作 JVM。前三个在不同的生产调用位置自行终止，最后一个使用新的消费者名和数据库连接恢复。JUnit 父进程负责建库、下单、读取外部状态和清理，始终存活。三个故障点共用一次租约与 PEL 等待窗口。数据库时间、租约和 Redis 空闲时间均不回拨。

| 子进程 | 正常调用与中断点 | 父进程在退出后检查 |
| --- | --- | --- |
| AFTER_APPEND，71 | `OutboxSweeper.publishPendingBatch(1, 3)` 已执行认领和 XADD，在调用 `markPublished` 的入口终止，未执行确认 SQL | 流中已有 1 条，第一条事件仍处于 PENDING，认领代次 1，60 秒租约有效，无收据 |
| AFTER_READ，72 | 只发布其余两条。从 0-0 建组，用 XREADGROUP 读第一条并调用生产消费者。第一条尚未确认发布，保留在 PEL。再读第二条，在进入回调前终止 | 流 3 条，PEL 2 条，SQL 状态依次 PENDING、PUBLISHED、PUBLISHED，无收据 |
| BEFORE_ACK，73 | 读取第三条，执行 `OrderEventStreamConsumer.onMessage` 和 Spring 管理的 `DeliveryLedger.receive`。在真实模板的 `acknowledge` 调用入口终止 | 两个消费者共 3 条 PEL。第三条已是 PROCESSED，另一个连接能读到 1 张收据 |
| TAKE_OVER，0 | 确认提前扫描不会抢占有效租约或新鲜消息。等待数据库时间越过租约，再次发布第一条，在新租约生效期间重放旧持有者的成功和失败 SQL。先处理新副本，等最短空闲时间达到 60000 ms 后执行 `recoverPending` | 两次旧更新影响行数均为 0。流中 4 条，首尾内容一致、流 ID 不同，认领代次 2/1/1。PEL 清空，复扫不再发布 |

验收还检查三个事件的订阅方、租户、订单、事件类型和首次流 ID 均与各自最终发布记录一致。原先已提交的收据逐列保持不变，三张收据均为 VERIFIED，重试数为零，无残留租约和异常隔离。单一合成 SKU 由初始库存 4 变为 1，订单与明细均为 3 条。当前消费者的业务作用是核对事件并落一张订阅收据，创建订单及扣库存发生在事件发布前。不能据此承诺外部发货、支付、通知也能去重。

## 复跑

在 `backend` 目录使用已缓存完整项目依赖的 JDK 与 Maven 环境。只指定本地 PostgreSQL 二进制目录和 Redis 服务端可执行文件的绝对路径。示例供 PowerShell 使用。

```powershell
mvn -o "-Dtest=IsolatedProcessRecoveryIT,IsolatedDeliveryIT" "-Dfixture.pgBin=C:/Program Files/PostgreSQL/18/bin" "-Dfixture.redisServer=D:/Redis-x64-5.0.14.1/redis-server.exe" test
```

`IsolatedProcessRecoveryIT` 和 `RestartWorker` 与 `DeliveryLab` 同目录，位于 `backend/src/test/java/com/yuzhuang/order/`。使用 JUnit Platform 启动时要让子进程能从测试类路径找到编译后的测试、生产类、依赖和 V1–V10 迁移。此次本机用 JDK 25.0.1 按 Java 17 编译并直接运行 JUnit Platform，使用已有缓存和 PostgreSQL 18.1、Redis 5.0.14.1。示例 Maven 命令需要单独以锁定版本验证。

实验使用 `DeliveryLab` 每次新建的回环服务。子进程只从父进程标准输入管道接收一次性连接参数，限定回环地址并核对父 PID、临时目录下的数据库路径和 Redis PID。三个断点都只在当前测试子 JVM 调用 `Runtime.halt`。超时清理只针对父进程所创建的进程句柄。不要传入常驻服务、生产配置或真实业务样本。

## 读结果

单独运行新测试预期出现 `RESTART09` 的四个步骤、两个迟到写入的影响行数、空闲时间和最终计数。退出码 71、72、73 只对指定断点有效。任一工作进程提前返回、断点未到、超时、接管时最短空闲不足或外部状态不符均不能通过。两项测试顺序执行需要两轮真实等待，预留数分钟。机器过载使工作进程启动超过租约时，应先核对运行负载再复跑，不能靠回拨时间使测试通过。

本项直接调用生产扫描器和消费者，显式安排拉取与扫描顺序。它不启动完整 Spring Boot 调度器，不覆盖多个真实部署副本同时竞争、Redis 自身重启持久化、网络断开造成的 XACK 结果未知、长时间积压及生产恢复时限。旧持有者的 SQL 由后继进程按原持有者标识重放。坏消息隔离与多页 PEL 由同目录的 `IsolatedDeliveryIT` 另行覆盖。受审计重放、跨天积压、生产等价负载与外部业务副作用仍应独立验收。
