/**
 * 库存价值与订单盈亏两个视图共用的格式化与字典。
 *
 * <p>一条硬规则：金额为 null 一律显示「—」并配文字说明，绝不显示 0。缺项的钱和
 * 零元的钱在报表上是两回事，混在一起后面没人能分开。</p>
 */

/** 成本流水类型。白名单与 V6 的 CHECK 一致。 */
export const LEDGER_ENTRY_LABELS: Record<string, string> = {
  OPENING: '期初',
  RECEIPT: '入库',
  ISSUE: '领用',
  ASSIGN: '归属转移',
  RELEASE: '释放回未分配',
  DELIVERY: '交付',
  CORRECTION: '更正',
};

/** 成本流水的来源类型：说明这笔价值是跟着哪类事实进来的。 */
export const SOURCE_TYPE_LABELS: Record<string, string> = {
  SEED: '期初登记',
  // 期初库存的真实来源码是 DEV_SEED（演示造数）。原先没这一项，界面上直接显示
  // 「DEV_SEED」这种内部代号，比不显示还难读；翻成「期初录入」并靠悬停说明来路。
  DEV_SEED: '期初录入',
  PLATE_INPUT: '投料记录',
  ROD_OUTPUT: '铜杆产出',
  ROD_HANDOVER: '铜杆交接',
  WIRE_OUTPUT: '铜丝产出',
  DELIVERY: '交付',
  ASSIGN: '归属转移',
  // 订单与计划侧实际写入的两个来源码（`InventoryOperations`）：手工入库是一张外购/补录
  // 入库单，订单交付是发货带出。原先没登记，价值明细里直接印出 `MANUAL_STOCK`、
  // `ORDER_DELIVERY` 这种内部代号——和 DEV_SEED 一样，比不显示还难读。
  MANUAL_STOCK: '手工入库',
  ORDER_DELIVERY: '订单交付',
};

/** 订单计费项类型。PUBLIC_FINISHED 的语义是「把成品成本带进这张单」，不是「未归属」。 */
export const COST_ITEM_LABELS: Record<string, string> = {
  ROD_ISSUE: '领用铜杆成本',
  WORKSHOP_ENERGY: '车间能源',
  // 2026-12-15 改叫「成品成本（含材料与加工）」：原先的「带入成品成本」是内部动作口吻，
  // 业务要看的是这笔钱是什么——成品账面成本，已含材料与加工，不是一笔额外的费。
  PUBLIC_FINISHED: '成品成本（含材料与加工）',
};

export const PRODUCTION_RESULT_LABELS: Record<string, string> = {
  PENDING: '生产中',
  NORMAL_COMPLETED: '正常完工',
  SHORTFALL_COMPLETED: '不足量完工',
  NO_PRODUCTION: '无需生产',
  COMPLETED: '已完工',
};

/**
 * 交付结果。后端只会写 {@code PENDING} 与 {@code FULL_DELIVERED} 两个值
 * （{@code InventoryOperations.deliver} 一次性足额交付），{@code PARTIAL}/{@code COMPLETED}
 * 是库里历史与既定口径的兜底，留着不会显示错。
 *
 * <p>2026-12-08 补 {@code FULL_DELIVERED}：之前漏了它，已交付的单子在页面上直接露出
 * 原始枚举「FULL_DELIVERED」。这份表以前没人发现缺项，是因为演示库里的订单从没交付过。</p>
 */
export const DELIVERY_RESULT_LABELS: Record<string, string> = {
  PENDING: '未交付',
  FULL_DELIVERED: '已足额交付',
  PARTIAL: '部分交付',
  COMPLETED: '已交付',
};

export const ACCOUNTING_STATE_LABELS: Record<string, string> = {
  PENDING: '待核算',
  COMPLETED: '已核算',
  INCOMPLETE: '存在缺失项',
};

