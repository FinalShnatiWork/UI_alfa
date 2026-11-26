package com.brokerui.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The website copies the client commission and the spread by hand. One forex order and one
 * crypto order must cost the same amount from both copies, and every pair must have the same gap.
 */
class ClientCommissionParityTest {

  private static String tradeUtils() throws Exception {
    return Files.readString(Path.of("..", "UI-react", "src", "lib", "tradeUtils.ts"));
  }

  @Test
  void websiteScheduleMatchesTheServerOnOneOrderOfEachKind() throws Exception {
    String ts = tradeUtils();
    BigDecimal perLot = number(ts, "COMMISSION_PER_LOT");
    BigDecimal cryptoRate = number(ts, "CRYPTO_COMMISSION_RATE");

    BigDecimal lots = BigDecimal.ONE;
    BigDecimal fxPrice = new BigDecimal("1.10");
    BigDecimal javaFx = TradingFees.calculateCommission("EURUSD", lots, fxPrice);
    assertEquals(0, javaFx.compareTo(lots.multiply(perLot).setScale(2, java.math.RoundingMode.HALF_UP)));

    BigDecimal btcLots = new BigDecimal("0.1");
    BigDecimal btcPrice = new BigDecimal("60000");
    BigDecimal notional = btcPrice.multiply(btcLots).multiply(ContractSpecs.getContractSize("BTCUSD"));
    BigDecimal javaBtc = TradingFees.calculateCommission("BTCUSD", btcLots, btcPrice);
    assertEquals(0, javaBtc.compareTo(notional.multiply(cryptoRate).setScale(2, java.math.RoundingMode.HALF_UP)));
    assertEquals(0, javaFx.compareTo(new BigDecimal("3.75")));
    assertEquals(0, javaBtc.compareTo(new BigDecimal("9.00")));
  }

  @Test
  void websiteSpreadMatchesTheServerForEveryInstrument() throws Exception {
    String ts = tradeUtils();
    assertEquals(0, number(ts, "CRYPTO_SPREAD_RATE").compareTo(PriceSpread.CRYPTO_RATE));

    Matcher block = Pattern.compile("FULL_SPREAD[^=]*= \\{([^}]*)\\}").matcher(ts);
    assertTrue(block.find(), "FULL_SPREAD");
    Map<String, BigDecimal> site = new HashMap<>();
    Matcher entry = Pattern.compile("([A-Z]{6}): ([0-9.]+)").matcher(block.group(1));
    while (entry.find()) site.put(entry.group(1), new BigDecimal(entry.group(2)));

    assertEquals(PriceSpread.FULL_SPREAD.keySet(), site.keySet());
    for (Map.Entry<String, BigDecimal> e : PriceSpread.FULL_SPREAD.entrySet()) {
      assertEquals(0, e.getValue().compareTo(site.get(e.getKey())), e.getKey());
    }
  }

  private static BigDecimal number(String source, String name) {
    Matcher m = Pattern.compile(name + " = ([0-9.]+)").matcher(source);
    assertTrue(m.find(), name);
    return new BigDecimal(m.group(1));
  }
}
