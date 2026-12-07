SET LOCAL lock_timeout = '5s';
CREATE SCHEMA ibs_loan_app;
REVOKE ALL ON SCHEMA ibs_loan_app FROM PUBLIC, anon, authenticated, service_role;

-- Move the existing tables in place so data, keys, triggers and privileges carry over.
ALTER TABLE ibs_app.ibs_loan_account SET SCHEMA ibs_loan_app;
ALTER TABLE ibs_app.ibs_loan_application SET SCHEMA ibs_loan_app;
ALTER TABLE ibs_app.ibs_loan_decision SET SCHEMA ibs_loan_app;
ALTER TABLE ibs_app.ibs_loan_product SET SCHEMA ibs_loan_app;
ALTER TABLE ibs_app.ibs_loan_repayment SET SCHEMA ibs_loan_app;
ALTER TABLE ibs_app.ibs_loan_repayment_schedule SET SCHEMA ibs_loan_app;

-- Keep existing function names usable with the relocated table types and bodies.
CREATE OR REPLACE FUNCTION ibs_app.list_loan_accounts(p_customer bigint)
 RETURNS SETOF ibs_loan_app.ibs_loan_account
 LANGUAGE sql
 STABLE
 SET search_path TO 'pg_catalog'
AS $function$ SELECT a.* FROM ibs_loan_app.ibs_loan_account a JOIN ibs_loan_app.ibs_loan_application l USING(loan_application_id) JOIN ibs_app.ibs_customer c USING(customer_id) WHERE l.customer_id=p_customer AND c.customer_status='ACTIVE' ORDER BY a.loan_id DESC LIMIT 100 $function$;

CREATE OR REPLACE FUNCTION ibs_app.list_loan_applications(p_customer bigint)
 RETURNS SETOF ibs_loan_app.ibs_loan_application
 LANGUAGE sql
 STABLE
 SET search_path TO 'pg_catalog'
AS $function$ SELECT l.* FROM ibs_loan_app.ibs_loan_application l JOIN ibs_app.ibs_customer c USING(customer_id) WHERE l.customer_id=p_customer AND c.customer_status='ACTIVE' ORDER BY l.loan_application_id DESC LIMIT 100 $function$;

CREATE OR REPLACE FUNCTION ibs_app.list_loan_installments(p_customer bigint, p_loan bigint)
 RETURNS SETOF ibs_loan_app.ibs_loan_repayment_schedule
 LANGUAGE sql
 STABLE
 SET search_path TO 'pg_catalog'
AS $function$ SELECT s.* FROM ibs_loan_app.ibs_loan_repayment_schedule s JOIN ibs_loan_app.ibs_loan_account a USING(loan_id) JOIN ibs_loan_app.ibs_loan_application l USING(loan_application_id) JOIN ibs_app.ibs_customer c USING(customer_id) WHERE s.loan_id=p_loan AND l.customer_id=p_customer AND c.customer_status='ACTIVE' ORDER BY s.installment_no $function$;

CREATE OR REPLACE FUNCTION ibs_app.list_loan_products()
 RETURNS SETOF ibs_loan_app.ibs_loan_product
 LANGUAGE sql
 STABLE
 SET search_path TO 'pg_catalog'
AS $function$ SELECT p.* FROM ibs_loan_app.ibs_loan_product p WHERE p.is_active ORDER BY p.product_code $function$;

CREATE OR REPLACE FUNCTION ibs_app.submit_loan_application(p_customer bigint, p_product bigint, p_amount numeric, p_months integer)
 RETURNS bigint
 LANGUAGE plpgsql
 SET search_path TO 'pg_catalog'
AS $function$
DECLARE v_product ibs_loan_app.ibs_loan_product%ROWTYPE; v_id bigint; BEGIN
IF p_amount IS NULL OR p_amount<=0 OR p_amount<>round(p_amount,2) OR p_months IS NULL OR p_months<1 THEN RAISE EXCEPTION 'Invalid loan input' USING ERRCODE='22023'; END IF;
PERFORM 1 FROM ibs_app.ibs_customer WHERE customer_id=p_customer AND customer_status='ACTIVE' FOR SHARE;
IF NOT FOUND THEN RAISE EXCEPTION 'Customer unavailable' USING ERRCODE='42501'; END IF;
PERFORM 1 FROM ibs_app.ibs_customer_kyc WHERE customer_id=p_customer AND verification_status='VERIFIED' AND verified_at IS NOT NULL FOR SHARE;
IF NOT FOUND THEN RAISE EXCEPTION 'Verified KYC required' USING ERRCODE='22023'; END IF;
SELECT * INTO v_product FROM ibs_loan_app.ibs_loan_product WHERE product_id=p_product AND is_active FOR SHARE;
IF NOT FOUND OR p_amount NOT BETWEEN v_product.min_amount AND v_product.max_amount OR p_months>v_product.max_months THEN RAISE EXCEPTION 'Loan product or limits unavailable' USING ERRCODE='22023'; END IF;
INSERT INTO ibs_loan_app.ibs_loan_application(application_reference,customer_id,product_id,requested_amount,term_months,application_status) VALUES('PGLN'||replace(gen_random_uuid()::text,'-',''),p_customer,p_product,p_amount,p_months,'SUBMITTED') RETURNING loan_application_id INTO v_id;
RETURN v_id; END $function$;
