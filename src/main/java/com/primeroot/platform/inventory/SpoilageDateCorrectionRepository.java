package com.primeroot.platform.inventory;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SpoilageDateCorrectionRepository extends JpaRepository<SpoilageDateCorrection, UUID> {
	List<SpoilageDateCorrection> findByOperationIdOrderByCorrectedAtAscIdAsc(UUID operationId);
}
