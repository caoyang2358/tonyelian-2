/**
 * 完整度怎么读给人看：徽标文案、以及「这一格为什么是空的」。
 *
 * <p>同一句「没有值」，在页面上其实有三种不同的处境，说成同一句话就是把它们混成一件：
 * 表计/读数没来（缺测）、只采到一部分（部分缺失）、数据是齐的但按口径不纳入本次统计。
 * 第三种最常见于产量——产量只有日粒度，所选时段首尾不足整天的那一天不能拆到小时，
 * 于是不计入。它不是故障，不该用故障的措辞和颜色。</p>
 *
 * <p>刻意不依赖 React 与 api 模块的运行时：纯函数，能用 node --test 直接跑。
 * 类型用 import type 引入，转译时会被剥掉。</p>
 */

import type {EnergyCompleteness} from '../../lib/api';

export const COMPLETENESS_LABELS: Record<EnergyCompleteness, string> = {
  COMPLETE: '完整',
  PARTIAL: '部分缺失',
  // 「暂无数据」读起来像系统出故障了，实际含义只是「这一格没有可用的值」。
  // 说「未齐」把话落在数据状态上，而不是落在系统能力上。
  MISSING: '数据未齐',
};

/** 产量只有日粒度：所选时段首尾不足整天时，那一天不计入产量。这是口径，不是缺测。 */
export const OUTPUT_DAY_GRANULARITY = 'OUTPUT_DAY_GRANULARITY';

/**
 * 只会出现在产量格里的缺项码。产量不是「读数」，这些格子的空值原因一律交给
 * 下方逐日明细说明，卡片上不另写一句。
 */
const OUTPUT_ONLY_CODES = new Set([OUTPUT_DAY_GRANULARITY, 'DAY_RECORDS_UNCONFIRMED']);

/** 只取判断用得到的字段，避免本模块吃进整个 Quantity 的形状。 */
export interface CompletenessLike {
  completeness: EnergyCompleteness;
  missingItems: {code: string}[];
}

/**
 * 空值是不是「口径不计入」造成的：所有缺失原因都只有日粒度这一条，
 * 没有一样是真的没采到。这种情况不该按缺测报警——数没丢，只是不纳入统计。
 */
export function isExcludedOnly(quantity: CompletenessLike): boolean {
  return quantity.completeness === 'MISSING'
    && quantity.missingItems.length > 0
    && quantity.missingItems.every(item => item.code === OUTPUT_DAY_GRANULARITY);
}

/**
 * 没有完整值时的说明，返回 null 表示这一行不显示。
 *
 * <p>产量格不写说明：产量是日粒度、按天登记，它的空值原因永远是「这一天怎么算」，
 * 而不是「读数没采到」。原先在这里写「按日记录、所选时段不足整天、无法拆到小时」，
 * 下方明细里又写「该日生产尚未结束」，同一件事两种说法并排，读的人容易当成两个毛病，
 * 反而怀疑系统算不出来。逐日明细已经带日期说清楚了，卡片上不必复述。</p>
 */
export function emptyHint(quantity: CompletenessLike): string | null {
  if (quantity.missingItems.some(item => OUTPUT_ONLY_CODES.has(item.code))) return null;
  return '该时段无可用读数';
}
