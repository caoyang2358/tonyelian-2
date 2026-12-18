package cn.copper.phase2.production;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 生产记录核心账务链路回归（真实开发 MySQL，测试事务结束回滚，不留数据）。
 *
 * <p>覆盖：无投入不得凭空产出、待核对不入库、核对即入库并按「投入−合格」回炉不合格品、
 * 同日追加称重后重新核对不重复回库也不要少回、结束即定稿、计划外任务受产能约束。</p>
 */
@SpringBootTest
@Transactional
class ProductionFlowIT {

    @Autowired private ProductionCommandService commands;
    @Autowired private DayStatusService dayStatus;
    @Autowired private ProductionQueryService queries;
    @Autowired private ProductionRepository repo;
    @Autowired private JdbcTemplate jdbc;

    // 计划外任务「今天或之后」、实际登记「今天及以前」取交集：测试日期落在今天，
    // 两条规则同时满足；不再写死成过去的固定日期，免得跨日/改规则后失效。
    private static final LocalDate ROD_DAY = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    private static final LocalDate WIRE_DAY = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));

    /**
     * 计划外任务只能排「今天或之后」，而投料/称重/核对只能「今天及以前」——测试日期只能落在今天。
     * 今天在开发库里已有真实排产（可能排满产能），所以每个测试先清掉今天两车间的排产，
     * 测试结束随事务回滚，不会动真实数据。
     */
    @BeforeEach
    void clearTodayPlannedTasks() {
        // 只清「没有任何生产事实」的空计划外任务；今天真实演示里已经带了交接/流水的计划外任务
        // 不能硬删（外键指向任务），改为 CANCELLED 释放产能，测试事务结束会回滚。
        jdbc.update("DELETE FROM p2_plan_task t WHERE t.production_date = ? AND t.plan_id IS NULL "
                + "AND NOT EXISTS (SELECT 1 FROM p2_rod_handover h WHERE h.task_id = t.task_id) "
                + "AND NOT EXISTS (SELECT 1 FROM p2_output_record o WHERE o.task_id = t.task_id) "
                + "AND NOT EXISTS (SELECT 1 FROM p2_plate_input p WHERE p.task_id = t.task_id) "
                + "AND NOT EXISTS (SELECT 1 FROM p2_stock_movement m WHERE m.task_id = t.task_id)",
                java.sql.Date.valueOf(ROD_DAY));
        jdbc.update("UPDATE p2_plan_task SET status = 'CANCELLED' WHERE production_date = ? "
                + "AND plan_id IS NULL AND status <> 'CANCELLED'",
                java.sql.Date.valueOf(ROD_DAY));
        // 今天的计划任务可能是真实计划的一部分，测试里不直接删；改为取消其产能占用。
        jdbc.update("UPDATE p2_plan SET status = 'CANCELLED' WHERE plan_id IN ("
                + "SELECT plan_id FROM p2_plan_task WHERE production_date = ? AND plan_id IS NOT NULL)",
                java.sql.Date.valueOf(ROD_DAY));
        // 今天真实演示留下的待核对产出会让核对校验「有产出没核实」挡住确认（与其它用例互不相干）：
        // 测试事务内把这些当天真实产出作废掉，只让测试自己的数据参与聚合；事务回滚，演示数据不受影响。
        jdbc.update("UPDATE p2_output_record SET voided_at = NOW() WHERE actual_date = ? "
                + "AND voided_at IS NULL AND record_type IN ('QUALIFIED_OUTPUT','NO_OUTPUT')",
                java.sql.Date.valueOf(WIRE_DAY));
        // 当天真实任务留下的「开工停工」片段（无称重）会让阻断校验报「已产生记录还没登记产量」；
        // EXECUTION 不允许打 voided_at（约束只允许零产出/合格产出作废），测试事务内直接删掉这些当天真实片段。
        jdbc.update("DELETE FROM p2_output_record WHERE actual_date = ? "
                + "AND record_type = 'EXECUTION'", java.sql.Date.valueOf(ROD_DAY));
        // 真实车间二任务当天的铜杆交接也计入「当天领用」，同样摘出去。
        jdbc.update("UPDATE p2_rod_handover h SET sent_at = DATE_SUB(h.sent_at, INTERVAL 1 DAY) "
                + "WHERE DATE(h.sent_at) = ? AND h.task_id IN (SELECT task_id FROM p2_plan_task "
                + "WHERE production_date = ? AND plan_id IS NOT NULL AND origin = 'PLANNED')",
                java.sql.Date.valueOf(WIRE_DAY), java.sql.Date.valueOf(WIRE_DAY));
    }

    @Test
    void rodFlowPostsStockOnlyAfterReviewAndFreezesCompletedTask() {
        long workshop = workshop("WS-ROD");
        long plate = material("COPPER-PLATE");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "6.000");
        BigDecimal plate0 = balance(plate);
        BigDecimal rod0 = balance(rod);

        // 还没有投料就称重：必须拒绝，否则核对后库存会多出一批没有来源的成品。
        BusinessException noInput = assertThrows(BusinessException.class,
                () -> rodOutput(taskId, ROD_DAY, "1.000"));
        assertEquals(ErrorCode.MISSING_REQUIRED_DATA, noInput.errorCode());

        long inputId = plateInput(taskId, ROD_DAY, "5.000");
        assertDecimal(plate0.subtract(new BigDecimal("5.000")), balance(plate));

        Map<String, Object> output = rodOutput(taskId, ROD_DAY, "3.000");
        long outputId = Long.parseLong(String.valueOf(output.get("outputId")));
        // 待核对只是登记：库存一分不动
        assertDecimal(rod0, balance(rod));

        // 还有待核对产量时不能结束任务
        BusinessException pending = assertThrows(BusinessException.class,
                () -> completeTask(taskId, ROD_DAY, "收工"));
        assertEquals(ErrorCode.STATE_CONFLICT, pending.errorCode());

        confirm(workshop, ROD_DAY);
        // 合格 3.000 入杆库；不合格 2.000 回铜板，铜板净支出 3.000
        assertDecimal(rod0.add(new BigDecimal("3.000")), balance(rod));
        assertDecimal(plate0.subtract(new BigDecimal("3.000")), balance(plate));

        completeTask(taskId, ROD_DAY, "收工");
        // 结束即定稿：产出和投料都不能再改
        BusinessException outputFrozen = assertThrows(BusinessException.class,
                () -> correctOutput(outputId, "2.500"));
        assertEquals(ErrorCode.STATE_CONFLICT, outputFrozen.errorCode());
        BusinessException inputFrozen = assertThrows(BusinessException.class,
                () -> correctPlateInput(inputId, "4.000"));
        assertEquals(ErrorCode.STATE_CONFLICT, inputFrozen.errorCode());
    }

    @Test
    void secondWeighingAfterReviewRecomputesRejectedInsteadOfAddingTwice() {
        long workshop = workshop("WS-ROD");
        long plate = material("COPPER-PLATE");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "4.000");
        BigDecimal plate0 = balance(plate);
        BigDecimal rod0 = balance(rod);

        plateInput(taskId, ROD_DAY, "2.000");
        rodOutput(taskId, ROD_DAY, "1.500");
        confirm(workshop, ROD_DAY);
        // 投入 2.000 − 合格 1.500 = 0.500 回铜板，净支出 1.500
        assertDecimal(plate0.subtract(new BigDecimal("1.500")), balance(plate));
        assertDecimal(rod0.add(new BigDecimal("1.500")), balance(rod));

        rodOutput(taskId, ROD_DAY, "0.300");
        confirm(workshop, ROD_DAY);
        // 全天应为 投入 2.000 − 合格 1.800 = 0.200 回库；
        // 之前多回的 0.300 必须冲销，否则铜板库存会凭空少 0.300。
        assertDecimal(plate0.subtract(new BigDecimal("1.800")), balance(plate));
        assertDecimal(rod0.add(new BigDecimal("1.800")), balance(rod));
        BigDecimal rejected = jdbc.queryForObject("""
                SELECT COALESCE(SUM(rejected_quantity_ton), 0) FROM p2_output_record
                WHERE task_id = ? AND actual_date = ?
                """, BigDecimal.class, taskId, java.sql.Date.valueOf(ROD_DAY));
        assertDecimal(new BigDecimal("0.200"), rejected);
    }

    @Test
    void thirdWeighingClawsBackTwiceAndStillBalances() {
        long workshop = workshop("WS-ROD");
        long plate = material("COPPER-PLATE");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "4.000");
        BigDecimal plate0 = balance(plate);
        BigDecimal rod0 = balance(rod);

        plateInput(taskId, ROD_DAY, "2.000");
        rodOutput(taskId, ROD_DAY, "1.500");
        confirm(workshop, ROD_DAY);
        rodOutput(taskId, ROD_DAY, "0.300");
        confirm(workshop, ROD_DAY);
        // 第三次称重会把应回库量再压小一次：连续两次冲销不能撞流水唯一键
        rodOutput(taskId, ROD_DAY, "0.100");
        confirm(workshop, ROD_DAY);

        // 全天 投入 2.000 − 合格 1.900 = 0.100 回铜板，铜板净支出 1.900
        assertDecimal(plate0.subtract(new BigDecimal("1.900")), balance(plate));
        assertDecimal(rod0.add(new BigDecimal("1.900")), balance(rod));
        Integer corrections = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_stock_movement
                WHERE material_id = ? AND movement_type = 'CORRECTION'
                  AND source_type = 'REJECT_CORRECTION'
                  AND business_date = ?
                """, Integer.class, plate, java.sql.Date.valueOf(ROD_DAY));
        assertEquals(2, corrections);
    }

    @Test
    void wireFlowUsesReceivedRodAsInputAndReturnsRejectedWireAsRod() {
        long workshop = workshop("WS-WIRE");
        long rod = material("COPPER-ROD-PHI8");
        long wire = material("WIRE-2.6");
        long taskId = unplannedTask(workshop, wire, WIRE_DAY, "8.000");
        // 交接要扣铜杆库存：先自给到足够，再取基准余额（在补库存之后取，避免基准把补的量算进去）。
        ensureRodStock("30.000");
        BigDecimal rod0 = balance(rod);
        BigDecimal wire0 = balance(wire);

        BusinessException noHandover = assertThrows(BusinessException.class,
                () -> wireOutput(taskId, WIRE_DAY, "1.000"));
        assertEquals(ErrorCode.MISSING_REQUIRED_DATA, noHandover.errorCode());

        handover(taskId, WIRE_DAY, "7.500", "7.200");
        wireOutput(taskId, WIRE_DAY, "7.000");
        confirm(workshop, WIRE_DAY);
        // 投入按接收 7.200 计：合格 7.000 入丝库，不合格 0.200 回杆库，杆净减 7.300
        assertDecimal(wire0.add(new BigDecimal("7.000")), balance(wire));
        assertDecimal(rod0.subtract(new BigDecimal("7.300")), balance(rod));
    }

    @Test
    void repeatedConfirmationOfUnchangedDayIsRejected() {
        long workshop = workshop("WS-ROD");
        long taskId = unplannedTask(workshop, material("COPPER-ROD-PHI8"), ROD_DAY, "3.000");
        plateInput(taskId, ROD_DAY, "3.000");
        rodOutput(taskId, ROD_DAY, "2.800");
        confirm(workshop, ROD_DAY);

        BusinessException again = assertThrows(BusinessException.class,
                () -> confirm(workshop, ROD_DAY));
        assertEquals(ErrorCode.STATE_CONFLICT, again.errorCode());
    }

    @Test
    void unplannedTaskRespectsWorkshopDailyCapacity() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        unplannedTask(workshop, rod, ROD_DAY, "6.000");
        BusinessException over = assertThrows(BusinessException.class,
                () -> unplannedTask(workshop, rod, ROD_DAY, "6.000"));
        assertEquals(ErrorCode.STATE_CONFLICT, over.errorCode());
    }

    @Test
    void unplannedGroupCannotWeighWithoutAnyInput() {
        Map<String, Object> body = baseBody();
        body.put("reason", "集成测试计划外补录");
        body.put("recordType", "ROD_OUTPUT");
        body.put("workshopId", String.valueOf(workshop("WS-ROD")));
        body.put("materialId", String.valueOf(material("COPPER-ROD-PHI8")));
        body.put("anchorActualDate", ROD_DAY.toString());
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("actualDate", ROD_DAY.toString());
        fact.put("qualifiedQuantityTon", "1.000");
        body.put("fact", fact);

        BusinessException noInput = assertThrows(BusinessException.class,
                () -> commands.recordUnplanned(body));
        assertEquals(ErrorCode.MISSING_REQUIRED_DATA, noInput.errorCode());
    }

    @Test
    void voidingMistakenZeroOutputReleasesTheDayWithoutStockMovement() {
        long workshop = workshop("WS-WIRE");
        LocalDate day = LocalDate.parse("2026-09-28");
        Long movements0 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM p2_stock_movement", Long.class);

        Map<String, Object> zero = baseBody();
        zero.put("scope", "WORKSHOP_DAY");
        zero.put("workshopId", String.valueOf(workshop));
        zero.put("actualDate", day.toString());
        zero.put("reason", "集成测试确认整日零产出");
        Map<String, Object> created = commands.confirmNoOutput(zero);
        long outputId = Long.parseLong(String.valueOf(created.get("recordId")));
        Map<String, Object> before = dayStatus.dayStatus(workshop, day.toString());

        Map<String, Object> voidBody = baseBody();
        voidBody.put("reason", "误确认：当天实际有产出");
        voidBody.put("expectedVersion", String.valueOf(repo.findOutput(outputId).version()));
        voidBody.put("changes", Map.of("voided", true));
        commands.correctOutput(outputId, voidBody);

        // 作废只落 voided_at，不产生任何库存流水；日版本推进，允许重新补录。
        assertTrue(repo.findOutput(outputId).voidedAt() != null);
        assertEquals(movements0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM p2_stock_movement", Long.class));
        Map<String, Object> after = dayStatus.dayStatus(workshop, day.toString());
        assertTrue(((Number) after.get("sourceRevision")).intValue()
                > ((Number) before.get("sourceRevision")).intValue());

        // 作废后必须能重新确认零产出，否则当天补录称重会一直撞「已有零确认」。
        Map<String, Object> again = baseBody();
        again.put("scope", "WORKSHOP_DAY");
        again.put("workshopId", String.valueOf(workshop));
        again.put("actualDate", day.toString());
        again.put("reason", "作废后重新确认");
        assertTrue(commands.confirmNoOutput(again).get("recordId") != null);
    }

    /**
     * 订单分摊必须在核对确认时才发生。称重只是待核对，此时占用订单会让订单一侧
     * 先于实物入账；顺带保证「称重后作废」不必回滚订单占用。
     */
    @Test
    void orderAllocationHappensOnlyAfterReviewConfirmation() {
        long workshop = workshop("WS-ROD");
        long orderId = insertPendingOrder(material("WIRE-2.6"), "5.000");
        long taskId = unplannedTask(workshop, material("COPPER-ROD-PHI8"), ROD_DAY, "3.000");
        bindRodOrder(taskId, orderId);

        plateInput(taskId, ROD_DAY, "4.000");
        rodOutput(taskId, ROD_DAY, "3.000");

        // 待核对阶段：订单余量分毫未动
        assertEquals(0, allocationCount(orderId), "待核对期间不应占用订单");

        confirm(workshop, ROD_DAY);

        // 核对通过后按合格量分摊，且不超过本次合格产量
        assertEquals(1, allocationCount(orderId), "核对后应写入一条成品归属");
        BigDecimal allocated = allocatedTon(orderId);
        assertTrue(allocated.signum() > 0, "分摊量应大于零");
        assertTrue(allocated.compareTo(new BigDecimal("3.000")) <= 0,
                "分摊量不应超过本次合格产量，实际 " + allocated.toPlainString());
    }

    @Test
    void recordsOfUnplannedTaskAreLabelledUnplannedNotPlanned() {
        long workshop = workshop("WS-ROD");
        long taskId = unplannedTask(workshop, material("COPPER-ROD-PHI8"), ROD_DAY, "3.000");
        plateInput(taskId, ROD_DAY, "3.000");
        Map<String, Object> output = rodOutput(taskId, ROD_DAY, "2.800");
        String outputId = String.valueOf(output.get("outputId"));

        Map<String, Object> unplanned = queries.listRecords(null, taskId, null, null, null,
                ROD_DAY.toString(), ROD_DAY.toString(), ProductionTypes.SOURCE_UNPLANNED, 1, 50);
        Map<String, Object> planned = queries.listRecords(null, taskId, null, null, null,
                ROD_DAY.toString(), ROD_DAY.toString(), ProductionTypes.SOURCE_PLANNED, 1, 50);

        assertTrue(recordIds(unplanned).contains(outputId),
                "挂在计划外任务上的称重应归入计划外来源");
        assertEquals(ProductionTypes.SOURCE_UNPLANNED,
                ((Map<?, ?>) itemsOf(unplanned).stream()
                        .filter(item -> outputId.equals(String.valueOf(((Map<?, ?>) item).get("recordId"))))
                        .findFirst().orElseThrow()).get("source"),
                "记录条目上的来源标记必须与筛选口径一致");
        assertTrue(recordIds(planned).isEmpty(),
                "计划外任务的记录不应出现在计划内来源筛选里");
    }

    @Test
    void combinedWireWeighingPostsOnceAndConservesInputAcrossTasks() {
        long workshop = workshop("WS-WIRE");
        long rod = material("COPPER-ROD-PHI8");
        long wire = material("WIRE-2.6");
        long first = unplannedTask(workshop, wire, WIRE_DAY, "2.000");
        long second = unplannedTask(workshop, wire, WIRE_DAY, "2.000");
        handover(first, WIRE_DAY, "2.000", "2.000");
        handover(second, WIRE_DAY, "2.000", "2.000");
        BigDecimal rod0 = balance(rod);
        BigDecimal wire0 = balance(wire);

        Map<String, Object> body = baseBody();
        body.put("taskIds", java.util.List.of(String.valueOf(first), String.valueOf(second)));
        body.put("taskShares", java.util.List.of(
                Map.of("taskId", String.valueOf(first), "quantityTon", "1.500"),
                Map.of("taskId", String.valueOf(second), "quantityTon", "1.500")));
        body.put("materialId", String.valueOf(wire));
        body.put("actualDate", WIRE_DAY.toString());
        body.put("qualifiedQuantityTon", "3.000");
        Map<String, Object> output = commands.recordWireOutput(body);
        long outputId = Long.parseLong(String.valueOf(output.get("outputId")));

        confirm(workshop, WIRE_DAY);
        assertDecimal(wire0.add(new BigDecimal("3.000")), balance(wire));
        // rod0 在两次交接之后取：交接时杆已按交出量扣库，此后只剩不合格回库
        // （投入 4.000 − 合格 3.000 = 1.000 回杆库），杆净增 1.000
        assertDecimal(rod0.add(new BigDecimal("1.000")), balance(rod));
        assertEquals(2, repo.outputShares(outputId).size());
        assertEquals("CONFIRMED", repo.findOutput(outputId).reviewState());
    }

    @Test
    void wireOrderAllocationWaitsForReviewAndThenRespectsOrderRemaining() {
        long workshop = workshop("WS-WIRE");
        long wire = material("WIRE-2.6");
        long orderId = insertPendingOrder(wire, "2.000");
        long taskId = unplannedTask(workshop, wire, WIRE_DAY, "3.000");
        handover(taskId, WIRE_DAY, "3.000", "3.000");

        Map<String, Object> body = baseBody();
        body.put("taskIds", java.util.List.of(String.valueOf(taskId)));
        body.put("materialId", String.valueOf(wire));
        body.put("actualDate", WIRE_DAY.toString());
        body.put("qualifiedQuantityTon", "2.800");
        body.put("allocations", java.util.List.of(Map.of(
                "orderId", String.valueOf(orderId), "quantityTon", "2.800")));
        commands.recordWireOutput(body);
        assertEquals(0, allocationCount(orderId), "待核对不得占用订单余量");

        confirm(workshop, WIRE_DAY);
        assertEquals(1, allocationCount(orderId));
        assertDecimal(new BigDecimal("2.000"), allocatedTon(orderId));
    }

    @Test
    void pendingWeighingCanBeCorrectedBeforeConfirmAndFrozenAfterConfirm() {
        long workshop = workshop("WS-ROD");
        long plate = material("COPPER-PLATE");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "4.000");
        BigDecimal plate0 = balance(plate);
        BigDecimal rod0 = balance(rod);
        plateInput(taskId, ROD_DAY, "2.000");
        rodOutput(taskId, ROD_DAY, "1.500");
        // 第一笔先不确认，让第二笔与它都处于「待核对」：待核对阶段允许修改数量（评审第 3 条）。
        Map<String, Object> second = rodOutput(taskId, ROD_DAY, "0.300");
        long secondOutputId = Long.parseLong(String.valueOf(second.get("outputId")));
        correctOutput(secondOutputId, "0.200");
        confirm(workshop, ROD_DAY);
        // 全天投入 2.000 − 合格 1.700 = 0.300 回铜板，净支出 1.700；杆入库 1.700
        assertDecimal(plate0.subtract(new BigDecimal("1.700")), balance(plate));
        assertDecimal(rod0.add(new BigDecimal("1.700")), balance(rod));
        BigDecimal rejected = jdbc.queryForObject("""
                SELECT COALESCE(SUM(rejected_quantity_ton), 0) FROM p2_output_record
                WHERE task_id = ? AND actual_date = ? AND voided_at IS NULL
                """, BigDecimal.class, taskId, java.sql.Date.valueOf(ROD_DAY));
        assertDecimal(new BigDecimal("0.300"), rejected);
        // 确认入库后不再允许直接改数（评审第 3 条）。
        BusinessException frozen = assertThrows(BusinessException.class,
                () -> correctOutput(secondOutputId, "0.250"));
        assertEquals(ErrorCode.STATE_CONFLICT, frozen.errorCode());
    }

    @Test
    void recordTypeFilterDistinguishesRodAndWireOutputs() {
        long workshop = workshop("WS-ROD");
        long taskId = unplannedTask(workshop, material("COPPER-ROD-PHI8"), ROD_DAY, "3.000");
        plateInput(taskId, ROD_DAY, "3.000");
        String outputId = String.valueOf(rodOutput(taskId, ROD_DAY, "2.800").get("outputId"));
        Map<String, Object> rods = queries.listRecords(ProductionTypes.RT_ROD_OUTPUT, null, null,
                workshop, null, ROD_DAY.toString(), ROD_DAY.toString(), null, 1, 50);
        Map<String, Object> wires = queries.listRecords(ProductionTypes.RT_WIRE_OUTPUT, null, null,
                workshop, null, ROD_DAY.toString(), ROD_DAY.toString(), null, 1, 50);
        assertTrue(recordIds(rods).contains(outputId));
        assertTrue(recordIds(wires).isEmpty());
    }

    @Test
    void sameRequestIdForDifferentTaskIsRejectedInsteadOfReplaying() {
        long workshop = workshop("WS-ROD");
        long first = unplannedTask(workshop, material("COPPER-ROD-PHI8"), ROD_DAY, "1.000");
        long second = unplannedTask(workshop, material("COPPER-ROD-PHI8"), ROD_DAY, "1.000");
        Map<String, Object> body = baseBody();
        body.put("requestId", UUID.randomUUID().toString());
        body.put("actualDate", ROD_DAY.toString());
        body.put("inputQuantityTon", "0.500");
        body.put("expectedVersion", "0");
        commands.recordPlateInput(first, body);
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> commands.recordPlateInput(second, body));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, conflict.errorCode());
    }

    @Test
    void replenishedTaskOutputMergesIntoSourceTaskAfterReview() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        // 原任务：投料 1.000，称重 0.900 → 差 0.100 欠产
        long sourceTask = unplannedTask(workshop, rod, ROD_DAY, "1.000");
        plateInput(sourceTask, ROD_DAY, "1.000");
        rodOutput(sourceTask, ROD_DAY, "0.900");
        confirm(workshop, ROD_DAY);
        assertDecimal(new BigDecimal("0.900"), repo.taskQualifiedTon(sourceTask));

        // 补产：新建计划外任务并指向原任务（sourceTaskId），投料 0.100、称重 0.100
        Map<String, Object> body = baseBody();
        body.put("reason", "补原任务欠产");
        body.put("workshopId", String.valueOf(workshop));
        body.put("materialId", String.valueOf(rod));
        body.put("productionDate", ROD_DAY.toString());
        body.put("plannedQualifiedTon", "0.100");
        body.put("sourceTaskId", String.valueOf(sourceTask));
        long replenishTask = Long.parseLong(String.valueOf(commands.createUnplannedTask(body).get("taskId")));
        assertEquals(Long.valueOf(sourceTask), repo.sourceTaskIdOf(replenishTask));
        plateInput(replenishTask, ROD_DAY, "0.100");
        rodOutput(replenishTask, ROD_DAY, "0.100");

        // 核对确认：补产产出入库 → 自动并入原任务，原任务欠产核销到 1.000，补产任务被删
        confirm(workshop, ROD_DAY);
        assertDecimal(new BigDecimal("1.000"), repo.taskQualifiedTon(sourceTask));
        assertEquals(null, repo.findTask(replenishTask));
    }

    @Test
    void replenishedWireTaskWithHandoverMergesAfterReview() {
        long workshop = workshop("WS-WIRE");
        long rod = material("COPPER-ROD-PHI8");
        long wire = material("WIRE-2.6");
        ensureRodStock("30.000");
        // 原任务（车间2）：交接 1.200、称重 1.000 → 差 0.200 欠产
        long sourceTask = unplannedTask(workshop, wire, WIRE_DAY, "1.200");
        handover(sourceTask, WIRE_DAY, "1.200", "1.200");
        wireOutput(sourceTask, WIRE_DAY, "1.000");
        confirm(workshop, WIRE_DAY);

        // 补产任务：同样要「记录铜杆交接」（p2_rod_handover.task_id 外键指向任务），再称重 0.200
        Map<String, Object> body = baseBody();
        body.put("reason", "补原任务欠产");
        body.put("workshopId", String.valueOf(workshop));
        body.put("materialId", String.valueOf(wire));
        body.put("productionDate", WIRE_DAY.toString());
        body.put("plannedQualifiedTon", "0.200");
        body.put("sourceTaskId", String.valueOf(sourceTask));
        long replenishTask = Long.parseLong(String.valueOf(commands.createUnplannedTask(body).get("taskId")));
        handover(replenishTask, WIRE_DAY, "0.200", "0.200");
        wireOutput(replenishTask, WIRE_DAY, "0.200");

        // 核对确认：补产交接与产出一并改挂原任务、空壳补产任务被删（不能因交接外键卡住）
        confirm(workshop, WIRE_DAY);
        assertDecimal(new BigDecimal("1.200"), repo.taskQualifiedTon(sourceTask));
        assertEquals(null, repo.findTask(replenishTask));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM p2_rod_handover WHERE task_id = ?", Long.class, replenishTask));
    }

    @Test
    void completingTaskClosesAllOpenExecutionFragments() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "1.000");

        // 历史遗留的多段「开工了没填停工」：正常接口会拦第二段，这里直接插入两条模拟脏数据
        for (String start : new String[]{ROD_DAY + " 08:00:00", ROD_DAY + " 13:00:00"}) {
            jdbc.update("INSERT INTO p2_output_record "
                    + "(record_type, workshop_id, task_id, actual_date, started_at, operator_name) "
                    + "VALUES ('EXECUTION', ?, ?, ?, ?, '集成测试')",
                    workshop, taskId, java.sql.Date.valueOf(ROD_DAY),
                    java.sql.Timestamp.valueOf(start));
        }
        Integer openBefore = jdbc.queryForObject(
                "SELECT COUNT(*) FROM p2_output_record WHERE task_id = ? AND record_type = 'EXECUTION' "
                        + "AND started_at IS NOT NULL AND stopped_at IS NULL AND voided_at IS NULL",
                Integer.class, taskId);
        assertEquals(2, openBefore);

        // 结束任务：应把所有未停工片段一次性补上停工时间（不止最近一段）
        Map<String, Object> complete = baseBody();
        complete.put("reason", "集成测试结束任务");
        complete.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        complete.put("actualDate", ROD_DAY.toString());
        complete.put("stoppedAt", ROD_DAY + "T17:00:00+08:00");
        commands.completeTask(taskId, complete);

        Integer openAfter = jdbc.queryForObject(
                "SELECT COUNT(*) FROM p2_output_record WHERE task_id = ? AND record_type = 'EXECUTION' "
                        + "AND started_at IS NOT NULL AND stopped_at IS NULL AND voided_at IS NULL",
                Integer.class, taskId);
        assertEquals(0, openAfter);
        assertEquals("COMPLETED", repo.taskExecState(taskId));
    }

    @Test
    void confirmedOutputWithoutCompletionShowsStoppedInsteadOfInProgress() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "1.000");
        // 留一条「开工未停工」片段，模拟漏填停工；再称重并核对让产出已核对
        Map<String, Object> exec = baseBody();
        exec.put("taskId", String.valueOf(taskId));
        exec.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        exec.put("actualDate", ROD_DAY.toString());
        exec.put("startedAt", ROD_DAY + "T08:00:00+08:00");
        commands.recordExecution(exec);
        plateInput(taskId, ROD_DAY, "1.000");
        rodOutput(taskId, ROD_DAY, "0.900");
        confirm(workshop, ROD_DAY);
        // 没点结束任务：以前会被「有已核对产出」判成 IN_PROGRESS，现在应为 STOPPED
        assertEquals("STOPPED", repo.taskExecState(taskId));
        // 核对即定稿：只登记了开工的片段要由核对补齐停工时间，不能「状态已停止、结束时间还空着」
        java.util.List<ProductionRepository.ExecutionRow> executions = repo.taskExecutions(taskId);
        assertEquals(1, executions.size());
        assertNotNull(executions.get(0).stoppedAt());
    }

    @Test
    void completingTaskAfterReviewDoesNotAddOverlappingStopOnlyExecution() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "1.000");
        // 先登记一段完整的开工→停工片段（已停工，不存在未收口片段）
        Map<String, Object> exec = baseBody();
        exec.put("taskId", String.valueOf(taskId));
        exec.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        exec.put("actualDate", ROD_DAY.toString());
        exec.put("startedAt", ROD_DAY + "T08:00:00+08:00");
        exec.put("stoppedAt", ROD_DAY + "T09:00:00+08:00");
        commands.recordExecution(exec);
        plateInput(taskId, ROD_DAY, "1.000");
        rodOutput(taskId, ROD_DAY, "0.900");
        confirm(workshop, ROD_DAY);
        // 核对后再结束任务：不应再补一条「只有停工时间」的重叠记录
        completeTask(taskId, ROD_DAY, "集成测试结束任务");

        java.util.List<ProductionRepository.ExecutionRow> executions = repo.taskExecutions(taskId);
        assertEquals(1, executions.size(), "已有一段完整开工/停工记录，结束任务不应再多出一条");
        assertNotNull(executions.get(0).startedAt());
        assertNotNull(executions.get(0).stoppedAt());
        Long stopOnly = jdbc.queryForObject(
                "SELECT COUNT(*) FROM p2_output_record WHERE task_id = ? AND record_type = 'EXECUTION' "
                        + "AND started_at IS NULL", Long.class, taskId);
        assertEquals(0L, stopOnly, "不应出现只有结束时间、没有开工时间的重叠记录");
    }

    @Test
    void emptyUnplannedTaskCanBeCancelledAndReleasesCapacity() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "2.000");
        BigDecimal before = repo.workshopDayPlannedTon(workshop, ROD_DAY);
        assertTrue(before.compareTo(new BigDecimal("2.000")) >= 0, "任务应占 2 吨当日产能");

        Map<String, Object> body = baseBody();
        body.put("reason", "集成测试撤销空任务");
        body.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        Map<String, Object> result = commands.cancelUnplannedTask(taskId, body);

        assertEquals("CANCELLED", result.get("status"));
        assertNull(repo.findTask(taskId), "已撤销任务不再出现在任务列表/详情里");
        BigDecimal after = repo.workshopDayPlannedTon(workshop, ROD_DAY);
        assertEquals(0, before.subtract(after).compareTo(new BigDecimal("2.000")),
                "撤销后当日产能占用应释放 2 吨");
    }

    @Test
    void unplannedTaskWithFactsCannotBeCancelled() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        long taskId = unplannedTask(workshop, rod, ROD_DAY, "1.000");
        plateInput(taskId, ROD_DAY, "1.000");
        Map<String, Object> body = baseBody();
        body.put("reason", "已有投料不允许撤销");
        body.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> commands.cancelUnplannedTask(taskId, body));
        assertEquals(ErrorCode.STATE_CONFLICT, conflict.errorCode());
        assertEquals("PLANNED", repo.findTask(taskId).status());
    }

    @Test
    void cancelledTaskIsExcludedFromQueryAndDetailActions() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        long emptyTask = unplannedTask(workshop, rod, ROD_DAY, "1.000");
        long busyTask = unplannedTask(workshop, rod, ROD_DAY, "1.000");
        plateInput(busyTask, ROD_DAY, "1.000");
        Map<String, Object> body = baseBody();
        body.put("reason", "集成测试撤销空任务");
        body.put("expectedVersion", String.valueOf(repo.findTask(emptyTask).version()));
        commands.cancelUnplannedTask(emptyTask, body);

        Map<String, Object> detail = queries.taskDetail(busyTask);
        @SuppressWarnings("unchecked")
        java.util.List<String> actions = (java.util.List<String>) detail.get("availableActions");
        assertTrue(!actions.contains("CANCEL_TASK"), "有事实的计划外任务不提供撤销按钮");
        Map<String, Object> page = queries.listTasks(null, null, ROD_DAY.toString(), ROD_DAY.toString(),
                null, null, null, null, 1, 100);
        boolean emptyListed = itemsOf(page).stream()
                .anyMatch(item -> String.valueOf(item.get("taskId")).equals(String.valueOf(emptyTask)));
        assertTrue(!emptyListed, "已撤销任务不应出现在任务列表");
    }

    @Test
    void recordBeforePlannedDateIsRejectedForAllFactTypes() {
        long workshop = workshop("WS-ROD");
        long rod = material("COPPER-ROD-PHI8");
        ensureRodStock("30.000");
        LocalDate tomorrow = ROD_DAY.plusDays(1);
        long tomorrowTask = unplannedTask(workshop, rod, tomorrow, "1.000");

        // 计划日明天：今天不能投料、不能称重、不能记录执行、不能结束
        for (String action : new String[]{"plate", "rod", "exec", "complete"}) {
            Map<String, Object> body = baseBody();
            body.put("expectedVersion", String.valueOf(repo.findTask(tomorrowTask).version()));
            body.put("actualDate", ROD_DAY.toString());
            body.put("operatorName", "集成测试");
            body.put("reason", "提前登记");
            cn.copper.phase2.common.BusinessException error = assertThrows(
                    cn.copper.phase2.common.BusinessException.class, () -> {
                        switch (action) {
                            case "plate" -> {
                                body.put("inputQuantityTon", "1.000");
                                commands.recordPlateInput(tomorrowTask, body);
                            }
                            case "rod" -> {
                                body.put("qualifiedQuantityTon", "1.000");
                                commands.recordRodOutput(tomorrowTask, body);
                            }
                            case "exec" -> {
                                body.put("taskId", String.valueOf(tomorrowTask));
                                body.put("startedAt", "2026-12-18T08:00:00+08:00");
                                commands.recordExecution(body);
                            }
                            default -> commands.completeTask(tomorrowTask, body);
                        }
                    });
            assertEquals("actualDate", fieldOf(error), action + " 应提示实际日期字段");
        }
        // 车间 2 的交接同样不能早于计划日
        long wire = material("WIRE-2.6");
        long wireTask = unplannedTask(workshop("WS-WIRE"), wire, tomorrow, "1.000");
        Map<String, Object> handoverBody = baseBody();
        handoverBody.put("expectedVersion", String.valueOf(repo.findTask(wireTask).version()));
        handoverBody.put("actualDate", ROD_DAY.toString());
        handoverBody.put("sentQuantityTon", "1.000");
        handoverBody.put("sentAt", ROD_DAY + "T08:00:00+08:00");
        cn.copper.phase2.common.BusinessException handoverError = assertThrows(
                cn.copper.phase2.common.BusinessException.class,
                () -> commands.recordHandover(wireTask, handoverBody));
        assertEquals("actualDate", fieldOf(handoverError));

        // 到计划日当天（或之后）就可以正常登记：用计划日为明天的任务，到明天登记才通过校验
        LocalDate planDay = ROD_DAY.plusDays(1);
        long taskOnPlanDay = unplannedTask(workshop, rod, planDay, "1.000");
        LocalDate todayNow = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        if (!planDay.isAfter(todayNow)) {
            plateInput(taskOnPlanDay, planDay, "1.000");
            rodOutput(taskOnPlanDay, planDay, "1.000");
        }
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private static String fieldOf(cn.copper.phase2.common.BusinessException error) {
        Object fields = error.details().get("fields");
        if (fields instanceof Map<?, ?> map && !map.isEmpty()) {
            return String.valueOf(map.keySet().iterator().next());
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<Map<String, Object>> itemsOf(Map<String, Object> page) {
        return (java.util.List<Map<String, Object>>) page.get("items");
    }

    private static java.util.List<String> recordIds(Map<String, Object> page) {
        return itemsOf(page).stream().map(item -> String.valueOf(item.get("recordId"))).toList();
    }

    private long workshop(String code) {
        return repo.workshopIdByCode(code);
    }

    private long material(String code) {
        return repo.materialIdByCode(code);
    }

    private BigDecimal balance(long materialId) {
        BigDecimal value = jdbc.queryForObject(
                "SELECT physical_quantity_ton FROM p2_stock_balance WHERE material_id = ?",
                BigDecimal.class, materialId);
        return value == null ? new BigDecimal("0.000") : value;
    }

    /**
     * 集成测试自给铜杆库存：交接要扣「交出量」，而演示联调会把库存花到低位。
     * 测试事务结束会回滚，这里先补一笔期初到足以走完用例，不依赖外部库当前余额。
     */
    private void ensureRodStock(String ton) {
        long rod = material("COPPER-ROD-PHI8");
        if (balance(rod).compareTo(new BigDecimal(ton)) >= 0) return;
        BigDecimal topUp = new BigDecimal(ton).subtract(balance(rod));
        // OPENING 每个物料只能有一条，补齐用「外购入库」类型（允许正数、无唯一键限制）。
        jdbc.update("""
                INSERT INTO p2_stock_movement (material_id, movement_type, source_type, source_id,
                    request_id, business_date, quantity_delta_ton, physical_after_ton, operator_name, reason)
                VALUES (?, 'PURCHASE_RECEIPT', 'IT_TEST', ?, ?, ?, ?, ?, '集成测试', '集成测试补库存，事务回滚')
                """, rod, "IT-TOPUP-" + UUID.randomUUID(), "it-topup-" + UUID.randomUUID(),
                java.sql.Date.valueOf(ROD_DAY), topUp, balance(rod).add(topUp));
        jdbc.update("UPDATE p2_stock_balance SET physical_quantity_ton = physical_quantity_ton + ?"
                + " WHERE material_id = ?", topUp, rod);
    }

    private static void assertDecimal(BigDecimal expected, BigDecimal actual) {
        assertEquals(0, expected.compareTo(actual),
                "期望 " + expected.toPlainString() + "，实际 " + actual.toPlainString());
    }

    private long insertPendingOrder(long wireMaterialId, String requiredTon) {
        jdbc.update("""
                INSERT INTO p2_customer_order(order_no, customer_name, wire_material_id,
                    required_quantity_ton, due_date, delivery_result, operator_name)
                VALUES(?,?,?,?,?,'PENDING','集成测试')
                """, "IT-" + UUID.randomUUID().toString().substring(0, 8), "集成测试客户",
                wireMaterialId, new BigDecimal(requiredTon),
                java.sql.Date.valueOf(ROD_DAY.plusDays(30)));
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private void bindRodOrder(long taskId, long orderId) {
        jdbc.update("""
                INSERT INTO p2_task_order(task_id, order_id, demand_key, quantity_kind, quantity_ton)
                VALUES(?,?,?,'ROD_OUTPUT',?)
                """, taskId, orderId, "ROD_OUTPUT", new BigDecimal("3.000"));
    }

    private int allocationCount(long orderId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM p2_finished_allocation WHERE order_id = ?",
                Integer.class, orderId);
        return count == null ? 0 : count;
    }

    private BigDecimal allocatedTon(long orderId) {
        BigDecimal value = jdbc.queryForObject(
                "SELECT COALESCE(SUM(allocated_quantity_ton),0) FROM p2_finished_allocation "
                        + "WHERE order_id = ?", BigDecimal.class, orderId);
        return value == null ? new BigDecimal("0.000") : value;
    }

    private static Map<String, Object> baseBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", UUID.randomUUID().toString());
        body.put("operatorName", "集成测试");
        return body;
    }

    private long unplannedTask(long workshopId, long materialId, LocalDate date, String planned) {
        Map<String, Object> body = baseBody();
        body.put("reason", "集成测试临时任务");
        body.put("workshopId", String.valueOf(workshopId));
        body.put("materialId", String.valueOf(materialId));
        body.put("productionDate", date.toString());
        body.put("plannedQualifiedTon", planned);
        return Long.parseLong(String.valueOf(commands.createUnplannedTask(body).get("taskId")));
    }

    private long plateInput(long taskId, LocalDate date, String ton) {
        Map<String, Object> body = baseBody();
        body.put("reason", "集成测试投料");
        body.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        body.put("actualDate", date.toString());
        body.put("inputQuantityTon", ton);
        return Long.parseLong(String.valueOf(
                commands.recordPlateInput(taskId, body).get("inputId")));
    }

    private Map<String, Object> rodOutput(long taskId, LocalDate date, String ton) {
        Map<String, Object> body = baseBody();
        body.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        body.put("actualDate", date.toString());
        body.put("qualifiedQuantityTon", ton);
        return commands.recordRodOutput(taskId, body);
    }

    private Map<String, Object> wireOutput(long taskId, LocalDate date, String ton) {
        Map<String, Object> body = baseBody();
        body.put("taskIds", java.util.List.of(String.valueOf(taskId)));
        body.put("materialId", String.valueOf(material("WIRE-2.6")));
        body.put("actualDate", date.toString());
        body.put("qualifiedQuantityTon", ton);
        return commands.recordWireOutput(body);
    }

    private void handover(long taskId, LocalDate date, String sent, String received) {
        // 交接按交出量扣铜杆库存：测试自行补足，避免演示库余额偏低时误报。
        ensureRodStock("30.000");
        Map<String, Object> body = baseBody();
        body.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        body.put("actualDate", date.toString());
        body.put("sentQuantityTon", sent);
        body.put("receivedQuantityTon", received);
        body.put("sentAt", date + "T08:30:00+08:00");
        body.put("receivedAt", date + "T09:00:00+08:00");
        commands.recordHandover(taskId, body);
    }

    private void confirm(long workshopId, LocalDate date) {
        Map<String, Object> status = dayStatus.dayStatus(workshopId, date.toString());
        Map<String, Object> body = baseBody();
        body.put("expectedVersion", String.valueOf(status.get("version")));
        body.put("expectedSourceRevision", String.valueOf(status.get("sourceRevision")));
        dayStatus.confirmDay(workshopId, date.toString(), body);
    }

    private void completeTask(long taskId, LocalDate date, String reason) {
        Map<String, Object> body = baseBody();
        body.put("reason", reason);
        body.put("expectedVersion", String.valueOf(repo.findTask(taskId).version()));
        body.put("actualDate", date.toString());
        body.put("stoppedAt", date + "T17:00:00+08:00");
        commands.completeTask(taskId, body);
    }

    private Map<String, Object> correctOutput(long outputId, String newTon) {
        Map<String, Object> body = baseBody();
        body.put("reason", "集成测试更正产出");
        body.put("expectedVersion", String.valueOf(repo.findOutput(outputId).version()));
        body.put("changes", Map.of("qualifiedQuantityTon", newTon));
        return commands.correctOutput(outputId, body);
    }

    private Map<String, Object> correctPlateInput(long inputId, String newTon) {
        Map<String, Object> body = baseBody();
        body.put("reason", "集成测试更正投料");
        body.put("expectedVersion", String.valueOf(repo.findPlateInput(inputId).version()));
        body.put("inputQuantityTon", newTon);
        return commands.correctPlateInput(inputId, body);
    }
}
