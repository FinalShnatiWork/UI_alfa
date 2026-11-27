// @ts-nocheck
'use strict';
/**
 * Hundreds of real orders on one API copy: full internal match, no match, partial match,
 * several instruments, then one credit-line day. Prints house profit with and without netting.
 *
 *   npx tsx credit_commission_soak.ts
 *   BROKER_URL=http://127.0.0.1:8081
 */
const { execFileSync } = require('child_process');
const { Session, Admin } = require('./lib/api_client');

const base = process.env.BROKER_URL || 'http://127.0.0.1:8081';
const sql = (q) => execFileSync('docker', ['exec', '-i', 'broker_ui_db', 'psql', '-U', 'broker', '-d', 'broker_ui', '-tAc', q], { encoding: 'utf8' }).trim();

const SYMBOLS = ['EURUSD', 'GBPUSD', 'USDJPY', 'NZDUSD', 'XAUUSD', 'XAGUSD', 'BTCUSD', 'ETHUSD'];
const ROUNDS = 8;

function contract(sym) {
  if (sym.startsWith('BTC') || sym.startsWith('ETH')) return 1;
  if (sym.startsWith('XAU')) return 100;
  if (sym.startsWith('XAG')) return 5000;
  return 100000;
}
function crypto(sym) { return /^(BTC|ETH|SOL|XRP)/.test(sym); }

