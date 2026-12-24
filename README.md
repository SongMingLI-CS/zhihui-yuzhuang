# 智汇于庄

面向全国大学生乡村振兴大赛的本地验证项目，场景取自河南省周口市鹿邑县试量镇于庄。消费者用电脑或移动浏览器查看商品、提交订单及查单。合作社和村委通过 Web 办理履约、审核知识和营销初稿。政府端按授权范围查看汇总。

**版本范围**　当前可演示受控的合成业务流程。没有原生移动工作台、商业收款或外部渠道投送证明。发布前请先看[本地验收与版本边界](docs/LOCAL_VALIDATION.md)和[上线前置条件](deploy/PRODUCTION.md)。

[2026 年 9 月的整改记录](docs/remediation-report-2026-09-12.md)保留为当时的工程背景。后续变更涉及购买凭证、会话修订、事件收据、文档版本和人工审批，旧演示命令不适用于新版本。

## 使用场景

- 农户需要找到来源可核对、仍在有效期内的资料。
- 消费者需要知道价格是否变动，以及断网前的订单是否已提交。
- 合作社要区分库存已确认、已入账和已出库，村委要复核公开资料与文案。
- 赛事演示关心突发下单和消息中断后的恢复。容量与稳定性需在目标环境量测。

## 可以运行的入口和数据流

在同源网关打开 `/` 可选择商店或工作台。`/h5/` 支持桌面三列、平板两列和窄屏单列，桌面顶栏可直达商品和订单。`/b/` 按会话状态进入登录页或相应工作台。直接访问这两个带斜杠的入口应返回 HTTP 200，`/healthz` 仍供独立探活。

~~~mermaid
flowchart LR
  Buyer[消费者 H5] --> Gateway[Nginx 同源入口]
  Staff[运营与治理 Web] --> Gateway
  Gateway -->|/api/v1| Service[Spring Boot]
  Gateway -->|/ai/v1| AI[FastAPI]
  Service -->|订单 库存 Outbox 同事务| DB[(PostgreSQL)]
  DB --> Publisher[事件发布器]
  Publisher --> Stream[(Redis Streams)]
  Stream --> Consumer[订单事件订阅者]
  Consumer -->|收据或隔离记录先提交| DB
  Service -->|授权范围快照和 SSE| Gateway
  AI -->|有效审核版本与营销台账| DB
  AI -.按配置调用.-> Models[向量与文本模型]
~~~

图中箭头代表代码调用关系。网关、数据库扩展、模型和浏览器的联合验收仍需单独执行。

| 使用者 | 当前入口 | 交付边界 |
|---|---|---|
| 消费者 | [H5](h5/README.md) · Vite、React、TypeScript | 浏览商品、报价下单、凭证查回与取消、公共资料问答。离线时不能确认成交 |
| 合作社、村委、政府及平台管理者 | [Web](web/README.md) · Next.js、React、TypeScript | 角色和范围由服务端校验。治理汇总、订单履约、文档审核、营销登记各有对应接口 |
| 移动协同工作台 | [规划](mobile/README.md) | 目录只有方案，未提供 Flutter 工程、Android 或 iOS 安装包 |

## 三条演示路径

1. **订单**　店铺与公共商品共用可售查询条件。结算提交预期单价、幂等标识和独立恢复凭据。订单、明细、库存和发件箱在 PostgreSQL 内提交。Redis 用于提交后的事件投递。演示环境可单独打开模拟入账，入账后才能拣货、备妥、出库。不要将模拟入账写成收到真实货款。
2. **资料问答**　文件上传产生待审核版本。审核人查看切片并提交版本和摘要。匿名请求只查有效、已批准的公共资料。返回值区分拒答、资料摘录和已校验生成结果。未验证资料的专业正确性，模型连通和费用也需要单独验收。
3. **营销协作**　同一次生成使用同一请求标识。任务保存后，审核人在台账中核对完整渠道文案、来源和规则检查。已完成的外部发布仅可人工登记。系统没有代发、外部成功回执或动态定价能力。

## 运行组件

Java 17 / Spring Boot 3.3.5、MyBatis-Plus、Flyway 管理核心业务表。FastAPI 使用 PostgreSQL 与 pgvector，生产运行角色不自动建表。Redis Streams 支持待处理回收和重复投递，消费端用订阅者与事件编号去重。Docker Compose 和 Nginx 文件提供编排配置，实际可用性由隔离部署测试确认。
## 目录结构

```text
.
├── backend/                  # Spring Boot 订单、商品、会话和事件
├── ai-service/               # FastAPI 知识问答与营销台账
├── web/                      # 运营与治理 Web
├── h5/                       # 消费者移动网页
├── mobile/                   # 移动工作台规划，未提供原生工程
├── deploy/                   # 容器化及部署配置
│   ├── docker-compose.yml    # 开发环境编排，默认不灌商品
│   └── nginx/                # 网关路由配置
├── scripts/                  # 合成夹具、验收和隔离恢复工具
├── docs/                     # 现状和历史设计文档
│   ├── LOCAL_VALIDATION.md   # 当前版本入口
│   └── api-spec.yaml         # 接口契约
└── README.md
```

## 开始本地验收

先准备无真实数据和业务凭证的一次性环境。仓库根目录可运行如下纯离线检查。依赖需预先备好，命令不会安装软件。

~~~sh
python -B scripts/test_verify_response.py
python -B scripts/test_gateway_routes.py
python -B scripts/test_recovery.py
node scripts/loadtest/test_contract.mjs
~~~

完整步骤见[本地验收](docs/LOCAL_VALIDATION.md)。先迁移业务数据库，再准备服务扩展、知识表和合成商品。商品、公共资料、演示用户分别初始化。查清来源和状态前不要用存量数据补齐演示。

[架构草案](docs/architecture.md)与[长期路线图](docs/roadmap.md)说明设计背景。涉及扫码、语音、微信、开放平台、真实支付和原生应用的条目属于后续规划。
