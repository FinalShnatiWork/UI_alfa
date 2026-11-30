package com.brokerui.broker.funding;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/** Pulls the public benchmark file. A failed call leaves the last stored observation in place. */
public class IbkrBenchmarkClient {
  private final HttpClient http;
  private final ObjectMapper mapper;

  public IbkrBenchmarkClient(ObjectMapper mapper) {
    this.mapper = mapper;
    this.http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
  }

  public Optional<IbkrBenchmarkParser.Benchmark> fetch() {
    return fetch(IbkrBenchmarkParser.BENCHMARK_URL);
  }

  Optional<IbkrBenchmarkParser.Benchmark> fetch(String url) {
    try {
      HttpRequest request = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(8))
          .header("Accept", "application/json")
          .GET()
          .build();
      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) return Optional.empty();
      return IbkrBenchmarkParser.parse(response.body(), mapper);
    } catch (Exception e) {
      return Optional.empty();
    }
  }
}
