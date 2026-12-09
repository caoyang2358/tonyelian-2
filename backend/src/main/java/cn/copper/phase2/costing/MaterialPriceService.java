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
 * 物料单价的维护（新增生效价、更正原价）与「当日该用哪个价」的解析。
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
 * 一条类型级的价会让新增规格直接拿到别家的价。</p>
 *
 * <p><b>不回落、不借用</b>（2026-12-09）。原先某件物料没定价时会借铜板价、再退到一条
 * 纯铜基准价，返回里标 {@code inherited=true} 提示这是借的。这套回落被去掉了，理由有两条：</p>
 * <ol>
 *   <li>铜杆是浇铸出来的、铜丝是拉拔出来的，它们与铜板不是同一件东西，价也不该相同。
 *       拿铜板价去乘铜杆，等于假设二者同质——加工环节的增值被抹平，算出来的估值不是
 *       这件物料的价。</li>
 *   <li>回落让「未定价」看不出来。三件物料里只有铜板有价时，页面三行都给数、都标「借用」，
 *       看起来像都维护过了；实际是两件缺价，而缺的那两件恰恰是要人去补的。</li>
 * </ol>
 * <p>现在没价就是没价：{@code unitPriceYuanPerTon = null}，页面显示「未维护单价」，
 * 由人按实际采购/加工成本各自维护一条。铜价想按市价看一眼，去库存页的「按参考铜价估算库存」
 * 手输一个价试算——铜价每天在变，存下来第二天就是错的数。</p>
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
        String resolvedType = normalizeType(materialType);
        boolean history = Boolean.TRUE.equals(includeHistory);

        List<Row> rows = repository.search(resolvedType, materialId, history,
                (resolvedPage - 1) * resolvedSize, resolvedSize);
        long total = repository.count(resolvedType, materialId, history);
        LocalDate asOf = clock.today();
        List<CurrentPrice> currents = currentPrices(asOf);

        return new PricePage(rows.stream().map(MaterialPriceService::toItem).toList(),
                resolvedPage, resolvedSize, total, asOf.toString(), currents,
                // 「有没有维护过单价」看的是单价是否有值：一条价都没有时全部为 null，
                // 不能靠别的标志位推断。
                currents.stream().anyMatch(price -> price.unitPriceYuanPerTon() != null));
    }

    /**
     * 当日各件物料实际采用的价——只有它自己的价，没有任何回落。
     *
     * <p>顺序按物料编号，与库存表的阅读顺序一致；前端不重排。没维护过的物料也在列表里，
     * 单价为 null，这样页面能一次说清「哪几件还没定价」，不用拿库存表去减。</p>
     */
    public List<CurrentPrice> currentPrices(LocalDate asOf) {
        LocalDate on = asOf == null ? clock.today() : asOf;
        List<PriceTarget> targets = repository.priceTargets();
        List<CurrentPrice> result = new ArrayList<>();
        for (PriceTarget target : targets) {
            Optional<Row> row = repository.currentAsOf(target.materialId(), on);
            result.add(row
                    .map(found -> toCurrent(target, found))
                    // 没定过价：给 null，不给 0，也不借用别人的价。
                    .orElseGet(() -> new CurrentPrice(target.materialId(), target.materialCode(),
                            target.materialName(), target.materialType(), target.materialTypeLabel(),
                            target.specification(), null, null)));
        }
        return result;
    }

    /** 某件物料当日采用的价；没有维护过时返回的记录里单价为 null。 */
    public Optional<CurrentPrice> currentPriceOf(long materialId, LocalDate asOf) {
        return currentPrices(asOf).stream()
                .filter(price -> price.materialId() != null && price.materialId() == materialId)
                .findFirst();
    }

    private static CurrentPrice toCurrent(PriceTarget target, Row row) {
        return new CurrentPrice(target.materialId(), target.materialCode(), target.materialName(),
                target.materialType(), target.materialTypeLabel(), target.specification(),
                row.unitPriceYuanPerTon(), row.effectiveDate().toString());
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
        long scope = request.materialId();

        // 同一天同一物料再录一次：以新录的为准，旧行退出当前有效集合。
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
        after.put("materialId", String.valueOf(request.materialId()));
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

        // 旧口径的「铜市场参考价」（material_id 为空）已经没有页面在维护，也不能再更正：
        // 它不对应任何库存物料，改它只会写出一条谁也引用不到的价。
        if (current.materialId() == null) {
            throw BusinessException.invalid("priceId",
                    "这条是旧口径的铜市场参考价，已停用；请对具体物料的单价操作。");
        }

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
        long scope = current.materialId();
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
        long scope = materialId;
        LocalDate to = repository.nextEffectiveDate(scope, effectiveDate, priceId)
                .map(next -> next.minusDays(1)).orElse(null);
        String materialName = repository.priceTarget(materialId)
                .map(PriceTarget::materialName).orElse(null);
        return new PriceWriteResult(String.valueOf(priceId), 0, materialId, materialName,
                materialType, MaterialPriceModels.labelOf(materialType), effectiveDate.toString(),
                unitPrice, effectiveDate.toString(), to == null ? null : to.toString(),
                supersedesPriceId);
    }

    /** 同一物料同一生效日只能有一条当前有效价；冲突时指向原价让用户去核对。 */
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

        // 单价必须挂在具体物料上。类型不单独收：铜丝有多个规格，只给类型写不清是哪一件，
        // 而「按类型定价」正是这套模型要避免的事。
        String materialType = null;
        if (materialId == null) {
            errors.put("materialId", "请选择要维护单价的物料：铜板、铜杆或某个规格的铜丝。");
        } else {
            PriceTarget target = repository.priceTarget(materialId).orElse(null);
            if (target == null) {
                errors.put("materialId", "该物料不存在或已停用，无法为其维护单价。");
            } else {
                materialType = target.materialType();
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
        // 出现但为空表示「要改成空」，后者对单价和生效日都不合法，必须报出来。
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

    private static String normalizeType(String materialType) {
        if (materialType == null || materialType.isBlank()) {
            return null;
        }
        String upper = materialType.trim().toUpperCase();
        if (!MaterialPriceModels.MATERIAL_TYPES.contains(upper)) {
            throw BusinessException.invalid("materialType",
                    "只有含铜物料可以维护单价：" + String.join("、",
                            MaterialPriceModels.MATERIAL_TYPES.stream()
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
