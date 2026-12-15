package cn.copper.phase2.costing;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.common.ErrorCode;
import cn.copper.phase2.common.Json;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 成本查询服务（S2-K01 物料成本视图、K02 成本流水、K03 订单核算列表、K04 订单核算依据）。
 *
 * <p>四个接口都只读。当前结果取「最近一次已提交结果」的核算运行；执行中与失败的候选
 * 都不能当作当前结果。资料不齐时金额返回 {@code null} 并在缺项里说明，不拿已知部分
 * 冒充完整成本，也不把「跑完了」当成「算清了」。</p>
 */
@Service
public class CostQueryService {
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 200;

    private final CostRepository repo;
    private final MaterialPriceService prices;
    private final DataClock clock;

    public CostQueryService(CostRepository repo, MaterialPriceService prices, DataClock clock) {
        this.repo = repo;
        this.prices = prices;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- K01

    public Map<String, Object> stocks(Long materialId, String materialType, Integer page, Integer pageSize) {
        int pageValue = page == null || page < 1 ? 1 : page;
        int size = pageSize == null || pageSize < 1 ? DEFAULT_PAGE_SIZE
                : Math.min(pageSize, MAX_PAGE_SIZE);

        CostRepository.RunRow run = repo.latestPublishedRun().orElse(null);
        Map<Long, BigDecimal> reservations = repo.effectiveReservations();
        Map<Long, CostRepository.BalanceRow> balances = new LinkedHashMap<>();
        repo.balances().forEach(row -> balances.put(row.materialId(), row));
        Map<Long, CostRepository.MaterialValue> values = run == null
                ? Map.of() : repo.materialValues(run.costRunId());
        Map<Long, Map<String, Object>> snapshot = run == null
                ? Map.of() : snapshotByMaterial(run.inputSnapshot());

        // 按价估值只是「数量 × 该物料自己的维护单价」，与账面成本是两套数：
        // 账面来自成本流水（含铜料与能源），估值只回答「现在值多少」。两者并列给出，谁也不覆盖谁。
        LocalDate asOf = clock.today();
        List<MaterialPriceModels.CurrentPrice> materialPrices = prices.currentPrices(asOf);
        // 价格按物料（含规格）取，不按类型：铜丝不同规格各有各的价，
        // 用类型匹配会让 Φ2.0 拿到 Φ2.6 的数。
        Map<Long, MaterialPriceModels.CurrentPrice> priceByMaterial = new LinkedHashMap<>();
        materialPrices.forEach(price -> {
            if (price.materialId() != null && price.unitPriceYuanPerTon() != null) {
                priceByMaterial.put(price.materialId(), price);
            }
        });

        List<Map<String, Object>> items = new ArrayList<>();
        int matched = 0;
        for (CostRepository.MaterialRow material : repo.materials()) {
            if (materialId != null && material.materialId() != materialId) {
                continue;
            }
            if (materialType != null && !materialType.isBlank()
                    && !materialType.equalsIgnoreCase(material.type())) {
                continue;
            }
            matched++;
            if (matched <= (pageValue - 1) * size || items.size() >= size) {
                continue;
            }
            items.add(stockItem(material, balances.get(material.materialId()), reservations,
                    values.get(material.materialId()), snapshot.get(material.materialId()), run,
                    priceByMaterial.get(material.materialId())));
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("items", items);
        envelope.put("page", pageValue);
        envelope.put("pageSize", size);
        envelope.put("total", matched);
        envelope.put("costRun", runSummary(run));
        envelope.put("unitCostBasis", "MOVING_WEIGHTED_AVERAGE");
        envelope.put("asOfDate", asOf.toString());
        envelope.put("missingItems", run == null
                ? List.of(CostModels.missing(CODE_COST_RUN_MISSING_TEXT))
                : List.of());
        return envelope;
    }

    private static final String CODE_COST_RUN_MISSING_TEXT = "COST_RUN_MISSING";

    /**
     * 本单这次核算没有任何成本项时，说清缺的是哪一环。
     *
     * <p>只说「没有成本明细」等于没回答「缺什么」：未排产的去排产、排产未生产的等生产、
     * 生产了没归属的去归属、金额未确认的去确认——每条的前置动作都不一样，混成一句
     * 「成本待补齐」读者只能瞎猜。</p>
     */
    private Map<String, Object> orderCostNotCovered(CostRepository.OrderRow order) {
        if (!order.amountConfirmed()) {
            return CostModels.missing("ORDER_COST_NOT_COVERED",
                    "约定金额尚未确认：这张订单建单时没有勾选金额已确认，结算金额未知，无法与成本比较得出毛利。");
        }
        CostRepository.OrderFacts facts = repo.orderFacts(order.orderId());
        if (facts.plannedTasks() == 0) {
            return CostModels.missing("ORDER_COST_NOT_COVERED",
                    "本单尚未生成可核算的成本：还没有为它安排生产（无计划任务），因此没有领料与能源归属。"
                            + "请先在「订单与计划」排产。");
        }
        if (facts.completedTasks() == 0) {
            return CostModels.missing("ORDER_COST_NOT_COVERED",
                    "本单尚未生成可核算的成本：已排产但生产还没有产出——计划任务还没有完成，"
                            + "因此还没有领料与能源归属。");
        }
        if (facts.allocations() == 0) {
            return CostModels.missing("ORDER_COST_NOT_COVERED",
                    "本单尚未生成可核算的成本：产出已完成，但还没有成品归属到本单（或交付），"
                            + "请到「生产记录」完成订单归属。");
        }
        return CostModels.missing("ORDER_COST_NOT_COVERED",
                "本单尚未生成可核算的成本：虽有归属记录，但本次核算没有为它生成成本项。"
                        + "补齐后请重新核算。");
    }

    // ---------------------------------------------------------------- 账龄

    /**
     * 账龄提示的中文名与「为什么因此要重算」。按业务动作命名，不用表名：
     * 用户要看到的是「生产记录变了」「订单交付了」「电价调了」，而不是「库存流水」「能源价格」。
     */
    private static final Map<String, String> KIND_LABELS = Map.ofEntries(
            Map.entry("PRODUCTION_RECORD", "生产记录变动"),
            Map.entry("ORDER_DELIVERY", "订单交付"),
            Map.entry("STOCK_ADJUSTMENT", "库存手工调整"),
            Map.entry("OPENING_STOCK", "期初库存登记"),
            Map.entry("STOCK_OTHER", "其他库存变动"),
            Map.entry("METER_READING", "人工抄表"),
            Map.entry("ENERGY_PRICE", "能源价格调整"),
            Map.entry("FINISHED_ALLOCATION", "订单归属变更"),
            Map.entry("MATERIAL_PRICE", "材料单价调整"));

    private static final Map<String, String> KIND_CAUSES = Map.ofEntries(
            Map.entry("PRODUCTION_RECORD",
                    "产出、投料、铜杆交接、不合格回库或生产记录更正带来了新的库存流水，成本要按这些记录重算。"),
            Map.entry("ORDER_DELIVERY",
                    "订单已交付出库，交付出库按新成本重算后，订单盈亏才不是旧数。"),
            Map.entry("STOCK_ADJUSTMENT",
                    "外购入库、其他入库或其他出库，改变了库存数量与成本。"),
            Map.entry("OPENING_STOCK", "期初库存被登记或补录，这部分数量和成本需要计入。"),
            Map.entry("STOCK_OTHER", "另有库存流水变动，会影响成本。"),
            Map.entry("METER_READING", "人工抄表的实际用量会改变能源费用与分摊。"),
            Map.entry("ENERGY_PRICE", "能源价格已调整，按该价格分摊的能源成本需要按新价重算。"),
            Map.entry("FINISHED_ALLOCATION", "成品归属调整，决定成本落在哪张订单上，订单盈亏需要重算。"),
            Map.entry("MATERIAL_PRICE",
                    "材料价不参与核算，改价只影响库存价值的估值列，已核算的账不受影响。"));

    /** 能源价按能源种类说人话，避免只给一个「能源价格」的笼统名字。 */
    private static final Map<String, String> ENERGY_LABELS = Map.of(
            "ELECTRICITY", "电价调整",
            "WATER", "水价调整",
            "GAS", "燃气价调整",
            "COAL_GAS", "燃气价调整");

    private static final Map<String, String> ENERGY_CAUSES = Map.of(
            "ELECTRICITY", "电价已调整，按电量分摊的能源成本需要按新价重算。",
            "WATER", "水价已调整，按水量分摊的能源费用需要按新价重算。",
            "GAS", "燃气价已调整，按气量分摊的能源成本需要按新价重算。",
            "COAL_GAS", "燃气价已调整，按气量分摊的能源成本需要按新价重算。");

    private static String labelOf(String kind, String detail) {
        if ("ENERGY_PRICE".equals(kind)) {
            return ENERGY_LABELS.getOrDefault(detail == null ? "" : detail, "能源价格调整");
        }
        return KIND_LABELS.getOrDefault(kind, kind);
    }

    private static String causeOf(String kind, String detail) {
        if ("ENERGY_PRICE".equals(kind)) {
            return ENERGY_CAUSES.getOrDefault(detail == null ? "" : detail,
                    "能源价格已调整，按该价格分摊的能源成本需要按新价重算。");
        }
        return KIND_CAUSES.getOrDefault(kind, "该项数据发生变化，会影响已核算的成本。");
    }

    /**
     * 账龄：账上的结果还能不能代表库里的事实。
     *
     * <p>回答的是「改完之后账旧没旧」，而不是「有没有改过价」。两者差别很实际：
     * 改材料单价不动账（材料价不进成本流水，只乘估值列），若一并算作过期，
     * 重算完提示仍在，就成了永久误报——用户会以为重算没生效。</p>
     *
     * <p>所以只认真正进入核算的事实：生产记录、订单交付、库存手工调整、期初、人工抄表、
     * 能源价、订单归属。材料价单独放在 {@code ignored} 里并附原因，让「改了价但不用重算」
     * 这件事由页面说出口，而不是留给用户猜。</p>
     *
     * <p>每条都带 {@code cause}：不仅说「哪类数据动了」，还说「为什么这会让成本变旧」。
     * 判据用录入时刻而非业务日期，见 {@link CostRepository#staleness}。</p>
     */
    public Map<String, Object> staleness() {
        CostRepository.RunRow run = repo.latestPublishedRun().orElse(null);
        Map<String, Object> data = new LinkedHashMap<>();
        if (run == null || run.completedAt() == null) {
            // 从没算过，或算过却没留下完成时刻：都无法证明账是对的，一律按过期处理。
            data.put("stale", true);
            data.put("costRunId", run == null ? null : run.costRunId());
            data.put("costRunCompletedAt", null);
            data.put("changes", List.of());
            data.put("ignored", List.of());
            return data;
        }

        List<Map<String, Object>> changes = new ArrayList<>();
        List<Map<String, Object>> ignored = new ArrayList<>();
        for (CostRepository.StalenessRow row
                : repo.staleness(Timestamp.valueOf(run.completedAt().toLocalDateTime()))) {
            if (row.count() == 0) {
                continue;
            }
            String cause = causeOf(row.kind(), row.detail());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("kind", row.kind());
            entry.put("label", labelOf(row.kind(), row.detail()));
            entry.put("count", row.count());
            entry.put("latestAt", row.latestAt());
            entry.put("cause", cause);
            if ("MATERIAL_PRICE".equals(row.kind())) {
                entry.put("reason", cause);
                ignored.add(entry);
            } else {
                changes.add(entry);
            }
        }

        data.put("costRunId", run.costRunId());
        data.put("costRunCompletedAt", run.completedAt());
        data.put("changes", changes);
        data.put("ignored", ignored);
        data.put("stale", !changes.isEmpty());
        return data;
    }

    private Map<String, Object> stockItem(CostRepository.MaterialRow material,
                                          CostRepository.BalanceRow balance,
                                          Map<Long, BigDecimal> reservations,
                                          CostRepository.MaterialValue value,
                                          Map<String, Object> snapshot,
                                          CostRepository.RunRow run,
                                          MaterialPriceModels.CurrentPrice ownPrice) {
        BigDecimal physical = balance == null
                ? BigDecimal.ZERO.setScale(CostModels.TON_SCALE) : balance.physicalQuantityTon();
        BigDecimal reserved = reservations.getOrDefault(material.materialId(),
                BigDecimal.ZERO.setScale(CostModels.TON_SCALE));

        List<String> missing = new ArrayList<>();
        if (run == null) {
            missing.add(CODE_COST_RUN_MISSING_TEXT);
        }
        // 把该物料在本次运行里的缺项带出来：否则页面只看到「完整总额为 null」，
        // 却不知道为什么不可得。
        if (snapshot != null && snapshot.get("missingItems") instanceof List<?> codes) {
            for (Object code : codes) {
                missing.add(String.valueOf(code));
            }
        }
        BigDecimal knownValue = value == null
                ? BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE) : value.valueYuan();
        // 完整性看两处：成本流水里这一物料有没有缺项行，以及本次运行快照里该物料是否算完整。
        // 只看流水会把「快照判定不完整」的物料当成完整；只看快照则会和修正后的流水打架。
        boolean snapshotComplete = snapshot == null || !Boolean.FALSE.equals(snapshot.get("complete"));
        boolean complete = run != null && value != null && value.missingRows() == 0 && snapshotComplete;

        // 成本视图的实物量必须与余额账同源同值。不一致说明期间有待处理的数量事实，
        // 这时给均价只会把「数量差」藏进「单价」里。
        if (snapshot != null && snapshot.get("endQuantityTon") != null) {
            BigDecimal replayEnd = new BigDecimal(String.valueOf(snapshot.get("endQuantityTon")));
            if (replayEnd.compareTo(physical) != 0) {
                complete = false;
                missing.add("QUANTITY_MISMATCH");
            }
        }

        BigDecimal totalValue = complete ? knownValue : null;
        BigDecimal unitCost = complete && physical.signum() > 0
                ? knownValue.divide(physical, CostModels.UNIT_COST_SCALE, RoundingMode.HALF_UP)
                : null;

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("materialId", material.materialId());
        item.put("materialCode", material.code());
        item.put("materialName", material.name());
        item.put("materialType", material.type());
        item.put("specification", material.specification());
        item.put("physicalQuantityTon", CostModels.ton(physical));
        item.put("reservedQuantityTon", CostModels.ton(reserved));
        BigDecimal available = physical.subtract(reserved);
        item.put("availableQuantityTon", CostModels.ton(available));
        item.put("knownValueYuan", CostModels.money(knownValue));
        item.put("totalValueYuan", CostModels.money(totalValue));
        item.put("unitCostYuanPerTon", CostModels.unit(totalValue == null ? null : unitCost));
        item.put("knownOnly", !complete);
        item.put("costRunId", run == null ? null : run.costRunId());
        item.put("balanceVersion", balance == null ? 0L : balance.version());

        // 自由公共份额：实物量减有效预留后仍未归属任何订单的部分，按本物料统一均价折算价值。
        //
        // 口径依据：核算采用移动加权平均，同一物料内的单位成本唯一，因此自由份额的价值
        // ＝ 自由量 × 均价，与已归属份额的价值相加恰好等于总在库价值——既不重复也不遗漏。
        // 成品铜丝走同一口径：其规格就是物料本身，不存在「跨规格借用均价」的问题。
        //
        // 早期版本对 FINISHED_WIRE 直接返回 null 并报 PUBLIC_POOL_NOT_TRACKED，理由是缺少
        // 按规格独立记账的公共池台账。该缺项表达的是「未实现」，而非「数据缺失」，会让
        // 整个物料被判定为不完整；现改为按上述口径给出可复算的数值。
        // 若将来引入批次成本（FIFO / 指定批次），自由份额必须改从公共池台账取值，
        // 因为一个物料内会存在多个单位成本。
        //
        // 同时修正原先的对称性问题：数量取「实物 − 预留」，金额却取总的在库价值，
        // 只在 reserved = 0 时偶然相等；reserved > 0 时会把已归属部分的价值重复计入自由份额。
        BigDecimal freeQuantity = physical.subtract(reserved);
        if (freeQuantity.signum() < 0) {
            freeQuantity = BigDecimal.ZERO.setScale(CostModels.TON_SCALE);
        }
        BigDecimal freeValue = null;
        if (totalValue != null) {
            // 实物为 0 时自由份额就是明确的零，不是「不可得」——除以 0 才算不可得。
            freeValue = physical.signum() > 0
                    ? totalValue.multiply(freeQuantity)
                            .divide(physical, CostModels.AMOUNT_SCALE, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE);
        }
        item.put("freePublicQuantityTon", CostModels.ton(freeQuantity));
        item.put("freePublicValueYuan", CostModels.money(freeValue));
        item.put("freePublicUnitCostYuanPerTon", CostModels.unit(freeValue == null ? null : unitCost));

        // 按物料价估值：数量 × 该物料自己的维护单价。没维护过就没有金额——
        // 「不知道值多少」与「值 0 元」是两件事，也不能借铜板价顶上一个看起来合理的数：
        // 铜杆、铜丝与铜板不是同一件东西，借来的价会把加工增值抹平。
        if (ownPrice == null || ownPrice.unitPriceYuanPerTon() == null) {
            item.put("valuationPriceYuanPerTon", null);
            item.put("valuationEffectiveDate", null);
            item.put("estimatedTotalValueYuan", null);
            item.put("estimatedReservedValueYuan", null);
            item.put("estimatedAvailableValueYuan", null);
        } else {
            BigDecimal unitPrice = ownPrice.unitPriceYuanPerTon();
            item.put("valuationPriceYuanPerTon", CostModels.unit(unitPrice));
            item.put("valuationEffectiveDate", ownPrice.effectiveDate());
            item.put("estimatedTotalValueYuan", estimate(physical, unitPrice));
            item.put("estimatedReservedValueYuan", estimate(reserved, unitPrice));
            item.put("estimatedAvailableValueYuan", estimate(available, unitPrice));
        }
        item.put("missingItems", missing.stream().distinct().map(CostModels::missing).toList());
        return item;
    }

    /** 数量 × 单价，按分保留。数量为 0 时是明确的 0，不是「算不出来」。 */
    private static BigDecimal estimate(BigDecimal quantityTon, BigDecimal unitPrice) {
        return quantityTon.multiply(unitPrice).setScale(CostModels.AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    // ---------------------------------------------------------------- K02

    public Map<String, Object> stockLedger(Long costRunId, Long materialId, Long orderId,
                                           String entryType, String from, String to,
                                           Integer page, Integer pageSize) {
        int pageValue = page == null || page < 1 ? 1 : page;
        int size = pageSize == null || pageSize < 1 ? DEFAULT_PAGE_SIZE
                : Math.min(pageSize, MAX_PAGE_SIZE);
        Long runId = costRunId;
        if (runId == null) {
            runId = repo.latestPublishedRun().map(CostRepository.RunRow::costRunId).orElse(null);
        }
        if (runId == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("items", List.of());
            empty.put("page", pageValue);
            empty.put("pageSize", size);
            empty.put("total", 0);
            empty.put("costRunId", null);
            empty.put("missingItems", List.of(CostModels.missing(CODE_COST_RUN_MISSING_TEXT)));
            return empty;
        }

        LocalDate fromDate = parseDate("from", from);
        LocalDate toDate = parseDate("to", to);
        List<CostRepository.LedgerRow> rows = repo.ledger(runId, materialId, orderId, entryType,
                fromDate, toDate, size, (pageValue - 1) * size);
        long total = repo.countLedger(runId, materialId, orderId, entryType, fromDate, toDate);

        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (CostRepository.LedgerRow row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stockCostLedgerId", row.stockCostLedgerId());
            item.put("costRunId", row.costRunId());
            item.put("materialId", row.materialId());
            item.put("orderId", row.orderId());
            item.put("movementId", row.movementId());
            item.put("entryType", row.entryType());
            item.put("sourceType", row.sourceType());
            item.put("sourceId", row.sourceId());
            item.put("shareKey", row.shareKey());
            item.put("businessDate", row.businessDate().toString());
            item.put("quantityBasisTon", CostModels.ton(row.quantityBasisTon()));
            item.put("unitCostYuanPerTon", CostModels.unit(row.unitCostYuanPerTon()));
            item.put("costDeltaYuan", CostModels.money(row.costDeltaYuan()));
            List<String> missing = missingCodes(row.missingItems());
            item.put("missingItems", missing.stream().map(CostModels::missing).toList());
            item.put("missingReason", missing.isEmpty() ? null
                    : "本行金额只包含已知部分，完整金额待缺项补齐后重算。");
            items.add(item);
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("items", items);
        envelope.put("page", pageValue);
        envelope.put("pageSize", size);
        envelope.put("total", total);
        envelope.put("costRunId", runId);
        return envelope;
    }

    // ---------------------------------------------------------------- K03

    public Map<String, Object> orders(Long orderId, String accountingState, Integer page, Integer pageSize) {
        int pageValue = page == null || page < 1 ? 1 : page;
        int size = pageSize == null || pageSize < 1 ? DEFAULT_PAGE_SIZE
                : Math.min(pageSize, MAX_PAGE_SIZE);

        CostRepository.RunRow run = repo.latestPublishedRun().orElse(null);
        Map<Long, CostRepository.OrderCostTotal> totals = new LinkedHashMap<>();
        Set<Long> uncovered = Set.of();
        if (run != null) {
            repo.orderCostTotals(run.costRunId()).forEach(total -> totals.put(total.orderId(), total));
            uncovered = uncoveredOrders(run.costRunId());
        }
        List<CostRepository.OrderRow> rows = repo.orders(orderId, accountingState, size,
                (pageValue - 1) * size);
        long total = repo.countOrders(orderId, accountingState);

        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (CostRepository.OrderRow row : rows) {
            items.add(orderItem(row, totals.get(row.orderId()), run,
                    uncovered.contains(row.orderId())));
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("items", items);
        envelope.put("page", pageValue);
        envelope.put("pageSize", size);
        envelope.put("total", total);
        envelope.put("costRun", runSummary(run));
        envelope.put("calculationScope", "MATERIAL_AND_ENERGY_ONLY");
        return envelope;
    }

    private Map<String, Object> orderItem(CostRepository.OrderRow order,
                                          CostRepository.OrderCostTotal total,
                                          CostRepository.RunRow run,
                                          boolean directOutputUncovered) {
        BigDecimal amount = order.agreedAmountYuan() != null
                ? order.agreedAmountYuan() : order.contractAmountYuan();
        BigDecimal knownCost = total == null ? null : total.amountYuan();
        boolean amountReady = order.amountConfirmed() && order.agreedAmountYuan() != null;
        boolean cancelled = order.cancelledAt() != null;
        // 成品已直接归属、但原料成本没有计费项写入方时，已归集的金额只是「已知部分」。
        boolean costReady = total != null && total.missingCount() == 0 && !directOutputUncovered;
        BigDecimal totalCost = costReady ? total.amountYuan() : null;

        String blockedReason;
        if (cancelled) {
            blockedReason = "CANCELLED";
        } else if (run == null) {
            blockedReason = "COST_RUN_MISSING";
        } else if (!amountReady) {
            blockedReason = "AMOUNT_UNCONFIRMED";
        } else if (!costReady) {
            blockedReason = "COST_INCOMPLETE";
        } else if (!productionEnded(order.productionResult())) {
            blockedReason = "PRODUCTION_NOT_COMPLETED";
        } else {
            blockedReason = null;
        }
        boolean displayable = blockedReason == null;
        BigDecimal profit = displayable ? amount.subtract(totalCost) : null;

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("orderId", order.orderId());
        item.put("orderNo", order.orderNo());
        item.put("customerName", order.customerName());
        item.put("wireMaterialId", order.wireMaterialId());
        item.put("requiredQuantityTon", CostModels.ton(order.requiredQuantityTon()));
        item.put("dueDate", order.dueDate().toString());
        item.put("productionResult", order.productionResult());
        item.put("deliveryResult", order.deliveryResult());
        item.put("accountingState", order.accountingState());
        item.put("contractAmountYuan", CostModels.money(order.contractAmountYuan()));
        item.put("agreedAmountYuan", CostModels.money(order.agreedAmountYuan()));
        item.put("amountConfirmed", order.amountConfirmed());
        item.put("applicableAmountYuan", CostModels.money(amount));
        item.put("knownCostAmountYuan", CostModels.money(knownCost));
        item.put("totalCostAmountYuan", CostModels.money(totalCost));
        item.put("estimatedProfitYuan", CostModels.money(profit));
        item.put("profitDisplayable", displayable);
        item.put("profitBlockedReason", blockedReason);
        item.put("costItemCount", total == null ? 0 : total.itemCount());
        item.put("costRunId", run == null ? null : run.costRunId());
        item.put("version", order.version());
        List<Map<String, Object>> missingList = new ArrayList<>();
        if (!displayable) {
            missingList.add(CostModels.missing(blockedReason == null ? "UNKNOWN" : blockedReason));
        }
        if (directOutputUncovered) {
            missingList.add(CostModels.missing(CostModels.CODE_DIRECT_OUTPUT_COST_NOT_COVERED));
        }
        item.put("missingItems", missingList);
        return item;
    }

    /**
     * 本版订单计费项没有「成品直接归属」的写入方（接口清单 4.4）。有这类归属却没有
     * 成品原料类计费项的订单，成本是不完整的；K03/K04 都必须把这一点报出来。
     * 仓储未打桩时按空集合处理，不改变既有判定。
     */
    private Set<Long> uncoveredOrders(long costRunId) {
        // 查询侧给空集合 = 按全部订单判定：它回答「这一版账里有没有漏算的订单」，
        // 与「这次重算碰了哪几张单」无关。
        Set<Long> found = repo.ordersWithUncoveredDirectOutput(costRunId, List.of());
        return found == null ? Set.of() : found;
    }

    /**
     * 生产是否已结束。S2-R16 写入的是 {@code NORMAL_COMPLETED} / {@code SHORTFALL_COMPLETED}
     * （不足量结束也是结束），这里原先只认 {@code COMPLETED}，导致所有正常结束的订单都被判为
     * 「生产尚未结束」、利润永远不出现——按结果码集合判断，不按某一个字面量。
     */
    private static boolean productionEnded(String productionResult) {
        return switch (productionResult == null ? "" : productionResult) {
            case "NORMAL_COMPLETED", "SHORTFALL_COMPLETED", "NO_PRODUCTION", "COMPLETED" -> true;
            default -> false;
        };
    }

    // ---------------------------------------------------------------- K04

    public Map<String, Object> orderDetail(long orderId) {
        CostRepository.OrderRow order = repo.order(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "订单不存在。"));
        CostRepository.RunRow run = repo.latestPublishedRun().orElse(null);

        List<Map<String, Object>> items = new ArrayList<>();
        LinkedHashSet<String> missing = new LinkedHashSet<>();
        BigDecimal known = null;
        RestoredSnapshot restoredSnapshot = run == null
                ? new RestoredSnapshot(Map.of(), Map.of()) : restoredOf(run.inputSnapshot());
        Map<String, Map<String, Object>> restoredBySource = restoredSnapshot.bySource();
        BigDecimal restoredTotal = BigDecimal.ZERO;
        boolean restoredSeen = false;
        boolean restoredComplete = true;
        LinkedHashSet<String> restoredMissing = new LinkedHashSet<>();
        // 来源构成：自产材料 / 自产能源 / 外购成品 / 其他。它和成本合计是同一笔钱，
        // 只是按来源拆开——合计由成本项求和给出，这里绝不另加一遍。
        CostOriginSnapshot originSnapshot = run == null
                ? new CostOriginSnapshot(Map.of(), Map.of()) : originOf(run.inputSnapshot());
        Map<String, Map<String, Object>> originBySource = originSnapshot.bySource();
        BigDecimal originSelfMaterial = BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE);
        BigDecimal originSelfEnergy = BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE);
        BigDecimal originPurchased = BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE);
        BigDecimal originOther = BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE);
        boolean originSeen = false;
        boolean originComplete = true;
        LinkedHashSet<String> originMissing = new LinkedHashSet<>();
        if (run != null) {
            List<CostRepository.OrderItemRow> rows = repo.orderItems(run.costRunId(), orderId);
            for (CostRepository.OrderItemRow row : rows) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("orderCostItemId", row.orderCostItemId());
                item.put("itemType", row.itemType());
                item.put("sourceKey", row.sourceKey());
                item.put("businessDate", row.businessDate().toString());
                item.put("amountYuan", CostModels.money(row.amountYuan()));
                item.put("stockCostLedgerId", row.stockCostLedgerId());
                item.put("energyAllocationId", row.energyAllocationId());
                item.put("allocationWorkshopId", row.allocationWorkshopId());
                List<String> rowMissing = missingCodes(row.missingItems());
                item.put("missingItems", rowMissing.stream().map(CostModels::missing).toList());
                Map<String, Object> restored = restoredBySource.get(row.sourceKey());
                if (restored != null) {
                    item.put("restored", restoredBlock(restored));
                    BigDecimal energy = decimal(restored.get("energyYuan"));
                    if (energy != null) {
                        restoredTotal = restoredTotal.add(energy);
                        restoredSeen = true;
                    }
                    if (!Boolean.TRUE.equals(restored.get("complete"))) {
                        restoredComplete = false;
                        restoredMissing.addAll(strings(restored.get("missingItems")));
                    }
                } else if (CostModels.ITEM_ROD_ISSUE.equals(row.itemType())
                        || CostModels.ITEM_PUBLIC_FINISHED.equals(row.itemType())) {
                    // 这两类成本项里本来就含车间一能源。拆不出来不等于不含，
                    // 所以标成「未能完整还原」，而不是当作 0 元写出去。
                    restoredComplete = false;
                }
                Map<String, Object> origin = originBySource.get(row.sourceKey());
                if (origin != null) {
                    originSeen = true;
                    BigDecimal selfMaterial = decimal(origin.get("selfMaterialYuan"));
                    BigDecimal selfEnergy = decimal(origin.get("selfEnergyYuan"));
                    BigDecimal purchased = decimal(origin.get("purchasedYuan"));
                    BigDecimal other = decimal(origin.get("otherYuan"));
                    if (selfMaterial != null) {
                        originSelfMaterial = originSelfMaterial.add(selfMaterial);
                    }
                    if (selfEnergy != null) {
                        originSelfEnergy = originSelfEnergy.add(selfEnergy);
                    }
                    if (purchased != null) {
                        originPurchased = originPurchased.add(purchased);
                    }
                    if (other != null) {
                        originOther = originOther.add(other);
                    }
                    if (!Boolean.TRUE.equals(origin.get("complete")) || selfEnergy == null) {
                        originComplete = false;
                        originMissing.addAll(strings(origin.get("missingItems")));
                    }
                } else if (CostModels.ITEM_WORKSHOP_ENERGY.equals(row.itemType())
                        && row.amountYuan() != null) {
                    // 车间二能源直接归属订单，它本身就是一笔电水气费，没有材料与外购可拆，
                    // 所以核算快照不给它来源块。但「成本构成」必须把它算进来：漏掉它，自产
                    // 能源就少一块，构成合计比成本合计小，差额会被读成「钱算错了」。
                    // 口径上它 100% 是能源，不需要任何配比假设。
                    originSeen = true;
                    originSelfEnergy = originSelfEnergy.add(row.amountYuan());
                } else if (row.amountYuan() != null) {
                    // 有金额却没来源记录（发货对应的入库流水不在本批次范围内就是这样）：
                    // 这笔钱进了合计却拆不出来源。标成不完整，别让页面以为几行已经加平了。
                    originComplete = false;
                }
                items.add(item);
                if (row.amountYuan() != null) {
                    known = known == null ? row.amountYuan() : known.add(row.amountYuan());
                }
                missing.addAll(rowMissing);
            }
        }