/** 估算毛利为何不可展示。后端给的是码，这里只负责翻译，不改判定。 */
export const PROFIT_BLOCKED_LABELS: Record<string, string> = {
  CANCELLED: '订单已取消，保留历史实际，不计列估算毛利',
  COST_RUN_MISSING: '尚未核算：无可用核算运行',
  AMOUNT_UNCONFIRMED: '约定金额未确认',
  COST_INCOMPLETE: '必要成本仍缺项',
  PRODUCTION_NOT_COMPLETED: '生产尚未结束',
  UNKNOWN: '暂不可展示',
};

/** 成本运行状态。NOT_RUN 是「没跑过」，不是「跑失败」。 */
export const RUN_STATUS_LABELS: Record<string, string> = {
  NOT_RUN: '未运行',
  PENDING: '排队中',
  RUNNING: '执行中',
  COMPLETED: '已完成',
  INCOMPLETE: '已完成 · 存在缺失项',
  FAILED: '失败',
};

/** 运行是怎么起来的。本版只有手工重算，其余留给后续触发方式。 */
export const TRIGGER_TYPE_LABELS: Record<string, string> = {
  MANUAL_RECALCULATION: '手工重算',
};

/**
 * 缺项码的短名。
 *
 * <p>完整说明由后端随缺项一起给，但**输入快照里只存代码**（快照是历史记录，
 * 不该随文案改版而变），那份只能靠这张表翻。两者不可互相替代。</p>
 */
export const COST_MISSING_LABELS: Record<string, string> = {
  OPENING_COST_MISSING: '期初库存未登记金额',
  RECEIPT_AMOUNT_MISSING: '入库未登记金额',
  MATERIAL_AMOUNT_MISSING: '投料未录入金额',
  WORKSHOP1_ENERGY_MISSING: '车间一能源成本未归集',
  WORKSHOP2_ENERGY_MISSING: '车间二能源成本未分摊',
  ROD_COST_MISSING: '未找到铜杆领用成本',
  CORRECTION_COST_MISSING: '更正后缺成本依据',
  ORDER_ATTRIBUTION_MISSING: '领用未归属至订单',
  PUBLIC_POOL_NOT_TRACKED: '未归属订单的成品未单独记账',
  SOURCE_REVISION_NOT_TRACKED: '上游数据无修订标识',
  COST_CARRY_MISSING: '上游成本无法衔接',
  COST_RUN_MISSING: '尚未核算',
  QUANTITY_MISMATCH: '数量与库存余额不一致',
  DIRECT_OUTPUT_COST_NOT_COVERED: '成品已归属订单但缺入库成本',
};

/**
 * 缺项的展示文案。
 *
 * <p>页面上不再印 {@code PUBLIC_POOL_NOT_TRACKED} 这类英文代码：现场人员看不懂，
 * 还会以为是报错。优先用后端随附的中文说明，其次用本地短名兜底，代码只留在
 * {@code title} 里，需要追溯的人悬停即可看到。</p>
 */
export function missingText(code: string, message?: string | null): string {
  const text = message?.trim();
  if (text) return text;
  return COST_MISSING_LABELS[code] ?? '未登记的缺失项';
}

const numberFormat = new Intl.NumberFormat('zh-CN', {
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});

const unitFormat = new Intl.NumberFormat('zh-CN', {
  minimumFractionDigits: 2,
  maximumFractionDigits: 4,
});

/** 金额：两位小数 + 千分位；null 给「—」。 */
export function money(value: string | null): string {
  if (value == null) return '—';
  const parsed = Number(value);
  if (!Number.isFinite(parsed)) return value;
  return `¥${numberFormat.format(parsed)}`;
}

/** 吨数：三位小数，与接口口径一致。 */
export function ton(value: string | null): string {
  if (value == null) return '—';
  const parsed = Number(value);
  if (!Number.isFinite(parsed)) return value;
  return parsed.toLocaleString('zh-CN', {minimumFractionDigits: 3, maximumFractionDigits: 3});
}

