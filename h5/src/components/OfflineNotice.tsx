import { WifiOff } from 'lucide-react';

export default function OfflineNotice({ online }: { online: boolean }) {
  if (online) return null;
  return (
    <div role="status" className="mx-auto flex max-w-md items-center justify-center gap-2 bg-slate-900 px-3 py-2 text-xs font-semibold text-white">
      <WifiOff size={14} /> 当前离线，请联网后再下单
    </div>
  );
}
