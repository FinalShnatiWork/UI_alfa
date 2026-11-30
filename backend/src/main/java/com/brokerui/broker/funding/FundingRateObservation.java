package com.brokerui.broker.funding;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "funding_rate_observation")
public class FundingRateObservation {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 8)
  private String currency;

  @Column(nullable = false, precision = 18, scale = 8)
  private BigDecimal benchmark;

  @Column(name = "benchmark_date", nullable = false, length = 16)
  private String benchmarkDate;

  @Column(name = "fetched_at", nullable = false)
  private Instant fetchedAt;

  @Column(name = "source_url", nullable = false, length = 255)
  private String sourceUrl;

  @Column(name = "raw_payload")
  private String rawPayload;

  public Long getId() { return id; }
  public String getCurrency() { return currency; }
  public void setCurrency(String currency) { this.currency = currency; }
  public BigDecimal getBenchmark() { return benchmark; }
  public void setBenchmark(BigDecimal benchmark) { this.benchmark = benchmark; }
  public String getBenchmarkDate() { return benchmarkDate; }
  public void setBenchmarkDate(String benchmarkDate) { this.benchmarkDate = benchmarkDate; }
  public Instant getFetchedAt() { return fetchedAt; }
  public void setFetchedAt(Instant fetchedAt) { this.fetchedAt = fetchedAt; }
  public String getSourceUrl() { return sourceUrl; }
  public void setSourceUrl(String sourceUrl) { this.sourceUrl = sourceUrl; }
  public String getRawPayload() { return rawPayload; }
  public void setRawPayload(String rawPayload) { this.rawPayload = rawPayload; }
}
