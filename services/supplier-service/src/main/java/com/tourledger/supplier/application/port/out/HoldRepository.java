package com.tourledger.supplier.application.port.out;

import com.tourledger.supplier.domain.model.Hold;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface HoldRepository {

    Optional<Hold> find(String holdKey);

    /** @throws org.springframework.dao.DuplicateKeyException if a hold with this key already exists (concurrent request) */
    void insert(Hold hold);

    /** @throws org.springframework.dao.OptimisticLockingFailureException if the hold changed concurrently */
    void update(Hold hold);

    List<String> findExpiredHoldKeys(Instant now, int limit);
}
