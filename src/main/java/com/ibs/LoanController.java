package com.ibs;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping(value = "/api/loans", produces = "application/json")
public class LoanController {
    private static final Logger LOG = LoggerFactory.getLogger(LoanController.class);
    private final BankingApplication banking;
    private final AccessHubClient accessHub;

    public LoanController(BankingApplication banking, AccessHubClient accessHub) {
        this.banking = banking;
        this.accessHub = accessHub;
    }

    public record QuoteInput(Long productId, BigDecimal amount, Integer months) {}
    public record ApplicationInput(Long productId, BigDecimal amount, Integer months,
                                   String account, BigDecimal annualRate, UUID requestKey) {}
    public record KycInput(String reference) {}
    public record KycDecision(String reference, Boolean approved) {}
    public record DecisionInput(String decision, String remarks) {}
    public record PaymentInput(String account, BigDecimal amount, UUID requestKey) {}

    private record Staff(long id, String role) {}

    @ModelAttribute
    public void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @GetMapping("/session")
    public Map<String, String> session(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null && session.getAttribute("loanStaffRole") instanceof String role) {
            return Map.of("mode", "STAFF", "role", role);
        }
        if (session != null && session.getAttribute("accessHubId") instanceof Long) {
            return Map.of("mode", "supabase".equals(session.getAttribute("database")) ? "CUSTOMER" : "ORACLE");
        }
        return Map.of("mode", "SIGNED_OUT");
    }

    @GetMapping("/summary")
    public String summary(HttpServletRequest request) {
        return query("select ibs_loan_app.customer_summary(?)", banking.requireSupabaseCustomer(request));
    }

    @PostMapping("/quote")
    public String quote(@RequestBody QuoteInput input, HttpServletRequest request) {
        banking.check(request);
        return query("select ibs_loan_app.quote(?,?,?,?)",
            banking.requireSupabaseCustomer(request), input.productId(), input.amount(), input.months());
    }

    @PostMapping("/kyc")
    public String submitKyc(@RequestBody KycInput input, HttpServletRequest request) {
        banking.check(request);
        return query("select ibs_loan_app.submit_training_kyc(?,?)",
            banking.requireSupabaseCustomer(request), input.reference());
    }

    @PostMapping("/applications")
    public String apply(@RequestBody ApplicationInput input, HttpServletRequest request) {
        banking.check(request);
        return query("select ibs_loan_app.apply_for_loan(?,?,?,?,?,?,?)",
            banking.requireSupabaseCustomer(request), input.productId(), input.amount(), input.months(),
            input.account(), input.annualRate(), input.requestKey());
    }

    @PostMapping("/applications/{id}/withdraw")
    public String withdraw(@PathVariable long id, HttpServletRequest request) {
        banking.check(request);
        return query("select ibs_loan_app.withdraw_application(?,?)", banking.requireSupabaseCustomer(request), id);
    }

    @GetMapping("/accounts/{id}")
    public String details(@PathVariable long id, HttpServletRequest request) {
        return query("select ibs_loan_app.loan_details(?,?)", banking.requireSupabaseCustomer(request), id);
    }

    @PostMapping("/accounts/{id}/payments")
    public String repay(@PathVariable long id, @RequestBody PaymentInput input, HttpServletRequest request) {
        banking.check(request);
        return query("select ibs_loan_app.repay(?,?,?,?,?)",
            banking.requireSupabaseCustomer(request), id, input.account(), input.amount(), input.requestKey());
    }

    @GetMapping("/staff/queue")
    public String queue(HttpServletRequest request) {
        var staff = requireStaff(request);
        return query("select ibs_loan_app.staff_queue(?,?)", staff.id(), staff.role());
    }

    @PostMapping("/staff/kyc/{id}")
    public String reviewKyc(@PathVariable long id, @RequestBody KycDecision input, HttpServletRequest request) {
        banking.check(request);
        var staff = requireStaff(request);
        return query("select ibs_loan_app.review_training_kyc(?,?,?,?,?)",
            staff.id(), staff.role(), id, input.reference(), input.approved());
    }

    @PostMapping("/staff/applications/{id}/decision")
    public String decide(@PathVariable long id, @RequestBody DecisionInput input, HttpServletRequest request) {
        banking.check(request);
        var staff = requireStaff(request);
        return query("select ibs_loan_app.decide_application(?,?,?,?,?)",
            staff.id(), staff.role(), id, input.decision(), input.remarks());
    }

    @PostMapping("/staff/applications/{id}/disburse")
    public String disburse(@PathVariable long id, HttpServletRequest request) {
        banking.check(request);
        var staff = requireStaff(request);
        return query("select ibs_loan_app.disburse(?,?,?)", staff.id(), staff.role(), id);
    }

    private Staff requireStaff(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute("loanStaffIdentity") instanceof AccessHubClient.Identity identity)
                || !(session.getAttribute("loanStaffRole") instanceof String role)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Loan staff sign-in required");
        }
        if (!accessHub.allowed(identity, role)) {
            session.invalidate();
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Your AccessHub role is no longer active");
        }
        return new Staff(identity.id(), role);
    }

    private String query(String sql, Object... parameters) {
        try (var connection = banking.openSupabaseConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(10);
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var rows = DiagnosticEvents.jdbc("SQL_QUERY", statement::executeQuery)) {
                if (rows.next()) {
                    return rows.getString(1);
                }
                throw new SQLException("Missing loan response");
            }
        } catch (SQLException error) {
            throw switch (java.util.Objects.toString(error.getSQLState(), "")) {
                case "22023", "22P02" -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Check the product limits, required fields, installment balance and available account balance");
                case "P0002" -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Loan record unavailable");
                case "42501" -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Your role or account cannot perform this loan action");
                case "55000", "23505" -> new ResponseStatusException(HttpStatus.CONFLICT,
                    "The loan record or quote has changed. Refresh and check its current status");
                default -> {
                    LOG.warn("event=IBS_LOAN_DATABASE_ERROR sqlState={}", error.getSQLState());
                    yield new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Loans temporarily unavailable");
                }
            };
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> error(ResponseStatusException error) {
        String message = error.getReason();
        if (message == null) {
            message = HttpStatus.valueOf(error.getStatusCode().value()).getReasonPhrase();
        }
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message", message));
    }
}
