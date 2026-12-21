import { useEffect, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { TENANT_ID } from '../config';
import { shellChanged, useShellUpdate } from './useShellUpdate';
import { checkedCatalog, sameOffer } from '../lib/catalog';
import { fetchProducts } from '../lib/http';
import type { Product } from '../types/api';

export function useCatalog(openCheckout: (item: Product) => void) {
  const updatePending = useShellUpdate();
  const [connection, setConnection] = useState(() => ({ online: navigator.onLine, epoch: 0 }));
  const [notice, setNotice] = useState('');
  const epoch = useRef(0);
  const checking = useRef(false);

  useEffect(() => {
    // Detach old reads before the next React render, even across a rapid disconnect/reconnect.
    const reset = (online: boolean) => {
      checking.current = false;
      setNotice('');
      setConnection({ online, epoch: ++epoch.current });
    };
    const offline = () => reset(false);
    const online = () => reset(navigator.onLine);
    const restored = (event: PageTransitionEvent) => { if (event.persisted) online(); };
    window.addEventListener('offline', offline);
    window.addEventListener('online', online);
    window.addEventListener('pageshow', restored);
    return () => {
      window.removeEventListener('offline', offline);
      window.removeEventListener('online', online);
      window.removeEventListener('pageshow', restored);
    };
  }, []);

  const query = useQuery({
    queryKey: ['products', TENANT_ID, connection.epoch],
    queryFn: async () => checkedCatalog(await fetchProducts(), TENANT_ID),
    enabled: connection.online && !updatePending,
    refetchOnReconnect: false, // Each connection gets a new key instead.
    gcTime: 0,
    retry: false,
  });
  const available = () => !shellChanged() && connection.online && navigator.onLine
    && epoch.current === connection.epoch && !query.isFetching && !checking.current;

  const reload = () => {
    if (!available()) return;
    setNotice('');
    void query.refetch();
  };
  const handleBuy = async (selected: Product) => {
    if (!available() || !query.isSuccess || selected.stock <= 0) return;
    checking.current = true;
    setNotice('');
    try {
      // A failed refetch can still carry prior data. Only a new success permits checkout.
      const result = await query.refetch();
      if (shellChanged() || !result.isSuccess || epoch.current !== connection.epoch || !navigator.onLine) return;
      const current = result.data.find(item => item.id === selected.id);
      if (!sameOffer(selected, current)) {
        setNotice('商品资料、价格或库存已更新，请重新确认。');
        return;
      }
      openCheckout(current);
    } finally {
      if (epoch.current === connection.epoch) checking.current = false;
    }
  };
  return {
    online: connection.online,
    updatePending,
    products: !updatePending && connection.online && query.isSuccess ? query.data : [],
    loading: query.isPending,
    error: query.isError,
    busy: query.isFetching,
    notice,
    reload,
    handleBuy,
  };
}
