package cn.copper.phase2.planning;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.planning.PlanningModels.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import cn.copper.phase2.common.Json;
import cn.copper.phase2.production.StockService;

@Service
public class PlanningService {
    private final PlanningRepository repository;
    private final IdempotencyService idempotency;
    private final StockService stock;
    private final InventoryOperations inventory;
    public PlanningService(PlanningRepository repository, IdempotencyService idempotency, StockService stock, InventoryOperations inventory){
        this.repository=repository;this.idempotency=idempotency;this.stock=stock;this.inventory=inventory;
    }

    public Page<OrderItem> orders(String keyword,String wireMaterialId,String dueFrom,String dueTo,Integer page,Integer pageSize){int p=page(page),s=size(pageSize);Long m=idOrNull(wireMaterialId,"wireMaterialId");LocalDate from=dateOrNull(dueFrom,"dueFrom"),to=dateOrNull(dueTo,"dueTo");if(from!=null&&to!=null&&from.isAfter(to))throw BusinessException.invalid("dueTo","截止日期不得早于开始日期。");return new Page<>(repository.orders(keyword,m,from,to,p,s),p,s,repository.orderCount(keyword,m,from,to));}
    public OrderItem order(String raw){return repository.order(id(raw,"orderId")).orElseThrow(()->BusinessException.notFound("订单不存在。"));}
    public OrderProgress productionProgress(String raw) {
        long orderId = id(order(raw).orderId(), "orderId");
        return repository.productionProgress(orderId);
    }

    public CreateResult createOrder(OrderWrite w){require(w.requestId(),"requestId","请求编号");require(w.orderNo(),"orderNo","订单编号");require(w.customerName(),"customerName","客户名称");require(w.operatorName(),"operatorName","经办人");long material=id(w.wireMaterialId(),"wireMaterialId");MaterialItem item=repository.material(material).orElseThrow(()->BusinessException.invalid("wireMaterialId","铜丝规格不存在。"));if(!item.enabled()||!List.of("FINISHED_WIRE","COPPER_ROD").contains(item.type()))throw BusinessException.invalid("wireMaterialId","请选择已启用的铜丝或 Φ8 铜杆。");BigDecimal qty=decimal(w.requiredQuantityTon(),"requiredQuantityTon",true,3);LocalDate due=date(w.dueDate(),"dueDate");BigDecimal rod="COPPER_ROD".equals(item.type()) ? null : decimalNullable(w.manualPlannedRodTon(),"manualPlannedRodTon",3);BigDecimal amount=decimalNullable(w.contractAmountYuan(),"contractAmountYuan",2);if(Boolean.TRUE.equals(w.amountConfirmed())&&amount==null)throw BusinessException.invalid("contractAmountYuan","确认金额时必须填写合同金额。");try{return idempotency.execute(w.requestId(),"ORDER_CREATE",w,CreateResult.class,()->{long newId=repository.insertOrder(w,material,qty,due,rod,amount);return new CreateResult(String.valueOf(newId),1);});}catch(DuplicateKeyException e){throw BusinessException.invalid("orderNo","订单编号已存在。");}}

    public Page<MaterialItem> materials(String type,Boolean includeDisabled,Integer page,Integer pageSize){if(type!=null&&!List.of("COPPER_PLATE","COPPER_ROD","FINISHED_WIRE").contains(type))throw BusinessException.invalid("type","物料类型不在约定范围内。");int p=page(page),s=size(pageSize);boolean all=Boolean.TRUE.equals(includeDisabled);return new Page<>(repository.materials(type,all,p,s),p,s,repository.materialCount(type,all));}
    public CreateResult createMaterial(MaterialWrite w){require(w.requestId(),"requestId","请求编号");require(w.code(),"code","物料编码");require(w.name(),"name","物料名称");require(w.specification(),"specification","铜丝规格");require(w.operatorName(),"operatorName","经办人");try{return idempotency.execute(w.requestId(),"WIRE_MATERIAL_CREATE",w,CreateResult.class,()->new CreateResult(String.valueOf(repository.insertMaterial(w)),1));}catch(DuplicateKeyException e){throw BusinessException.invalid("specification","物料编码或铜丝规格已存在。");}}
    public Page<InventoryItem> inventory(Integer page,Integer pageSize){int p=page(page),s=size(pageSize);List<InventoryItem> all=repository.inventory();int from=Math.min((p-1)*s,all.size()),to=Math.min(from+s,all.size());return new Page<>(all.subList(from,to),p,s,all.size());}
    public List<CapacityItem> capacities(){return repository.capacities();}
    public CapacityCalendar capacityCalendar(String fromRaw,String toRaw){LocalDate from=date(fromRaw,"from"),to=date(toRaw,"to");if(from.isAfter(to))throw BusinessException.invalid("to","结束日期不得早于开始日期。");if(from.plusDays(92).isBefore(to))throw BusinessException.invalid("to","单次最多查询 93 天。");List<CapacityItem> capacities=repository.capacities();Map<String,BigDecimal> overrides=repository.overrides(from,to),planned=repository.planned(from,to);Map<String,Long> versions=repository.overrideVersions(from,to);List<CapacityDay> result=new ArrayList<>();for(LocalDate d=from;!d.isAfter(to);d=d.plusDays(1)){for(CapacityItem c:capacities){String key=c.workshopId()+"@"+d;BigDecimal normal=new BigDecimal(c.maxDailyOutputTon()),special=overrides.get(key),effective=special==null?normal:special,used=planned.getOrDefault(key,BigDecimal.ZERO);result.add(new CapacityDay(d,c.workshopId(),c.workshopName(),fmt(normal),special==null?null:fmt(special),fmt(effective),fmt(used),fmt(effective.subtract(used)),versions.get(key)));}}return new CapacityCalendar(result,from,to,true);}
    public Page<PlanTaskItem> planTasks(String fromRaw,String toRaw,Integer page,Integer pageSize){LocalDate from=date(fromRaw,"from"),to=date(toRaw,"to");if(from.isAfter(to))throw BusinessException.invalid("to","结束日期不得早于开始日期。");int p=page(page),s=size(pageSize);List<PlanTaskItem> all=repository.planTasks(from,to);int a=Math.min((p-1)*s,all.size()),b=Math.min(a+s,all.size());return new Page<>(all.subList(a,b),p,s,all.size());}

