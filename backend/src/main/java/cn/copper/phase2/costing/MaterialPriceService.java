package cn.copper.phase2.costing;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogModels.ChangeLogWrite;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.common.ErrorCode;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.costing.MaterialPriceModels.CurrentPrice;
import cn.copper.phase2.costing.MaterialPriceModels.PriceItem;
import cn.copper.phase2.costing.MaterialPriceModels.PricePage;
import cn.copper.phase2.costing.MaterialPriceModels.PriceTarget;
import cn.copper.phase2.costing.MaterialPriceModels.PriceWriteResult;
import cn.copper.phase2.costing.MaterialPriceRepository.Row;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 铜原材料单价的维护（新增生效价、更正原价）与「当日该用哪个价」的解析。
 *
 * <p>三条规则，都是为了让人能回头看：</p>
 * <ul>
 *   <li><b>改价不改历史</b>。更正等于停用原行、插入承接它的新行，原价原经办人原时间全留着。</li>
 *   <li><b>价格必须带生效日</b>。铜价会变，没有生效日的价只能回答「现在多少」，回答不了
 *       「上个月那批货按什么价估的」。</li>
 *   <li><b>不自动补算</b>。价格变了不等于账要重算，要不要重跑核算由人决定，这里不伪造运行号。</li>
 * </ul>
 *
 * <p><b>按物料定价，不按类型定价</b>。铜丝有多个规格，Φ2.0 与 Φ2.6 是两件物料，
 * 一条类型级的价会让新增规格直接拿到别家的价。铜市场参考价（纯铜基准）不是物料，
 * 用 {@code materialId = null} 表示，只作估值基准。</p>
 *
 * <p>回落规则：某件含铜物料未单独定价时，按纯铜基准价估算，并在返回里标明
 * {@code inherited=true}。这是估值口径，不是结算口径——铜杆铜丝含加工费，用纯铜价估
 * 必然偏低，页面必须把这层差异说出来，不能让人以为库存缩水了。</p>
 */
@Service
public class MaterialPriceService {

    private static final String OBJECT_TYPE = "MATERIAL_PRICE";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int PRICE_SCALE = 10;
    /** decimal(24,10)：整数部分最多 14 位，超了 MySQL 会截断，提前拦。 */
    private static final BigDecimal MAX_PRICE = new BigDecimal("100000000000000");

    // 只在这里拦「请求本身拼错了」。其余字段各自的提示比「缺少该字段」有用得多
    // （例如「单价必须大于 0；填 0 不等于便宜，等于没填」），所以放到下面的逐项校验里。
    private static final List<String> CREATE_REQUIRED = List.of("requestId");
    private static final List<String> CORRECTION_REQUIRED = List.of("requestId");

    private final MaterialPriceRepository repository;
    private final ChangeLogRepository changeLog;
    private final IdempotencyService idempotency;
    private final DataClock clock;

