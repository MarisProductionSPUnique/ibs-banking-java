ALTER TABLE ibs_loan_app.ibs_loan_application
    ADD COLUMN payout_account_id bigint REFERENCES ibs_app.ibs_account(account_id),
    ADD COLUMN quoted_annual_rate numeric(7,4) CHECK (quoted_annual_rate BETWEEN 0 AND 100),
    ADD COLUMN request_key uuid UNIQUE;

ALTER TABLE ibs_loan_app.ibs_loan_decision
    ALTER COLUMN reviewer_user_id DROP NOT NULL,
    ADD COLUMN reviewer_accesshub_id bigint CHECK (reviewer_accesshub_id > 0),
    ADD CONSTRAINT loan_decision_reviewer_required
        CHECK (reviewer_user_id IS NOT NULL OR reviewer_accesshub_id IS NOT NULL);

ALTER TABLE ibs_loan_app.ibs_loan_repayment
    ADD COLUMN source_account_id bigint REFERENCES ibs_app.ibs_account(account_id),
    ADD COLUMN principal_paid numeric(18,2) CHECK (principal_paid >= 0),
    ADD COLUMN interest_paid numeric(18,2) CHECK (interest_paid >= 0);

INSERT INTO ibs_loan_app.ibs_loan_product
    (product_code, product_name, annual_rate, min_amount, max_amount, max_months)
VALUES
    ('PERSONAL', 'Personal Loan', 12.50, 10000, 500000, 60),
    ('HOME', 'Home Loan', 8.75, 100000, 5000000, 240),
    ('VEHICLE', 'Vehicle Loan', 9.50, 25000, 1500000, 84),
    ('EDUCATION', 'Education Loan', 10.25, 25000, 2000000, 120)
ON CONFLICT (product_code) DO NOTHING;

-- The application verifies the AccessHub identity on each request. Customer
-- operations resolve ownership here from that authenticated identity.
CREATE FUNCTION ibs_loan_app.mapped_customer(p_actor bigint)
RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog
AS $$
    SELECT c.customer_id
    FROM ibs_user_app.ibs_accesshub_mapping m
    JOIN ibs_user_app.ibs_user u ON u.user_id = m.local_user_id
    JOIN ibs_app.ibs_customer c ON c.customer_id = u.customer_id
    WHERE m.accesshub_user_id = p_actor AND m.mapping_status = 'ACTIVE'
      AND u.account_status = 'ACTIVE' AND c.customer_status = 'ACTIVE'
$$;

CREATE FUNCTION ibs_loan_app.require_customer(p_actor bigint)
RETURNS bigint
LANGUAGE plpgsql STABLE SET search_path = pg_catalog
AS $$
DECLARE
    v_customer bigint := ibs_loan_app.mapped_customer(p_actor);
BEGIN
    IF v_customer IS NULL THEN
        RAISE EXCEPTION 'Active IBS customer mapping required' USING ERRCODE = '42501';
    END IF;
    RETURN v_customer;
END;
$$;

CREATE FUNCTION ibs_loan_app.verified_kyc(p_customer bigint)
RETURNS boolean
LANGUAGE sql STABLE SET search_path = pg_catalog
AS $$
    SELECT EXISTS (
        SELECT 1 FROM ibs_app.ibs_customer_kyc
        WHERE customer_id = p_customer AND verification_status = 'VERIFIED'
          AND verified_at IS NOT NULL
    )
$$;

CREATE FUNCTION ibs_loan_app.require_staff(p_actor bigint, p_role text)
RETURNS void
LANGUAGE plpgsql IMMUTABLE SET search_path = pg_catalog
AS $$
BEGIN
    IF p_actor IS NULL OR p_actor <= 0
        OR p_role IS NULL OR p_role NOT IN ('LOAN_OFFICER', 'BRANCH_MANAGER') THEN
        RAISE EXCEPTION 'Loan staff role required' USING ERRCODE = '42501';
    END IF;
END;
$$;

CREATE FUNCTION ibs_loan_app.record_event(
    p_actor bigint, p_event text, p_entity text, p_ref text)
RETURNS void
LANGUAGE sql SET search_path = pg_catalog
AS $$
    INSERT INTO ibs_audit.application_event
        (actor_accesshub_id, event_type, entity_type, entity_reference, outcome)
    VALUES (p_actor, p_event, p_entity, p_ref, 'SUCCESS')
$$;

-- All amounts use the same rounding for quotes, booked schedules and payments.
CREATE FUNCTION ibs_loan_app.amortization(
    p_amount numeric, p_annual_rate numeric, p_months integer, p_start date)
