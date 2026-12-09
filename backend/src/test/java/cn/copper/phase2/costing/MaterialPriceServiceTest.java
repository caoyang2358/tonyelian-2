package cn.copper.phase2.costing;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.costing.MaterialPriceModels.CurrentPrice;
import cn.copper.phase2.costing.MaterialPriceModels.PriceTarget;
import cn.copper.phase2.costing.MaterialPriceModels.PriceWriteResult;
import cn.copper.phase2.costing.MaterialPriceRepository.Row;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 物料单价解析与维护的规则测试。
 *
 * <p>这些用例守的是「不给出假数」：没维护单价时不能返回 0，<b>也不能拿别人的价顶上</b>
 * （2026-12-09 去掉铜板价回落与铜市场参考价），<b>同类型不同规格必须各用各的价</b>，
 * 同日重复不能悄悄覆盖。</p>
 */
class MaterialPriceServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 6);

    private MaterialPriceRepository repository;
    private IdempotencyService idempotency;
    private MaterialPriceService service;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        repository = mock(MaterialPriceRepository.class);
        ChangeLogRepository changeLog = mock(ChangeLogRepository.class);
        idempotency = mock(IdempotencyService.class);
        DataClock clock = mock(DataClock.class);
        when(clock.today()).thenReturn(TODAY);
        // 幂等外壳直接执行动作，测试关心的是动作本身的规则。
        when(idempotency.execute(anyString(), anyString(), any(), any(), any()))
                .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(4)).get());
        service = new MaterialPriceService(repository, changeLog, idempotency, clock);
    }

    private static PriceTarget target(long id, String type, String name, String spec) {
        return new PriceTarget(id, "CODE-" + id, name, type,
                MaterialPriceModels.labelOf(type), spec);
    }

    private static Row row(long id, Long materialId, String type, String date, String price,
                           boolean current) {
        return new Row(id, materialId, type, LocalDate.parse(date), new BigDecimal(price), null,
                current, null, "张三", LocalDateTime.of(2026, 12, 1, 9, 0), 0, null, null, null);
    }

    /** 三件实物：铜板、Φ8 铜杆、Φ2.6 铜丝。 */
    private void threeMaterials() {
        when(repository.priceTargets()).thenReturn(List.of(
                target(1, "COPPER_PLATE", "铜板", ""),
                target(2, "COPPER_ROD", "Φ8 铜杆", "Φ8"),
                target(9002, "FINISHED_WIRE", "Φ2.6 铜丝", "Φ2.6")));
    }

    @Test
    @DisplayName("一种价都没有时三件物料都是空值，不给 0")
    void noPriceReturnsNullNotZero() {
        threeMaterials();
        when(repository.currentAsOf(anyLong(), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices).hasSize(3);
        assertThat(prices).allSatisfy(price -> {
            assertThat(price.unitPriceYuanPerTon()).isNull();
            assertThat(price.effectiveDate()).isNull();
        });
    }

    /**
     * 本次改造的核心之一：只有铜板有价时，铜杆铜丝保持「未维护」。
     *
     * <p>2026-12-09 之前它们会借铜板那 74,500，行内标「借用铜板价」。看着像三件都值钱，
     * 实际两件缺价；而铜杆是浇铸出来的、铜丝是拉拔出来的，拿铜板价乘它们的吨数
     * 等于假设三者同质，加工增值被抹成零。</p>
     */
    @Test
    @DisplayName("铜板有价不等于铜杆铜丝有价，未定价就留空，不借铜板价")
    void platePriceDoesNotLeakToOtherMaterials() {
        threeMaterials();
        when(repository.currentAsOf(eq(1L), any()))
                .thenReturn(Optional.of(row(2, 1L, "COPPER_PLATE", "2026-12-02", "74500", true)));
        when(repository.currentAsOf(eq(2L), any())).thenReturn(Optional.empty());
        when(repository.currentAsOf(eq(9002L), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices.get(0).unitPriceYuanPerTon()).isEqualByComparingTo("74500");
        assertThat(prices.get(1).unitPriceYuanPerTon()).isNull();
        assertThat(prices.get(2).unitPriceYuanPerTon()).isNull();
    }

    /**
     * 同一类型的不同规格是两件物料，各用各的价。
     *
     * <p>改造前价格挂在 {@code material_type} 上，Φ2.0 与 Φ2.6 共用一条
     * {@code FINISHED_WIRE} 的价；新增一个规格会直接拿到另一个规格的数，且没有任何提示。</p>
     */
    @Test
    @DisplayName("同类型不同规格各用各的价，不串")
    void sameTypeDifferentSpecsPickOwnPrice() {
        when(repository.priceTargets()).thenReturn(List.of(
                target(9002, "FINISHED_WIRE", "Φ2.6 铜丝", "Φ2.6"),
                target(9010, "FINISHED_WIRE", "Φ2.0 铜丝", "Φ2.0")));
        when(repository.currentAsOf(eq(9002L), any()))
                .thenReturn(Optional.of(row(10, 9002L, "FINISHED_WIRE", "2026-12-01", "63226.67", true)));
        when(repository.currentAsOf(eq(9010L), any()))
                .thenReturn(Optional.of(row(11, 9010L, "FINISHED_WIRE", "2026-12-01", "63800", true)));

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices.get(0).materialId()).isEqualTo(9002L);
        assertThat(prices.get(0).unitPriceYuanPerTon()).isEqualByComparingTo("63226.67");
        assertThat(prices.get(1).materialId()).isEqualTo(9010L);
        assertThat(prices.get(1).unitPriceYuanPerTon()).isEqualByComparingTo("63800");
        assertThat(prices.get(1).specification()).isEqualTo("Φ2.0");
    }

    /**
     * 同日同主体再录一次：不再拒绝，改为停用旧行、以新行承接。
     *
     * <p>这是「更正原价」停用后修录入错误的唯一路径（2026-12-03）。旧行整体保留、
     * 只把 is_current 置 0，并把主键记到新行的 supersedes_price_id 上，价格沿革不断。</p>
     */
    @Test
    @DisplayName("同日同物料重复录入时以新录的为准并保留旧行")
    void duplicateSameDayOverrides() {
        PriceTarget plate = target(1, "COPPER_PLATE", "铜板", "");
        when(repository.priceTarget(1L)).thenReturn(Optional.of(plate));
        when(repository.existsCurrent(eq(1L), eq(TODAY), isNull())).thenReturn(true);
        when(repository.currentAt(eq(1L), eq(TODAY)))
                .thenReturn(Optional.of(row(9100, 1L, "COPPER_PLATE", "2026-12-06", "70000", true)));
        when(repository.insert(anyLong(), any(), any(), any(), any(), any(), anyString()))
                .thenReturn(9300L);
        when(repository.nextEffectiveDate(eq(1L), any(), anyLong())).thenReturn(Optional.empty());

        PriceWriteResult result = service.create(body("""
                {"requestId":"r1","materialId":1,"effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":73000,"operatorName":"张三"}
                """));

        verify(repository).deactivate(9100L);
        verify(repository).insert(eq(1L), eq("COPPER_PLATE"), any(), any(), eq(9100L), any(), anyString());
        assertThat(result.materialId()).isEqualTo(1L);
        assertThat(result.materialName()).isEqualTo("铜板");
    }

    @Test
    @DisplayName("单价填 0 视为没填，直接拒绝")
    void zeroPriceRejected() {
        assertFieldError(() -> service.create(body("""
                {"requestId":"r1","materialId":1,"effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":0,"operatorName":"张三"}
                """)), "unitPriceYuanPerTon", "单价");
    }

    @Test
    @DisplayName("按类型筛选时不接受非含铜物料类型")
    void nonCopperTypeRejected() {
        BusinessException error = catchThrowableOfType(
                () -> service.search("SCRAP", null, false, 1, 20), BusinessException.class);

        assertThat(error).isNotNull();
        assertThat(String.valueOf(error.details().get("fields"))).contains("含铜物料");
    }

    /**
     * 只给类型不给物料时拒绝。
     *
     * <p>这也是旧请求形态之一：{@code materialType=COPPER_PLATE} 一条价，谁也说不清
     * 它是哪一件铜板的。类型级定价会让新增规格直接继承别家的价。</p>
     */
    @Test
    @DisplayName("只给物料类型不给具体物料时拒绝")
    void typeWithoutMaterialRejected() {
        assertFieldError(() -> service.create(body("""
                {"requestId":"r1","materialType":"COPPER_PLATE","effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":73000,"operatorName":"张三"}
                """)), "materialId", "请选择要维护单价的物料");
    }

    /**
     * 旧口径的「铜市场参考价」不能再登记。
     *
     * <p>2026-12-09 去掉这条估值基准：它与库存页「按参考铜价估算库存」回答同一个问题，
     * 存下来第二天就过期，还会让未定价物料被顶上一个看起来合理的数。现在铜价只走
     * 「现场手输、按次试算」。放开的话会写出一条 {@code material_id} 为空的价，
     * 谁也引用不到。</p>
     */
    @Test
    @DisplayName("旧口径的铜市场参考价不能再登记，必须先选物料")
    void marketReferenceNoLongerAccepted() {
        assertFieldError(() -> service.create(body("""
                {"requestId":"r1","materialType":"COPPER_RAW","effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":60000,"operatorName":"张三"}
                """)), "materialId", "请选择要维护单价的物料");
    }

    @Test
    @DisplayName("物料不存在时拒绝，不把价挂到不存在的物料上")
    void unknownMaterialRejected() {
        when(repository.priceTarget(1L)).thenReturn(Optional.empty());

        assertFieldError(() -> service.create(body("""
                {"requestId":"r1","materialId":1,"effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":73000,"operatorName":"张三"}
                """)), "materialId", "不存在");
    }

    @Test
    @DisplayName("更正停用原行并插入承接行，原行保留")
    void correctionSupersedesOriginal() {
        Row current = row(11, 1L, "COPPER_PLATE", "2026-12-01", "73000", true);
        when(repository.lockRow(11)).thenReturn(Optional.of(current));
        when(repository.existsCurrent(eq(1L), eq(LocalDate.of(2026, 12, 1)), eq(11L)))
                .thenReturn(false);
        when(repository.insert(eq(1L), eq("COPPER_PLATE"), any(), any(), eq(11L), anyString(), anyString()))
                .thenReturn(12L);
        when(repository.nextEffectiveDate(eq(1L), any(), anyLong()))
                .thenReturn(Optional.empty());
        when(repository.priceTarget(1L)).thenReturn(Optional.of(target(1, "COPPER_PLATE", "铜板", "")));

        PriceWriteResult result = service.correct("11", body("""
                {"requestId":"r2","expectedVersion":0,"reason":"录入错误，按合同价为 73,500",
                 "operatorName":"张三","changes":{"unitPriceYuanPerTon":73500}}
                """));

        verify(repository).deactivate(11);
        assertThat(result.priceId()).isEqualTo("12");
        assertThat(result.supersedesPriceId()).isEqualTo("11");
        assertThat(result.unitPriceYuanPerTon()).isEqualByComparingTo("73500");
        // 只改单价不改日期，生效日沿用原行。
        assertThat(result.effectiveDate()).isEqualTo("2026-12-01");
    }

    /** 旧口径那条价的 material_id 为空，更正它只会写出一条谁也引用不到的价。 */
    @Test
    @DisplayName("旧口径的铜市场参考价不能再更正")
    void legacyMarketReferenceCannotBeCorrected() {
        when(repository.lockRow(13)).thenReturn(Optional.of(
                row(13, null, "COPPER_RAW", "2026-12-01", "60000", true)));

        BusinessException error = catchThrowableOfType(() -> service.correct("13", body("""
                {"requestId":"r2","expectedVersion":0,"reason":"改价","operatorName":"张三",
                 "changes":{"unitPriceYuanPerTon":61000}}
                """)), BusinessException.class);

        assertThat(error).isNotNull();
        assertThat(String.valueOf(error.details().get("fields"))).contains("旧口径");
        verify(repository, never()).deactivate(anyLong());
    }

    @Test
    @DisplayName("更正必须填写原因，否则日后无法解释这次改动")
    void correctionRequiresReason() {
        assertFieldError(() -> service.correct("11", body("""
                {"requestId":"r2","expectedVersion":0,"operatorName":"张三",
                 "changes":{"unitPriceYuanPerTon":73500}}
                """)), "reason", "原因");

        verify(repository, never()).deactivate(anyLong());
    }

    /** 字段级错误放在 {@code details.fields} 里，异常自身的 message 只是一句通用提示。 */
    private static void assertFieldError(ThrowingCallable call, String field, String fragment) {
        BusinessException error = catchThrowableOfType(call, BusinessException.class);
        assertThat(error).isNotNull();
        Object fields = error.details().get("fields");
        assertThat(fields).isInstanceOf(Map.class);
        assertThat(String.valueOf(((Map<?, ?>) fields).get(field))).contains(fragment);
    }

    private JsonNode body(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception cause) {
            throw new IllegalStateException(cause);
        }
    }
}