    public MaterialPriceService(MaterialPriceRepository repository, ChangeLogRepository changeLog,
                                IdempotencyService idempotency, DataClock clock) {
        this.repository = repository;
        this.changeLog = changeLog;
        this.idempotency = idempotency;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 查询

    public PricePage search(String materialType, Long materialId, Boolean includeHistory,
                            Integer page, Integer pageSize) {
        int resolvedPage = page == null || page < 1 ? 1 : page;
        int resolvedSize = pageSize == null || pageSize < 1 ? DEFAULT_PAGE_SIZE
                : Math.min(pageSize, MAX_PAGE_SIZE);
        String resolvedType = normalizeType(materialType, true);
        boolean history = Boolean.TRUE.equals(includeHistory);

        List<Row> rows = repository.search(resolvedType, materialId, history,
                (resolvedPage - 1) * resolvedSize, resolvedSize);
        long total = repository.count(resolvedType, materialId, history);
        LocalDate asOf = clock.today();
        List<CurrentPrice> currents = currentPrices(asOf);

        return new PricePage(rows.stream().map(MaterialPriceService::toItem).toList(),
                resolvedPage, resolvedSize, total, asOf.toString(), currents,
                // 「有没有维护过铜价」看的是单价是否有值，而不是看有没有回落关系——
                // 一条价都没有时所有物料都不是 inherited，用它判断会得出「已维护」。
                currents.stream().anyMatch(price -> price.unitPriceYuanPerTon() != null));
    }

    /**
     * 当日各件物料的实际采用价，外加一条纯铜基准价。
     *
     * <p>顺序按物料编号，基准价固定排在最后：页面先列实物、再列估值基准，
     * 与库存表的阅读顺序一致。前端不重排。</p>
     */
    public List<CurrentPrice> currentPrices(LocalDate asOf) {
        LocalDate on = asOf == null ? clock.today() : asOf;
        Optional<Row> base = repository.currentAsOf(MaterialPriceRepository.BASE_SCOPE, on);
        List<CurrentPrice> result = new ArrayList<>();

        for (PriceTarget target : repository.priceTargets()) {
            Optional<Row> own = repository.currentAsOf(target.materialId(), on);
            if (own.isPresent()) {
                result.add(toCurrent(target, own.get(), false, null));
            } else if (base.isPresent()) {
                Row row = base.get();
                result.add(toCurrent(target, row, true, String.valueOf(row.priceId())));
            } else {
                // 一种价都没有：不给 0，也不给「沿用上次」，如实说没有。
                result.add(new CurrentPrice(target.materialId(), target.materialCode(),
                        target.materialName(), target.materialType(), target.materialTypeLabel(),
                        target.specification(), null, null, null, null, false, null));
            }
        }

        result.add(base
                .map(row -> new CurrentPrice(null, "COPPER_RAW", "铜原材料（纯铜基准）",
                        MaterialPriceModels.BASE_TYPE, MaterialPriceModels.labelOf(MaterialPriceModels.BASE_TYPE),
                        null, row.unitPriceYuanPerTon(), row.effectiveDate().toString(),
                        row.materialType(), MaterialPriceModels.labelOf(row.materialType()), false, null))
                .orElseGet(() -> new CurrentPrice(null, "COPPER_RAW", "铜原材料（纯铜基准）",
                        MaterialPriceModels.BASE_TYPE, MaterialPriceModels.labelOf(MaterialPriceModels.BASE_TYPE),
                        null, null, null, null, null, false, null)));
        return result;
    }

    /** 某件物料当日采用的价；没有维护过就是空。 */
    public Optional<CurrentPrice> currentPriceOf(long materialId, LocalDate asOf) {
        return currentPrices(asOf).stream()
                .filter(price -> price.materialId() != null && price.materialId() == materialId)
                .findFirst();
    }

    private static CurrentPrice toCurrent(PriceTarget target, Row row, boolean inherited,
                                          String inheritedFromPriceId) {
        return new CurrentPrice(target.materialId(), target.materialCode(), target.materialName(),
                target.materialType(), target.materialTypeLabel(), target.specification(),
                row.unitPriceYuanPerTon(), row.effectiveDate().toString(),
                row.materialType(), MaterialPriceModels.labelOf(row.materialType()),
                inherited, inheritedFromPriceId);
    }

    // ---------------------------------------------------------------- 写入

    public PriceWriteResult create(JsonNode body) {
        CreateRequest request = parseCreate(body);
        return idempotency.execute(request.requestId(), "MATERIAL_PRICE_CREATE", request,
                PriceWriteResult.class, () -> doCreate(request));
    }

    public PriceWriteResult correct(String priceId, JsonNode body) {
        long id = parsePriceId(priceId);
        CorrectionRequest request = parseCorrection(body);
        return idempotency.execute(request.requestId(), "MATERIAL_PRICE_CORRECTION:" + id, request,
                PriceWriteResult.class, () -> doCorrect(id, request));
    }

    private PriceWriteResult doCreate(CreateRequest request) {
        long scope = request.materialId() == null
                ? MaterialPriceRepository.BASE_SCOPE : request.materialId();

        // 同一天同主体再录一次：以新录的为准，旧行退出当前有效集合。
        // 「更正原价」停用后这是修录入错误的唯一路径（见控制器里的说明）。
        // 旧行整体保留，并把它的主键记到新行的 supersedes_price_id 上，价格沿革不断。
        Long replacedId = repository.existsCurrent(scope, request.effectiveDate(), null)
                ? repository.currentAt(scope, request.effectiveDate())
                    .map(Row::priceId).orElse(null)
                : null;
        if (replacedId != null) {
            repository.deactivate(replacedId);
        }

        long priceId = repository.insert(request.materialId(), request.materialType(),
                request.effectiveDate(), request.unitPrice(), replacedId, request.reason(),
                request.operatorName());

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("materialId", request.materialId() == null ? null : String.valueOf(request.materialId()));
        after.put("materialType", request.materialType());
        after.put("effectiveDate", request.effectiveDate().toString());
        after.put("unitPriceYuanPerTon", request.unitPrice());
        changeLog.insert(new ChangeLogWrite(OBJECT_TYPE, String.valueOf(priceId), "CREATE",
                null, after, request.reason(), request.operatorName(), 0, 0, request.requestId()));

        return result(priceId, request.materialId(), request.materialType(),
                request.effectiveDate(), request.unitPrice(), null);
    }

    private PriceWriteResult doCorrect(long priceId, CorrectionRequest request) {
        Row current = repository.lockRow(priceId)
                .orElseThrow(() -> BusinessException.notFound("该价格不存在。"));

        // 已被更正替换的行不能再更正：对它操作只会插入一条同键行，被唯一键挡回来，
        // 报出「同一天已有价格」，那句话会把人引向错误的方向。
        if (!current.current()) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT,
                    "该价格已被更正替换，不能再更正。请对当前有效的价格操作。");
        }
        if (current.version() != request.expectedVersion()) {
            throw BusinessException.versionConflict(request.expectedVersion(), current.version());
        }