RETURNS TABLE (installment_no integer, due_date date, principal_due numeric, interest_due numeric)
LANGUAGE plpgsql IMMUTABLE SET search_path = pg_catalog
AS $$
DECLARE
    v_rate numeric := p_annual_rate / 1200;
    v_balance numeric := p_amount;
    v_emi numeric;
BEGIN
    IF v_rate = 0 THEN
        v_emi := round(p_amount / p_months, 2);
    ELSE
        v_emi := round(p_amount * v_rate / (1 - power(1 + v_rate, -p_months)), 2);
    END IF;

    FOR month_number IN 1..p_months LOOP
        installment_no := month_number;
        due_date := (p_start + make_interval(months => installment_no))::date;
        interest_due := round(v_balance * v_rate, 2);
        IF installment_no = p_months THEN
            principal_due := v_balance;
        ELSE
            principal_due := greatest(0, least(
                v_balance - (p_months - installment_no) * 0.01, v_emi - interest_due));
        END IF;
        v_balance := v_balance - principal_due;
        RETURN NEXT;
    END LOOP;
END;
$$;

CREATE FUNCTION ibs_loan_app.eligible_product(p_product bigint, p_amount numeric, p_months integer)
RETURNS ibs_loan_app.ibs_loan_product
LANGUAGE plpgsql STABLE SET search_path = pg_catalog
AS $$
DECLARE
    v_product ibs_loan_app.ibs_loan_product%ROWTYPE;
BEGIN
    SELECT * INTO v_product FROM ibs_loan_app.ibs_loan_product
    WHERE product_id = p_product AND is_active;
    IF NOT FOUND OR p_amount IS NULL OR p_amount <> round(p_amount, 2)
        OR p_amount NOT BETWEEN v_product.min_amount AND v_product.max_amount
        OR p_months IS NULL OR p_months NOT BETWEEN 1 AND v_product.max_months THEN
        RAISE EXCEPTION 'Choose an active product and check its amount and term limits' USING ERRCODE = '22023';
    END IF;
    RETURN v_product;
END;
$$;

CREATE FUNCTION ibs_loan_app.customer_summary(p_actor bigint)
RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_customer bigint := ibs_loan_app.require_customer(p_actor);
BEGIN
    RETURN jsonb_build_object(
        'kycStatus', CASE WHEN ibs_loan_app.verified_kyc(v_customer) THEN 'VERIFIED'
            ELSE coalesce((SELECT k.verification_status FROM ibs_app.ibs_customer_kyc k
                WHERE k.customer_id = v_customer AND k.document_type = 'TRAINING_LOAN'), 'NOT_SUBMITTED') END,
        'products', coalesce((SELECT jsonb_agg(to_jsonb(p) ORDER BY p.product_name)
            FROM ibs_app.list_loan_products() p), '[]'::jsonb),
        'accounts', coalesce((SELECT jsonb_agg(a.account_number ORDER BY a.account_number)
            FROM ibs_app.ibs_account a WHERE a.customer_id = v_customer AND a.account_status = 'ACTIVE'
            AND a.currency_code = 'INR' AND a.account_number LIKE 'IBS-TRAIN-%'), '[]'::jsonb),
        'applications', coalesce((SELECT jsonb_agg(to_jsonb(items) ORDER BY items.id DESC) FROM (
            SELECT a.loan_application_id AS id, a.application_reference AS reference,
                a.application_status AS status, p.product_name, a.requested_amount, a.term_months,
                a.quoted_annual_rate, a.created_at, d.remarks, l.loan_id, l.loan_number, l.loan_status
            FROM ibs_app.list_loan_applications(v_customer) a
            JOIN ibs_loan_app.ibs_loan_product p USING (product_id)
            LEFT JOIN ibs_loan_app.ibs_loan_account l USING (loan_application_id)
            LEFT JOIN LATERAL (SELECT x.remarks FROM ibs_loan_app.ibs_loan_decision x
                WHERE x.loan_application_id = a.loan_application_id ORDER BY x.decision_id DESC LIMIT 1) d ON true
        ) items), '[]'::jsonb)
    );
END;
$$;

CREATE FUNCTION ibs_loan_app.quote(p_actor bigint, p_product bigint, p_amount numeric, p_months integer)
RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_product ibs_loan_app.ibs_loan_product%ROWTYPE;
BEGIN
    PERFORM ibs_loan_app.require_customer(p_actor);
    v_product := ibs_loan_app.eligible_product(p_product, p_amount, p_months);
    RETURN (SELECT jsonb_build_object(
        'annualRate', v_product.annual_rate,
        'emi', max(principal_due + interest_due) FILTER (WHERE installment_no = 1),
        'lastEmi', max(principal_due + interest_due) FILTER (WHERE installment_no = p_months),
        'totalInterest', sum(interest_due),
        'totalRepayment', sum(principal_due + interest_due))
        FROM ibs_loan_app.amortization(p_amount, v_product.annual_rate, p_months, current_date));
