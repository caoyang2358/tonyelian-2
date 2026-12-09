package cn.copper.phase2.planning;

import cn.copper.phase2.common.ApiResponse;
import cn.copper.phase2.planning.PlanningModels.*;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class PlanningController {
    private final PlanningService service;
    private final InventoryOperations inventoryOperations;
    private final PlanCancellation cancellation;
    public PlanningController(PlanningService service, InventoryOperations inventoryOperations, PlanCancellation cancellation){
        this.service=service;
        this.inventoryOperations=inventoryOperations;
        this.cancellation=cancellation;
    }
    @GetMapping("/orders/{id}/open-plan") public ApiResponse<OpenPlan> openPlan(@PathVariable String id){
        return ApiResponse.success(cancellation.openPlan(id));
    }
    @PostMapping("/orders/{id}/plan-cancellations") public ApiResponse<OpenPlan> cancelPlan(
            @PathVariable String id,@RequestBody PlanCancellationWrite body){
        return ApiResponse.success(cancellation.cancel(id,body));
    }
    @GetMapping("/inventory/movements") public ApiResponse<?> movements(){return ApiResponse.success(inventoryOperations.movements());}
    @PostMapping("/inventory/manual-movements") public ApiResponse<?> move(@RequestBody InventoryOperations.MovementWrite body){return ApiResponse.success(inventoryOperations.move(body));}
    @PostMapping("/orders/{id}/deliveries") public ApiResponse<?> deliver(@PathVariable String id,@RequestBody InventoryOperations.DeliveryWrite body){return ApiResponse.success(inventoryOperations.deliver(id,body));}
    @PostMapping("/orders/{id}/stock-allocations") public ApiResponse<?> allocate(
            @PathVariable String id,@RequestBody InventoryOperations.AllocateWrite body){
        return ApiResponse.success(inventoryOperations.allocate(id,body));
    }
    @GetMapping("/orders") public ApiResponse<Page<OrderItem>> orders(@RequestParam(required=false)String keyword,@RequestParam(required=false)String wireMaterialId,@RequestParam(required=false)String dueFrom,@RequestParam(required=false)String dueTo,@RequestParam(required=false)Integer page,@RequestParam(required=false)Integer pageSize){return ApiResponse.success(service.orders(keyword,wireMaterialId,dueFrom,dueTo,page,pageSize));}
    @PostMapping("/orders") public ApiResponse<CreateResult> createOrder(@RequestBody OrderWrite body){return ApiResponse.success(service.createOrder(body));}
    @GetMapping("/orders/{id}") public ApiResponse<OrderItem> order(@PathVariable String id){return ApiResponse.success(service.order(id));}
    @GetMapping("/orders/{id}/production-progress")
    public ApiResponse<OrderProgress> productionProgress(@PathVariable String id) {
        return ApiResponse.success(service.productionProgress(id));
    }
    @GetMapping("/materials") public ApiResponse<Page<MaterialItem>> materials(@RequestParam(required=false)String type,@RequestParam(required=false)Boolean includeDisabled,@RequestParam(required=false)Integer page,@RequestParam(required=false)Integer pageSize){return ApiResponse.success(service.materials(type,includeDisabled,page,pageSize));}
    @PostMapping("/materials") public ApiResponse<CreateResult> createMaterial(@RequestBody MaterialWrite body){return ApiResponse.success(service.createMaterial(body));}
    @GetMapping("/inventory/balances") public ApiResponse<Page<InventoryItem>> inventory(@RequestParam(required=false)Integer page,@RequestParam(required=false)Integer pageSize){return ApiResponse.success(service.inventory(page,pageSize));}
    @GetMapping("/planning/capacities") public ApiResponse<List<CapacityItem>> capacities(){return ApiResponse.success(service.capacities());}
    @GetMapping("/planning/capacity-calendar") public ApiResponse<CapacityCalendar> calendar(@RequestParam String from,@RequestParam String to){return ApiResponse.success(service.capacityCalendar(from,to));}
    @GetMapping("/planning/calendar") public ApiResponse<Page<PlanTaskItem>> plans(@RequestParam String from,@RequestParam String to,@RequestParam(required=false)Integer page,@RequestParam(required=false)Integer pageSize){return ApiResponse.success(service.planTasks(from,to,page,pageSize));}
    @PostMapping("/planning/plan-confirmations") public ApiResponse<PlanConfirmationResult> confirm(@RequestBody PlanConfirmationWrite body){return ApiResponse.success(service.confirmPlan(body));}
}
