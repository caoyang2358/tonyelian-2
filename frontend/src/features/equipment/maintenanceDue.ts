/**
 * 维保到期的颜色与第二行文案，列表列与详情抽屉共用。
 *
 * <p>同一台设备在两处必须给出同一句话：日期由后端按最近一份合同算好，
 * 这里只负责把剩余天数说成人话，没有可用日期时明说「期限未填」，
 * 而不是显示 0 或「—」让人误读成已到期。</p>
 */
export function dueClass(state: string | null): string {
  if (state === 'EXPIRED') return 'is-danger';
  if (state === 'DUE_SOON') return 'is-warn';
  return '';
}

export function dueHint(remainingDays: number | null): string {
  if (remainingDays === null) return '期限未填';
  return remainingDays < 0 ? `已超期 ${Math.abs(remainingDays)} 天` : `剩 ${remainingDays} 天`;
}