END;
$$;

CREATE FUNCTION ibs_loan_app.submit_training_kyc(p_actor bigint, p_reference text)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_customer bigint := ibs_loan_app.require_customer(p_actor);
    v_id bigint;
BEGIN
    IF p_reference IS NULL OR p_reference !~ '^IBS-KYC-[A-Z0-9]{6,24}$' THEN
        RAISE EXCEPTION 'Use a fictional IBS-KYC reference' USING ERRCODE = '22023';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM ibs_app.ibs_account WHERE customer_id = v_customer
        AND account_status = 'ACTIVE' AND currency_code = 'INR' AND account_number LIKE 'IBS-TRAIN-%') THEN
        RAISE EXCEPTION 'An active IBS training account is required' USING ERRCODE = '42501';
    END IF;
    IF ibs_loan_app.verified_kyc(v_customer) THEN
        RETURN jsonb_build_object('status', 'VERIFIED');
    END IF;

    INSERT INTO ibs_app.ibs_customer_kyc AS k (customer_id, document_type, document_reference)
    VALUES (v_customer, 'TRAINING_LOAN', p_reference)
    ON CONFLICT (customer_id, document_type) DO UPDATE
    SET document_reference = excluded.document_reference, verification_status = 'PENDING', verified_at = NULL
    WHERE k.verification_status = 'REJECTED'
    RETURNING kyc_id INTO v_id;

    IF NOT FOUND THEN
        IF EXISTS (SELECT 1 FROM ibs_app.ibs_customer_kyc WHERE customer_id = v_customer
            AND document_type = 'TRAINING_LOAN' AND document_reference = p_reference
            AND verification_status = 'PENDING') THEN
            RETURN jsonb_build_object('status', 'PENDING');
        END IF;
        RAISE EXCEPTION 'A KYC request is already under review' USING ERRCODE = '55000';
    END IF;
    PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_KYC_SUBMITTED', 'TRAINING_KYC', v_id::text);
    RETURN jsonb_build_object('status', 'PENDING');
END;
$$;

CREATE FUNCTION ibs_loan_app.apply_for_loan(p_actor bigint, p_product bigint, p_amount numeric,
    p_months integer, p_account text, p_rate numeric, p_key uuid)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_customer bigint := ibs_loan_app.require_customer(p_actor);
    v_product ibs_loan_app.ibs_loan_product%ROWTYPE;
    v_app ibs_loan_app.ibs_loan_application%ROWTYPE;
    v_account bigint;
BEGIN
    IF p_key IS NULL OR p_rate IS NULL OR p_account IS NULL OR p_account NOT LIKE 'IBS-TRAIN-%' THEN
        RAISE EXCEPTION 'A quote, training payout account and request key are required' USING ERRCODE = '22023';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('loan:apply:' || p_key::text, 0));
    SELECT account_id INTO v_account FROM ibs_app.ibs_account
    WHERE customer_id = v_customer AND account_number = p_account;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Payout account unavailable' USING ERRCODE = '42501';
    END IF;

    SELECT * INTO v_app FROM ibs_loan_app.ibs_loan_application WHERE request_key = p_key;
    IF FOUND THEN
        IF (v_app.customer_id, v_app.product_id, v_app.requested_amount, v_app.term_months,
            v_app.payout_account_id, v_app.quoted_annual_rate)
            IS DISTINCT FROM (v_customer, p_product, p_amount, p_months, v_account, p_rate) THEN
            RAISE EXCEPTION 'Loan request key already used' USING ERRCODE = '23505';
        END IF;
    ELSE
        IF NOT ibs_loan_app.verified_kyc(v_customer) THEN
            RAISE EXCEPTION 'Verified KYC required' USING ERRCODE = '55000';
        END IF;
        PERFORM 1 FROM ibs_app.ibs_account WHERE account_id = v_account
            AND account_status = 'ACTIVE' AND currency_code = 'INR' FOR SHARE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Active INR payout account required' USING ERRCODE = '22023';
        END IF;
        v_product := ibs_loan_app.eligible_product(p_product, p_amount, p_months);
        IF p_rate <> v_product.annual_rate THEN
            RAISE EXCEPTION 'Loan rate has changed. Get a new quote' USING ERRCODE = '55000';
        END IF;

        INSERT INTO ibs_loan_app.ibs_loan_application (application_reference, customer_id, product_id,
            requested_amount, term_months, application_status, payout_account_id, quoted_annual_rate, request_key)
        VALUES ('LN' || replace(gen_random_uuid()::text, '-', ''), v_customer, p_product,
            p_amount, p_months, 'SUBMITTED', v_account, v_product.annual_rate, p_key)
        RETURNING * INTO v_app;
        PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_SUBMITTED', 'LOAN_APPLICATION', v_app.application_reference);
    END IF;
    RETURN jsonb_build_object('reference', v_app.application_reference, 'status', v_app.application_status);
