package com.brokerui.broker.funding;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;

@Entity
@Table(name = "funding_policy")
public class FundingPolicy {
  @Id
  private Integer id;

  @Column(nullable = false, precision = 18, scale = 8)
  private BigDecimal markup = new BigDecimal("0.015");

  @Column(name = "idle_lend_share", nullable = false, precision = 18, scale = 8)
  private BigDecimal idleLendShare = new BigDecimal("0.5");

  /** IBKR's published USD examples divide by 360. */
  @Column(name = "external_day_count", nullable = false)
  private int externalDayCount = 360;

  @Column(name = "client_day_count", nullable = false)
  private int clientDayCount = 365;

  @Column(name = "quote_max_age_hours", nullable = false)
  private int quoteMaxAgeHours = 72;

  public Integer getId() { return id; }
  public void setId(Integer id) { this.id = id; }
  public BigDecimal getMarkup() { return markup; }
  public void setMarkup(BigDecimal markup) { this.markup = markup; }
  public BigDecimal getIdleLendShare() { return idleLendShare; }
  public void setIdleLendShare(BigDecimal idleLendShare) { this.idleLendShare = idleLendShare; }
  public int getExternalDayCount() { return externalDayCount; }
  public void setExternalDayCount(int externalDayCount) { this.externalDayCount = externalDayCount; }
  public int getClientDayCount() { return clientDayCount; }
  public void setClientDayCount(int clientDayCount) { this.clientDayCount = clientDayCount; }
  public int getQuoteMaxAgeHours() { return quoteMaxAgeHours; }
  public void setQuoteMaxAgeHours(int quoteMaxAgeHours) { this.quoteMaxAgeHours = quoteMaxAgeHours; }
}
