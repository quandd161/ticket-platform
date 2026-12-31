package com.ticketing.remote;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.OutputFrame;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;

/** HTTPS của gateway với đúng các file sẽ chạy thật (ADR-0035). Phía sau không có service nào: chỉ xem cửa vào. */
class GatewayHttpsTests {

    private static final List<String> SECRETS = List.of("JWT_SECRET", "QUEUE_PASS_SECRET", "PAYMENT_WEBHOOK_SECRET", "TWO_FACTOR_KEY", "TICKET_PRIVATE_KEY",
            "TICKET_PUBLIC_KEY", "INTERNAL_TOKEN");
    private static final String UNAVAILABLE = "service-unavailable";

    @TempDir
    Path dir;

    private GenericContainer<?> gateway(Map<String, String> env) {
        var all = new HashMap<>(Map.of("HTTPS_BIND", "127.0.0.1", "HTTPS_PORT", "8443", "HTTPS_DOMAIN", "", "HTTPS_EMAIL", "", "HTTPS_HSTS", "0", "ACME_DIRECTORY", "",
                "ACME_TRUST", "/pebble.pem", "TRUST_USER_HEADER", "true", "RATE_LIMIT_ENABLED", "false"));
        all.put("SECRETS_NEEDED", String.join(" ", SECRETS));
        all.put("SECRETS_SET", "");
        all.putAll(env);
        return new GenericContainer<>("nginx:1.29-alpine").withEnv(all).withExposedPorts(8080, 8443, 8088)
                .withCopyFileToContainer(MountableFile.forHostPath("infra/gateway/nginx.conf"), "/etc/nginx/nginx.conf")
                .withCopyFileToContainer(MountableFile.forHostPath("infra/gateway/https.sh", 0755), "/docker-entrypoint.d/40-https.sh")
                .withCopyToContainer(Transferable.of(""), "/var/cache/nginx/acme/.keep").waitingFor(Wait.forListeningPorts(8080));
    }

    /** Chạy script thật để làm CA và chứng chỉ, dừng trước khi nó gọi Docker. */
    private Path certificates() throws Exception {
        Path tls = dir.resolve("tls");
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Files.writeString(bin.resolve("docker"), "#!/bin/sh\nexit 9\n").toFile().setExecutable(true);
        var script = new ProcessBuilder("scripts/https.sh", "up").redirectErrorStream(true).redirectOutput(dir.resolve("out").toFile());
        script.environment().putAll(Map.of("HTTPS_CERT_DIR", tls.toString(), "HTTPS_CA_DIR", dir.resolve("ca").toString(), "HTTPS_DOMAIN", "", "PATH", bin + ":" + System.getenv("PATH")));
        Process p = script.start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(tls.resolve("fullchain.pem")).as(Files.readString(dir.resolve("out"))).exists();
        return tls;
    }

    private static X509Certificate certificate(InputStream pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(pem);
    }

