import { test, expect, type Page, type Route } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';

const ok = <T,>(data: T) => ({ code: '00000', message: 'success', data, timestamp: Date.now(), requestId: 'e2e-request' });
const tenantId = 'tenant_yuzhuang_001';
const account = { userId: 7, username: 'fixture', displayName: '合成审核员', tenantId, role: 'VILLAGE', mustChangePassword: false };
const doc = { id: 1, title: '合成小麦观察指南', category: 'GENERAL', source: 'sample.txt', tenantId, chunks: 1, pages: 1,
  fileSize: 45, createdAt: '2026-01-02T00:00:00Z', version: 2, contentSha256: 'a'.repeat(64), reviewStatus: 'APPROVED' };
const h5 = 'http://127.0.0.1:5173/h5/';
const pageOf = <T,>(items: T[]) => ({ items, page: 1, pageSize: 20, total: items.length, totalPages: items.length ? 1 : 0 });
const reply = (data: unknown) => (route: Route) => route.fulfill({ json: ok(data) });
const verifiedAnswer = { mode: 'generated', answer: '本周记录苗情。[依据1]',
  citations: [{ tenantId, docTitle: doc.title, version: doc.version, contentSha256: doc.contentSha256,
    pageNumber: 1, chunkText: '本周记录苗情。', similarityScore: 0.91 }] };
const browserErrors = new WeakMap<Page, string[]>();

test.beforeEach(async ({ page }) => {
  const errors: string[] = [];
  browserErrors.set(page, errors);
  page.on('pageerror', (error) => errors.push(error.message));
  page.on('console', (message) => { if (message.type() === 'error') errors.push(message.text()); });
  await page.route('**/healthz*', reply({ status: 'UP' }));
  await page.route('**/api/v1/auth/me*', reply(account));
  await page.route('**/api/v1/events/recent*', reply([]));
  await page.route('**/api/v1/events/stream*', (route) => route.fulfill({
    status: 200, contentType: 'text/event-stream', body: 'retry: 60000\n: fixture\n\n',
  }));
  await page.route('**/api/v1/dashboard/summary*', reply({
    tenantId, snapshotAt: Date.now(), totalOrders: 0, totalSales: 0, todayOrders: 0, todaySales: 0,
    pendingPayOrders: 0, readyShipOrders: 0, trend: [], topProducts: [],
  }));
  await page.route('**/api/v1/orders?*', reply(pageOf([])));
  await page.route('**/api/v1/orders', reply(pageOf([])));
  await page.route('**/ai/v1/knowledge/docs*', reply([doc]));
  await page.route('**/ai/v1/marketing/tasks*', reply(pageOf([])));
  await page.route('**/api/v1/orders/guest/list', reply([]));
});

test.afterEach(async ({ page }) => expect(browserErrors.get(page) ?? [], '浏览器控制台不应出现错误').toEqual([]));

test('管理端根入口直接返回页面，避免与网关来回跳转', async ({ request }) => {
  const response = await request.get('/b/', { maxRedirects: 0 });
  expect(response.status()).toBe(200);
  expect(response.headers()['content-type']).toContain('text/html');
});

