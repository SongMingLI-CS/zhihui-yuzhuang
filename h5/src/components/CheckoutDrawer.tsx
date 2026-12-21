import { useEffect, useRef, useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { MapPin, RefreshCw, ShieldCheck, Truck, X, Zap } from 'lucide-react';
import type { Product } from '../types/api';
import type { SuccessData } from './OrderSuccessModal';
import { checkoutOrder, saveOrderCredential, toApiError } from '../lib/http';
import { beginIntent, checkoutOutcome, clearIntent, hasValidQuote, ownsIntent, type PurchaseIntent } from '../lib/intent';
import { DEMO_MODE, DEMO_RECEIVER, ORDER_SOURCE, TENANT_ID } from '../config';
import { useToast } from './Toast';
import { shellChanged, useShellUpdate } from '../hooks/useShellUpdate';
import { Price } from './ProductCard';
import ProductVisual from './ProductVisual';


interface CheckoutDrawerProps {
  product: Product | null;
  onClose: () => void;
  onSuccess: (resp: SuccessData['resp']) => void;
  onSoldOut: () => void;
}

interface FieldErrors {
  recipientName?: string;
  phone?: string;
  address?: string;
}

/** 底部弹出确认下单抽屉：收货人/电话/地址 + 一键演示地址 + 抢购提交状态机 */
export default function CheckoutDrawer({
  product,
  onClose,
  onSuccess,
  onSoldOut,
}: CheckoutDrawerProps) {
  const { toast } = useToast();
  const updatePending = useShellUpdate();
  const [recipientName, setRecipientName] = useState('');
  const [phone, setPhone] = useState('');
  const [address, setAddress] = useState('');
  const [errors, setErrors] = useState<FieldErrors>({});
  const queryClient = useQueryClient();
  const checkoutMutation = useMutation({
    networkMode: 'always',
    retry: false,
    gcTime: 0,
    mutationFn: ({ payload, key }: { payload: Parameters<typeof checkoutOrder>[0]; key: string }) => checkoutOrder(payload, key),
  });
  const submitting = checkoutMutation.isPending;
  const nameRef = useRef<HTMLInputElement>(null);
  const phoneRef = useRef<HTMLInputElement>(null);
  const addressRef = useRef<HTMLTextAreaElement>(null);
  const returnFocusRef = useRef<HTMLElement | null>(null);
  const submittingRef = useRef(false);
  const open = product != null;


  // 打开时锁背景滚动并自动聚焦首字段
  useEffect(() => {
    if (!open) return;
    returnFocusRef.current = document.activeElement as HTMLElement;
    const prev = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    setErrors({});
    const t = window.setTimeout(() => nameRef.current?.focus(), 340);
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !submittingRef.current) onClose();
    };
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.body.style.overflow = prev;
      window.clearTimeout(t);
      document.removeEventListener('keydown', onKeyDown);
      returnFocusRef.current?.focus();
    };
  }, [open, onClose]);

  if (!product) return null;
  const quoted = hasValidQuote(product.price);

  const handleClose = () => {
    if (!submittingRef.current && !submitting) onClose();
  };

  const fillDemo = () => {
    setRecipientName(DEMO_RECEIVER.recipientName);
    setPhone(DEMO_RECEIVER.phone);
    setAddress(DEMO_RECEIVER.detailedAddress);
    setErrors({});
    toast('info', '已填入演示收货地址');
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (shellChanged() || !quoted) return;
    const name = recipientName.trim();
    const tel = phone.trim();
    const addr = address.trim();
    const nextErrors: FieldErrors = {};
    if (!name) nextErrors.recipientName = '请填写收货人姓名';
    if (!/^1[3-9]\d{9}$/.test(tel)) nextErrors.phone = '请输入正确的 11 位手机号';
    if (addr.length < 8) nextErrors.address = '请填写至少 8 个字的详细地址';
    setErrors(nextErrors);
    if (!name) {
      nameRef.current?.focus();
      return;
    }
    if (!/^1[3-9]\d{9}$/.test(tel)) {
      phoneRef.current?.focus();
      return;
    }
    if (addr.length < 8) {
      addressRef.current?.focus();
      return;
    }
    if (submittingRef.current || submitting) return;
    if (!navigator.onLine) {
      toast('error', '当前离线，联网并核对商品后再提交');
      return;
    }
    submittingRef.current = true;

    const payload: Omit<Parameters<typeof checkoutOrder>[0], "recoveryToken"> = {
      orderSource: ORDER_SOURCE,
      remark: 'H5 商店',
      items: [{ skuId: product.id, quantity: 1, expectedUnitPrice: product.price }],
      receiverAddress: { recipientName: name, phone: tel, detailedAddress: addr },
    };
    const submit = async () => {
      // An update can take control while waiting for the browser's checkout lock.
      if (shellChanged()) return;
      let intent: PurchaseIntent;
      try {
        intent = beginIntent(window.localStorage, TENANT_ID, product.id);
      } catch {
        toast('error', '无法保存订单恢复凭证，请检查浏览器存储。未提交订单。');
        return;
      }
      try {
        const resp = await checkoutMutation.mutateAsync({
          payload: { ...payload, recoveryToken: intent.recoveryToken },
          key: intent.idempotencyKey,
        });
        if (!resp.orderNo || resp.queryToken !== intent.recoveryToken) {
          toast('error', '未收到匹配的订单凭证，请在订单中心核对，暂勿重新下单');
          return;
        }
        // A verified success stays a success even when storage access changes mid-request.
        // A different tab may have cleared or replaced the intent. Never repopulate it.
        let storage: SuccessData['resp']['storage'] = 'pending';
        try {
          if (!ownsIntent(window.localStorage, TENANT_ID, intent)) {
            toast('info', '订单已创建，本机记录已变更。请先核对原订单，暂勿重复购买。');
            onClose();
            return;
          }
          if (saveOrderCredential(resp.orderNo, resp.queryToken)) {
            storage = 'retained';
            clearIntent(window.localStorage, TENANT_ID, intent);
            storage = 'saved';
          }
        } catch { /* The receipt reports incomplete local transfer or cleanup. */ }
        if (storage === 'saved') toast('success', resp.replayed ? '已找回原订单' : '订单已提交');
        onSuccess({ ...resp, queryToken: undefined, storage });
        void queryClient.invalidateQueries({ queryKey: ['products'] });
      } catch (err) {
        const failure = toApiError(err);
        const outcome = checkoutOutcome(failure.code);
        if (outcome === 'stock' || outcome === 'price' || outcome === 'unavailable' || outcome === 'invalid') {
          // A stock conflict can follow a concurrent commit of this same intent.
          // Keep its proof until a lookup or a successful idempotent retry.
          if (outcome === 'invalid') toast('error', failure.message);
          else {
            toast('error', outcome === 'stock' ? '商品库存不足，请核对已有订单'
              : outcome === 'price' ? '价格已更新，请核对新报价' : '商品已不可用，请刷新');
            onSoldOut();
          }
        } else {
          toast('error', outcome === 'mismatch' || outcome === 'closed'
            ? '原订单信息有变化，请先在订单中心恢复原订单'
            : '下单结果待确认。可在订单中心恢复，或用相同信息重试');
        }
      } finally {
        window.dispatchEvent(new Event('orders:changed'));
      }
    };
    try {
      if (navigator.locks) {
        await navigator.locks.request(`checkout:${TENANT_ID}:${product.id}`, { ifAvailable: true }, async (lock) => {
          if (lock) await submit();
          else toast('info', '另一个窗口正在提交该商品，请在订单中心核对');
        });
      } else {
        await submit();
      }
    } catch {
      toast('error', '请先核对订单中心的提交结果');
    } finally {
      submittingRef.current = false;
      checkoutMutation.reset();
    }
  };

  return (
    <div className="fixed inset-0 z-[70]" role="dialog" aria-modal="true" aria-labelledby="checkout-title">
      <div className="absolute inset-0 animate-fade-in bg-slate-900/55" onClick={handleClose} />

      <div className="scrollbar-thin absolute inset-x-0 bottom-0 mx-auto max-h-[94dvh] w-full max-w-[430px] animate-slide-up overflow-y-auto rounded-t-3xl bg-white safe-bottom">
        {/* 头部 */}
        <div className="flex items-center justify-between px-5 pb-1 pt-4">
          <div className="flex items-center gap-2">
            <Zap size={17} className="text-amber-500" />
            <h2 id="checkout-title" className="text-[16px] font-extrabold text-slate-800">确认订单</h2>
          </div>
          <button
            type="button"
            onClick={handleClose}
            className="grid h-8 w-8 place-items-center rounded-full bg-slate-100 text-slate-400 active:scale-95"
            aria-label="关闭"
          >
            <X size={16} />
          </button>
        </div>

        {/* 商品摘要 */}
        <div className="mx-5 mt-2 flex items-center gap-3 rounded-2xl bg-slate-50 p-3 ring-1 ring-slate-100">
          <span className="h-14 w-14 shrink-0 overflow-hidden rounded-xl"><ProductVisual product={product} compact /></span>
          <div className="min-w-0 flex-1">
            <p className="line-clamp-1 text-[14px] font-bold text-slate-800">{product.spuName}</p>
            <p className="mt-0.5 text-[11px] text-slate-400">购买数量 1</p>
            {updatePending ? (
              <p role="alert" className="mt-1 text-xs text-amber-800">
                商店已更新。{submitting ? '请等待提交结果，暂勿刷新或重复下单。' : '请先保留已填信息，再手动刷新页面核对商品。'}
              </p>
            ) : quoted ? <Price value={product.price} /> : (
              <p role="alert" className="mt-1 text-xs text-amber-800">暂无有效报价，请关闭并刷新商品后再确认。</p>
            )}
          </div>
        </div>

        {/* 收货表单 */}
        <form autoComplete="off" onSubmit={handleSubmit} className="mt-3 space-y-3 px-5 pb-2">
          <div>
            <div className="flex items-center justify-between">
              <label htmlFor="receiver-name" className="mb-1 block text-[12px] font-semibold text-slate-600">收货人 <span className="text-red-500">*</span></label>
              {DEMO_MODE && (
                <button
                  type="button"
                  onClick={fillDemo}
                  className="flex items-center gap-1 rounded-md bg-green-50 px-1.5 py-0.5 text-[10px] font-medium text-green-700 ring-1 ring-green-200 active:scale-95"
                >
                  <RefreshCw size={10} />
                  一键填入演示于庄地址
                </button>
              )}
            </div>
            <input
              ref={nameRef}
              id="receiver-name"
              value={recipientName}
              onChange={(e) => { setRecipientName(e.target.value); setErrors((prev) => ({ ...prev, recipientName: undefined })); }}
              placeholder="请输入收货人姓名"
              maxLength={30}
              className="w-full rounded-xl border border-slate-200 bg-slate-50 px-3 py-2.5 text-[14px] placeholder:text-slate-300 focus:border-green-500 focus:bg-white focus:ring-2 focus:ring-green-100"
              aria-invalid={Boolean(errors.recipientName)}
              aria-describedby={errors.recipientName ? 'receiver-name-error' : undefined}
            />
            {errors.recipientName && <p id="receiver-name-error" className="mt-1 text-[11px] font-medium text-red-600">{errors.recipientName}</p>}
          </div>

          <div>
            <label htmlFor="receiver-phone" className="mb-1 block text-[12px] font-semibold text-slate-600">联系电话 <span className="text-red-500">*</span></label>
            <input
              ref={phoneRef}
              id="receiver-phone"
              value={phone}
              onChange={(e) => { setPhone(e.target.value.replace(/[^\d]/g, '')); setErrors((prev) => ({ ...prev, phone: undefined })); }}
              placeholder="请输入 11 位手机号"
              inputMode="numeric"
              maxLength={11}
              className="w-full rounded-xl border border-slate-200 bg-slate-50 px-3 py-2.5 text-[14px] placeholder:text-slate-300 focus:border-green-500 focus:bg-white focus:ring-2 focus:ring-green-100"
              aria-invalid={Boolean(errors.phone)}
              aria-describedby={errors.phone ? 'receiver-phone-error' : undefined}
            />
            {errors.phone && <p id="receiver-phone-error" className="mt-1 text-[11px] font-medium text-red-600">{errors.phone}</p>}
          </div>

          <div>
            <label htmlFor="receiver-address" className="mb-1 block text-[12px] font-semibold text-slate-600">收货地址 <span className="text-red-500">*</span></label>
            <textarea
              ref={addressRef}
              id="receiver-address"
              value={address}
              onChange={(e) => { setAddress(e.target.value); setErrors((prev) => ({ ...prev, address: undefined })); }}
              placeholder="省市区 + 详细地址"
              rows={2}
              maxLength={120}
              className="w-full resize-none rounded-xl border border-slate-200 bg-slate-50 px-3 py-2.5 text-[14px] placeholder:text-slate-300 focus:border-green-500 focus:bg-white focus:ring-2 focus:ring-green-100"
              aria-invalid={Boolean(errors.address)}
              aria-describedby={errors.address ? 'receiver-address-error' : undefined}
            />
            {errors.address && <p id="receiver-address-error" className="mt-1 text-[11px] font-medium text-red-600">{errors.address}</p>}
          </div>

          <div className="flex items-center gap-1.5 rounded-xl bg-slate-50 px-3 py-2 text-[11px] text-slate-400">
            <ShieldCheck size={13} className="shrink-0 text-green-600" />
            请核对收货信息，勿向他人透露订单查询凭证
          </div>

          {/* 提交按钮：idle → submitting(抢购中…) → 成功/失败 */}
          <button
            type="submit"
            disabled={updatePending || submitting || !quoted}
            className="flex w-full items-center justify-center gap-2 rounded-xl bg-gradient-to-r from-red-500 to-orange-500 py-3.5 text-[15px] font-bold text-white shadow-lg shadow-red-500/25 transition active:scale-[0.98] disabled:opacity-70"
          >
            {updatePending && !submitting ? '刷新后重新确认' : !quoted ? '等待有效报价' : submitting ? (
              <>
                <span className="h-4 w-4 animate-spin rounded-full border-2 border-white/40 border-t-white" />
                  正在提交…
              </>
            ) : (
              <>
                <Zap size={16} />
                提交订单 ¥{Number(product.price).toFixed(2)}
              </>
            )}
          </button>

          <p className="flex items-center justify-center gap-1 pb-1 text-center text-[10px] text-slate-300">
            <Truck size={11} className="text-green-400" />
            具体配送进度请在订单中心查看
            <MapPin size={11} className="ml-1 text-green-400" />
            {DEMO_MODE ? '仅供演示' : '请核对收货地址'}
          </p>
        </form>
      </div>
    </div>
  );
}
