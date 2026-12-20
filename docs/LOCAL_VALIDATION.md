# 智汇于庄本地验收与版本边界

本页供开发与赛事复核使用。所有写入示例都面向已授权的一次性合成环境。请使用已有依赖和全新目录。不要复制生产数据、账户、认证头或环境文件。不要把供应方调用作为离线自检的默认步骤。

## 先确定要证明什么

| 层级 | 所需条件 | 结果的适用范围 |
|---|---|---|
| 本地逻辑 | 后端单元与契约用例、AI 合成用例、TypeScript 类型和纯函数、响应判定与脚本反例 | 证明指定输入下的业务判断。替代库、模拟响应和表结构替身要单列 |
| 隔离集成 | 两个干净的 PostgreSQL 集群、Redis、正确向量扩展、Flyway、独立角色、回环网络和临时路径 | 核对真实事务、并发扣减、迁移、投递、恢复和受控检索。单独的 H2 或数组替身无法验证全部内容 |
| 部署等价 | 仓库锁定依赖、真实同源代理、完整前端、目标配置、浏览器、可控时钟和限额 | 检查 Cookie、CSRF、缓存、SSE、重连、路由、超限和压力数据。静态路由检查不能替代此层 |
| 终端与运营 | 目标 Android、iOS 和桌面设备，已授权的业务人员，已确认的渠道与数据责任 | 实测后台回收、弱网恢复、移动输入、审核和恢复流程。视口截图只证明相应浏览器布局 |

[H5](../h5/README.md) 与 [Web](../web/README.md) 服务不同岗位。[mobile](../mobile/README.md) 只有规划。没有跨端同步订单凭据、原生应用包、真实收款、自动代发或第三方成功回执的交付承诺。

## 环境和启动顺序

1. 使用临时工作目录、仅回环监听的独立集群和新数据库。为迁移、应用、AI 与重投分开授予权限，禁止使用线上连接。分别核对主机、端口、数据库标识、集群标识与回环边界。备份演练另需独立目标集群。CI 不应继承个人配置或读取演示资料目录。
2. 先运行 [业务 Flyway 脚本](../backend/src/main/resources/db/migration/) V1 至 V10。V7 增加会话修订和活动视图。V8 增加投递代次、持久收据、隔离、审计。V9 固化下单期限，为同店同渠道的流水号建立唯一索引，并记录超时处理的失败次数和下次重试时间。V10 增加单会话退出记录与到期索引。校验历史及对象，第二次运行应无待执行迁移。只有 AI 对象、缺历史或版本不明时停止。不要自动基线，也不要同时运行历史初始化脚本。
3. 需要订单验收时，在账户和业务初始化之前按下一节准备商品。迁移作业和首次启动建议分离。不得在已有用户、订单、消息的库中重放初始化。演示身份由隔离环境负责人单独建立。脚本没有默认可用账户。
4. 在批准的环境准备 pgvector。先核实模型输出维度，在仓库根目录运行 `python -B ai-service/scripts/print_schema.py --dimension <实际维度>` 只生成 DDL，范围 1 至 2,000。管理员审查和执行后，核对向量类型、列维度、索引、模型版本、文档元数据与权限。禁止用 REAL[] 替代向量通过就绪检查。旧表改维度时要在副本上重建和重算。
5. 配置隔离的 PostgreSQL、Redis 与模型替身。启动业务后端，核业务版本与数据库读写，再启动 AI 服务和两个前端。最后接同源代理。目录内已有匹配依赖时，后端用 `mvn -o test` 检查，两个前端分别执行 `npm run typecheck`、`npm test`、`npm run build`。锁定依赖缺失要记录阻断，禁止以不同版本试编译替代通过。AI 只选择使用合成输入的 pytest 用例。
6. 核对 `/healthz`、`/api/v1/healthz`、`/ai/v1/healthz`、AI 就绪检查、`/b/`、`/h5/`。分别留存路由、数据库、扩展、模型可达性与业务可用性。模板模式、未开模型、缺资料和外部失败应分别显示。服务可连库并不证明能生成内容。

## 一次性商品夹具

[prepare_fixture.py](../scripts/prepare_fixture.py) 仅接受回环连接，要求专用库名匹配 `fixture_yz_[0-9a-f]{12,24}`、V1 至 V10 的连续成功 SQL 历史、已核准的集群和非公共店铺。使用已有 psycopg 及管理员准备的隔离角色。以下尖括号仅表示参数位置，不要把真实凭据写入命令行。

~~~text
python -B scripts/prepare_fixture.py --source <一次性库> --port <端口> --cluster-id <来源集群编号> --user <夹具角色> --tenant <合成店铺> --approved-synthetic-fixture
~~~

首次写入一间店铺和三种商品。SKU 1001、1002、1003 分别为 68、12、23 元，各 20 件。新商品序号从 1004 开始。尚未使用、状态完全相同的重复请求应返回 unchanged。任何版本、库存、店铺或历史冲突都应停止并核查。测试交易消费库存后，重新建隔离环境，禁止回写库存掩盖副作用。