        LocalDate effectiveDate = request.effectiveDate() != null
                ? request.effectiveDate() : current.effectiveDate();
        BigDecimal unitPrice = request.unitPrice() != null ? request.unitPrice()
                : current.unitPriceYuanPerTon();

        if (request.effectiveDate() == null && request.unitPrice() == null) {
            throw BusinessException.invalid("changes", "没有需要更正的改动：单价与生效日都未变化。");
        }
        long scope = current.materialId() == null
                ? MaterialPriceRepository.BASE_SCOPE : current.materialId();
        // 排除自身：只改单价不改日期时，新值与旧值同键，这时不能判成重复。
        assertNoDuplicate(scope, effectiveDate, priceId);

        repository.deactivate(priceId);
        long newPriceId = repository.insert(current.materialId(), current.materialType(),
                effectiveDate, unitPrice, priceId, request.reason(), request.operatorName());

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("effectiveDate", current.effectiveDate().toString());
        before.put("unitPriceYuanPerTon", current.unitPriceYuanPerTon());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("effectiveDate", effectiveDate.toString());
        after.put("unitPriceYuanPerTon", unitPrice);
        after.put("supersedesPriceId", String.valueOf(priceId));
        changeLog.insert(new ChangeLogWrite(OBJECT_TYPE, String.valueOf(priceId), "UPDATE",
                before, after, request.reason(), request.operatorName(),
                (int) current.version(), 0, request.requestId()));

