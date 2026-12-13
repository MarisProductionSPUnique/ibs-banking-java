package com.ibs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class TerminalLogFeedController {
    private static final Path APPLICATION_LOG = Path.of("/tmp/ibs-logs/application.log");
    private static final int MAX_BYTES = 192 * 1024;
    private static final int MAX_LINES = 500;
    private static final String REQUEST_ID = "(?:[a-fA-F0-9]{32}|[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12})";
    private static final Pattern ENTRY = Pattern.compile(
        "^([0-9TZ:+.\\-]{20,35}) (TRACE|DEBUG|INFO|WARN|ERROR) ([a-zA-Z0-9_.$]{1,150}) "
        + "requestId=(none|" + REQUEST_ID + ") - (.*)$"
    );
    private static final Pattern REQUEST_EVENT = Pattern.compile(
        "requestId=" + REQUEST_ID + " (?:method=(?:GET|POST|PUT|PATCH|DELETE|OPTIONS|HEAD)"
        + " path=(?:OTHER|/api/(?:login|logout|accounts|beneficiaries|transfer|transactions|health))"
        + " status=[1-5][0-9]{2} durationMs=[0-9]{1,10}|exception=[A-Za-z0-9_$]{1,100})"
    );
    private static final Pattern TOMCAT_LIFECYCLE = Pattern.compile(
        "(?:Starting|Stopping) service \\[Tomcat\\]|Starting Servlet engine: \\[Apache Tomcat/[0-9.]+\\]"
        + "|(?:Initializing|Starting|Stopping|Pausing|Destroying) ProtocolHandler \\[\"http-nio-[0-9]{1,5}\"\\]"
        + "|Tomcat (?:initialized with port|started on port) [0-9]{1,5} \\(http\\)(?: with context path '')?"
    );

    @GetMapping("/api/support/terminal-logs")
    public ResponseEntity<Map<String, Map<String, String>>> snapshot(
        @RequestHeader(value = "X-IBS-Live-Log-Key", required = false) String key
    ) {
        String secret = System.getenv("IBS_LIVE_LOG_KEY");
        if (secret == null || secret.length() < 32 || key == null || key.length() > 256
                || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("logs", readSnapshot(APPLICATION_LOG)));
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "IBS application log unavailable");
        }
    }

    static Map<String, String> readSnapshot(Path path) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(MAX_BYTES);
        long offset;
        try (var file = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            offset = Math.max(0, file.size() - MAX_BYTES);
            file.position(offset);
            while (bytes.hasRemaining() && file.read(bytes) > 0) {
                // Read a bounded snapshot even if the application is still appending events.
            }
        }
        String recent = new String(bytes.array(), 0, bytes.position(), StandardCharsets.UTF_8);
        int start = offset == 0 ? 0 : recent.indexOf('\n') + 1;
        int end = recent.lastIndexOf('\n') + 1;
        Deque<String> application = new ArrayDeque<>();
        Deque<String> catalina = new ArrayDeque<>();
        if (end > start) {
            recent.substring(start, end).lines().forEach(line -> addEvent(line, application, catalina));
        }
        return Map.of("application.log", String.join("", application), "catalina.out", String.join("", catalina));
    }

    private static void addEvent(String line, Deque<String> application, Deque<String> catalina) {
        var entry = ENTRY.matcher(line);
        if (!entry.matches()) {
            return;
        }
        String logger = entry.group(3);
        String message = entry.group(5);
        boolean tomcat = logger.startsWith("org.apache.catalina.") || logger.startsWith("org.apache.coyote.")
            || logger.startsWith("org.apache.tomcat.") || logger.endsWith(".TomcatWebServer");
        String event = entry.group(1) + " " + entry.group(2) + " " + logger + " requestId=" + entry.group(4);
        // Publish only known message formats and event metadata from the application log.
        if ((logger.equals(RequestLoggingFilter.class.getName()) && REQUEST_EVENT.matcher(message).matches())
                || (logger.equals(DiagnosticEvents.class.getName()) && DiagnosticEvents.SAFE.matcher(message).matches())
                || (tomcat && TOMCAT_LIFECYCLE.matcher(message).matches())) {
            event += " - " + message;
        }
        append(application, event);
        if (tomcat) {
            append(catalina, event);
        }
    }

    private static void append(Deque<String> log, String line) {
        if (log.size() == MAX_LINES) {
            log.removeFirst();
        }
        log.addLast(line + "\n");
    }
}
