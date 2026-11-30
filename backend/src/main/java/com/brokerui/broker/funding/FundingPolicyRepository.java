package com.brokerui.broker.funding;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import jakarta.persistence.LockModeType;

public interface FundingPolicyRepository extends JpaRepository<FundingPolicy, Integer> {
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT p FROM FundingPolicy p WHERE p.id = 1")
  Optional<FundingPolicy> lockSingleton();
}
