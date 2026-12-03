package com.brokerui.broker.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class CreditMathTest {
  private static final List<CreditMath.Tier> TIERS = List.of(
      new CreditMath.Tier(new BigDecimal("0"), new BigDecimal("100000"), new BigDecimal("0.015")),
      new CreditMath.Tier(new BigDecimal("100000"), new BigDecimal("1000000"), new BigDecimal("0.01")),
      new CreditMath.Tier(new BigDecimal("1000000"), null, new BigDecimal("0.0075")));
  private static final BigDecimal BENCHMARK = new BigDecimal("0.0388");

  @Test
  void halfOfOtherPeoplesIdleIsTheRoom() {
    BigDecimal room = CreditMath.headroom(
        new BigDecimal("20000"), new BigDecimal("10000"), new BigDecimal("0.5"), BigDecimal.ZERO);
    assertEquals(0, room.compareTo(new BigDecimal("5000.00000000")));
  }

  @Test
  void aClientCannotFundTheirOwnLoanFromThePool() {
    BigDecimal room = CreditMath.headroom(
        new BigDecimal("10000"), new BigDecimal("10000"), new BigDecimal("0.5"), BigDecimal.ZERO);
    assertEquals(0, room.signum());
  }

  @Test
  void alreadyDrawnPoolReducesRoom() {
    BigDecimal room = CreditMath.headroom(
        new BigDecimal("20000"), BigDecimal.ZERO, new BigDecimal("0.5"), new BigDecimal("4000"));
    assertEquals(0, room.compareTo(new BigDecimal("6000.00000000")));
  }

  @Test
  void shareIsClampedAndMissingShareIsHalf() {
    assertEquals(0, CreditMath.share(null).compareTo(new BigDecimal("0.5")));
    assertEquals(0, CreditMath.share(new BigDecimal("-1")).signum());
    assertEquals(0, CreditMath.share(new BigDecimal("2")).compareTo(BigDecimal.ONE));
  }

  @Test
  void voluntaryExternalDrawWithoutAQuoteIsRefused() {
    CreditMath.Split split = CreditMath.allocate(
        new BigDecimal("100"), new BigDecimal("40"), false, false, true);
    assertTrue(split.rejected());
  }

  @Test
  void aLossIsBookedExternallyEvenWithoutAQuote() {
    CreditMath.Split split = CreditMath.allocate(
        new BigDecimal("100"), new BigDecimal("40"), false, false, false);
    assertFalse(split.rejected());
    assertEquals(0, split.pool().compareTo(new BigDecimal("40.00000000")));
    assertEquals(0, split.external().compareTo(new BigDecimal("60.00000000")));
  }

  @Test
  void simulatedCounterpartyNeverDrawsThePool() {
    CreditMath.Split split = CreditMath.allocate(
        new BigDecimal("100"), new BigDecimal("80"), true, true, true);
    assertEquals(0, split.pool().signum());
    assertEquals(0, split.external().compareTo(new BigDecimal("100.00000000")));
  }

  @Test
  void poolCoversTheShortfallWhenRoomIsEnough() {
    CreditMath.Split split = CreditMath.allocate(
        new BigDecimal("30"), new BigDecimal("50"), false, true, true);
    assertEquals(0, split.pool().compareTo(new BigDecimal("30.00000000")));
    assertEquals(0, split.external().signum());
  }

  @Test
  void repaymentTakesExternalPrincipalFirst() {
    CreditMath.Repay repay = CreditMath.repay(
        new BigDecimal("150"), new BigDecimal("100"), new BigDecimal("80"));
    assertEquals(0, repay.external().compareTo(new BigDecimal("100")));
    assertEquals(0, repay.pool().compareTo(new BigDecimal("50")));
  }

  @Test
  void repaymentDoesNotPushPrincipalNegative() {
    CreditMath.Repay repay = CreditMath.repay(
        new BigDecimal("20"), BigDecimal.ZERO, new BigDecimal("5"));
    assertEquals(0, repay.external().signum());
    assertEquals(0, repay.pool().compareTo(new BigDecimal("5")));
  }

  @Test
  void aHigherOutsidePriceRaisesTheClientPriceByTheSameAmount() {
    BigDecimal low = CreditMath.marginalAnnual(BigDecimal.ZERO, TIERS, new BigDecimal("0.0388"))
        .add(new BigDecimal("0.015"));
    BigDecimal high = CreditMath.marginalAnnual(BigDecimal.ZERO, TIERS, new BigDecimal("0.0500"))
        .add(new BigDecimal("0.015"));
    assertEquals(0, low.compareTo(new BigDecimal("0.0688")));
    assertEquals(0, high.compareTo(new BigDecimal("0.0800")));
  }

  @Test
  void emptyBookUsesTheFirstTier() {
    BigDecimal rate = CreditMath.marginalAnnual(BigDecimal.ZERO, TIERS, BENCHMARK);
    assertEquals(0, rate.compareTo(new BigDecimal("0.0538")));
  }

  @Test
  void theNextDollarAfterOneHundredThousandUsesTheSecondTier() {
    BigDecimal rate = CreditMath.marginalAnnual(new BigDecimal("100000"), TIERS, BENCHMARK);
    assertEquals(0, rate.compareTo(new BigDecimal("0.0488")));
  }

  @Test
  void blendedRateOnOneHundredFiftyThousandWeightsBothTiers() {
    BigDecimal rate = CreditMath.blendedAnnual(new BigDecimal("150000"), TIERS, BENCHMARK);
    // 100000 at 5.38% and 50000 at 4.88%
    BigDecimal expected = new BigDecimal("100000").multiply(new BigDecimal("0.0538"))
        .add(new BigDecimal("50000").multiply(new BigDecimal("0.0488")))
        .divide(new BigDecimal("150000"), 8, java.math.RoundingMode.HALF_UP);
    assertEquals(0, rate.compareTo(expected));
  }

  @Test
  void clientPriceIsTheMarginalRatePlusTheMarkupAsADailySlice() {
    BigDecimal annual = CreditMath.marginalAnnual(BigDecimal.ZERO, TIERS, BENCHMARK).add(new BigDecimal("0.015"));
    BigDecimal daily = CreditMath.dailySlice(annual, 365);
    assertEquals(0, annual.compareTo(new BigDecimal("0.0688")));
    assertEquals(0, daily.compareTo(new BigDecimal("0.00018849")));
  }

  @Test
  void aZeroMarkupWouldLoseTheDayCountGapSoTheFloorIsHalfAPoint() {
    BigDecimal floor = CreditMath.minimumMarkup(new BigDecimal("0.0538"));
    assertEquals(0, floor.compareTo(new BigDecimal("0.005")));
    BigDecimal clientPerDay = new BigDecimal("0.0538").add(floor).divide(new BigDecimal("365"), 8, java.math.RoundingMode.HALF_UP);
    BigDecimal outsidePerDay = new BigDecimal("0.0538").divide(new BigDecimal("360"), 8, java.math.RoundingMode.HALF_UP);
    assertTrue(clientPerDay.compareTo(outsidePerDay) > 0);
  }

  @Test
  void externalExpenseUsesThe360DayCount() {
    BigDecimal daily = CreditMath.dailySlice(new BigDecimal("0.0538"), 360);
    assertEquals(0, daily.compareTo(new BigDecimal("0.00014944")));
  }

  @Test
  void anOldPoolMarkStaysWhileAnyIdleCashRemains() {
    assertEquals(0, CreditMath.excessPool(new BigDecimal("10000"), new BigDecimal("8000")).signum());
    assertEquals(0, CreditMath.excessPool(new BigDecimal("1"), new BigDecimal("8000")).signum());
    assertEquals(0, CreditMath.excessPool(BigDecimal.ZERO, new BigDecimal("8000"))
        .compareTo(new BigDecimal("8000.00000000")));
    assertEquals(0, CreditMath.excessPool(new BigDecimal("-1"), new BigDecimal("8000"))
        .compareTo(new BigDecimal("8000.00000000")));
  }
}