END;
$$;

CREATE FUNCTION ibs_loan_app.withdraw_application(p_actor bigint, p_id bigint)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_app ibs_loan_app.ibs_loan_application%ROWTYPE;
BEGIN
    SELECT * INTO v_app FROM ibs_loan_app.ibs_loan_application
    WHERE loan_application_id = p_id AND customer_id = ibs_loan_app.require_customer(p_actor)
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Application unavailable' USING ERRCODE = 'P0002';
    END IF;
    IF v_app.application_status = 'CANCELLED' THEN
        RETURN jsonb_build_object('status', 'CANCELLED');
    END IF;
    IF v_app.application_status NOT IN ('SUBMITTED', 'UNDER_REVIEW') THEN
        RAISE EXCEPTION 'Only pending applications can be withdrawn' USING ERRCODE = '55000';
    END IF;

    UPDATE ibs_loan_app.ibs_loan_application SET application_status = 'CANCELLED'
    WHERE loan_application_id = p_id;
    PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_WITHDRAWN', 'LOAN_APPLICATION', v_app.application_reference);
    RETURN jsonb_build_object('status', 'CANCELLED');
END;
$$;

CREATE FUNCTION ibs_loan_app.staff_queue(p_actor bigint, p_role text)
RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $$
BEGIN
    PERFORM ibs_loan_app.require_staff(p_actor, p_role);
    RETURN jsonb_build_object(
        'kyc', coalesce((SELECT jsonb_agg(to_jsonb(items) ORDER BY items.id) FROM (
            SELECT k.kyc_id AS id, c.customer_number, c.full_name, k.document_reference AS reference
            FROM ibs_app.ibs_customer_kyc k JOIN ibs_app.ibs_customer c USING (customer_id)
            WHERE k.document_type = 'TRAINING_LOAN' AND k.verification_status = 'PENDING'
              AND c.customer_status = 'ACTIVE' AND p_role = 'LOAN_OFFICER'
            ORDER BY k.kyc_id LIMIT 100
        ) items), '[]'::jsonb),
        'applications', coalesce((SELECT jsonb_agg(to_jsonb(items) ORDER BY items.priority, items.id DESC) FROM (
            SELECT a.loan_application_id AS id, a.application_reference AS reference,
                a.application_status AS status, p.product_name, a.requested_amount, a.term_months,
                a.quoted_annual_rate, c.customer_number, c.full_name,
                d.remarks, l.loan_number, l.loan_status, a.created_at,
                CASE
                    WHEN a.application_status = 'SUBMITTED' AND p_role = 'LOAN_OFFICER' THEN 0
                    WHEN a.application_status = 'UNDER_REVIEW' AND p_role = 'BRANCH_MANAGER' THEN 0
                    WHEN a.application_status = 'APPROVED' AND l.loan_id IS NULL AND p_role = 'BRANCH_MANAGER' THEN 0
                    ELSE 1
                END AS priority
            FROM ibs_loan_app.ibs_loan_application a
            JOIN ibs_loan_app.ibs_loan_product p USING (product_id)
            JOIN ibs_app.ibs_customer c USING (customer_id)
            LEFT JOIN ibs_loan_app.ibs_loan_account l USING (loan_application_id)
            LEFT JOIN LATERAL (SELECT x.remarks FROM ibs_loan_app.ibs_loan_decision x
                WHERE x.loan_application_id = a.loan_application_id ORDER BY x.decision_id DESC LIMIT 1) d ON true
            WHERE a.payout_account_id IS NOT NULL
            ORDER BY priority, a.loan_application_id DESC LIMIT 100
        ) items), '[]'::jsonb),
        'totals', (SELECT jsonb_build_object(
            'submitted', count(*) FILTER (WHERE a.application_status = 'SUBMITTED'),
            'inReview', count(*) FILTER (WHERE a.application_status = 'UNDER_REVIEW'),
            'awaitingDisbursement', count(*) FILTER (WHERE a.application_status = 'APPROVED' AND l.loan_id IS NULL),
            'active', count(*) FILTER (WHERE l.loan_status = 'ACTIVE'),
            'rejected', count(*) FILTER (WHERE a.application_status = 'REJECTED'),
            'closed', count(*) FILTER (WHERE l.loan_status = 'CLOSED'))
            FROM ibs_loan_app.ibs_loan_application a
            LEFT JOIN ibs_loan_app.ibs_loan_account l USING (loan_application_id)
            WHERE a.payout_account_id IS NOT NULL)
    );