## 身份和交易

同一合成账号建立两个会话。仅用一端退出，校验该会话重放、AI 请求和已有事件流都失效，另一个会话仍可用。带会话 Cookie 的退出缺少 CSRF 时必须拒绝。冲突身份不得清除另一端凭据。模拟存储失败后复核客户端不会误报为成功。V10 之前的备份须执行[会话回退要求](../deploy/PRODUCTION.md)，不得只恢复旧快照就放行。

- 以访客、合作社、村委、政府、平台管理员和已禁用身份分别核对。运营写入以服务端角色与所属租户为准。首改、禁用、撤权、改密、退出、跨页签、后退缓存恢复都需覆盖。公开接口仍然要检查店铺、对象证明以及携带会话写入的防护。使用同源的临时 HttpOnly 会话及对应 CSRF 头，禁止在截图、控制台或报告中输出认证内容。
- H5 先读同店或公共可售商品，再按件数、预期单价和独立购买意图下单。变价一分需要重确认。重复同一意图不得二次扣减，不同载荷要冲突。应答丢失时用原恢复证明核对。旧键本身不能取回凭证。查单、找回、清理本机记录、取消和变更店铺要分别覆盖。共享设备完成后清理本店记录。
- 模拟记账默认关闭。仅在独立验收进程同时满足 `yuzhuang.app-env` 为 demo 或 test、`yuzhuang.demo.enabled` 和 `yuzhuang.order.sandbox-enabled` 均为 true 时，具备运营角色的用户可调用 `POST /api/v1/orders/{orderNo}/pay/sandbox`，channel 必须为 SANDBOX，tradeNo 为同店同渠道唯一的合成流水。采用专用测试客户端。页面没有替代真实支付的能力。验证过期、截止等号、等待锁跨过截止、重复流水和关单竞争。
- 核对交易从 STOCK_CONFIRMED 到 PROCESSING，履约从 PENDING 经 PICKING、READY 到 SHIPPED。ABNORMAL 恢复后回到拣货。未入账、异店、跳步和旧回执不得显示成功。订单总数、近百单状态分布和其中可出库队列的分母不同。概览失败时查看明细，重试前先核对最终状态。
- 治理按实际授权范围聚合。核对同名区域、跨分页、金额和件数、部分失败及导出审计。断线重连后应以最新授权快照纠偏。SSE 检查首帧、心跳、代理缓冲、连接回收与撤权。

## 知识和营销

用 [合成观察文本](../scripts/fixtures/public-observation.txt) 在受控环境通过现行上传流程创建待审版本。核公共域与店铺域，使用村委或平台管理身份核正文、切片、版本摘要和有效区间，批准后再提问。历史导入脚本会替换当前资料版本，不能用于无授权资料或授予审核。匿名回答只可引用批准、有效的公共版本。撤回、过期、空引用、冲突、高风险或供应方不可用时，核对拒答或可追溯摘录。引用所指的原文仍需专业人员复核。

营销生成使用独立请求标识。双击、原请求丢失回执、并发、部分渠道失败和保存失败分别验证。未保存的文案不能审批。村委或平台管理员复核原稿、规则与来源后，按相同摘要提交决定。变更、过期或被另一审核人处理的原稿须重新核对。登记需要说明，不能视为外部平台已成功发布。记录调用次数、限流、超时及实际费用依据，缺费率时费用未知。

## 现有检查入口

以下检查由仓库根目录进入。使用隔离目录和已有解释器。先读对应测试以确认只使用合成输入。网关规则、响应判定与负例脚本可以独立于运行中的服务检查。

~~~text
python -B scripts/test_verify_response.py
python -B scripts/test_gateway_routes.py
python -B scripts/test_gateway_routes.py --report
python -B scripts/test_recovery.py
python -B scripts/test_acceptance_shell.py
node --check scripts/loadtest/checkout.js
node scripts/loadtest/test_contract.mjs
~~~

Shell 反例测试需要 Bash 和 Python，Windows 可指定 BASH_EXE。合成 curl 验证脚本是否能识别失败。真正的 [verify_all_stack.sh](../scripts/verify_all_stack.sh) 与 [verify_gateway.sh](../scripts/verify_gateway.sh) **会写入订单，并可能调用计费服务**。只在预先批准的隔离站点显式指定 BASE_URL 和 TENANT_ID，先核授权、预算与夹具。前者要求 QA_DOC_SHA256 和 QA_DOC_VERSION 与当前已审公共文档一致，QA_REQUIRE_GENERATED=1 时必须获得合规生成结果。后者需要受保护的临时 MARKETING_HEADERS_FILE，使用专门的测试身份，核两个渠道及可追溯保存任务。不得照抄线上文件。缺少前提就停止。

