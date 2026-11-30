package com.brokerui.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.brokerui.market.MarketPriceService;
import com.brokerui.user.AppUser;
import com.brokerui.user.AppUserRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

/** Checks that run before any money is reserved for a new order. */
class PlaceOrderGuardsTest {

  private TradingAccountRepository accountRepo;
  private BrokerOrderRepository orderRepo;
  private SymbolRepository symbolRepo;
  private AccountTransactionRepository txRepo;
  private MarginLoanService marginLoanService;
  private MarketPriceService priceService;
  private BrokerApiController controller;
  private TradingAccount ta;
  private Authentication auth;

  @BeforeEach
  void setUp() {
    AppUserRepository userRepo = mock(AppUserRepository.class);
    accountRepo = mock(TradingAccountRepository.class);
    orderRepo = mock(BrokerOrderRepository.class);
    symbolRepo = mock(SymbolRepository.class);
    txRepo = mock(AccountTransactionRepository.class);
    marginLoanService = mock(MarginLoanService.class);
    priceService = mock(MarketPriceService.class);
    controller = new BrokerApiController(
        userRepo, accountRepo, symbolRepo, mock(PositionRepository.class), orderRepo, txRepo,
        mock(NotificationRepository.class), mock(UserPreferenceRepository.class),
        mock(MT5IntegrationService.class), priceService, mock(AuditLogService.class),
        mock(NNPredictorClient.class), marginLoanService, mock(MarginLoanLedgerRepository.class),
        new CommissionLedger(txRepo));

    AppUser user = new AppUser();
    user.setId(1L);
    user.setEmail("guards@test.com");
    ta = new TradingAccount();
    ta.setId(7L);
    ta.setUser(user);
    ta.setBalance(new BigDecimal("1000"));
    ta.setLeverage(100);
    ta.setBorrowedBalance(BigDecimal.ZERO);
    ta.setCreditLimit(new BigDecimal("10000"));

    when(userRepo.findByEmailIgnoreCase("guards@test.com")).thenReturn(Optional.of(user));
    when(accountRepo.findFirstByUserIdOrderByIdAsc(1L)).thenReturn(Optional.of(ta));
    when(accountRepo.findFirstIdByUserId(1L)).thenReturn(Optional.of(7L));
    when(accountRepo.findByIdForUpdate(7L)).thenReturn(Optional.of(ta));
    when(symbolRepo.findByCode(anyString())).thenReturn(Optional.of(symbol(true)));
    when(priceService.getLivePrice(anyString())).thenReturn(90_000.0);
    when(orderRepo.save(any(BrokerOrder.class))).thenAnswer(i -> {
      BrokerOrder o = i.getArgument(0);
      o.setId(100L);
      return o;
    });
    auth = new UsernamePasswordAuthenticationToken("guards@test.com", "x");
  }

  private static Symbol symbol(boolean enabled) {
    Symbol s = new Symbol();
    s.setEnabled(enabled);
    return s;
  }

  private ResponseEntity<?> place(String symbol, String qty, String type, String limit) {
    return controller.placeOrder(auth, new BrokerApiController.PlaceOrderRequest(
        symbol, "BUY", type, new BigDecimal(qty), limit == null ? null : new BigDecimal(limit),
        null, null, null, null, null), null);
  }

  private static Object error(ResponseEntity<?> r) {
    return ((Map<?, ?>) r.getBody()).get("error");
  }

  @Test
  void noLivePriceMeansNoTradeAndNothingReserved() {
    when(priceService.getLivePrice("BTCUSD")).thenReturn(0.0);

    ResponseEntity<?> market = place("BTCUSD", "0.01", "MARKET", null);
    ResponseEntity<?> limit = place("BTCUSD", "0.01", "LIMIT", "80000");

    assertEquals(502, market.getStatusCode().value());
    assertEquals("price_unavailable", error(market));
    assertEquals("price_unavailable", error(limit));
    verify(marginLoanService, never()).tryCoverShortfall(any(), any(), any(), any());
    verify(orderRepo, never()).save(any(BrokerOrder.class));
  }

  @Test
  void debtLockRefusesTheOrderBeforeAnyReservation() {
    ta.setDebtLocked(true);
    ResponseEntity<?> r = place("BTCUSD", "0.01", "MARKET", null);
    assertEquals(400, r.getStatusCode().value());
    assertEquals("debt_locked", error(r));
    verify(marginLoanService, never()).tryCoverShortfall(any(), any(), any(), any());
    verify(orderRepo, never()).save(any(BrokerOrder.class));
  }

  @Test
  void unknownSymbolIsRefusedBeforeAnyReservation() {
    ResponseEntity<?> r = place("FOOBAR", "0.01", "MARKET", null);
    assertEquals(400, r.getStatusCode().value());
    assertEquals("symbol_not_tradable", error(r));
    verify(marginLoanService, never()).tryCoverShortfall(any(), any(), any(), any());
  }

  @Test
  void disabledSymbolIsRefused() {
    when(symbolRepo.findByCode("BTCUSD")).thenReturn(Optional.of(symbol(false)));
    assertEquals("symbol_not_tradable", error(place("BTCUSD", "0.01", "MARKET", null)));
  }

  @Test
  void legacySeededCodeIsNotTradable() {
    assertEquals("symbol_not_tradable", error(place("AAPL", "0.01", "MARKET", null)));
  }

