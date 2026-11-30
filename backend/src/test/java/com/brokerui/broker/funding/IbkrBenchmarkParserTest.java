package com.brokerui.broker.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class IbkrBenchmarkParserTest {
  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void readsTheUsdPercentIntoARatio() {
    String json = "[{\"id\":\"EUR\",\"updated\":20261127,\"value\":2.5},{\"id\":\"USD\",\"updated\":20261127,\"value\":3.88}]";
    Optional<IbkrBenchmarkParser.Benchmark> parsed = IbkrBenchmarkParser.parse(json, mapper);
    assertTrue(parsed.isPresent());
    assertEquals(0, parsed.get().ratio().compareTo(new BigDecimal("0.03880000")));
    assertEquals("20261127", parsed.get().updated());
  }

  @Test
  void aMissingUsdRowIsNotAQuote() {
    assertTrue(IbkrBenchmarkParser.parse("[{\"id\":\"EUR\",\"value\":1}]", mapper).isEmpty());
  }

  @Test
  void garbageIsNotAQuote() {
    assertTrue(IbkrBenchmarkParser.parse("not-json", mapper).isEmpty());
    assertTrue(IbkrBenchmarkParser.parse("", mapper).isEmpty());
  }
}
