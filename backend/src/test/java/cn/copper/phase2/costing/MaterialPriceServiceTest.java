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
 * <p>这些用例守的是「不给出假数」：没维护单价时不能返回 0，物料借用纯铜基准价时
 * 必须标明是借的，铜板价与铜原材料价必须各管各的，<b>同类型不同规格必须各用各的价</b>，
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
    @DisplayName("一种价都没有时返回空值，不给 0")
    void noPriceReturnsNullNotZero() {
        threeMaterials();
        when(repository.currentAsOf(anyLong(), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices).hasSize(4);
        assertThat(prices).allSatisfy(price -> {
            assertThat(price.unitPriceYuanPerTon()).isNull();
            assertThat(price.effectiveDate()).isNull();
        });
    }

    @Test
    @DisplayName("只维护纯铜基准价时，三件物料都借用并标明这是借的")
    void materialsInheritRawPrice() {
        threeMaterials();
        when(repository.currentAsOf(eq(MaterialPriceRepository.BASE_SCOPE), any()))
                .thenReturn(Optional.of(row(1, null, "COPPER_RAW", "2026-12-01", "73000", true)));
        when(repository.currentAsOf(eq(1L), any())).thenReturn(Optional.empty());
        when(repository.currentAsOf(eq(2L), any())).thenReturn(Optional.empty());
        when(repository.currentAsOf(eq(9002L), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices).hasSize(4);
        // 前三件物料全部借用；最后一条是基准价自己，不算借。
        assertThat(prices.subList(0, 3)).allSatisfy(price -> {
            assertThat(price.inherited()).isTrue();
            assertThat(price.sourceMaterialType()).isEqualTo("COPPER_RAW");
            assertThat(price.unitPriceYuanPerTon()).isEqualByComparingTo("73000");
        });
        assertThat(prices.get(3).materialId()).isNull();
        assertThat(prices.get(3).materialType()).isEqualTo("COPPER_RAW");
        assertThat(prices.get(3).inherited()).isFalse();
    }

    @Test
    @DisplayName("铜板价与纯铜基准价各管各的：铜板不借用基准价")
    void platePriceIsNotRawPrice() {
        threeMaterials();
        when(repository.currentAsOf(eq(MaterialPriceRepository.BASE_SCOPE), any()))
                .thenReturn(Optional.of(row(1, null, "COPPER_RAW", "2026-12-01", "71000", true)));
        when(repository.currentAsOf(eq(1L), any()))
                .thenReturn(Optional.of(row(2, 1L, "COPPER_PLATE", "2026-12-02", "74500", true)));
        when(repository.currentAsOf(eq(2L), any())).thenReturn(Optional.empty());
        when(repository.currentAsOf(eq(9002L), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices.get(0).inherited()).isFalse();
        assertThat(prices.get(0).unitPriceYuanPerTon()).isEqualByComparingTo("74500");
        // 铜杆没有自己的价，借的是 71000 的纯铜价，不是 74500 的铜板价。
        assertThat(prices.get(1).inherited()).isTrue();
        assertThat(prices.get(1).unitPriceYuanPerTon()).isEqualByComparingTo("71000");
    }

    @Test
    @DisplayName("铜杆单独定过价时优先用自有价")
    void ownPriceWins() {
        threeMaterials();
        when(repository.currentAsOf(eq(MaterialPriceRepository.BASE_SCOPE), any()))
                .thenReturn(Optional.of(row(1, null, "COPPER_RAW", "2026-12-01", "73000", true)));
        when(repository.currentAsOf(eq(1L), any())).thenReturn(Optional.empty());
        when(repository.currentAsOf(eq(2L), any()))
                .thenReturn(Optional.of(row(2, 2L, "COPPER_ROD", "2026-12-02", "75500", true)));
        when(repository.currentAsOf(eq(9002L), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices.get(1).inherited()).isFalse();
        assertThat(prices.get(1).unitPriceYuanPerTon()).isEqualByComparingTo("75500");
        assertThat(prices.get(2).inherited()).isTrue();
    }

    /**
     * 本次改造的核心：同一类型的不同规格是两件物料，各用各的价。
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
        when(repository.currentAsOf(eq(MaterialPriceRepository.BASE_SCOPE), any()))
                .thenReturn(Optional.empty());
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
        when(repository.insert(any(), any(), any(), any(), any(), any(), anyString()))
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
    @DisplayName("非含铜物料不能维护铜价")
    void nonCopperTypeRejected() {
        assertFieldError(() -> service.create(body("""
                {"requestId":"r1","materialType":"SCRAP","effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":73000,"operatorName":"张三"}
                """)), "materialType", "含铜物料");
    }

    /**
     * 只给类型不给物料时拒绝。
     *
     * <p>这正是改造前的老请求形态：{@code materialType=COPPER_PLATE} 一条价，谁也说不清
     * 它是哪一件铜板的。放开的话会写出一条 {@code material_id} 为空的铜板价，
     * 而空 material_id 在表上等于「纯铜基准价」，一条铜板价会跑去当全库的估值基准。</p>
     */
    @Test
    @DisplayName("只给物料类型不给具体物料时拒绝，避免铜板价冒充基准价")
    void typeWithoutMaterialRejected() {
        assertFieldError(() -> service.create(body("""
                {"requestId":"r1","materialType":"COPPER_PLATE","effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":73000,"operatorName":"张三"}
                """)), "materialId", "具体物料");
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
    @DisplayName("纯铜基准价不选物料即可登记")
    void basePriceNeedsNoMaterial() {
        when(repository.existsCurrent(eq(MaterialPriceRepository.BASE_SCOPE), eq(TODAY), isNull()))
                .thenReturn(false);
        when(repository.insert(isNull(), eq("COPPER_RAW"), any(), any(), isNull(), any(), anyString()))
                .thenReturn(9400L);
        when(repository.nextEffectiveDate(eq(MaterialPriceRepository.BASE_SCOPE), any(), anyLong()))
                .thenReturn(Optional.empty());

        PriceWriteResult result = service.create(body("""
                {"requestId":"r1","materialType":"COPPER_RAW","effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":60000,"operatorName":"张三"}
                """));

        assertThat(result.materialId()).isNull();
        assertThat(result.materialType()).isEqualTo("COPPER_RAW");
        assertThat(result.materialName()).isEqualTo("铜原材料（纯铜基准）");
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
