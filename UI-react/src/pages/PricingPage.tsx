import { useEffect } from 'react';
import { Link } from 'react-router-dom';
import { useI18n } from '@/hooks/useI18n';
import { AuthHeader } from '@/components/AuthHeader';
import { getContractSize } from '@/lib/api';
import { fmtMoney, fmtNumber } from '@/lib/format';
import {
  COMMISSION_PER_LOT,
  CREDIT_LIMIT,
  CRYPTO_COMMISSION_RATE,
  CRYPTO_SPREAD_RATE,
  ANNUAL_INTEREST_RATE,
  FULL_SPREAD,
  LEVERAGE,
  LIQUIDATION_LEVEL_PCT,
  MARGIN_CALL_LEVEL_PCT,
  MAX_LOTS,
  MIN_LOTS,
  PROFIT_FEE_CAP,
  estimateOrderCost,
  pipSize,
  spreadCostUsd,
} from '@/lib/tradeUtils';

const pct = (rate: number, digits = 2) => `${fmtNumber(rate * 100, digits)}%`;

const GROUPS = [
  { key: 'forex', symbols: ['EURUSD', 'GBPUSD', 'USDCAD', 'USDJPY', 'NZDUSD', 'CADJPY', 'GBPJPY', 'EURNOK'], crypto: false },
  { key: 'metals', symbols: ['XAUUSD', 'XAGUSD'], crypto: false },
  { key: 'crypto', symbols: ['BTCUSD', 'ETHUSD', 'SOLUSD', 'XRPUSD'], crypto: true },
] as const;

/** Symbols that share a value, in first-seen order, e.g. contract size 1 → [BTCUSD, ETHUSD, SOLUSD]. */
function groupBy<K>(symbols: readonly string[], key: (symbol: string) => K): [K, string[]][] {
  const out = new Map<K, string[]>();
  for (const s of symbols) out.set(key(s), [...(out.get(key(s)) ?? []), s]);
  return [...out.entries()];
}

/** Dollars with as many decimals as the gap needs, at least two: $0.10, $0.032. */
const fmtDollars = (v: number) => `$${fmtNumber(v, Math.max(2, (String(v).split('.')[1] ?? '').length))}`;

/** Same price for open and close, so only the fees are left. Gold shows what a fixed $/oz gap costs. */
const EXAMPLES = [
  { symbol: 'EURUSD', lots: 1, price: 1.1 },
  { symbol: 'XAUUSD', lots: 1, price: 4000 },
  { symbol: 'BTCUSD', lots: 0.1, price: 60000 },
] as const;

