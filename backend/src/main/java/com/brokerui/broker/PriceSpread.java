package com.brokerui.broker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * The platform's bid/ask spread around the live mid price. Pure (no Spring / JPA) so the netting
 * core can use it; {@link TradingFees#applySpread} delegates here.
 * <p>
 * Forex and metals have a fixed gap in the quote currency, set just above the average raw spread
 * of a large raw-account broker, so an order sent outside is not sold below the cost of covering it.
 * Crypto keeps a share of the price.
 */
public final class PriceSpread {
  private PriceSpread() {}

  /** Crypto: 0.015% of the mid on each side. Also used for codes without a fixed gap. */
  public static final BigDecimal CRYPTO_RATE = new BigDecimal("0.00015");

  /** Full gap between bid and ask, in the quote currency. Half of it sits on each side. */
  public static final Map<String, BigDecimal> FULL_SPREAD = Map.of(
      "EURUSD", new BigDecimal("0.00002"),
      "GBPUSD", new BigDecimal("0.00002"),
      "USDCAD", new BigDecimal("0.00002"),
      "NZDUSD", new BigDecimal("0.00005"),
      "EURNOK", new BigDecimal("0.0054"),
      "USDJPY", new BigDecimal("0.002"),
      "GBPJPY", new BigDecimal("0.010"),
      "CADJPY", new BigDecimal("0.006"),
      "XAUUSD", new BigDecimal("0.10"),
      "XAGUSD", new BigDecimal("0.032"));

  private static final BigDecimal TWO = BigDecimal.valueOf(2);

  /** Distance from the mid to the bid or to the ask. */
  public static BigDecimal halfSpread(String symbol, BigDecimal mid) {
    BigDecimal full = symbol == null ? null : FULL_SPREAD.get(symbol.toUpperCase());
    if (full != null) return full.divide(TWO);
    return mid.multiply(CRYPTO_RATE);
  }

  /** Ask when the client buys, bid when the client sells. */
  public static BigDecimal apply(String symbol, BigDecimal rawPrice, boolean isBuy) {
    if (rawPrice == null || rawPrice.compareTo(BigDecimal.ZERO) <= 0) return rawPrice;
    BigDecimal half = halfSpread(symbol, rawPrice);
    BigDecimal price = isBuy ? rawPrice.add(half) : rawPrice.subtract(half);
    return price.setScale(5, RoundingMode.HALF_UP);
  }
}
