package cn.copper.phase2.costing;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 成本模块共享的常量与格式化口径。
 *
 * <p>依据 {@code docs/api/生产能源成本接口清单.md} 第 4 节与
 * {@code docs/系统二-生产与能源统计-数据与计算设计.md} 第 6—7 节：</p>
 * <ul>
 *   <li>成本流水只表达<b>价值流转</b>，数量事实仍由 {@code p2_stock_movement} 维护；
 *       写成本台账不会产生第二份实际投料或产出。</li>
 *   <li>金额算不出就是 {@code null}，已知部分单列；不拿「电＋水」的和冒充完整成本。</li>
 * </ul>
 */
public final class CostModels {

    /** 吨数 3 位（与 V6 一致）。 */
    public static final int TON_SCALE = 3;
    /** 单价按 V6 定义 10 位。 */
    public static final int UNIT_COST_SCALE = 10;
    /** 金额按分。 */
    public static final int AMOUNT_SCALE = 2;

    /** 成本流水类型，白名单与 V6 的 CHECK 一致。 */
    public static final String ENTRY_OPENING = "OPENING";
    public static final String ENTRY_RECEIPT = "RECEIPT";
    public static final String ENTRY_ISSUE = "ISSUE";
    public static final String ENTRY_ASSIGN = "ASSIGN";
    public static final String ENTRY_RELEASE = "RELEASE";
    public static final String ENTRY_DELIVERY = "DELIVERY";
    public static final String ENTRY_CORRECTION = "CORRECTION";

    /** 订单计费项类型，白名单与 V6 的 CHECK 一致。 */
    public static final String ITEM_ROD_ISSUE = "ROD_ISSUE";
    public static final String ITEM_WORKSHOP_ENERGY = "WORKSHOP_ENERGY";
    public static final String ITEM_PUBLIC_FINISHED = "PUBLIC_FINISHED";

    /** 核算运行状态，与 V6 的 CHECK 一致。 */
    public static final String RUN_PENDING = "PENDING";
    public static final String RUN_RUNNING = "RUNNING";
    public static final String RUN_INCOMPLETE = "INCOMPLETE";
    public static final String RUN_COMPLETED = "COMPLETED";
    public static final String RUN_FAILED = "FAILED";

    /** 触发方式。本版只有人工受控补算，自动触发要等来源修订号落地。 */
    public static final String TRIGGER_MANUAL = "MANUAL_RECALCULATION";

    /** 算法版本：规则、舍入与口径变化时必须改这个值，避免跨版本比对。 */
    public static final String RULE_VERSION = "S2-COST-1.0";

    /** 物料池份额键：整个物料一个池，归属另由 order_id 表达。 */
    public static final String SHARE_POOL = "POOL";

    /**
     * 成本项里的「其中」还原额：车间一能源。
     *
     * <p>这笔钱已经在订单材料成本里（铜杆单价含能源），单独列出只为让订单能回答
     * 「我的成本里有多少是车间一的电水气」。它<b>不再计入合计</b>，否则与铜杆成本重复。</p>
     */
    public static final String RESTORED_WORKSHOP1_ENERGY = "WORKSHOP1_ENERGY";
    /** 还原规则：能源随铜杆成本按加权平均流转，不另起一套分摊。 */
    public static final String RESTORE_RULE_ENERGY_IN_MATERIAL = "ENERGY_IN_MATERIAL_COST";
    /** 还原规则版本。口径变化必须改这个值。 */
    public static final int RESTORE_RULE_VERSION = 1;

    /**
     * 订单成本按来源分账的规则名。
     *
     * <p>不是一个新的成本项，只是给已有金额贴来源：自产池含材料与能源，外购池只含采购价。
     * 与还原额一样写进批次快照，避免被当成一笔费用再加一遍。</p>
     */
    public static final String COST_ORIGIN_RULE = "COST_BY_MATERIAL_ORIGIN";

    /** 缺项码。 */
    /** 核算中途失败时写入的缺项：它表达「这次没算成」，不是「数据缺失」。 */
    public static final String CODE_INTERNAL_ERROR = "INTERNAL_ERROR";
    public static final String CODE_OPENING_COST_MISSING = "OPENING_COST_MISSING";
    public static final String CODE_RECEIPT_AMOUNT_MISSING = "RECEIPT_AMOUNT_MISSING";
    public static final String CODE_MATERIAL_AMOUNT_MISSING = "MATERIAL_AMOUNT_MISSING";
    public static final String CODE_WORKSHOP1_ENERGY_MISSING = "WORKSHOP1_ENERGY_MISSING";
    public static final String CODE_WORKSHOP2_ENERGY_MISSING = "WORKSHOP2_ENERGY_MISSING";
    public static final String CODE_ROD_COST_MISSING = "ROD_COST_MISSING";
    public static final String CODE_CORRECTION_COST_MISSING = "CORRECTION_COST_MISSING";
    public static final String CODE_ORDER_ATTRIBUTION_MISSING = "ORDER_ATTRIBUTION_MISSING";
    public static final String CODE_PUBLIC_POOL_NOT_TRACKED = "PUBLIC_POOL_NOT_TRACKED";
    public static final String CODE_SOURCE_REVISION_NOT_TRACKED = "SOURCE_REVISION_NOT_TRACKED";
    public static final String CODE_COST_CARRY_MISSING = "COST_CARRY_MISSING";
    /** 成品已直接归属订单，但找不到该次产出的入库估值（成本仍按归属重量带不进来）。 */
    public static final String CODE_DIRECT_OUTPUT_COST_NOT_COVERED = "DIRECT_OUTPUT_COST_NOT_COVERED";
    /**
     * 期初或调入的铜杆没有能源成本依据，其中含多少车间一能源无法还原。
     *
     * <p>与 {@code OPENING_COST_MISSING} 不同：那个说的是「连材料金额都没有」，成本整体算不出；
     * 这个只影响「成本里有多少是能源」这一个拆分口径，材料成本本身是完整可用的。
     * 所以它只挂在还原额上，绝不能让订单总成本因此变成缺失。</p>
     */
    public static final String CODE_ROD_ENERGY_BASIS_MISSING = "ROD_ENERGY_BASIS_MISSING";

