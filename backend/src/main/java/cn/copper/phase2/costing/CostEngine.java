package cn.copper.phase2.costing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 成本回放引擎：把数量事实翻译成计价事件，回放出成本流水与订单计费项。
 *
 * <p><b>纯函数</b>：输入是已经读好的事实（流水、产出、投料、交接），输出是待写入的
 * 台账草稿。不查库、不写库，因此可以直接用构造数据单测「一次投料多次产出」「材料金额
 * 已知而能源待补」这些规则，而不必先造一整套库存。</p>
 *
 * <p>物料按 <b>铜板 → 铜杆 → 铜丝</b> 的顺序回放：铜丝入库成本引用铜杆交出成本，
 * 顺序反过来就取不到上一段的结果。同一物料内部按（实际日，流水号）排序——这是设计
 * 文档 6.2 的 {@code RECORDED_ORDER} 口径，不跨表拿 ID 比时间。</p>
 */
public final class CostEngine {

    /** 物料类型对应的回放位置。 */
    public enum Kind { PLATE, ROD, WIRE, OTHER }

    public record Material(long materialId, String code, String name, String type, String specification) {
        public Kind kind() {
            return switch (type) {
                case "COPPER_PLATE" -> Kind.PLATE;
                case "COPPER_ROD" -> Kind.ROD;
                case "FINISHED_WIRE" -> Kind.WIRE;
                default -> Kind.OTHER;
            };
        }
    }

    /**
     * 一条数量事实。金额默认不在这里——它由成本规则推导；
     * {@code costAmountYuan} 只用于期初与到货：这两类没有上游依据，金额必须由库存登记提供。
     */
    public record Movement(long movementId, long materialId, Long orderId, Long taskId,
                           String movementType, String sourceType, String sourceId,
                           LocalDate businessDate, BigDecimal quantityDelta, Long correctsMovementId,
                           BigDecimal costAmountYuan) {
    }

    /** 铜丝称重引用的领杆份额。 */
    public record RodUseRef(long handoverId, BigDecimal sentQuantityTon) {
    }

    /** 一次合格产出；{@code groupKey} 把「一次投料多次产出」圈在一起。 */
    public record OutputFact(long outputId, long materialId, Long taskId, String groupKey,
                             LocalDate actualDate, BigDecimal qualifiedTon, String recordType,
                             long movementId, List<RodUseRef> rodRefs) {
    }

    /** 一次铜板投料。金额可空——现场常常先录数量、金额后补。 */
    public record PlateInputFact(Long taskId, String groupKey, LocalDate actualDate, BigDecimal amountYuan) {
    }

    /** 一次领杆交接：铜杆出库流水号用于取该笔交出的上游成本。 */
    public record HandoverFact(long handoverId, long movementId, BigDecimal sentQuantityTon) {
    }

    /**
     * 已落库的能源分摊。目标类型决定去向：{@code ROD_STOCK} 进对应产出的铜杆入库成本，
     * {@code ORDER} 成为该订单的车间能源计费项。金额可能为 null（消耗或单价不完整），
     * 此时按缺项处理，不当 0。
     *
     * <p>{@code allocationId} 是分摊行主键。订单计费项必须回指它——表上有一条 CHECK：
     * {@code WORKSHOP_ENERGY} 行只允许有分摊行引用、不允许有成本流水引用。</p>
     */
    public record EnergyFact(long allocationId, long workshopId, LocalDate actualDate, String energyType,
                             String targetType, Long orderId, Long outputId,
                             BigDecimal qualifiedQuantityTon, BigDecimal amountYuan) {
    }

    public record Inputs(List<Material> materials, List<Movement> movements, List<OutputFact> outputs,
                         List<PlateInputFact> plateInputs, List<HandoverFact> handovers,
                         List<EnergyFact> energyAllocations) {
    }

    /**
     * 成品直接归属订单。
     *
     * <p>成本口径：该次产出入库成本 × （归属重量 ÷ 该次合格量）。与验收文档第 4 节
     * 「同次合格 10 吨、总成本 60 万，A 归属 8 吨、公共 2 吨 → A 48 万、公共 12 万」一致。
     * 归属只是成本份额的转移，不再产生一次实物入库。</p>
     *
     * @param allocatedTon 有效归属量（已扣除释放回公共的部分）
     */
    public record FinishedAllocationFact(long allocationId, long orderId, long materialId,
                                         long outputId, BigDecimal allocatedTon, Long deliveryMovementId) {
        public FinishedAllocationFact(long allocationId, long orderId, long materialId,
                                      long outputId, BigDecimal allocatedTon) {
            this(allocationId, orderId, materialId, outputId, allocatedTon, null);
        }
    }

    /** 一次铜丝产出入库的估值结果，用于按归属重量拆成本。 */
    private record WireReceipt(long movementId, LocalDate businessDate, BigDecimal quantityTon,
                               BigDecimal costYuan, boolean complete, List<String> missingItems,
                               /** 这份入库成本里含多少车间一能源；链条断了就是 null，不补 0。 */
                               BigDecimal energyYuan, boolean energyComplete,
                               List<String> energyMissingItems) {
    }

    /**
     * 成本项里的「其中」还原额。
     *
     * <p>它<b>不是</b>一笔新的费用：金额已经包含在所属成本项里，单独列出来只为回答
     * 「这项成本里有多少是车间一的电水气」。所以它永远不参与合计，也不写进
     * {@code p2_order_cost_item}——那样会被当成本项再加一遍。</p>
     *
     * @param complete 整条流转链都有依据时为 true；期初铜杆没有能源依据时为 false，
     *                 此时 {@code amountYuan} 只是已知部分
     */
    public record RestoredCost(String code, BigDecimal amountYuan, boolean complete,
                               List<String> missingItems) {
    }

    /**
     * 车间一能源池的去向。投入的一笔能源只能落在四个地方之一，加起来必须等于投入。
     *
     * <p>为什么要专门算这个：车间一的能源不进订单成本项，只在成本项里以「其中」的形式出现，
     * 于是「这些钱到底去哪了」只能靠一条链自己走一遍。四个去向各有独立的算法来源——
     * 进订单读订单草稿的还原额，铜杆在库读影子流水的入减出，铜丝在库读铜丝入库能源减已归属，
     * 在制是领用能源减（形成铜丝的 + 直接进订单的）。任何一项算不出来就把 {@code complete}
     * 置否，<b>不用差额去凑</b>：凑出来的 0 比一个诚实的缺项危险得多。</p>
     *
     * @param investedYuan  铜杆产出入库带进来的车间一能源合计（池子的进水口）
     * @param toOrdersYuan  已随领用或成品归属进入订单的能源
     * @param inRodStockYuan 仍在铜杆库存里的能源
     * @param inWireStockYuan 仍在铜丝库存里的能源（含未归属订单的公共份额）
     * @param inProgressYuan 已领用但既没形成铜丝入库、也没直接进订单的部分（在制）
     * @param differenceYuan 投入减四去向。正常情况下应为 0.00；不为 0 说明链条有缺口，
     *                       此时给数而不隐藏，让人能顺着查
     */
    public record EnergyPool(BigDecimal investedYuan, BigDecimal toOrdersYuan,
                             BigDecimal inRodStockYuan, BigDecimal inWireStockYuan,
                             BigDecimal inProgressYuan, BigDecimal differenceYuan,
                             boolean complete, List<String> missingItems) {
    }