END;
$$;

CREATE FUNCTION ibs_loan_app.review_training_kyc(p_actor bigint, p_role text, p_id bigint,
    p_reference text, p_approved boolean)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_item ibs_app.ibs_customer_kyc%ROWTYPE;
    v_status text := CASE WHEN p_approved THEN 'VERIFIED' ELSE 'REJECTED' END;
BEGIN
    PERFORM ibs_loan_app.require_staff(p_actor, p_role);
    IF p_role <> 'LOAN_OFFICER' THEN
        RAISE EXCEPTION 'Loan officer role required' USING ERRCODE = '42501';
    END IF;
    IF p_approved IS NULL THEN
        RAISE EXCEPTION 'Choose a KYC decision' USING ERRCODE = '22023';
    END IF;
    SELECT * INTO v_item FROM ibs_app.ibs_customer_kyc
    WHERE kyc_id = p_id AND document_type = 'TRAINING_LOAN' FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'KYC request unavailable' USING ERRCODE = 'P0002';
    END IF;
    IF v_item.customer_id = ibs_loan_app.mapped_customer(p_actor) THEN
        RAISE EXCEPTION 'A different officer must review this request' USING ERRCODE = '42501';
    END IF;
    IF v_item.document_reference IS DISTINCT FROM p_reference THEN
        RAISE EXCEPTION 'KYC reference changed. Open the updated request' USING ERRCODE = '55000';
    END IF;
    IF v_item.verification_status = v_status THEN
        RETURN jsonb_build_object('status', v_status);
    END IF;
    IF v_item.verification_status <> 'PENDING' THEN
        RAISE EXCEPTION 'KYC request is no longer pending' USING ERRCODE = '55000';
    END IF;
    UPDATE ibs_app.ibs_customer_kyc
    SET verification_status = v_status, verified_at = CASE WHEN p_approved THEN clock_timestamp() END
    WHERE kyc_id = p_id;
    PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_KYC_' || v_status, 'TRAINING_KYC', p_id::text);
    RETURN jsonb_build_object('status', v_status);
END;
$$;

CREATE FUNCTION ibs_loan_app.decide_application(p_actor bigint, p_role text, p_id bigint,
    p_decision text, p_remarks text)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_app ibs_loan_app.ibs_loan_application%ROWTYPE;
    v_remarks text := nullif(btrim(p_remarks), '');
    v_status text;
BEGIN
    PERFORM ibs_loan_app.require_staff(p_actor, p_role);
    IF p_decision IS NULL OR p_decision NOT IN ('RECOMMENDED', 'APPROVED', 'REJECTED')
        OR length(v_remarks) > 300 OR (p_decision = 'REJECTED' AND v_remarks IS NULL) THEN
        RAISE EXCEPTION 'Choose a decision and enter a reason for rejection' USING ERRCODE = '22023';
    END IF;
    IF (p_decision = 'RECOMMENDED' AND p_role <> 'LOAN_OFFICER')
        OR (p_decision IN ('APPROVED', 'REJECTED') AND p_role <> 'BRANCH_MANAGER') THEN
        RAISE EXCEPTION 'Your role cannot perform this decision' USING ERRCODE = '42501';
    END IF;
    SELECT * INTO v_app FROM ibs_loan_app.ibs_loan_application
    WHERE loan_application_id = p_id AND payout_account_id IS NOT NULL FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Loan application unavailable' USING ERRCODE = 'P0002';
    END IF;
    IF v_app.customer_id = ibs_loan_app.mapped_customer(p_actor) OR (p_decision <> 'RECOMMENDED' AND EXISTS (
        SELECT 1 FROM ibs_loan_app.ibs_loan_decision WHERE loan_application_id = p_id
            AND decision = 'RECOMMENDED' AND reviewer_accesshub_id = p_actor)) THEN
        RAISE EXCEPTION 'A different staff member must review this application' USING ERRCODE = '42501';
    END IF;
    v_status := CASE WHEN p_decision = 'RECOMMENDED' THEN 'UNDER_REVIEW' ELSE p_decision END;
    IF v_app.application_status = v_status AND EXISTS (
        SELECT 1 FROM ibs_loan_app.ibs_loan_decision WHERE loan_application_id = p_id
            AND decision = p_decision AND reviewer_accesshub_id = p_actor
            AND remarks IS NOT DISTINCT FROM v_remarks) THEN
        RETURN jsonb_build_object('status', v_status);
    END IF;
    IF (p_decision = 'RECOMMENDED' AND v_app.application_status <> 'SUBMITTED')
        OR (p_decision <> 'RECOMMENDED' AND v_app.application_status <> 'UNDER_REVIEW') THEN
        RAISE EXCEPTION 'Loan application has already moved to another stage' USING ERRCODE = '55000';
    END IF;

    INSERT INTO ibs_loan_app.ibs_loan_decision (loan_application_id, reviewer_accesshub_id, decision, remarks)
    VALUES (p_id, p_actor, p_decision, v_remarks);
    UPDATE ibs_loan_app.ibs_loan_application SET application_status = v_status WHERE loan_application_id = p_id;
    PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_' || p_decision, 'LOAN_APPLICATION', v_app.application_reference);
    RETURN jsonb_build_object('status', v_status);
