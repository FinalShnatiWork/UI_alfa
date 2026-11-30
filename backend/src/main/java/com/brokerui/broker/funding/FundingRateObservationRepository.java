package com.brokerui.broker.funding;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FundingRateObservationRepository extends JpaRepository<FundingRateObservation, Long> {
  Optional<FundingRateObservation> findFirstByCurrencyOrderByFetchedAtDesc(String currency);
}
