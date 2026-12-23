ALTER TABLE money_statement_rows DROP CONSTRAINT money_statement_rows_time_precision_check;
ALTER TABLE money_statement_rows ADD CONSTRAINT money_statement_rows_time_precision_check
  CHECK (time_precision IN ('SECOND','MINUTE','DAY'));
