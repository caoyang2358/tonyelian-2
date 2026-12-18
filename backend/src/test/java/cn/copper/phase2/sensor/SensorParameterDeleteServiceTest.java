package cn.copper.phase2.sensor;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.sensor.SensorRepository.ParameterRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SensorParameterDeleteServiceTest {
    final SensorRepository repository = mock(SensorRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final ChangeLogRepository changes = mock(ChangeLogRepository.class);
    final IdempotencyService idempotency = mock(IdempotencyService.class);
    final SensorParameterDeleteService service = new SensorParameterDeleteService(repository, jdbc, changes, idempotency);
    final ParameterRow row = new ParameterRow(7, 3, "TEMP-003", "pressure", "压力", "DECIMAL", "Pa", 2, 5, true, 2);

    @SuppressWarnings("unchecked")
    void clean() {
        when(idempotency.execute(anyString(), anyString(), any(), any(), any()))
                .thenAnswer(inv -> ((Supplier<Object>) inv.getArgument(4)).get());
        when(repository.parameterContext(7)).thenReturn(Optional.of(new SensorRepository.ParameterContext(
                7, 3, "TEMP-003", "pressure", "压力", "Pa", "DECIMAL", true, true, null)));
        when(repository.lockRow(3)).thenReturn(Optional.of(new SensorRepository.SensorRow(
                3,"TEMP-003","炉温",1,null,true,null,null,null,1)));
        when(repository.lockParameter(7)).thenReturn(Optional.of(row));
        when(jdbc.update("DELETE FROM dim_sensor_parameter WHERE parameter_id=?", 7L)).thenReturn(1);
    }

    com.fasterxml.jackson.databind.JsonNode body(long version, boolean confirmed) throws Exception {
        return new ObjectMapper().readTree("{\"requestId\":\"delete-param\",\"operatorName\":\"test\",\"reason\":\"误建\",\"expectedVersion\":"
                + version + ",\"confirmed\":" + confirmed + "}");
    }

    @Test void cleanParameterDeletesOnlyItsOwnConfigAndAudits() throws Exception {
        clean();
        assertTrue(service.delete("7", body(2,true)).deleted());
        var order = inOrder(repository, jdbc, changes);
        order.verify(repository).lockRow(3);
        order.verify(repository).lockParameter(7);
        order.verify(jdbc).update("DELETE FROM p2_alert_rule_version WHERE parameter_id=? ORDER BY rule_version DESC", 7L);
        order.verify(jdbc).update("DELETE FROM p2_sensor_parameter_profile WHERE parameter_id=?", 7L);
        order.verify(jdbc).update("DELETE FROM dim_sensor_parameter WHERE parameter_id=?", 7L);
        order.verify(changes).insert(argThat(change -> change.objectType().equals("SENSOR_PARAMETER")));
        verify(repository, never()).deleteSensor(anyLong());
        verify(repository, never()).deleteParameters(anyLong());
    }

    @Test void everyHistoricalReferenceBlocksDeletionIncludingDeletedRawRecords() {
        when(jdbc.queryForObject(contains("ods_sensor_data"), eq(Long.class), eq("TEMP-003"), eq("pressure"))).thenReturn(3L);
        when(jdbc.queryForObject(contains("ads_parameter_monitor"), eq(Long.class), eq(7L))).thenReturn(1L);
        when(jdbc.queryForObject(contains("p2_alert_event"), eq(Long.class), eq(7L))).thenReturn(2L);
        var blockers=service.blockers(7,"TEMP-003","pressure");
        assertEquals(List.of("COLLECTION_DATA","MONITOR","ALERT_EVENT"), blockers.stream().map(SensorModels.DeletionBlocker::type).toList());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test void referencedParameterIsNeverPartiallyCleaned() throws Exception {
        clean();
        when(jdbc.queryForObject(contains("p2_alert_event"), eq(Long.class), eq(7L))).thenReturn(1L);
        assertThrows(BusinessException.class, () -> service.delete("7",body(2,true)));
        verify(jdbc, never()).update(startsWith("DELETE FROM p2_alert_rule_version"), eq(7L));
        verifyNoInteractions(changes);
    }

    @Test void staleVersionCannotDelete() throws Exception {
        clean();
        assertThrows(BusinessException.class, () -> service.delete("7",body(1,true)));
        verify(jdbc, never()).update(startsWith("DELETE"), eq(7L));
    }

    @Test void explicitConfirmationRequired() throws Exception {
        assertThrows(BusinessException.class, () -> service.delete("7",body(2,false)));
        verifyNoInteractions(repository,jdbc,changes);
    }

    @Test void concurrentForeignKeyReferenceReturnsBusinessConflict() throws Exception {
        clean();
        when(jdbc.update("DELETE FROM p2_alert_rule_version WHERE parameter_id=? ORDER BY rule_version DESC",7L))
                .thenThrow(new DataIntegrityViolationException("reference"));
        assertThrows(BusinessException.class, () -> service.delete("7",body(2,true)));
        verifyNoInteractions(changes);
    }
}