    /**
     * 待写入的一行成本流水。
     *
     * @param costDeltaYuan 本行计入库存价值的金额，有符号：入库为正、出库为负。
     *                      成本不完整时写<b>已知部分</b>，由 {@code missingItems} 说明还缺什么，
     *                      这样「已知在库价值」才有依据，而不是一律为 0。
     * @param unitCostYuanPerTon 成本完整时才给；不完整时留空，不用已知部分除以全量冒充均价。
     */
    public record LedgerDraft(long materialId, Long orderId, Long movementId, String entryType,
                              String sourceType, long sourceId, LocalDate businessDate,
                              BigDecimal quantityTon, BigDecimal unitCostYuanPerTon,
                              BigDecimal costDeltaYuan, List<String> missingItems) {
    }

    /**
     * 一笔订单成本按<b>实际材料来源</b>的构成。
     *
     * <p>会议口径：自行生产的按投入材料历史成本加能源，外购成品只按采购成本、不摊生产能耗，
     * 两者混合时分别统计。来源不是用来「解释」金额的注释，而是金额本身的拆法：
     * 自产池的入库金额里含能源，外购池只含采购价，出库时各池按自己的均价带出，互不摊。</p>
     *
     * <p>各项均为正的成本金额；{@code selfEnergyYuan} 为 {@code null} 表示这条链缺能源依据，
     * 此时 {@code complete=false}，材料与采购金额仍如实给出。</p>
     */
    public record CostOrigin(BigDecimal selfMaterialYuan, BigDecimal selfEnergyYuan,
                             BigDecimal purchasedYuan, BigDecimal otherYuan,
                             boolean complete, List<String> missingItems) {

        public static final CostOrigin EMPTY = new CostOrigin(
                BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE),
                BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE),
                BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE),
                BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE),
                true, List.of());

        public BigDecimal total() {
            return CostModels.amount(selfMaterialYuan
                    .add(selfEnergyYuan == null ? BigDecimal.ZERO : selfEnergyYuan)
                    .add(purchasedYuan).add(otherYuan));
        }

        /** 按归属比例拆一份构成；给了 {@code expectedTotal} 时补齐分位尾差，保证分项之和等于成本项金额。 */
        public CostOrigin scaled(BigDecimal ratio, BigDecimal expectedTotal) {
            BigDecimal material = CostModels.amount(selfMaterialYuan.multiply(ratio));
            BigDecimal energy = selfEnergyYuan == null ? null
                    : CostModels.amount(selfEnergyYuan.multiply(ratio));
            BigDecimal purchased = CostModels.amount(purchasedYuan.multiply(ratio));
            BigDecimal other = CostModels.amount(otherYuan.multiply(ratio));
            if (expectedTotal != null) {
                // 尾差是比例缩放留下的分位余数，不是「其他来源」的钱：补到占比最大的那一项，
                // 否则纯自产/纯外购的订单也会凭空多出一行「其他 ¥0.0x」，读起来像来历不明的成本。
                BigDecimal gap = expectedTotal.subtract(material)
                        .subtract(energy == null ? BigDecimal.ZERO : energy)
                        .subtract(purchased).subtract(other);
                if (gap.signum() != 0) {
                    if (material.signum() > 0) {
                        material = material.add(gap);
                    } else if (purchased.signum() > 0) {
                        purchased = purchased.add(gap);
                    } else if (energy != null && energy.signum() > 0) {
                        energy = energy.add(gap);
                    } else {
                        other = other.add(gap);
                    }
                }
            }
            return new CostOrigin(material, energy, purchased, other, complete, missingItems);
        }
    }

    /** 待写入的一行订单计费项；{@code movementId} 用来回填成本流水主键，能源项则回填分摊行主键。 */
    public record OrderDraft(long orderId, String itemType, String sourceKey, LocalDate businessDate,
                             Long movementId, Long energyAllocationId, BigDecimal amountYuan,
                             List<String> missingItems, RestoredCost restored, CostOrigin origin) {

        /** 没有来源构成可拆的计费项，例如车间二能源本身就是能源费。 */
        public OrderDraft(long orderId, String itemType, String sourceKey, LocalDate businessDate,
                          Long movementId, Long energyAllocationId, BigDecimal amountYuan,
                          List<String> missingItems, RestoredCost restored) {
            this(orderId, itemType, sourceKey, businessDate, movementId, energyAllocationId,
                    amountYuan, missingItems, restored, null);
        }

        /** 没有「其中」可拆、也没有来源构成的计费项。 */
        public OrderDraft(long orderId, String itemType, String sourceKey, LocalDate businessDate,
                          Long movementId, Long energyAllocationId, BigDecimal amountYuan,
                          List<String> missingItems) {
            this(orderId, itemType, sourceKey, businessDate, movementId, energyAllocationId,
                    amountYuan, missingItems, null, null);
        }
    }

    public record MaterialResult(long materialId, StockValuation.Result result, List<LedgerDraft> ledger,
                                 boolean complete, List<String> missingItems) {
    }

    public record Outcome(List<MaterialResult> materials, List<OrderDraft> orders,
                          List<String> missingItems, boolean complete,
                          /** 车间一能源去向；本批次没有铜杆与铜丝时为空。 */
                          EnergyPool energyPool) {
    }

    private CostEngine() {
    }

    public static Outcome replay(Inputs inputs) {
        return replay(inputs, List.of());
    }

    /**
     * @param finishedAllocations 成品直接归属事实；为空时不生成 {@code PUBLIC_FINISHED} 计费项，
     *                            由查询侧按 {@code DIRECT_OUTPUT_COST_NOT_COVERED} 报缺项。
     */
    public static Outcome replay(Inputs inputs, List<FinishedAllocationFact> finishedAllocations) {
        Map<Long, Material> materials = new LinkedHashMap<>();
        inputs.materials().forEach(material -> materials.put(material.materialId(), material));

        Map<Long, List<Movement>> byMaterial = new HashMap<>();
        for (Movement movement : inputs.movements()) {
            byMaterial.computeIfAbsent(movement.materialId(), key -> new ArrayList<>()).add(movement);
        }
        List<Long> order = new ArrayList<>(byMaterial.keySet());
        order.sort(Comparator
                .comparingInt((Long id) -> materialRank(materials.get(id)))
                .thenComparingLong(Long::longValue));

        Map<Long, OutputFact> outputByMovement = new HashMap<>();
        inputs.outputs().forEach(output -> outputByMovement.put(output.movementId(), output));
        Map<Long, HandoverFact> handoverById = new HashMap<>();
        inputs.handovers().forEach(handover -> handoverById.put(handover.handoverId(), handover));

        GroupAllocation groups = GroupAllocation.of(inputs);

        // 能源分摊按目标归位：产出入库那一批是车间一的制造费用，订单那一批是车间二的。
        // 车间二还要知道当日产出总量，才能把能源摊到每次铜丝入库上。
        Map<Long, BigDecimal> rodEnergyByOutput = new HashMap<>();
        Map<LocalDate, BigDecimal> wireEnergyByDate = new HashMap<>();
        Map<LocalDate, BigDecimal> wireQuantityByDate = new HashMap<>();
        for (EnergyFact fact : inputs.energyAllocations()) {
            if ("ROD_STOCK".equals(fact.targetType()) && fact.outputId() != null
                    && fact.amountYuan() != null) {
                rodEnergyByOutput.merge(fact.outputId(), fact.amountYuan(), BigDecimal::add);
            } else if (("ORDER".equals(fact.targetType()) || "PUBLIC_FINISHED".equals(fact.targetType()))
                    && fact.amountYuan() != null) {
                wireEnergyByDate.merge(fact.actualDate(), fact.amountYuan(), BigDecimal::add);
            }
        }
        for (OutputFact output : inputs.outputs()) {
            Material material = materials.get(output.materialId());
            if (material != null && material.kind() == Kind.WIRE && output.qualifiedTon() != null) {
                wireQuantityByDate.merge(output.actualDate(), output.qualifiedTon(), BigDecimal::add);
            }
        }

        Map<Long, BigDecimal> rodUnitCostByMovement = new HashMap<>();
        // 车间一能源的「影子流水」：同一批数量、只记能源那一部分，单独再回放一次。
        // 这样铜杆每吨含多少能源费，直接由同一套加权均价规则算出，不用写第二套算法。
        Map<Long, BigDecimal> rodEnergyUnitByMovement = new HashMap<>();
        Map<Long, BigDecimal> rodEnergyAmountByMovement = new HashMap<>();
        boolean rodEnergyComplete = true;
        List<String> rodEnergyMissing = List.of();

        // 能源池的进水与出水，逐笔累加。口径与影子流水完全一致，不另算一遍。
        BigDecimal poolIn = BigDecimal.ZERO;
        BigDecimal poolOut = BigDecimal.ZERO;
        BigDecimal wireIn = BigDecimal.ZERO;
        boolean poolFlowComplete = true;

        List<MaterialResult> results = new ArrayList<>();
        List<OrderDraft> orderDrafts = new ArrayList<>();
        Map<Long, WireReceipt> wireReceiptByOutput = new HashMap<>();
        // 成品按来源分池后，每笔出库能落回自产/外购/其他各承担多少。键是出库流水号，
        // 交付行与领用行都靠它取构成，不再用整体均价一把切。铜杆与铜丝各占一份。
        Map<Long, CostOrigin> originByMovement = new HashMap<>();
        LinkedHashSet<String> runMissing = new LinkedHashSet<>();
        boolean runComplete = true;

        for (Long materialId : order) {
            Material material = materials.get(materialId);
            List<Movement> movements = new ArrayList<>(byMaterial.get(materialId));
            movements.sort(Comparator.comparing(Movement::businessDate)
                    .thenComparingLong(Movement::movementId));

            List<StockValuation.Event> events = new ArrayList<>(movements.size());
            for (Movement movement : movements) {
                events.add(event(movement, material, groups, outputByMovement, handoverById,
                        rodUnitCostByMovement, rodEnergyByOutput, wireEnergyByDate, wireQuantityByDate));
            }

            StockValuation.Result result;
            try {
                result = StockValuation.replay(events);
            } catch (IllegalStateException inconsistent) {
                // 出库超过实物说明事实链与库存账对不上。这不是能「跳过继续算」的情况：
                // 继续算会把后续均价全部带偏，只能把这个物料整体标缺项。
                results.add(new MaterialResult(materialId, null, List.of(), false,
                        List.of(inconsistent.getMessage())));
                runMissing.add(inconsistent.getMessage());
                runComplete = false;
                continue;
            }

            List<LedgerDraft> ledger = new ArrayList<>(movements.size());
            // 铜杆：把「能源那一部分」单独回放一遍。得到的出库单价就是每吨铜杆里含的车间一能源，
            // 拿它去还原订单成本，与材料金额走的是同一条均价轨迹，不会出现两套口径各算各的。
            if (material != null && material.kind() == Kind.ROD) {
                StockValuation.Result energy = StockValuation.replay(
                        energyEvents(movements, outputByMovement, rodEnergyByOutput));
                rodEnergyComplete = rodEnergyComplete && energy.complete();
                if (!energy.complete()) {
                    rodEnergyMissing = energy.missingItems();
                }
                for (int index = 0; index < movements.size(); index++) {
                    StockValuation.Valued valued = energy.events().get(index);
                    boolean inflow = movements.get(index).quantityDelta().signum() >= 0;
                    // 影子流水的每一笔都记进池子的进/出。金额取不到就整池标不完整，
                    // 否则「投入减去向」会拿一个漏掉几笔的投入去对账，差多少都说得通。
                    if (valued.knownCostYuan() == null) {
                        poolFlowComplete = false;
                    } else if (inflow) {
                        poolIn = poolIn.add(valued.knownCostYuan());
                    } else {
                        poolOut = poolOut.add(valued.knownCostYuan());
                    }
                    if (inflow) {
                        continue;
                    }
                    rodEnergyUnitByMovement.put(movements.get(index).movementId(),
                            valued.unitCostAppliedYuanPerTon());
                    rodEnergyAmountByMovement.put(movements.get(index).movementId(),
                            CostModels.amount(valued.knownCostYuan()));
                }
            }
            for (int index = 0; index < movements.size(); index++) {
                Movement movement = movements.get(index);
                StockValuation.Valued valued = result.events().get(index);
                String entryType = entryType(movement);
                BigDecimal signed = valued.direction() == StockValuation.Direction.IN
                        ? valued.knownCostYuan()
                        : valued.knownCostYuan().negate();
                LedgerDraft draft = new LedgerDraft(materialId, movement.orderId(), movement.movementId(),
                        entryType, movement.sourceType(), parseSourceId(movement.sourceId()),
                        movement.businessDate(), valued.quantityTon(),
                        valued.costDeltaYuan() == null ? null : valued.unitCostAppliedYuanPerTon(),
                        CostModels.amount(signed), valued.missingItems());
                ledger.add(draft);

                // 铜丝产出入库的本次估值留一份：成品归属要按「归属重量 ÷ 本次合格量」拆它的成本。
                if (valued.direction() == StockValuation.Direction.IN
                        && material != null && (material.kind() == Kind.WIRE || material.kind() == Kind.ROD)) {
                    OutputFact output = outputByMovement.get(movement.movementId());
                    if (output != null) {
                        BigDecimal receiptEnergy = wireEnergyYuan(output, handoverById,
                                rodEnergyUnitByMovement);
                        if (receiptEnergy == null) {
                            poolFlowComplete = false;
                        } else {
                            wireIn = wireIn.add(receiptEnergy);
                        }
                        wireReceiptByOutput.put(output.outputId(),
                                new WireReceipt(movement.movementId(), output.actualDate(),
                                        valued.quantityTon(), valued.knownCostYuan(),
                                        valued.complete(), valued.missingItems(),
                                        receiptEnergy,
                                        rodEnergyComplete, rodEnergyMissing));
                    }
                }

                if (entryType.equals(CostModels.ENTRY_ISSUE)) {
                    rodUnitCostByMovement.put(movement.movementId(), valued.unitCostAppliedYuanPerTon());
                    if (material != null && material.kind() == Kind.ROD) {
                        OrderDraft item = rodIssueItem(draft, movement,
                                restoredEnergy(rodEnergyAmountByMovement.get(movement.movementId()),
                                        rodEnergyComplete, rodEnergyMissing));
                        if (item != null) {
                            orderDrafts.add(item);
                        }
                    }
                }
                if (!draft.missingItems().isEmpty()) {
                    runMissing.addAll(draft.missingItems());
                }
            }

            // 成品按来源分池：自产池含材料与能源，外购池只含采购价。出库按各池事件前
            // 数量占比分配，再按各池自己的均价带出——外购份额因此不会被自产的能源成本抬高。
            // 这一步只产出「构成」，不改主回放的数量与库存总价值：各池之和仍等于整体。
            //
            // 铜杆也要分池，不只铜丝：铜杆走公共池发货的订单（订单与计划侧那种按铜杆下单、
            // 从公共库存交付的单）如果只有铜丝分池，它的成本构成会一直是空的，页面只能说
            // 「没有构成」——金额明明在，却拆不开是自产料、自产能耗还是外购。两者唯一的差别
            // 是「这次入库里含多少能源」从哪来：铜杆是车间一按产出直接摊进来的，
            // 铜丝是沿铜杆领用链还原的。
            if (material != null && (material.kind() == Kind.WIRE || material.kind() == Kind.ROD)) {
                boolean rod = material.kind() == Kind.ROD;
                OriginLedger origins = new OriginLedger();
                for (int index = 0; index < movements.size(); index++) {
                    Movement movement = movements.get(index);
                    StockValuation.Valued valued = result.events().get(index);
                    if (valued.direction() == StockValuation.Direction.IN) {
                        OutputFact output = outputByMovement.get(movement.movementId());
                        BigDecimal energy;
                        if (rod) {
                            // 铜杆的能源就在这次产出的分摊行里，不再往上游追一层。
                            energy = output == null ? null : rodEnergyByOutput.get(output.outputId());
                        } else {
                            energy = output == null ? null
                                    : wireEnergyYuan(output, handoverById, rodEnergyUnitByMovement);
                        }
                        origins.inflow(movement, valued, energy);
                    } else {
                        originByMovement.put(movement.movementId(), origins.issue(valued.quantityTon()));
                    }
                }
            }

            boolean materialComplete = result.complete();
            runComplete &= materialComplete;
            runMissing.addAll(result.missingItems());
            results.add(new MaterialResult(materialId, result, List.copyOf(ledger),
                    materialComplete, result.missingItems()));
        }

        Map<Long, LedgerDraft> deliveries = new java.util.HashMap<>();
        for (var material : results) for (var row : material.ledger())
            if (CostModels.ENTRY_DELIVERY.equals(row.entryType())) deliveries.put(row.movementId(), row);

        // 成品直接归属：把该次产出入库成本按归属重量比例带入订单。
        // 表上 CHECK 要求 PUBLIC_FINISHED 必须引用成本流水，所以这里存产出入库的 movementId，
        // 由写入端回填成 stock_cost_ledger_id；归属只转成本份额，不再生成实物入库。
        for (FinishedAllocationFact fact : finishedAllocations) {
            if (fact.deliveryMovementId() != null) {
                var row = deliveries.get(fact.deliveryMovementId());
                if (row != null && row.quantityTon().signum() > 0) {
                    BigDecimal amount = CostModels.amount(row.costDeltaYuan().abs()
                            .multiply(fact.allocatedTon()).divide(row.quantityTon(), 12, RoundingMode.HALF_UP));
                    // 公共成品交付：构成按这笔出库在来源池里的拆分同比例带走，
                    // 外购份额的金额因此只含采购成本，不会再被自产那部分的能源拉高。
                    CostOrigin base = originByMovement.get(fact.deliveryMovementId());
                    CostOrigin origin = base == null ? null : base.scaled(
                            fact.allocatedTon().divide(row.quantityTon(), 12, RoundingMode.HALF_UP),
                            amount);
                    orderDrafts.add(new OrderDraft(fact.orderId(), CostModels.ITEM_PUBLIC_FINISHED,
                            "DELIVERY:" + fact.allocationId(), row.businessDate(),
                            row.movementId(), null, amount, row.missingItems(), null, origin));
                }
                continue;
            }
            WireReceipt receipt = wireReceiptByOutput.get(fact.outputId());
            if (receipt == null || receipt.quantityTon() == null || receipt.quantityTon().signum() <= 0) {
                // 找不到对应的产出入库估值：留给 ordersWithUncoveredDirectOutput 报缺项，
                // 不在这里凭空补一笔金额。
                continue;
            }
            BigDecimal allocated = fact.allocatedTon().min(receipt.quantityTon());
            BigDecimal ratio = allocated.divide(receipt.quantityTon(), 12, RoundingMode.HALF_UP);
            BigDecimal amount = receipt.costYuan() == null ? null
                    : CostModels.amount(receipt.costYuan().multiply(ratio));
            List<String> itemMissing = receipt.complete() ? List.of() : receipt.missingItems();
            // 「其中：车间一能源」按同一比例拆：它本来就是这笔入库成本的一部分，
            // 归属多少吨就带走多少能源，不能另按别的口径再算一遍。
            BigDecimal restoredYuan = receipt.energyYuan() == null ? null
                    : CostModels.amount(receipt.energyYuan().multiply(ratio));
            // 直接归属的成品一定是自产（有产出、有领杆），构成就是「材料 + 车间一能源」；
            // 能源拆不出来时整块不给，而不是把全部金额当成纯材料。
            CostOrigin origin = amount == null || restoredYuan == null ? null
                    : new CostOrigin(CostModels.amount(amount.subtract(restoredYuan)),
                            restoredYuan,
                            BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE),
                            BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE),
                            receipt.energyComplete(), receipt.energyMissingItems());
            orderDrafts.add(new OrderDraft(fact.orderId(), CostModels.ITEM_PUBLIC_FINISHED,
                    "ALLOC:" + fact.allocationId(), receipt.businessDate(),
                    receipt.movementId(), null, amount, itemMissing,
                    restoredEnergy(restoredYuan, receipt.energyComplete(),
                            receipt.energyMissingItems()),
                    origin));
            if (!itemMissing.isEmpty()) {
                runMissing.addAll(itemMissing);
                runComplete = false;
            }
        }

        // 车间二能源是订单的计费项，不进铜丝库存价值之外再算一次：
        // 库存那边已经按产出摊入入库成本，订单这边只认自己归属的那一份。
        for (EnergyFact fact : inputs.energyAllocations()) {
            if (!"ORDER".equals(fact.targetType()) || fact.orderId() == null) {
                continue;
            }
            String sourceKey = "ENERGY:" + fact.workshopId() + ":" + fact.actualDate()
                    + ":" + fact.energyType();
            if (fact.amountYuan() == null) {
                orderDrafts.add(new OrderDraft(fact.orderId(), CostModels.ITEM_WORKSHOP_ENERGY,
                        sourceKey, fact.actualDate(), null, fact.allocationId(), null,
                        List.of(CostModels.CODE_WORKSHOP2_ENERGY_MISSING)));
                runMissing.add(CostModels.CODE_WORKSHOP2_ENERGY_MISSING);
                runComplete = false;
            } else {
                orderDrafts.add(new OrderDraft(fact.orderId(), CostModels.ITEM_WORKSHOP_ENERGY,
                        sourceKey, fact.actualDate(), null, fact.allocationId(),
                        fact.amountYuan(), List.of()));
            }
        }

        return new Outcome(List.copyOf(results), List.copyOf(orderDrafts),
                List.copyOf(runMissing), runComplete,
                energyPool(poolIn, poolOut, wireIn, orderDrafts, poolFlowComplete, rodEnergyMissing));
    }

    /**
     * 把车间一能源的投入按四个去向分开，并给出对不上的差额。
     *
     * <p>四个去向都从各自的流水里数出来，「在制」也不是拿差额倒挤的：它是「领出去的能源」
     * 减去「形成铜丝入库的」再减去「直接归属订单的」。只有这样，最后那个 {@code differenceYuan}
     * 才有意义——它等于 0 才算走通，不等于 0 就是链条上有环节没记账。</p>
     */
    private static EnergyPool energyPool(BigDecimal poolIn, BigDecimal poolOut, BigDecimal wireIn,
                                         List<OrderDraft> orderDrafts, boolean flowComplete,
                                         List<String> missing) {
        if (poolIn.signum() == 0 && wireIn.signum() == 0 && poolOut.signum() == 0) {
            return null;
        }
        BigDecimal toOrders = BigDecimal.ZERO;
        BigDecimal fromWire = BigDecimal.ZERO;
        BigDecimal fromIssue = BigDecimal.ZERO;
        boolean restoredComplete = true;
        for (OrderDraft draft : orderDrafts) {
            RestoredCost restored = draft.restored();
            if (restored == null || restored.amountYuan() == null) {
                continue;
            }
            toOrders = toOrders.add(restored.amountYuan());
            if (!restored.complete()) {
                restoredComplete = false;
            }
            if (CostModels.ITEM_PUBLIC_FINISHED.equals(draft.itemType())) {
                fromWire = fromWire.add(restored.amountYuan());
            } else if (CostModels.ITEM_ROD_ISSUE.equals(draft.itemType())) {
                fromIssue = fromIssue.add(restored.amountYuan());
            }
        }
        BigDecimal inRodStock = poolIn.subtract(poolOut);
        BigDecimal inWireStock = wireIn.subtract(fromWire);
        BigDecimal inProgress = poolOut.subtract(wireIn.add(fromIssue));
        BigDecimal difference = poolIn.subtract(toOrders).subtract(inRodStock)
                .subtract(inWireStock).subtract(inProgress);
        List<String> poolMissing = flowComplete && restoredComplete ? List.of() : missing;
        return new EnergyPool(CostModels.amount(poolIn), CostModels.amount(toOrders),
                CostModels.amount(inRodStock), CostModels.amount(inWireStock),
                CostModels.amount(inProgress), CostModels.amount(difference),
                flowComplete && restoredComplete, poolMissing);
    }

    private static int materialRank(Material material) {
        if (material == null) {
            return Kind.OTHER.ordinal() + 1;
        }
        return material.kind().ordinal();
    }

    private static StockValuation.Event event(Movement movement, Material material, GroupAllocation groups,
                                              Map<Long, OutputFact> outputByMovement,
                                              Map<Long, HandoverFact> handoverById,
                                              Map<Long, BigDecimal> rodUnitCostByMovement,
                                              Map<Long, BigDecimal> rodEnergyByOutput,
                                              Map<LocalDate, BigDecimal> wireEnergyByDate,
                                              Map<LocalDate, BigDecimal> wireQuantityByDate) {
        BigDecimal delta = movement.quantityDelta();
        String key = "M" + movement.movementId();
        String quantity = delta.abs().setScale(CostModels.TON_SCALE, RoundingMode.UNNECESSARY).toPlainString();

        if (delta.signum() < 0) {
            return StockValuation.Event.out(key, quantity);
        }
        return switch (movement.movementType()) {
            case "OPENING" -> inWithRegisteredCost(movement, key, quantity,
                    CostModels.CODE_OPENING_COST_MISSING);
            case "PLATE_RECEIPT", "PURCHASE_RECEIPT", "OTHER_RECEIPT" -> inWithRegisteredCost(movement, key, quantity,
                    CostModels.CODE_RECEIPT_AMOUNT_MISSING);
            case "PRODUCTION_RECEIPT" -> productionReceipt(key, quantity, movement, material, groups,
                    outputByMovement, handoverById, rodUnitCostByMovement,
                    rodEnergyByOutput, wireEnergyByDate, wireQuantityByDate);
            case "CORRECTION" -> StockValuation.Event.inWithUnknownCost(key, quantity,
                    CostModels.CODE_CORRECTION_COST_MISSING);
            default -> StockValuation.Event.inWithUnknownCost(key, quantity,
                    CostModels.CODE_COST_CARRY_MISSING);
        };
    }

    /**
     * 期初与到货的成本由库存登记提供：登记了就按金额入账，没登记仍按未知处理。
     *
     * <p>空与 0 是两件事：空是「还没登记」，0 是「明确为零成本」。前者必须继续报缺项，
     * 否则缺金额会被当成免费，均价和下游铜丝成本都会偏低。</p>
     */
    private static StockValuation.Event inWithRegisteredCost(Movement movement, String key,
                                                             String quantity, String missingCode) {
        if (movement.costAmountYuan() == null) {
            return StockValuation.Event.inWithUnknownCost(key, quantity, missingCode);
        }
        return StockValuation.Event.in(key, quantity, movement.costAmountYuan().toPlainString());
    }

    /**
     * 产出入库成本：铜杆＝本次分得的材料金额＋车间一能源；铜丝＝引用的领杆成本＋车间二能源摊入。
     *
     * <p>能源金额来自已落库的分摊行，取不到就标缺项，不按 0 计：材料金额已知时按已知部分入账，
     * 均价仍留空——半个成本除以全量吨数只会得到一个看起来精确的错数字。</p>
     *
     * <p>铜丝这一步摊的是「当日车间二能源总额 × 本次称重占比」。分摊行是订单级的，
     * 入库是产出级的，两者靠当日合格量换算；同一天分几次称重时按重量比例拆，不重复计。</p>
     */
    private static StockValuation.Event productionReceipt(String key, String quantity, Movement movement,
                                                         Material material, GroupAllocation groups,
                                                         Map<Long, OutputFact> outputByMovement,
                                                         Map<Long, HandoverFact> handoverById,
                                                         Map<Long, BigDecimal> rodUnitCostByMovement,
                                                         Map<Long, BigDecimal> rodEnergyByOutput,
                                                         Map<LocalDate, BigDecimal> wireEnergyByDate,
                                                         Map<LocalDate, BigDecimal> wireQuantityByDate) {
        Kind kind = material == null ? Kind.OTHER : material.kind();
        if (kind == Kind.ROD) {
            OutputFact output = outputByMovement.get(movement.movementId());
            if (output == null) {
                return StockValuation.Event.inWithUnknownCost(key, quantity,
                        CostModels.CODE_MATERIAL_AMOUNT_MISSING, CostModels.CODE_WORKSHOP1_ENERGY_MISSING);
            }
            GroupAllocation.Share share = groups.shareOf(output);
            if (share.allocated().signum() == 0) {
                return StockValuation.Event.inWithUnknownCost(key, quantity,
                        CostModels.CODE_MATERIAL_AMOUNT_MISSING, CostModels.CODE_WORKSHOP1_ENERGY_MISSING);
            }
            BigDecimal energy = rodEnergyByOutput.get(output.outputId());
            if (energy == null) {
                // 材料齐了、能源还没落到这次产出上：已知部分入账，均价留空。
                return StockValuation.Event.inWithPartialCost(key, quantity,
                        share.allocated().toPlainString(), CostModels.CODE_WORKSHOP1_ENERGY_MISSING);
            }
            return StockValuation.Event.in(key, quantity,
                    share.allocated().add(energy).toPlainString());
        }
        if (kind == Kind.WIRE) {
            OutputFact output = outputByMovement.get(movement.movementId());
            if (output == null || output.rodRefs().isEmpty()) {
                return StockValuation.Event.inWithUnknownCost(key, quantity,
                        CostModels.CODE_ROD_COST_MISSING, CostModels.CODE_WORKSHOP2_ENERGY_MISSING);
            }
            BigDecimal rodCost = BigDecimal.ZERO;
            boolean rodKnown = true;
            for (RodUseRef ref : output.rodRefs()) {
                HandoverFact handover = handoverById.get(ref.handoverId());
                BigDecimal unit = handover == null ? null
                        : rodUnitCostByMovement.get(handover.movementId());
                if (unit == null) {
                    rodKnown = false;
                    continue;
                }
                rodCost = rodCost.add(unit.multiply(ref.sentQuantityTon())
                        .setScale(CostModels.AMOUNT_SCALE, RoundingMode.HALF_UP));
            }
            if (!rodKnown) {
                return StockValuation.Event.inWithUnknownCost(key, quantity,
                        CostModels.CODE_ROD_COST_MISSING, CostModels.CODE_WORKSHOP2_ENERGY_MISSING);
            }
            BigDecimal dayEnergy = wireEnergyByDate.get(output.actualDate());
            BigDecimal dayQuantity = wireQuantityByDate.get(output.actualDate());
            if (dayEnergy == null || dayQuantity == null || dayQuantity.signum() <= 0
                    || output.qualifiedTon() == null) {
                return StockValuation.Event.inWithPartialCost(key, quantity, rodCost.toPlainString(),
                        CostModels.CODE_WORKSHOP2_ENERGY_MISSING);
            }
            BigDecimal energy = dayEnergy.multiply(output.qualifiedTon())
                    .divide(dayQuantity, CostModels.AMOUNT_SCALE, RoundingMode.HALF_UP);
            return StockValuation.Event.in(key, quantity, rodCost.add(energy).toPlainString());
        }
        return StockValuation.Event.inWithUnknownCost(key, quantity,
                CostModels.CODE_MATERIAL_AMOUNT_MISSING);
    }

    private static OrderDraft rodIssueItem(LedgerDraft draft, Movement movement, RestoredCost restored) {
        if (movement.orderId() == null) {
            return null;
        }
        return new OrderDraft(movement.orderId(), CostModels.ITEM_ROD_ISSUE,
                "ROD_ISSUE:" + movement.movementId(), movement.businessDate(), movement.movementId(),
                null,
                draft.costDeltaYuan() == null ? null : draft.costDeltaYuan().negate(),
                draft.missingItems(), restored);
    }

    /**
     * 只含车间一能源的一笔数量事件。
     *
     * <p>入的是「这次产出分到的能源」，出的是原数量。期初、调入这些没有能源依据的入库，
     * 记成未知而不是 0：把期初铜杆当作不含能源，算出来的每吨能源费会偏低，
     * 而它看起来又恰好是个正常数字，最难被发现。</p>
     */
    private static List<StockValuation.Event> energyEvents(List<Movement> movements,
                                                           Map<Long, OutputFact> outputByMovement,
                                                           Map<Long, BigDecimal> rodEnergyByOutput) {
        List<StockValuation.Event> events = new ArrayList<>(movements.size());
        for (Movement movement : movements) {
            String key = "E" + movement.movementId();
            String quantity = movement.quantityDelta().abs()
                    .setScale(CostModels.TON_SCALE, RoundingMode.UNNECESSARY).toPlainString();
            if (movement.quantityDelta().signum() < 0) {
                events.add(StockValuation.Event.out(key, quantity));
                continue;
            }
            OutputFact output = "PRODUCTION_RECEIPT".equals(movement.movementType())
                    ? outputByMovement.get(movement.movementId()) : null;
            BigDecimal energy = output == null ? null : rodEnergyByOutput.get(output.outputId());
            if (energy != null) {
                events.add(StockValuation.Event.in(key, quantity,
                        CostModels.amount(energy).toPlainString()));
            } else if (output != null) {
                events.add(StockValuation.Event.inWithUnknownCost(key, quantity,
                        CostModels.CODE_WORKSHOP1_ENERGY_MISSING));
            } else {
                events.add(StockValuation.Event.inWithUnknownCost(key, quantity,
                        CostModels.CODE_ROD_ENERGY_BASIS_MISSING));
            }
        }
        return events;
    }

    /**
     * 一次铜丝入库里含多少车间一能源：按领用份额逐笔取「每吨能源费 × 发出吨数」。
     *
     * <p>与材料成本用的是同一组领用引用、同一条铜杆均价轨迹，所以两边不会各说各话。
     * 任一笔取不到就整项返回 null——把已知的几笔加起来会更像真的，其实少了一截。</p>
     */
    private static BigDecimal wireEnergyYuan(OutputFact output, Map<Long, HandoverFact> handoverById,
                                             Map<Long, BigDecimal> rodEnergyUnitByMovement) {
        if (output == null || output.rodRefs().isEmpty()) {
            return null;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (RodUseRef ref : output.rodRefs()) {
            HandoverFact handover = handoverById.get(ref.handoverId());
            BigDecimal unit = handover == null ? null
                    : rodEnergyUnitByMovement.get(handover.movementId());
            if (unit == null) {
                return null;
            }
            total = total.add(unit.multiply(ref.sentQuantityTon())
                    .setScale(CostModels.AMOUNT_SCALE, RoundingMode.HALF_UP));
        }
        return CostModels.amount(total);
    }

    private static RestoredCost restoredEnergy(BigDecimal amountYuan, boolean complete,
                                               List<String> missingItems) {
        if (amountYuan == null) {
            return null;
        }
        // 「已知 0 元」且整条链不完整，等于什么也没还原出来：写 ¥0.00 会被读成
        // 「这项成本里没有车间一能源」，而事实是「不知道有多少」。这种情形整块不给。
        if (!complete && amountYuan.signum() == 0) {
            return null;
        }
        return new RestoredCost(CostModels.RESTORED_WORKSHOP1_ENERGY, amountYuan, complete,
                complete ? List.of() : missingItems);
    }

    private static String entryType(Movement movement) {
        return switch (movement.movementType()) {
            case "OPENING" -> CostModels.ENTRY_OPENING;
            case "PLATE_RECEIPT", "PRODUCTION_RECEIPT", "PURCHASE_RECEIPT", "OTHER_RECEIPT" -> CostModels.ENTRY_RECEIPT;
            case "PRODUCTION_ISSUE", "OTHER_ISSUE" -> CostModels.ENTRY_ISSUE;
            case "DELIVERY" -> CostModels.ENTRY_DELIVERY;
            case "CORRECTION" -> CostModels.ENTRY_CORRECTION;
            default -> CostModels.ENTRY_CORRECTION;
        };
    }

    /**
     * 流水的来源编号在库中是字符串，台账要的是数字。来源不是数字时用 0 占位并在
     * {@code share_key} 之外的单据上仍能由 {@code source_type} 定位，不编造 ID。
     */
    private static long parseSourceId(String sourceId) {
        try {
            return Long.parseLong(sourceId);
        } catch (NumberFormatException notNumeric) {
            return 0L;
        }
    }

    /**
     * 成品的来源池：自产、外购、其他（期初与更正）各记一份数量与价值。
     *
     * <p>为什么不能只用整体均价：同一规格铜丝若既有自产又有外购，整体均价把两种成本
     * 揉在一起，订单分到的每一吨都按这个平均数计价——外购那一部分于是承担了它从未发生过的
     * 生产能耗，自产部分则被外购的高价抬高。分池后，出库数量仍按各池实物占比分配，
     * 但金额由各池<b>自己的</b>均价带出：自产按材料加能源，外购只按采购价。</p>
     *
     * <p>数量只分配一次，三个池的剩余数量之和恒等于该物料实物总量；金额各自守恒，
     * 合计仍等于整体库存价值——分池只改变「谁承担」，不凭空创造或消灭成本。</p>
     */
    static final class OriginLedger {

        private enum Origin { SELF, PURCHASED, OTHER }

        private BigDecimal selfQuantity = zeroTon();
        private BigDecimal selfMaterial = zeroAmount();
        private BigDecimal selfEnergy = zeroAmount();
        /** 自产链的能源依据是否齐全；缺一次就整链标不完整，不把差额当 0。 */
        private boolean selfEnergyKnown = true;
        private BigDecimal purchasedQuantity = zeroTon();
        private BigDecimal purchasedValue = zeroAmount();
        private BigDecimal otherQuantity = zeroTon();
        private BigDecimal otherValue = zeroAmount();

        void inflow(Movement movement, StockValuation.Valued valued, BigDecimal energyYuan) {
            BigDecimal quantity = valued.quantityTon();
            BigDecimal amount = valued.knownCostYuan() == null ? zeroAmount() : valued.knownCostYuan();
            switch (originOf(movement.movementType())) {
                case SELF -> {
                    selfQuantity = selfQuantity.add(quantity);
                    if (energyYuan == null) {
                        selfEnergyKnown = false;
                        selfMaterial = selfMaterial.add(amount);
                    } else {
                        BigDecimal energy = CostModels.amount(energyYuan);
                        selfEnergy = selfEnergy.add(energy);
                        selfMaterial = selfMaterial.add(amount.subtract(energy).max(zeroAmount()));
                    }
                }
                case PURCHASED -> {
                    purchasedQuantity = purchasedQuantity.add(quantity);
                    purchasedValue = purchasedValue.add(amount);
                }
                case OTHER -> {
                    otherQuantity = otherQuantity.add(quantity);
                    otherValue = otherValue.add(amount);
                }
            }
        }

        CostOrigin issue(BigDecimal quantity) {
            BigDecimal total = selfQuantity.add(purchasedQuantity).add(otherQuantity);
            if (total.signum() <= 0) {
                return CostOrigin.EMPTY;
            }
            // 数量按各池事件前占比分配；尾差落在采购池，随后统一扣到不超过池量。
            BigDecimal outSelf = proportion(selfQuantity, total, quantity);
            BigDecimal outOther = proportion(otherQuantity, total, quantity);
            BigDecimal outPurchased = quantity.subtract(outSelf).subtract(outOther);
            if (outPurchased.signum() < 0) {
                outPurchased = zeroTon();
                outOther = quantity.subtract(outSelf).max(zeroTon());
            }
            outSelf = outSelf.min(selfQuantity);
            outOther = outOther.min(otherQuantity);
            outPurchased = outPurchased.min(purchasedQuantity);

            BigDecimal selfOut = draw(selfQuantity, selfMaterial.add(selfEnergy), outSelf);
            BigDecimal purchasedOut = draw(purchasedQuantity, purchasedValue, outPurchased);
            BigDecimal otherOut = draw(otherQuantity, otherValue, outOther);

            BigDecimal materialOut;
            BigDecimal energyOut;
            if (!selfEnergyKnown) {
                // 能源未知时只把总额记成材料，并标不完整：把未知部分塞进能源会变成编数。
                materialOut = selfOut;
                energyOut = null;
            } else {
                BigDecimal selfValue = selfMaterial.add(selfEnergy);
                BigDecimal materialRatio = selfValue.signum() == 0 ? BigDecimal.ZERO
                        : selfMaterial.divide(selfValue, 12, RoundingMode.HALF_UP);
                materialOut = CostModels.amount(selfOut.multiply(materialRatio));
                energyOut = selfOut.subtract(materialOut);
            }

            selfQuantity = selfQuantity.subtract(outSelf).max(zeroTon());
            selfMaterial = selfMaterial.subtract(materialOut).max(zeroAmount());
            if (energyOut != null) {
                selfEnergy = selfEnergy.subtract(energyOut).max(zeroAmount());
            }
            purchasedQuantity = purchasedQuantity.subtract(outPurchased).max(zeroTon());
            purchasedValue = purchasedValue.subtract(purchasedOut).max(zeroAmount());
            otherQuantity = otherQuantity.subtract(outOther).max(zeroTon());
            otherValue = otherValue.subtract(otherOut).max(zeroAmount());

            return new CostOrigin(CostModels.amount(materialOut), energyOut,
                    CostModels.amount(purchasedOut), CostModels.amount(otherOut),
                    selfEnergyKnown, List.of());
        }

        private static Origin originOf(String movementType) {
            return switch (movementType) {
                case "PRODUCTION_RECEIPT" -> Origin.SELF;
                case "PURCHASE_RECEIPT" -> Origin.PURCHASED;
                default -> Origin.OTHER;
            };
        }

        private static BigDecimal proportion(BigDecimal part, BigDecimal total, BigDecimal quantity) {
            if (part.signum() == 0) {
                return zeroTon();
            }
            return quantity.multiply(part).divide(total, CostModels.TON_SCALE, RoundingMode.HALF_UP);
        }

        /** 出清时把剩余价值（含分位尾差）一次带出，与 StockValuation 的清零规则一致。 */
        private static BigDecimal draw(BigDecimal quantity, BigDecimal value, BigDecimal outQuantity) {
            if (outQuantity.signum() <= 0 || quantity.signum() <= 0) {
                return zeroAmount();
            }
            if (outQuantity.compareTo(quantity) >= 0) {
                return value;
            }
            return value.multiply(outQuantity)
                    .divide(quantity, CostModels.AMOUNT_SCALE, RoundingMode.HALF_UP);
        }

        private static BigDecimal zeroTon() {
            return BigDecimal.ZERO.setScale(CostModels.TON_SCALE);
        }

        private static BigDecimal zeroAmount() {
            return BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE);
        }
    }

    /**
     * 「一次投料、多次产出」的分摊范围。
     *
     * <p>范围内材料总金额按各次合格量分配（设计文档 5.2）。范围键优先用
     * {@code production_group_key}，计划内没有分组键时退回「任务＋实际日」——
     * 同一次投料的多笔称重必然同任务同日，用日期兜底不会把两次生产混在一起。</p>
     */
    static final class GroupAllocation {

        record Share(BigDecimal allocated, boolean complete) {
        }

        private final Map<String, BigDecimal> totalQuantity = new HashMap<>();
        private final Map<String, BigDecimal> knownAmount = new HashMap<>();
        private final Map<String, Boolean> amountComplete = new HashMap<>();

        static GroupAllocation of(Inputs inputs) {
            GroupAllocation allocation = new GroupAllocation();
            Map<String, OutputFact> outputsByGroup = new HashMap<>();
            for (OutputFact output : inputs.outputs()) {
                if (!"QUALIFIED_OUTPUT".equals(output.recordType()) || output.qualifiedTon() == null) {
                    continue;
                }
                String key = output.groupKey();
                allocation.totalQuantity.merge(key, output.qualifiedTon(), BigDecimal::add);
                outputsByGroup.putIfAbsent(key + "#" + output.outputId(), output);
                allocation.amountComplete.putIfAbsent(key, Boolean.TRUE);
            }
            for (PlateInputFact input : inputs.plateInputs()) {
                String key = input.groupKey();
                if (!allocation.totalQuantity.containsKey(key)) {
                    continue;
                }
                if (input.amountYuan() == null) {
                    allocation.amountComplete.put(key, Boolean.FALSE);
                } else {
                    allocation.knownAmount.merge(key, input.amountYuan(), BigDecimal::add);
                }
            }
            return allocation;
        }

        Share shareOf(OutputFact output) {
            BigDecimal total = totalQuantity.get(output.groupKey());
            if (total == null || total.signum() == 0) {
                return new Share(BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE), true);
            }
            BigDecimal known = knownAmount.getOrDefault(output.groupKey(),
                    BigDecimal.ZERO.setScale(CostModels.AMOUNT_SCALE));
            BigDecimal allocated = known.multiply(output.qualifiedTon())
                    .divide(total, CostModels.AMOUNT_SCALE, RoundingMode.HALF_UP);
            return new Share(allocated, amountComplete.getOrDefault(output.groupKey(), Boolean.TRUE));
        }
    }
}
