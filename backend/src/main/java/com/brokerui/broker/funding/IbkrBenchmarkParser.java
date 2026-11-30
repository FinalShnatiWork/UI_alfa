package com.brokerui.broker.funding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

/** Reads the public IBKR benchmark file. The value is a percent (3.88), stored as a ratio (0.0388). */
public final class IbkrBenchmarkParser {
  public static final String BENCHMARK_URL = "https://www.interactivebrokers.com/webrest/interests/benchmarks/llc";
  public static final String RATES_URL = "https://www.interactivebrokers.com/en/trading/margin-rates.php";

  private IbkrBenchmarkParser() {}

  public record Benchmark(BigDecimal ratio, String updated) {}

  public static Optional<Benchmark> parse(String json, ObjectMapper mapper) {
    if (json == null || json.isBlank() || mapper == null) return Optional.empty();
    try {
      JsonNode root = mapper.readTree(json);
      if (!root.isArray()) return Optional.empty();
      for (JsonNode row : root) {
        if (!"USD".equalsIgnoreCase(row.path("id").asText(""))) continue;
        if (!row.hasNonNull("value")) return Optional.empty();
        BigDecimal percent = new BigDecimal(row.get("value").asText());
        if (percent.signum() < 0) return Optional.empty();
        BigDecimal ratio = percent.divide(new BigDecimal("100"), 8, RoundingMode.HALF_UP);
        String updated = row.path("updated").asText("");
        return Optional.of(new Benchmark(ratio, updated));
      }
      return Optional.empty();
    } catch (Exception e) {
      return Optional.empty();
    }
  }
}
