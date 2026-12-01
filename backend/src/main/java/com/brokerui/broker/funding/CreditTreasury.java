package com.brokerui.broker.funding;

import com.brokerui.SchedulerLeader;
import com.brokerui.broker.AccountEquity;
import com.brokerui.broker.AccountTransaction;
import com.brokerui.broker.AccountTransactionRepository;
import com.brokerui.broker.PositionRepository;
import com.brokerui.broker.TradingAccount;
import com.brokerui.broker.TradingAccountRepository;
import com.brokerui.market.MarketPriceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The house view of client idle cash and the external dollar quote.
 * Drawing the pool does not change anyone's balance. Clients keep the cash they deposited.
 */
@Service
public class CreditTreasury {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CreditTreasury.class);
  private static final long ONE_DAY_MS = Duration.ofDays(1).toMillis();

  private final TradingAccountRepository accountRepo;
  private final PositionRepository positionRepo;
  private final AccountTransactionRepository txRepo;
  private final MarketPriceService priceService;
  private final FundingPolicyRepository policyRepo;
  private final FundingTierRepository tierRepo;
  private final FundingRateObservationRepository observationRepo;
  private final FundingBookRepository bookRepo;
  private final IbkrBenchmarkClient quotes;

  @Autowired(required = false)
  private SchedulerLeader schedulerLeader;

  @Autowired
  public CreditTreasury(
      TradingAccountRepository accountRepo,
      PositionRepository positionRepo,
      AccountTransactionRepository txRepo,
      MarketPriceService priceService,
      FundingPolicyRepository policyRepo,
      FundingTierRepository tierRepo,
      FundingRateObservationRepository observationRepo,
      FundingBookRepository bookRepo,
      ObjectMapper mapper) {
    this(accountRepo, positionRepo, txRepo, priceService, policyRepo, tierRepo, observationRepo, bookRepo,
        new IbkrBenchmarkClient(mapper));
  }

  /** Tests pass a client that never touches the network. */
  CreditTreasury(
      TradingAccountRepository accountRepo,
      PositionRepository positionRepo,
      AccountTransactionRepository txRepo,
      MarketPriceService priceService,
      FundingPolicyRepository policyRepo,
      FundingTierRepository tierRepo,
      FundingRateObservationRepository observationRepo,
      FundingBookRepository bookRepo,
      IbkrBenchmarkClient quotes) {
    this.accountRepo = accountRepo;
    this.positionRepo = positionRepo;
    this.txRepo = txRepo;
    this.priceService = priceService;
    this.policyRepo = policyRepo;
    this.tierRepo = tierRepo;
    this.observationRepo = observationRepo;
    this.bookRepo = bookRepo;
    this.quotes = quotes;
  }

  public record TreasuryView(
      int clients,
      BigDecimal averageDeposit,
      BigDecimal averageUsed,
      BigDecimal averageIdle,
      BigDecimal totalIdle,
      BigDecimal idleShareOfDeposit,
      BigDecimal lendShare,
      BigDecimal lendable,
      BigDecimal poolDrawn,
      BigDecimal poolHeadroom,
      BigDecimal externalDrawn,
      BigDecimal benchmark,
      String benchmarkDate,
      BigDecimal externalAnnual,
      BigDecimal markup,
      BigDecimal clientAnnual,
      boolean quotePresent,
      boolean quoteStale,
      Instant quoteFetchedAt,
      BigDecimal interestExpense,
      String benchmarkUrl,
      String ratesUrl) {}

  private record Books(BigDecimal idle, BigDecimal used, BigDecimal deposit, int clients,
      BigDecimal poolDrawn, BigDecimal externalDrawn) {}

  @Scheduled(fixedDelay = 6L * 60 * 60 * 1000, initialDelay = 45_000)
  public void refreshQuoteTick() {
    if (schedulerLeader != null && !schedulerLeader.isLeader()) return;
    refreshQuote();
  }

  @Scheduled(fixedDelay = 60L * 60 * 1000, initialDelay = 60_000)
  public void accrueExpenseTick() {
    if (schedulerLeader != null && !schedulerLeader.isLeader()) return;
    try {
      accrueExternalExpense();
    } catch (Exception e) {
      log.warn("[Treasury] External funding expense skipped: {}", e.getMessage());
    }
  }

  /** Appends a new observation when the public file answers. A failure keeps the previous row. */
  @Transactional
  public boolean refreshQuote() {
    IbkrBenchmarkParser.Benchmark fresh = quotes.fetch().orElse(null);
    if (fresh == null) {
      log.warn("[Treasury] IBKR benchmark file did not answer; keeping the last observation");
      return false;
    }
    FundingRateObservation row = new FundingRateObservation();
    row.setCurrency("USD");
    row.setBenchmark(fresh.ratio());
    row.setBenchmarkDate(fresh.updated() == null ? "" : fresh.updated());
    row.setFetchedAt(Instant.now());
    row.setSourceUrl(IbkrBenchmarkParser.BENCHMARK_URL);
    row.setRawPayload("USD " + fresh.ratio().toPlainString() + " @ " + fresh.updated());
    observationRepo.save(row);
    return true;
  }

  @Transactional(readOnly = true)
  public TreasuryView view() {
    FundingPolicy policy = policy();
    Books books = measure(null);
    FundingRateObservation quote = latestQuote();
    BigDecimal benchmark = quote == null ? null : quote.getBenchmark();
    List<CreditMath.Tier> tiers = tiers();
    // What the house would pay IBKR on the book it already has (tiers get cheaper above $100k).
    BigDecimal externalAnnual = CreditMath.blendedAnnual(books.externalDrawn, tiers, benchmark);
    // The price we quote clients is the published first tier, plus our markup.
    // One account's large debt must not make everyone else's rate jump to another tier.
    BigDecimal headline = CreditMath.marginalAnnual(BigDecimal.ZERO, tiers, benchmark);
    BigDecimal markup = effectiveMarkup(policy, headline);
    BigDecimal clientAnnual = headline == null ? null : headline.add(markup);
    BigDecimal lendable = CreditMath.lendable(books.idle, policy.getIdleLendShare());
    BigDecimal headroom = lendable.subtract(books.poolDrawn);
    if (headroom.signum() < 0) headroom = BigDecimal.ZERO;
    BigDecimal deposits = books.deposit;
    BigDecimal idleShare = deposits.signum() > 0
        ? books.idle.divide(deposits, 8, RoundingMode.HALF_UP)
        : BigDecimal.ZERO;
    int n = books.clients;
    FundingBook book = bookRepo.findById(1).orElse(null);
    return new TreasuryView(
        n,
        average(books.deposit, n),
        average(books.used, n),
        average(books.idle, n),
        books.idle,
        idleShare,
        CreditMath.share(policy.getIdleLendShare()),
        lendable,
        books.poolDrawn,
        headroom,
        books.externalDrawn,
        benchmark,
        quote == null ? null : quote.getBenchmarkDate(),
        externalAnnual,
        markup,
        clientAnnual,
        quote != null,
        stale(quote, policy),
        quote == null ? null : quote.getFetchedAt(),
        book == null || book.getInterestExpenseTotal() == null ? BigDecimal.ZERO : book.getInterestExpenseTotal(),
        IbkrBenchmarkParser.BENCHMARK_URL,
        IbkrBenchmarkParser.RATES_URL);
  }

  /** Daily slice of the client price, or null when no benchmark has ever been stored. */
  @Transactional(readOnly = true)
  public BigDecimal clientDailyRate() {
    FundingPolicy policy = policy();
    BigDecimal headline = CreditMath.marginalAnnual(BigDecimal.ZERO, tiers(), benchmarkRatio());
    if (headline == null) return null;
    return CreditMath.dailySlice(headline.add(effectiveMarkup(policy, headline)), policy.getClientDayCount());
  }

  /**
   * Books a new draw. Does not touch the borrower's cash and does not touch anyone else's balance.
   * A voluntary draw that would need an external quote, and has none, is refused.
   */
  @Transactional
  public CreditMath.Split reserve(TradingAccount borrower, BigDecimal shortfall, boolean voluntary) {
    lockPolicy();
    reclassify();
    // measure() leaves the borrower out of the idle total. Put their cash back only so headroom()
    // can remove it again: that cash is about to pay their own trade.
    Books books = measure(borrower);
    BigDecimal borrowerFree = borrower == null ? BigDecimal.ZERO : freeCash(borrower);
    FundingPolicy policy = policy();
    BigDecimal room = CreditMath.headroom(
        books.idle.add(borrowerFree), borrowerFree, policy.getIdleLendShare(), books.poolDrawn);
    FundingRateObservation quoteRow = latestQuote();
    boolean quote = quoteRow != null && !stale(quoteRow, policy);
    CreditMath.Split split = CreditMath.allocate(shortfall, room, borrower != null && borrower.isSimulated(), quote, voluntary);
    if (split.rejected() || borrower == null) return split;
    borrower.setFundedFromPool(CreditMath.nz(borrower.getFundedFromPool()).add(split.pool()));
    borrower.setFundedFromExternal(CreditMath.nz(borrower.getFundedFromExternal()).add(split.external()));
    return split;
  }

  /** External principal is paid down before pool principal. Cash balances are not involved. */
  public CreditMath.Repay applyRepay(TradingAccount borrower, BigDecimal repaid) {
    if (borrower == null) return new CreditMath.Repay(BigDecimal.ZERO, BigDecimal.ZERO);
    CreditMath.Repay cut = CreditMath.repay(repaid, borrower.getFundedFromExternal(), borrower.getFundedFromPool());
    borrower.setFundedFromExternal(CreditMath.nz(borrower.getFundedFromExternal()).subtract(cut.external()).max(BigDecimal.ZERO));
    borrower.setFundedFromPool(CreditMath.nz(borrower.getFundedFromPool()).subtract(cut.pool()).max(BigDecimal.ZERO));
    return cut;
  }

  /** When idle cash shrinks, pool funding above the new cap is moved onto the external book. */
  @Transactional
  public void rebalance() {
    lockPolicy();
    reclassify();
  }

  @Transactional
  public void updatePolicy(BigDecimal markup, BigDecimal idleShare) {
    FundingPolicy policy = lockPolicy();
    if (markup != null) {
      if (markup.compareTo(CreditMath.minimumMarkup(null)) < 0 || markup.compareTo(new BigDecimal("0.25")) > 0) {
        throw new IllegalArgumentException("markup_out_of_range");
      }
      policy.setMarkup(markup.setScale(8, RoundingMode.HALF_UP));
    }
    if (idleShare != null) {
      if (idleShare.signum() < 0 || idleShare.compareTo(BigDecimal.ONE) > 0) {
        throw new IllegalArgumentException("share_out_of_range");
      }
      policy.setIdleLendShare(idleShare.setScale(8, RoundingMode.HALF_UP));
    }
    policyRepo.save(policy);
  }

  @Transactional
  public void accrueExternalExpense() {
    FundingBook book = bookRepo.findById(1).orElse(null);
    if (book == null) return;
    Instant now = Instant.now();
    if (book.getLastExpenseAt() != null
        && now.toEpochMilli() - book.getLastExpenseAt().toEpochMilli() < ONE_DAY_MS) {
      return;
    }
    BigDecimal benchmark = benchmarkRatio();
    if (benchmark == null) return;
    Books books = measure(null);
    if (books.externalDrawn.signum() <= 0) {
      book.setLastExpenseAt(now);
      bookRepo.save(book);
      return;
    }
    FundingPolicy policy = policy();
    BigDecimal annual = CreditMath.blendedAnnual(books.externalDrawn, tiers(), benchmark);
    if (annual == null) return;
    BigDecimal daily = CreditMath.dailySlice(annual, policy.getExternalDayCount());
    BigDecimal expense = books.externalDrawn.multiply(daily).setScale(8, RoundingMode.HALF_UP);
    book.setInterestExpenseTotal(CreditMath.nz(book.getInterestExpenseTotal()).add(expense));
    book.setLastExpenseAt(now);
    bookRepo.save(book);
  }

  private void reclassify() {
    FundingPolicy policy = policy();
    Books books = measure(null);
    BigDecimal excess = CreditMath.excessPool(books.idle, policy.getIdleLendShare(), books.poolDrawn);
    if (excess.signum() <= 0) return;
    List<TradingAccount> donors = new ArrayList<>();
    for (TradingAccount account : accountRepo.findAll()) {
      if (CreditMath.nz(account.getFundedFromPool()).signum() > 0) donors.add(account);
    }
    donors.sort(Comparator.comparing((TradingAccount account) -> CreditMath.nz(account.getFundedFromPool())).reversed());
    for (TradingAccount account : donors) {
      if (excess.signum() <= 0) break;
      BigDecimal pool = CreditMath.nz(account.getFundedFromPool());
      BigDecimal move = excess.min(pool);
      account.setFundedFromPool(pool.subtract(move));
      account.setFundedFromExternal(CreditMath.nz(account.getFundedFromExternal()).add(move));
      accountRepo.save(account);
      excess = excess.subtract(move);
    }
  }

  /** @param skip this account's cash is left out of the idle total (the borrower). */
  private Books measure(TradingAccount skip) {
    BigDecimal idle = BigDecimal.ZERO;
    BigDecimal used = BigDecimal.ZERO;
    BigDecimal deposit = BigDecimal.ZERO;
    BigDecimal pool = BigDecimal.ZERO;
    BigDecimal external = BigDecimal.ZERO;
    int clients = 0;
    for (TradingAccount account : accountRepo.findAll()) {
      pool = pool.add(CreditMath.nz(account.getFundedFromPool()));
      external = external.add(CreditMath.nz(account.getFundedFromExternal()));
      if (account.isSimulated()) continue;
      if (skip != null && skip.getId() != null && skip.getId().equals(account.getId())) continue;
      BigDecimal free = freeCash(account);
      BigDecimal margin = AccountEquity.marginUsed(account,
          positionRepo.findByTradingAccountIdOrderByUpdatedAtDesc(account.getId()), priceService);
      idle = idle.add(free);
      used = used.add(margin);
      BigDecimal balance = account.getBalance() == null ? BigDecimal.ZERO : account.getBalance();
      deposit = deposit.add(balance).add(margin);
      clients++;
    }
    return new Books(idle, used, deposit, clients, pool, external);
  }

  private BigDecimal freeCash(TradingAccount account) {
    if (account.getId() == null) return CreditMath.nz(account.getBalance());
    BigDecimal pending = BigDecimal.ZERO;
    for (AccountTransaction tx : txRepo.findByTradingAccountIdOrderByCreatedAtDesc(account.getId())) {
      if ("WITHDRAWAL".equals(tx.getTxType()) && "PENDING".equals(tx.getStatus()) && tx.getAmount() != null) {
        pending = pending.add(tx.getAmount());
      }
    }
    return AccountEquity.freeCash(account, pending);
  }

  private FundingPolicy lockPolicy() {
    return policyRepo.lockSingleton().orElseGet(this::policy);
  }

  private FundingPolicy policy() {
    return policyRepo.findById(1).orElseGet(() -> {
      FundingPolicy created = new FundingPolicy();
      created.setId(1);
      return created;
    });
  }

  private List<CreditMath.Tier> tiers() {
    List<CreditMath.Tier> out = new ArrayList<>();
    for (FundingTier tier : tierRepo.findByCurrencyOrderByTierFromAsc("USD")) {
      out.add(new CreditMath.Tier(tier.getTierFrom(), tier.getTierTo(), tier.getSpread()));
    }
    return out;
  }

  private FundingRateObservation latestQuote() {
    return observationRepo.findFirstByCurrencyOrderByFetchedAtDesc("USD").orElse(null);
  }

  private BigDecimal benchmarkRatio() {
    FundingRateObservation quote = latestQuote();
    return quote == null ? null : quote.getBenchmark();
  }

  private static BigDecimal effectiveMarkup(FundingPolicy policy, BigDecimal firstTierAnnual) {
    return CreditMath.nz(policy.getMarkup()).max(CreditMath.minimumMarkup(firstTierAnnual));
  }

  private static boolean stale(FundingRateObservation quote, FundingPolicy policy) {
    if (quote == null || quote.getFetchedAt() == null) return true;
    long maxHours = policy.getQuoteMaxAgeHours() > 0 ? policy.getQuoteMaxAgeHours() : 72L;
    return Instant.now().toEpochMilli() - quote.getFetchedAt().toEpochMilli() > maxHours * 60L * 60L * 1000L;
  }

  private static BigDecimal average(BigDecimal total, int count) {
    if (count <= 0) return BigDecimal.ZERO.setScale(8, RoundingMode.HALF_UP);
    return total.divide(BigDecimal.valueOf(count), 8, RoundingMode.HALF_UP);
  }
}
