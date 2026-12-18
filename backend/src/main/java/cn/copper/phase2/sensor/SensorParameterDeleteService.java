package cn.copper.phase2.sensor;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogModels.ChangeLogWrite;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.sensor.SensorModels.DeletionBlocker;
import cn.copper.phase2.sensor.SensorRepository.ParameterRow;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 只删除未被使用的误建参数；原始读数、监测快照和事件均不代为清除。 */
@Service
public class SensorParameterDeleteService {
    private final SensorRepository repository;
    private final JdbcTemplate jdbc;
    private final ChangeLogRepository changeLog;
    private final IdempotencyService idempotency;

    public SensorParameterDeleteService(SensorRepository repository, JdbcTemplate jdbc,
                                        ChangeLogRepository changeLog, IdempotencyService idempotency) {
        this.repository = repository;
        this.jdbc = jdbc;
        this.changeLog = changeLog;
        this.idempotency = idempotency;
    }

    public record DeletionCheck(String parameterId, String sensorId, String parameterCode,
                                String name, long version, boolean allowed, List<DeletionBlocker> blockers) {}
    public record DeleteResult(String parameterId, String sensorId, boolean deleted) {}

    public DeletionCheck check(String parameterId) {
        long id = SensorService.requiredId(parameterId, "parameterId", "参数");
        var parameter = repository.parameterDetail(id)
                .orElseThrow(() -> BusinessException.notFound("参数 " + id + " 不存在。"));
        var context = repository.parameterContext(id)
                .orElseThrow(() -> BusinessException.notFound("参数 " + id + " 不存在。"));
        List<DeletionBlocker> blockers = blockers(id, context.sensorCode(), parameter.parameterCode());
        return new DeletionCheck(parameter.parameterId(), parameter.sensorId(), parameter.parameterCode(),
                parameter.name(), parameter.version(), blockers.isEmpty(), blockers);
    }

    public DeleteResult delete(String parameterId, JsonNode body) {
        long id = SensorService.requiredId(parameterId, "parameterId", "参数");
        var request = SensorDeleteService.parse(body);
        return idempotency.execute(request.requestId(), "SENSOR_PARAMETER_DELETE:" + id, request,
                DeleteResult.class, () -> {
            var context = repository.parameterContext(id)
                    .orElseThrow(() -> BusinessException.notFound("参数 " + id + " 不存在或已被删除。"));
            // 与测点删除采用一致的锁顺序，避免删参数与删测点互相等待。
            repository.lockRow(context.sensorId())
                    .orElseThrow(() -> BusinessException.notFound("所属测点不存在。"));
            ParameterRow current = repository.lockParameter(id)
                    .orElseThrow(() -> BusinessException.notFound("参数 " + id + " 不存在或已被删除。"));
            if (current.version() != request.expectedVersion()) {
                throw BusinessException.versionConflict(request.expectedVersion(), current.version());
            }
            // 采集表没有参数外键，按采集身份锁住该范围后再复查，保护并发落数。
            jdbc.queryForList("SELECT record_id FROM ods_sensor_data WHERE sensor_code=? AND parameter_code=? LIMIT 1 FOR UPDATE",
                    Long.class, current.sensorCode(), current.parameterCode());
            var blockers = blockers(id, current.sensorCode(), current.parameterCode());
            if (!blockers.isEmpty()) {
                throw BusinessException.relatedData("该参数已有采集或业务记录，不能删除；请改为停用参数。", blockers);
            }
            Map<String, Object> before = new LinkedHashMap<>();
            before.put("parameter", current);
            before.put("ruleVersions", jdbc.queryForList(
                    "SELECT * FROM p2_alert_rule_version WHERE parameter_id=? ORDER BY rule_version", id));
            try {
                jdbc.update("DELETE FROM p2_alert_rule_version WHERE parameter_id=? ORDER BY rule_version DESC", id);
                jdbc.update("DELETE FROM p2_sensor_parameter_profile WHERE parameter_id=?", id);
                if (jdbc.update("DELETE FROM dim_sensor_parameter WHERE parameter_id=?", id) != 1) {
                    throw BusinessException.notFound("参数不存在或已被删除。");
                }
            } catch (DataIntegrityViolationException conflict) {
                throw BusinessException.relatedData("该参数刚刚产生新的业务引用，暂不能删除，请重新核对。", List.of());
            }
            changeLog.insert(new ChangeLogWrite("SENSOR_PARAMETER", String.valueOf(id), "DELETE", before, null,
                    request.reason(), request.operatorName(),
                    current.version() > Integer.MAX_VALUE ? null : (int) current.version(), null, request.requestId()));
            return new DeleteResult(String.valueOf(id), String.valueOf(current.sensorId()), true);
        });
    }

    List<DeletionBlocker> blockers(long parameterId, String sensorCode, String parameterCode) {
        List<DeletionBlocker> result = new ArrayList<>();
        add(result, "COLLECTION_DATA", count("SELECT COUNT(*) FROM ods_sensor_data WHERE sensor_code=? AND parameter_code=?",
                sensorCode, parameterCode), "条原始采集记录，历史读数需要保留参数归属");
        add(result, "MONITOR", count("SELECT COUNT(*) FROM ads_parameter_monitor WHERE parameter_id=?", parameterId),
                "条监测快照，参数已被监测业务使用");
        add(result, "ALERT_EVENT", count("SELECT COUNT(*) FROM p2_alert_event WHERE parameter_id=?", parameterId),
                "条告警事件，事件及后续维修需要保留判断依据");
        return List.copyOf(result);
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private static void add(List<DeletionBlocker> result, String type, long count, String text) {
        if (count > 0) result.add(new DeletionBlocker(type, count, "已有 " + count + " " + text + "；请改为停用。"));
    }
}