(async () => {
  const A = new Session('soakA', 'soak.a@broker.local', 'soakcheck1', base);
  const B = new Session('soakB', 'soak.b@broker.local', 'soakcheck1', base);
  const C = new Session('soakC', 'soak.c@broker.local', 'soakcheck1', base);
  await A.ensureLoggedIn('Soak A');
  await B.ensureLoggedIn('Soak B');
  await C.ensureLoggedIn('Soak C');
  const admin = new Admin(base);
  await admin.simEnabled(false);
  await admin.simClear();

  await A.cancelAllOpen();
  await B.cancelAllOpen();
  await A.closeAll();
  await B.closeAll();

  const started = sql('select now()');
  let placed = 0;
  let failed = 0;
  const seen = { INTERNAL: 0, EXTERNAL: 0, SPLIT: 0, OTHER: 0 };

  async function hit(who, order) {
    const r = await who.placeOrder(order);
    placed++;
    if (!r.ok) { failed++; return r; }
    const routing = String(r.data.routing || 'OTHER');
    seen[routing] = (seen[routing] || 0) + 1;
    return r;
  }

  for (let round = 0; round < ROUNDS; round++) {
    for (const symbol of SYMBOLS) {
      const frozen = await admin.freeze(symbol);
      const mid = Number(frozen.mid);
      const below = Math.round(mid * (1 - 1 / 10000) * 1e5) / 1e5;

      await hit(A, { symbol, side: 'BUY', qty: 0.01 });
      await hit(B, { symbol, side: 'SELL', qty: 0.02, type: 'LIMIT', limit: below, strictLimit: true });
      await hit(A, { symbol, side: 'BUY', qty: 0.02 });
      await hit(B, { symbol, side: 'SELL', qty: 0.01, type: 'LIMIT', limit: below, strictLimit: true });
      await hit(A, { symbol, side: 'BUY', qty: 0.04 });
      await admin.unfreeze(symbol);
    }
  }

  await A.closeAll();
  await B.closeAll();

  const emails = "'soak.a@broker.local','soak.b@broker.local'";
  const rows = sql(
    `select o.symbol_code || '|' || coalesce(o.routing,'') || '|' || o.quantity || '|' || coalesce(o.entry_price,0) || '|' || coalesce(o.commission,0) || '|' || coalesce(o.internal_qty,0) || '|' || coalesce(o.external_qty,0) from broker_order o join trading_account a on a.id=o.trading_account_id join app_user u on u.id=a.user_id where u.email in (${emails}) and o.created_at >= '${started}' and o.status in ('FILLED','PARTIALLY_FILLED')`
  ).split('\n').filter(Boolean);

  let orders = 0;
  let commission = 0;
  let venue = 0;
  const by = {};
  for (const line of rows) {
    const [sym, routing, qty, px, comm, internal, external] = line.split('|');
    const q = Number(qty), price = Number(px), fee = Number(comm), ext = Number(external);
    const cs = contract(sym);
    const venueFee = crypto(sym) ? ext * price * cs * 0.001 : ext * 3.5;
    orders++;
    commission += fee;
    venue += venueFee;
    const key = routing || 'NONE';
    if (!by[key]) by[key] = { n: 0, commission: 0, venue: 0 };
    by[key].n++;
    by[key].commission += fee;
    by[key].venue += venueFee;
  }
  const house = commission - venue;

  sql(`update trading_account set balance = 1, borrowed_balance = 0 where id = (select a.id from trading_account a join app_user u on u.id=a.user_id where u.email='soak.c@broker.local')`);
  const creditOrder = await C.request('POST', '/api/broker/orders', {
    symbolCode: 'EURUSD', side: 'BUY', quantity: 0.01, orderType: 'MARKET', acceptLoan: true,
  }, { allowError: true });
  const before = sql(`select borrowed_balance from trading_account a join app_user u on u.id=a.user_id where u.email='soak.c@broker.local'`);
  const loanSnap = sql(`select a.borrowed_balance || '|' || a.interest_accrued_total || '|' || coalesce(a.last_interest_at::text,'') from trading_account a join app_user u on u.id=a.user_id where u.email='loan@broker.local'`);
  await admin.call('POST', '/api/admin/margin-loans/run-interest');
  if (loanSnap) {
    const [b, acc, at] = loanSnap.split('|');
    const when = at ? `'${at}'` : 'null';
    sql(`update trading_account set borrowed_balance = ${b}, interest_accrued_total = ${acc}, last_interest_at = ${when} where id = (select a.id from trading_account a join app_user u on u.id=a.user_id where u.email='loan@broker.local')`);
  }
  const after = sql(`select borrowed_balance || '|' || interest_accrued_total from trading_account a join app_user u on u.id=a.user_id where u.email='soak.c@broker.local'`);
  const debtBefore = Number(before);
  const [debtAfter, accrued] = after.split('|').map(Number);
  const day = debtAfter - debtBefore;
  const annual = debtBefore > 0 ? (day / debtBefore) * 365 : 0;
  await C.closeAll();

  const report = {
    placed, failed, responseRouting: seen,
    filledOrders: orders,
    clientCommission: round(commission),
    venueCostOnExternal: round(venue),
    houseAfterVenue: round(house),
    byRouting: Object.fromEntries(Object.entries(by).map(([k, v]) => [k, {
      n: v.n, commission: round(v.commission), venue: round(v.venue), house: round(v.commission - v.venue),
    }])),
    credit: {
      orderOk: creditOrder.ok,
      error: creditOrder.ok ? undefined : creditOrder.data,
      debtBefore: round(debtBefore),
      oneDayInterest: round(day),
      annualPercent: round(annual * 100),
      accruedTotal: round(accrued),
    },
  };
  console.log(JSON.stringify(report, null, 2));
  const bad = [];
  if (orders < 100) bad.push('fewer than 100 fills');
  if (!by.INTERNAL || by.INTERNAL.n < 1) bad.push('no internal fill');
  if (!by.EXTERNAL || by.EXTERNAL.n < 1) bad.push('no external fill');
  if (!by.SPLIT || by.SPLIT.n < 1) bad.push('no partial fill');
  if (house < -0.01) bad.push('house lost money after venue cost');
  for (const [k, v] of Object.entries(by)) {
    if (v.commission - v.venue < -0.01) bad.push(k + ' lost money');
  }
  if (!(annual > 0.0394 && annual < 0.07)) bad.push('credit annual ' + annual);
  if (bad.length) {
    console.error('SOAK FAIL: ' + bad.join('; '));
    process.exit(1);
  }
  console.log('SOAK PASS');
})().catch((e) => { console.error(e); process.exit(1); });

function round(n) { return Math.round(n * 10000) / 10000; }
