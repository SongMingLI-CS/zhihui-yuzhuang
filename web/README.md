# Web 运营与治理工作台

合作社和村委处理商品、履约、知识与营销任务。政府用户按授权范围查阅汇总。平台管理入口单独授权。版本限制与测试步骤见[本地验收](../docs/LOCAL_VALIDATION.md)。

- 框架：Next.js 14（App Router）+ React 18 + TypeScript 5
- 样式：Tailwind CSS 3 + 品牌绿/金主题（全局动画、`.panel`/`.num` 等工具类）
- 图表：ECharts（echarts-for-react）面积趋势图、销售占比环形图
- 图标：lucide-react
- 数据请求：axios（`ApiResponse` 信封解包 + `X-Tenant-Id` 多租户头）
- 网关路由：`/b/*` → `web:3000`（`basePath:'/b'`，浏览器直连同源网关 `/api/v1`、`/ai/v1`）
- 会话：`HttpOnly+Secure+SameSite` Cookie（`yz_session`）+ CSRF 双提交（`yz_csrf` / `X-CSRF-Token`）；令牌仅存内存，`SessionGuard` 负责 `/b/*` 路由级会话守卫

## 网站入口

网关首页 `/` 同时提供商店和工作台链接。`/b` 由网关跳转到 `/b/` 一次，`/b/` 必须直接返回 HTTP 200，之后由浏览器核对会话。修改 Next.js 路由后请运行 `npm run test:e2e` 和同源网关验收，避免框架把带斜杠入口再次送回 `/b`。

## 角色分区

| 角色 | 落地页 | 可见导航 |
|---|---|---|
| `COOPERATIVE` | `/merchant` | 商家工作台 · 商品管理 · 订单出库 · 知识库 · 营销初稿 |
| `VILLAGE` | `/dashboard` | 治理大盘 · 商家工作台 · 商品管理 · 订单出库 · 知识库 · 营销与审批 |
| `GOVERNMENT` | `/gov` | 区域治理 · 知识库查阅。导出受独立授权与审计约束 |
| `PLATFORM_ADMIN` | `/platform` | 租户与账号 · 治理大盘 · 商家工作台 · 商品管理 · 订单出库 · 知识库 · 营销与审批 · 区域治理 |

[页面范围](src/lib/access.ts)同时用于导航和深链接检查。工作台以 `/auth/me` 为准，首改优先。未开通运营入口的身份不能进入经营大盘。跨角色链接回到本角色首页。**服务端仍负责端点、租户和对象授权。**

| 新增路由 | 说明 | 消费接口 |
|---|---|---|
| `/merchant` | 商家商品工作台（含草稿/下架/归档，可上下架） | `GET /api/v1/merchant/products`、`PATCH /api/v1/products/{id}/status` |
| `/gov` | 政府只读治理大屏（口径/快照/范围元数据，无写按钮） | `GET /api/v1/gov/summary` |
| `/platform` | 平台管理（租户/账号/启停/重置密码） | `/api/v1/admin/**` |
| `/change-password` | 首次登录强制改密 | `POST /api/v1/auth/password/change` |

## 当前页面与核对方法

| 页面 | 实际链路 | 重点检查 |
|---|---|---|
| /b/dashboard | 服务端汇总、最近事件、SSE 和快照校正 | 区分交易状态和履约状态。断线重连及范围变化后重新读取授权窗口 |
| /b/knowledge | 文件上传、按版本与摘要查看切片、审批与撤回、问答 | 政策资料需时效。待审内容不能被公开检索。失效页面的审批必须冲突 |
| /b/agents | 分渠道初稿、营销台账、原稿复核、批准或驳回、登记 | 来源区分模型、混合、模板与历史。登记需要批准版本和说明，未接外部投送 |
| /b/orders | 服务端分页、筛选，已入账订单拣货、备妥、出库 | 总体数量与近 100 单统计分开。请求失败不显示假零值。回执与订单及状态不匹配时先重新核对 |
| /b/gov | 已授权范围和汇总 | 需核对区域归属、全量统计和导出审计，不能用当前页代替全部数据 |

首次改密、禁用、退出或撤销授权后，检查 API、AI 和事件订阅均不再沿用原会话。不要把隐藏菜单当成后端权限边界。渠道标签仅描述订单字段。


## 目录结构

```text
src/
├─ app/                     # App Router 页面
│  ├─ page.tsx              # / 重定向 → /b/dashboard
│  ├─ layout.tsx            # 根布局（AppShell：TopBar + Sidebar）
│  ├─ globals.css           # Tailwind + 主题变量 + 动画
│  ├─ dashboard/page.tsx    # 数据大屏
│  ├─ knowledge/page.tsx    # 知识库 + QA
│  ├─ agents/page.tsx       # 营销生成 / 审批
│  └─ orders/page.tsx       # 订单 / 出库
├─ components/
│  ├─ AppShell.tsx TopBar.tsx Sidebar.tsx navItems.ts
│  ├─ ui/                   # Badge / Card / StateView
│  ├─ dashboard/            # MetricCard / TrendChart / SalesShareChart / RealtimeFeed
│  ├─ knowledge/            # QaDrawer
│  └─ agents/               # AgentChain / CompliancePanel / CopyPreview / HighlightTerms
└─ lib/                     # config / tenant / types / http / format / demo / compliance / cn
```

## 契约对齐

以 [API 定义](../docs/api-spec.yaml)、服务器端请求与响应模型以及测试为共同依据。营销词表只能识别一部分风险词，审批仍需人工核对。前端的来源提示、回执检查和禁止重复操作都需要服务端同步执行。

## 本地验证

使用与清单匹配的现有依赖。在本目录依次执行 `npm run typecheck`、`npm test`、`npm run build`。开发服务器由 `npm run dev` 启动，默认端口 3000。浏览器通过同源网关的 /b/、/api/v1 和 /ai/v1 路径联调。未配置同源反代时，单独启动页面无法验收写入和登录。

现有前端 CI 对两个前端分别运行静态检查、类型检查、单测和构建。`npm run test:e2e` 以 Chromium 桌面、平板与手机视口运行，使用合成接口和真实前端路由，覆盖会话检查、角色导航、生成审批、报价下单以及无障碍检查。生产等价的同源网关、实际服务和真机仍要另测。