    private static HttpClient trusting(X509Certificate ca) throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null);
        store.setCertificateEntry("ca", ca);
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);
        return HttpClient.newBuilder().sslContext(tls).build();
    }

    private static HttpResponse<String> get(HttpClient http, GenericContainer<?> gateway, String scheme, int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(scheme + "://localhost:" + gateway.getMappedPort(port) + path)).build(), BodyHandlers.ofString());
    }

    @Test
    void servesTheSameSiteOverHttpsWithACertificateFromThisMachine() throws Exception {
        Path tls = certificates();
        try (var gateway = gateway(Map.of("HTTPS_HSTS", "60")).withCopyFileToContainer(MountableFile.forHostPath(tls), "/etc/nginx/tls")) {
            gateway.start();
            HttpClient http;
            try (InputStream ca = Files.newInputStream(tls.resolve("ca.crt"))) {
                http = trusting(certificate(ca)); // Java kiểm tra cả tên lẫn giới hạn tên của CA
            }
            var page = get(http, gateway, "https", 8443, "/api/events");
            assertThat(page.version()).isEqualTo(HttpClient.Version.HTTP_2);
            assertThat(page.body()).contains(UNAVAILABLE); // đã đi tới chỗ gọi core
            assertThat(get(http, gateway, "https", 8443, "/actuator/metrics").statusCode()).isEqualTo(404);
            assertThat(get(http, gateway, "https", 8443, "/internal/waiting-rooms").statusCode()).isEqualTo(404);
            assertThat(get(http, gateway, "https", 8443, "/actuator/metrics").headers().firstValue("Strict-Transport-Security")).contains("max-age=60");

            var moved = get(http, gateway, "http", 8088, "/gate.html?a=1");
            assertThat(moved.statusCode()).isEqualTo(308);
            assertThat(moved.headers().firstValue("Location")).contains("https://localhost:8443/gate.html?a=1");
            assertThat(get(http, gateway, "http", 8088, "/ca.crt").body()).isEqualTo(Files.readString(tls.resolve("ca.crt")));
            assertThat(get(http, gateway, "http", 8088, "/privkey.pem").statusCode()).isEqualTo(308);
        }
        assertThat(Files.list(tls).map(f -> f.getFileName().toString())).containsExactlyInAnyOrder("ca.crt", "fullchain.pem", "privkey.pem"); // khoá của CA ở nơi khác
    }

    /** Chạy lại thì giữ nguyên: đổi CA là mọi điện thoại phải cài lại. */
    @Test
    void keepsTheCertificateWhileItIsStillGood() throws Exception {
        Path tls = certificates();
        String first = Files.readString(tls.resolve("fullchain.pem"));
        assertThat(Files.readString(certificates().resolve("fullchain.pem"))).isEqualTo(first);
        String ca = Files.readString(tls.resolve("ca.crt"));
        Files.delete(tls.resolve("fullchain.pem"));
        assertThat(Files.readString(certificates().resolve("fullchain.pem"))).isNotEqualTo(first);
        assertThat(Files.readString(tls.resolve("ca.crt"))).isEqualTo(ca);
    }

    /** Cho máy khác vào khi còn khoá dev trong repo thì ai cũng thành admin được. */
    @Test
    void staysClosedToTheNetworkUntilTheDevDefaultsAreGone() throws Exception {
        Path tls = certificates();
        var safe = Map.of("HTTPS_BIND", "0.0.0.0", "TRUST_USER_HEADER", "false", "RATE_LIMIT_ENABLED", "true", "SECRETS_SET", String.join(" ", SECRETS));
        for (var unsafe : List.of(Map.of("TRUST_USER_HEADER", "true"), Map.of("RATE_LIMIT_ENABLED", "false"), Map.of("SECRETS_SET", String.join("  ", SECRETS.subList(1, 7))))) {
            var env = new HashMap<>(safe);
            env.putAll(unsafe);
            try (var gateway = gateway(env).withCopyFileToContainer(MountableFile.forHostPath(tls), "/etc/nginx/tls")) {
                gateway.start();
                assertThat(gateway.getLogs(OutputFrame.OutputType.STDERR)).contains("KHÔNG MỞ HTTPS").contains(unsafe.containsKey("SECRETS_SET") ? "thiếu: JWT_SECRET." : "thiếu: " + (unsafe.containsKey("TRUST_USER_HEADER") ? "TRUST_USER_HEADER=false" : "RATE_LIMIT_ENABLED=true"));
                assertThat(gateway.execInContainer("ls", "/etc/nginx/https/http", "/etc/nginx/https/server").getStdout()).doesNotContain(".conf");
                assertThat(get(HttpClient.newHttpClient(), gateway, "http", 8080, "/api/events").body()).contains(UNAVAILABLE);
            }
        }
        try (var gateway = gateway(safe).withCopyFileToContainer(MountableFile.forHostPath(tls), "/etc/nginx/tls")) {
            gateway.start();
            assertThat(get(HttpClient.newHttpClient(), gateway, "http", 8088, "/").statusCode()).isEqualTo(308);
        }
    }

    /** Pebble là bản thử của Let's Encrypt: nó gọi ngược lại cổng HTTP của tên miền rồi mới cấp. Chứng chỉ ở đây chỉ sống 20 giây, nên thấy được cả lần gia hạn. */
    @Test
    void getsAndRenewsItsOwnCertificateForARealDomain() throws Exception {
        String domain = "tickets.example.test";
        try (Network network = Network.newNetwork();
                var authority = new GenericContainer<>("ghcr.io/letsencrypt/pebble:2.10.3").withNetwork(network).withNetworkAliases("pebble").withExposedPorts(14000)
                        .withEnv(Map.of("PEBBLE_VA_NOSLEEP", "1", "PEBBLE_WFE_NONCEREJECT", "0")).withCommand("-config", "/config.json")
                        .withCopyToContainer(Transferable.of("""
                                {"pebble": {"listenAddress": "0.0.0.0:14000", "managementListenAddress": "0.0.0.0:15000", "certificate": "test/certs/localhost/cert.pem",
                                 "privateKey": "test/certs/localhost/key.pem", "httpPort": 8088, "tlsPort": 8443, "retryAfter": {"authz": 1, "order": 1},
                                 "profiles": {"default": {"description": "short", "validityPeriod": 20}}}}"""), "/config.json").waitingFor(Wait.forLogMessage(".*Listening on.*", 1))) {
            authority.start();
            Path trust = dir.resolve("pebble.pem");
            authority.copyFileFromContainer("/test/certs/pebble.minica.pem", trust.toString());
            try (var gateway = gateway(Map.of("HTTPS_DOMAIN", domain, "HTTPS_EMAIL", "ops@example.test", "ACME_DIRECTORY", "https://pebble:14000/dir", "HTTPS_PORT", "443"))
                    .withNetwork(network).withNetworkAliases(domain).withCopyFileToContainer(MountableFile.forHostPath(trust, 0644), "/pebble.pem")) {
                gateway.start();
                X509Certificate first = awaitCertificate(gateway, null);
                assertThat(first.getSubjectAlternativeNames()).anyMatch(n -> n.contains(domain));
                assertThat(get(HttpClient.newHttpClient(), gateway, "http", 8088, "/x").headers().firstValue("Location")).contains("https://" + domain + "/x");
                assertThat(awaitCertificate(gateway, first).getNotAfter()).isAfter(first.getNotAfter());
            }
        }
    }

    private static X509Certificate awaitCertificate(GenericContainer<?> gateway, X509Certificate other) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            var seen = served(gateway);
            if (seen != null && !seen.equals(other)) {
                return seen;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("No new certificate\n" + gateway.getLogs());
    }

    /** Bắt tay mà không kiểm tra người cấp. */
    private static X509Certificate served(GenericContainer<?> gateway) throws Exception {
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[] { new X509ExtendedTrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] c, String a, java.net.Socket s) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] c, String a, java.net.Socket s) {
            }

            @Override
            public void checkClientTrusted(X509Certificate[] c, String a, javax.net.ssl.SSLEngine e) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] c, String a, javax.net.ssl.SSLEngine e) {
            }

            @Override
            public void checkClientTrusted(X509Certificate[] c, String a) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] c, String a) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        } }, null);
        try (var socket = (javax.net.ssl.SSLSocket) tls.getSocketFactory().createSocket(gateway.getHost(), gateway.getMappedPort(8443))) {
            socket.setSoTimeout(3000);
            socket.startHandshake();
            return (X509Certificate) socket.getSession().getPeerCertificates()[0];
        } catch (java.io.IOException notYet) {
            return null;
        }
    }
}
