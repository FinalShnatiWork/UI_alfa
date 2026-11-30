import { useEffect, useState } from 'react';
import { useI18n } from '@/hooks/useI18n';
import { useToast } from '@/hooks/useToast';
import { BackPageHeader } from '@/components/BackPageHeader';
import { SkeletonRow } from '@/components/Skeleton';
import { useBrokerOverview, useTransactions, useTransactionMutation, useCreditLedger } from '@/hooks/useApi';
import { currencySymbol, fmtCsvDateTime, fmtDateTime, fmtMoney } from '@/lib/format';
import { downloadCsv } from '@/lib/csv';

type TxType = 'DEPOSIT' | 'WITHDRAWAL';

const PRESETS = [500, 1000, 5000, 10000];

const METHOD_KEYS: Record<string, string> = {
  card: 'finance.methodCard',
  bank: 'finance.methodBank',
  crypto: 'finance.methodCrypto',
  admin: 'finance.methodBroker',
};

/** Deposits add cash; a balance adjustment is stored with its own sign; the rest takes cash away. */
function signedAmount(r: { txType: string; amount?: string | number | null }): number {
  const amt = Number(r.amount ?? 0);
  const typ = r.txType.toUpperCase();
  return typ === 'DEPOSIT' || typ === 'ADJUSTMENT' ? amt : -amt;
}

type Tr = (key: string, vars?: Record<string, string | number>) => string;

/** The server stores these notes as English text (MarginLoanService, AdminTradeController, AuthBootstrap); keep in sync. */
const LEDGER_NOTES: [RegExp, string, ((m: RegExpMatchArray) => Record<string, string>)?][] = [
  [/^Auto-borrow to cover trade shortfall$/, 'creditNote.autoBorrow'],
  [/^Loss exceeded cash balance/, 'creditNote.lossToDebt'],
  [/^Daily interest charge \(([\d.]+)%\/day\)$/, 'creditNote.interest', (m) => ({ pct: m[1] })],
  [/^Repaid from deposit$/, 'creditNote.repayDeposit'],
  [/^Auto-repay from trade settlement$/, 'creditNote.repaySettlement'],
  [/^Liquidation complete — residual debt written off$/, 'creditNote.liquidationWriteOff'],
  [/^Liquidation complete — (\d+) position\(s\) closed; residual debt written off$/, 'creditNote.liquidationClosedWriteOff', (m) => ({ count: m[1] })],
  [/^Liquidation complete — (\d+) position\(s\) closed; margin level recovered$/, 'creditNote.liquidationRecovered', (m) => ({ count: m[1] })],
  [/^Liquidation incomplete — (\d+) position\(s\) closed, (\d+) remain/, 'creditNote.liquidationIncomplete', (m) => ({ count: m[1], left: m[2] })],
  [/^(Manual margin loan activation for demo|Standard margin credit line utilization)$/, 'creditNote.manual'],
];

function ledgerNote(t: Tr, note: string | null | undefined): string {
  if (!note) return '—';
  for (const [re, key, vars] of LEDGER_NOTES) {
    const m = note.match(re);
    if (m) return t(key, vars?.(m));
  }
  return note;
}

/** CommissionLedger writes "Commission EURUSD BUY". */
function commissionNote(t: Tr, note: string | null | undefined): string | null {
  const m = note?.match(/^Commission (\S+) (BUY|SELL)$/);
  return m ? t('finance.commissionNote', { symbol: m[1], side: t(`badge.${m[2].toLowerCase()}`) }) : note ?? null;
}

/** Server codes become dictionary keys; an unknown code is still shown as-is. */
function codeLabel(t: (key: string) => string, prefix: string, code: string | null | undefined): string {
  if (!code) return '—';
  const key = `${prefix}.${code.toLowerCase()}`;
  const text = t(key);
  return text && text !== key ? text : code;
}

interface TxModalProps {
  type: TxType;
  currency: string;
  onClose: () => void;
  onConfirm: (amount: number, method: string) => Promise<void>;
  t: (key: string) => string;
}

