package cn.copper.phase2.attachment;

import cn.copper.phase2.attachment.AttachmentModels.AttachmentRow;
import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.ChangeLogModels.ChangeLogWrite;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.common.Json;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import java.util.Optional;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AttachmentDeleteTest {
    private final AttachmentRepository repository = mock(AttachmentRepository.class);
    private final AttachmentStorage storage = mock(AttachmentStorage.class);
    private final ChangeLogRepository logs = mock(ChangeLogRepository.class);

    private AttachmentRow row(String owner) {
        return new AttachmentRow(12, owner, "3", "MANUAL", "手册.pdf", "application/pdf", 100,
                "2026/12/original", 2, null);
    }

    @SuppressWarnings("unchecked")
    private AttachmentWriteService service() {
        IdempotencyService idempotency = mock(IdempotencyService.class);
        when(idempotency.execute(anyString(), anyString(), any(), any(), any()))
                .thenAnswer(call -> ((Supplier<Object>) call.getArgument(4)).get());
        return new AttachmentWriteService(repository, storage, logs, idempotency, mock(AttachmentService.class));
    }

    private com.fasterxml.jackson.databind.node.ObjectNode body() {
        return Json.MAPPER.createObjectNode().put("requestId", "attachment-delete-test")
                .put("operatorName", "设备管理员").put("reason", "确认删除不再需要的附件")
                .put("expectedVersion", 2).put("confirmed", true);
    }

    @Test void deletesOnlyAfterChecksAndAuditsBeforeFileCleanup() {
        when(repository.lockRow(12)).thenReturn(Optional.of(row("EQUIPMENT")));
        when(repository.delete(12, 2)).thenReturn(1);
        var result = service().delete("12", body());
        assertTrue(result.deleted()); assertEquals("12", result.attachmentId());
        var order = inOrder(repository, logs, storage);
        order.verify(repository).lockRow(12);
        order.verify(repository).referenceCount(12);
        order.verify(repository).delete(12, 2);
        var audit = ArgumentCaptor.forClass(ChangeLogWrite.class);
        order.verify(logs).insert(audit.capture());
        order.verify(storage).deleteAfterCommit("2026/12/original");
        assertEquals("DELETE", audit.getValue().action());
        assertEquals(2, audit.getValue().versionBefore());
        assertNull(audit.getValue().after());
        assertTrue(audit.getValue().before().toString().contains("手册.pdf"));
    }

    @Test void referencedFileIsPreserved() {
        when(repository.lockRow(12)).thenReturn(Optional.of(row("EQUIPMENT")));
        when(repository.referenceCount(12)).thenReturn(1L);
        var failure = assertThrows(BusinessException.class, () -> service().delete("12", body()));
        assertEquals("RELATED_DATA_EXISTS", failure.errorCode().name());
        verify(repository, never()).delete(anyLong(), anyLong());
        verifyNoInteractions(storage, logs);
    }

    @Test void staleVersionIsPreserved() {
        when(repository.lockRow(12)).thenReturn(Optional.of(row("EQUIPMENT")));
        var failure = assertThrows(BusinessException.class, () -> service().delete("12", body().put("expectedVersion", 1)));
        assertEquals("VERSION_CONFLICT", failure.errorCode().name());
        verify(repository, never()).delete(anyLong(), anyLong());
        verifyNoInteractions(storage, logs);
    }

    @Test void concurrentReferenceIsReportedAsConflictAndOriginalIsRetained() {
        when(repository.lockRow(12)).thenReturn(Optional.of(row("EQUIPMENT")));
        when(repository.delete(12, 2)).thenThrow(new DataIntegrityViolationException("foreign key"));
        var failure = assertThrows(BusinessException.class, () -> service().delete("12", body()));
        assertEquals("RELATED_DATA_EXISTS", failure.errorCode().name());
        verifyNoInteractions(storage, logs);
    }

    @Test void missingAndOtherOwnersCannotBeDeletedThroughEquipmentEndpoint() {
        var service = service();
        when(repository.lockRow(12)).thenReturn(Optional.empty());
        assertEquals("NOT_FOUND", assertThrows(BusinessException.class, () -> service.delete("12", body())).errorCode().name());
        for (String owner : java.util.List.of("MAINTENANCE_CONTRACT", "KNOWLEDGE_ARTICLE", "REPAIR_ORDER", "INSPECTION")) {
            when(repository.lockRow(12)).thenReturn(Optional.of(row(owner)));
            assertEquals("VALIDATION_ERROR", assertThrows(BusinessException.class, () -> service.delete("12", body())).errorCode().name());
        }
        verify(repository, never()).delete(anyLong(), anyLong());
        verifyNoInteractions(storage, logs);
    }

    @Test void invalidRequestsNeverReachDatabase() {
        var service = service();
        assertThrows(BusinessException.class, () -> service.delete("12", null));
        for (String field : java.util.List.of("confirmed", "operatorName", "reason", "expectedVersion")) {
            var invalid = body(); invalid.remove(field);
            assertThrows(BusinessException.class, () -> service.delete("12", invalid), field);
        }
        assertThrows(BusinessException.class, () -> service.delete("12", body().put("confirmed", "true")));
        assertThrows(BusinessException.class, () -> service.delete("12", body().put("expectedVersion", -1)));
        assertThrows(BusinessException.class, () -> service.delete("12", body().put("expectedVersion", 1.5)));
        verifyNoInteractions(repository, storage, logs);
    }
}
