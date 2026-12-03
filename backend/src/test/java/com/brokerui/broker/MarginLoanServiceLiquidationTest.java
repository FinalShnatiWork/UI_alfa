package com.brokerui.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.brokerui.broker.netting.NettingService;
import com.brokerui.market.MarketPriceService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Regression tests for the liquidation debt write-off fix in {@link MarginLoanService}.
 * They run the same pick-next-position and write-off steps as the live path; only the close
 * itself is done at market instead of through the internal book.
 * <p>
 * A debt left after every position is gone stays a debt and locks the account.
 * Debt is not forgiven just because the loop stopped early while positions were still open.
 */
class MarginLoanServiceLiquidationTest {

  private TradingAccountRepository accountRepo;
  private PositionRepository positionRepo;
  private BrokerOrderRepository orderRepo;
  private MarginLoanLedgerRepository ledgerRepo;
  private NotificationRepository notificationRepo;
  private MarketPriceService priceService;
  private AuditLogService auditLogService;
  private MarginLoanService service;

  private Map<String, Double> livePrices;
  private List<Position> livePositions;

  private void setUp(TradingAccount ta, List<Position> initialPositions) {
    accountRepo = mock(TradingAccountRepository.class);
    positionRepo = mock(PositionRepository.class);
    orderRepo = mock(BrokerOrderRepository.class);
    ledgerRepo = mock(MarginLoanLedgerRepository.class);
    notificationRepo = mock(NotificationRepository.class);
    priceService = mock(MarketPriceService.class);
    auditLogService = mock(AuditLogService.class);
    AccountTransactionRepository txRepo = mock(AccountTransactionRepository.class);
    service = new MarginLoanService(accountRepo, positionRepo, orderRepo, ledgerRepo,
        notificationRepo, new CommissionLedger(txRepo), priceService, auditLogService);

    livePositions = new ArrayList<>(initialPositions);
    livePrices = new HashMap<>();

    when(accountRepo.findByIdForUpdate(anyLong())).thenReturn(Optional.of(ta));
    when(positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(anyLong()))
        .thenAnswer(inv -> new ArrayList<>(livePositions));
    when(positionRepo.findByIdForUpdate(anyLong())).thenAnswer(inv -> livePositions.stream()
        .filter(p -> p.getId().equals(inv.getArgument(0))).findFirst());
    doAnswer(inv -> {
      livePositions.remove((Position) inv.getArgument(0));
      return null;
    }).when(positionRepo).delete(any(Position.class));
    when(priceService.getLivePrice(anyString())).thenAnswer(inv -> {
      Double p = livePrices.get((String) inv.getArgument(0));
      return p == null ? 0.0 : p;
    });
  }

  private static long nextPositionId = 1;

  private static Position position(String symbol, String side, BigDecimal qty, BigDecimal avg) {
    Position p = new Position();
    ReflectionTestUtils.setField(p, "id", nextPositionId++);
    p.setSymbolCode(symbol);
    p.setSide(side);
    p.setQuantity(qty);
    p.setAvgPrice(avg);
    p.setOpenedAt(Instant.now());
    return p;
  }

  /** Mirrors {@link MarginLoanService#repaySettlementOrBorrow} for a single settlement. */
  private static BigDecimal debtAfterSettle(BigDecimal startDebt, BigDecimal startBal, BigDecimal amount) {
    if (amount.compareTo(BigDecimal.ZERO) > 0) {
      return startDebt.subtract(amount.min(startDebt));
    }
    BigDecimal loss = amount.abs();
    if (startBal.compareTo(loss) >= 0) return startDebt;
    return startDebt.add(loss.subtract(startBal)).min(new BigDecimal("10000"));
  }

  private static TradingAccount account(BigDecimal balance, BigDecimal debt, int leverage) {
    TradingAccount ta = new TradingAccount();
    ta.setId(1L);
    ta.setLeverage(leverage);
    ta.setBalance(balance);
    ta.setBorrowedBalance(debt);
    return ta;
  }

  @Test
  void aLossPastTheCreditLimitDoesNotDrawOtherClientsCash() {
    TradingAccount ta = account(new BigDecimal("100"), new BigDecimal("9900"), 100);
    ta.setFundedFromPool(BigDecimal.ZERO);
    ta.setFundedFromExternal(new BigDecimal("9900"));
    setUp(ta, List.of());

    service.repaySettlementOrBorrow(ta, new BigDecimal("-500"));

    assertEquals(0, ta.getBorrowedBalance().compareTo(new BigDecimal("10300")));
    assertEquals(0, ta.getFundedFromPool().signum());
    assertEquals(0, ta.getFundedFromExternal().compareTo(new BigDecimal("10200")));
  }