  @Test
  void volumeBelowMinimumAboveMaximumOrOffStepIsRefused() {
    assertEquals("volume_out_of_range", error(place("BTCUSD", "0.001", "MARKET", null)));
    assertEquals("volume_out_of_range", error(place("BTCUSD", "100.01", "MARKET", null)));
    assertEquals("volume_step", error(place("BTCUSD", "0.015", "MARKET", null)));
    verify(marginLoanService, never()).tryCoverShortfall(any(), any(), any(), any());
  }

  @Test
  void pendingOrderReservesMarginAndCommission() {
    when(marginLoanService.tryCoverShortfall(eq(ta), any(), any(), any())).thenReturn(true);

    ResponseEntity<?> r = place("BTCUSD", "0.01", "LIMIT", "80000");

    assertEquals(200, r.getStatusCode().value());
    // margin 80000 × 0.01 / 100 = 8, commission 0.15% of 800 = 1.20
    ArgumentCaptor<BigDecimal> reserved = ArgumentCaptor.forClass(BigDecimal.class);
    verify(marginLoanService).tryCoverShortfall(eq(ta), reserved.capture(), any(), any());
    assertEquals(0, reserved.getValue().compareTo(new BigDecimal("9.20")), "reserved=" + reserved.getValue());
    ArgumentCaptor<BrokerOrder> saved = ArgumentCaptor.forClass(BrokerOrder.class);
    verify(orderRepo).save(saved.capture());
    assertEquals(0, saved.getValue().getReserveRemaining().compareTo(new BigDecimal("9.20")));
  }

  @Test
  void cashWaitingForWithdrawalCannotBeTraded() {
    AccountTransaction w = new AccountTransaction();
    w.setTxType("WITHDRAWAL");
    w.setStatus("PENDING");
    w.setAmount(new BigDecimal("995"));
    when(txRepo.findByTradingAccountIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(w));

    // needs ≈ 9 margin + 1.35 commission, only 5 is free of the withdrawal
    ResponseEntity<?> r = place("BTCUSD", "0.01", "MARKET", null);

    assertEquals("funds_pending_withdrawal", error(r));
    verify(marginLoanService, never()).tryCoverShortfall(any(), any(), any(), any());
    assertEquals(0, ta.getBalance().compareTo(new BigDecimal("1000")));
  }

  @Test
  void pendingWithdrawalLeavingEnoughCashDoesNotBlock() {
    AccountTransaction w = new AccountTransaction();
    w.setTxType("WITHDRAWAL");
    w.setStatus("PENDING");
    w.setAmount(new BigDecimal("100"));
    when(txRepo.findByTradingAccountIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(w));
    when(marginLoanService.tryCoverShortfall(eq(ta), any(), any(), any())).thenReturn(true);

    assertEquals(200, place("BTCUSD", "0.01", "LIMIT", "80000").getStatusCode().value());
  }

  private ResponseEntity<?> placeWithKey(String qty, String key) {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.addHeader("Idempotency-Key", key);
    return controller.placeOrder(auth, new BrokerApiController.PlaceOrderRequest(
        "BTCUSD", "BUY", "LIMIT", new BigDecimal(qty), new BigDecimal("80000"),
        null, null, null, null, null), req);
  }

  @Test
  void repeatedKeyReturnsTheFirstOrderAndReservesNothing() {
    BrokerOrder first = new BrokerOrder();
    first.setId(55L);
    first.setSymbolCode("BTCUSD");
    first.setSide("BUY");
    first.setQuantity(new BigDecimal("0.01"));
    first.setStatus("NEW");
    when(orderRepo.findByTradingAccountIdAndIdempotencyKey(7L, "click-1")).thenReturn(Optional.of(first));

    ResponseEntity<?> r = placeWithKey("0.01", "click-1");

    assertEquals(200, r.getStatusCode().value());
    assertEquals(55L, ((Map<?, ?>) r.getBody()).get("orderId"));
    assertEquals(true, ((Map<?, ?>) r.getBody()).get("duplicate"));
    verify(marginLoanService, never()).tryCoverShortfall(any(), any(), any(), any());
    verify(orderRepo, never()).save(any(BrokerOrder.class));
  }

  @Test
  void sameKeyForADifferentOrderIsRefused() {
    BrokerOrder first = new BrokerOrder();
    first.setId(55L);
    first.setSymbolCode("BTCUSD");
    first.setSide("BUY");
    first.setQuantity(new BigDecimal("0.01"));
    when(orderRepo.findByTradingAccountIdAndIdempotencyKey(7L, "click-1")).thenReturn(Optional.of(first));

    ResponseEntity<?> r = placeWithKey("0.02", "click-1");

    assertEquals(409, r.getStatusCode().value());
    assertEquals("idempotency_key_reused", error(r));
    verify(orderRepo, never()).save(any(BrokerOrder.class));
  }

  @Test
  void newKeyIsStoredWithTheOrder() {
    when(marginLoanService.tryCoverShortfall(eq(ta), any(), any(), any())).thenReturn(true);

    assertEquals(200, placeWithKey("0.01", "click-2").getStatusCode().value());

    ArgumentCaptor<BrokerOrder> saved = ArgumentCaptor.forClass(BrokerOrder.class);
    verify(orderRepo).save(saved.capture());
    assertEquals("click-2", saved.getValue().getIdempotencyKey());
  }

  @Test
  void malformedKeyIsRefusedBeforeTheAccountIsLocked() {
    ResponseEntity<?> r = placeWithKey("0.01", "x".repeat(65));

    assertEquals(400, r.getStatusCode().value());
    assertEquals("invalid_idempotency_key", error(r));
    verify(accountRepo, never()).findByIdForUpdate(any());
  }
}