END;
$$;

CREATE FUNCTION ibs_loan_app.post_account_entry(
    p_account bigint, p_ref text, p_amount numeric, p_direction text, p_date date)
RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog
AS $$
BEGIN
    UPDATE ibs_app.ibs_account SET available_balance = available_balance +
        CASE WHEN p_direction = 'CREDIT' THEN p_amount ELSE -p_amount END
    WHERE account_id = p_account;
    INSERT INTO ibs_app.ibs_bank_transaction (account_id, transaction_reference,
        transaction_type, amount, direction, transaction_status, transaction_date, posted_at)
    VALUES (p_account, p_ref, CASE WHEN p_direction = 'CREDIT' THEN 'DEPOSIT' ELSE 'PAYMENT' END,
        p_amount, p_direction, 'POSTED', p_date, clock_timestamp());
    INSERT INTO ibs_app.ibs_ledger_entry (account_id, debit_amount, credit_amount)
    VALUES (p_account, CASE WHEN p_direction = 'DEBIT' THEN p_amount ELSE 0 END,
        CASE WHEN p_direction = 'CREDIT' THEN p_amount ELSE 0 END);
END;
$$;

CREATE FUNCTION ibs_loan_app.disburse(p_actor bigint, p_role text, p_id bigint)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_app ibs_loan_app.ibs_loan_application%ROWTYPE;
    v_loan ibs_loan_app.ibs_loan_account%ROWTYPE;
    v_day date := (clock_timestamp() AT TIME ZONE 'Asia/Kolkata')::date;
BEGIN
    PERFORM ibs_loan_app.require_staff(p_actor, p_role);
    IF p_role <> 'BRANCH_MANAGER' THEN
        RAISE EXCEPTION 'Branch manager role required' USING ERRCODE = '42501';
    END IF;
    SELECT * INTO v_app FROM ibs_loan_app.ibs_loan_application
    WHERE loan_application_id = p_id AND payout_account_id IS NOT NULL FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Loan application unavailable' USING ERRCODE = 'P0002';
    END IF;
    IF v_app.customer_id = ibs_loan_app.mapped_customer(p_actor) OR EXISTS (
        SELECT 1 FROM ibs_loan_app.ibs_loan_decision WHERE loan_application_id = p_id
            AND decision = 'RECOMMENDED' AND reviewer_accesshub_id = p_actor) THEN
        RAISE EXCEPTION 'A different staff member must disburse this loan' USING ERRCODE = '42501';
    END IF;
    IF v_app.application_status <> 'APPROVED' OR v_app.quoted_annual_rate IS NULL THEN
        RAISE EXCEPTION 'An approved loan with recorded terms is required' USING ERRCODE = '55000';
    END IF;
    SELECT * INTO v_loan FROM ibs_loan_app.ibs_loan_account WHERE loan_application_id = p_id;
    IF FOUND THEN
        RETURN jsonb_build_object('loanNumber', v_loan.loan_number, 'status', v_loan.loan_status);
    END IF;
    PERFORM 1 FROM ibs_app.ibs_account a JOIN ibs_app.ibs_customer c USING (customer_id)
    WHERE a.account_id = v_app.payout_account_id AND a.customer_id = v_app.customer_id
        AND a.account_status = 'ACTIVE' AND a.currency_code = 'INR' AND a.account_number LIKE 'IBS-TRAIN-%'
        AND c.customer_status = 'ACTIVE' FOR UPDATE OF a;
    IF NOT FOUND OR NOT ibs_loan_app.verified_kyc(v_app.customer_id) THEN
        RAISE EXCEPTION 'An active training payout account and verified KYC are required' USING ERRCODE = '55000';
    END IF;

    INSERT INTO ibs_loan_app.ibs_loan_account (loan_number, loan_application_id, disbursement_account_id,
        principal, outstanding_principal, annual_rate, loan_status, disbursed_at)
    VALUES ('LNA' || replace(gen_random_uuid()::text, '-', ''), p_id, v_app.payout_account_id,
        v_app.requested_amount, v_app.requested_amount, v_app.quoted_annual_rate, 'ACTIVE', clock_timestamp())
    RETURNING * INTO v_loan;

    INSERT INTO ibs_loan_app.ibs_loan_repayment_schedule (loan_id, installment_no, due_date, principal_due, interest_due)
    SELECT v_loan.loan_id, s.installment_no, s.due_date, s.principal_due, s.interest_due
    FROM ibs_loan_app.amortization(v_loan.principal, v_loan.annual_rate, v_app.term_months, v_day) s;

    PERFORM ibs_loan_app.post_account_entry(v_app.payout_account_id, v_loan.loan_number, v_loan.principal, 'CREDIT', v_day);
    PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_DISBURSED', 'LOAN_ACCOUNT', v_loan.loan_number);
    RETURN jsonb_build_object('loanNumber', v_loan.loan_number, 'status', v_loan.loan_status);
