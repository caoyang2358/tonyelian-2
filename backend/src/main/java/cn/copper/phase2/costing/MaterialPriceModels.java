package cn.copper.phase2.costing;

import java.math.BigDecimal;
import java.util.List;

/**
 * 铜原材料单价的接口模型。
 *
 * <p>价格与「按铜价估出来的库存价值」是两件事：这里只有价格，估值在 K01 里算。
 * 分开是因为价格是输入、可以人工维护；估值是派生值，必须每次按当时的数量重新算，
 * 不能存成一个会过期的数。</p>
 *
 * <p>价格挂在<strong>具体物料</strong>上（{@code material_id}），不挂物料类型。铜丝按规格
 * 分成 Φ2.0、Φ2.6 等多件物料，类型级的一条价会被所有规格共用，新增规格就直接拿到
 * 别家的价。铜市场参考价（纯铜基准）不对应任何库存行，用 {@code materialId = null} 表示，
 * 只作估值基准。</p>
 */
public final class MaterialPriceModels {

    /** 实物物料类型。铜板、铜杆、不同规格的铜丝都是实际物料。 */
    public static final List<String> MATERIAL_TYPES = List.of(
            "COPPER_PLATE", "COPPER_ROD", "FINISHED_WIRE");

    /**
     * 铜原材料基准类型：不对应物料，只作「纯铜值多少」的估值基准。
     *
     * <p>与铜板分开维护，是因为铜板自己的价可能含加工或升贴水，而按铜价估值要的是
     * 纯铜的价——两者混成一条，「库存总价值」与「按铜价估值」的差额就不再是
     * 加工增值了。</p>
     */
    public static final String BASE_TYPE = "COPPER_RAW";

    /** 可写入价格表的类型：三种实物物料加纯铜基准。 */
    public static final List<String> PRICEABLE_TYPES = List.of(
            "COPPER_PLATE", "COPPER_ROD", "FINISHED_WIRE", "COPPER_RAW");

    private MaterialPriceModels() {
    }

    public static String labelOf(String materialType) {
        return switch (materialType == null ? "" : materialType) {
            case "COPPER_PLATE" -> "铜板";
            case "COPPER_ROD" -> "铜杆";
            case "FINISHED_WIRE" -> "铜丝";
            case "COPPER_RAW" -> "铜原材料";
            default -> materialType;
        };
    }

    /** 一件可以维护单价的实体物料。规格单独给出，因为同名物料可能只有规格不同。 */
    public record PriceTarget(long materialId, String materialCode, String materialName,
                              String materialType, String materialTypeLabel, String specification) {
    }

    /** 一条价格记录。{@code current=false} 表示已被更正替换，仅用于追溯。 */
    public record PriceItem(String priceId, Long materialId, String materialName,
                            String materialType, String materialTypeLabel, String specification,
                            String effectiveDate, BigDecimal unitPriceYuanPerTon, boolean current,
                            String supersedesPriceId, String reason, String operatorName,
                            String recordedAt, long version) {
    }

    /**
     * 某件物料在当日实际采用的价。
     *
     * @param materialId   物料 ID；为 null 表示纯铜基准价本身
     * @param sourceMaterialType 这个价来自哪种物料。与 {@code materialType} 不同即表示回落
     * @param inherited    true 表示本物料未单独定价，借用铜原材料基准价估算
     */
    public record CurrentPrice(Long materialId, String materialCode, String materialName,
                               String materialType, String materialTypeLabel, String specification,
                               BigDecimal unitPriceYuanPerTon, String effectiveDate,
                               String sourceMaterialType, String sourceMaterialTypeLabel,
                               boolean inherited, String inheritedFromPriceId) {
    }

    public record PricePage(List<PriceItem> items, int page, int pageSize, long total,
                            String asOfDate, List<CurrentPrice> currentPrices,
                            boolean anyPriceMaintained) {
    }

    public record PriceWriteResult(String priceId, long version, Long materialId,
                                   String materialName, String materialType,
                                   String materialTypeLabel, String effectiveDate,
                                   BigDecimal unitPriceYuanPerTon, String affectedFrom,
                                   String affectedTo, String supersedesPriceId) {
    }
}
