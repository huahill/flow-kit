package io.huahill.flowkit.failover.redis.starter;

import static org.assertj.core.api.Assertions.assertThat;

import io.huahill.flowkit.failover.redis.FencedRedisSessionRepository;
import io.huahill.flowkit.failover.redis.FlowSessionFailoverFilter;
import io.huahill.flowkit.failover.redis.RedisSessionStoreClient;
import io.huahill.flowkit.failover.redis.SessionFailoverConfig;
import io.huahill.flowkit.failover.redis.SessionScopeMatchers;
import io.huahill.flowkit.flow.web.PublicPathPrefixFilter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies {@link FlowSessionFailoverFilter} on a real embedded Tomcat 11 container with default
 * {@code suspendWrappedResponseAfterForward=true} when requests are forwarded through
 * {@code ServletContext.getNamedDispatcher(...).forward(...)} (the exact dispatch path used by
 * Vaadin Flow's default {@code /*} root mapping via Spring MVC {@code ServletForwardingController}).
 */
class TomcatForwardFailoverIntegrationTest {

    private static final String INDEX_HTML =
            "<!DOCTYPE html><html><head><title>FlowKit</title></head><body>OK-FORWARDED</body></html>";

    @Test
    void preservesForwardedBodyHeadersAndSessionAcrossReplicasOnTomcat11(@TempDir Path baseDir) throws Exception {
        var redis = new InMemoryRedisSessionStoreClient();
        var config = new SessionFailoverConfig();
        config.setEnabled(true);
        config.setVersion("v1");
        config.setKeyPrefix("test:tomcat-forward:");
        config.setSessionTtl(Duration.ofMinutes(10));
        config.setLeaseDuration(Duration.ofSeconds(5));
        config.setLeaseRenewInterval(Duration.ofSeconds(1));
        config.setLockAcquireTimeout(Duration.ofSeconds(2));

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toAbsolutePath().toString());
        tomcat.setPort(0);
        tomcat.getConnector();

        try (var repoNodeA = new FencedRedisSessionRepository(redis, config, "v1");
             var repoNodeB = new FencedRedisSessionRepository(redis, config, "v1")) {
            Context context = tomcat.addContext("", baseDir.toAbsolutePath().toString());
            assertThat(context.getSuspendWrappedResponseAfterForward())
                    .as("Tomcat 11 defaults suspendWrappedResponseAfterForward to true")
                    .isTrue();

            var prefixFilter = new PublicPathPrefixFilter("");
            var failoverFilter = new FlowSessionFailoverFilter(
                    config, repoNodeA, SessionScopeMatchers.fromConfig(config));

            registerFilter(context, "publicPathPrefix", prefixFilter, "/*");
            registerFilter(context, "flowSessionFailover", failoverFilter, "/*");

            // Mirror Vaadin's SpringServlet registered under a servlet name and reached via named forward.
            Tomcat.addServlet(context, "vaadinTarget", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    req.getSession(true).setAttribute("workspace", "root-forward-42");
                    resp.setContentType("text/html;charset=UTF-8");
                    resp.getWriter().write(INDEX_HTML);
                }
            });
            context.addServletMappingDecoded("/vaadinServlet/*", "vaadinTarget");

            // Mirror Spring MVC ServletForwardingController forwarding "/" to "vaadinTarget".
            Tomcat.addServlet(context, "mvcForwarder", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                        throws ServletException, IOException {
                    if ("/logout".equals(req.getRequestURI())) {
                        var existing = req.getSession(false);
                        if (existing != null) {
                            existing.invalidate();
                        }
                        resp.sendRedirect("/login");
                        return;
                    }
                    getServletContext().getNamedDispatcher("vaadinTarget").forward(req, resp);
                }
            });
            context.addServletMappingDecoded("/", "mvcForwarder");
            context.addServletMappingDecoded("/logout", "mvcForwarder");

            tomcat.start();
            int port = tomcat.getConnector().getLocalPort();
            var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

            // 1. GET / forwarded to vaadinTarget MUST return full HTML body and session cookie.
            HttpResponse<String> rootResponse = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertThat(rootResponse.statusCode()).isEqualTo(200);
            assertThat(rootResponse.body()).isEqualTo(INDEX_HTML);
            String setCookie = rootResponse.headers().firstValue("Set-Cookie").orElse("");
            assertThat(setCookie).startsWith("FLOWKIT_SID=fk.");
            String sessionId = setCookie.substring("FLOWKIT_SID=".length(), setCookie.indexOf(';'));

            // 2. Session saved by Node A is immediately readable by Node B from Redis.
            var leaseB = repoNodeB.acquireLease(sessionId);
            try {
                var loaded = repoNodeB.load(sessionId);
                assertThat(loaded.status()).isEqualTo(FencedRedisSessionRepository.LoadStatus.LOADED);
                assertThat(loaded.snapshot().attributes()).containsEntry("workspace", "root-forward-42");
            } finally {
                repoNodeB.releaseOnly(leaseB);
            }

            // 3. Logout invalidates session and writes Max-Age=0 cookie BEFORE sendRedirect commits headers.
            HttpResponse<String> logoutResponse = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/logout"))
                            .header("Cookie", "FLOWKIT_SID=" + sessionId)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertThat(logoutResponse.statusCode()).isEqualTo(302);
            assertThat(logoutResponse.headers().firstValue("Location")).contains("/login");
            assertThat(logoutResponse.headers().firstValue("Set-Cookie"))
                    .isPresent()
                    .get()
                    .asString()
                    .contains("FLOWKIT_SID=;")
                    .contains("Max-Age=0");

            var afterLogout = repoNodeB.load(sessionId);
            assertThat(afterLogout.status()).isEqualTo(FencedRedisSessionRepository.LoadStatus.MISSING);
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @Test
    void preservesForwardedBodyAndRewrittenCookiePathWhenPublicPathPrefixIsActive(@TempDir Path baseDir)
            throws Exception {
        var redis = new InMemoryRedisSessionStoreClient();
        var config = new SessionFailoverConfig();
        config.setEnabled(true);
        config.setVersion("v1");
        config.setKeyPrefix("test:tomcat-forward-prefix:");
        config.setSessionTtl(Duration.ofMinutes(10));
        config.setLeaseDuration(Duration.ofSeconds(5));
        config.setLeaseRenewInterval(Duration.ofSeconds(1));
        config.setLockAcquireTimeout(Duration.ofSeconds(2));

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toAbsolutePath().toString());
        tomcat.setPort(0);
        tomcat.getConnector();

        try (var repo = new FencedRedisSessionRepository(redis, config, "v1")) {
            Context context = tomcat.addContext("", baseDir.toAbsolutePath().toString());
            registerFilter(context, "publicPathPrefix", new PublicPathPrefixFilter("/portal"), "/*");
            registerFilter(context, "flowSessionFailover",
                    new FlowSessionFailoverFilter(config, repo, SessionScopeMatchers.fromConfig(config, "/portal")),
                    "/*");

            Tomcat.addServlet(context, "vaadinTarget", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    req.getSession(true).setAttribute("user", "alice");
                    resp.setContentType("text/html;charset=UTF-8");
                    resp.getWriter().write(INDEX_HTML);
                }
            });
            context.addServletMappingDecoded("/vaadinServlet/*", "vaadinTarget");

            Tomcat.addServlet(context, "mvcForwarder", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                        throws ServletException, IOException {
                    getServletContext().getNamedDispatcher("vaadinTarget").forward(req, resp);
                }
            });
            context.addServletMappingDecoded("/", "mvcForwarder");

            tomcat.start();
            int port = tomcat.getConnector().getLocalPort();
            var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(INDEX_HTML);
            assertThat(response.headers().firstValue("Set-Cookie"))
                    .isPresent()
                    .get()
                    .asString()
                    .startsWith("FLOWKIT_SID=fk.")
                    .contains("Path=/portal");
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private static void registerFilter(Context context, String name, jakarta.servlet.Filter filter, String urlPattern) {
        var def = new FilterDef();
        def.setFilterName(name);
        def.setFilter(filter);
        def.setFilterClass(filter.getClass().getName());
        context.addFilterDef(def);

        var map = new FilterMap();
        map.setFilterName(name);
        map.addURLPattern(urlPattern);
        context.addFilterMap(map);
    }

    /** Minimal thread-safe in-memory implementation of {@link RedisSessionStoreClient} supporting the Lua scripts. */
    private static final class InMemoryRedisSessionStoreClient implements RedisSessionStoreClient {
        private final Map<String, byte[]> store = new ConcurrentHashMap<>();

        @Override
        public synchronized boolean setIfAbsent(byte[] key, byte[] value, long ttlMillis) {
            String k = str(key);
            if (store.containsKey(k)) {
                return false;
            }
            store.put(k, value.clone());
            return true;
        }

        @Override
        public synchronized byte[] get(byte[] key) {
            byte[] value = store.get(str(key));
            return value == null ? null : value.clone();
        }

        @Override
        public synchronized Long evalInteger(byte[] script, int keyCount, byte[]... keysAndArgs) {
            String lua = str(script);
            String lockKey = str(keysAndArgs[0]);
            String owner = str(keysAndArgs[keyCount]);
            byte[] currentOwner = store.get(lockKey);
            if (currentOwner == null || !str(currentOwner).equals(owner)) {
                return 0L;
            }
            if (lua.contains("SET")) {
                String dataKey = str(keysAndArgs[1]);
                store.put(dataKey, keysAndArgs[keyCount + 1].clone());
                store.remove(lockKey);
                return 1L;
            }
            if (lua.contains("PEXPIRE")) {
                return 1L;
            }
            if (keyCount == 2) {
                store.remove(str(keysAndArgs[1]));
            }
            store.remove(lockKey);
            return 1L;
        }

        private static String str(byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
}