END;
$$;

CREATE FUNCTION ibs_loan_app.loan_details(p_actor bigint, p_loan bigint)
RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_customer bigint := ibs_loan_app.require_customer(p_actor);
    v_loan jsonb;
    v_day date := (current_timestamp AT TIME ZONE 'Asia/Kolkata')::date;
BEGIN
    SELECT jsonb_build_object('loanNumber', l.loan_number, 'principal', l.principal,
        'outstandingPrincipal', l.outstanding_principal, 'annualRate', l.annual_rate,
        'status', l.loan_status, 'disbursedAt', l.disbursed_at, 'productName', p.product_name)
    INTO v_loan
    FROM ibs_loan_app.ibs_loan_account l
    JOIN ibs_loan_app.ibs_loan_application a USING (loan_application_id)
    JOIN ibs_loan_app.ibs_loan_product p USING (product_id)
    WHERE l.loan_id = p_loan AND a.customer_id = v_customer;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Loan account unavailable' USING ERRCODE = 'P0002';
    END IF;
    RETURN v_loan || jsonb_build_object(
        'installments', coalesce((SELECT jsonb_agg(to_jsonb(items) ORDER BY items.installment_no) FROM (
            SELECT s.installment_no, s.due_date, s.principal_due, s.interest_due, s.amount_paid,
                s.principal_due + s.interest_due - s.amount_paid AS remaining,
                CASE WHEN s.amount_paid = s.principal_due + s.interest_due THEN 'PAID'
                     WHEN s.due_date < v_day THEN 'OVERDUE' ELSE s.installment_status END AS status
            FROM ibs_app.list_loan_installments(v_customer, p_loan) s
        ) items), '[]'::jsonb),
        'payments', coalesce((SELECT jsonb_agg(to_jsonb(items) ORDER BY items.created_at DESC) FROM (
            SELECT r.payment_reference AS reference, s.installment_no, r.amount,
                r.principal_paid, r.interest_paid, r.payment_status AS status, r.created_at
            FROM ibs_loan_app.ibs_loan_repayment r
            JOIN ibs_loan_app.ibs_loan_repayment_schedule s USING (installment_id)
            WHERE s.loan_id = p_loan ORDER BY r.repayment_id DESC LIMIT 250
        ) items), '[]'::jsonb)
    );
END;
$$;

CREATE FUNCTION ibs_loan_app.repay(p_actor bigint, p_loan bigint, p_account text, p_amount numeric, p_key uuid)
RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog
AS $$
DECLARE
    v_customer bigint := ibs_loan_app.require_customer(p_actor);
    v_loan ibs_loan_app.ibs_loan_account%ROWTYPE;
    v_account ibs_app.ibs_account%ROWTYPE;
    v_installment ibs_loan_app.ibs_loan_repayment_schedule%ROWTYPE;
    v_payment ibs_loan_app.ibs_loan_repayment%ROWTYPE;
    v_reference text := 'LNP' || replace(p_key::text, '-', '');
    v_day date := (clock_timestamp() AT TIME ZONE 'Asia/Kolkata')::date;
    v_total numeric;
    v_new_paid numeric;
    v_principal numeric;
    v_status text;
