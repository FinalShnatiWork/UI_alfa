package com.brokerui.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * With no internal match, every lot is covered outside at the venue commission plus the venue's
 * own spread. The client must pay at least that, or each external fill loses money.
 * Both sides are priced in the same quote currency, so the check does not need yen or krone rates.
 */
class TariffFloorTest {

  /**
   * Average raw-account spread of a large raw-spread broker (IC Markets Raw, spreads page,
   * 26 Nov 2026), as a full bid/ask gap in the quote currency.
   */
  private static final Map<String, BigDecimal> VENUE_SPREAD = Map.of(
      "EURUSD", new BigDecimal("0.000010"),
      "GBPUSD", new BigDecimal("0.000012"),
      "USDCAD", new BigDecimal("0.000012"),
      "NZDUSD", new BigDecimal("0.000038"),
      "EURNOK", new BigDecimal("0.005289"),
      "USDJPY", new BigDecimal("0.0011"),
      "GBPJPY", new BigDecimal("0.0082"),
      "CADJPY", new BigDecimal("0.0048"),
      "XAUUSD", new BigDecimal("0.09"),
      "XAGUSD", new BigDecimal("0.03"));

  @Test
  void clientCommissionIsNotBelowTheVenueCommission() {
    assertTrue(TradingFees.CLIENT_PER_LOT.compareTo(TradingFees.EXCHANGE_PER_LOT) >= 0);
    assertTrue(TradingFees.CLIENT_RATE.compareTo(TradingFees.EXCHANGE_RATE) >= 0);
  }

  @Test
  void everyForexAndMetalHasItsOwnGapAtOrAboveTheVenueSpread() {
    for (String symbol : ContractSpecs.TRADABLE) {
      if (TradingFees.isCrypto(symbol)) continue;
      BigDecimal ours = PriceSpread.FULL_SPREAD.get(symbol);
      assertTrue(ours != null, symbol + " has no fixed gap");
      assertTrue(ours.compareTo(VENUE_SPREAD.get(symbol)) >= 0, symbol + " gap is below the venue spread");
    }
  }

  @Test
  void roundTripOfOneLotStaysAboveTheCostOfCoveringIt() {
    BigDecimal lot = BigDecimal.ONE;
    for (String symbol : VENUE_SPREAD.keySet()) {
      BigDecimal size = ContractSpecs.getContractSize(symbol);
      BigDecimal client = TradingFees.calculateCommission(symbol, lot, BigDecimal.ONE).multiply(BigDecimal.valueOf(2))
          .add(PriceSpread.FULL_SPREAD.get(symbol).multiply(size));
      BigDecimal hedge = TradingFees.exchangeFee(symbol, lot, BigDecimal.ONE).multiply(BigDecimal.valueOf(2))
          .add(VENUE_SPREAD.get(symbol).multiply(size));
      assertTrue(client.compareTo(hedge) > 0, symbol + " client " + client + " hedge " + hedge);
    }
  }

  @Test
  void cryptoRoundTripCoversTheSpotFee() {
    BigDecimal notional = new BigDecimal("10000");
    BigDecimal client = notional.multiply(TradingFees.CLIENT_RATE.add(PriceSpread.CRYPTO_RATE)).multiply(BigDecimal.valueOf(2));
    BigDecimal hedge = notional.multiply(TradingFees.EXCHANGE_RATE).multiply(BigDecimal.valueOf(2));
    assertEquals(0, client.compareTo(new BigDecimal("33.00")));
    assertTrue(client.compareTo(hedge) > 0);
  }

  @Test
  void euroAndGoldRoundTripsAreThePublishedNumbers() {
    BigDecimal eur = roundTrip("EURUSD", new BigDecimal("1.10"));
    BigDecimal gold = roundTrip("XAUUSD", new BigDecimal("4000"));
    assertEquals(0, eur.compareTo(new BigDecimal("9.50")), "EURUSD " + eur);
    assertEquals(0, gold.compareTo(new BigDecimal("17.50")), "XAUUSD " + gold);
  }

  @Test
  void executablePricesSitHalfTheGapAwayFromTheMid() {
    BigDecimal mid = new BigDecimal("1.10000");
    assertEquals(0, TradingFees.applySpread("EURUSD", mid, true).compareTo(new BigDecimal("1.10001")));
    assertEquals(0, TradingFees.applySpread("EURUSD", mid, false).compareTo(new BigDecimal("1.09999")));
    assertEquals(0, TradingFees.applySpread("XAUUSD", new BigDecimal("4000"), true).compareTo(new BigDecimal("4000.05")));
    assertEquals(0, TradingFees.applySpread("USDJPY", new BigDecimal("159.260"), false).compareTo(new BigDecimal("159.259")));
    assertEquals(0, TradingFees.applySpread("BTCUSD", new BigDecimal("60000"), true).compareTo(new BigDecimal("60009")));
  }

  /** Open and close of one lot at the same mid: two commissions plus the full gap. */
  private static BigDecimal roundTrip(String symbol, BigDecimal mid) {
    BigDecimal lot = BigDecimal.ONE;
    BigDecimal ask = TradingFees.applySpread(symbol, mid, true);
    BigDecimal bid = TradingFees.applySpread(symbol, mid, false);
    BigDecimal spread = ask.subtract(bid).multiply(ContractSpecs.getContractSize(symbol));
    return TradingFees.calculateCommission(symbol, lot, ask)
        .add(TradingFees.calculateCommission(symbol, lot, bid))
        .add(spread);
  }
}
