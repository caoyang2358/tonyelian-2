import { useEffect, useRef } from 'react';

/**
 * 回到页面时自动对齐数据。
 *
 * <p>页面原先靠页首的「刷新数据」按钮手动对齐，按钮去掉后由这里接管：切回浏览器标签页、
 * 或窗口重新获得焦点时触发一次。只在"离开又回来"时触发，首次挂载不触发（挂载本身已经取过数），
 * 且默认 10 秒内最多执行一次，避免窗口焦点抖动引起连续请求。</p>
 *
 * <p>回调放在 ref 里，业务侧不必为了稳定引用把它包进 useCallback。</p>
 */
export function useAutoRefresh(refresh: () => void, minIntervalMs = 10_000) {
  const latest = useRef(refresh);
  useEffect(() => { latest.current = refresh; });

  useEffect(() => {
    let last = Date.now();
    const run = () => {
      if (document.visibilityState === 'hidden') return;
      const now = Date.now();
      if (now - last < minIntervalMs) return;
      last = now;
      latest.current();
    };
    document.addEventListener('visibilitychange', run);
    window.addEventListener('focus', run);
    return () => {
      document.removeEventListener('visibilitychange', run);
      window.removeEventListener('focus', run);
    };
  }, [minIntervalMs]);
}
