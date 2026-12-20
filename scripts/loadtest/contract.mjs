// Called by k6 and by the network-free Node test.
export function classify(status, body, price, originalOrder) {
  if (status === 409 && body && body.code === 'B2001') return 'soldOut';
  const data = body && body.data;
  if (status !== 200 || !body || body.code !== '00000' || !data ||
      typeof data.orderNo !== 'string' || !/^ORD[0-9]{21}$/.test(data.orderNo) ||
      data.status !== 'STOCK_CONFIRMED' || data.totalAmount !== price) return 'invalid';
  if (originalOrder) {
    return data.replayed === true && data.orderNo === originalOrder ? 'replay' : 'invalid';
  }
  return data.replayed === false && typeof data.queryToken === 'string' &&
    /^[A-Za-z0-9_-]{32}$/.test(data.queryToken) ? 'created' : 'invalid';
}

export function checkFixture(body, id, price, stock, tenant) {
  const data = body && body.data;
  return Boolean(data && body.code === '00000' && typeof tenant === 'string' && tenant !== 'global' &&
    /^[A-Za-z0-9_.-]{1,64}$/.test(tenant) && data.tenantId === tenant && data.id === id && data.price === price &&
    data.status === 'ON_SALE' && data.stock === stock);
}

export function assess(counts, stock) {
  const ok = Number.isInteger(stock) && stock >= 2 && counts.fixture === 1 && counts.empty === 1 &&
    counts.attempts === stock * 3 && counts.created === stock - 1 &&
    counts.soldOut === counts.attempts - counts.created && counts.replayed === 20 &&
    counts.invalid === 0 && Number.isFinite(counts.p95) && counts.p95 >= 0;
  return { ok, confirmedNewOrders: counts.fixture + counts.created, ...counts };
}