  @Test
  void stopOutStartsWhenOwnMoneyIsDownToAFifthOfTheMarginPlusTheClosingFee() {
    assertTrue(MarginLoanService.ownMoneyIsGone(new BigDecimal("20"), new BigDecimal("100"), BigDecimal.ZERO));
    assertFalse(MarginLoanService.ownMoneyIsGone(new BigDecimal("21"), new BigDecimal("100"), BigDecimal.ZERO));
    assertTrue(MarginLoanService.ownMoneyIsGone(new BigDecimal("34"), new BigDecimal("100"), new BigDecimal("15")));
    assertFalse(MarginLoanService.ownMoneyIsGone(new BigDecimal("36"), new BigDecimal("100"), new BigDecimal("15")));
    assertTrue(MarginLoanService.ownMoneyIsGone(new BigDecimal("-1"), BigDecimal.ZERO, BigDecimal.ZERO));
  }

  @Test
  void anAccountWithoutDebtIsStoppedOutWhenItsOwnMoneyIsGone() {
    Position pos = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(new BigDecimal("5"), BigDecimal.ZERO, 100);
    setUp(ta, List.of(pos));
    livePrices.put("BTCUSD", 94.0);

    service.liquidateAccount(1L);

    assertTrue(livePositions.isEmpty(), "own money is gone, so the trade must be closed");
  }

  @Test
  void anAccountWithoutDebtKeepsItsTradeWhileItsOwnMoneyLasts() {
    Position pos = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(new BigDecimal("5"), BigDecimal.ZERO, 100);
    setUp(ta, List.of(pos));
    livePrices.put("BTCUSD", 97.0);

    service.liquidateAccount(1L);

    assertEquals(1, livePositions.size(), "about $3 of own money is left, the trade stays open");
    assertEquals(0, ta.getBorrowedBalance().signum());
  }

  @Test
  void aLevelBetweenTheWarningAndTheSaleDoesNotClose() {
    Position pos = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("0.94"), 100);
    setUp(ta, List.of(pos));
    livePrices.put("BTCUSD", 100.0);

    service.liquidateAccount(1L);