    private CostModels() {
    }

    /** 金额统一 HALF_UP 到分；{@code null} 原样返回，缺就是缺。 */
    public static BigDecimal amount(BigDecimal value) {
        return value == null ? null : value.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    /** 接口输出用十进制字符串；缺项一律 {@code null}，不写 0 冒充。 */
    public static String money(BigDecimal value) {
        return value == null ? null : amount(value).toPlainString();
    }

    public static String ton(BigDecimal value) {
        return value == null ? null : value.setScale(TON_SCALE, RoundingMode.HALF_UP).toPlainString();
    }

    public static String unit(BigDecimal value) {
        return value == null ? null : value.setScale(UNIT_COST_SCALE, RoundingMode.HALF_UP).toPlainString();
    }

    /** 缺项输出为 {@code {code, message}}：只给码，页面只能显示英文；只给话，又没法按类处理。 */
    public static java.util.Map<String, Object> missing(String code) {
        java.util.Map<String, Object> item = new java.util.LinkedHashMap<>();
        item.put("code", code);
        item.put("message", message(code));
        return item;
    }

    /** 同一类缺项在不同订单上原因不同时（如未排产 vs 未归属），用这一条带具体说明。 */
    public static java.util.Map<String, Object> missing(String code, String specificMessage) {
        java.util.Map<String, Object> item = new java.util.LinkedHashMap<>();
        item.put("code", code);
        item.put("message", specificMessage == null || specificMessage.isBlank() ? message(code) : specificMessage);
        return item;
    }

    public static String message(String code) {
        return switch (code) {
            case CODE_INTERNAL_ERROR -> "本次核算中途出错，已撤销本次写入，未产生新的成本结果。请重试；"
                    + "若再次失败，请联系管理员查看服务日志。";
            case CODE_OPENING_COST_MISSING -> "期初库存仅有数量、未登记金额：请补登期初成本，否则无法计算单价。";
            case CODE_RECEIPT_AMOUNT_MISSING -> "本批入库仅有数量、未登记金额：请补登入库金额，否则无法计算单价。";
            case CODE_MATERIAL_AMOUNT_MISSING -> "本次投料未录入材料金额，入库成本仅包含已确认部分。";
            case CODE_WORKSHOP1_ENERGY_MISSING -> "车间一当日能源成本尚未归集，本次入库成本不完整。";
            case CODE_WORKSHOP2_ENERGY_MISSING -> "车间二当日能源成本尚未分摊至本次产出，本次入库成本不完整。";
            case CODE_ROD_COST_MISSING -> "本次称重未找到对应铜杆领用成本，该项成本未计入。";
            case CODE_CORRECTION_COST_MISSING -> "更正后未提供成本依据，估算毛利无法计算。";
            case CODE_ORDER_ATTRIBUTION_MISSING -> "本批领用未归属至具体订单，成本计入未分配部分。";
            case CODE_PUBLIC_POOL_NOT_TRACKED -> "未归属订单的成品未单独记账，其数量与单价均无法计算。";
            case CODE_SOURCE_REVISION_NOT_TRACKED -> "上游数据无修订标识，无法判断核算期间数据是否发生变更。";
            case CODE_COST_CARRY_MISSING -> "本批入库未找到对应产出或交接记录，价值无法衔接。";
            case CODE_DIRECT_OUTPUT_COST_NOT_COVERED ->
                    "成品成本已计入本订单，但未找到对应产出的入库成本；"
                            + "当前金额仅为已归集部分，非最终成本。";
            case CODE_ROD_ENERGY_BASIS_MISSING ->
                    "期初铜杆没有能源成本依据，其中含多少车间一能源无法还原；"
                            + "下方金额只包含已能追溯的部分，材料成本本身不受影响。";
            case "COST_RUN_MISSING" -> "尚未核算，成本与盈亏均无依据。";
            case "QUANTITY_MISMATCH" -> "期末数量与库存余额不一致，存在未处理的出入库单据，暂不计算单价。";
            case "CANCELLED" -> "订单已取消，保留已发生的实际与成本，不计列利润。";
            case "AMOUNT_UNCONFIRMED" -> "约定金额未确认，无法估算最终盈亏。";
            case "COST_INCOMPLETE" -> "材料、能源或价格未齐备，暂不计算总成本。";
            case "PRODUCTION_NOT_COMPLETED" -> "生产未结束，当前盈亏为过程估算值，非最终结果。";
            case "ORDER_COST_NOT_COVERED" -> "本次核算未为本订单生成成本明细：无可核算的领料或能源归属，不代表成本为零。";
            default -> code;
        };
    }
}
