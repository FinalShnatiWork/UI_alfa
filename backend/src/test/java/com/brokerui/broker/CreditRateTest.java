package com.brokerui.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.junit.jupiter.api.Test;

/** The credit price is 6% a year, above the ~3.94% cost of borrowing dollars, and the daily slice matches. */
class CreditRateTest {

  @Test
  void sixPercentAYearIsTheDailySliceStoredOnTheAccount() {
    BigDecimal daily = new BigDecimal("0.06").divide(new BigDecimal("365"), 8, RoundingMode.HALF_UP);
    assertEquals(0, daily.compareTo(MarginLoanService.DAILY_INTEREST_RATE));
    assertEquals(0, daily.compareTo(new TradingAccount().getDailyInterestRate()));
    assertEquals(0, new BigDecimal("0.06").compareTo(MarginLoanService.ANNUAL_INTEREST_RATE));
  }

  @Test
  void oneDayOnTenThousandLeavesTheHouseAheadOfTheDollarCost() {
    BigDecimal debt = new BigDecimal("10000");
    BigDecimal interest = debt.multiply(MarginLoanService.DAILY_INTEREST_RATE);
    BigDecimal dollarCost = debt.multiply(new BigDecimal("0.0394")).divide(new BigDecimal("365"), 8, RoundingMode.HALF_UP);
    assertTrue(interest.compareTo(dollarCost) > 0, "interest " + interest + " cost " + dollarCost);
  }

  @Test
  void aYearOfDailyChargesStaysNearSixPercent() {
    BigDecimal debt = new BigDecimal("10000");
    BigDecimal grown = debt;
    for (int day = 0; day < 365; day++) {
      grown = grown.add(grown.multiply(MarginLoanService.DAILY_INTEREST_RATE)).setScale(8, RoundingMode.HALF_UP);
    }
    BigDecimal earned = grown.subtract(debt);
    assertTrue(earned.compareTo(new BigDecimal("600")) > 0);
    assertTrue(earned.compareTo(new BigDecimal("620")) < 0, "earned " + earned);
  }
}