BEGIN
    IF p_key IS NULL OR p_amount IS NULL OR p_amount <= 0 OR p_amount <> round(p_amount, 2)
        OR p_account IS NULL OR p_account NOT LIKE 'IBS-TRAIN-%' THEN
        RAISE EXCEPTION 'Valid payment amount, request key and training account required' USING ERRCODE = '22023';
    END IF;
    SELECT l.* INTO v_loan FROM ibs_loan_app.ibs_loan_account l
    JOIN ibs_loan_app.ibs_loan_application a USING (loan_application_id)
    WHERE l.loan_id = p_loan AND a.customer_id = v_customer FOR UPDATE OF l;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Loan account unavailable' USING ERRCODE = 'P0002';
    END IF;
    SELECT * INTO v_account FROM ibs_app.ibs_account
    WHERE customer_id = v_customer AND account_number = p_account FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Payment account unavailable' USING ERRCODE = '42501';
    END IF;
    SELECT * INTO v_payment FROM ibs_loan_app.ibs_loan_repayment WHERE payment_reference = v_reference;
    IF FOUND THEN
        IF v_payment.amount <> p_amount OR v_payment.source_account_id IS DISTINCT FROM v_account.account_id
            OR NOT EXISTS (SELECT 1 FROM ibs_loan_app.ibs_loan_repayment_schedule
                WHERE installment_id = v_payment.installment_id AND loan_id = p_loan) THEN
            RAISE EXCEPTION 'Payment request key already used' USING ERRCODE = '23505';
        END IF;
        RETURN jsonb_build_object('reference', v_reference, 'status', v_payment.payment_status, 'loanStatus', v_loan.loan_status);
    END IF;
    IF v_loan.loan_status <> 'ACTIVE' OR v_account.account_status <> 'ACTIVE' OR v_account.currency_code <> 'INR' THEN
        RAISE EXCEPTION 'Loan or payment account is no longer active' USING ERRCODE = '55000';
    END IF;
    SELECT * INTO v_installment FROM ibs_loan_app.ibs_loan_repayment_schedule
    WHERE loan_id = p_loan AND amount_paid < principal_due + interest_due
    ORDER BY installment_no LIMIT 1 FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'No installment is payable' USING ERRCODE = '55000';
    END IF;

    v_total := v_installment.principal_due + v_installment.interest_due;
    v_new_paid := v_installment.amount_paid + p_amount;
    IF v_new_paid > v_total OR p_amount > v_account.available_balance THEN
        RAISE EXCEPTION 'Check the installment balance and the available account balance' USING ERRCODE = '22023';
    END IF;
    v_principal := greatest(v_new_paid - v_installment.interest_due, 0)
        - greatest(v_installment.amount_paid - v_installment.interest_due, 0);
    INSERT INTO ibs_loan_app.ibs_loan_repayment (installment_id, payment_reference, amount,
        payment_status, source_account_id, principal_paid, interest_paid)
    VALUES (v_installment.installment_id, v_reference, p_amount, 'POSTED',
        v_account.account_id, v_principal, p_amount - v_principal);

    UPDATE ibs_loan_app.ibs_loan_repayment_schedule
    SET amount_paid = v_new_paid, installment_status = CASE WHEN v_new_paid = v_total THEN 'PAID' ELSE 'PARTIAL' END
    WHERE installment_id = v_installment.installment_id;
    UPDATE ibs_loan_app.ibs_loan_account
    SET outstanding_principal = outstanding_principal - v_principal,
        loan_status = CASE WHEN outstanding_principal = v_principal AND NOT EXISTS (
            SELECT 1 FROM ibs_loan_app.ibs_loan_repayment_schedule
            WHERE loan_id = p_loan AND amount_paid < principal_due + interest_due
        ) THEN 'CLOSED' ELSE loan_status END
    WHERE loan_id = p_loan RETURNING loan_status INTO v_status;

    PERFORM ibs_loan_app.post_account_entry(v_account.account_id, v_reference, p_amount, 'DEBIT', v_day);
    PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_REPAID', 'LOAN_PAYMENT', v_reference);
    IF v_status = 'CLOSED' THEN
        PERFORM ibs_loan_app.record_event(p_actor, 'LOAN_CLOSED', 'LOAN_ACCOUNT', v_loan.loan_number);
    END IF;
    RETURN jsonb_build_object('reference', v_reference, 'status', 'POSTED', 'loanStatus', v_status);
END;
$$;

REVOKE ALL ON ALL FUNCTIONS IN SCHEMA ibs_loan_app FROM PUBLIC, anon, authenticated, service_role;
GRANT USAGE ON SCHEMA ibs_loan_app TO ibs_customer_accounts_login;
GRANT EXECUTE ON FUNCTION
    ibs_loan_app.customer_summary(bigint),
    ibs_loan_app.quote(bigint, bigint, numeric, integer),
    ibs_loan_app.submit_training_kyc(bigint, text),
    ibs_loan_app.apply_for_loan(bigint, bigint, numeric, integer, text, numeric, uuid),
    ibs_loan_app.withdraw_application(bigint, bigint),
    ibs_loan_app.staff_queue(bigint, text),
    ibs_loan_app.review_training_kyc(bigint, text, bigint, text, boolean),
    ibs_loan_app.decide_application(bigint, text, bigint, text, text),
    ibs_loan_app.disburse(bigint, text, bigint),
    ibs_loan_app.loan_details(bigint, bigint),
    ibs_loan_app.repay(bigint, bigint, text, numeric, uuid)
TO ibs_customer_accounts_login;
