/** No deadline is inferred from the device clock. Checkout returns the actual reservation window. */
export default function CountdownStrip() {
  return (
    <section className="mx-4 mt-3 rounded-xl bg-amber-50 px-4 py-2 text-xs leading-5 text-amber-900">
      价格和库存以提交时核对结果为准。若提交时断网，请先在订单中心恢复原订单。
    </section>
  );
}
