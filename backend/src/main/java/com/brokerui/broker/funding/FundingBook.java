package com.brokerui.broker.funding;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "funding_book")
public class FundingBook {
  @Id
  private Integer id;

  @Column(name = "interest_expense_total", nullable = false, precision = 18, scale = 8)
  private BigDecimal interestExpenseTotal = BigDecimal.ZERO;

  @Column(name = "last_expense_at")
  private Instant lastExpenseAt;

  public Integer getId() { return id; }
  public void setId(Integer id) { this.id = id; }
  public BigDecimal getInterestExpenseTotal() { return interestExpenseTotal; }
  public void setInterestExpenseTotal(BigDecimal interestExpenseTotal) { this.interestExpenseTotal = interestExpenseTotal; }
  public Instant getLastExpenseAt() { return lastExpenseAt; }
  public void setLastExpenseAt(Instant lastExpenseAt) { this.lastExpenseAt = lastExpenseAt; }
}
