package cn.copper.phase2.planning;

import cn.copper.phase2.costing.CostQueryService;
import cn.copper.phase2.costing.CostRunService;
import cn.copper.phase2.production.StockService;
import cn.copper.phase2.production.ProductionCommandService;
import cn.copper.phase2.production.ProductionQueryService;
import cn.copper.phase2.production.DayStatusService;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    @Autowired ProductionQueryService productionQueries;
    @Autowired DayStatusService dayStatus;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlanCancellation cancellation;

    private static String key() { return UUID.randomUUID().toString(); }
    private static LocalDate today() { return LocalDate.now(ZoneId.of("Asia/Shanghai")); }

    private void registerRod(long taskId,long version,LocalDate date,String quantity) {
        String plate = String.valueOf(repository.materialId("COPPER-PLATE"));
        inventory.move(new InventoryOperations.MovementWrite(key(),plate,"OTHER_RECEIPT",date.toString(),
                quantity,"100.00","测试员","核对前入库测试"));
        production.recordPlateInput(taskId,Map.of("requestId",key(),"expectedVersion",version,
                "actualDate",date.toString(),"inputQuantityTon",quantity,"operatorName","测试员"));
        production.recordRodOutput(taskId,Map.of("requestId",key(),"expectedVersion",version+1,
                "actualDate",date.toString(),"qualifiedQuantityTon",quantity,"operatorName","测试员"));
    }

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
        assertThat(planning.order(order.id()).preparedTon()).isEqualTo("0.000");
        assertThat(planning.order(order.id()).shortageTon()).isEqualTo("1.200");
        var allocation = new InventoryOperations.AllocateWrite(key(),order.version(),"0.700","测试员");
        assertThat(inventory.allocate(order.id(),allocation)).isEqualTo(inventory.allocate(order.id(),allocation));
        var prepared = planning.order(order.id());
        assertThat(prepared.preparedTon()).isEqualTo("0.700");
        assertThat(prepared.shortageTon()).isEqualTo("0.500");
        assertThat(prepared.stockOnlyPlan()).isFalse();
        var balance=repository.inventory().stream().filter(i->i.materialId().equals(material.id())).findFirst().orElseThrow();
        assertThat(balance.physicalQuantityTon()).isEqualTo("2.500");
        assertThat(balance.orderReservedTon()).isEqualTo("0.700");
        assertThat(balance.availableQuantityTon()).isEqualTo("1.800");
        var command = new InventoryOperations.DeliveryWrite(key(), prepared.version(), date, "测试员", "订单交付");
        assertThat(inventory.deliver(order.id(), command)).isEqualTo(inventory.deliver(order.id(), command));
        assertThat(stock.readBalance(Long.parseLong(material.id())).physicalTon()).isEqualByComparingTo("1.300");
        assertThat(planning.order(order.id()).deliveryResult()).isEqualTo("FULL_DELIVERED");
        assertThat(planning.order(order.id()).preparedTon()).isEqualTo("0.000");
        assertThat(planning.order(order.id()).deliveredTon()).isEqualTo("1.200");
        assertThat(new BigDecimal(planning.order(order.id()).shortageTon())).isZero();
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
        var task = planning.planTasks(now.plusDays(1).toString(),plan.completionDate().toString(),1,100).items().stream()
                .filter(t -> t.taskId().equals(plan.taskIds().get(0))).findFirst().orElseThrow();
        assertThat(task.materialId()).isEqualTo(materialId);
        assertThat(task.orderNumbers()).isEqualTo(planning.order(order.id()).orderNo());
        var productionTasks = productionQueries.listTasks(Long.valueOf(task.workshopId()),
                Long.valueOf(order.id()), task.productionDate().toString(), task.productionDate().toString(),
                null, null, null, 1, 20);
        assertThat((java.util.List<?>) productionTasks.get("items")).singleElement().satisfies(item -> {
            var row = (Map<?, ?>) item;
            assertThat(row.get("taskId")).isEqualTo(task.taskId());
            assertThat(row.get("materialId")).isEqualTo(task.materialId());
            assertThat(row.get("plannedDate")).isEqualTo(task.productionDate().toString());
            assertThat(row.get("plannedQualifiedTon")).isEqualTo(task.plannedQualifiedTon());
        });
        BigDecimal rodBeforeWeighing = stock.readBalance(rodId).physicalTon();
        registerRod(Long.parseLong(task.taskId()),task.version(),now,"0.400");
        assertThat(stock.readBalance(rodId).physicalTon()).isEqualByComparingTo(rodBeforeWeighing);
        assertThat(planning.order(order.id()).preparedTon()).isEqualTo(requested.subtract(BigDecimal.ONE).toPlainString());
        long workshop=Long.parseLong(task.workshopId());
        var day=dayStatus.dayStatus(workshop,now.toString());
        dayStatus.confirmDay(workshop,now.toString(),Map.of("requestId",key(),"operatorName","测试员",
                "expectedVersion",day.get("version"),"expectedSourceRevision",day.get("sourceRevision")));
        assertThat(stock.readBalance(rodId).physicalTon()).isEqualByComparingTo(rodBeforeWeighing.add(new BigDecimal("0.400")));
        assertThat(planning.order(order.id()).allocatedTon()).isEqualTo(requested.subtract(new BigDecimal("0.600")).toPlainString());
        assertThat(planning.order(order.id()).preparedTon()).isEqualTo(requested.subtract(new BigDecimal("0.600")).toPlainString());
        var progress = planning.productionProgress(order.id()).tasks();
        assertThat(progress).hasSize(1);
        assertThat(progress.get(0).kind()).isEqualTo("ROD_OUTPUT");
        assertThat(progress.get(0).actualFrom()).isEqualTo(now);
        assertThat(progress.get(0).actualTon()).isEqualTo("0.400");
        jdbc.update("UPDATE p2_plan_task SET status='COMPLETED' WHERE task_id=?",Long.parseLong(task.taskId()));
        var supplement=planning.confirmPlan(new PlanningModels.PlanConfirmationWrite(key(),order.id(),
                planning.order(order.id()).version(),null,now.plusDays(1).toString(),null,"缺量补产","测试员"));
        assertThat(supplement.netNewRodTon()).isEqualTo("0.600");
        assertThat(supplement.taskIds()).hasSize(1);
        assertThat(planning.order(order.id()).plannedQuantityTon()).isEqualTo("1.600");
        var supplementalTask = planning.productionProgress(order.id()).tasks().stream()
                .filter(t->t.taskId().equals(supplement.taskIds().get(0))).findFirst().orElseThrow();
        registerRod(Long.parseLong(supplementalTask.taskId()),0,now,"0.200");
        var latestOrder=planning.order(order.id());
        assertThatThrownBy(()->cancellation.cancel(order.id(),new PlanningModels.PlanCancellationWrite(
                key(),supplement.planId(),latestOrder.version(),"测试有生产实绩时拒绝取消","测试员")))
                .hasMessageContaining("实际生产记录");
    }

    @Test void wireProgressShowsSharedRodSupplyAndStockSeparately() {
        LocalDate date=today();
        long rod=repository.materialId("COPPER-ROD-PHI8");
        inventory.move(new InventoryOperations.MovementWrite(key(),String.valueOf(rod),"PURCHASE_RECEIPT",
                date.toString(),"2.000","200.00","测试员","测试现货"));
        BigDecimal free=inventory.available(rod,stock.lockBalance(rod).physicalTon());
        assertThat(free).isPositive();
        String tag=key().substring(0,8);
        var wire=planning.createMaterial(new PlanningModels.MaterialWrite(key(),"TEST-"+tag,"测试铜丝","TEST-"+tag,"测试员"));
        var order=planning.createOrder(new PlanningModels.OrderWrite(key(),"TEST-"+tag,"测试客户",
                wire.id(),"1.000",date.plusDays(10).toString(),null,null,false,"测试员"));
        var plan=planning.confirmPlan(new PlanningModels.PlanConfirmationWrite(key(),order.id(),order.version(),
                free.add(BigDecimal.ONE).toPlainString(),date.plusDays(1).toString(),date.plusDays(2).toString(),"测试编制计划","测试员"));
        var progress=planning.productionProgress(order.id());
        assertThat(progress.plannedStockRodTon()).isEqualTo(free.toPlainString());
        var sources=progress.tasks().stream().filter(t->t.kind().equals("ROD_SUPPLY")).toList();
        assertThat(sources).isNotEmpty().allMatch(t->t.actualTon()==null);
        assertThat(sources.stream().map(t->new BigDecimal(t.plannedTon())).reduce(BigDecimal.ZERO,BigDecimal::add))
                .isEqualByComparingTo("1.000");
        assertThat(progress.tasks().stream().filter(t->t.kind().equals("WIRE_OUTPUT"))
                .map(t->new BigDecimal(t.plannedTon())).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("1.000");
        assertThat(cancellation.openPlan(order.id()).planId()).isEqualTo(plan.planId());
        var before=planning.order(order.id());
        var command=new PlanningModels.PlanCancellationWrite(key(),plan.planId(),before.version(),"测试取消排产","测试员");
        assertThat(cancellation.cancel(order.id(),command)).isEqualTo(cancellation.cancel(order.id(),command));
        assertThat(cancellation.openPlan(order.id())).isNull();
        assertThat(planning.productionProgress(order.id()).tasks()).isEmpty();
        assertThat(planning.order(order.id()).productionResult()).isEqualTo("PENDING");
        assertThat(inventory.available(rod,stock.readBalance(rod).physicalTon())).isEqualByComparingTo(free);
        long workshop=repository.workshopId("WS-ROD");
        var sourceDay=sources.get(0).plannedDate();
        assertThat(repository.planned(sourceDay,sourceDay).getOrDefault(workshop+"@"+sourceDay,BigDecimal.ZERO))
                .isEqualByComparingTo(repository.capacities().stream()
                        .filter(c->c.workshopId().equals(String.valueOf(workshop)))
                        .map(c->new BigDecimal(c.maxDailyOutputTon()).subtract(repository.availableCapacity(workshop,sourceDay)))
                        .findFirst().orElseThrow());
        var replanned=planning.confirmPlan(new PlanningModels.PlanConfirmationWrite(key(),order.id(),
                planning.order(order.id()).version(),free.add(BigDecimal.ONE).toPlainString(),date.plusDays(1).toString(),
                date.plusDays(2).toString(),"测试重新排产","测试员"));
        assertThat(replanned.planId()).isNotEqualTo(plan.planId());
    }

    @Test void persistedRollingPlanLinksOnlyEarlierRodTasks() {
        LocalDate first=today().plusDays(45);
        long rod=repository.materialId("COPPER-ROD-PHI8");
        BigDecimal free=inventory.available(rod,stock.lockBalance(rod).physicalTon()).max(BigDecimal.ZERO);
        String quantity=free.add(new BigDecimal("27.000")).toPlainString();
        String tag=key().substring(0,8);
        var wire=planning.createMaterial(new PlanningModels.MaterialWrite(key(),"TEST-"+tag,"测试铜丝","TEST-"+tag,"测试员"));
        var order=planning.createOrder(new PlanningModels.OrderWrite(key(),"TEST-"+tag,"测试客户",
                wire.id(),quantity,first.plusDays(30).toString(),null,null,false,"测试员"));
        var plan=planning.confirmPlan(new PlanningModels.PlanConfirmationWrite(key(),order.id(),order.version(),
                quantity,first.toString(),first.plusDays(1).toString(),"验证滚动供料","测试员"));
        var tasks=planning.productionProgress(order.id()).tasks();
        var firstWire=tasks.stream().filter(t->t.kind().equals("WIRE_OUTPUT")).findFirst().orElseThrow();
        assertThat(firstWire.plannedDate()).isEqualTo(first.plusDays(1));
        assertThat(tasks.stream().anyMatch(t->t.kind().equals("ROD_SUPPLY")
                && t.plannedDate().equals(firstWire.plannedDate()))).isTrue();
        var links=jdbc.query("""
                SELECT src.production_date < dst.production_date AS earlier
                FROM p2_supply_commitment c JOIN p2_plan_task src ON src.task_id=c.source_task_id
                JOIN p2_plan_task dst ON dst.task_id=c.target_task_id WHERE c.plan_id=?
                """,(r,n)->r.getBoolean(1),Long.parseLong(plan.planId()));
        assertThat(links).isNotEmpty().containsOnly(true);
    }
}
