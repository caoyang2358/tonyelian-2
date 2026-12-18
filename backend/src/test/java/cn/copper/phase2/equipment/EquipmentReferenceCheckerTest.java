package cn.copper.phase2.equipment;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EquipmentReferenceCheckerTest {
    @Test void everyScopeCanBlockAndClearingItRemovesTheBlocker() {
        for (var scope : EquipmentRepository.REFERENCE_SCOPES) {
            var repository = mock(EquipmentRepository.class);
            when(repository.countReferences(scope.table(), 99)).thenReturn(2L, 0L);
            var checker = new EquipmentReferenceChecker(repository);
            var blockers = checker.blockers(99);
            assertEquals(1, blockers.size(), scope.type());
            assertEquals(scope.type(), blockers.get(0).type());
            assertEquals(2, blockers.get(0).count());
            assertTrue(blockers.get(0).message().length() > 30);
            assertTrue(checker.blockers(99).isEmpty(), scope.type());
        }
    }

    @Test void checkFailureMustNotBeReportedAsSafeToDelete() {
        var repository = mock(EquipmentRepository.class);
        when(repository.countReferences("dim_sensor", 99)).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class, () -> new EquipmentReferenceChecker(repository).blockers(99));
    }
}
