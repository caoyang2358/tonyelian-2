package cn.copper.phase2.planning;

import cn.copper.phase2.costing.CostQueryService;
import cn.copper.phase2.costing.CostRunService;
import cn.copper.phase2.production.StockService;
import cn.copper.phase2.production.ProductionCommandService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.Rollback;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Explicitly opt in against the migrated local development database; all business rows are rolled back. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_LOCAL_PLANNING_FLOW", matches = "1")
@Transactional
@Rollback
class LocalPlanningFlowTest {
    @Autowired PlanningService planning;
    @Autowired PlanningRepository repository;
    @Autowired InventoryOperations inventory;
    @Autowired StockService stock;
    @Autowired CostRunService costing;
    @Autowired CostQueryService costQueries;
    @Autowired ProductionCommandService production;
    @Autowired JdbcTemplate jdbc;

    private static String key() { return UUID.randomUUID().toString(); }
    private static LocalDate today() { return LocalDate.now(ZoneId.of("Asia/Shanghai")); }

    @Test void purchaseAndIssueThenDeliverOnceAndCalculateActualCost() {
        String tag = key().substring(0, 8);
        String date = today().toString();
        var material = planning.createMaterial(new PlanningModels.MaterialWrite(key(), "TEST-"+tag, "测试铜丝",
                "TEST-"+tag, "自动回滚测试"));
        var receipt = new InventoryOperations.MovementWrite(key(), material.id(), "PURCHASE_RECEIPT", date,
                "3.000", "300.00", "测试员", "外购到账");
        assertThat(inventory.move(receipt).movementId()).isEqualTo(inventory.move(receipt).movementId());
        inventory.move(new InventoryOperations.MovementWrite(key(), material.id(), "OTHER_ISSUE", date,
                "0.500", null, "测试员", "样品领用"));
        var order = planning.createOrder(new PlanningModels.OrderWrite(key(), "TEST-"+tag, "测试客户",
                material.id(), "1.200", date, null, "180.00", true, "测试员"));
        var command = new InventoryOperations.DeliveryWrite(key(), order.version(), date, "测试员", "订单交付");
        assertThat(inventory.deliver(order.id(), command)).isEqualTo(inventory.deliver(order.id(), command));
        assertThat(stock.readBalance(Long.parseLong(material.id())).physicalTon()).isEqualByComparingTo("1.300");
        assertThat(planning.order(order.id()).deliveryResult()).isEqualTo("FULL_DELIVERED");
        costing.recalculate(Map.of("requestId",key(),"reason","验证实际出库成本","operatorName","测试员"));
        var cost = (Map<?,?>)costQueries.orderDetail(Long.parseLong(order.id())).get("cost");
        assertThat(cost.get("totalCostAmountYuan")).isEqualTo("120.00");
    }

    @Test void rodOrderUsesStockFirstThenCreatesOnlyRodTask() {
        long rodId = repository.materialId("COPPER-ROD-PHI8");
        String materialId = String.valueOf(rodId);
        LocalDate now = today();
        BigDecimal available = inventory.available(rodId,stock.lockBalance(rodId).physicalTon());
        inventory.move(new InventoryOperations.MovementWrite(key(), materialId, "PURCHASE_RECEIPT", now.toString(),
                "2.000","200.00","测试员","测试现货"));
        BigDecimal requested = available.max(BigDecimal.ZERO).add(new BigDecimal("3.000"));
        var order = planning.createOrder(new PlanningModels.OrderWrite(key(),"TEST-"+key(),"测试客户",materialId,
                requested.toPlainString(),now.plusDays(8).toString(),null,null,false,"测试员"));
        var plan = planning.confirmPlan(new PlanningModels.PlanConfirmationWrite(key(),order.id(),order.version(),
                null,now.plusDays(1).toString(),null,"测试编制计划","测试员"));
        assertThat(plan.netNewRodTon()).isEqualTo("1.000");
        assertThat(plan.taskIds()).hasSize(1);
        var task = repository.planTasks(now.plusDays(1),plan.completionDate()).stream()
                .filter(t -> t.taskId().equals(plan.taskIds().get(0))).findFirst().orElseThrow();
        assertThat(task.materialId()).isEqualTo(materialId);
        assertThat(task.orderNumbers()).isEqualTo(planning.order(order.id()).orderNo());
        production.recordRodOutput(Long.parseLong(task.taskId()),Map.of(
                "requestId",key(),"expectedVersion",task.version(),"actualDate",now.toString(),
                "qualifiedQuantityTon","0.400","operatorName","测试员"));
        assertThat(planning.order(order.id()).allocatedTon()).isEqualTo(requested.subtract(new BigDecimal("0.600")).toPlainString());
        jdbc.update("UPDATE p2_plan_task SET status='COMPLETED' WHERE task_id=?",Long.parseLong(task.taskId()));
        var supplement=planning.confirmPlan(new PlanningModels.PlanConfirmationWrite(key(),order.id(),
                planning.order(order.id()).version(),null,now.plusDays(1).toString(),null,"缺量补产","测试员"));
        assertThat(supplement.netNewRodTon()).isEqualTo("0.600");
        assertThat(supplement.taskIds()).hasSize(1);
        assertThat(planning.order(order.id()).plannedQuantityTon()).isEqualTo("1.600");
    }
}
