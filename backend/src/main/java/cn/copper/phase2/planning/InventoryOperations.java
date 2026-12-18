package cn.copper.phase2.planning;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.production.StockService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;

@Service
public class InventoryOperations {
    private final JdbcTemplate jdbc;
    private final StockService stock;
    private final IdempotencyService idempotency;
    private final PlanningRepository planning;

    public InventoryOperations(JdbcTemplate jdbc, StockService stock, IdempotencyService idempotency,
                               PlanningRepository planning) {
        this.jdbc = jdbc;
        this.stock = stock;
        this.idempotency = idempotency;
        this.planning = planning;
    }

    public record MovementWrite(String requestId, String materialId, String movementType,
                                String businessDate, String quantityTon, String costAmountYuan,
                                String operatorName, String reason) {}
    public record DeliveryWrite(String requestId, long expectedVersion, String businessDate,
                                String operatorName, String reason) {}
    public record AllocateWrite(String requestId, long expectedVersion, String quantityTon, String operatorName) {}
    public record AllocationResult(String allocationId, String quantityTon) {}
    public record MovementItem(String movementId, String materialName, String movementType,
                               LocalDate businessDate, BigDecimal quantityDeltaTon, BigDecimal physicalAfterTon,
                               BigDecimal costAmountYuan, String orderNo, String operatorName, String reason) {}
    private record Allocation(long id, long reservationId, BigDecimal remaining) {}
    public record DeliveryResult(String deliveryId, String quantityTon) {}

    public List<MovementItem> movements() {
        return jdbc.query("""
                SELECT s.*, m.material_name, o.order_no
                FROM p2_stock_movement s JOIN p2_material m ON m.material_id=s.material_id
                LEFT JOIN p2_customer_order o ON o.order_id=s.order_id
                ORDER BY s.movement_id DESC LIMIT 100
                """, (r,n) -> new MovementItem(r.getString("movement_id"), r.getString("material_name"),
                r.getString("movement_type"), r.getObject("business_date", LocalDate.class),
                r.getBigDecimal("quantity_delta_ton"), r.getBigDecimal("physical_after_ton"),
                r.getBigDecimal("cost_amount_yuan"), r.getString("order_no"),
                r.getString("operator_name"), r.getString("reason")));
    }

    public StockService.MovementResult move(MovementWrite w) {
        String type = required(w.movementType(), "movementType", 32);
        if (!List.of("PURCHASE_RECEIPT", "OTHER_RECEIPT", "OTHER_ISSUE").contains(type))
            throw BusinessException.invalid("movementType", "请选择外购入库、其他入库或其他出库。");
        long material = id(w.materialId(), "materialId");
        LocalDate date = businessDate(w.businessDate());
        String operator = required(w.operatorName(), "operatorName", 100);
        String reason = required(w.reason(), "reason", 1000);
        BigDecimal quantity = number(w.quantityTon(), "quantityTon", 3, 15);
        if (quantity.signum() == 0) throw BusinessException.invalid("quantityTon", "重量必须大于零。");
        BigDecimal cost = w.costAmountYuan() == null || w.costAmountYuan().isBlank() ? null
                : number(w.costAmountYuan(), "costAmountYuan", 2, 18);
        boolean issue = type.equals("OTHER_ISSUE");
        if (issue && cost != null) throw BusinessException.invalid("costAmountYuan", "其他出库不手填金额。");
        return idempotency.execute(w.requestId(), "MANUAL_STOCK_MOVEMENT", w, StockService.MovementResult.class, () -> {
            PlanningModels.MaterialItem item = planning.material(material).filter(PlanningModels.MaterialItem::enabled)
                    .orElseThrow(() -> BusinessException.invalid("materialId", "请选择已启用的物料。"));
            var balance = stock.lockBalance(material);
            if (issue && available(material, balance.physicalTon()).compareTo(quantity) < 0)
                throw BusinessException.invalid("quantityTon", "可用库存不足，不能占用已预留库存。");
            // 车间归属：铜板→车间1，铜杆/铜丝→所属生产车间，保证生产一致性检查能答出“哪批料归谁”。
            Long workshopId = materialWorkshop(item);
            var result = stock.postMovement(material, type, null, null, "MANUAL_STOCK",
                    w.requestId(), 1, w.requestId(), date, issue ? quantity.negate() : quantity, operator, reason,
                    null, workshopId);
            if (cost != null) jdbc.update("UPDATE p2_stock_movement SET cost_amount_yuan=? WHERE movement_id=?",
                    cost, result.movementId());
            return result;
        });
    }