        BigDecimal amount = order.agreedAmountYuan() != null
                ? order.agreedAmountYuan() : order.contractAmountYuan();
        boolean cancelled = order.cancelledAt() != null;
        if (run != null && uncoveredOrders(run.costRunId()).contains(orderId)) {
            missing.add(CostModels.CODE_DIRECT_OUTPUT_COST_NOT_COVERED);
        }
        BigDecimal totalCost = missing.isEmpty() && run != null ? known : null;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", order.orderId());
        data.put("orderNo", order.orderNo());
        data.put("customerName", order.customerName());
        data.put("wireMaterialId", order.wireMaterialId());
        data.put("requiredQuantityTon", CostModels.ton(order.requiredQuantityTon()));
        data.put("dueDate", order.dueDate().toString());
        data.put("productionResult", order.productionResult());
        data.put("deliveryResult", order.deliveryResult());
        data.put("accountingState", order.accountingState());
        data.put("cancelled", cancelled);
        // 这里必须用允许 null 的映射：约定金额未确认、完整成本缺项时，这些字段本来就该是 null，
        // 用 Map.of 会直接抛 NPE，把「如实返回缺项」变成「接口报错」。
        Map<String, Object> amountBlock = new LinkedHashMap<>();
        amountBlock.put("contractAmountYuan", CostModels.money(order.contractAmountYuan()));
        amountBlock.put("agreedAmountYuan", CostModels.money(order.agreedAmountYuan()));
        amountBlock.put("confirmed", order.amountConfirmed());
        amountBlock.put("applicableAmountYuan", CostModels.money(amount));
        data.put("amount", amountBlock);
        Map<String, Object> costBlock = new LinkedHashMap<>();
        costBlock.put("knownCostAmountYuan", CostModels.money(known));
        costBlock.put("totalCostAmountYuan", CostModels.money(totalCost));
        costBlock.put("costRunId", run == null ? null : run.costRunId());
        data.put("cost", costBlock);
        data.put("costItems", items);
        // 「其中：车间一能源」。它是成本项的组成部分，不再计入合计，
        // 所以单独一块下发，且不进 missingItems——进那里会让整单的「成本合计」变成缺失。
        if (restoredSeen) {
            Map<String, Object> restoredBlock = new LinkedHashMap<>();
            restoredBlock.put("code", CostModels.RESTORED_WORKSHOP1_ENERGY);
            restoredBlock.put("label", "车间一能源");
            restoredBlock.put("amountYuan", CostModels.money(restoredTotal));
            restoredBlock.put("complete", restoredComplete);
            restoredBlock.put("rule", restoredSnapshot.rule());
            restoredBlock.put("missingItems", restoredMissing.stream().map(CostModels::missing).toList());
            data.put("restoredCost", restoredBlock);
        } else {
            data.put("restoredCost", null);
        }
        // 成本构成与成本合计是同一笔钱的两个视角：合计回答「多少」，构成回答「这笔钱
        // 来自自产还是外购」。外购份额只含采购价，所以它永远不会出现在「自产能耗」里。
        if (originSeen) {
            Map<String, Object> composition = new LinkedHashMap<>();
            composition.put("selfMaterialYuan", CostModels.money(originSelfMaterial));
            composition.put("selfEnergyYuan", CostModels.money(originSelfEnergy));
            composition.put("purchasedYuan", CostModels.money(originPurchased));
            composition.put("otherYuan", CostModels.money(originOther));
            composition.put("totalYuan", CostModels.money(originSelfMaterial.add(originSelfEnergy)
                    .add(originPurchased).add(originOther)));
            composition.put("hasPurchased", originPurchased.signum() > 0);
            composition.put("complete", originComplete);
            composition.put("rule", originSnapshot.rule());
            composition.put("missingItems", originMissing.stream().map(CostModels::missing).toList());
            data.put("costComposition", composition);
        } else {
            data.put("costComposition", null);
        }
        List<Map<String, Object>> missingItems = new ArrayList<>();
        for (String code : missing) {
            missingItems.add(CostModels.missing(code));
        }
        if (run == null) {
            missingItems.add(CostModels.missing(CODE_COST_RUN_MISSING_TEXT));
        } else if (items.isEmpty()) {
            // 有运行但没有本单的成本项：不是「成本为零」，而是这单还没发生可核算的领料或能源归属。
            // 光说「没有成本明细」不回答「缺什么」：未确认金额的、未排产的、已排产未生产的、
            // 已生产未归属的，读者下一步要去做的事完全不同，这里按本单的事实说清楚。
            missingItems.add(orderCostNotCovered(order));
        }
        boolean notCoveredNotice = missingItems.stream()
                .anyMatch(item -> "ORDER_COST_NOT_COVERED".equals(item.get("code")));
        if (!missingItems.isEmpty() && !order.amountConfirmed() && !notCoveredNotice) {
            // 金额未确认也会让毛利出不来；只要这一单确实被某道门拦住，就让读者看到它。
            // 未生成成本项时，ORDER_COST_NOT_COVERED 的说明里已经先说了金额未确认，不再重复第二条。
            missingItems.add(CostModels.missing("AMOUNT_UNCONFIRMED"));
        }
        data.put("missingItems", missingItems);
        data.put("recalculationPending", totalCost == null);
        // 估算毛利与列表同一套判定，不在这里重新推一遍门禁：抽屉把它当主角显示，
        // 若这里自己算一个数，就可能与列表给出不一致的结论（列表说不可展示、抽屉却给出金额）。
        // 直接复用 orderItem 的判定，保证同一单在两个位置读到的结论一致。
        CostRepository.OrderCostTotal pnlTotal = run == null ? null
                : repo.orderCostTotals(run.costRunId()).stream()
                    .filter(row -> row.orderId() != null && row.orderId() == orderId)
                    .findFirst().orElse(null);
        Map<String, Object> pnl = orderItem(order, pnlTotal, run,
                run != null && uncoveredOrders(run.costRunId()).contains(orderId));
        data.put("estimatedProfitYuan", pnl.get("estimatedProfitYuan"));
        data.put("profitDisplayable", pnl.get("profitDisplayable"));
        data.put("profitBlockedReason", pnl.get("profitBlockedReason"));
        data.put("calculationScope", "MATERIAL_AND_ENERGY_ONLY");
        // 详情页「去生产记录补登」定位：最早一条未完成计划任务的日期与车间；没有计划时为 null。
        // orderFacts 在只测成本项拼装的单测里可能未打桩（mock 返回 null），这里不能因此报错。
        CostRepository.OrderFacts pendingFacts = repo.orderFacts(orderId);
        data.put("firstPendingProductionDate",
                pendingFacts == null || pendingFacts.firstPendingDate() == null
                        ? null : pendingFacts.firstPendingDate().toString());
        data.put("firstPendingWorkshopId",
                pendingFacts == null || pendingFacts.firstPendingWorkshop() == null
                        ? null : String.valueOf(pendingFacts.firstPendingWorkshop()));
        data.put("version", order.version());
        return data;
    }

    // ---------------------------------------------------------------- K08

    /**
     * 车间一能源的去向：投入的一笔钱，最后进了订单、留在铜杆、留在铜丝，还是在制。
     *
     * <p>不带批次参数时看最近一次已提交的核算，与 K01/K03 的「当前运行」同一个口径，
     * 不会出现「库存看的是 30 次、去向看的是 28 次」这种对不上的情况。</p>
     *
     * <p>没有去向快照时明确返回 {@code available=false} 与原因，不返回一组 0——
     * 那会被读成「一分钱能源都没投入」。</p>
     */
    public Map<String, Object> energyPool(Long costRunId) {
        CostRepository.RunRow run = costRunId == null
                ? repo.latestPublishedRun().orElse(null)
                : repo.run(costRunId).orElseThrow(
                        () -> new BusinessException(ErrorCode.NOT_FOUND, "核算批次不存在。"));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("costRunId", run == null ? null : String.valueOf(run.costRunId()));
        data.put("status", run == null ? "NOT_RUN" : run.status());
        data.put("completedAt", run == null ? null : run.completedAt());

        Object parsed = run == null ? null : parseJson(run.inputSnapshot());
        Map<String, Object> pool = parsed instanceof Map<?, ?> snapshot
                && snapshot.get("workshop1EnergyPool") instanceof Map<?, ?> raw
                ? asMap(raw) : null;
        if (pool == null) {
            data.put("available", false);
            data.put("reason", run == null ? "COST_RUN_MISSING" : "COST_RUN_WITHOUT_ENERGY_POOL");
            return data;
        }

        data.put("available", true);
        data.put("rule", pool.get("rule") instanceof Map<?, ?> rule ? asMap(rule) : null);
        for (String field : List.of("investedYuan", "toOrdersYuan", "inRodStockYuan",
                "inWireStockYuan", "inProgressYuan", "differenceYuan")) {
            data.put(field, pool.get(field) == null ? null : String.valueOf(pool.get(field)));
        }
        data.put("complete", Boolean.TRUE.equals(pool.get("complete")));
        data.put("missingItems", strings(pool.get("missingItems")).stream()
                .map(CostModels::missing).toList());
        Object difference = pool.get("differenceYuan");
        data.put("balanced", difference != null
                && new BigDecimal(String.valueOf(difference)).signum() == 0);
        return data;
    }

    // ---------------------------------------------------------------- 工具

    private Map<String, Object> runSummary(CostRepository.RunRow run) {
        if (run == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("costRunId", null);
            empty.put("status", "NOT_RUN");
            empty.put("ruleVersion", null);
            empty.put("completedAt", null);
            return empty;
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("costRunId", run.costRunId());
        summary.put("status", run.status());
        summary.put("ruleVersion", run.ruleVersion());
        summary.put("completedAt", run.completedAt());
        return summary;
    }

    private Map<Long, Map<String, Object>> snapshotByMaterial(String inputSnapshot) {
        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        Object parsed = parseJson(inputSnapshot);
        if (!(parsed instanceof Map<?, ?> map) || !(map.get("materials") instanceof List<?> list)) {
            return result;
        }
        for (Object raw : list) {
            if (raw instanceof Map<?, ?> item && item.get("materialId") != null) {
                Map<String, Object> value = new LinkedHashMap<>();
                item.forEach((key, entry) -> value.put(String.valueOf(key), entry));
                result.put(Long.parseLong(String.valueOf(item.get("materialId"))), value);
            }
        }
        return result;
    }

    /** 还原额按成本项来源键索引；规则单独拿出来，供页面说明「这个数怎么来的」。 */
    private record RestoredSnapshot(Map<String, Object> rule, Map<String, Map<String, Object>> bySource) {
    }

    /** 来源构成同样按成本项来源键索引，与还原额共用一副键，页面才能按行对上。 */
    private record CostOriginSnapshot(Map<String, Object> rule, Map<String, Map<String, Object>> bySource) {
    }

    private static CostOriginSnapshot originOf(String inputSnapshot) {
        Object parsed = parseJson(inputSnapshot);
        if (!(parsed instanceof Map<?, ?> snapshot)
                || !(snapshot.get("costOrigin") instanceof Map<?, ?> block)) {
            return new CostOriginSnapshot(Map.of(), Map.of());
        }
        Map<String, Object> rule = block.get("rule") instanceof Map<?, ?> raw
                ? asMap(raw) : Map.of();
        Map<String, Map<String, Object>> bySource = new LinkedHashMap<>();
        if (block.get("items") instanceof List<?> items) {
            for (Object raw : items) {
                if (raw instanceof Map<?, ?> item && item.get("sourceKey") != null) {
                    bySource.put(String.valueOf(item.get("sourceKey")), asMap(item));
                }
            }
        }
        return new CostOriginSnapshot(rule, bySource);
    }

    private static RestoredSnapshot restoredOf(String inputSnapshot) {
        Object parsed = parseJson(inputSnapshot);
        if (!(parsed instanceof Map<?, ?> snapshot)
                || !(snapshot.get("restoredCost") instanceof Map<?, ?> block)) {
            return new RestoredSnapshot(Map.of(), Map.of());
        }
        Map<String, Object> rule = block.get("rule") instanceof Map<?, ?> raw
                ? asMap(raw) : Map.of();
        Map<String, Map<String, Object>> bySource = new LinkedHashMap<>();
        if (block.get("items") instanceof List<?> items) {
            for (Object raw : items) {
                if (raw instanceof Map<?, ?> item && item.get("sourceKey") != null) {
                    bySource.put(String.valueOf(item.get("sourceKey")), asMap(item));
                }
            }
        }
        return new RestoredSnapshot(rule, bySource);
    }

    private static Map<String, Object> asMap(Map<?, ?> raw) {
        Map<String, Object> value = new LinkedHashMap<>();
        raw.forEach((key, entry) -> value.put(String.valueOf(key), entry));
        return value;
    }

    private static Map<String, Object> restoredBlock(Map<String, Object> restored) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("code", restored.get("code"));
        block.put("amountYuan", restored.get("energyYuan"));
        block.put("complete", restored.get("complete"));
        block.put("missingItems", strings(restored.get("missingItems")).stream()
                .map(CostModels::missing).toList());
        return block;
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException notNumeric) {
            return null;
        }
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object raw : list) {
            result.add(String.valueOf(raw));
        }
        return result;
    }

    private static List<String> missingCodes(String json) {        Object parsed = parseJson(json);
        if (!(parsed instanceof List<?> list)) {
            return List.of();
        }
        List<String> codes = new ArrayList<>(list.size());
        for (Object raw : list) {
            codes.add(String.valueOf(raw));
        }
        return codes;
    }

    private static Object parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return Json.MAPPER.readValue(json, Object.class);
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static LocalDate parseDate(String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException error) {
            throw BusinessException.invalid(field, "日期格式应为 YYYY-MM-DD：" + value);
        }
    }
}
