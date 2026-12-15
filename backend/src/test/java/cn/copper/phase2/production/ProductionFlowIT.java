package cn.copper.phase2.production;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ErrorCode;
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

    private static final LocalDate ROD_DAY = LocalDate.parse("2026-10-05");
    private static final LocalDate WIRE_DAY = LocalDate.parse("2026-10-06");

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

    // ---------------------------------------------------------------- helpers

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