    /** 物料所属生产车间：铜板在车间1投入、铜杆与铜丝分别对应两个车间的产出。 */
    private Long materialWorkshop(PlanningModels.MaterialItem item) {
        String type = item.type();
        if ("COPPER_PLATE".equals(type) || "COPPER_ROD".equals(type)) {
            return planning.workshopId("WS-ROD");
        }
        if ("FINISHED_WIRE".equals(type)) {
            return planning.workshopId("WS-WIRE");
        }
        return null;
    }

    BigDecimal available(long material, BigDecimal physical) {
        List<BigDecimal> reserved = jdbc.query("""
                SELECT reserved_quantity_ton-consumed_quantity_ton-released_quantity_ton
                FROM p2_stock_reservation WHERE material_id=? ORDER BY reservation_id FOR UPDATE
                """, (r,n) -> r.getBigDecimal(1), material);
        return physical.subtract(reserved.stream().reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    public DeliveryResult deliver(String rawId, DeliveryWrite w) {
        long id = id(rawId, "orderId");
        LocalDate date = businessDate(w.businessDate());
        String operator = required(w.operatorName(), "operatorName", 100);
        String reason = required(w.reason(), "reason", 1000);
        return idempotency.execute(w.requestId(), "ORDER_DELIVERY", List.of(id, w), DeliveryResult.class, () -> {
            var order = planning.lockOrder(id).orElseThrow(() -> BusinessException.notFound("订单不存在。"));
            stock.checkVersion(w.expectedVersion(), order.version(), "订单");
            if (!"PENDING".equals(order.deliveryResult()) || "CANCELLED".equals(order.productionResult())
                    || jdbc.queryForObject("SELECT COUNT(*) FROM p2_customer_order WHERE order_id=? AND cancelled_at IS NOT NULL",
                    Integer.class, id) > 0
                    || jdbc.queryForObject("SELECT COUNT(*) FROM p2_delivery WHERE order_id=?", Integer.class, id) > 0)
                throw BusinessException.invalid("orderId", "该订单已交付或已取消，不能重复交付。");
            if (order.unfinishedTasks())
                throw BusinessException.invalid("orderId", "请先在生产记录中完成相关生产任务，再办理交付。");
            long material = Long.parseLong(order.wireMaterialId());
            BigDecimal requiredTon = new BigDecimal(order.requiredQuantityTon());
            var balance = stock.lockBalance(material);
            BigDecimal free = available(material, balance.physicalTon());
            var allocations = jdbc.query("""
                    SELECT a.finished_allocation_id, a.reservation_id,
                           r.reserved_quantity_ton-r.released_quantity_ton-r.consumed_quantity_ton
                    FROM p2_finished_allocation a JOIN p2_stock_reservation r ON r.reservation_id=a.reservation_id
                    WHERE a.order_id=? AND a.material_id=? ORDER BY a.finished_allocation_id FOR UPDATE
                    """, (r,n) -> new Allocation(r.getLong(1), r.getLong(2), r.getBigDecimal(3)), id, material);
            BigDecimal own = allocations.stream().map(Allocation::remaining).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal publicTon = requiredTon.subtract(own).max(BigDecimal.ZERO);
            if (publicTon.compareTo(free) > 0 || balance.physicalTon().compareTo(requiredTon) < 0)
                throw BusinessException.invalid("orderId", "本单已备货与可用现货不足，暂不能一次性交付。");
            if (publicTon.signum() > 0) allocations.add(allocatePublic(id, material, publicTon, operator, w.requestId()));
            var movement = stock.postMovement(material, "DELIVERY", id, null, "ORDER_DELIVERY",
                    w.requestId(), 1, w.requestId(), date, requiredTon.negate(), operator, reason, null);
            jdbc.update("""
                    INSERT INTO p2_delivery(order_id,movement_id,business_date,quantity_ton,operator_name)
                    VALUES(?,?,?,?,?)
                    """, id, movement.movementId(), date, requiredTon, operator);
            long delivery = lastId();
            BigDecimal left = requiredTon;
            for (var a : allocations) {
                BigDecimal consume = a.remaining().min(left);
                BigDecimal release = a.remaining().subtract(consume);
                if (a.remaining().signum() == 0) continue;
                jdbc.update("""
                        UPDATE p2_stock_reservation SET consumed_quantity_ton=consumed_quantity_ton+?,
                            released_quantity_ton=released_quantity_ton+?,version=version+1 WHERE reservation_id=?
                        """, consume, release, a.reservationId());
                if (release.signum() > 0) jdbc.update("""
                        UPDATE p2_finished_allocation SET released_quantity_ton=released_quantity_ton+?,version=version+1
                        WHERE finished_allocation_id=?
                        """, release, a.id());
                if (consume.signum() > 0) jdbc.update("""
                        INSERT INTO p2_delivery_item(delivery_id,finished_allocation_id,quantity_ton) VALUES(?,?,?)
                        """, delivery, a.id(), consume);
                left = left.subtract(consume);
            }
            jdbc.update("""
                    UPDATE p2_customer_order SET delivery_result='FULL_DELIVERED',accounting_state='PENDING',
                        production_result=CASE WHEN production_result='PENDING' AND ? THEN 'NO_PRODUCTION'
                                               ELSE production_result END,
                        version=version+1 WHERE order_id=?
                    """, new BigDecimal(order.plannedQuantityTon()).signum()==0, id);
            return new DeliveryResult(String.valueOf(delivery), requiredTon.toPlainString());
        });
    }

    public AllocationResult allocate(String rawId, AllocateWrite w) {
        long id = id(rawId,"orderId");
        String operator = required(w.operatorName(),"operatorName",100);
        BigDecimal quantity = number(w.quantityTon(),"quantityTon",3,15);
        if (quantity.signum()==0) throw BusinessException.invalid("quantityTon","分配重量必须大于零。");
        return idempotency.execute(w.requestId(),"ORDER_STOCK_ALLOCATE",List.of(id,w),AllocationResult.class,()->{
            var order=planning.lockOrder(id).orElseThrow(()->BusinessException.notFound("订单不存在。"));
            stock.checkVersion(w.expectedVersion(),order.version(),"订单");
            if (!"PENDING".equals(order.deliveryResult()) || "CANCELLED".equals(order.productionResult()))
                throw BusinessException.invalid("orderId","只能为尚未交付且未取消的订单分配库存。");
            long material=Long.parseLong(order.wireMaterialId());
            var balance=stock.lockBalance(material);
            if(quantity.compareTo(new BigDecimal(order.shortageTon()))>0)
                throw BusinessException.invalid("quantityTon","分配量不能超过订单尚缺数量。");
            if(quantity.compareTo(available(material,balance.physicalTon()))>0)
                throw BusinessException.invalid("quantityTon","同规格公共可用库存不足，不能使用其他订单或生产任务的预留。");
            var allocation=allocatePublic(id,material,quantity,operator,w.requestId());
            jdbc.update("UPDATE p2_customer_order SET version=version+1 WHERE order_id=?",id);
            return new AllocationResult(String.valueOf(allocation.id()),quantity.toPlainString());
        });
    }

    void reservePublic(long order, long material, BigDecimal quantity, String operator, String request) {
        allocatePublic(order, material, quantity, operator, request);
    }

    private Allocation allocatePublic(long order, long material, BigDecimal quantity, String operator, String request) {
        jdbc.update("""
                INSERT INTO p2_stock_reservation(material_id,order_id,source_type,source_id,reserved_quantity_ton)
                VALUES(?,?,'PUBLIC_STOCK',?,?)
                """, material, order, request, quantity);
        long reservation = lastId();
        jdbc.update("""
                INSERT INTO p2_finished_allocation(order_id,material_id,reservation_id,source_type,
                    original_quantity_ton,allocated_quantity_ton,operator_name)
                VALUES(?,?,?,'PUBLIC_STOCK',?,?,?)
                """, order, material, reservation, quantity, quantity, operator);
        return new Allocation(lastId(), reservation, quantity);
    }

    private long lastId() { return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class); }
    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank() || value.trim().length() > max)
            throw BusinessException.invalid(field, "请填写有效内容（最多 " + max + " 字）。");
        return value.trim();
    }
    private static long id(String raw, String field) {
        try { long value = Long.parseLong(raw); if (value > 0) return value; }
        catch (NumberFormatException ignored) {}
        throw BusinessException.invalid(field, "请选择有效记录。");
    }
    private static LocalDate businessDate(String raw) {
        try {
            LocalDate date = LocalDate.parse(raw == null ? "" : raw);
            if (!date.isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai"))) && date.getYear() >= 1000) return date;
        } catch (DateTimeParseException ignored) {}
        throw BusinessException.invalid("businessDate", "请选择有效且不晚于今天的业务日期。");
    }
    private static BigDecimal number(String raw, String field, int scale, int digits) {
        if (raw == null || !raw.trim().matches("\\d{1,"+digits+"}(\\.\\d{1,"+scale+"})?"))
            throw BusinessException.invalid(field, "请输入有效非负数，最多 " + scale + " 位小数。");
        return new BigDecimal(raw.trim());
    }
}
