import { api, type DataClockView } from './api';

/**
 * 「系统认为的现在」，全站只有这一份。
 *
 * 为什么不能直接用浏览器时钟：演示环境把数据的现在设在会议那天，浏览器可能还停在几天前。
 * 页面若自己算「今天」，会出现两种明显不对的情况——「本月至今」查到一个数据里早已过完的日子，
 * 价格录入被「生效日期不得晚于今天」卡住，录不进会议那几天的价格。
 *
 * 应用在渲染前调用 {@link primeDataClock} 取一次，之后同步可读，所以这里不需要订阅机制：
 * 首屏拿到的就是最终值，不会先摆出浏览器时钟再被改掉。取不到（或超时）时退回浏览器时钟，
 * 页面照常能用，只是「今天」回到真实日期。
 */

/** 等时钟的最长时间：超时就按浏览器时钟渲染，不为了一个基准时刻把首屏卡住。 */
const PRIME_TIMEOUT_MS = 3000;

let view: DataClockView | null = null;
let pending: Promise<void> | null = null;

/** 渲染前调用一次。失败不抛：没有基准就按浏览器时钟走。 */
export function primeDataClock(): Promise<void> {
  if (view || pending) return pending ?? Promise.resolve();
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), PRIME_TIMEOUT_MS);
  pending = api.dataClock(controller.signal)
    .then(result => { view = result.data; })
    .catch(() => { /* 拿不到就沿用浏览器时钟 */ })
    .finally(() => { clearTimeout(timer); pending = null; });
  return pending;
}

/** 系统认为的今天，`yyyy-MM-dd`。 */
export function today(): string {
  if (view) return view.today;
  const now = new Date();
  const offset = now.getTimezoneOffset() * 60000;
  return new Date(now.getTime() - offset).toISOString().slice(0, 10);
}

/** 系统认为的当前时刻。 */
export function nowIso(): string {
  return view ? view.dataNow : new Date().toISOString();
}

/** 真实时钟还没走到基准时刻，说明现在看到的是演示时间。 */
export function isPinned(): boolean {
  return view?.pinned === true;
}
