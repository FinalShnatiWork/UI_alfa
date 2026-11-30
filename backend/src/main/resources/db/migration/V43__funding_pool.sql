-- House funding: client price follows the published dollar borrowing rate plus a markup.
-- Idle client cash is not moved. Only a share of it may back new loans.

ALTER TABLE trading_account ADD COLUMN funded_from_pool NUMERIC(18, 8) NOT NULL DEFAULT 0;
ALTER TABLE trading_account ADD COLUMN funded_from_external NUMERIC(18, 8) NOT NULL DEFAULT 0;
ALTER TABLE trading_account ADD COLUMN debt_locked BOOLEAN NOT NULL DEFAULT FALSE;

-- Debt that already existed was never drawn from today's idle cash, so it counts as external.
UPDATE trading_account
   SET funded_from_external = borrowed_balance
 WHERE borrowed_balance > 0;

ALTER TABLE margin_loan_ledger ADD COLUMN pool_amount NUMERIC(18, 8) NOT NULL DEFAULT 0;
ALTER TABLE margin_loan_ledger ADD COLUMN external_amount NUMERIC(18, 8) NOT NULL DEFAULT 0;

CREATE TABLE funding_policy (
  id INTEGER PRIMARY KEY,
  markup NUMERIC(18, 8) NOT NULL,
  idle_lend_share NUMERIC(18, 8) NOT NULL,
  external_day_count INTEGER NOT NULL,
  client_day_count INTEGER NOT NULL,
  quote_max_age_hours INTEGER NOT NULL
);

INSERT INTO funding_policy (id, markup, idle_lend_share, external_day_count, client_day_count, quote_max_age_hours)
VALUES (1, 0.01500000, 0.50000000, 360, 365, 72);

-- IBKR Pro USD tiers copied from the public rate page on 2026-11-27.
-- `tier_to` is exclusive. The large-loan floor and the 1% surcharge are not applied.
CREATE TABLE funding_tier (
  id BIGSERIAL PRIMARY KEY,
  currency VARCHAR(8) NOT NULL,
  tier_from NUMERIC(18, 2) NOT NULL,
  tier_to NUMERIC(18, 2),
  spread NUMERIC(18, 8) NOT NULL,
  source_url VARCHAR(255) NOT NULL,
  copied_on DATE NOT NULL
);

INSERT INTO funding_tier (currency, tier_from, tier_to, spread, source_url, copied_on) VALUES
  ('USD', 0, 100000, 0.01500000, 'https://www.interactivebrokers.com/en/trading/margin-rates.php', DATE '2026-11-27'),
  ('USD', 100000, 1000000, 0.01000000, 'https://www.interactivebrokers.com/en/trading/margin-rates.php', DATE '2026-11-27'),
  ('USD', 1000000, 50000000, 0.00750000, 'https://www.interactivebrokers.com/en/trading/margin-rates.php', DATE '2026-11-27'),
  ('USD', 50000000, 250000000, 0.00500000, 'https://www.interactivebrokers.com/en/trading/margin-rates.php', DATE '2026-11-27'),
  ('USD', 250000000, NULL, 0.00500000, 'https://www.interactivebrokers.com/en/trading/margin-rates.php', DATE '2026-11-27');

CREATE TABLE funding_rate_observation (
  id BIGSERIAL PRIMARY KEY,
  currency VARCHAR(8) NOT NULL,
  benchmark NUMERIC(18, 8) NOT NULL,
  benchmark_date VARCHAR(16) NOT NULL,
  fetched_at TIMESTAMP NOT NULL,
  source_url VARCHAR(255) NOT NULL,
  raw_payload TEXT
);

-- Published USD benchmark on 2026-11-27. A later fetch appends a newer row; this one is only the floor.
INSERT INTO funding_rate_observation (currency, benchmark, benchmark_date, fetched_at, source_url, raw_payload)
VALUES (
  'USD',
  0.03880000,
  '20261127',
  TIMESTAMP '2026-11-27 00:00:00',
  'https://www.interactivebrokers.com/webrest/interests/benchmarks/llc',
  '[{"id":"USD","updated":20261127,"value":3.88}]'
);

CREATE TABLE funding_book (
  id INTEGER PRIMARY KEY,
  interest_expense_total NUMERIC(18, 8) NOT NULL,
  last_expense_at TIMESTAMP
);

INSERT INTO funding_book (id, interest_expense_total) VALUES (1, 0);
