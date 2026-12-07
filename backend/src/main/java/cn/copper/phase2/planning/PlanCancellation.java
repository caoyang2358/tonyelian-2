package cn.copper.phase2.planning;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogModels.ChangeLogWrite;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.ErrorCode;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.planning.PlanningModels.OpenPlan;
import cn.copper.phase2.planning.PlanningModels.PlanCancellationWrite;
import cn.copper.phase2.production.StockService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** Cancel one untouched, dedicated plan without erasing any order or task history. */
@Service
public class PlanCancellation {
    private final JdbcTemplate jdbc;
    private final PlanningRepository plans;
    private final StockService stock;
    private final ChangeLogRepository logs;
    private final IdempotencyService idempotency;

    public PlanCancellation(JdbcTemplate jdbc, PlanningRepository plans, StockService stock,
                            ChangeLogRepository logs, IdempotencyService idempotency) {
        this.jdbc = jdbc; this.plans = plans; this.stock = stock; this.logs = logs; this.idempotency = idempotency;
    }

    public OpenPlan openPlan(String raw) {
        long orderId = id(raw, "orderId");
        var order = plans.order(orderId).orElseThrow(() -> BusinessException.notFound("订单不存在。"));
        return pending(order) ? findOpenPlan(orderId) : null;
    }

    private OpenPlan findOpenPlan(long orderId) {
        return jdbc.query("""
                SELECT p.plan_id, (SELECT COUNT(*) FROM p2_plan_task t WHERE t.plan_id=p.plan_id) task_count
                FROM p2_plan p
                WHERE p.status='ACTIVE' AND (
                  EXISTS (SELECT 1 FROM p2_plan_task t JOIN p2_task_order a ON a.task_id=t.task_id
                    WHERE t.plan_id=p.plan_id AND t.superseded_by_plan_id IS NULL
                      AND t.status NOT IN ('COMPLETED','CANCELLED') AND a.order_id=?
                      AND a.quantity_kind IN ('WIRE_OUTPUT','ROD_OUTPUT'))
                  OR (NOT EXISTS (SELECT 1 FROM p2_plan_task t WHERE t.plan_id=p.plan_id)
                    AND EXISTS (SELECT 1 FROM p2_stock_reservation r WHERE r.order_id=? AND r.task_id IS NULL
                    AND r.source_type='PUBLIC_STOCK' AND r.source_id=p.request_id
                    AND r.reserved_quantity_ton>r.consumed_quantity_ton+r.released_quantity_ton))
                ) ORDER BY p.plan_id DESC LIMIT 1
                """,(rs,n)->new OpenPlan(rs.getString(1),rs.getInt(2)),orderId,orderId).stream().findFirst().orElse(null);
    }

    private static boolean pending(PlanningModels.OrderItem order) {
        return "PENDING".equals(order.deliveryResult()) && "PENDING".equals(order.productionResult());
    }