压力测试另见 [负载说明](../scripts/loadtest/README.md)。需要真实 k6、网关与隔离库，预先冻结目标负载、预热、持续时间、成功率、延迟分位与资源预算。以库内新增订单、库存、重复意图、事件和错误分布重算。全部冲突、全部重放、缺少指标和空样本均不能通过。

## 独立的 PostgreSQL 与 Redis 交易和消息测试

[IsolatedDeliveryIT](../backend/src/test/java/com/yuzhuang/order/IsolatedDeliveryIT.java) 和 [IsolatedCommerceIT](../backend/src/test/java/com/yuzhuang/order/IsolatedCommerceIT.java) 须显式指定。常规 Offline 测试继续使用 H2。请在仓库的 backend 目录、依赖已经缓存的普通用户环境，给出本机已有工具的绝对路径。示例中的占位符需替换。仅限一次性合成环境。

~~~text
mvn -o "-Dtest=IsolatedDeliveryIT,IsolatedCommerceIT" "-Dfixture.pgBin=<PostgreSQL bin 绝对路径>" "-Dfixture.redisServer=<redis-server 可执行文件绝对路径>" test
~~~

测试使用独立 JUnit 临时目录。它自行生成短期认证值，在本机回环启动两个空服务，核对 PostgreSQL 数据目录与 Redis 进程标识后才使用。不传入现有数据库地址，不复用应用配置。用 V1 到 V10 创建结构，本项不代替 Flyway 迁移验收。进程退出后核对服务已停止、临时目录已回收。不要归档临时配置和数据库文件。

交易测试在独立连接中更改归属、售价与上架状态，核对混合购物袋全部回滚。核对丢失下单响应后的凭据恢复、两单争用同一流水、持锁跨截止、三路同时记账与手动和超时关闭，以及首笔明细损坏后的下一笔处理。此处直接调服务，浏览器、网络和代理需另验。更多细节见[交易时限与关单](payment-closeout-design.md)。

消息演练覆盖先入流后建组、SQL 确认前中断、重复建组、接管过期租约及迟到的旧发布者。随后用 51 个重复记录和 3 个异常记录组成 54 条待确认列表。在真实空闲阈值 60 秒之前不抢占，新消费者分两批回收至 4、0。必须只产生一个业务收据和一张订单，剩余库存为 3，隔离的原记录为 3。成功收据仅证明订阅确认，不代表实际发货或支付。测试至少需要一分钟，缺工具、端口冲突或身份核验错误必须失败。

## 事件恢复与数据库回滚

发件箱先提交业务再发布。重复投递可能发生。核对订阅方与事件的唯一收据、待处理列表、过期租约、隔离、失败重试、积压年龄。断流后即使显示 PUBLISHED，也要核实际收据。缺回执先查明原因，禁止定时盲目重放。

[redrive_event.py](../scripts/redrive_event.py) 要求独立的非超级用户。inspect 在只读事务中核对指定店铺和事件。复核状态、代次、摘要、原因及后续处理责任。仅限已批准的隔离重投，原因由 inspect 提供，可为 stream_lost 或 retry_exhausted。状态不明、有收据、载荷不一致、旧代次或已处理时停止。命令不会代为修复业务记录。

~~~text
python -B scripts/redrive_event.py inspect --source <库> --port <端口> --cluster-id <集群> --user <操作员> --tenant <店铺> --event-id <事件号>
python -B scripts/redrive_event.py redrive --source <库> --port <端口> --cluster-id <集群> --user <操作员> --tenant <店铺> --event-id <事件号> --reason <核准原因> --expected-generation <复核代次> --expected-sha256 <复核摘要> --ticket <审批编号> --approved-isolated-redrive
~~~

queued 只证明重新排队。再次核发布代次、消费收据、隔离和审计。若检测到并发重投，只能有一次成功。异常暂停该写入口，保留旧流和审计，不清缓存。

[pg_rehearsal.py](../scripts/pg_rehearsal.py) 支持 backup、restore 与 compare。仅限明确批准的回环实验集群。先核来源和目标标识。来源使用只读快照和新目录，介质与清单摘要分开保管。恢复只允许新建名称符合 `yz_restore_[0-9a-f]{12,24}` 的目标。核对导入、角色、序列、业务摘要、消息账和新旧差异。compare 返回 2 表示存在差异。停止切换并逐项解释，尤其检查快照之后的订单与外部副作用。数据库回退、应用回退和派生缓存重建是三项不同操作。详见[上线与恢复要求](../deploy/PRODUCTION.md)。

## 交付硬门槛

出现错价、越权、重复扣减、未付出库、数据丢失、无依据回答、伪造成功、泄露或无法恢复，立即停止相关演示并保留最小化证据。缺锁定依赖构建、实际代理、模型与扩展、真机、独立恢复演练、业务复核或回切批准时，只能声明已验证的本地范围。