/**
 * 均价：接口按 10 位小数给，页面显示 4 位就够读。
 * 完整值放 title，需要核对精度的人拿得到原值。
 */
export function unitCost(value: string | null): string {
  if (value == null) return '—';
  const parsed = Number(value);
  if (!Number.isFinite(parsed)) return value;
  return unitFormat.format(parsed);
}

export type ProfitTone = 'profit' | 'loss' | 'flat';

/**
 * 估算毛利的正负方向，用于选颜色。
 *
 * <p>算不出方向时给 {@code flat} 而不是 {@code profit}：调用方只在
 * {@code profitDisplayable} 为真时才会取色，这里兜底成中性色，避免把一个
 * 缺失值染成红或绿。</p>
 */
export function profitTone(value: string | null): ProfitTone {
  if (value == null) return 'flat';
  const parsed = Number(value);
  if (!Number.isFinite(parsed) || parsed === 0) return 'flat';
  return parsed > 0 ? 'profit' : 'loss';
}

/**
 * 估算毛利的正负要连箭头、文字、正负号一起说，不能只靠颜色——色弱用户和黑白打印都要读得懂。
 *
 * <p>颜色取中国口径：结余红、缺口绿，与股市涨跌一致，不采用欧美的红跌绿涨。</p>
 *
 * <p><strong>这里刻意不写「盈利 / 利润」。</strong>本页只计入材料与能源，人工、折旧、
 * 租金都没进成本，所以正数只是结算金额减掉这两项之后的结余，不是订单赚了多少。列名叫
 * 「估算毛利」已经限定了它是毛利，格子里的字就不必再强调一次，用「结余」比「盈利」少一层
 * 结论意味；负数同理用「缺口」而不写「亏损」。</p>
 */
export function profitText(value: string | null): string {
  if (value == null) return '—';
  const parsed = Number(value);
  if (!Number.isFinite(parsed)) return value;
  if (parsed === 0) return '— 持平 ¥0.00';
  const amount = money(String(Math.abs(parsed)));
  return parsed > 0 ? `↑ 结余 +${amount}` : `↓ 缺口 -${amount}`;
}

export function labelOf(dict: Record<string, string>, code: string | null): string {
  if (!code) return '—';
  return dict[code] ?? code;
}

const ENERGY_SHORT: Record<string, string> = {ELECTRICITY: '电', WATER: '水', GAS: '煤气'};
const WORKSHOP_SHORT: Record<string, string> = {'1': '车间一', '2': '车间二'};

/**
 * 订单计费项的来源标识是可追溯键，不是给人读的：
 * {@code ENERGY:2:2026-11-18:ELECTRICITY}、{@code ROD_ISSUE:9310}、{@code ALLOC:4}。
 * 原样显示等于让人去查库，这里翻成人话，原值放在 title 里备查。认不出的格式也不再
 * 把原始键印到界面上——那是内部编码，读者拿它做不了任何事。
 */
export function sourceKeyText(sourceKey: string): string {
  const energy = /^ENERGY:(\d+):(\d{4}-\d{2}-\d{2}):([A-Z_]+)$/.exec(sourceKey);
  if (energy) {
    // 日期已在左侧「日期」列写过，来源里不再重复一遍。
    return `${WORKSHOP_SHORT[energy[1]] ?? `车间 ${energy[1]}`} · ${ENERGY_SHORT[energy[3]] ?? energy[3]}`;
  }
  const rodIssue = /^ROD_ISSUE:(\d+)$/.exec(sourceKey);
  if (rodIssue) return `领杆流水 #${rodIssue[1]}`;
  const allocation = /^ALLOC:(\d+)$/.exec(sourceKey);
  if (allocation) return `成品归属 #${allocation[1]}`;
  const publicFinished = /^PUBLIC_FINISHED:(\d+)$/.exec(sourceKey);
  if (publicFinished) return `未归属成品 #${publicFinished[1]}`;
  return '其他来源';
}
