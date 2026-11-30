package com.brokerui.admin;

import com.brokerui.broker.funding.CreditTreasury;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** House view of idle client cash and the external dollar quote. Client balances are not changed here. */
@RestController
@RequestMapping("/api/admin/treasury")
public class TreasuryAdminController {
  private final CreditTreasury treasury;

  public TreasuryAdminController(CreditTreasury treasury) {
    this.treasury = treasury;
  }

  @GetMapping
  public CreditTreasury.TreasuryView view() {
    return treasury.view();
  }

  @PostMapping("/refresh-quote")
  public Map<String, Object> refresh() {
    boolean updated = treasury.refreshQuote();
    return Map.of("ok", true, "updated", updated);
  }

  @PostMapping("/policy")
  public ResponseEntity<?> policy(@RequestBody Map<String, Object> body) {
    try {
      BigDecimal markup = decimal(body == null ? null : body.get("markup"));
      BigDecimal share = decimal(body == null ? null : body.get("idleLendShare"));
      treasury.updatePolicy(markup, share);
      return ResponseEntity.ok(treasury.view());
    } catch (IllegalArgumentException e) {
      String code = e.getMessage() == null ? "invalid_number" : e.getMessage();
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", code));
    }
  }

  private static BigDecimal decimal(Object raw) {
    if (raw == null || String.valueOf(raw).isBlank()) return null;
    try {
      return new BigDecimal(String.valueOf(raw));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("invalid_number");
    }
  }
}