test('商店商品随窗口宽度分列，桌面导航能到达商品和订单', async ({ page }) => {
  const catalog = ['小磨香油', '手工挂面', '小麦粉'].map((spuName, i) => ({
    id: i + 1, skuCode: 'SKU-' + i, spuName, price: 20 + i, stock: 12, status: 'ON_SALE',
    tenantId, version: 1, description: '合成商品', imageUrl: '',
  }));
  await page.route('**/api/v1/products*', reply(catalog));
  await page.goto(h5);
  const products = page.locator('#catalog article');
  await expect(products).toHaveCount(3);
  await expect(page.getByRole('button', { name: /立即下单/ })).toHaveCount(3);
  const width = await page.evaluate(() => document.documentElement.clientWidth);
  const columns = await products.evaluateAll(items =>
    new Set(items.map(item => Math.round(item.getBoundingClientRect().left))).size);
  expect(columns).toBe(width >= 1024 ? 3 : width >= 768 ? 2 : 1);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
  if (width >= 768) {
    const nav = page.getByRole('navigation', { name: '商店导航' });
    await nav.getByRole('link', { name: '我的订单' }).click();
    await expect(page).toHaveURL(/#order-center$/);
    await expect(page.locator('#order-center')).toBeInViewport();
    await nav.getByRole('link', { name: '选购商品' }).click();
    await expect(page).toHaveURL(/#catalog$/);
    await expect(products.first()).toBeInViewport();
  }
});

test('B 端按已审核的资料检索，核对生成的全文后才能批准该版本', async ({ page }) => {
  const input = { product_name: '合成样品', selling_points: ['合成原料'], target_audience: null,
    channel_preferences: ['MOMENTS', 'RED_BOOK', 'LIVESTREAM'] };
  const draft = { taskId: 7, mode: 'template', templateStages: ['trend', ...input.channel_preferences], replayed: false,
    thought_chain: [{ agent_name: 'TrendAgent', output_summary: '合成摘要' }],
    copies: input.channel_preferences.map(channel => ({ channel, title: '合成标题', content: '合成正文', call_to_action: '查看说明' })),
    compliance: { score: 100, passed: true, risk_terms_detected: [], revision_suggestions: [] },
    review_status: 'PENDING_HUMAN_REVIEW' };
  const contentSha256 = 'b'.repeat(64);
  const task = { id: 7, tenantId, productName: input.product_name, complianceScore: 100, compliancePassed: true,
    reviewStatus: draft.review_status, createdBy: 'fixture', createdAt: '2026-01-02T00:00:00Z' };
  let generated = false;
  let approvals = 0;
  await page.route('**/ai/v1/qa/ask', reply(verifiedAnswer));
  await page.route('**/ai/v1/marketing/generate', async route => {
    expect(route.request().postDataJSON()).toEqual(input);
    expect(Boolean(route.request().headers()['x-idempotency-key'])).toBe(true);
    generated = true;
    await reply(draft)(route);
  });
  await page.route('**/ai/v1/marketing/tasks*', route => reply(pageOf(generated ? [task] : []))(route));
  await page.route('**/ai/v1/marketing/tasks/7', reply({ task, request: input, draft, contentSha256, approvalMatches: false }));
  await page.route('**/ai/v1/marketing/tasks/7/approve', async route => {
    expect(route.request().method()).toBe('POST');
    expect(route.request().postDataJSON()).toEqual({ contentSha256, comment: '' });
    approvals += 1;
    task.reviewStatus = 'APPROVED';
    await reply(task)(route);
  });
  await page.goto('/b/knowledge');
  await page.getByLabel('搜索知识文献').fill('小麦');
  await expect(page.getByText(doc.title, { exact: true }).filter({ visible: true })).toBeVisible();
  await page.getByRole('button', { name: '农技检索验证' }).click();
  const panel = page.getByRole('dialog');
  await panel.getByLabel('农技问题').fill('本周怎么记录苗情？');
  await panel.getByRole('button', { name: '检索', exact: true }).click();
  await expect(panel.getByText(/本周记录苗情/).filter({ visible: true }).first()).toBeVisible();
  await panel.getByRole('button', { name: '关闭', exact: true }).click();
  await page.goto('/b/agents');
  await page.locator('#product-name').fill(input.product_name);
  await page.locator('#selling-points').fill(input.selling_points[0]);
  await page.getByRole('button', { name: /开始生成/ }).click();
  await page.getByRole('button', { name: '核对原稿' }).click();
  await expect(panel.getByText('合成正文')).toHaveCount(3);
  const approve = panel.getByRole('button', { name: '批准本版' });
  await expect(approve).toBeDisabled();
  await panel.getByRole('checkbox').check();
  await approve.click();
  await expect(panel).toBeHidden();
  await expect(page.getByRole('row').filter({ hasText: input.product_name })).toContainText('已通过');
  expect(approvals).toBe(1);
});

test('H5 校验收货表单，提交一次含报价与独立恢复凭证的订单', async ({ page }) => {
  const product = { id: 1, skuCode: 'OIL-01', spuName: '合成小磨香油', price: 39.9, stock: 12, status: 'ON_SALE', tenantId,
    version: 1, description: '合成商品', imageUrl: '' };
  let count = 0;
  const orderNo = 'ORD' + '2'.repeat(21);
  await page.route('**/api/v1/products*', reply([product]));
  await page.route('**/api/v1/orders/checkout', async route => {
    const { items, recoveryToken } = route.request().postDataJSON();
    expect(items).toEqual([{ skuId: product.id, quantity: 1, expectedUnitPrice: product.price }]);
    const intent = route.request().headers()['x-idempotency-key'];
    expect(Boolean(intent && typeof recoveryToken === 'string' && recoveryToken.length === 32 && !intent.includes(recoveryToken))).toBe(true);
    count += 1;
    await reply({ orderNo, totalAmount: product.price, status: 'STOCK_CONFIRMED', replayed: false,
      queryToken: recoveryToken, expireTime: Date.now() + 60000 })(route);
  });
  await page.goto(h5);
  await expect(page.getByText(product.spuName)).toBeVisible();
  await page.getByRole('button', { name: /立即下单/ }).click();
  const submit = page.getByRole('button', { name: /提交订单/ });
  await submit.click();
  await expect(page.getByText('请填写收货人姓名')).toBeVisible();
  expect(count).toBe(0);
  await page.locator('#receiver-name').fill('合成测试');
  await page.locator('#receiver-phone').fill('13' + '0'.repeat(9));
  await page.locator('#receiver-address').fill('仅限隔离验证用模拟收货信息');
  await submit.click();
  await expect(page.getByRole('dialog').getByText(orderNo)).toBeVisible();
  expect(count).toBe(1);
});

test('H5 拦截缺版本资料，重载后遇到变价必须再次确认', async ({ page }) => {
  const item = { id: 1, skuCode: 'OIL-02', spuName: '合成测试商品', price: 8.5, stock: 2, status: 'ON_SALE', tenantId };
  let catalog: object[] = [item];
  let attempts = 0;
  await page.route('**/api/v1/products*', async route => {
    expect(route.request().headers()['x-tenant-id']).toBe(tenantId);
    await reply(catalog)(route);
  });
  await page.route('**/api/v1/orders/checkout', async route => {
    attempts++;
    await route.fulfill({ json: { code: 'C5002', message: '测试不应下单' } });
  });
  await page.goto(h5);
  const buy = page.getByRole('button', { name: /立即下单/ });
  await expect(page.getByText(/暂时无法核对商品资料和库存/)).toBeVisible();
  await expect(buy).toHaveCount(0);
  catalog = [{ ...item, version: 0 }];
  await page.getByRole('button', { name: /重新加载/ }).click();
  await expect(buy).toBeEnabled();
  catalog = [{ ...item, price: 8.51, version: 1 }];
  await buy.click();
  await expect(page.getByText(/商品资料、价格或库存已更新/)).toBeVisible();
  await expect(page.locator('#receiver-name')).toHaveCount(0);
  await buy.click();
  await expect(page.locator('#receiver-name')).toBeVisible();
  await expect(page.getByRole('dialog').locator('button[type="submit"]')).toContainText('8.51');
  expect(attempts).toBe(0);
});

async function checkAccess(page: Page, dialog = false) {
  const builder = new AxeBuilder({ page });
  if (dialog) builder.include('[role="dialog"]');
  const results = await builder.analyze();
  const issues = results.violations.filter(item => ['serious', 'critical'].includes(item.impact ?? ''))
    .map(item => ({ rule: item.id, targets: item.nodes.map(node => node.target) }));
  expect.soft(issues, page.url()).toEqual([]);
}

test('验证受保护的工作台、检索对话框与 H5 有效页面无严重无障碍问题', async ({ page }) => {
  await page.route('**/ai/v1/qa/ask', reply(verifiedAnswer));
  await page.route('**/api/v1/products*', reply([]));
  for (const [url, title] of [['/b/dashboard', '产业治理大盘'], ['/b/knowledge', '农技知识库'],
    ['/b/agents', '营销 Agent 协同台'], ['/b/orders', '订单与出库流水']]) {
    await page.goto(url);
    await expect(page.getByRole('heading', { name: title, exact: true, level: 2 })).toBeVisible();
    expect.soft(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth), url).toBe(true);
    await checkAccess(page);
    if (url === '/b/knowledge') {
      await page.getByRole('button', { name: '农技检索验证' }).click();
      const drawer = page.getByRole('dialog');
      await expect(drawer).toBeVisible();
      // Test the readable state after the slide-in, including users with reduced motion.
      await expect(drawer.locator('aside')).toHaveCSS('opacity', '1');
      await expect(drawer.getByText(/每次独立检索已审核资料/)).toBeVisible();
      await checkAccess(page, true);
      await drawer.getByLabel('农技问题').fill('本周怎么记录苗情？');
      await drawer.getByRole('button', { name: '检索', exact: true }).click();
      await expect(drawer.getByText(/检索分仅用于排序/)).toBeVisible();
      const source = drawer.getByRole('button', { name: '查看依据 1', exact: true });
      await source.click();
      const original = drawer.locator('details[open]');
      await expect(original.getByText('本周记录苗情。', { exact: true })).toBeVisible();
      await expect(original.locator('summary')).toBeFocused();
      await checkAccess(page, true);
      await page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click();
    }
  }
  await page.goto(h5);
  await expect(page.getByRole('main')).toBeVisible();
  expect.soft(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth), 'H5').toBe(true);
  await checkAccess(page);
});

