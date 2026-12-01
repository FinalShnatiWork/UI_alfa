-- Demo losses had been allowed to grow past the credit line, and two seed accounts
-- still carried the old per-day VIP and risk rates. The line is the cap for new draws.
-- The next interest run replaces the daily slice with the live outside quote plus markup.

UPDATE trading_account
   SET borrowed_balance = credit_limit,
       funded_from_pool = 0,
       funded_from_external = credit_limit
 WHERE borrowed_balance > credit_limit;

UPDATE trading_account
   SET daily_interest_rate = 0.00018849
 WHERE daily_interest_rate IN (0.003, 0.007);
