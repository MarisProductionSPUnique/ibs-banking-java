const byId = id => document.getElementById(id);
const applicationForm = byId('application-form');
const paymentForm = byId('payment-form');
const staffLogin = byId('staff-login');
const decisionForm = byId('decision-form');
const formatMoney = new Intl.NumberFormat('en-IN', {style: 'currency', currency: 'INR'});
const money = value => value == null ? '—' : formatMoney.format(value);
const readable = value => ({
    NOT_SUBMITTED: 'Awaiting submission', UNDER_REVIEW: 'Under review',
    CANCELLED: 'Withdrawn', LOAN_OFFICER: 'Loan officer', BRANCH_MANAGER: 'Branch manager'
}[value] ?? String(value ?? '—').toLowerCase().replace(/^./, char => char.toUpperCase()));
const formatDate = new Intl.DateTimeFormat('en-IN', {dateStyle: 'medium', timeZone: 'Asia/Kolkata'});
const date = value => value ? formatDate.format(new Date(value)) : '—';

let mode, staffRole, summary, currentQuote, currentLoan, decisionId, queue;
let inFlight = false;
let applicationKey = null;
let paymentKey = null;

function element(tag, value, className) {
    const node = document.createElement(tag);
    if (value != null) node.textContent = value;
    if (className) node.className = className;
    return node;
}

function notice(text, isError = false) {
    byId('notice').textContent = text;
    byId('notice').dataset.error = isError;
}

async function api(path, payload) {
    const options = {cache: 'no-store'};
    if (payload !== undefined) {
        options.method = 'POST';
        options.headers = {'Content-Type': 'application/json', 'X-IBS-Client': 'IBS-DEMO'};
        options.body = JSON.stringify(payload);
    }
    const response = await fetch('/api/' + path, options);
    const data = await response.json().catch(() => ({}));
    if (!response.ok) {
        const message = data.message || ({
            400: 'Check the entered values.',
            401: 'Sign in with an approved AccessHub role.',
            403: 'Your AccessHub role cannot perform this action.',
            429: 'Too many login attempts. Try again later.',
            503: 'The loan service is temporarily unavailable.'
        })[response.status] || 'Request failed (HTTP ' + response.status + ').';
        const error = new Error(message);
        error.status = response.status;
        throw error;
    }
    return data;
}

async function run(button, task, pending = 'Loading…') {
    if (inFlight) return;
    inFlight = true;
    if (button) button.disabled = true;
    notice(pending);
    try {
        notice(await task() || '');
    } catch (error) {
        if (error.status === 401 && (mode === 'CUSTOMER' || mode === 'STAFF')) {
            clearSession();
            displayMode('SIGNED_OUT');
        }
        notice(error.message, true);
    } finally {
        inFlight = false;
        if (button) button.disabled = false;
        updateApplicationButton();
    }
}

function action(label, onClick) {
    const button = element('button', label, 'secondary');
    button.type = 'button';
    button.onclick = () => onClick(button);
    return button;
}

function actions(...buttons) {
    const container = element('div', null, 'actions');
    container.append(...buttons);
    return container;
}

function status(value) {
    const node = element('span', readable(value), 'status');
    if (['ACTIVE', 'APPROVED', 'VERIFIED', 'PAID', 'CLOSED', 'POSTED'].includes(value)) node.dataset.tone = 'good';
    if (['REJECTED', 'OVERDUE', 'FAILED', 'DEFAULTED'].includes(value)) node.dataset.tone = 'bad';
    return node;
}

function metrics(id, values) {
    byId(id).replaceChildren(...Object.entries(values).map(([name, value]) => {
        const item = element('div');
        item.append(element('dt', name), element('dd', value));
        return item;
    }));
}

function table(id, columns, rows, emptyMessage) {
    const container = byId(id);
    if (!rows.length) {
        container.replaceChildren(element('p', emptyMessage, 'empty'));
        return;
    }
    const grid = element('table');
    const headings = grid.createTHead().insertRow();
    for (const column of columns) {
        const heading = element('th', column);
        heading.scope = 'col';
        headings.append(heading);
    }
    const body = grid.createTBody();
    for (const row of rows) {
        const line = body.insertRow();
        for (const cell of row) {
            const td = line.insertCell();
            td.append(cell instanceof Node ? cell : document.createTextNode(String(cell ?? '—')));
        }
    }
    container.replaceChildren(grid);
}

