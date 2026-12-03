package cn.copper.phase2.costing;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.costing.MaterialPriceModels.CurrentPrice;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
 * 铜价解析与维护的规则测试。
 *
 * <p>这些用例守的是「不给出假数」：没维护铜价时不能返回 0，铜杆铜丝借用铜板价时
 * 必须标明是借的，同日重复不能悄悄覆盖。</p>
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

    private static Row row(long id, String type, String date, String price, boolean current) {
        return new Row(id, type, LocalDate.parse(date), new BigDecimal(price), null, current,
                null, "张三", LocalDateTime.of(2026, 12, 1, 9, 0), 0);
    }

    @Test
    @DisplayName("一种价都没有时返回空值，不给 0")
    void noPriceReturnsNullNotZero() {
        when(repository.currentAsOf(anyString(), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices).hasSize(3);
        assertThat(prices).allSatisfy(price -> {
            assertThat(price.unitPriceYuanPerTon()).isNull();
            assertThat(price.effectiveDate()).isNull();
        });
    }

    @Test
    @DisplayName("只维护铜板价时，铜杆铜丝借用并标明这是借的")
    void rodAndWireInheritPlatePrice() {
        when(repository.currentAsOf(eq("COPPER_PLATE"), any()))
                .thenReturn(Optional.of(row(1, "COPPER_PLATE", "2026-12-01", "73000.0000000000", true)));
        when(repository.currentAsOf(eq("COPPER_ROD"), any())).thenReturn(Optional.empty());
        when(repository.currentAsOf(eq("FINISHED_WIRE"), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        CurrentPrice plate = prices.get(0);
        assertThat(plate.inherited()).isFalse();
        assertThat(plate.unitPriceYuanPerTon()).isEqualByComparingTo("73000");

        CurrentPrice rod = prices.get(1);
        assertThat(rod.inherited()).isTrue();
        assertThat(rod.sourceMaterialType()).isEqualTo("COPPER_PLATE");
        assertThat(rod.unitPriceYuanPerTon()).isEqualByComparingTo("73000");
    }

    @Test
    @DisplayName("铜杆单独定过价时优先用自有价")
    void ownPriceWins() {
        when(repository.currentAsOf(eq("COPPER_PLATE"), any()))
                .thenReturn(Optional.of(row(1, "COPPER_PLATE", "2026-12-01", "73000", true)));
        when(repository.currentAsOf(eq("COPPER_ROD"), any()))
                .thenReturn(Optional.of(row(2, "COPPER_ROD", "2026-12-02", "75500", true)));
        when(repository.currentAsOf(eq("FINISHED_WIRE"), any())).thenReturn(Optional.empty());

        List<CurrentPrice> prices = service.currentPrices(TODAY);

        assertThat(prices.get(1).inherited()).isFalse();
        assertThat(prices.get(1).unitPriceYuanPerTon()).isEqualByComparingTo("75500");
        assertThat(prices.get(2).inherited()).isTrue();
    }

    @Test
    @DisplayName("同日同物料已有价时不覆盖，提示改用更正")
    void duplicateSameDayRejected() {
        when(repository.existsCurrent(eq("COPPER_PLATE"), eq(TODAY), isNull())).thenReturn(true);

        assertThatThrownBy(() -> service.create(body("""
                {"requestId":"r1","materialType":"COPPER_PLATE","effectiveDate":"2026-12-06",
                 "unitPriceYuanPerTon":73000,"operatorName":"张三"}
                """)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("更正");

        verify(repository, never()).insert(anyString(), any(), any(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("单价填 0 视为没填，直接拒绝")
    void zeroPriceRejected() {
        assertFieldError(() -> service.create(body("""
                {"requestId":"r1","materialType":"COPPER_PLATE","effectiveDate":"2026-12-06",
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

    @Test
    @DisplayName("更正停用原行并插入承接行，原行保留")
    void correctionSupersedesOriginal() {
        Row current = row(11, "COPPER_PLATE", "2026-12-01", "73000", true);
        when(repository.lockRow(11)).thenReturn(Optional.of(current));
        when(repository.existsCurrent(eq("COPPER_PLATE"), eq(LocalDate.of(2026, 12, 1)), eq(11L)))
                .thenReturn(false);
        when(repository.insert(eq("COPPER_PLATE"), any(), any(), eq(11L), anyString(), anyString()))
                .thenReturn(12L);
        when(repository.nextEffectiveDate(eq("COPPER_PLATE"), any(), anyLong()))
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
