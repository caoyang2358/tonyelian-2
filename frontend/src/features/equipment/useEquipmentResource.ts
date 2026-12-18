import {useCallback, useEffect, useRef, useState} from 'react';

const CHANGED = 'equipment-data-changed';
export const EQUIPMENT_REFRESH_MS = 10_000;

/** 操作完成后通知本模块所有已打开的列表、详情、提醒与统计。 */
export function equipmentChanged() {
  window.dispatchEvent(new Event(CHANGED));
}

interface Snapshot<T> {
  key: string;
  identity: string;
  data: T | null;
  error: string | null;
  refreshing: boolean;
  checkedAt: number | null;
}

/** 后台同步保留旧数据与表单；同一资源串行读取，失败退避重试，离开页面暂停。 */
export function useEquipmentResource<T>(
  key: readonly unknown[],
  load: (signal: AbortSignal) => Promise<T>,
  {enabled = true, intervalMs = EQUIPMENT_REFRESH_MS, identity = key}:
    {enabled?: boolean; intervalMs?: number; identity?: readonly unknown[]} = {},
) {
  const resourceKey = JSON.stringify(key);
  const identityKey = JSON.stringify(identity);
  const latest = useRef(load);
  latest.current = load;
  const refreshRef = useRef<() => void>(() => {});
  const [snapshot, setSnapshot] = useState<Snapshot<T>>({key: resourceKey, identity: identityKey, data: null, error: null, refreshing: false, checkedAt: null});
  const refresh = useCallback(() => refreshRef.current(), []);

  useEffect(() => {
    if (!enabled) return;
    let stopped = false;
    let pending = false;
    let queued = false;
    let failures = 0;
    let lastStarted = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let controller: AbortController | null = null;
    const schedule = (delay: number) => {
      clearTimeout(timer);
      if (!stopped && !document.hidden) timer = setTimeout(() => void run(), delay);
    };
    const run = async () => {
      if (stopped || document.hidden) return;
      if (pending) { queued = true; return; }
      clearTimeout(timer);
      pending = true;
      lastStarted = Date.now();
      controller = new AbortController();
      // 卡住的读取也会自动重试，避免永久停在“检查中”。
      const timeout = setTimeout(() => controller?.abort(), 20_000);
      setSnapshot(previous => previous.identity === identityKey ? {...previous, key: resourceKey, refreshing: true}
        : {key: resourceKey, identity: identityKey, data: null, error: null, refreshing: true, checkedAt: null});
      try {
        const data = await latest.current(controller.signal);
        if (stopped) return;
        if (controller.signal.aborted) throw new Error('读取超时。');
        failures = 0;
        setSnapshot({key: resourceKey, identity: identityKey, data, error: null, refreshing: queued, checkedAt: Date.now()});
      } catch (failure) {
        if (stopped) return;
        failures += 1;
        const timedOut = controller.signal.aborted;
        // 一个组合读取失败时取消同批未完成请求，避免重试时留下并行的旧读取。
        controller.abort();
        const message = timedOut ? '连接超时，正在自动重试。'
          : failure instanceof Error ? failure.message : '暂时无法读取数据。';
        setSnapshot(previous => ({...previous, error: message, refreshing: queued}));
      } finally {
        clearTimeout(timeout);
        pending = false;
        if (queued) { queued = false; schedule(0); }
        else schedule(failures ? Math.min(3_000 * 2 ** (failures - 1), 30_000) : intervalMs);
      }
    };
    const invalidate = () => { void run(); };
    const resume = () => {
      if (document.hidden) { clearTimeout(timer); return; }
      if (!pending && Date.now() - lastStarted >= 1_000) void run();
      else if (!pending) schedule(1_000);
    };
    refreshRef.current = invalidate;
    window.addEventListener(CHANGED, invalidate);
    window.addEventListener('online', invalidate);
    window.addEventListener('focus', resume);
    document.addEventListener('visibilitychange', resume);
    void run();
    return () => {
      stopped = true;
      clearTimeout(timer);
      controller?.abort();
      refreshRef.current = () => {};
      window.removeEventListener(CHANGED, invalidate);
      window.removeEventListener('online', invalidate);
      window.removeEventListener('focus', resume);
      document.removeEventListener('visibilitychange', resume);
    };
  }, [resourceKey, identityKey, enabled, intervalMs]);

  const current = snapshot.identity === identityKey ? snapshot
    : {data: null, error: null, refreshing: enabled, checkedAt: null};
  return {...current, refreshing: enabled && (snapshot.key !== resourceKey || current.refreshing),
    loading: enabled && current.data === null && !current.error, refresh};
}