function selectOptions(select, pairs, placeholder) {
    const prior = select.value;
    const options = pairs.map(([value, text]) => new Option(text, value));
    if (placeholder) options.unshift(new Option(placeholder, ''));
    select.replaceChildren(...options);
    if (options.some(option => option.value === prior)) select.value = prior;
}

function downloadCsv(filename, headers, rows) {
    const escapeCell = value => {
        let text = String(value ?? '');
        if (typeof value !== 'number' && /^[=+\-@\t\r]/.test(text)) text = "'" + text;
        return '"' + text.replaceAll('"', '""') + '"';
    };
    const csv = [headers, ...rows].map(row => row.map(escapeCell).join(',')).join('\r\n');
    const url = URL.createObjectURL(new Blob([csv], {type: 'text/csv;charset=utf-8'}));
    const link = element('a');
    link.href = url;
    link.download = filename;
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function displayMode(nextMode, role) {
    mode = nextMode;
    staffRole = role;
    byId('entry').hidden = mode === 'CUSTOMER' || mode === 'STAFF';
    byId('customer').hidden = mode !== 'CUSTOMER';
    byId('staff').hidden = mode !== 'STAFF';
    byId('sign-out').hidden = mode === 'SIGNED_OUT';
    byId('refresh-page').hidden = mode !== 'CUSTOMER' && mode !== 'STAFF';
    byId('entry-note').textContent = mode === 'ORACLE'
        ? 'Sign in with Supabase from the IBS dashboard to use Loans.'
        : 'Customers sign in from the IBS dashboard using Supabase.';
    if (mode === 'STAFF') byId('staff-heading').textContent = readable(staffRole) + ' workspace';
}

function clearSession() {
    summary = null;
    queue = null;
    decisionId = null;
    currentLoan = null;
    paymentKey = null;
    clearQuote();
    staffLogin.reset();
    applicationForm.reset();
    paymentForm.reset();
    decisionForm.reset();
    byId('kyc-form').reset();
    byId('loan-details').hidden = true;
    decisionForm.hidden = true;
    for (const id of ['applications', 'kyc-queue', 'staff-applications', 'installments', 'payments',
        'loan-balances', 'staff-totals', 'quote-result']) byId(id).replaceChildren();
}

function clearQuote() {
    currentQuote = null;
    applicationKey = null;
    byId('quote-result').replaceChildren();
    updateApplicationButton();
}

function updateApplicationButton() {
    byId('submit-application').disabled = inFlight || !currentQuote
        || summary?.kycStatus !== 'VERIFIED' || !applicationForm.elements.account.value;
}

function applicationValues() {
    return {
        productId: Number(applicationForm.elements.productId.value),
        amount: applicationForm.elements.amount.value,
        months: Number(applicationForm.elements.months.value)
    };
}

function showProductLimits() {
    const product = summary?.products.find(item => item.product_id === Number(applicationForm.elements.productId.value));
    byId('product-limits').textContent = product
        ? money(product.min_amount) + ' to ' + money(product.max_amount) + ' · Up to ' + product.max_months + ' months'
        : 'Select a product to see its limits.';
    if (product) {
        applicationForm.elements.amount.min = product.min_amount;
        applicationForm.elements.amount.max = product.max_amount;
        applicationForm.elements.months.max = product.max_months;
    } else {
        applicationForm.elements.amount.min = '0.01';
        applicationForm.elements.amount.removeAttribute('max');
        applicationForm.elements.months.removeAttribute('max');
    }
}

async function refreshCustomer() {
    summary = await api('loans/summary');
    selectOptions(applicationForm.elements.productId, summary.products.map(p => [p.product_id, p.product_name]), 'Select a product');
    selectOptions(applicationForm.elements.account, summary.accounts.map(account => [account, account]), 'Select a training account');
    selectOptions(paymentForm.elements.account, summary.accounts.map(account => [account, account]), 'Select a training account');
    showProductLimits();
    byId('kyc-status').replaceChildren(status(summary.kycStatus));
    byId('kyc-help').textContent = !summary.accounts.length ? 'An active IBS training account is required.'
        : ({
            VERIFIED: 'You can submit a loan application.',
            PENDING: 'A loan officer will review your request.',
            REJECTED: 'Submit a new fictional reference for review.'
        })[summary.kycStatus] || 'Submit a fictional reference before applying. Use training data only.';
    byId('kyc-form').hidden = !summary.accounts.length || ['PENDING', 'VERIFIED'].includes(summary.kycStatus);
    table('applications', ['Application', 'Loan', 'Amount and term', 'Status', 'Latest remarks', 'Actions'],
        summary.applications.map(item => {
            const buttons = [];
            if (item.loan_id) {
                buttons.push(action('View loan', button => run(button, () => openLoan(item.loan_id))));
            } else if (['SUBMITTED', 'UNDER_REVIEW'].includes(item.status)) {
                buttons.push(action('Withdraw', button => {
                    if (!confirm('Withdraw application ' + item.reference + '?')) return;
                    void run(button, async () => {
                        await api('loans/applications/' + item.id + '/withdraw', {});
                        await refreshCustomer();
                        return 'Application withdrawn.';
                    }, 'Withdrawing application…');
                }));
            }
            return [item.reference, item.product_name, money(item.requested_amount) + ' · ' + item.term_months + ' months',
                status(item.loan_status || item.status), item.remarks, actions(...buttons)];
        }), 'No loan applications yet.');
    updateApplicationButton();
}

async function openLoan(id) {
    const details = await api('loans/accounts/' + id);
    if (currentLoan?.id !== id) {
        paymentForm.reset();
        paymentKey = null;
    }
    currentLoan = {id, ...details};
    byId('loan-details').hidden = false;
    byId('loan-title').textContent = details.productName + ' · ' + details.loanNumber;
    metrics('loan-balances', {
        'Status': readable(details.status),
        'Disbursed principal': money(details.principal),
        'Outstanding principal': money(details.outstandingPrincipal),
        'Annual interest rate': details.annualRate + '%',
        'Disbursed': date(details.disbursedAt)
    });
    const next = details.installments.find(item => item.remaining > 0);
    paymentForm.hidden = !next || details.status !== 'ACTIVE' || !summary.accounts.length;
    if (next) {
        paymentForm.elements.amount.max = next.remaining;
        paymentForm.elements.amount.value = next.remaining;
        byId('payment-note').textContent = 'Installment ' + next.installment_no + ' · ' + money(next.remaining)
            + ' remaining · Due ' + date(next.due_date);
    }
    table('installments', ['No.', 'Due date', 'Principal', 'Interest', 'Paid', 'Remaining', 'Status'],
        details.installments.map(item => [item.installment_no, date(item.due_date), money(item.principal_due),
            money(item.interest_due), money(item.amount_paid), money(item.remaining), status(item.status)]),
        'No repayment schedule is available.');
    table('payments', ['Receipt reference', 'Installment', 'Amount', 'Principal', 'Interest', 'Posted date', 'Status'],
        details.payments.map(item => [item.reference, item.installment_no, money(item.amount),
            money(item.principal_paid), money(item.interest_paid), date(item.created_at), status(item.status)]),
        'No repayments have posted yet.');
    byId('download-schedule').disabled = details.installments.length === 0;
    byId('download-payments').disabled = details.payments.length === 0;
    byId('loan-details').scrollIntoView({block: 'start'});
}

async function refreshStaff() {
    queue = await api('loans/staff/queue');
    const totals = queue.totals;
    metrics('staff-totals', {
        'Submitted': totals.submitted, 'Under review': totals.inReview,
        'Awaiting disbursement': totals.awaitingDisbursement, 'Active loans': totals.active,
        'Rejected': totals.rejected, 'Closed': totals.closed
    });
    byId('staff-kyc').hidden = staffRole !== 'LOAN_OFFICER';
    table('kyc-queue', ['Customer', 'Training reference', 'Actions'], queue.kyc.map(item => [
        item.full_name + ' · ' + item.customer_number, item.reference,
        actions(action('Verify', button => reviewKyc(item, true, button)),
            action('Reject', button => reviewKyc(item, false, button)))
    ]), 'No KYC requests are pending.');
    displayStaffApplications();
}

function reviewKyc(item, approved, button) {
    void run(button, async () => {
        const result = await api('loans/staff/kyc/' + item.id, {reference: item.reference, approved});
        await refreshStaff();
        return 'KYC ' + readable(result.status).toLowerCase() + ' for ' + item.customer_number + '.';
    }, 'Saving KYC decision…');
}

function filteredQueue() {
    const filter = byId('staff-filter').value;
    return queue ? queue.applications.filter(item => !filter || (item.loan_status || item.status) === filter) : [];
}

function displayStaffApplications() {
    table('staff-applications', ['Application', 'Customer', 'Product', 'Amount and term', 'Status', 'Latest remarks', 'Actions'],
        filteredQueue().map(item => {
            const buttons = [];
            if ((item.status === 'SUBMITTED' && staffRole === 'LOAN_OFFICER')
                    || (item.status === 'UNDER_REVIEW' && staffRole === 'BRANCH_MANAGER')) {
                buttons.push(action('Review', () => openDecision(item)));
            }
            if (item.status === 'APPROVED' && !item.loan_number && staffRole === 'BRANCH_MANAGER') {
                buttons.push(action('Disburse', button => {
                    if (!confirm('Disburse ' + money(item.requested_amount) + ' for ' + item.reference + '?')) return;
                    void run(button, async () => {
                        const result = await api('loans/staff/applications/' + item.id + '/disburse', {});
                        await refreshStaff();
                        return 'Training funds disbursed to loan ' + result.loanNumber + '.';
                    }, 'Posting disbursement…');
                }));
            }
            return [item.reference, item.full_name + ' · ' + item.customer_number,
                item.product_name, money(item.requested_amount) + ' · ' + item.term_months + ' months',
                status(item.loan_status || item.status), item.remarks, actions(...buttons)];
        }), 'No applications match this view.');
}

function openDecision(item) {
    decisionForm.reset();
    decisionId = item.id;
    byId('decision-title').textContent = 'Review ' + item.reference;
    decisionForm.querySelector('[value="RECOMMENDED"]').hidden = staffRole !== 'LOAN_OFFICER';
    decisionForm.querySelector('[value="APPROVED"]').hidden = staffRole !== 'BRANCH_MANAGER';
    decisionForm.querySelector('[value="REJECTED"]').hidden = staffRole !== 'BRANCH_MANAGER';
    decisionForm.hidden = false;
    decisionForm.elements.remarks.focus();
}

async function loadSession() {
    const current = await api('loans/session');
    displayMode(current.mode, current.role);
    if (current.mode === 'CUSTOMER') await refreshCustomer();
    if (current.mode === 'STAFF') await refreshStaff();
    if (current.mode === 'SIGNED_OUT' && new URLSearchParams(location.search).get('staff') === '1') {
        staffLogin.hidden = false;
    }
}

byId('show-staff-login').onclick = () => {
    staffLogin.hidden = !staffLogin.hidden;
    if (!staffLogin.hidden) staffLogin.elements.username.focus();
};
staffLogin.onsubmit = event => {
    event.preventDefault();
    const payload = Object.fromEntries(new FormData(staffLogin));
    void run(event.submitter, async () => {
        await api('loans/staff/login', payload);
        staffLogin.reset();
        await loadSession();
    }, 'Signing in…');
};
byId('sign-out').onclick = event => void run(event.currentTarget, async () => {
    await api('logout', {});
    clearSession();
    displayMode('SIGNED_OUT');
    return 'Signed out.';
}, 'Signing out…');
byId('refresh-page').onclick = event => void run(event.currentTarget, async () => {
    await loadSession();
    if (mode === 'CUSTOMER' && currentLoan) await openLoan(currentLoan.id);
});
applicationForm.oninput = event => {
    if (event.target.name === 'account') {
        applicationKey = null;
        updateApplicationButton();
        return;
    }
    clearQuote();
    showProductLimits();
};
applicationForm.onsubmit = event => {
    event.preventDefault();
    const values = applicationValues();
    void run(event.submitter, async () => {
        const quote = await api('loans/quote', values);
        if (JSON.stringify(values) !== JSON.stringify(applicationValues())) return;
        currentQuote = quote;
        applicationKey = null;
        metrics('quote-result', {
            'Monthly EMI': money(quote.emi), 'Final EMI': money(quote.lastEmi),
            'Annual interest rate': quote.annualRate + '%', 'Estimated interest': money(quote.totalInterest),
            'Total repayment': money(quote.totalRepayment)
        });
    }, 'Calculating EMI…');
};
byId('submit-application').onclick = event => {
    if (!currentQuote || !applicationForm.reportValidity()) return;
    applicationKey ??= crypto.randomUUID();
    const values = {...applicationValues(), account: applicationForm.elements.account.value,
        annualRate: currentQuote.annualRate, requestKey: applicationKey};
    void run(event.currentTarget, async () => {
        const result = await api('loans/applications', values);
        clearQuote();
        await refreshCustomer();
        return 'Application ' + result.reference + ' · ' + readable(result.status) + '.';
    }, 'Submitting loan application…');
};
byId('kyc-form').onsubmit = event => {
    event.preventDefault();
    const form = event.currentTarget;
    const payload = {reference: form.elements.reference.value};
    void run(event.submitter, async () => {
        await api('loans/kyc', payload);
        form.reset();
        await refreshCustomer();
        return 'Training KYC submitted for review.';
    }, 'Submitting training KYC…');
};
paymentForm.oninput = () => { paymentKey = null; };
paymentForm.onsubmit = event => {
    event.preventDefault();
    if (!currentLoan || !confirm('Post this training repayment?')) return;
    const loanId = currentLoan.id;
    paymentKey ??= crypto.randomUUID();
    const payload = {...Object.fromEntries(new FormData(paymentForm)), requestKey: paymentKey};
    void run(event.submitter, async () => {
        const result = await api('loans/accounts/' + loanId + '/payments', payload);
        paymentKey = null;
        await refreshCustomer();
        await openLoan(loanId);
        return 'Repayment posted · Receipt ' + result.reference + (result.loanStatus === 'CLOSED' ? ' · Loan closed.' : '.');
    }, 'Posting repayment…');
};
byId('download-schedule').onclick = () => {
    if (!currentLoan) return;
    downloadCsv(currentLoan.loanNumber + '_schedule.csv',
        ['Installment', 'Due date', 'Principal', 'Interest', 'Paid', 'Remaining', 'Status'],
        currentLoan.installments.map(item => [item.installment_no, item.due_date, item.principal_due,
            item.interest_due, item.amount_paid, item.remaining, item.status]));
};
byId('download-payments').onclick = () => {
    if (!currentLoan) return;
    downloadCsv(currentLoan.loanNumber + '_payments.csv',
        ['Receipt reference', 'Installment', 'Amount', 'Principal', 'Interest', 'Posted at', 'Status'],
        currentLoan.payments.map(item => [item.reference, item.installment_no, item.amount,
            item.principal_paid, item.interest_paid, item.created_at, item.status]));
};
byId('staff-filter').onchange = displayStaffApplications;
byId('cancel-decision').onclick = () => {
    decisionId = null;
    decisionForm.hidden = true;
};
decisionForm.onsubmit = event => {
    event.preventDefault();
    if (!decisionId || !event.submitter) return;
    const decision = event.submitter.value;
    const remarks = decisionForm.elements.remarks.value.trim();
    if (decision === 'REJECTED' && !remarks) {
        notice('Enter a reason for the rejection.', true);
        decisionForm.elements.remarks.focus();
        return;
    }
    const id = decisionId;
    void run(event.submitter, async () => {
        await api('loans/staff/applications/' + id + '/decision', {decision, remarks});
        byId('cancel-decision').click();
        await refreshStaff();
        return 'Loan decision saved.';
    }, 'Saving loan decision…');
};
byId('download-queue').onclick = () => downloadCsv('IBS_Loan_Applications.csv',
    ['Application', 'Customer number', 'Product', 'Amount', 'Months', 'Status', 'Created at'],
    filteredQueue().map(item => [item.reference, item.customer_number, item.product_name,
        item.requested_amount, item.term_months, item.loan_status || item.status, item.created_at]));
void run(null, loadSession);
