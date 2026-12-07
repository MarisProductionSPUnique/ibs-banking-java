-- Run on a disposable PostgreSQL instance with IBS base schema and both loan migrations.
BEGIN;
DO $$
DECLARE
    v_ticket text := substr(replace(gen_random_uuid()::text, '-', ''), 1, 12);
    v_owner bigint := 900000000001;
    v_other bigint := 900000000002;
    v_officer bigint := 900000000003;
    v_manager bigint := 900000000004;
    v_customer bigint;
    v_other_customer bigint;
    v_branch bigint;
    v_type bigint;
    v_account bigint;
    v_number text := 'IBS-TRAIN-' || v_ticket;
    v_product ibs_loan_app.ibs_loan_product%ROWTYPE;
    v_key uuid := gen_random_uuid();
    v_pay_key uuid := gen_random_uuid();
    v_created jsonb;
    v_created_again jsonb;
    v_id bigint;
    v_kyc bigint;
    v_loan bigint;
    v_due numeric;
    v_paid numeric;
    v_result jsonb;
    v_installment record;
BEGIN
    INSERT INTO ibs_app.ibs_customer (customer_number, full_name)
    VALUES ('LOAN-QA-' || v_ticket, 'Loan Demo Customer') RETURNING customer_id INTO v_customer;
    INSERT INTO ibs_app.ibs_customer (customer_number, full_name)
    VALUES ('LOAN-QB-' || v_ticket, 'Other Demo Customer') RETURNING customer_id INTO v_other_customer;
    INSERT INTO ibs_user_app.ibs_user (customer_id, username)
    VALUES (v_customer, v_ticket || '-customer'), (v_other_customer, v_ticket || '-other');
    INSERT INTO ibs_user_app.ibs_accesshub_mapping (accesshub_user_id, local_user_id)
    SELECT CASE WHEN customer_id = v_customer THEN v_owner ELSE v_other END, user_id
    FROM ibs_user_app.ibs_user WHERE customer_id IN (v_customer, v_other_customer);

    INSERT INTO ibs_app.ibs_branch (branch_code, branch_name, ifsc_code)
    VALUES ('LOAN-' || v_ticket, 'Loan Training Branch', 'TSTX0' || upper(substr(v_ticket, 1, 6)))
    RETURNING branch_id INTO v_branch;
    INSERT INTO ibs_app.ibs_account_type (type_code, type_name)
    VALUES ('LOAN-' || v_ticket, 'Loan Training Account') RETURNING account_type_id INTO v_type;
    INSERT INTO ibs_app.ibs_account (customer_id, account_number, branch_id, account_type_id, available_balance)
    VALUES (v_customer, v_number, v_branch, v_type, 100000)
    RETURNING account_id INTO v_account;

    SELECT * INTO STRICT v_product FROM ibs_loan_app.ibs_loan_product WHERE product_code = 'PERSONAL';
    v_result := ibs_loan_app.quote(v_owner, v_product.product_id, 12000, 3);
    ASSERT (v_result->>'emi')::numeric > 4000;
    ASSERT (v_result->>'totalRepayment')::numeric - 12000 = (v_result->>'totalInterest')::numeric;
    ASSERT (SELECT sum(principal_due) FROM ibs_loan_app.amortization(12000, 0, 3, '2027-01-31')) = 12000;
    ASSERT (SELECT due_date FROM ibs_loan_app.amortization(12000, 0, 3, '2027-01-31') WHERE installment_no = 1)
        = '2027-02-28'::date;
    ASSERT (SELECT due_date FROM ibs_loan_app.amortization(12000, 0, 3, '2027-01-31') WHERE installment_no = 2)
        = '2027-03-31'::date;

    BEGIN
        PERFORM ibs_loan_app.apply_for_loan(v_owner, v_product.product_id, 12000, 3, v_number, v_product.annual_rate, v_key);
        RAISE EXCEPTION 'An unverified customer was able to apply';
    EXCEPTION WHEN object_not_in_prerequisite_state THEN NULL;
    END;
    ASSERT ibs_loan_app.submit_training_kyc(v_owner, 'IBS-KYC-' || upper(v_ticket))->>'status' = 'PENDING';
    SELECT kyc_id INTO STRICT v_kyc FROM ibs_app.ibs_customer_kyc WHERE customer_id = v_customer;
    BEGIN
        PERFORM ibs_loan_app.review_training_kyc(v_manager, 'BRANCH_MANAGER', v_kyc, 'IBS-KYC-' || upper(v_ticket), true);
        RAISE EXCEPTION 'Branch manager could review officer KYC';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    BEGIN
        PERFORM ibs_loan_app.review_training_kyc(v_officer, 'LOAN_OFFICER', v_kyc, 'IBS-KYC-STALE1', true);
        RAISE EXCEPTION 'An outdated KYC reference was accepted';
    EXCEPTION WHEN object_not_in_prerequisite_state THEN NULL;
    END;
    ASSERT ibs_loan_app.review_training_kyc(v_officer, 'LOAN_OFFICER', v_kyc,
        'IBS-KYC-' || upper(v_ticket), true)->>'status' = 'VERIFIED';

    v_created := ibs_loan_app.apply_for_loan(v_owner, v_product.product_id, 12000, 3, v_number, v_product.annual_rate, v_key);
    v_created_again := ibs_loan_app.apply_for_loan(v_owner, v_product.product_id, 12000, 3, v_number, v_product.annual_rate, v_key);
    ASSERT v_created = v_created_again;
    SELECT loan_application_id INTO STRICT v_id FROM ibs_loan_app.ibs_loan_application WHERE request_key = v_key;
    ASSERT jsonb_array_length(ibs_loan_app.customer_summary(v_other)->'applications') = 0;
    BEGIN
        PERFORM ibs_loan_app.withdraw_application(v_other, v_id);
        RAISE EXCEPTION 'Another customer could withdraw the application';
    EXCEPTION WHEN no_data_found THEN NULL;
    END;
    BEGIN
        PERFORM ibs_loan_app.disburse(v_manager, 'BRANCH_MANAGER', v_id);
        RAISE EXCEPTION 'A pending loan could be disbursed';
    EXCEPTION WHEN object_not_in_prerequisite_state THEN NULL;
    END;

    ASSERT ibs_loan_app.decide_application(v_officer, 'LOAN_OFFICER', v_id, 'RECOMMENDED', 'Reviewed')->>'status' = 'UNDER_REVIEW';
    BEGIN
        PERFORM ibs_loan_app.decide_application(v_officer, 'BRANCH_MANAGER', v_id, 'APPROVED', null);
        RAISE EXCEPTION 'The same reviewer could approve their recommendation';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    ASSERT ibs_loan_app.decide_application(v_manager, 'BRANCH_MANAGER', v_id, 'APPROVED', 'Approved')->>'status' = 'APPROVED';
    v_result := ibs_loan_app.disburse(v_manager, 'BRANCH_MANAGER', v_id);
    ASSERT v_result = ibs_loan_app.disburse(v_manager, 'BRANCH_MANAGER', v_id);
    SELECT loan_id INTO STRICT v_loan FROM ibs_loan_app.ibs_loan_account WHERE loan_application_id = v_id;
    ASSERT (SELECT available_balance FROM ibs_app.ibs_account WHERE account_id = v_account) = 112000;
    ASSERT (SELECT count(*) FROM ibs_app.ibs_bank_transaction WHERE account_id = v_account AND direction = 'CREDIT') = 1;
    ASSERT (SELECT count(*) FROM ibs_loan_app.ibs_loan_repayment_schedule WHERE loan_id = v_loan) = 3;
    ASSERT (SELECT sum(principal_due) FROM ibs_loan_app.ibs_loan_repayment_schedule WHERE loan_id = v_loan) = 12000;
    BEGIN
        PERFORM ibs_loan_app.loan_details(v_other, v_loan);
        RAISE EXCEPTION 'Another customer could view the loan';
    EXCEPTION WHEN no_data_found THEN NULL;
    END;

    v_result := ibs_loan_app.repay(v_owner, v_loan, v_number, 50, v_pay_key);
    ASSERT v_result = ibs_loan_app.repay(v_owner, v_loan, v_number, 50, v_pay_key);
    ASSERT (SELECT available_balance FROM ibs_app.ibs_account WHERE account_id = v_account) = 111950;
    ASSERT (SELECT outstanding_principal FROM ibs_loan_app.ibs_loan_account WHERE loan_id = v_loan) = 12000;
    BEGIN
        PERFORM ibs_loan_app.repay(v_owner, v_loan, v_number, 40000, gen_random_uuid());
        RAISE EXCEPTION 'Overpaying an installment was accepted';
    EXCEPTION WHEN invalid_parameter_value THEN NULL;
    END;
    FOR v_installment IN SELECT * FROM ibs_loan_app.ibs_loan_repayment_schedule
        WHERE loan_id = v_loan ORDER BY installment_no LOOP
        v_due := v_installment.principal_due + v_installment.interest_due - v_installment.amount_paid;
        v_result := ibs_loan_app.repay(v_owner, v_loan, v_number, v_due, gen_random_uuid());
    END LOOP;
    ASSERT v_result->>'loanStatus' = 'CLOSED';
    ASSERT (ibs_loan_app.loan_details(v_owner, v_loan)->>'outstandingPrincipal')::numeric = 0;
    ASSERT (SELECT count(*) FROM ibs_app.ibs_ledger_entry WHERE account_id = v_account) = 5;
    SELECT sum(amount) INTO v_paid FROM ibs_app.ibs_bank_transaction
    WHERE account_id = v_account AND direction = 'DEBIT';
    ASSERT (SELECT available_balance FROM ibs_app.ibs_account WHERE account_id = v_account) = 112000 - v_paid;
    ASSERT (SELECT count(*) FROM ibs_audit.application_event
        WHERE event_type = 'LOAN_CLOSED' AND actor_accesshub_id = v_owner) = 1;
    ASSERT NOT has_table_privilege('ibs_customer_accounts_login', 'ibs_loan_app.ibs_loan_account', 'SELECT');
    ASSERT NOT has_schema_privilege('anon', 'ibs_loan_app', 'USAGE');
    ASSERT has_function_privilege('ibs_customer_accounts_login', 'ibs_loan_app.customer_summary(bigint)', 'EXECUTE');

    v_created := ibs_loan_app.apply_for_loan(v_owner, v_product.product_id, 12000, 3, v_number,
        v_product.annual_rate, gen_random_uuid());
    SELECT loan_application_id INTO STRICT v_id FROM ibs_loan_app.ibs_loan_application
    WHERE application_reference = v_created->>'reference';
    ASSERT ibs_loan_app.withdraw_application(v_owner, v_id)->>'status' = 'CANCELLED';

    v_created := ibs_loan_app.apply_for_loan(v_owner, v_product.product_id, 12000, 3, v_number,
        v_product.annual_rate, gen_random_uuid());
    SELECT loan_application_id INTO STRICT v_id FROM ibs_loan_app.ibs_loan_application
    WHERE application_reference = v_created->>'reference';
    PERFORM ibs_loan_app.decide_application(v_officer, 'LOAN_OFFICER', v_id, 'RECOMMENDED', null);
    ASSERT ibs_loan_app.decide_application(v_manager, 'BRANCH_MANAGER', v_id, 'REJECTED', 'Training scenario')->>'status'
        = 'REJECTED';
    RAISE NOTICE 'Loan lifecycle and rejected paths passed';
END;
$$;
ROLLBACK;