function TxModal({ type, currency, onClose, onConfirm, t }: TxModalProps) {
  const [amount, setAmount] = useState('');
  const [method, setMethod] = useState('card');
  const [preset, setPreset] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const isDeposit = type === 'DEPOSIT';

  async function handleConfirm() {
    const val = Number(amount);
    if (!Number.isFinite(val) || val <= 0) return;
    setBusy(true);
    await onConfirm(val, method);
    setBusy(false);
  }

  function selectPreset(v: number) {
    setPreset(v);
    setAmount(String(v));
  }

  return (
    <div
      style={{
        position: 'fixed', inset: 0, zIndex: 1000,
        background: 'rgba(0,0,0,0.6)',
        display: 'flex', alignItems: 'center', justifyContent: 'center',
      }}
      onClick={onClose}
    >
      <div
        className="card modal-dialog-scroll"
        role="dialog"
        aria-modal="true"
        style={{ maxWidth: 420, width: '92%', padding: 0 }}
        onClick={(e) => e.stopPropagation()}
      >
        <div
          style={{
            display: 'flex', alignItems: 'center', justifyContent: 'space-between',
            padding: '18px 24px', borderBottom: '1px solid var(--border-light)',
          }}
        >
          <h3 className="m-0" >{isDeposit ? t('finance.deposit') : t('finance.withdraw')}</h3>
          <button
            type="button"
            onClick={onClose}
            aria-label={t('common.close')}
            style={{ background: 'none', border: 'none', fontSize: '1.2rem', cursor: 'pointer', color: 'var(--text-secondary)', minWidth: 44, minHeight: 44 }}
          >
            ✕
          </button>
        </div>

        <div style={{ padding: '20px 24px' }}>
          <div style={{ textAlign: 'center', marginBottom: 20 }}>
            <div
              style={{
                display: 'inline-flex', alignItems: 'center', justifyContent: 'center',
                width: 56, height: 56, borderRadius: '50%', fontSize: '1.6rem',
                background: isDeposit ? 'rgba(34,197,94,0.15)' : 'rgba(239,68,68,0.15)',
                color: isDeposit ? 'var(--success, #22c55e)' : 'var(--danger, #ef4444)',
                marginBottom: 8,
              }}
            >
              {isDeposit ? '↑' : '↓'}
            </div>
          </div>

          <div style={{ display: 'flex', gap: 8, marginBottom: 16, flexWrap: 'wrap' }}>
            {PRESETS.map((v) => (
              <button
                key={v}
                type="button"
                className={`btn ${preset === v ? 'btn-primary' : 'btn-outline-dark'}`}
                style={{ flex: 1, padding: '8px 4px', fontSize: '0.9rem' }}
                onClick={() => selectPreset(v)}
              >
                <bdi>{fmtMoney(v, currency).replace(/\.00$/, '')}</bdi>
              </button>
            ))}
          </div>

          <div className="form-group">
            <label className="font-bold">{t('finance.modalAmount')}</label>
            <div style={{ position: 'relative' }} dir="ltr">
              <span
                style={{
                  position: 'absolute', left: 12, top: '50%', transform: 'translateY(-50%)',
                  color: 'var(--text-secondary)', fontWeight: 600,
                }}
              >
                {currencySymbol(currency)}
              </span>
              <input
                type="number"
                className="form-control"
                min={1}
                step={1}
                placeholder="0.00"
                value={amount}
                onChange={(e) => { setAmount(e.target.value); setPreset(null); }}
                style={{ paddingLeft: 28 }}
                autoFocus
              />
            </div>
          </div>

          <div className="form-group">
            <label className="font-bold">{t('finance.modalMethod')}</label>
            <select
              className="form-control"
              value={method}
              onChange={(e) => setMethod(e.target.value)}
            >
              <option value="card">{t('finance.methodCard')}</option>
              <option value="bank">{t('finance.methodBank')}</option>
              <option value="crypto">{t('finance.methodCrypto')}</option>
            </select>
          </div>

          <p className="text-sm text-secondary" style={{ marginBottom: 20 }}>
            {isDeposit ? t('finance.modalDepositNote') : t('finance.modalWithdrawNote')}
          </p>

          <div className="flex-gap">
            <button type="button" className="btn btn-outline-dark" style={{ flex: 1 }} onClick={onClose}>
              {t('common.close')}
            </button>
            <button
              type="button"
              className={`btn ${isDeposit ? 'btn-primary' : 'btn-danger'}`}
              style={{ flex: 1 }}
              disabled={busy || !amount || Number(amount) <= 0}
              onClick={() => void handleConfirm()}
            >
              {busy ? t('common.loading') : t('finance.modalConfirm')}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}

/**
 * Finance Page managing user deposits and withdrawal requests.
 * Renders user account balances, status of pending transactions, and historical ledger tables.
 * The goal of this page is to enable demo deposit/withdrawal simulations.
 *
 * @returns Finance page view layout
 */
export function FinancePage() {
  const { t, lang } = useI18n();
  const toast = useToast();

  const [modal, setModal] = useState<TxType | null>(null);

  const { data: overview, isLoading: overviewLoading } = useBrokerOverview();
  const { data: txData, isLoading: txLoading } = useTransactions();
  const { data: ledgerData, isLoading: ledgerLoading } = useCreditLedger();
  const txMutation = useTransactionMutation();

  const isLoading = overviewLoading || txLoading;

  useEffect(() => {
    document.title = t('titles.finance');
  }, [t]);

  const currency = overview?.currency || 'USD';
  const cashOnAccount = Number(overview?.balance ?? 0);

  const allTransactions = (Array.isArray(txData) ? txData : []).filter((r) => {
    const typ = (r.txType || '').toUpperCase();
    return typ === 'DEPOSIT' || typ === 'WITHDRAWAL' || typ === 'COMMISSION' || typ === 'ADJUSTMENT';
  });
  const transactions = allTransactions.slice(0, 50);

  function typeLabelOf(txType: string): string {
    const typ = txType.toUpperCase();
    if (typ === 'DEPOSIT') return t('finance.depositType');
    if (typ === 'COMMISSION') return t('finance.commissionType');
    if (typ === 'ADJUSTMENT') return t('finance.adjustmentType');
    return t('finance.withdrawType');
  }

  function methodLabelOf(r: (typeof allTransactions)[number]): string {
    if (r.method) {
      const key = METHOD_KEYS[r.method.toLowerCase()];
      return key ? t(key) : r.method;
    }
    return (r.txType.toUpperCase() === 'COMMISSION' ? commissionNote(t, r.note) : null) || '';
  }

  /** Symbol and side only. The type column already says "commission", and a mixed Hebrew sentence breaks in Excel. */
  function exportMethod(r: (typeof allTransactions)[number]): string {
    if (r.txType.toUpperCase() === 'COMMISSION') {
      const match = r.note?.match(/^Commission (\S+) (BUY|SELL)$/);
      if (match) return `${match[1]} ${match[2]}`;
    }
    return methodLabelOf(r);
  }

  function exportStatement() {
    const headers = [t('table.dateTime'), t('table.type'), t('table.amount'), t('finance.csvCurrency'), t('table.method'), t('table.status')];
    const rows = allTransactions.map((r) => {
      const signed = signedAmount(r);
      return [
        fmtCsvDateTime(r.createdAt),
        typeLabelOf(r.txType),
        signed,
        currency,
        exportMethod(r),
        codeLabel(t, 'txStatus', r.status),
      ];
    });
    downloadCsv('statement', headers, rows);
  }
  const pendingSum = allTransactions
    .filter((r) => r.txType.toUpperCase() === 'WITHDRAWAL' && r.status.toUpperCase() === 'PENDING')
    .reduce((s, r) => s + Number(r.amount ?? 0), 0);
  const reserved = overview?.pendingWithdrawal != null ? Number(overview.pendingWithdrawal) : pendingSum;
  const availableCash = Math.max(0, cashOnAccount - reserved);
  const available = fmtMoney(availableCash, currency);
  const pendingWithdrawal = fmtMoney(reserved, currency);

  async function handleConfirm(amount: number, method: string) {
    const isDeposit = modal === 'DEPOSIT';
    try {
      const result = await txMutation.mutateAsync({
        txType: modal ?? 'DEPOSIT',
        amount,
        method,
        note: isDeposit ? 'Demo deposit' : 'Demo withdrawal request',
      });
      const repaid = Number(result.debtRepaid ?? 0);
      if (isDeposit && repaid > 0) {
        toast.show(t('finance.toastDepositRepaid', { amount: repaid.toFixed(2) }), { variant: 'success' });
      } else {
        toast.show(
          isDeposit ? t('finance.toastDepositOk') : t('finance.toastWithdrawOk'),
          { variant: isDeposit ? 'success' : 'info' },
        );
      }
      setModal(null);
    } catch (err) {
      const msg = err instanceof Error ? err.message : '';
      if (msg === 'insufficient_funds') {
        toast.show(t('alerts.insufficientFunds') || 'Insufficient funds', { variant: 'error' });
      } else if (msg === 'withdrawal_exceeds_free_margin') {
        toast.show(t('finance.errWithdrawFreeMargin') || 'This amount is locked as margin in your open positions', { variant: 'error' });
      } else if (msg === 'debt_locked') {
        toast.show(t('finance.errDebtLocked'), { variant: 'error' });
      } else if (msg === 'withdrawal_would_trigger_margin_call') {
        toast.show(t('finance.errWithdrawMarginCall') || 'Withdrawing this much would put your credit line into margin call', { variant: 'error' });
      } else {
        toast.show(t('finance.toastError') || 'Transaction failed', { variant: 'error' });
      }
    }
  }

  return (
    <>
      <BackPageHeader titleKey="finance.title" />

      {modal && (
        <TxModal
          type={modal}
          currency={currency}
          onClose={() => setModal(null)}
          onConfirm={handleConfirm}
          t={t}
        />
      )}

      <div className="container mt-20" style={{ maxWidth: 1100 }}>
        <div className="stats-grid mb-20" style={{ gridTemplateColumns: '1fr 1fr' }}>
          <div className="card stat-card mb-0">
            <div className="label" style={{ color: 'var(--text-secondary)' }}>
              {t('finance.available')}
            </div>
            <div className="value text-primary font-bold">
              {isLoading ? '…' : available}
            </div>
            {!isLoading && reserved > 0 && (
              <div style={{ fontSize: '0.75rem', color: 'var(--text-secondary)', marginTop: 6 }}>
                {t('finance.availableNote', { balance: fmtMoney(cashOnAccount, currency), pending: pendingWithdrawal })}
              </div>
            )}
          </div>
          <div className="card stat-card mb-0">
            <div className="label" style={{ color: 'var(--text-secondary)' }}>
              {t('finance.pending')}
            </div>
            <div className="value font-bold" style={{ color: 'var(--warning, #f59e0b)' }}>
              {isLoading ? '…' : pendingWithdrawal}
            </div>
          </div>
        </div>

        <div className="grid-2 mb-20">
          <button
            type="button"
            className="btn btn-outline"
            style={{ padding: 16, fontSize: '1.1rem' }}
            onClick={() => setModal('DEPOSIT')}
          >
            <span className="text-success" style={{ marginInlineEnd: 8 }}>●</span>
            {t('finance.deposit')}
          </button>
          <button
            type="button"
            className="btn btn-outline"
            style={{ padding: 16, fontSize: '1.1rem' }}
            onClick={() => setModal('WITHDRAWAL')}
          >
            <span className="text-danger" style={{ marginInlineEnd: 8 }}>●</span>
            {t('finance.withdraw')}
          </button>
        </div>

        <div className="text-left" style={{ marginTop: 40 }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, marginBottom: 20, flexWrap: 'wrap' }}>
            <h3 className="m-0 text-xl font-bold" >{t('finance.ledger')}</h3>
            <button
              type="button"
              className="btn-compact btn btn-outline-dark"
              
              disabled={allTransactions.length === 0}
              onClick={exportStatement}
            >
              {t('finance.exportCsv')}
            </button>
          </div>
          <p className="text-sm text-secondary" style={{ marginTop: -8 }}>{t('finance.journalHint')}</p>
          <div className="table-scroll">
            <table className="table-compact table-stack">
              <thead>
                <tr>
                  <th>{t('table.dateTime')}</th>
                  <th>{t('table.type')}</th>
                  <th>{t('table.amount')}</th>
                  <th>{t('table.method')}</th>
                  <th>{t('table.status')}</th>
                </tr>
              </thead>
              <tbody>
                {txLoading ? (
                  <SkeletonRow />
                ) : transactions.length === 0 ? (
                  <tr>
                    <td colSpan={5} className="empty-note sm text-muted text-sm" >
                      {t('finance.noTransactions')}
                    </td>
                  </tr>
                ) : (
                  transactions.map((r) => {
                    const signed = signedAmount(r);
                    const isDeposit = signed >= 0;
                    const amt = Math.abs(signed);
                    const statusUpper = (r.status || '').toUpperCase();
                    const badgeClass =
                      statusUpper === 'APPROVED' || statusUpper === 'COMPLETED'
                        ? 'badge-success'
                        : statusUpper === 'PENDING'
                          ? 'badge-warning'
                          : 'badge-danger';

                    return (
                      <tr key={r.id}>
                        <td data-label={t('table.dateTime')}><bdi>{fmtDateTime(r.createdAt, lang)}</bdi></td>
                        <td className={`font-bold stack-head ${isDeposit ? 'text-success' : 'text-danger'}`}>
                          {typeLabelOf(r.txType)}
                        </td>
                        <td className="font-bold stack-pl">
                          <bdi dir="ltr">{isDeposit ? '+' : '−'}{fmtMoney(amt, currency)}</bdi>
                        </td>
                        <td data-label={t('table.method')}>{methodLabelOf(r) || '—'}</td>
                        <td data-label={t('table.status')}>
                          <span className={`badge ${badgeClass}`}>
                            {codeLabel(t, 'txStatus', r.status)}
                          </span>
                        </td>
                      </tr>
                    );
                  })
                )}
              </tbody>
            </table>
          </div>
        </div>

        {/* ── Credit Line History ── */}
        {(() => {
          const ledger = Array.isArray(ledgerData) ? ledgerData.slice(0, 50) : [];
          const hasCreditActivity = ledgerLoading || ledger.length > 0;
          if (!hasCreditActivity) return null;

          const entryColor = (type: string) => {
            switch (type.toUpperCase()) {
              case 'BORROW':      return 'var(--danger, #ef4444)';
              case 'REPAY':       return 'var(--success, #22c55e)';
              case 'INTEREST':    return 'var(--warning, #f59e0b)';
              case 'LIQUIDATION': return '#a855f7';
              default:            return 'var(--text-secondary)';
            }
          };

          return (
            <div className="text-left" style={{ marginTop: 40 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 10, marginBottom: 16 }}>
                <span style={{ fontSize: '1.2rem' }}>📜</span>
                <h3 className="m-0 text-xl font-bold" >{t('finance.creditHistory')}</h3>
              </div>
              <p style={{ color: 'var(--text-secondary)', fontSize: '0.85rem', marginBottom: 16 }}>
                {t('finance.creditHistoryDesc')}
              </p>
              <div className="table-scroll">
                <table className="table-compact table-stack">
                  <thead>
                    <tr>
                      <th>{t('table.dateTime')}</th>
                      <th>{t('table.event')}</th>
                      <th>{t('table.amount')}</th>
                      <th>{t('table.debtAfter')}</th>
                      <th>{t('table.balanceAfter')}</th>
                      <th>{t('table.note')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {ledgerLoading ? (
                      <SkeletonRow />
                    ) : ledger.length === 0 ? (
                      <tr>
                        <td colSpan={6} className="empty-note sm text-muted text-sm" >
                          {t('finance.noCreditActivity')}
                        </td>
                      </tr>
                    ) : (
                      ledger.map((entry) => (
                        <tr key={entry.id}>
                          <td className="text-sm" data-label={t('table.dateTime')}><bdi>{fmtDateTime(entry.createdAt, lang)}</bdi></td>
                          <td className="stack-head">
                            <span
                              className="badge"
                              style={{
                                background: `${entryColor(entry.entryType)}22`,
                                color: entryColor(entry.entryType),
                                border: `1px solid ${entryColor(entry.entryType)}44`,
                                fontWeight: 700,
                                fontSize: '0.75rem',
                              }}
                            >
                              {codeLabel(t, 'creditEntry', entry.entryType)}
                            </span>
                          </td>
                          <td className="font-bold stack-pl" style={{ color: entryColor(entry.entryType) }}>
                            <bdi dir="ltr">{fmtMoney(Number(entry.amount ?? 0), currency)}</bdi>
                          </td>
                          <td style={{ color: 'var(--danger, #ef4444)', fontVariantNumeric: 'tabular-nums' }} data-label={t('table.debtAfter')}>
                            <bdi dir="ltr">{fmtMoney(Number(entry.borrowedAfter ?? 0), currency)}</bdi>
                          </td>
                          <td style={{ fontVariantNumeric: 'tabular-nums' }} data-label={t('table.balanceAfter')}>
                            <bdi dir="ltr">{fmtMoney(Number(entry.balanceAfter ?? 0), currency)}</bdi>
                          </td>
                          <td className="text-sm wrap stack-wide" style={{ color: 'var(--text-secondary)', maxWidth: 280 }} data-label={t('table.note')}>
                            {ledgerNote(t, entry.note)}
                          </td>
                        </tr>
                      ))
                    )}
                  </tbody>
                </table>
              </div>
            </div>
          );
        })()}
      </div>
    </>
  );
}
