-- 6% a year, stored as the daily slice the interest job multiplies by the debt.
-- 0.06 / 365 rounded half up to 8 decimals. Only rows still on the old 0.5%/day move.
UPDATE trading_account
   SET daily_interest_rate = 0.00016438
 WHERE daily_interest_rate = 0.005;

ALTER TABLE trading_account ALTER COLUMN daily_interest_rate SET DEFAULT 0.00016438;