        return result(newPriceId, current.materialId(), current.materialType(), effectiveDate,
                unitPrice, String.valueOf(priceId));
    }

    private PriceWriteResult result(long priceId, Long materialId, String materialType,
                                    LocalDate effectiveDate, BigDecimal unitPrice,
                                    String supersedesPriceId) {
        long scope = materialId == null ? MaterialPriceRepository.BASE_SCOPE : materialId;
        LocalDate to = repository.nextEffectiveDate(scope, effectiveDate, priceId)
                .map(next -> next.minusDays(1)).orElse(null);
        String materialName = materialId == null ? "铜原材料（纯铜基准）"
                : repository.priceTarget(materialId).map(PriceTarget::materialName).orElse(null);
        return new PriceWriteResult(String.valueOf(priceId), 0, materialId, materialName,
                materialType, MaterialPriceModels.labelOf(materialType), effectiveDate.toString(),
                unitPrice, effectiveDate.toString(), to == null ? null : to.toString(),
                supersedesPriceId);
    }

    /** 同主体同生效日只能有一条当前有效价；冲突时指向原价让用户去核对。 */
    private void assertNoDuplicate(long scopeKey, LocalDate effectiveDate, Long excludePriceId) {
        if (repository.existsCurrent(scopeKey, effectiveDate, excludePriceId)) {
            throw new BusinessException(ErrorCode.DUPLICATE_CODE,
                    "该物料在同一天已有生效价格。要改动请重新录入同一天的价，并填写原因。");
        }
    }

    // ---------------------------------------------------------------- 解析

    private record CreateRequest(String requestId, Long materialId, String materialType,
                                 LocalDate effectiveDate, BigDecimal unitPrice,
                                 String operatorName, String reason) {
    }

    private record CorrectionRequest(String requestId, int expectedVersion, String reason,
                                     String operatorName, LocalDate effectiveDate,
                                     BigDecimal unitPrice) {
    }

    private CreateRequest parseCreate(JsonNode body) {
        requireKeys(body, CREATE_REQUIRED);
        Map<String, Object> errors = new LinkedHashMap<>();
        String requestId = text(body.get("requestId"));
        Long materialId = optionalLong(body.get("materialId"));
        LocalDate effectiveDate = date(body.get("effectiveDate"), "effectiveDate", errors);
        BigDecimal unitPrice = price(body.get("unitPriceYuanPerTon"), errors);
        String operatorName = text(body.get("operatorName"));
        String reason = text(body.get("reason"));

        // 传了 materialId 就按物料定价，类型以物料本身为准——请求里再带一个类型
        // 只会产生「物料是铜丝、类型写铜板」这种自相矛盾的数据。
        String materialType = null;
        if (materialId != null) {
            PriceTarget target = repository.priceTarget(materialId).orElse(null);
            if (target == null) {
                errors.put("materialId", "该物料不存在或已停用，无法为其维护单价。");
            } else {
                materialType = target.materialType();
            }
        } else {
            String requested = normalizeType(text(body.get("materialType")), true);
            if (requested == null) {
                errors.put("materialId", "请选择要定价的物料；只估纯铜基准价时选「铜原材料」。");
            } else if (!MaterialPriceModels.BASE_TYPE.equals(requested)) {
                errors.put("materialId", "铜板、铜杆、铜丝是具体物料，必须指明是哪一件；"
                        + "只有「铜原材料」这个估值基准价可以不选物料。");
            } else {
                materialType = MaterialPriceModels.BASE_TYPE;
            }
        }

        if (requestId == null) {
            errors.put("requestId", "缺少请求标识。");
        }
        if (operatorName == null) {
            errors.put("operatorName", "缺少操作人。");
        }
        if (effectiveDate == null && !errors.containsKey("effectiveDate")) {
            errors.put("effectiveDate", "请填写生效日；铜价会变，没有生效日的价说不清管到哪天。");
        }
        if (unitPrice == null && !errors.containsKey("unitPriceYuanPerTon")) {
            errors.put("unitPriceYuanPerTon", "请填写单价。");
        }
        if (!errors.isEmpty()) {
            throw BusinessException.invalid(errors);
        }
        return new CreateRequest(requestId, materialId, materialType, effectiveDate, unitPrice,
                operatorName, reason);
    }

    private static CorrectionRequest parseCorrection(JsonNode body) {
        requireKeys(body, CORRECTION_REQUIRED);
        Map<String, Object> errors = new LinkedHashMap<>();
        String requestId = text(body.get("requestId"));
        String operatorName = text(body.get("operatorName"));
        String reason = text(body.get("reason"));
        Integer expectedVersion = optionalInt(body.get("expectedVersion"));

        // 改动放在 changes 里，只认出现过的字段：没出现表示「这项不变」，
        // 出现但为空表示「要改成空」，后者对铜价和生效日都不合法，必须报出来。
        JsonNode changes = body.get("changes");
        LocalDate effectiveDate = null;
        BigDecimal unitPrice = null;
        boolean touched = false;
        if (changes == null || !changes.isObject()) {
            errors.put("changes", "请把要更正的字段放在 changes 里。");
        } else {
            if (changes.has("effectiveDate")) {
                touched = true;
                effectiveDate = date(changes.get("effectiveDate"), "changes.effectiveDate", errors);
                if (effectiveDate == null && !errors.containsKey("changes.effectiveDate")) {
                    errors.put("changes.effectiveDate", "生效日不能为空。");
                }
            }
            if (changes.has("unitPriceYuanPerTon")) {
                touched = true;
                unitPrice = price(changes.get("unitPriceYuanPerTon"), errors);
                if (unitPrice == null && !errors.containsKey("unitPriceYuanPerTon")) {
                    errors.put("changes.unitPriceYuanPerTon", "单价不能为空。");
                }
            }
            if (!touched) {
                errors.put("changes", "没有需要更正的改动：单价与生效日都未变化。");
            }
        }

        if (requestId == null) {
            errors.put("requestId", "缺少请求标识。");
        }
        if (operatorName == null) {
            errors.put("operatorName", "缺少操作人。");
        }
        if (reason == null) {
            errors.put("reason", "更正价格必须填写原因，否则日后无法解释这次改动。");
        }
        if (expectedVersion == null) {
            errors.put("expectedVersion", "缺少版本号。请刷新后重试。");
        }
        if (!errors.isEmpty()) {
            throw BusinessException.invalid(errors);
        }
        return new CorrectionRequest(requestId, expectedVersion, reason, operatorName,
                effectiveDate, unitPrice);
    }

    /** 缺键与给 null 是两回事：漏传说明请求拼错了，必须报出来。 */
    private static void requireKeys(JsonNode body, List<String> required) {
        if (body == null || !body.isObject()) {
            throw BusinessException.invalid("body", "请求体必须是 JSON 对象。");
        }
        List<String> missing = required.stream().filter(key -> !body.has(key)).toList();
        if (!missing.isEmpty()) {
            Map<String, Object> errors = new LinkedHashMap<>();
            missing.forEach(key -> errors.put(key, "缺少该字段。"));
            throw BusinessException.invalid(errors);
        }
    }

    private static String normalizeType(String materialType, boolean allowNull) {
        if (materialType == null || materialType.isBlank()) {
            if (allowNull) {
                return null;
            }
            throw BusinessException.invalid("materialType", "请选择物料类型。");
        }
        String upper = materialType.trim().toUpperCase();
        if (!MaterialPriceModels.PRICEABLE_TYPES.contains(upper)) {
            throw BusinessException.invalid("materialType",
                    "只有含铜物料与铜原材料可以维护单价：" + String.join("、",
                            MaterialPriceModels.PRICEABLE_TYPES.stream()
                                    .map(MaterialPriceModels::labelOf).toList()) + "。");
        }
        return upper;
    }

    private static long parsePriceId(String priceId) {
        try {
            return Long.parseLong(priceId == null ? "" : priceId.trim());
        } catch (NumberFormatException cause) {
            throw BusinessException.invalid("priceId", "价格编号不合法。");
        }
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String value = node.asText();
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Integer optionalInt(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return node.isNumber() ? node.asInt() : null;
    }

    private static Long optionalLong(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.asLong();
        }
        String value = text(node);
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException cause) {
            throw BusinessException.invalid("materialId", "物料编号必须是数字。");
        }
    }

    private static LocalDate date(JsonNode node, String field, Map<String, Object> errors) {
        String value = text(node);
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException cause) {
            errors.put(field, "日期格式应为 YYYY-MM-DD。");
            return null;
        }
    }

    private static BigDecimal price(JsonNode node, Map<String, Object> errors) {
        if (node == null || node.isNull()) {
            return null;
        }
        BigDecimal value;
        try {
            value = node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText().trim());
        } catch (NumberFormatException cause) {
            errors.put("unitPriceYuanPerTon", "单价必须是数字。");
            return null;
        }
        if (value.signum() <= 0) {
            errors.put("unitPriceYuanPerTon", "单价必须大于 0；填 0 不等于便宜，等于没填。");
            return null;
        }
        if (value.compareTo(MAX_PRICE) >= 0) {
            errors.put("unitPriceYuanPerTon", "单价超出可存储范围。");
            return null;
        }
        return value.setScale(PRICE_SCALE, RoundingMode.HALF_UP);
    }

    private static PriceItem toItem(Row row) {
        return new PriceItem(String.valueOf(row.priceId()), row.materialId(), row.materialName(),
                row.materialType(), MaterialPriceModels.labelOf(row.materialType()),
                row.specification(), row.effectiveDate().toString(), row.unitPriceYuanPerTon(),
                row.current(),
                row.supersedesPriceId() == null ? null : String.valueOf(row.supersedesPriceId()),
                row.reason(), row.operatorName(),
                row.recordedAt() == null ? null : row.recordedAt().toString(), row.version());
    }
}
