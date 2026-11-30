package com.brokerui.broker.funding;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;

@Entity
@Table(name = "funding_tier")
public class FundingTier {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 8)
  private String currency;

  @Column(name = "tier_from", nullable = false, precision = 18, scale = 2)
  private BigDecimal tierFrom;

  @Column(name = "tier_to", precision = 18, scale = 2)
  private BigDecimal tierTo;

  @Column(nullable = false, precision = 18, scale = 8)
  private BigDecimal spread;

  @Column(name = "source_url", nullable = false, length = 255)
  private String sourceUrl;

  @Column(name = "copied_on", nullable = false)
  private LocalDate copiedOn;

  public Long getId() { return id; }
  public String getCurrency() { return currency; }
  public BigDecimal getTierFrom() { return tierFrom; }
  public BigDecimal getTierTo() { return tierTo; }
  public BigDecimal getSpread() { return spread; }
  public String getSourceUrl() { return sourceUrl; }
  public LocalDate getCopiedOn() { return copiedOn; }
}
