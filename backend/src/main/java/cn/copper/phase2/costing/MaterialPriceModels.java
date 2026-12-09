package cn.copper.phase2.costing;

import java.math.BigDecimal;
import java.util.List;

/**
 * 物料单价的接口模型。
 *
 * <p>价格与「按价估出来的库存价值」是两件事：这里只有价格，估值在 K01 里算。
 * 分开是因为价格是输入、可以人工维护；估值是派生值，必须每次按当时的数量重新算，
 * 不能存成一个会过期的数。</p>
 *
 * <p>价格只挂在<strong>具体物料</strong>上（{@code material_id}），不挂物料类型。铜丝按规格
 * 分成 Φ2.0、Φ2.6 等多件物料，类型级的一条价会被所有规格共用，新增规格就直接拿到
 * 别家的价。</p>
 *
 * <p><b>2026-12-09 去掉「铜市场参考价」这条估值基准</b>。原先另有一条
 * {@code material_id = NULL} 的纯铜基准价，既给未定价物料兜底，又乘出「按铜价估值」那一列。
 * 它有两条毛病：一是同一个「这些铜值多少」的问题在页面上出现了两个答案（表格一列 +
 * 上方的参考铜价试算），维护了基准价反而盖住试算；二是它让「按物料价估值」不再是
 * 「按这件物料自己的价估」——铜杆铜丝没自己的价时借铜板的价，差额列恒为零，看着像
 * 没有加工增值，实际是没定价。现在铜价只走「现场手输、按次试算」这一条路：铜价每天在变，
 * 存一条价只会在第二天变成错的数。</p>
 */
public final class MaterialPriceModels {

    /** 可以维护单价的实物物料类型。铜板、铜杆、不同规格的铜丝都是实际物料。 */
    public static final List<String> MATERIAL_TYPES = List.of(
            "COPPER_PLATE", "COPPER_ROD", "FINISHED_WIRE");

    private MaterialPriceModels() {
    }

    public static String labelOf(String materialType) {
        return switch (materialType == null ? "" : materialType) {
            case "COPPER_PLATE" -> "铜板";
            case "COPPER_ROD" -> "铜杆";
            case "FINISHED_WIRE" -> "铜丝";
            // 旧口径留下的类型码：表里还有历史行，名称仍要能显示，但不能再新增。
            case "COPPER_RAW" -> "铜市场参考价（旧口径，已停用）";
            default -> materialType;
        };
    }

    /** 一件可以维护单价的实体物料。规格单独给出，因为同名物料可能只有规格不同。 */
    public record PriceTarget(long materialId, String materialCode, String materialName,
                              String materialType, String materialTypeLabel, String specification) {
    }

    /** 一条价格记录。{@code current=false} 表示已被同日重录或更正替换，仅用于追溯。 */
    public record PriceItem(String priceId, Long materialId, String materialName,
                            String materialType, String materialTypeLabel, String specification,
                            String effectiveDate, BigDecimal unitPriceYuanPerTon, boolean current,
                            String supersedesPriceId, String reason, String operatorName,
                            String recordedAt, long version) {
    }

    /**
     * 某件物料在当日实际采用的价。
     *
     * <p>{@code unitPriceYuanPerTon} 为 null 表示这件物料<strong>还没人给它定过价</strong>——
     * 不是「价是 0」，也不是「借用别人的价」。铜杆、铜丝要各自维护，页面按「未维护单价」显示。</p>
     */
    public record CurrentPrice(Long materialId, String materialCode, String materialName,
                               String materialType, String materialTypeLabel, String specification,
                               BigDecimal unitPriceYuanPerTon, String effectiveDate) {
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
