package com.brokerui.broker.funding;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pure funding arithmetic. Idle cash of the borrower is not part of the pool: it is spent
 * on their own trade before anything is borrowed. A simulated counterparty never draws the pool.
 */
public final class CreditMath {
  private static final BigDecimal ZERO = BigDecimal.ZERO;
  private static final BigDecimal ONE = BigDecimal.ONE;

  private CreditMath() {}

  /** One published tier. {@code to} is exclusive; null means no upper bound. */
  public record Tier(BigDecimal from, BigDecimal to, BigDecimal spread) {}

  /** How a new draw is split. {@code refused} means a voluntary draw needed an external quote and none exists. */
  public record Split(BigDecimal pool, BigDecimal external, boolean rejected) {
    public static Split none() {
      return new Split(ZERO, ZERO, false);
    }

    public static Split rejectedDraw() {
      return new Split(ZERO, ZERO, true);
    }
  }

  /** Principal repaid, external book first. */
  public record Repay(BigDecimal external, BigDecimal pool) {}

  public static BigDecimal nz(BigDecimal value) {
    return value == null ? ZERO : value;
  }

  /** A share outside 0..1 is clamped. A missing share is half of the idle cash. */
  public static BigDecimal share(BigDecimal raw) {
    if (raw == null) return new BigDecimal("0.5");
    if (raw.signum() <= 0) return ZERO;
    if (raw.compareTo(ONE) >= 0) return ONE;
    return raw;
  }

  public static BigDecimal lendable(BigDecimal idle, BigDecimal idleShare) {
    BigDecimal base = nz(idle);
    if (base.signum() <= 0) return ZERO.setScale(8, RoundingMode.HALF_UP);
    return base.multiply(share(idleShare)).setScale(8, RoundingMode.HALF_UP);
  }

  /**
   * Room left in the pool for this borrower. Their own free cash is removed first,
   * because that cash pays their trade and cannot also fund it.
   */
  public static BigDecimal headroom(
      BigDecimal totalIdle, BigDecimal borrowerFreeCash, BigDecimal idleShare, BigDecimal poolDrawn) {
    BigDecimal others = nz(totalIdle).subtract(nz(borrowerFreeCash));
    if (others.signum() < 0) others = ZERO;
    BigDecimal room = lendable(others, idleShare).subtract(nz(poolDrawn));
    if (room.signum() < 0) return ZERO.setScale(8, RoundingMode.HALF_UP);
    return room;
  }

  /**
   * How much of an old pool mark must move outside. Nothing while any idle cash remains:
   * the half-cap limits a new loan, and it does not rewrite a loan already given.
   * When idle cash is gone, the whole mark moves, because there is nothing left to point at.
   */
  public static BigDecimal excessPool(BigDecimal totalIdle, BigDecimal poolDrawn) {
    if (nz(totalIdle).signum() > 0) return ZERO.setScale(8, RoundingMode.HALF_UP);
    BigDecimal marked = nz(poolDrawn);
    if (marked.signum() < 0) return ZERO.setScale(8, RoundingMode.HALF_UP);
    return marked.setScale(8, RoundingMode.HALF_UP);
  }

  public static Split allocate(
      BigDecimal shortfall, BigDecimal room, boolean simulated, boolean quoteAvailable, boolean voluntary) {
    BigDecimal need = nz(shortfall);
    if (need.signum() <= 0) return Split.none();
    BigDecimal pool = simulated ? ZERO : need.min(nz(room));
    if (pool.signum() < 0) pool = ZERO;
    BigDecimal external = need.subtract(pool);
    if (external.signum() > 0 && !quoteAvailable && voluntary) return Split.rejectedDraw();
    return new Split(pool.setScale(8, RoundingMode.HALF_UP), external.setScale(8, RoundingMode.HALF_UP), false);
  }

  public static Repay repay(BigDecimal amount, BigDecimal externalPrincipal, BigDecimal poolPrincipal) {
    BigDecimal left = nz(amount);
    if (left.signum() < 0) left = ZERO;
    BigDecimal fromExternal = left.min(nz(externalPrincipal).max(ZERO));
    left = left.subtract(fromExternal);
    BigDecimal fromPool = left.min(nz(poolPrincipal).max(ZERO));
    return new Repay(fromExternal, fromPool);
  }

  public static BigDecimal marginalAnnual(BigDecimal book, List<Tier> tiers, BigDecimal benchmark) {
    if (benchmark == null) return null;
    List<Tier> ordered = ordered(tiers);
    if (ordered.isEmpty()) return null;
    BigDecimal at = nz(book);
    if (at.signum() < 0) at = ZERO;
    Tier chosen = ordered.get(0);
    for (Tier tier : ordered) {
      if (tier.from() != null && at.compareTo(tier.from()) < 0) continue;
      if (tier.to() != null && at.compareTo(tier.to()) >= 0) continue;
      chosen = tier;
      break;
    }
    return benchmark.add(nz(chosen.spread()));
  }

  /** Weighted average rate on an existing external book. An empty book uses the first tier. */
  public static BigDecimal blendedAnnual(BigDecimal book, List<Tier> tiers, BigDecimal benchmark) {
    if (benchmark == null) return null;
    List<Tier> ordered = ordered(tiers);
    if (ordered.isEmpty()) return null;
    if (book == null || book.signum() <= 0) return marginalAnnual(ZERO, ordered, benchmark);
    BigDecimal left = book;
    BigDecimal weighted = ZERO;
    for (Tier tier : ordered) {
      if (left.signum() <= 0) break;
      BigDecimal width = tier.to() == null ? left : tier.to().subtract(nz(tier.from()));
      if (width.signum() <= 0) continue;
      BigDecimal slice = left.min(width);
      weighted = weighted.add(slice.multiply(benchmark.add(nz(tier.spread()))));
      left = left.subtract(slice);
    }
    if (left.signum() > 0) {
      Tier last = ordered.get(ordered.size() - 1);
      weighted = weighted.add(left.multiply(benchmark.add(nz(last.spread()))));
    }
    return weighted.divide(book, 8, RoundingMode.HALF_UP);
  }

  /**
   * Smallest markup that still covers a 360-day outside year against a 365-day client year,
   * and never below half a point. A stored zero would lend the external slice at a loss.
   */
  public static BigDecimal minimumMarkup(BigDecimal firstTierAnnual) {
    BigDecimal floor = new BigDecimal("0.005");
    if (firstTierAnnual == null || firstTierAnnual.signum() <= 0) return floor;
    BigDecimal gap = firstTierAnnual.multiply(new BigDecimal("5"))
        .divide(new BigDecimal("360"), 8, RoundingMode.HALF_UP);
    return gap.max(floor);
  }

  public static BigDecimal dailySlice(BigDecimal annual, int dayCount) {
    if (annual == null) return null;
    int days = dayCount > 0 ? dayCount : 365;
    return annual.divide(BigDecimal.valueOf(days), 8, RoundingMode.HALF_UP);
  }

  private static List<Tier> ordered(List<Tier> tiers) {
    if (tiers == null || tiers.isEmpty()) return List.of();
    List<Tier> copy = new ArrayList<>(tiers);
    copy.sort(Comparator.comparing(tier -> nz(tier.from())));
    return copy;
  }
}