    public PlanConfirmationResult confirmPlan(PlanConfirmationWrite w){
        require(w.requestId(),"requestId","请求编号");require(w.orderId(),"orderId","订单");
        require(w.reason(),"reason","排产原因");require(w.operatorName(),"operatorName","经办人");
        long orderId=id(w.orderId(),"orderId");
        LocalDate today=LocalDate.now(cn.copper.phase2.production.ProductionTypes.ZONE);
        LocalDate rodStart=planStart(w.rodStartDate(),"rodStartDate",today);
        return idempotency.execute(w.requestId(),"PLAN_CONFIRM",w,PlanConfirmationResult.class,()->{
            repository.lockCapacities();
            OrderItem order=repository.lockOrder(orderId).orElseThrow(()->BusinessException.notFound("订单不存在。"));
            if(order.version()!=w.expectedOrderVersion())throw BusinessException.versionConflict(w.expectedOrderVersion(),order.version());
            if(!"PENDING".equals(order.deliveryResult()) || !"PENDING".equals(order.productionResult()))
                throw BusinessException.invalid("orderId","仅可为未交付、未结案的订单编排生产计划。");
            if(repository.unfinishedTasks(orderId))throw BusinessException.invalid("orderId","该订单还有未结束任务，请先登记实际产量并结束任务，再评估是否补产。");
            long rodWorkshop=repository.workshopId("WS-ROD"),wireWorkshop=repository.workshopId("WS-WIRE"),rodMaterial=repository.materialId("COPPER-ROD-PHI8");
            long product=Long.parseLong(order.wireMaterialId());
            BigDecimal shortage=new BigDecimal(order.requiredQuantityTon()).subtract(repository.allocatedTon(orderId)).max(BigDecimal.ZERO);
            if(shortage.signum()==0) throw BusinessException.invalid("orderId","本单已备足，无需再排产。");
            var balance=stock.lockBalance(rodMaterial);
            BigDecimal freeRod=inventory.available(rodMaterial,balance.physicalTon()).max(BigDecimal.ZERO);
            if(product==rodMaterial) return confirmRodOrder(w,order,orderId,rodWorkshop,rodMaterial,rodStart,shortage,freeRod);
            BigDecimal rodTotal=decimal(w.manualPlannedRodTon(),"manualPlannedRodTon",true,3);
            LocalDate requestedWireStart=planStart(w.wireStartDate(),"wireStartDate",today);
            BigDecimal wireTotal=shortage;
            BigDecimal stockRod=freeRod.min(rodTotal), netRod=rodTotal.subtract(stockRod);
            List<Scheduled> rodTasks=schedule(rodWorkshop,rodMaterial,rodStart,netRod,null);
            var wireTasks=RollingWireSchedule.arrange(requestedWireStart,wireTotal,rodTotal,stockRod,
                    rodTasks.stream().map(t->new RollingWireSchedule.RodDay(t.date(),t.quantity())).toList(),
                    day->repository.availableCapacity(wireWorkshop,day));
            List<String>warnings=new ArrayList<>();
            LocalDate firstWireDay=wireTasks.get(0).date();
            if(firstWireDay.isAfter(requestedWireStart))
                warnings.add("受可用铜杆或车间二剩余产能限制，首个拉丝任务安排在 "+firstWireDay+"。");
            BigDecimal plateTotal=plateFor(netRod);
            Map<String,Object> snapshot=new LinkedHashMap<>();snapshot.put("orderId",order.orderId());snapshot.put("orderVersion",order.version());snapshot.put("wireMaterialId",order.wireMaterialId());snapshot.put("requiredWireTon",order.requiredQuantityTon());snapshot.put("manualPlannedRodTon",fmt(rodTotal));snapshot.put("plannedPlateTon",fmt(plateTotal));
            String json;try{json=Json.MAPPER.writeValueAsString(snapshot);}catch(Exception e){throw new IllegalStateException("计划快照无法序列化。",e);}
            long planId=repository.insertPlan(w.requestId(),"web-"+w.requestId(),w.operatorName().trim(),w.reason().trim(),json);
            repository.updateOrderRodDemand(orderId,order.version(),rodTotal);
            String demandKey="order-"+orderId+"-plan-"+planId;List<String> taskIds=new ArrayList<>();List<TaskAmount> sources=new ArrayList<>(),targets=new ArrayList<>();
            BigDecimal plateLeft=plateTotal;
            for(int i=0;i<rodTasks.size();i++){
                Scheduled s=rodTasks.get(i);
                BigDecimal plate=i==rodTasks.size()-1?plateLeft:plateTotal.multiply(s.quantity()).divide(netRod,3,RoundingMode.DOWN);
                plateLeft=plateLeft.subtract(plate);
                long task=repository.insertTask(planId,rodWorkshop,rodMaterial,s.date(),s.sequence(),s.quantity(),null,plate);
                taskIds.add(String.valueOf(task));sources.add(new TaskAmount(task,s.date(),s.quantity()));
            }
            for(var s:wireTasks){
                BigDecimal use=s.rodUse();
                long task=repository.insertTask(planId,wireWorkshop,product,s.date(),
                        repository.nextSequence(wireWorkshop,s.date()),s.output(),use,null);
                repository.insertTaskOrder(task,orderId,demandKey,"WIRE_OUTPUT",s.output());
                taskIds.add(String.valueOf(task));
                if(use.signum()>0)repository.insertTaskOrder(task,orderId,demandKey,"ROD_DEMAND",use);
                BigDecimal reserved=stockRod.min(use);
                if(reserved.signum()>0)repository.reserveTaskRod(task,planId,rodMaterial,demandKey,reserved);
                stockRod=stockRod.subtract(reserved);
                if(use.compareTo(reserved)>0)targets.add(new TaskAmount(task,s.date(),use.subtract(reserved)));
            }
            linkRollingSupply(planId,rodMaterial,demandKey,sources,targets);
            LocalDate completion=wireTasks.get(wireTasks.size()-1).date();if(completion.isAfter(order.dueDate()))warnings.add("预计完成日 "+completion+" 晚于订单交期 "+order.dueDate()+"，已保留原交期并记录提醒。");
            return new PlanConfirmationResult(String.valueOf(planId),0,taskIds,List.of(order.orderId()),fmt(netRod),fmt(plateTotal),completion,warnings);
        });
    }