/** Public page with the fees the server actually charges. */
export function PricingPage() {
  const { t } = useI18n();

  useEffect(() => { document.title = t('titles.pricing'); }, [t]);

  const gapLabel = (group: string, symbol: string) => {
    if (group === 'crypto') return t('pricing.gapCrypto', { pct: pct(CRYPTO_SPREAD_RATE * 2, 2) });
    const full = FULL_SPREAD[symbol];
    if (group === 'metals') return t('pricing.gapPerOz', { amount: fmtDollars(full) });
    return t('pricing.gapPips', { pips: fmtNumber(full / pipSize(symbol), 1) });
  };

  const header = (
    <AuthHeader>
      <div className="flex-gap">
        <Link to="/login" className="btn btn-outline">{t('landing.logIn')}</Link>
        <Link to="/register" className="btn btn-primary">{t('landing.signUp')}</Link>
      </div>
    </AuthHeader>
  );

  return (
    <>
      {header}
      <div className="container mt-20" style={{ maxWidth: 960 }}>
        <h1 style={{ marginBottom: 6 }}>{t('pricing.title')}</h1>
        <p className="text-secondary" style={{ marginBottom: 24 }}>{t('pricing.sub')}</p>

        <section className="card text-left" style={{ marginBottom: 20 }}>
          <h3 style={{ marginTop: 0 }}>{t('pricing.commissionTitle')}</h3>
          <div className="table-scroll">
            <table className="table-compact pricing-table">
              <thead>
                <tr>
                  <th>{t('pricing.colGroup')}</th>
                  <th>{t('pricing.colSymbols')}</th>
                  <th>{t('pricing.colLot')}</th>
                  <th>{t('pricing.colCommission')}</th>
                </tr>
              </thead>
              <tbody>
                {GROUPS.map((g) => (
                  <tr key={g.key}>
                    <td className="font-bold" data-label={t('pricing.colGroup')}>{t(`pricing.group.${g.key}`)}</td>
                    <td data-label={t('pricing.colSymbols')}><bdi>{g.symbols.join(', ')}</bdi></td>
                    <td data-label={t('pricing.colLot')}>
                      <div>
                        {g.key === 'forex'
                          ? t('pricing.lotForex', { size: fmtNumber(getContractSize('EURUSD'), 0) })
                          : groupBy(g.symbols, getContractSize).map(([size, symbols]) => (
                            <div key={size}>
                              {t(g.key === 'metals' ? 'pricing.lotOunces' : 'pricing.lotCoins', {
                                symbol: symbols.join(', '),
                                size: fmtNumber(size, 0),
                              })}
                            </div>
                          ))}
                      </div>
                    </td>
                    <td data-label={t('pricing.colCommission')}>
                      <bdi className="font-bold">
                        {g.crypto
                          ? t('pricing.feeCrypto', { pct: pct(CRYPTO_COMMISSION_RATE, 2) })
                          : t('pricing.feePerLot', { amount: fmtMoney(COMMISSION_PER_LOT) })}
                      </bdi>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <ul className="text-sm text-secondary" style={{ marginBottom: 0, paddingInlineStart: 18, lineHeight: 1.7 }}>
            <li>{t('pricing.feeBothLegs')}</li>
            <li>{t('pricing.feeCap', { pct: pct(PROFIT_FEE_CAP, 0) })}</li>
          </ul>
        </section>

        <section className="card text-left" style={{ marginBottom: 20 }}>
          <h3 style={{ marginTop: 0 }}>{t('pricing.spreadTitle')}</h3>
          <p>{t('pricing.spreadText')}</p>
          <div className="table-scroll">
            <table className="table-compact pricing-table">
              <thead>
                <tr>
                  <th>{t('pricing.colGroup')}</th>
                  <th>{t('pricing.colSymbols')}</th>
                  <th>{t('pricing.colGap')}</th>
                </tr>
              </thead>
              <tbody>
                {GROUPS.flatMap((g) => groupBy(g.symbols, (s) => gapLabel(g.key, s)).map(([gap, symbols], i) => (
                  <tr key={`${g.key}-${gap}`}>
                    <td className="font-bold" data-label={t('pricing.colGroup')}>{i === 0 ? t(`pricing.group.${g.key}`) : ''}</td>
                    <td data-label={t('pricing.colSymbols')}><bdi>{symbols.join(', ')}</bdi></td>
                    <td data-label={t('pricing.colGap')}><bdi className="font-bold">{gap}</bdi></td>
                  </tr>
                )))}
              </tbody>
            </table>
          </div>
        </section>

        <section className="card text-left" style={{ marginBottom: 20 }}>
          <h3 style={{ marginTop: 0 }}>{t('pricing.marginTitle')}</h3>
          <ul style={{ marginBottom: 0, paddingInlineStart: 18, lineHeight: 1.8 }}>
            <li>{t('pricing.leverage', { leverage: `1:${LEVERAGE}` })}</li>
            <li>{t('pricing.marginFormula', { leverage: LEVERAGE })}</li>
            <li>{t('pricing.volume', { min: fmtNumber(MIN_LOTS, 2), max: fmtNumber(MAX_LOTS, 0), step: fmtNumber(MIN_LOTS, 2) })}</li>
          </ul>
        </section>

        <section className="card text-left" style={{ marginBottom: 20 }}>
          <h3 style={{ marginTop: 0 }}>{t('pricing.creditTitle')}</h3>
          <ul style={{ marginBottom: 0, paddingInlineStart: 18, lineHeight: 1.8 }}>
            <li>{t('pricing.creditLimit', { amount: fmtMoney(CREDIT_LIMIT) })}</li>
            <li>{t('pricing.creditRate', { pct: pct(ANNUAL_INTEREST_RATE, 0) })}</li>
            <li>{t('pricing.creditMarginCall', { pct: `${MARGIN_CALL_LEVEL_PCT}%` })}</li>
            <li>{t('pricing.creditLiquidation', { pct: `${LIQUIDATION_LEVEL_PCT}%` })}</li>
            <li>{t('pricing.creditLoss')}</li>
            <li>{t('pricing.creditRepay')}</li>
          </ul>
        </section>

        <section className="card text-left" style={{ marginBottom: 20 }}>
          <h3 style={{ marginTop: 0 }}>{t('pricing.otherTitle')}</h3>
          <ul style={{ marginBottom: 0, paddingInlineStart: 18, lineHeight: 1.8 }}>
            <li>{t('pricing.noSwap')}</li>
            <li>{t('pricing.noTransferFee')}</li>
            <li>{t('pricing.withdrawReview')}</li>
          </ul>
        </section>

        <section className="card text-left" style={{ marginBottom: 40 }}>
          <h3 style={{ marginTop: 0 }}>{t('pricing.exampleTitle')}</h3>
          <p className="text-sm text-secondary">{t('pricing.exampleHint')}</p>
          <div className="table-scroll">
            <table className="table-compact pricing-table">
              <thead>
                <tr>
                  <th>{t('pricing.colTrade')}</th>
                  <th>{t('pricing.colMargin')}</th>
                  <th>{t('pricing.colCommissionTotal')}</th>
                  <th>{t('pricing.colSpread')}</th>
                  <th>{t('pricing.colTotalCost')}</th>
                </tr>
              </thead>
              <tbody>
                {EXAMPLES.map((ex) => {
                  const cost = estimateOrderCost(ex.symbol, ex.lots, ex.price, LEVERAGE);
                  const commission = cost.commission * 2;
                  const spread = spreadCostUsd(ex.symbol, ex.lots, ex.price) ?? 0;
                  return (
                    <tr key={ex.symbol}>
                      <td data-label={t('pricing.colTrade')}>
                        <bdi>{`${ex.symbol} · ${fmtNumber(ex.lots, 2)} · ${fmtNumber(ex.price, ex.price < 10 ? 5 : 2)}`}</bdi>
                      </td>
                      <td data-label={t('pricing.colMargin')}><bdi>{fmtMoney(cost.margin)}</bdi></td>
                      <td data-label={t('pricing.colCommissionTotal')}><bdi>{fmtMoney(commission)}</bdi></td>
                      <td data-label={t('pricing.colSpread')}><bdi>≈ {fmtMoney(spread)}</bdi></td>
                      <td className="font-bold" data-label={t('pricing.colTotalCost')}><bdi>≈ {fmtMoney(commission + spread)}</bdi></td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          <p className="text-sm text-secondary" style={{ marginBottom: 0 }}>{t('pricing.exampleNote')}</p>
        </section>
      </div>
    </>
  );
}
