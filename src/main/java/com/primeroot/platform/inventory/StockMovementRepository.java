package com.primeroot.platform.inventory;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StockMovementRepository extends JpaRepository<StockMovement, UUID> {
	List<StockMovement> findByOperationIdOrderById(UUID operationId);
	boolean existsByReversalOfId(UUID id);

	@Query("select m.reversalOf.id from StockMovement m where m.reversalOf.id in :ids")
	List<UUID> reversedMovementIds(@Param("ids") List<UUID> ids);

	@Query("""
		select m from StockMovement m where m.operation.branch.id in :branches
		and coalesce(m.operation.effectiveAt, m.operation.postedAt) >= :from
		and coalesce(m.operation.effectiveAt, m.operation.postedAt) < :until
		order by coalesce(m.operation.effectiveAt, m.operation.postedAt) desc, m.id
		""")
	Page<StockMovement> history(List<UUID> branches, Instant from, Instant until, Pageable pageable);

	@Query("""
		select m.batch.branch.id, m.batch.product.id, sum(m.quantity)
		from StockMovement m where m.operation.branch.id in :branches and m.operation.postedAt < :until
		group by m.batch.branch.id, m.batch.product.id
		""")
	List<Object[]> balances(List<UUID> branches, Instant until);

	@Query("""
		select m.batch.branch.id, m.batch.product.id, m.kind, sum(m.quantity)
		from StockMovement m where m.operation.branch.id in :branches
		and coalesce(m.operation.effectiveAt, m.operation.postedAt) >= :from
		and coalesce(m.operation.effectiveAt, m.operation.postedAt) < :until
		group by m.batch.branch.id, m.batch.product.id, m.kind
		""")
	List<Object[]> totals(List<UUID> branches, Instant from, Instant until);
}