    public OpenPlan cancel(String raw, PlanCancellationWrite body) {
        long orderId=id(raw,"orderId"), planId=id(body.planId(),"planId");
        String reason=required(body.reason(),"reason",1000), operator=required(body.operatorName(),"operatorName",100);
        return idempotency.execute(body.requestId(),"PLAN_CANCEL",List.of(orderId,body),OpenPlan.class,()->{
            plans.lockCapacities();
            var order=plans.lockOrder(orderId).orElseThrow(()->BusinessException.notFound("订单不存在。"));
            stock.checkVersion(body.expectedOrderVersion(),order.version(),"订单");
            OpenPlan current=pending(order)?findOpenPlan(orderId):null;
            if(current==null||!current.planId().equals(body.planId()))
                throw conflict("没有可取消的当前计划，请刷新订单后重试。");
            var plan=jdbc.query("""
                    SELECT request_id,version FROM p2_plan WHERE plan_id=? AND status='ACTIVE' FOR UPDATE
                    """,(r,n)->new Plan(r.getString(1),r.getInt(2)),planId).stream().findFirst()
                    .orElseThrow(()->conflict("计划已失效，请刷新后重试。"));
            var tasks=jdbc.query("""
                    SELECT task_id,status,superseded_by_plan_id FROM p2_plan_task WHERE plan_id=? ORDER BY task_id FOR UPDATE
                    """,(r,n)->new Task(r.getLong(1),r.getString(2),r.getObject(3,Long.class)),planId);
            for(var task:tasks) {
                if(!"PLANNED".equals(task.status())||task.supersededBy()!=null || hasFacts(task.id()))
                    throw conflict("计划已有实际生产记录或任务状态已改变，不能整单取消。");
                if(exists("SELECT task_order_id FROM p2_task_order WHERE task_id=? AND order_id<>? LIMIT 1 FOR UPDATE",task.id(),orderId)
                        || exists("""
                        SELECT c.supply_commitment_id FROM p2_supply_commitment c
                        JOIN p2_plan_task src ON src.task_id=c.source_task_id
                        JOIN p2_plan_task dst ON dst.task_id=c.target_task_id
                        WHERE (c.source_task_id=? OR c.target_task_id=?) AND
                           (src.plan_id<>? OR dst.plan_id<>? OR c.plan_id<>? OR c.fulfilled_quantity_ton>0)
                        LIMIT 1 FOR UPDATE
                        """,task.id(),task.id(),planId,planId,planId))
                    throw conflict("该计划已与其他订单或供料计划共用，不能直接取消。");
            }
            // 先按物料顺序锁余额，再锁预留，与领料和人工出入库保持同一顺序。
            String reservationScope = """
                    FROM p2_stock_reservation r LEFT JOIN p2_plan_task t ON t.task_id=r.task_id
                    WHERE r.plan_id=? OR t.plan_id=? OR (r.order_id=? AND r.task_id IS NULL
                          AND r.source_type='PUBLIC_STOCK' AND r.source_id=?)
                    """;
            jdbc.queryForList("SELECT DISTINCT r.material_id " + reservationScope + " ORDER BY r.material_id",
                    Long.class,planId,planId,orderId,plan.requestId()).forEach(stock::lockBalance);
            var reservations=jdbc.query("""
                    SELECT r.reservation_id,r.reserved_quantity_ton,r.consumed_quantity_ton,r.released_quantity_ton,
                           r.order_id
                    """ + reservationScope + " ORDER BY r.reservation_id FOR UPDATE",
                    (r,n)->new Reservation(r.getLong(1),r.getBigDecimal(2),r.getBigDecimal(3),
                      r.getBigDecimal(4),r.getObject(5,Long.class)),planId,planId,orderId,plan.requestId());
            for(var reservation:reservations) {
                if(reservation.consumed().signum()!=0 || (reservation.orderId()!=null && reservation.orderId()!=orderId))
                    throw conflict("计划预留已领用，或涉及其他订单，不能直接取消。");
                BigDecimal remaining=reservation.reserved().subtract(reservation.released());
                if(remaining.signum()==0) continue;
                jdbc.update("""
                        UPDATE p2_stock_reservation SET released_quantity_ton=reserved_quantity_ton,version=version+1
                        WHERE reservation_id=?
                        """,reservation.id());
                jdbc.update("""
                        UPDATE p2_finished_allocation SET released_quantity_ton=allocated_quantity_ton,version=version+1
                        WHERE reservation_id=? AND order_id=? AND source_type='PUBLIC_STOCK'
                        """,reservation.id(),orderId);
            }
            jdbc.update("""
                    UPDATE p2_supply_commitment SET released_quantity_ton=committed_quantity_ton,version=version+1
                    WHERE plan_id=? AND fulfilled_quantity_ton=0 AND released_quantity_ton<committed_quantity_ton
                    """,planId);
            jdbc.update("UPDATE p2_plan_task SET status='CANCELLED',version=version+1 WHERE plan_id=?",planId);
            jdbc.update("UPDATE p2_plan SET status='CANCELLED',version=version+1 WHERE plan_id=?",planId);
            jdbc.update("UPDATE p2_customer_order SET version=version+1 WHERE order_id=?",orderId);
            logs.insert(new ChangeLogWrite("P2_PLAN",body.planId(),"UPDATE",
                    Map.of("status","ACTIVE"),Map.of("status","CANCELLED","orderId",raw,"taskCount",tasks.size()),
                    reason,operator,plan.version(),plan.version()+1,body.requestId()));
            return current;
        });
    }

    private boolean hasFacts(long task) {
        for(String sql:List.of(
                "SELECT output_id FROM p2_output_record WHERE task_id=? LIMIT 1 FOR UPDATE",
                "SELECT output_id FROM p2_output_task_share WHERE task_id=? LIMIT 1 FOR UPDATE",
                "SELECT input_id FROM p2_plate_input WHERE task_id=? LIMIT 1 FOR UPDATE",
                "SELECT handover_id FROM p2_rod_handover WHERE task_id=? LIMIT 1 FOR UPDATE",
                "SELECT movement_id FROM p2_stock_movement WHERE task_id=? LIMIT 1 FOR UPDATE"))
            if(exists(sql,task)) return true;
        return false;
    }
    private boolean exists(String sql,Object... args) { return !jdbc.queryForList(sql,Long.class,args).isEmpty(); }
    private record Plan(String requestId,int version) {}
    private record Task(long id,String status,Long supersededBy) {}
    private record Reservation(long id,BigDecimal reserved,BigDecimal consumed,BigDecimal released,Long orderId) {}
    private static BusinessException conflict(String message){return new BusinessException(ErrorCode.STATE_CONFLICT,message);}
    private static long id(String raw,String field){
        try {long number=Long.parseLong(raw); if(number>0)return number;} catch(NumberFormatException ignored){}
        throw BusinessException.invalid(field,"编号无效。");
    }
    private static String required(String text,String field,int max){
        if(text==null||text.isBlank()||text.strip().length()>max)throw BusinessException.invalid(field,"请填写有效内容（最多 "+max+" 字）。");
        return text.strip();
    }
}
