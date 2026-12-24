import { ClipboardList, Leaf, MapPin, ShoppingBasket, Sprout } from 'lucide-react';

/** 顶栏：品牌 + 属地标识（悬浮于滚动内容之上） */
export default function TopBar() {
  return (
    <header className="sticky top-0 z-40 border-b border-white/10 bg-green-900/95 text-white shadow-sm backdrop-blur-xl">
      <div className="mx-auto flex w-full max-w-[1120px] items-center justify-between px-4 pb-2.5 safe-top md:px-6 md:pb-3 md:pt-3">
        <a href="/" aria-label="智汇于庄首页" className="flex items-center gap-2 rounded-lg">
          <span className="grid h-8 w-8 place-items-center rounded-xl bg-white/10 ring-1 ring-white/15">
            <Leaf size={18} strokeWidth={2.2} />
          </span>
          <div className="leading-tight">
            <div className="flex items-center gap-1.5 text-[15px] font-bold tracking-wide">
              智汇于庄
              <Sprout size={13} className="text-lime-300" />
            </div>
            <div className="text-[10px] text-green-100/90">特色产业数字助农</div>
          </div>
        </a>
        <nav aria-label="商店导航" className="ml-auto mr-6 hidden items-center gap-2 text-sm font-semibold md:flex">
          <a href="#catalog" className="flex items-center gap-2 rounded-lg px-3 py-2 hover:bg-white/10">
            <ShoppingBasket size={16} aria-hidden="true" /> 选购商品
          </a>
          <a href="#order-center" className="flex items-center gap-2 rounded-lg px-3 py-2 hover:bg-white/10">
            <ClipboardList size={16} aria-hidden="true" /> 我的订单
          </a>
        </nav>
        <span className="flex items-center gap-1 rounded-full bg-white/15 px-2.5 py-1 text-[11px] font-medium ring-1 ring-white/20">
          <MapPin size={11} className="text-amber-300" />
          周口 · 鹿邑
        </span>
      </div>
    </header>
  );
}