    private void linkRollingSupply(long plan,long material,String demandKey,List<TaskAmount> sources,List<TaskAmount> targets){
        int sourceIndex=0;
        BigDecimal available=sources.isEmpty()?BigDecimal.ZERO:sources.get(0).quantity();
        for (TaskAmount target:targets) {
            BigDecimal required=target.quantity();
            while(required.signum()>0) {
                if(sourceIndex>=sources.size()||!sources.get(sourceIndex).date().isBefore(target.date()))
                    throw new IllegalStateException("拉丝计划使用了尚未到位的铜杆。");
                TaskAmount source=sources.get(sourceIndex);
                BigDecimal amount=available.min(required);
                repository.insertCommitment(plan,source.taskId(),target.taskId(),material,demandKey,amount);
                required=required.subtract(amount);available=available.subtract(amount);
                if(available.signum()==0 && ++sourceIndex<sources.size())available=sources.get(sourceIndex).quantity();
            }
        }
        if(sourceIndex<sources.size())throw new IllegalStateException("拉丝计划未完整关联计划供杆。");
    }

    private PlanConfirmationResult confirmRodOrder(PlanConfirmationWrite w, OrderItem order, long orderId,
            long workshop, long material, LocalDate from, BigDecimal needed, BigDecimal available) {
        BigDecimal reserved=needed.min(available), toProduce=needed.subtract(reserved);
        List<Scheduled> tasks=schedule(workshop,material,from,toProduce,null);
        BigDecimal plate=plateFor(toProduce), left=plate;
        long plan=repository.insertPlan(w.requestId(),"web-"+w.requestId(),w.operatorName().trim(),w.reason().trim(),"{}");
        if(reserved.signum()>0) inventory.reservePublic(orderId,material,reserved,w.operatorName().trim(),w.requestId());
        repository.updateOrderRodDemand(orderId,order.version(),null);
        List<String> ids=new ArrayList<>();
        for(int i=0;i<tasks.size();i++){
            var t=tasks.get(i);
            BigDecimal input=i==tasks.size()-1?left:plate.multiply(t.quantity()).divide(toProduce,3,RoundingMode.DOWN);
            left=left.subtract(input);
            long task=repository.insertTask(plan,workshop,material,t.date(),t.sequence(),t.quantity(),null,input);
            repository.insertTaskOrder(task,orderId,"rod-order-"+orderId+"-plan-"+plan,"ROD_OUTPUT",t.quantity());
            ids.add(String.valueOf(task));
        }
        LocalDate completion=tasks.isEmpty()?LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")):tasks.get(tasks.size()-1).date();
        var warnings=new ArrayList<String>();
        if(reserved.signum()>0) warnings.add("已为本订单锁定 Φ8 铜杆现货 "+fmt(reserved)+" 吨。");
        if (completion.isAfter(order.dueDate())) warnings.add("预计完成日晚于原交期 "+order.dueDate()+"。");
        return new PlanConfirmationResult(String.valueOf(plan),0,ids,List.of(order.orderId()),fmt(toProduce),fmt(plate),completion,warnings);
    }

