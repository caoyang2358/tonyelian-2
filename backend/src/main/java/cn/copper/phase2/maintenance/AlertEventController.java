package cn.copper.phase2.maintenance;

import cn.copper.phase2.common.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import cn.copper.phase2.maintenance.AlertEventModels.AlertEventDetail;
import cn.copper.phase2.maintenance.AlertEventModels.AlertEventPage;
import cn.copper.phase2.maintenance.AlertEventModels.AlertEventQuery;
import cn.copper.phase2.maintenance.AlertEventModels.HandlingCommand;
import cn.copper.phase2.maintenance.AlertEventModels.HandlingRecordPage;
import cn.copper.phase2.maintenance.AlertEventModels.HandlingResult;
import cn.copper.phase2.maintenance.AlertEventModels.ManualEventCommand;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运维管理 · 提醒页签接口：S1-A01 列表、S1-A02 详情、S1-A03 人工处理、S1-A04 处理历史。
 */
@RestController
@RequestMapping("/api/v1/alert-events")
public class AlertEventController {
    private final AlertEventService service;
    private final AlertEventAutoTriggerService autoTrigger;

    public AlertEventController(AlertEventService service, AlertEventAutoTriggerService autoTrigger) {
        this.service = service;
        this.autoTrigger = autoTrigger;
    }

    @GetMapping
    public ApiResponse<AlertEventPage> alertEvents(
            @RequestParam(required = false) String equipmentId,
            @RequestParam(required = false) String sensorId,
            @RequestParam(required = false) String parameterId,
            @RequestParam(required = false) String eventState,
            @RequestParam(required = false) String handlingState,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        AlertEventQuery query = new AlertEventQuery(
                equipmentId, sensorId, parameterId, eventState, handlingState, from, to, sort, scope);
        return ApiResponse.success(service.events(query, page, pageSize));
    }

    @GetMapping("/{eventId}")
    public ApiResponse<AlertEventDetail> alertEvent(@PathVariable String eventId) {
        return ApiResponse.success(service.event(eventId));
    }

    @GetMapping("/{eventId}/handling-records")
    public ApiResponse<HandlingRecordPage> handlingRecords(
            @PathVariable String eventId,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return ApiResponse.success(service.handlingRecords(eventId, page, pageSize));
    }

    @PostMapping("/{eventId}/handling-records")
    public ApiResponse<HandlingResult> handle(@PathVariable String eventId,
                                              @RequestBody HandlingCommand command) {
        return ApiResponse.success(service.handle(eventId, command));
    }

    /**
     * S1-A05 人工补录异常事件。
     *
     * <p>与 S1-A03 的方向相反：那个只记人工动作、不动事实；这个写事实，因此必须带补录人与
     * 补录原因，并在 source_reference 里标成 MANUAL，列表上用标签与采集判定分开。</p>
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<AlertEventDetail> createManualEvent(@RequestBody ManualEventCommand command) {
        return ApiResponse.success(service.createManual(command));
    }

    /**
     * 实时判定入口：给定参数与读数，按当前生效规则判定是否超限。
     *
     * <p>超限且无进行中事件 → 自动建一条 REALTIME 事件；读数回到报警范围且事件由采集判定产生
     * → 登记 recovered_at 并按自然恢复结束。用于脚本/联调触发，与页面的事件来源标签
     * （REALTIME=实时采集）对应。</p>
     */
    @PostMapping("/evaluate")
    public ApiResponse<Map<String, Object>> evaluateReading(@RequestBody JsonNode body) {
        String parameterId = body.path("parameterId").asText("");
        String valueText = body.path("value").asText("");
        if (parameterId.isBlank() || valueText.isBlank()) {
            throw new InvalidRequestException("parameterId", "参数编号与读数均为必填。");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(valueText);
        } catch (NumberFormatException error) {
            throw new InvalidRequestException("value", "读数必须是数字。");
        }
        long id;
        try {
            id = Long.parseLong(parameterId.trim());
        } catch (NumberFormatException error) {
            throw new InvalidRequestException("parameterId", "参数编号必须是整数。");
        }
        if (id <= 0) {
            throw new InvalidRequestException("parameterId", "参数编号必须大于 0。");
        }
        AlertEventAutoTriggerService.Verdict verdict =
                autoTrigger.evaluate(id, value, AlertEventAutoTriggerService.now());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("verdict", verdict.name());
        result.put("parameterId", parameterId);
        result.put("value", valueText);
        return ApiResponse.success(result);
    }
}
