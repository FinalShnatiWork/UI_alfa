package com.brokerui.broker.funding;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Optional;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Pulls the public benchmark file. A failed call leaves the last stored observation in place. */
public class IbkrBenchmarkClient {
  private final HttpClient http;
  private final ObjectMapper mapper;

  public IbkrBenchmarkClient(ObjectMapper mapper) {
    this.mapper = mapper;
    HttpClient.Builder builder = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .followRedirects(HttpClient.Redirect.NORMAL);
    SSLContext windows = windowsTrustStore();
    if (windows != null) builder.sslContext(windows);
    this.http = builder.build();
  }

  /**
   * This computer's antivirus scans HTTPS and signs it with a root that Windows trusts.
   * Java's own list does not, so the public rate file would never load. On Windows we use
   * the same roots as the browser. Anywhere else, the normal Java list is used.
   */
  private static SSLContext windowsTrustStore() {
    try {
      KeyStore store = KeyStore.getInstance("Windows-ROOT");
      store.load(null, null);
      TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      factory.init(store);
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, factory.getTrustManagers(), null);
      return context;
    } catch (GeneralSecurityException | IOException e) {
      return null;
    }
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
      if (response.statusCode() != 200) {
        org.slf4j.LoggerFactory.getLogger(IbkrBenchmarkClient.class)
            .warn("[Treasury] IBKR benchmark answered HTTP {}", response.statusCode());
        return Optional.empty();
      }
      return IbkrBenchmarkParser.parse(response.body(), mapper);
    } catch (Exception e) {
      org.slf4j.LoggerFactory.getLogger(IbkrBenchmarkClient.class)
          .warn("[Treasury] IBKR benchmark file did not answer: {}", e.toString());
      return Optional.empty();
    }
  }
}