    private static BigDecimal plateFor(BigDecimal rod) { return rod.multiply(new BigDecimal("1.05")).setScale(3,RoundingMode.CEILING); }

    private List<Scheduled> schedule(long workshop,long material,LocalDate start,BigDecimal total,BigDecimal ignored){List<Scheduled> result=new ArrayList<>();BigDecimal left=total;LocalDate day=start;int guard=0;while(left.signum()>0){if(++guard>366)throw BusinessException.invalid("rodStartDate","未来一年内没有足够产能完成该计划。");BigDecimal available=repository.availableCapacity(workshop,day);if(available.signum()>0){BigDecimal q=left.min(available).setScale(3,RoundingMode.UNNECESSARY);result.add(new Scheduled(material,day,repository.nextSequence(workshop,day),q));left=left.subtract(q);}day=day.plusDays(1);}return result;}
    private record Scheduled(long materialId,LocalDate date,int sequence,BigDecimal quantity){}
    private record TaskAmount(long taskId,LocalDate date,BigDecimal quantity){}

    private static int page(Integer v){if(v==null)return 1;if(v<1)throw BusinessException.invalid("page","页码必须从 1 开始。");return v;}
    private static int size(Integer v){if(v==null)return 20;if(v<1||v>100)throw BusinessException.invalid("pageSize","每页条数必须在 1 到 100 之间。");return v;}
    private static long id(String v,String field){try{long id=Long.parseLong(v==null?"":v.trim());if(id<=0)throw new NumberFormatException();return id;}catch(NumberFormatException e){throw BusinessException.invalid(field,"必须是正整数字符串。");}}
    private static Long idOrNull(String v,String f){return v==null||v.isBlank()?null:id(v,f);}
    static LocalDate planStart(String raw,String field,LocalDate today){
        LocalDate start=date(raw,field);
        if(start.isBefore(today))throw BusinessException.invalid(field,"正式计划不能安排在过去日期。");
        return start;
    }
    private static LocalDate date(String v,String f){try{return LocalDate.parse(v==null?"":v.trim());}catch(DateTimeParseException e){throw BusinessException.invalid(f,"请使用 YYYY-MM-DD 日期格式。");}}
    private static LocalDate dateOrNull(String v,String f){return v==null||v.isBlank()?null:date(v,f);}
    private static BigDecimal decimal(String v,String f,boolean positive,int scale){BigDecimal d=decimalNullable(v,f,scale);if(d==null||(positive&&d.signum()<=0))throw BusinessException.invalid(f,"必须是大于 0 的数值。");return d;}
    private static BigDecimal decimalNullable(String v,String f,int scale){if(v==null||v.isBlank())return null;try{BigDecimal d=new BigDecimal(v.trim());if(d.signum()<0||d.scale()>scale)throw new NumberFormatException();return d.setScale(scale, RoundingMode.UNNECESSARY);}catch(ArithmeticException|NumberFormatException e){throw BusinessException.invalid(f,"数值格式有误，最多 "+scale+" 位小数。");}}
    private static String fmt(BigDecimal v){return v.setScale(3,RoundingMode.HALF_UP).toPlainString();}
    private static void require(String v,String f,String label){if(v==null||v.isBlank())throw BusinessException.invalid(f,label+"为必填项。");}
}
