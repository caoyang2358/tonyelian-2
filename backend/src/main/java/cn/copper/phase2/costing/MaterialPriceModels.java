package cn.copper.phase2.costing;

import java.math.BigDecimal;
import java.util.List;

/**
 * 铜原材料单价的接口模型。
 *
 * <p>价格与「按铜价估出来的库存价值」是两件事：这里只有价格，估值在 K01 里算。
 * 分开是因为价格是输入、可以人工维护；估值是派生值，必须每次按当时的数量重新算，
 * 不能存成一个会过期的数。</p>
 */
public final class MaterialPriceModels {

    /** 可定价的物料类型。与 p2_material_price 的 CHECK 约束同口径。 */
    public static final List<String> PRICEABLE_TYPES = List.of("COPPER_PLATE", "COPPER_ROD", "FINISHED_WIRE");

    /** 铜原材料基准类型：其他类型没单独定价时回落到它的价。 */
    public static final String BASE_TYPE = "COPPER_PLATE";

    private MaterialPriceModels() {
    }

    public static String labelOf(String materialType) {
        return switch (materialType == null ? "" : materialType) {
            case "COPPER_PLATE" -> "铜板";
            case "COPPER_ROD" -> "铜杆";
            case "FINISHED_WIRE" -> "铜丝";
            default -> materialType;
        };
    }

    /** 一条价格记录。{@code current=false} 表示已被更正替换，仅用于追溯。 */
    public record PriceItem(String priceId, String materialType, String materialTypeLabel,
                            String effectiveDate, BigDecimal unitPriceYuanPerTon, boolean current,
                            String supersedesPriceId, String reason, String operatorName,
                            String recordedAt, long version) {
    }

    /**
     * 某个物料在当日实际采用的价。
     *
     * @param sourceMaterialType 这个价来自哪种物料。与 {@code materialType} 不同即表示回落
     * @param inherited          true 表示本类型未单独定价，借用铜板价估算
     */
    public record CurrentPrice(String materialType, String materialTypeLabel,
                               BigDecimal unitPriceYuanPerTon, String effectiveDate,
                               String sourceMaterialType, String sourceMaterialTypeLabel,
                               boolean inherited) {
    }

    public record PricePage(List<PriceItem> items, int page, int pageSize, long total,
                            String asOfDate, List<CurrentPrice> currentPrices,
                            boolean anyPriceMaintained) {
    }

    public record PriceWriteResult(String priceId, long version, String materialType,
                                   String materialTypeLabel, String effectiveDate,
                                   BigDecimal unitPriceYuanPerTon, String affectedFrom,
                                   String affectedTo, String supersedesPriceId) {
    }
}
