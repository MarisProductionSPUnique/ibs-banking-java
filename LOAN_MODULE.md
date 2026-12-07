# IBS loan module

Customers use the **Loans** link after signing in to IBS Banking with Supabase. They can compare the personal,
home, vehicle and education training products, submit a fictional KYC reference, get an EMI quote, apply,
withdraw a pending application, view decisions, and track or repay a disbursed loan. The loan page can export
the schedule and repayment receipts as CSV. All rates and postings are for the training environment.

Loan staff sign in at `/loans.html?staff=1` using an active IBS role provisioned in AccessHub.

| AccessHub role | Actions |
| --- | --- |
| `CUSTOMER` | Quote, KYC submission, application, withdrawal, loan details and repayments |
| `LOAN_OFFICER` | Review fictional KYC references and recommend submitted applications |
| `BRANCH_MANAGER` | Approve or reject recommendations, then disburse approved loans |

The officer who recommends an application cannot approve or disburse it. Customers can pay part or all
of the oldest outstanding installment from an active IBS training account. Payments cover interest first.
The loan closes automatically after every installment is paid.

## Database and rollout

- `ibs_loan_app` owns the six loan tables. The existing customer, KYC, account, transaction and ledger tables
  stay in `ibs_app`. Applications reference the customer and payout account, and decisions can reference
  the authenticated AccessHub staff identity. Loan events are recorded in `ibs_audit.application_event`.
- Apply both loan migrations in version order on the IBS business database. The application reuses the IBS
  customer JDBC connection and its existing role receives access to the specific loan functions.
- Deploy AccessHub with the IBS loan staff roles enabled on the internal sign-in endpoint. Deploy the IBS
  app server build through the existing Render setup. The web server proxies the new routes.
- Verify the lifecycle with distinct training customer, officer and manager accounts. The regression script
  `supabase/tests/loan_workflow.sql` exercises the lifecycle on a disposable PostgreSQL database and rolls back.
  Reverting the app release preserves existing loan records.
