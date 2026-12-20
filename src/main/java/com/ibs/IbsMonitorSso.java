package com.ibs;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
public class IbsMonitorSso {
    private static final String ISSUER = "https://fohcdyjoathifiyjyllq.supabase.co/auth/v1";
    private static final String CALLBACK =
        "https://ibs-banking-webserver.onrender.com/support/sso/callback";
    private static final String ACCESS_CHECK =
        "https://support-access-hub.onrender.com/internal/access/IBS_GRAFANA";
    private static final String FLOW = "ibsMonitorOAuthFlow";
    private static final String ACCESS = "ibsMonitorOAuthAccess";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final JdkClientHttpRequestFactory HTTP_FACTORY = createHttpFactory();
    private static final RestClient HTTP = RestClient.builder().requestFactory(HTTP_FACTORY).build();
    private static final NimbusJwtDecoder DECODER = createDecoder();

    private record Pilot(String client, String secret, String subject, long userId, String role, String key) {}
    private record Flow(String state, String nonce, String verifier, long expiresAt) {}
    private record SessionAccess(long expiresAt) {}

    private static JdkClientHttpRequestFactory createHttpFactory() {
        var factory = new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(8));
        return factory;
    }

    private static NimbusJwtDecoder createDecoder() {
        var decoder = NimbusJwtDecoder.withJwkSetUri(ISSUER + "/.well-known/jwks.json")
            .jwsAlgorithms(algorithms -> {
                algorithms.add(SignatureAlgorithm.RS256);
                algorithms.add(SignatureAlgorithm.ES256);
            }).restOperations(new RestTemplate(HTTP_FACTORY)).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
        return decoder;
    }

    private static Pilot configuration() {
        if (!"true".equals(System.getenv("IBS_MONITOR_SSO_ENABLED"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            String client = UUID.fromString(System.getenv("IBS_MONITOR_SSO_CLIENT_ID")).toString();
            String subject = UUID.fromString(System.getenv("IBS_MONITOR_SSO_SUBJECT")).toString();
            long uid = Long.parseLong(System.getenv("IBS_MONITOR_SSO_USER_ID"));
            String role = System.getenv("IBS_MONITOR_SSO_ROLE");
            String secret = System.getenv("IBS_MONITOR_SSO_CLIENT_SECRET");
            String key = System.getenv("IBS_GRAFANA_INTEGRATION_KEY");
            if (uid < 1 || role == null || !List.of("L1_SUPPORT", "L2_SUPPORT", "L3_SUPPORT").contains(role)
                || secret == null || secret.isBlank() || key == null || key.length() < 32) {
                throw new IllegalArgumentException();
            }
            return new Pilot(client, secret, subject, uid, role, key);
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Pilot configuration unavailable");
        }
    }

    private static String randomValue() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @GetMapping("/support/sso/start")
    public ResponseEntity<Void> start(HttpServletRequest request) {
        Pilot pilot = configuration();
        Flow flow = new Flow(randomValue(), randomValue(), randomValue(), System.currentTimeMillis() + 300_000);
        request.getSession(true).setAttribute(FLOW, flow);
        URI authorize = UriComponentsBuilder.fromUriString(ISSUER + "/oauth/authorize")
            .queryParam("client_id", pilot.client()).queryParam("redirect_uri", CALLBACK)
            .queryParam("response_type", "code").queryParam("scope", "openid")
            .queryParam("state", flow.state()).queryParam("nonce", flow.nonce())
            .queryParam("code_challenge", challenge(flow.verifier())).queryParam("code_challenge_method", "S256")
            .build().encode().toUri();
        return redirect(authorize);
    }

    @GetMapping("/support/sso/callback")
    public ResponseEntity<Void> callback(HttpServletRequest request,
                                          @RequestParam(required = false) String code,
                                          @RequestParam(required = false) String state) {
        Pilot pilot = configuration();
        var session = request.getSession(false);
        var pending = session == null ? null : session.getAttribute(FLOW);
        if (session != null) {
            session.removeAttribute(FLOW);
        }
        if (!(pending instanceof Flow flow) || flow.expiresAt() < System.currentTimeMillis()
            || !flow.state().equals(state) || code == null || code.isBlank() || code.length() > 4096) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Start a new SupportAccess sign-in");
        }
        Jwt identity = exchange(code, flow, pilot);
        if (!pilot.subject().equals(identity.getSubject()) || !List.of(pilot.client()).equals(identity.getAudience())
            || !flow.nonce().equals(identity.getClaimAsString("nonce")) || identity.getExpiresAt() == null
            || !currentGrant(pilot)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Approved IBS Monitor access required");
        }
        request.changeSessionId();
        session.removeAttribute("supportUntil");
        long expiration = Math.min(identity.getExpiresAt().toEpochMilli(), System.currentTimeMillis() + 1_800_000);
        session.setAttribute(ACCESS, new SessionAccess(expiration));
        return redirect(URI.create("/monitor.html"));
    }

    private static Jwt exchange(String code, Flow flow, Pilot pilot) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", CALLBACK);
        form.add("code_verifier", flow.verifier());
        try {
            Map<?, ?> result = HTTP.post().uri(ISSUER + "/oauth/token")
                .headers(headers -> headers.setBasicAuth(pilot.client(), pilot.secret()))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(Map.class);
            if (result == null || !(result.get("id_token") instanceof String idToken)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "SupportAccess sign-in failed");
            }
            return DECODER.decode(idToken);
        } catch (RestClientException | JwtException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "SupportAccess sign-in failed");
        }
    }

    private static boolean currentGrant(Pilot pilot) {
        try {
            Map<?, ?> result = HTTP.post().uri(ACCESS_CHECK).headers(headers -> headers.setBearerAuth(pilot.key()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("user_id", pilot.userId(), "role_code", pilot.role()))
                .retrieve().body(Map.class);
            return result != null && Boolean.TRUE.equals(result.get("allowed"));
        } catch (RestClientException ex) {
            return false;
        }
    }

    static boolean hasPilotSession(HttpServletRequest request) {
        var session = request.getSession(false);
        return session != null && session.getAttribute(ACCESS) != null;
    }

    static boolean authorized(HttpServletRequest request) {
        if (!"true".equals(System.getenv("IBS_MONITOR_SSO_ENABLED"))) {
            return false;
        }
        var session = request.getSession(false);
        return session != null && session.getAttribute(ACCESS) instanceof SessionAccess access
            && access.expiresAt() > System.currentTimeMillis() && currentGrant(configuration());
    }

    static void removeSession(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(ACCESS);
            session.removeAttribute(FLOW);
        }
    }

    private static ResponseEntity<Void> redirect(URI destination) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(destination)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer").build();
    }
}
