import {
  Store,
  Landmark,
  Building2,
  BarChart3,
  BookOpen,
  Bot,
  Package,
  PackagePlus,
  type LucideIcon,
} from 'lucide-react';

import { pagesForRole } from '@/lib/access';

export interface NavItem {
  href: string;
  label: string;
  /** 顶栏语义化短标题 */
  short: string;
  description: string;
  icon: LucideIcon;
}

/** 侧边栏 / 顶栏共享导航元数据（href 相对 basePath '/b'） */
export const NAV_ITEMS: NavItem[] = [
  { href: '/merchant', label: '商家工作台', short: '商家工作台', description: '查看在售、草稿和已下架商品', icon: Store },
  { href: '/gov', label: '区域治理', short: '区域治理', description: '授权范围内的只读汇总与统计口径', icon: Landmark },
  { href: '/platform', label: '平台管理', short: '平台管理', description: '租户与账号管理', icon: Building2 },
  {
    href: '/dashboard',
    label: '产业治理大盘',
    short: '产业治理大盘',
    description: '经营指标 · 销售趋势 · 真实事件流水',
    icon: BarChart3,
  },
  {
    href: '/products',
    label: '商品管理',
    short: '商品管理',
    description: '特产上架 · 编辑 · 上下架',
    icon: PackagePlus,
  },
  {
    href: '/knowledge',
    label: '农技知识库沙盒',
    short: '农技知识库沙盒',
    description: '切片文献 · RAG 检索验证 · 防幻觉溯源',
    icon: BookOpen,
  },
  {
    href: '/agents',
    label: '营销 Agent 协同台',
    short: '营销 Agent 协同台',
    description: '分渠道初稿 · 风险词检查 · 人工复核',
    icon: Bot,
  },
  {
    href: '/orders',
    label: '订单与出库流水',
    short: '订单与出库流水',
    description: '渠道订单聚合 · 履约出库流水',
    icon: Package,
  },
];

/** 按角色过滤可见导航（GOVERNMENT 只读不出现商品/营销/履约入口）。 */
export function navItemsForRole(role: string | null | undefined): NavItem[] {
  return pagesForRole(role).flatMap((href) => NAV_ITEMS.filter((item) => item.href === href));
}
