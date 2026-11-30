package com.brokerui.broker.funding;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FundingTierRepository extends JpaRepository<FundingTier, Long> {
  List<FundingTier> findByCurrencyOrderByTierFromAsc(String currency);
}
