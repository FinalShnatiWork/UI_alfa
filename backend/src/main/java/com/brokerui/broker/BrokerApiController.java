package com.brokerui.broker;

import com.brokerui.user.AppUser;
import com.brokerui.user.AppUserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.transaction.annotation.Transactional;

@RestController
@RequestMapping("/api/broker")
public class BrokerApiController {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BrokerApiController.class);
  private final AppUserRepository userRepo;
  private final TradingAccountRepository accountRepo;
  private final SymbolRepository symbolRepo;
  private final PositionRepository positionRepo;
  private final BrokerOrderRepository orderRepo;
  private final AccountTransactionRepository txRepo;
  private final NotificationRepository notificationRepo;
  private final UserPreferenceRepository preferenceRepo;
  private final MT5IntegrationService mt5Service;
  private final com.brokerui.market.MarketPriceService priceService;
  private final AuditLogService auditLogService;
  private final NNPredictorClient nnPredictorClient;
  private final MarginLoanService marginLoanService;
  private final MarginLoanLedgerRepository ledgerRepo;
  private final CommissionLedger commissionLedger;

  /** Present in the running app. Unit tests construct the controller and leave this empty. */
  @PersistenceContext
  private EntityManager entityManager;

  public BrokerApiController(
      AppUserRepository userRepo,
      TradingAccountRepository accountRepo,
      SymbolRepository symbolRepo,
      PositionRepository positionRepo,
      BrokerOrderRepository orderRepo,
      AccountTransactionRepository txRepo,
      NotificationRepository notificationRepo,
      UserPreferenceRepository preferenceRepo,
      MT5IntegrationService mt5Service,
      com.brokerui.market.MarketPriceService priceService,
      AuditLogService auditLogService,
      NNPredictorClient nnPredictorClient,
      MarginLoanService marginLoanService,
      MarginLoanLedgerRepository ledgerRepo,
      CommissionLedger commissionLedger) {
    this.userRepo = userRepo;
    this.accountRepo = accountRepo;
    this.symbolRepo = symbolRepo;
    this.positionRepo = positionRepo;
    this.orderRepo = orderRepo;
    this.txRepo = txRepo;
    this.notificationRepo = notificationRepo;
    this.preferenceRepo = preferenceRepo;
    this.mt5Service = mt5Service;
    this.priceService = priceService;
    this.auditLogService = auditLogService;
    this.nnPredictorClient = nnPredictorClient;
    this.marginLoanService = marginLoanService;
    this.ledgerRepo = ledgerRepo;
    this.commissionLedger = commissionLedger;
  }

  private AppUser requireUser(Authentication auth) {
    if (auth == null || auth.getName() == null)
      throw new IllegalStateException("unauthorized");
    return userRepo.findByEmailIgnoreCase(auth.getName()).orElseThrow(() -> new IllegalStateException("unauthorized"));
  }

  private TradingAccount ensurePrimaryAccount(AppUser user) {
    TradingAccount existing = accountRepo.findFirstByUserIdOrderByIdAsc(user.getId()).orElse(null);
    if (existing != null)
      return existing;
    // GET endpoints run in read-only transactions; a brand-new user's first GET (e.g. /overview)
    // used to fail with "cannot execute INSERT in a read-only transaction". Create it in its own
    // short read-write transaction instead.
    if (txManager != null
        && org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      org.springframework.transaction.support.TransactionTemplate rw =
          new org.springframework.transaction.support.TransactionTemplate(txManager);
      rw.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      Long id = rw.execute(s -> accountRepo.findFirstByUserIdOrderByIdAsc(user.getId())
          .orElseGet(() -> createPrimaryAccount(user)).getId());
      return accountRepo.findById(id).orElseThrow();
    }
    return createPrimaryAccount(user);
  }

  /**
   * The account row locked, with the balance as it is after every earlier order has committed.
   * Loading the row first and locking it afterwards keeps the old balance in memory, so a burst
   * of orders all spend the same cash.
   */
  private TradingAccount lockPrimaryAccount(AppUser user) {
    Long id = accountRepo.findFirstIdByUserId(user.getId()).orElse(null);
    if (id == null) {
      TradingAccount created = createPrimaryAccount(user);
      id = created.getId();
      if (entityManager != null && entityManager.contains(created)) {
        entityManager.detach(created);
      }
    }
    TradingAccount locked = accountRepo.findByIdForUpdate(id).orElseThrow();
    if (entityManager != null) {
      entityManager.refresh(locked);
    }
    return locked;
  }

  private TradingAccount createPrimaryAccount(AppUser user) {
    TradingAccount ta = new TradingAccount();
    ta.setUser(user);
    ta.setAccountType("DEMO");
    ta.setCurrency("USD");
    ta.setLeverage(100);
    ta.setStatus("ACTIVE");
    ta.setBalance(new BigDecimal("100000"));
    return accountRepo.save(ta);
  }

  @Transactional(readOnly = true)@GetMapping("/overview")
  public ResponseEntity<?> overview(Authentication auth) {
    AppUser u = requireUser(auth);
    TradingAccount ta = ensurePrimaryAccount(u);
    // Return live equity that includes unrealized PNL on all open positions
    BigDecimal liveEquity = recalcEquity(ta);
    BigDecimal marginLevel = marginLoanService.computeMarginLevel(ta);
    BigDecimal marginLevelPct = marginLevel == null ? null : marginLevel.multiply(BigDecimal.valueOf(100));
    BigDecimal marginUsed = AccountEquity.marginUsed(ta,
        positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(ta.getId()), priceService);
    // Prepaid-margin model: remaining cash is free, minus payouts still waiting for an admin.
    BigDecimal pendingOut = pendingWithdrawals(ta.getId());
    BigDecimal freeMargin = AccountEquity.freeCash(ta, pendingOut);
    BigDecimal settledValue = AccountEquity.settledValue(ta,
        positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(ta.getId()),
        orderRepo.findByTradingAccountIdAndStatusInOrderByCreatedAtDesc(ta.getId(),
            com.brokerui.broker.netting.NettingService.OPEN_STATUSES),
        priceService);
    return ResponseEntity.ok(new BrokerOverviewDto(ta.getId(), ta.getAccountType(), ta.getCurrency(), ta.getLeverage(),
        ta.getBalance(), liveEquity, marginUsed, freeMargin,
        ta.getBorrowedBalance(), ta.getCreditLimit(), marginLevelPct, ta.getInterestAccruedTotal(),
        ta.getCommissionPaidTotal(), marginLoanService.quotedDailyRate(ta), marginLoanService.interestOnOpenDebt(ta),
        settledValue, pendingOut, ta.isDebtLocked()));
  }

  @Transactional(readOnly = true)@GetMapping("/positions")
  public ResponseEntity<?> positions(Authentication auth) {
    AppUser u = requireUser(auth);
    TradingAccount ta = ensurePrimaryAccount(u);
    return ResponseEntity.ok(positionRepo.findByTradingAccountIdOrderByOpenedAtDescIdDesc(ta.getId()));
  }

  @Transactional(readOnly = true)@GetMapping("/orders")
  public ResponseEntity<?> orders(Authentication auth) {
    AppUser u = requireUser(auth);
    TradingAccount ta = ensurePrimaryAccount(u);
    return ResponseEntity.ok(orderRepo.findByTradingAccountIdOrderByCreatedAtDesc(ta.getId()));
  }

  @Transactional(readOnly = true)@GetMapping("/transactions")
  public ResponseEntity<?> transactions(Authentication auth) {
    AppUser u = requireUser(auth);
    TradingAccount ta = ensurePrimaryAccount(u);
    return ResponseEntity.ok(txRepo.findByTradingAccountIdOrderByCreatedAtDesc(ta.getId()));
  }

  private static final java.util.Set<String> ALLOWED_TX_TYPES = java.util.Set.of("DEPOSIT", "WITHDRAWAL");

  @PostMapping("/transactions")
  @Transactional
  public ResponseEntity<?> createTransaction(Authentication auth,
      @RequestBody Map<String, Object> body, HttpServletRequest request) {
    AppUser u = requireUser(auth);
    TradingAccount ta = lockPrimaryAccount(u);

    Object rawType = body.get("txType");
    Object rawAmount = body.get("amount");
    if (rawType == null || rawAmount == null) {
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "missing_fields"));
    }
    String type;
    BigDecimal amount;
    try {
      type = String.valueOf(rawType).toUpperCase();
      amount = new BigDecimal(String.valueOf(rawAmount));
    } catch (Exception e) {
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "invalid_fields"));
    }
    if (!ALLOWED_TX_TYPES.contains(type)) {
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "invalid_tx_type"));
    }
    if (amount.compareTo(BigDecimal.ZERO) <= 0) {
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "amount_must_be_positive"));
    }
    BigDecimal reserved = BigDecimal.ZERO;
    if ("WITHDRAWAL".equals(type)) {
      if (ta.isDebtLocked()) {
        return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "debt_locked"));
      }
      // Cash stays on the account until an admin approves. Pending requests already
      // reserve their amount, so a second request cannot spend the same cash twice.
      reserved = pendingWithdrawals(ta.getId());
      if (ta.getBalance().subtract(reserved).compareTo(amount) < 0) {
        return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "insufficient_funds"));
      }
      BigDecimal levelAfter = marginLoanService.simulateMarginLevelAfterWithdrawal(ta, reserved.add(amount));
      if (levelAfter != null && levelAfter.compareTo(MarginLoanService.MARGIN_CALL_LEVEL) < 0) {
        return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "withdrawal_would_trigger_margin_call",
            "marginLevelAfterPct", levelAfter.multiply(BigDecimal.valueOf(100))));
      }
    }

    AccountTransaction tx = new AccountTransaction();
    tx.setTradingAccount(ta);
    tx.setTxType(type);
    tx.setAmount(amount);
    tx.setCurrency(ta.getCurrency());
    boolean withdrawalRequest = "WITHDRAWAL".equals(type);
    tx.setStatus(withdrawalRequest ? "PENDING" : "APPROVED");
    if (!withdrawalRequest) tx.setProcessedAt(Instant.now());
    Object rawMethod = body.get("method");
    if (rawMethod != null) {
      String method = String.valueOf(rawMethod).trim();
      if (method.length() > 32) method = method.substring(0, 32);
      if (!method.isEmpty()) tx.setMethod(method);
    }
    Object rawNote = body.get("note");
    if (rawNote != null) {
      String note = String.valueOf(rawNote).trim();
      if (note.length() > 2000) note = note.substring(0, 2000);
      if (!note.isEmpty()) tx.setNote(note);
    }
    txRepo.save(tx);

    BigDecimal debtRepaid = BigDecimal.ZERO;
    if ("DEPOSIT".equals(type)) {
      BigDecimal debtBefore = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
      marginLoanService.repaySettlementOrBorrow(ta, amount, "Repaid from deposit");
      BigDecimal debtAfter = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
      debtRepaid = debtBefore.subtract(debtAfter).max(BigDecimal.ZERO);
      if (debtRepaid.signum() > 0) {
        String applied = debtRepaid.setScale(2, RoundingMode.HALF_UP).toPlainString();
        String existing = tx.getNote() == null ? "" : tx.getNote();
        tx.setNote((existing.isBlank() ? "" : existing + ". ") + applied + " applied to the credit line");
        txRepo.save(tx);
      }
    }
    accountRepo.save(ta);

    auditLogService.log(u, type, type + " " + amount + " " + ta.getCurrency(), request);

    return ResponseEntity.ok(Map.of(
        "ok", true,
        "status", tx.getStatus(),
        "newBalance", ta.getBalance(),
        "debtRepaid", debtRepaid,
        "newDebt", ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance()));
  }

  /** Sum of withdrawal requests that have not been paid or refused yet. */
  private BigDecimal pendingWithdrawals(Long accountId) {
    return txRepo.findByTradingAccountIdOrderByCreatedAtDesc(accountId).stream()
        .filter(t -> "WITHDRAWAL".equals(t.getTxType()) && "PENDING".equals(t.getStatus()))
        .map(AccountTransaction::getAmount)
        .reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Private helpers
  // ───────────────────────────────────────────────────────────────────────────

  private BigDecimal recalcEquity(TradingAccount ta) {
    return AccountEquity.equity(ta, positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(ta.getId()), priceService);
  }

  /** Floating P/L for one position at {@code livePrice}. Yen and kroner are turned into dollars. */
  public static BigDecimal liveUnrealizedPnl(Position p, BigDecimal livePrice) {
    return liveUnrealizedPnl(p, livePrice, null);
  }

  public static BigDecimal liveUnrealizedPnl(Position p, BigDecimal livePrice, com.brokerui.market.MarketPriceService prices) {
    if (p == null || livePrice == null) return BigDecimal.ZERO;
    BigDecimal avg = p.getAvgPrice() == null ? BigDecimal.ZERO : p.getAvgPrice();
    BigDecimal qty = p.getQuantity() == null ? BigDecimal.ZERO : p.getQuantity().abs();
    BigDecimal quote = ("SHORT".equals(p.getSide()) ? avg.subtract(livePrice) : livePrice.subtract(avg))
        .multiply(qty).multiply(getContractSize(p.getSymbolCode()));
    java.util.function.Function<String, BigDecimal> rate = code -> code.equalsIgnoreCase(p.getSymbolCode())
        ? livePrice
        : (prices == null ? null : prices.marketPrice(code));
    BigDecimal usd = UsdQuote.toUsd(p.getSymbolCode(), quote, rate);
    if (usd != null) return usd;
    return p.getUnrealizedPnl() == null ? BigDecimal.ZERO : p.getUnrealizedPnl();
  }

  /** Margin in dollars. Null when a yen or krone cross rate is not live. */
  private BigDecimal marginUsd(String symbol, BigDecimal qty, BigDecimal price, BigDecimal leverage) {
    BigDecimal quote = price.multiply(qty).multiply(getContractSize(symbol));
    java.util.function.Function<String, BigDecimal> rate = code -> code.equalsIgnoreCase(symbol)
        ? price
        : priceService.marketPrice(code);
    BigDecimal usd = UsdQuote.toUsd(symbol, quote, rate);
    if (usd == null) return null;
    return usd.divide(leverage, 4, RoundingMode.HALF_UP);
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Place Order (POST /api/broker/orders)
  // ───────────────────────────────────────────────────────────────────────────

  /**
   * @param strictLimit optional (netting tests / API clients): keep an explicit LIMIT as a LIMIT even
   *                    when it is marketable, instead of the UI's automatic LIMIT→STOP re-classification.
   *                    The React UI never sends it, so its behaviour is unchanged.
   */
  public record PlaceOrderRequest(String symbolCode, String side, String orderType,
      BigDecimal quantity, BigDecimal limitPrice, BigDecimal stopPrice,
      BigDecimal takeProfit, BigDecimal stopLoss, Boolean acceptLoan, Boolean strictLimit) {
  }

  /** Result of the placement transaction: either a finished response, or an order to execute next. */
  private record Placement(ResponseEntity<?> response, Long executeOrderId, String auditAction) {}

  @PostMapping("/orders")
  public ResponseEntity<?> placeOrder(Authentication auth,
      @RequestBody PlaceOrderRequest body, HttpServletRequest request) {
    // Phase 1 (own transaction): validate, reserve cash, store the order. Committing here releases
    // the account lock before netting locks accounts in id order (plan R1: no deadlocks).
    Placement placement = inTransaction(() -> reserveAndStore(auth, body, request));
    if (placement.executeOrderId() == null) {
      return placement.response();
    }
    // Phase 2 (NettingService's own transaction): internal book first, then the remainder.
    if (nettingService == null) {
      throw new IllegalStateException("NettingService is not available");
    }
    com.brokerui.broker.netting.NettingService.Result r = nettingService.executeNow(placement.executeOrderId());
    AppUser u = requireUser(auth);
    if ("REJECTED".equals(r.status())) {
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "credit_limit_exceeded",
          "orderId", r.orderId()));
    }
    auditLogService.log(u, placement.auditAction(),
        body.side().trim().toUpperCase() + " " + body.quantity() + " " + body.symbolCode().trim().toUpperCase()
            + " status=" + r.status() + " routing=" + r.routing() + " internal=" + r.internalQty()
            + " external=" + r.externalQty() + (r.avgPrice() != null ? " @ " + r.avgPrice() : ""),
        request);
    Map<String, Object> resp = new java.util.LinkedHashMap<>();
    resp.put("ok", true);
    resp.put("orderId", r.orderId());
    resp.put("status", r.status());
    if (r.avgPrice() != null) resp.put("fillPrice", r.avgPrice());
    resp.put("newBalance", r.newBalance());
    resp.put("routing", r.routing());
    resp.put("filledQty", r.filledQty());
    resp.put("internalQty", r.internalQty());
    resp.put("externalQty", r.externalQty());
    resp.put("matches", r.matches());
    return ResponseEntity.ok(resp);
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private org.springframework.transaction.PlatformTransactionManager txManager;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  @org.springframework.context.annotation.Lazy
  private com.brokerui.broker.netting.NettingService nettingService;

  private <T> T inTransaction(java.util.function.Supplier<T> work) {
    if (txManager == null) return work.get(); // plain unit tests
    return new org.springframework.transaction.support.TransactionTemplate(txManager).execute(s -> work.get());
  }

  private Placement reserveAndStore(Authentication auth, PlaceOrderRequest body, HttpServletRequest request) {
    AppUser u = requireUser(auth);
    String idempotencyKey = request == null ? null : request.getHeader(IDEMPOTENCY_HEADER);
    if (idempotencyKey != null && idempotencyKey.isBlank()) idempotencyKey = null;
    if (idempotencyKey != null && !IDEMPOTENCY_KEY.matcher(idempotencyKey.trim()).matches()) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "invalid_idempotency_key")));
    }
    if (idempotencyKey != null) idempotencyKey = idempotencyKey.trim();
    TradingAccount ta = lockPrimaryAccount(u);
    // Checked under the account lock, so a second copy of the same click waits for the first and
    // then finds its order instead of reserving the money again.
    if (idempotencyKey != null) {
      BrokerOrder earlier = orderRepo.findByTradingAccountIdAndIdempotencyKey(ta.getId(), idempotencyKey).orElse(null);
      if (earlier != null) return done(repeatedOrder(earlier, body, ta));
    }
    if (ta.isDebtLocked()) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "debt_locked")));
    }

    if (body.symbolCode() == null || body.side() == null || body.quantity() == null) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "missing_fields")));
    }
    String symbolCode = body.symbolCode().trim().toUpperCase();
    String side = body.side().trim().toUpperCase();
    String orderType = body.orderType() == null ? "MARKET" : body.orderType().trim().toUpperCase();
    BigDecimal qty = body.quantity();

    String volumeError = ContractSpecs.volumeError(qty);
    if (volumeError != null) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", volumeError,
          "minLots", ContractSpecs.MIN_LOTS, "maxLots", ContractSpecs.MAX_LOTS)));
    }
    if (!"BUY".equals(side) && !"SELL".equals(side)) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "unsupported_side")));
    }
    // Unknown codes would fall back to the forex contract size (100 000) and get a huge margin.
    if (!ContractSpecs.isTradable(symbolCode)
        || symbolRepo.findByCode(symbolCode).map(s -> !s.isEnabled()).orElse(true)) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "symbol_not_tradable")));
    }
    // Cash already requested for withdrawal belongs to the client's payout, not to new trades.
    BigDecimal pendingOut = pendingWithdrawals(ta.getId());

    // ── Pending (LIMIT / STOP) orders – basic validation + fund reservation ─
    if (!"MARKET".equals(orderType)) {
      double currentPrice = livePriceOrZero(symbolCode);
      if (!(currentPrice > 0)) {
        return done(priceUnavailable());
      }
      BigDecimal bdPrice = BigDecimal.valueOf(currentPrice);

      BigDecimal targetPrice = body.limitPrice() != null ? body.limitPrice()
          : (body.stopPrice() != null ? body.stopPrice() : BigDecimal.ZERO);
      if (targetPrice.compareTo(BigDecimal.ZERO) <= 0) {
        return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "limit_price_required")));
      }
      if (!stopsValid("BUY".equals(side), targetPrice, body.stopLoss(), body.takeProfit())) {
        return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "invalid_stops")));
      }

      // Classify into STOP or LIMIT dynamically based on relationship with current market price at creation:
      String mappedOrderType = "LIMIT";
      BigDecimal mappedLimitPrice = null;
      BigDecimal mappedStopPrice = null;
      boolean strictLimit = Boolean.TRUE.equals(body.strictLimit()) && "LIMIT".equals(orderType) && body.limitPrice() != null;

      if (strictLimit) {
        // Explicit LIMIT kept as LIMIT even when marketable (netting: it may cross internally at the mid).
        mappedLimitPrice = targetPrice;
      } else if ("BUY".equals(side)) {
        if (targetPrice.compareTo(bdPrice) > 0) {
          mappedOrderType = "STOP";
          mappedStopPrice = targetPrice;
        } else {
          mappedOrderType = "LIMIT";
          mappedLimitPrice = targetPrice;
        }
      } else { // SELL
        if (targetPrice.compareTo(bdPrice) < 0) {
          mappedOrderType = "STOP";
          mappedStopPrice = targetPrice;
        } else {
          mappedOrderType = "LIMIT";
          mappedLimitPrice = targetPrice;
        }
      }

      BigDecimal leverage = BigDecimal.valueOf(ta.getLeverage() > 0 ? ta.getLeverage() : 100);
      BigDecimal marginPart = marginUsd(symbolCode, qty, targetPrice, leverage);
      if (marginPart == null) {
        return done(priceUnavailable());
      }
      // Margin and commission, like a market order; whatever the fill does not use is returned.
      BigDecimal reserved = marginPart.add(TradingFees.calculateCommission(symbolCode, qty, targetPrice));
      ResponseEntity<?> held = withdrawalHold(ta, pendingOut, reserved);
      if (held != null) return done(held);
      ResponseEntity<?> thin = refuseThinLoan(ta, marginPart, reserved);
      if (thin != null) return done(thin);
      if (!marginLoanService.tryCoverShortfall(ta, reserved, u, request)) {
        return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "credit_limit_exceeded",
            "required", reserved, "available", ta.getBalance(), "creditLimit", ta.getCreditLimit())));
      }
      accountRepo.save(ta);

      BrokerOrder order = new BrokerOrder();
      order.setTradingAccount(ta);
      order.setSymbolCode(symbolCode);
      order.setSide(side);
      order.setOrderType(mappedOrderType);
      order.setStatus("NEW");
      order.setQuantity(qty);
      order.setLimitPrice(mappedLimitPrice);
      order.setStopPrice(mappedStopPrice);
      order.setTakeProfit(body.takeProfit());
      order.setStopLoss(body.stopLoss());
      order.setReserveRemaining(reserved);
      order.setIdempotencyKey(idempotencyKey);
      order = orderRepo.save(order);
      auditLogService.log(u, "ORDER_PENDING", side + " " + qty + " " + symbolCode + " type=" + mappedOrderType, request);
      if (strictLimit) {
        return new Placement(null, order.getId(), "ORDER_PLACED");
      }
      return done(ResponseEntity.ok(Map.of("ok", true, "orderId", order.getId(), "status", "NEW",
          "newBalance", ta.getBalance())));
    }

    // ── MARKET order – live price only ──────────────────────────────────────
    double price = livePriceOrZero(symbolCode);
    if (!(price > 0)) {
      return done(priceUnavailable());
    }
    BigDecimal rawPrice = BigDecimal.valueOf(price);
    BigDecimal leverage = BigDecimal.valueOf(ta.getLeverage() > 0 ? ta.getLeverage() : 100);
    boolean isBuy = "BUY".equals(side);

    // Worst case = the external price (BUY at Ask, SELL at Bid). Netting can only make it cheaper;
    // whatever is not used is returned by FillBooking when the order fills.
    BigDecimal bdPrice = TradingFees.applySpread(symbolCode, rawPrice, isBuy);
    if (!stopsValid(isBuy, bdPrice, body.stopLoss(), body.takeProfit())) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "invalid_stops")));
    }
    BigDecimal margin = marginUsd(symbolCode, qty, bdPrice, leverage);
    if (margin == null) {
      return done(priceUnavailable());
    }
    BigDecimal commission = TradingFees.calculateCommission(symbolCode, qty, bdPrice);
    BigDecimal required = margin.add(commission);
    ResponseEntity<?> held = withdrawalHold(ta, pendingOut, required);
    if (held != null) return done(held);

    if (ta.getBalance().compareTo(required) < 0) {
      BigDecimal shortfall = required.subtract(ta.getBalance());
      BigDecimal currentDebt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
      if (currentDebt.add(shortfall).compareTo(ta.getCreditLimit()) > 0) {
        return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "credit_limit_exceeded",
            "required", required, "available", ta.getBalance(), "creditLimit", ta.getCreditLimit())));
      }
      ResponseEntity<?> thin = refuseThinLoan(ta, margin, required);
      if (thin != null) return done(thin);
      if (!Boolean.TRUE.equals(body.acceptLoan())) {
        return done(ResponseEntity.badRequest().body(Map.of(
            "ok", false,
            "error", "credit_offer_available",
            "shortfall", shortfall,
            "required", required,
            "cashBalance", ta.getBalance(),
            "creditLimit", ta.getCreditLimit(),
            "dailyInterestRate", marginLoanService.quotedDailyRate(ta)
        )));
      }
    }

    if (!marginLoanService.tryCoverShortfall(ta, required, u, request)) {
      return done(ResponseEntity.badRequest().body(Map.of("ok", false, "error", "credit_limit_exceeded",
          "required", required, "available", ta.getBalance(), "creditLimit", ta.getCreditLimit())));
    }
    accountRepo.save(ta);

    BrokerOrder order = new BrokerOrder();
    order.setTradingAccount(ta);
    order.setSymbolCode(symbolCode);
    order.setSide(side);
    order.setOrderType("MARKET");
    order.setStatus("NEW");
    order.setQuantity(qty);
    order.setTakeProfit(body.takeProfit());
    order.setStopLoss(body.stopLoss());
    order.setReserveRemaining(required);
    order.setIdempotencyKey(idempotencyKey);
    order = orderRepo.save(order);
    return new Placement(null, order.getId(), "ORDER_PLACED");
  }

  static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
  private static final java.util.regex.Pattern IDEMPOTENCY_KEY =
      java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

  /**
   * Answer to a repeated click: the order placed the first time, nothing reserved again.
   * The same key with a different order is refused, so a client bug cannot hide a real order.
   */
  private static ResponseEntity<?> repeatedOrder(BrokerOrder o, PlaceOrderRequest body, TradingAccount ta) {
    boolean same = body.symbolCode() != null && body.side() != null && body.quantity() != null
        && o.getSymbolCode().equalsIgnoreCase(body.symbolCode().trim())
        && o.getSide().equalsIgnoreCase(body.side().trim())
        && o.getQuantity().compareTo(body.quantity()) == 0;
    if (!same) {
      return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("ok", false, "error", "idempotency_key_reused",
          "orderId", o.getId()));
    }
    if ("REJECTED".equals(o.getStatus())) {
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "credit_limit_exceeded",
          "orderId", o.getId(), "duplicate", true));
    }
    Map<String, Object> resp = new java.util.LinkedHashMap<>();
    resp.put("ok", true);
    resp.put("duplicate", true);
    resp.put("orderId", o.getId());
    resp.put("status", o.getStatus());
    if (o.getEntryPrice() != null) resp.put("fillPrice", o.getEntryPrice());
    resp.put("newBalance", ta.getBalance());
    if (o.getRouting() != null) resp.put("routing", o.getRouting());
    resp.put("filledQty", o.getFilledQty());
    resp.put("internalQty", o.getInternalQty());
    resp.put("externalQty", o.getExternalQty());
    return ResponseEntity.ok(resp);
  }

  /**
   * Refuses a trade that would spend cash waiting to be withdrawn. Borrowing is not offered
   * either: the client would be lending themselves their own payout.
   */
  private static ResponseEntity<?> withdrawalHold(TradingAccount ta, BigDecimal pendingOut, BigDecimal required) {
    if (pendingOut == null || pendingOut.signum() <= 0) return null;
    BigDecimal spendable = ta.getBalance().subtract(pendingOut).max(BigDecimal.ZERO);
    if (spendable.compareTo(required) >= 0) return null;
    return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "funds_pending_withdrawal",
        "pendingWithdrawal", pendingOut, "available", spendable, "required", required));
  }

  /** BUY: SL below and TP above the reference price; SELL: the opposite. Null means not set. */
  static boolean stopsValid(boolean isBuy, BigDecimal price, BigDecimal stopLoss, BigDecimal takeProfit) {
    if (stopLoss != null) {
      if (stopLoss.signum() <= 0) return false;
      int c = stopLoss.compareTo(price);
      if (isBuy ? c >= 0 : c <= 0) return false;
    }
    if (takeProfit != null) {
      if (takeProfit.signum() <= 0) return false;
      int c = takeProfit.compareTo(price);
      if (isBuy ? c <= 0 : c >= 0) return false;
    }
    return true;
  }

  private static Placement done(ResponseEntity<?> response) {
    return new Placement(response, null, null);
  }

  private double livePriceOrZero(String symbolCode) {
    try {
      return priceService.getLivePrice(symbolCode);
    } catch (Exception e) {
      return 0.0;
    }
  }

  /** No live quote: nothing is traded until the feed answers again. */
  /** A loan that would open below 140% coverage is refused before any cash moves. */
  private ResponseEntity<?> refuseThinLoan(TradingAccount ta, BigDecimal margin, BigDecimal required) {
    if (!marginLoanService.loanIsTooThin(ta, margin, required)) return null;
    return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "credit_too_thin"));
  }

  private static ResponseEntity<Map<String, Object>> priceUnavailable() {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
        .body(Map.of("ok", false, "error", "price_unavailable"));
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Close full position (POST /api/broker/positions/{id}/close)
  // ───────────────────────────────────────────────────────────────────────────

  @PostMapping("/positions/{id}/close")
  public ResponseEntity<?> closePosition(Authentication auth,
      @PathVariable Long id, HttpServletRequest request) {
    AppUser u = requireUser(auth);
    record CloseTarget(Long id, String symbol) {}
    CloseTarget owned = inTransaction(() -> {
      TradingAccount ta = ensurePrimaryAccount(u);
      Position pos = positionRepo.findById(id).orElse(null);
      if (pos == null || pos.getTradingAccount() == null || !pos.getTradingAccount().getId().equals(ta.getId())) {
        return null;
      }
      return new CloseTarget(pos.getId(), pos.getSymbolCode());
    });
    if (owned == null) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("ok", false, "error", "position_not_found"));
    }
    if (!(livePriceOrZero(owned.symbol()) > 0)) {
      return priceUnavailable();
    }
    if (nettingService == null) {
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("ok", false, "error", "netting_unavailable"));
    }
    com.brokerui.broker.netting.NettingService.Result r = nettingService.offerClose(owned.id());
    if (r == null) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("ok", false, "error", "position_not_found"));
    }
    auditLogService.log(u, "POSITION_CLOSED",
        "offered close order " + r.orderId() + " status=" + r.status(), request);
    Map<String, Object> resp = new java.util.LinkedHashMap<>();
    resp.put("ok", true);
    resp.put("orderId", r.orderId());
    resp.put("status", r.status());
    resp.put("routing", r.routing() == null ? "" : r.routing());
    if ("PENDING_NET".equals(r.status())) resp.put("waiting", true);
    return ResponseEntity.ok(resp);
  }

  @Transactional(readOnly = true)@GetMapping("/notifications")
  public ResponseEntity<?> notifications(Authentication auth) {
    AppUser u = requireUser(auth);
    return ResponseEntity.ok(notificationRepo.findTop20ByUserIdOrderByCreatedAtDesc(u.getId()));
  }

  @Transactional(readOnly = true)@GetMapping("/preferences")
  public ResponseEntity<?> getPreferences(Authentication auth) {
    AppUser u = requireUser(auth);
    List<UserPreference> prefs = preferenceRepo.findByUser(u);
    Map<String, String> result = new java.util.LinkedHashMap<>();
    for (UserPreference p : prefs) {
      result.put(p.getPrefKey(), p.getPrefValue());
    }
    return ResponseEntity.ok(result);
  }

  @PostMapping("/preferences")
  @Transactional
  public ResponseEntity<?> savePreference(Authentication auth, @RequestBody Map<String, String> body) {
    AppUser u = requireUser(auth);
    for (Map.Entry<String, String> entry : body.entrySet()) {
      UserPreference pref = preferenceRepo.findByUserAndPrefKey(u, entry.getKey()).orElseGet(() -> {
        UserPreference p = new UserPreference();
        p.setUser(u);
        p.setPrefKey(entry.getKey());
        return p;
      });
      pref.setPrefValue(entry.getValue());
      preferenceRepo.save(pref);
    }
    return ResponseEntity.ok(Map.of("ok", true));
  }

  @Transactional(readOnly = true)@GetMapping("/orders/pending")
  public ResponseEntity<?> pendingOrders(Authentication auth) {
    AppUser u = requireUser(auth);
    TradingAccount ta = ensurePrimaryAccount(u);
    return ResponseEntity.ok(orderRepo.findByTradingAccountIdAndStatusInOrderByCreatedAtDesc(ta.getId(),
        com.brokerui.broker.netting.NettingService.OPEN_STATUSES));
  }

  @PostMapping("/orders/{id}/cancel")
  @Transactional
  public ResponseEntity<?> cancelOrder(Authentication auth, @PathVariable Long id, HttpServletRequest request) {
    AppUser u = requireUser(auth);
    // Lock order FIRST, then account — same order as OrderExecutionService.tryExecute,
    // so a fill and a cancel cannot both pass the NEW check and settle the reservation.
    BrokerOrder order = orderRepo.findByIdForUpdate(id).orElse(null);
    if (order == null) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("ok", false, "error", "order_not_found"));
    }
    TradingAccount owned = ensurePrimaryAccount(u);
    if (order.getTradingAccount() == null || !order.getTradingAccount().getId().equals(owned.getId())) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("ok", false, "error", "order_not_found"));
    }
    String st = order.getStatus() == null ? "" : order.getStatus().toUpperCase();
    if (!com.brokerui.broker.netting.NettingService.OPEN_STATUSES.contains(st)
        || "CLOSE".equalsIgnoreCase(order.getOrderType())) {
      return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "order_not_cancellable"));
    }
    if (entityManager != null && entityManager.contains(owned)) {
      entityManager.detach(owned);
    }
    TradingAccount ta = accountRepo.findByIdForUpdate(owned.getId()).orElseThrow();
    if (entityManager != null) {
      entityManager.refresh(ta);
    }
    // Refund what is still reserved for the unfilled part (whole reserve if nothing filled yet).
    if ("BUY".equalsIgnoreCase(order.getSide()) || "SELL".equalsIgnoreCase(order.getSide())) {
      BigDecimal refund = com.brokerui.broker.netting.FillBooking.outstandingReserve(order, ta);
      if (refund.compareTo(BigDecimal.ZERO) > 0) {
        marginLoanService.repaySettlementOrBorrow(ta, refund);
        order.setReserveRemaining(BigDecimal.ZERO);
        accountRepo.save(ta);
      }
    }
    order.setStatus("CANCELLED");
    order.setNetDeadline(null);
    orderRepo.save(order);
    auditLogService.log(u, "ORDER_CANCELLED", "#" + order.getId() + " " + order.getSide() + " "
        + order.getQuantity() + " " + order.getSymbolCode() + " type=" + order.getOrderType(), request);
    return ResponseEntity.ok(Map.of("ok", true, "newBalance", ta.getBalance()));
  }

  @Transactional(readOnly = true)@GetMapping("/history")
  public ResponseEntity<?> history(Authentication auth) {
    AppUser u = requireUser(auth);
    TradingAccount ta = ensurePrimaryAccount(u);
    return ResponseEntity.ok(orderRepo.findByTradingAccountIdAndStatusOrderByFilledAtDesc(ta.getId(), "FILLED"));
  }

  @Transactional(readOnly = true)@GetMapping("/credit-ledger")
  public ResponseEntity<?> creditLedger(Authentication auth) {
    AppUser u = requireUser(auth);
    TradingAccount ta = ensurePrimaryAccount(u);
    return ResponseEntity.ok(ledgerRepo.findByTradingAccountIdOrderByCreatedAtDesc(ta.getId()));
  }

  /**
   * Helper to retrieve the standard contract size multiplier for a given asset.
   *
   * @param symbol asset symbol code
   * @returns contract size multiplier
   */
  public static BigDecimal getContractSize(String symbol) {
    return ContractSpecs.getContractSize(symbol);
  }
}
