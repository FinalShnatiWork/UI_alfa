package com.brokerui.broker;

import com.brokerui.broker.funding.CreditMath;
import com.brokerui.broker.funding.CreditTreasury;
import com.brokerui.broker.netting.NettingService;
import com.brokerui.market.MarketPriceService;
import com.brokerui.user.AppUser;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Implements a Bybit-style margin credit line: when a trade needs more cash than
 * the account currently holds, the shortfall is automatically borrowed against a
 * fixed per-account credit limit. Borrowed funds accrue daily interest and, if the
 * account's equity falls too close to the outstanding debt, open positions are
 * force-liquidated to protect the broker from bad debt.
 */
@Service
public class MarginLoanService {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MarginLoanService.class);

  /** Fixed credit line available to every demo account, regardless of equity. */
  public static final BigDecimal CREDIT_LIMIT = new BigDecimal("10000");

  /** Daily interest rate charged on the outstanding borrowed balance. */
  /** 6% a year, the client price. The stored column is the daily slice of that. */
  public static final BigDecimal ANNUAL_INTEREST_RATE = new BigDecimal("0.06");
  public static final BigDecimal DAILY_INTEREST_RATE =
      ANNUAL_INTEREST_RATE.divide(new BigDecimal("365"), 8, RoundingMode.HALF_UP);

  /** Below this margin level (equity / debt) a warning ("margin call") is shown. */
  public static final BigDecimal MARGIN_CALL_LEVEL = new BigDecimal("1.10"); // 110%

  /** Below this margin level positions are force-liquidated. */
  public static final BigDecimal LIQUIDATION_LEVEL = new BigDecimal("1.05"); // 105%

  /**
   * A new loan has to leave coverage at least here. That is the client's own money
   * covering the commission and about 30% of the new margin, the same shape as the
   * $3,000 / $7,000 example.
   */
  public static final BigDecimal MIN_OPENING_COVERAGE = new BigDecimal("1.40");

  /**
   * Stop-out for an account without debt: positions are closed, worst first, once the client's
   * own money left in the account is down to this share of the locked margin. The leftover pays
   * the closing spread and commission, so a normal fall ends near zero instead of in a loan.
   */
  public static final BigDecimal STOP_OUT_LEVEL = new BigDecimal("0.20"); // 20% of margin

  private final TradingAccountRepository accountRepo;
  private final PositionRepository positionRepo;
  private final BrokerOrderRepository orderRepo;
  private final MarginLoanLedgerRepository ledgerRepo;
  private final NotificationRepository notificationRepo;
  private final CommissionLedger commissionLedger;
  private final MarketPriceService priceService;
  private final AuditLogService auditLogService;

  @Autowired @Lazy
  private MarginLoanService self;

  /** Present in the running app. Unit tests construct the service directly and leave this empty. */
  @Autowired(required = false) @Lazy
  private NettingService nettingService;

  /** With several backend copies only the leader runs the schedulers. Empty in unit tests. */
  @Autowired(required = false)
  private com.brokerui.SchedulerLeader schedulerLeader;

  /** Empty in unit tests that construct the service directly. The running app always has one. */
  @Autowired(required = false)
  private CreditTreasury treasury;

  public MarginLoanService(
      TradingAccountRepository accountRepo,
      PositionRepository positionRepo,
      BrokerOrderRepository orderRepo,
      MarginLoanLedgerRepository ledgerRepo,
      NotificationRepository notificationRepo,
      CommissionLedger commissionLedger,
      MarketPriceService priceService,
      AuditLogService auditLogService) {
    this.accountRepo = accountRepo;
    this.positionRepo = positionRepo;
    this.orderRepo = orderRepo;
    this.ledgerRepo = ledgerRepo;
    this.notificationRepo = notificationRepo;
    this.commissionLedger = commissionLedger;
    this.priceService = priceService;
    this.auditLogService = auditLogService;
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Borrow / repay
  // ───────────────────────────────────────────────────────────────────────────

  /**
   * Attempts to cover the given required amount for a NEW trade/reservation.
   * Uses available cash first; if insufficient, borrows the shortfall from the
   * credit line, capped by {@link #CREDIT_LIMIT}. This is the only place where the
   * credit limit is enforced — it only gates voluntarily opening new exposure.
   *
   * @param ta       trading account (already locked by caller via findByIdForUpdate)
   * @param required total cash amount needed for the trade
   * @param user     acting user, for audit logging
   * @param request  current HTTP request, for audit logging (may be null)
   * @return true if the amount was covered (balance debited and/or borrowed), false if it
   *         would exceed the credit limit and the trade must be rejected
   */
  /**
   * True when borrowing {@code required} would leave collateral below {@link #MIN_OPENING_COVERAGE}
   * of the debt. {@code margin} is the part of {@code required} that stays locked in the position.
   */
  public boolean loanIsTooThin(TradingAccount ta, BigDecimal margin, BigDecimal required) {
    return loanIsTooThin(ta.getBalance(), ta.getBorrowedBalance(), openingCollateral(ta), margin, required);
  }

  static boolean loanIsTooThin(BigDecimal balance, BigDecimal debt, BigDecimal collateral,
      BigDecimal margin, BigDecimal required) {
    BigDecimal cash = balance == null ? BigDecimal.ZERO : balance;
    BigDecimal need = required == null ? BigDecimal.ZERO : required;
    if (need.compareTo(cash) <= 0) return false;
    BigDecimal debtAfter = (debt == null ? BigDecimal.ZERO : debt).add(need.subtract(cash));
    if (debtAfter.signum() <= 0) return false;
    BigDecimal cover = (collateral == null ? BigDecimal.ZERO : collateral).subtract(cash)
        .add(margin == null ? BigDecimal.ZERO : margin);
    return cover.compareTo(debtAfter.multiply(MIN_OPENING_COVERAGE)) < 0;
  }

  public boolean tryCoverShortfall(TradingAccount ta, BigDecimal required, AppUser user, HttpServletRequest request) {
    if (required.compareTo(BigDecimal.ZERO) <= 0) return true;

    if (ta.getBalance().compareTo(required) >= 0) {
      ta.setBalance(ta.getBalance().subtract(required));
      return true;
    }

    BigDecimal shortfall = required.subtract(ta.getBalance());
    BigDecimal currentDebt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
    if (currentDebt.add(shortfall).compareTo(ta.getCreditLimit()) > 0) {
      return false; // would exceed the account's credit line — reject the trade
    }
    CreditMath.Split funded = fund(ta, shortfall, true);
    if (funded.rejected()) return false;

    ta.setBalance(BigDecimal.ZERO);
    ta.setBorrowedBalance(currentDebt.add(shortfall));
    if (ta.getLastInterestAt() == null) {
      ta.setLastInterestAt(Instant.now()); // interest clock starts from first borrow
    }
    writeLedger(ta, "BORROW", shortfall, "Auto-borrow to cover trade shortfall", funded.pool(), funded.external());
    if (user != null) {
      auditLogService.log(user, "MARGIN_BORROW",
          "Borrowed " + shortfall + " " + ta.getCurrency() + " (debt now " + ta.getBorrowedBalance() + ")", request);
    }
    return true;
  }

  /**
   * Interest charged on the debt that is open now. A closed episode drops back to zero.
   * The lifetime total stays on the account and in the credit ledger.
   */
  public BigDecimal interestOnOpenDebt(TradingAccount ta) {
    BigDecimal debt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
    if (debt.signum() <= 0 || ta.getId() == null) return BigDecimal.ZERO;
    List<MarginLoanLedger> oldestFirst = new ArrayList<>(
        ledgerRepo.findByTradingAccountIdOrderByCreatedAtDesc(ta.getId()));
    java.util.Collections.reverse(oldestFirst);
    return interestSinceDebtOpened(oldestFirst);
  }

  /** Oldest entry first. Interest counts only after the debt last returned to zero. */
  static BigDecimal interestSinceDebtOpened(List<MarginLoanLedger> oldestFirst) {
    BigDecimal accrued = BigDecimal.ZERO;
    if (oldestFirst == null) return accrued;
    for (MarginLoanLedger entry : oldestFirst) {
      if (entry == null) continue;
      if ("INTEREST".equals(entry.getEntryType()) && entry.getAmount() != null) {
        accrued = accrued.add(entry.getAmount());
      }
      if (entry.getBorrowedAfter() != null && entry.getBorrowedAfter().signum() == 0) {
        accrued = BigDecimal.ZERO;
      }
    }
    return accrued;
  }

  /**
   * Applies the proceeds of a settlement (position close, order cancel refund, etc.) to
   * the account. A positive amount first repays outstanding debt, with any remainder
   * credited to cash. A negative amount (a net loss) is deducted from cash first and,
   * if cash is insufficient, added to the debt. The part that still fits in the idle-cash
   * pot is taken from there, because that money costs the house nothing. Only what the pot
   * cannot cover is an outside loan.
   *
   * @param ta     trading account (already locked by caller)
   * @param amount signed settlement amount (margin returned + realized P/L)
   */
  public void repaySettlementOrBorrow(TradingAccount ta, BigDecimal amount) {
    repaySettlementOrBorrow(ta, amount, "Auto-repay from trade settlement");
  }

  /**
   * Same as {@link #repaySettlementOrBorrow(TradingAccount, BigDecimal)}.
   * {@code repayNote} is stored on the credit ledger when part of a positive amount
   * pays the debt down.
   */
  public void repaySettlementOrBorrow(TradingAccount ta, BigDecimal amount, String repayNote) {
    if (amount == null || amount.compareTo(BigDecimal.ZERO) == 0) return;

    if (amount.compareTo(BigDecimal.ZERO) > 0) {
      BigDecimal debt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
      if (debt.compareTo(BigDecimal.ZERO) > 0) {
        BigDecimal repay = amount.min(debt);
        ta.setBorrowedBalance(debt.subtract(repay));
        CreditMath.Repay cut = treasury == null
            ? new CreditMath.Repay(BigDecimal.ZERO, BigDecimal.ZERO)
            : treasury.applyRepay(ta, repay);
        stopInterestClockIfRepaid(ta);
        BigDecimal remainder = amount.subtract(repay);
        ta.setBalance(ta.getBalance().add(remainder));
        if (repay.compareTo(BigDecimal.ZERO) > 0) {
          String note = repayNote == null || repayNote.isBlank()
              ? "Auto-repay from trade settlement"
              : repayNote;
          writeLedger(ta, "REPAY", repay, note, cut.pool(), cut.external());
        }
      } else {
        ta.setBalance(ta.getBalance().add(amount));
      }
      return;
    }

    BigDecimal loss = amount.abs();
    if (ta.getBalance().compareTo(loss) >= 0) {
      ta.setBalance(ta.getBalance().subtract(loss));
      return;
    }
    BigDecimal extra = loss.subtract(ta.getBalance());
    ta.setBalance(BigDecimal.ZERO);
    BigDecimal debt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
    BigDecimal limit = ta.getCreditLimit() == null ? CREDIT_LIMIT : ta.getCreditLimit();
    BigDecimal room = limit.subtract(debt);
    if (room.signum() < 0) room = BigDecimal.ZERO;
    BigDecimal poolEligible = extra.min(room);
    BigDecimal forcedExternal = extra.subtract(poolEligible);
    CreditMath.Split funded = poolEligible.signum() > 0 ? fund(ta, poolEligible, false) : CreditMath.Split.none();
    if (forcedExternal.signum() > 0) {
      ta.setFundedFromExternal(CreditMath.nz(ta.getFundedFromExternal()).add(forcedExternal));
      funded = new CreditMath.Split(funded.pool(), funded.external().add(forcedExternal), false);
    }
    ta.setBorrowedBalance(debt.add(extra));
    if (ta.getLastInterestAt() == null) {
      ta.setLastInterestAt(Instant.now()); // interest clock starts from first debt
    }
    writeLedger(ta, "BORROW", extra, "Loss exceeded cash balance — added to credit line debt",
        funded.pool(), funded.external());
  }

  /** Voluntary draws can be refused when the external quote is missing. A loss that already happened cannot. */
  private CreditMath.Split fund(TradingAccount ta, BigDecimal amount, boolean voluntary) {
    if (treasury == null) return CreditMath.Split.none();
    return treasury.reserve(ta, amount, voluntary);
  }

  /** The rate a client is charged today: external quote plus the house markup, as a daily slice. */
  public BigDecimal quotedDailyRate(TradingAccount ta) {
    if (treasury != null) {
      BigDecimal house = treasury.clientDailyRate();
      if (house != null) return house;
    }
    if (ta != null && ta.getDailyInterestRate() != null
        && ta.getDailyInterestRate().compareTo(new BigDecimal("0.001")) <= 0) {
      return ta.getDailyInterestRate();
    }
    return DAILY_INTEREST_RATE;
  }

  /** Idle cash changed (a withdrawal was paid). Pull pool funding back inside the cap. */
  public void rebalancePool() {
    if (treasury != null) treasury.rebalance();
  }

  /**
   * A new debt must wait a full day before its first interest charge, so a repaid
   * debt must not leave the old timestamp behind.
   */
  static void stopInterestClockIfRepaid(TradingAccount ta) {
    if (ta.getBorrowedBalance() == null || ta.getBorrowedBalance().signum() <= 0) {
      ta.setLastInterestAt(null);
      ta.setDebtLocked(false);
      ta.setFundedFromPool(BigDecimal.ZERO);
      ta.setFundedFromExternal(BigDecimal.ZERO);
    }
  }

  /**
   * Not wrapped in try/catch on purpose: the debt and its ledger row must change together,
   * so a failed insert rolls back the whole operation.
   */
  private void writeLedger(TradingAccount ta, String type, BigDecimal amount, String note) {
    writeLedger(ta, type, amount, note, BigDecimal.ZERO, BigDecimal.ZERO);
  }

  private void writeLedger(TradingAccount ta, String type, BigDecimal amount, String note,
      BigDecimal poolAmount, BigDecimal externalAmount) {
    MarginLoanLedger entry = new MarginLoanLedger();
    entry.setTradingAccount(ta);
    entry.setEntryType(type);
    entry.setAmount(amount);
    entry.setBorrowedAfter(ta.getBorrowedBalance());
    entry.setBalanceAfter(ta.getBalance());
    entry.setPoolAmount(poolAmount == null ? BigDecimal.ZERO : poolAmount);
    entry.setExternalAmount(externalAmount == null ? BigDecimal.ZERO : externalAmount);
    entry.setNote(note);
    ledgerRepo.save(entry);
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Margin level
  // ───────────────────────────────────────────────────────────────────────────

  /**
   * Computes the account's margin level as a ratio of live equity to outstanding debt.
   * Returns {@code null} when the account has no debt (risk-free / not applicable).
   *
   * @param ta trading account
   * @return margin level ratio (1.0 = 100%), or null if there is no borrowed balance
   */
  public BigDecimal computeMarginLevel(TradingAccount ta) {
    BigDecimal debt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
    if (debt.compareTo(BigDecimal.ZERO) <= 0) return null;
    return collateral(ta).divide(debt, 4, RoundingMode.HALF_UP);
  }

  /**
   * Returns what the margin level would become if {@code cashAmount} were withdrawn from
   * the account right now (equity drops by exactly that much, debt is unchanged). Used to
   * block withdrawals that would immediately put an indebted account into margin call.
   * Returns null if the account has no outstanding debt (withdrawal is unrestricted).
   */
  public BigDecimal simulateMarginLevelAfterWithdrawal(TradingAccount ta, BigDecimal cashAmount) {
    BigDecimal debt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
    if (debt.compareTo(BigDecimal.ZERO) <= 0) return null;
    BigDecimal equityAfter = collateral(ta).subtract(cashAmount == null ? BigDecimal.ZERO : cashAmount);
    return equityAfter.divide(debt, 4, RoundingMode.HALF_UP);
  }

  /** True when an account without debt has burned its own money down to the stop-out level. */
  public boolean stopOutDue(TradingAccount ta) {
    List<Position> positions = openPositions(ta);
    if (positions == null || positions.isEmpty()) return false;
    BigDecimal closingFees = BigDecimal.ZERO;
    for (Position p : positions) {
      closingFees = closingFees.add(TradingFees.calculateCommission(p.getSymbolCode(), p.getQuantity(), markPrice(p)));
    }
    return ownMoneyIsGone(AccountEquity.collateral(ta, positions, priceService),
        AccountEquity.marginUsed(ta, positions, priceService), closingFees);
  }

  /**
   * Crypto pays 0.15% of notional to close, which at 1:100 is 15% of its margin, so the
   * closing commission is kept on top of the share of margin.
   */
  static boolean ownMoneyIsGone(BigDecimal collateral, BigDecimal marginUsed, BigDecimal closingFees) {
    BigDecimal left = collateral == null ? BigDecimal.ZERO : collateral;
    BigDecimal margin = marginUsed == null ? BigDecimal.ZERO : marginUsed;
    BigDecimal fees = closingFees == null ? BigDecimal.ZERO : closingFees;
    return left.compareTo(margin.multiply(STOP_OUT_LEVEL).add(fees)) <= 0;
  }

  private BigDecimal markPrice(Position p) {
    try {
      double live = priceService.getLivePrice(p.getSymbolCode());
      if (live > 0) return BigDecimal.valueOf(live);
    } catch (Exception e) {
      log.debug("No live quote for {}: {}", p.getSymbolCode(), e.getMessage());
    }
    return p.getAvgPrice();
  }

  private List<Position> openPositions(TradingAccount ta) {
    return positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(ta.getId());
  }

  /** Margin-level basis: see {@link AccountEquity#collateral}. Open profit counts here. */
  private BigDecimal collateral(TradingAccount ta) {
    return AccountEquity.collateral(ta, openPositions(ta), priceService);
  }

  /** Basis for a new loan. Open profit is left out; an open loss still reduces the cover. */
  private BigDecimal openingCollateral(TradingAccount ta) {
    return AccountEquity.collateralForNewLoan(ta, openPositions(ta), priceService);
  }

  private BigDecimal floatingPnl(Position p) {
    return AccountEquity.floatingPnl(p, priceService);
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Scheduled jobs
  // ───────────────────────────────────────────────────────────────────────────

  private static final long ONE_DAY_MS = 24L * 60 * 60 * 1000;

  /**
   * Checks, roughly once an hour, whether any indebted account is due for its daily
   * interest charge (i.e. at least 24h have passed since {@code lastInterestAt}). This
   * per-account time gate means restarting the server does not re-trigger interest —
   * unlike a naive fixed-delay-from-startup scheduler would.
   */
  @Scheduled(fixedDelay = 60L * 60 * 1000, initialDelay = 30_000)
  public void accrueDueInterestTick() {
    if (schedulerLeader != null && !schedulerLeader.isLeader()) return;
    try {
      self.accrueDueInterest();
    } catch (Exception e) {
      log.error("[MarginLoan] Interest accrual failed: {}", e.getMessage());
    }
  }

  @Transactional
  public void accrueDueInterest() {
    Instant now = Instant.now();
    List<TradingAccount> debtors = accountRepo.findByBorrowedBalanceGreaterThan(BigDecimal.ZERO);
    for (TradingAccount ref : debtors) {
      if (ref.getLastInterestAt() != null
          && now.toEpochMilli() - ref.getLastInterestAt().toEpochMilli() < ONE_DAY_MS) {
        continue; // not due yet
      }
      chargeInterest(ref.getId());
    }
  }

  /**
   * Forcibly charges one day's interest on every indebted account right now, regardless
   * of when it was last charged. Used by the admin "run interest now" testing endpoint.
   */
  @Transactional
  public void accrueDailyInterest() {
    List<TradingAccount> debtors = accountRepo.findByBorrowedBalanceGreaterThan(BigDecimal.ZERO);
    for (TradingAccount ref : debtors) {
      chargeInterest(ref.getId());
    }
  }

  private void chargeInterest(Long accountId) {
    TradingAccount ta = accountRepo.findByIdForUpdate(accountId).orElse(null);
    if (ta == null) return;
    BigDecimal debt = ta.getBorrowedBalance();
    if (debt == null || debt.compareTo(BigDecimal.ZERO) <= 0) return;

    BigDecimal rate = quotedDailyRate(ta);
    ta.setDailyInterestRate(rate);
    BigDecimal interest = debt.multiply(rate).setScale(8, RoundingMode.HALF_UP);
    ta.setBorrowedBalance(debt.add(interest));
    ta.setInterestAccruedTotal(
        (ta.getInterestAccruedTotal() == null ? BigDecimal.ZERO : ta.getInterestAccruedTotal()).add(interest));
    ta.setLastInterestAt(Instant.now());
    accountRepo.save(ta);
    String rateDisplay = rate.multiply(new BigDecimal("36500")).setScale(2, RoundingMode.HALF_UP).toPlainString();
    writeLedger(ta, "INTEREST", interest, "Daily interest charge (" + rateDisplay + "%/year)");
  }

  /**
   * Monitors margin level for every indebted account and force-liquidates positions
   * when equity drops too close to the outstanding debt. Accounts without debt are
   * stopped out at {@link #STOP_OUT_LEVEL}.
   */
  @Scheduled(fixedDelay = 10_000)
  public void checkLiquidationsTick() {
    if (schedulerLeader != null && !schedulerLeader.isLeader()) return;
    try {
      self.checkLiquidations();
    } catch (Exception e) {
      log.error("[MarginLoan] Liquidation check failed: {}", e.getMessage());
    }
  }

  public void checkLiquidations() {
    List<TradingAccount> debtors = accountRepo.findByBorrowedBalanceGreaterThan(BigDecimal.ZERO);
    for (TradingAccount ref : debtors) {
      if (ref.isDebtLocked()) continue;
      BigDecimal level = computeMarginLevel(ref);
      if (level == null || level.compareTo(LIQUIDATION_LEVEL) >= 0) continue;
      try {
        liquidateAccount(ref.getId());
      } catch (Exception e) {
        log.error("[MarginLoan] Failed to liquidate account #{}: {}", ref.getId(), e.getMessage());
      }
    }
    for (Long accountId : positionRepo.findAccountIdsWithPositions()) {
      TradingAccount ref = accountRepo.findById(accountId).orElse(null);
      if (ref == null || ref.isDebtLocked()) continue;
      if (ref.getBorrowedBalance() != null && ref.getBorrowedBalance().signum() > 0) continue;
      if (!stopOutDue(ref)) continue;
      try {
        liquidateAccount(accountId);
      } catch (Exception e) {
        log.error("[MarginLoan] Failed to stop out account #{}: {}", accountId, e.getMessage());
      }
    }
  }

  /**
   * Force-closes the worst position, one at a time, until the margin level recovers or nothing
   * closable is left, then writes off debt only if no position remains. Each step commits on its
   * own, so a close still waiting on the internal book stops the loop instead of being overrun.
   *
   * @param accountId the trading account to liquidate
   */
  public void liquidateAccount(Long accountId) {
    MarginLoanService tx = self != null ? self : this;
    while (true) {
      Long posId = tx.nextLiquidationPosition(accountId);
      if (posId == null || posId < 0) break;
      boolean closed;
      if (nettingService != null) {
        NettingService.Result result = nettingService.offerClose(posId, "LIQUIDATION");
        closed = result != null && "FILLED".equals(result.status());
      } else {
        closed = tx.closeAtMarketForLiquidation(accountId, posId);
      }
      if (!closed) break;
    }
    tx.finishLiquidation(accountId);
  }

  /**
   * The worst open position that should be force-closed now.
   * Returns null when nothing should close, and -1 when a close is already waiting
   * on the book (do not start another until that one finishes).
   */
  @Transactional
  public Long nextLiquidationPosition(Long accountId) {
    TradingAccount ta = accountRepo.findByIdForUpdate(accountId).orElse(null);
    if (ta == null) return null;
    boolean inDebt = ta.getBorrowedBalance() != null && ta.getBorrowedBalance().signum() > 0;
    if (inDebt) {
      BigDecimal lockedLevel = computeMarginLevel(ta);
      if (lockedLevel == null || lockedLevel.compareTo(LIQUIDATION_LEVEL) >= 0) return null;
    } else if (!stopOutDue(ta)) {
      return null;
    }

    List<Position> positions = new ArrayList<>(positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(ta.getId()));
    positions.sort(Comparator.comparing(this::floatingPnl));
    for (Position snapshot : positions) {
      if (inDebt) {
        BigDecimal level = computeMarginLevel(ta);
        if (level != null && level.compareTo(MARGIN_CALL_LEVEL) >= 0) return null;
      }
      if (snapshot.getId() == null) continue;
      List<BrokerOrder> waiting = orderRepo.findByClosesPositionIdAndStatusIn(
          snapshot.getId(), NettingService.OPEN_STATUSES);
      if (!waiting.isEmpty()) return -1L;
      double live;
      try {
        live = priceService.getLivePrice(snapshot.getSymbolCode());
      } catch (Exception e) {
        continue;
      }
      if (live <= 0) continue;
      return snapshot.getId();
    }
    return null;
  }

  /**
   * A debt that is still there after every position is gone stays a debt.
   * Trading and withdrawal are blocked until a deposit clears it. Interest keeps running.
   */
  @Transactional
  public void finishLiquidation(Long accountId) {
    TradingAccount ta = accountRepo.findByIdForUpdate(accountId).orElse(null);
    if (ta == null) return;
    BigDecimal remainingDebt = ta.getBorrowedBalance() == null ? BigDecimal.ZERO : ta.getBorrowedBalance();
    List<Position> stillOpen = positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(ta.getId());
    boolean positionsRemain = stillOpen != null && !stillOpen.isEmpty();
    if (remainingDebt.signum() <= 0 || positionsRemain) return;
    if (ta.isDebtLocked()) return;
    ta.setDebtLocked(true);
    accountRepo.save(ta);
    writeLedger(ta, "LIQUIDATION", BigDecimal.ZERO, "Liquidation complete — residual debt remains");
    auditLogService.log(ta.getUser(), "LIQUIDATION",
        "residual debt remains; trading and withdrawal blocked until repaid", null);
  }

  /**
   * Closes one position at the live price for a liquidation when the internal book is not
   * running. Same lock order as every other close: account first, then position.
   *
   * @return false when the position is gone or has no live quote
   */
  @Transactional
  public boolean closeAtMarketForLiquidation(Long accountId, Long posId) {
    TradingAccount ta = accountRepo.findByIdForUpdate(accountId).orElse(null);
    if (ta == null) return false;
    Position pos = positionRepo.findByIdForUpdate(posId).orElse(null);
    if (pos == null) return false;

    double live;
    try {
      live = priceService.getLivePrice(pos.getSymbolCode());
    } catch (Exception e) {
      return false;
    }
    if (live <= 0) return false;

    PositionCloseMath.Snapshot close = PositionCloseMath.compute(pos, ta, BigDecimal.valueOf(live), priceService::marketPrice);

    BrokerOrder order = new BrokerOrder();
    order.setTradingAccount(ta);
    order.setSymbolCode(pos.getSymbolCode());
    order.setSide(close.closeSide());
    order.setOrderType("MARKET");
    order.setStatus("FILLED");
    order.setQuantity(close.quantity());
    order.setFilledAt(Instant.now());
    order.setEntryPrice(close.closePrice());
    order.setOpenPrice(close.avgPrice());
    order.setOpenedAt(pos.getOpenedAt());
    order.setRealizedPnl(close.netPnl());
    commissionLedger.record(ta, order, close.closeCommission());
    orderRepo.save(order);

    positionRepo.delete(pos);
    repaySettlementOrBorrow(ta, close.settlement());
    accountRepo.save(ta);

    try {
      Notification notif = new Notification();
      notif.setUser(ta.getUser());
      notif.setNotifType("LIQUIDATION");
      notif.setTitle("notification.liquidation.title");
      notif.setBody(String.format(java.util.Locale.US,
          "{\"symbol\":\"%s\",\"qty\":\"%.4f\",\"price\":\"%.4f\",\"pnl\":\"%.2f\"}",
          pos.getSymbolCode(), close.quantity().doubleValue(), close.closePrice().doubleValue(),
          close.netPnl().doubleValue()));
      notificationRepo.save(notif);
    } catch (Exception e) {
      log.warn("[MarginLoan] Failed to push liquidation notification: {}", e.getMessage());
    }
    auditLogService.log(ta.getUser(), "LIQUIDATION",
        pos.getSymbolCode() + " force-closed due to margin call", null);
    return true;
  }

}
