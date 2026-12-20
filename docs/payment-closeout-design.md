# 订单时限、演示记账和库存回补

适用于 [V9](../backend/src/main/resources/db/migration/V9__order_deadlines_and_receipts.sql) 和本分支服务。记账只产生内部演示记录。没有支付机构回执、资金结算或退款。

## 判定依据

- 新单在库存核验与扣减后取一次数据库时间。把开始毫秒和配置时长的和写入 `payment_expires_at_ms`。配置须为正数，缺省 30 分钟。重试返回原期限，改配置只影响新单。展示时间按应用时区转换，截止比较只用毫秒。
- 老单的空期限原样保留。自动任务不选取这类记录，模拟记账也拒绝。先经授权对账。核实未记账、未推进履约的订单可按原有权限手动取消。异常订单保留待核。
- [PaymentWindow](../backend/src/main/java/com/yuzhuang/order/support/PaymentWindow.java) 对 PostgreSQL 用 `clock_timestamp()`。记账事务先锁订单行，再读时间，必须严格早于截止。判定点为持锁后的准入检查，不能据此声称提交完成一定早于截止。H2 的系统时钟只用于非生产测试。不同主机时区和数据库时钟同步要单独检查。

## 状态和事务

| 动作 | 条件 | 成功后 |
|---|---|---|
| 创建 | 店铺可见、在售、价格与库存满足条件，同一购买意图只有一单 | STOCK_CONFIRMED / PENDING，写明细和 ORDER_CREATED |
| 模拟记账 | demo 或 test 环境显式启用演示与沙箱，运营授权，固定 SANDBOX，未到截止 | PROCESSING / PENDING，写渠道、流水、时间和 ORDER_PAID |
| 手动关闭 | 授权校验通过，未记账且未开始履约 | CANCELLED，原因 MANUAL_CANCEL，回补并写 ORDER_CANCELLED |
| 超时关闭 | 扫描时间大于等于原截止，满足重试窗口和次数 | CANCELLED，原因 PAY_TIMEOUT，回补并写 ORDER_CANCELLED |

[支付和关闭服务](../backend/src/main/java/com/yuzhuang/order/service/impl/OrderPaymentClosureServiceImpl.java) 要求订单处于 STOCK_CONFIRMED / PENDING，且渠道、流水、记账时间都为空才可推进。已记账的 PROCESSING 订单用相同渠道和流水重试可返回已有结果，不再生成事件。不同流水或同店同渠道另一单占用相同流水返回 B2003。查询用于快速拒绝，并发最终由唯一索引裁决。数据库已报告唯一性冲突时结束本次事务，不能继续在失败事务内查询。履约另由接单、备妥和出库操作推进。

## 失败恢复与排查

[定时任务](../backend/src/main/java/com/yuzhuang/order/scheduler/OrderCloseScheduler.java) 默认首次延迟 15 秒，完成后再等 60 秒，每批最多 50 笔。支持配置关闭。按原截止与主键排序筛选，逐笔在新事务内以订单号、租户、状态、原期限与失败次数做条件更新。只有成功者回补库存和写事件。明细缺失、数量无效、回补失败或事件写失败均应整体回滚。

失败后另起事务，仅在原条件仍成立时记一次失败。第一次等待 60 秒，第二次等待 300 秒，第三次后不再自动重试。业务状态和库存保持上次提交值。记录失败本身可能因数据库中断而失败，须监控调度异常、最老逾期单、空期限、异常支付组合与失败次数分布。这里没有自动工单、强制解锁或人工清零功能。持续锁等待仍可能拖慢扫描，生产前需要验证连接池与数据库锁超时。

运维只在获准的受控副本上按状态与原因统计。发现重复流水时保留原始记录，停止迁移并交业务核查。对未定期限的老单、三次失败和不完整记账分别建账，核实商品归属、各行扣减与回补、交易状态和事件。禁止仅按订单总金额认定已对平。参见[迁移和恢复](../deploy/PRODUCTION.md)与[独立验证](LOCAL_VALIDATION.md)。