test('事件窗口区分空数据、格式异常、迟交和最新状态', async ({ page }) => {
  const event = (id: number, status: string) => ({
    id, status, tenantId, summary: '合成订单事件 ' + id, aggregateId: 'ORD-' + id,
    eventType: 'ORDER_CREATED', createdAt: '2026-01-02T00:00:00',
  });
  let snapshot: unknown = [{ ...event(12, 'PUBLISHED'), createdAt: 123 }];
  await page.route('**/api/v1/events/recent*', route => reply(snapshot)(route));
  await page.goto('/b/dashboard');
  const feed = page.getByRole('region', { name: '业务事件流' });
  const refresh = feed.getByRole('button', { name: '刷新业务事件' });
  await expect(feed.getByRole('alert')).toContainText('业务事件数据格式异常');
  await expect(feed.getByText(/暂无业务事件/)).toHaveCount(0);
  snapshot = [event(9, 'FAILED'), event(12, 'PENDING')];
  await refresh.click();
  await expect(feed.getByRole('listitem').first()).toContainText('合成订单事件 12');
  await expect(feed.getByRole('listitem').first()).toContainText('待投递');
  await expect(feed.getByRole('alert')).toHaveCount(0);
  snapshot = [event(11, 'PUBLISHED'), event(12, 'PROCESSED')];
  await refresh.click();
  await expect(feed.getByRole('listitem').first()).toContainText('已消费');
  await expect(feed.getByRole('listitem').last()).toContainText('合成订单事件 11');
  await expect(feed.getByText('合成订单事件 9')).toHaveCount(0);
  await checkAccess(page);
  snapshot = [];
  await refresh.click();
  await expect(feed.getByText(/暂无业务事件/)).toBeVisible();
  await expect(feed.getByRole('listitem')).toHaveCount(0);
});