    assertEquals(1, livePositions.size(), "106% is under the warning and above the sale, so the trade stays");
  }

  @Test
  void residualDebtStaysAndLocksOnce() {
    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("250"), 100);
    ta.setLastInterestAt(Instant.now());
    setUp(ta, List.of());

    service.finishLiquidation(1L);

    org.mockito.ArgumentCaptor<MarginLoanLedger> row = org.mockito.ArgumentCaptor.forClass(MarginLoanLedger.class);
    verify(ledgerRepo).save(row.capture());
    assertEquals("LIQUIDATION", row.getValue().getEntryType());
    assertEquals(0, row.getValue().getAmount().signum());
    assertEquals(0, row.getValue().getBorrowedAfter().compareTo(new BigDecimal("250")));
    assertEquals(0, ta.getBorrowedBalance().compareTo(new BigDecimal("250")));
    assertTrue(ta.isDebtLocked());
    assertTrue(ta.getLastInterestAt() != null);

    service.finishLiquidation(1L);
    verify(ledgerRepo, times(1)).save(any(MarginLoanLedger.class));
  }

  @Test
  void doesNotWriteOffDebt_whenMarginLevelRecoversBeforeAllPositionsClosed() {
    // Position A: worst (biggest loss) -> closed first.
    Position posA = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    // Position B: stays open once margin recovers.
    Position posB = position("ETHUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));

    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("10"), 100);
    setUp(ta, List.of(posA, posB));

    // A is deep underwater (live 50 vs avg 100); B is flat for now.
    livePrices.put("BTCUSD", 50.0);
    livePrices.put("ETHUSD", 100.0);

    // The instant A is liquidated, simulate the market for B moving sharply in the
    // client's favor in the time it took to process A's closure — the realistic trigger
    // for a margin level recovering mid-liquidation.
    doAnswer(inv -> {
      livePositions.remove((Position) inv.getArgument(0));
      livePrices.put("ETHUSD", 300.0);
      return null;
    }).when(positionRepo).delete(any(Position.class));

    PositionCloseMath.Snapshot firstClose = PositionCloseMath.compute(posA, ta, new BigDecimal("50"));
    BigDecimal expectedDebt = debtAfterSettle(new BigDecimal("10"), BigDecimal.ZERO, firstClose.settlement());

    service.liquidateAccount(1L);

    assertFalse(livePositions.contains(posA), "the worst position should have been closed");
    assertTrue(livePositions.contains(posB), "recovery should stop the liquidation before touching the 2nd position");
    assertEquals(0, ta.getBorrowedBalance().compareTo(expectedDebt),
        "remaining debt must NOT be forgiven once margin level recovers — got " + ta.getBorrowedBalance());
  }

  @Test
  void writesOffDebt_whenAllPositionsExhaustedAndDebtStillUnpayable() {
    // Single, catastrophically-losing position with nothing left to liquidate after it.
    Position posA = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("5"), 100);
    setUp(ta, List.of(posA));

    livePrices.put("BTCUSD", 10.0); // huge loss, nowhere near covering the debt

    service.liquidateAccount(1L);

    assertTrue(livePositions.isEmpty(), "the only position should have been liquidated");
    assertTrue(ta.getBorrowedBalance().compareTo(BigDecimal.ZERO) > 0,
        "uncovered debt stays on the client — got " + ta.getBorrowedBalance());
    assertTrue(ta.isDebtLocked());
  }

  @Test
  void doesNotWriteOffDebt_whenPricesUnavailableAndPositionsRemain() {
    // Both positions stay open because live prices never arrive (0 / missing).
    // Before the fix this still wrote off the debt because recovered stayed false.
    Position posA = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    Position posB = position("ETHUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("50"), 100);
    setUp(ta, List.of(posA, posB));
    // no livePrices entries → getLivePrice returns 0.0 → continue

    service.liquidateAccount(1L);

    assertEquals(2, livePositions.size(), "positions must stay open when prices are unavailable");
    assertEquals(0, ta.getBorrowedBalance().compareTo(new BigDecimal("50")),
        "debt must NOT be forgiven while positions remain due to missing prices — got " + ta.getBorrowedBalance());
  }

  @Test
  void liveBookPath_closeStillWaiting_stopsWithoutWritingOffDebt() {
    Position posA = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    Position posB = position("ETHUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("80"), 100);
    setUp(ta, List.of(posA, posB));
    livePrices.put("BTCUSD", 10.0);
    livePrices.put("ETHUSD", 10.0);

    NettingService netting = mock(NettingService.class);
    when(netting.offerClose(anyLong(), anyString())).thenReturn(
        new NettingService.Result(1L, "PENDING_NET", BigDecimal.ONE, BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, null, null, null, 0));
    ReflectionTestUtils.setField(service, "nettingService", netting);

    service.liquidateAccount(1L);

    verify(netting, times(1)).offerClose(anyLong(), eq("LIQUIDATION"));
    assertEquals(2, livePositions.size(), "nothing may close directly while the book is running");
    assertEquals(0, ta.getBorrowedBalance().compareTo(new BigDecimal("80")),
        "debt stays while a close is still waiting — got " + ta.getBorrowedBalance());
  }

  @Test
  void liveBookPath_filledCloses_continueUntilNothingLeft_thenWriteOff() {
    Position posA = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    Position posB = position("ETHUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("80"), 100);
    setUp(ta, List.of(posA, posB));
    livePrices.put("BTCUSD", 10.0);
    livePrices.put("ETHUSD", 20.0);

    NettingService netting = mock(NettingService.class);
    when(netting.offerClose(anyLong(), anyString())).thenAnswer(inv -> {
      Long id = inv.getArgument(0);
      livePositions.removeIf(p -> p.getId().equals(id));
      return new NettingService.Result(1L, "FILLED", BigDecimal.ONE, BigDecimal.ONE,
          BigDecimal.ONE, BigDecimal.ZERO, null, "INTERNAL", null, 1);
    });
    ReflectionTestUtils.setField(service, "nettingService", netting);

    service.liquidateAccount(1L);

    verify(netting, times(2)).offerClose(anyLong(), eq("LIQUIDATION"));
    assertTrue(livePositions.isEmpty());
    assertEquals(0, ta.getBorrowedBalance().compareTo(new BigDecimal("80")),
        "the close mock does not settle cash, so the debt remains and is locked");
    assertTrue(ta.isDebtLocked());
  }

  @Test
  void doesNotWriteOffDebt_whenOnePositionClosedButAnotherHasNoPrice() {
    Position posA = position("BTCUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    Position posB = position("ETHUSD", "LONG", BigDecimal.ONE, new BigDecimal("100"));
    TradingAccount ta = account(BigDecimal.ZERO, new BigDecimal("80"), 100);
    setUp(ta, List.of(posA, posB));

    livePrices.put("BTCUSD", 10.0); // closable at a loss
    // ETHUSD has no price → skipped, remains open

    service.liquidateAccount(1L);

    assertFalse(livePositions.contains(posA), "priced position should have been closed");
    assertTrue(livePositions.contains(posB), "unpriced position must remain");
    assertTrue(ta.getBorrowedBalance().compareTo(BigDecimal.ZERO) > 0,
        "debt must remain while any position is still open — got " + ta.getBorrowedBalance());
  }
}
