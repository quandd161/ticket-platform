package com.ticketing.ticketing.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/** Trang soát vé phải mở được khi mất mạng: mọi file nó dùng phải có trong danh sách của service worker (ADR-0034). */
class GatePageTests {

    private static final Path STATIC = Path.of("src/main/resources/static");
    private static final Pattern LOCAL_FILE = Pattern.compile("['\"](/[\\w./-]+\\.(?:js|css|svg|png))['\"]");

    private static Set<String> filesNamedIn(String path) throws IOException {
        return LOCAL_FILE.matcher(Files.readString(STATIC.resolve(path.substring(1)))).results().map(m -> m.group(1)).collect(Collectors.toSet());
    }

    @Test
    void theServiceWorkerKeepsEveryFileThePageUses() throws IOException {
        var used = new TreeSet<>(Set.of("/gate.html"));
        var toRead = new ArrayDeque<>(used);
        while (!toRead.isEmpty()) {
            String file = toRead.remove();
            if (!file.startsWith("/vendor/") && !file.endsWith(".svg")) {
                filesNamedIn(file).stream().filter(f -> !f.equals("/gate-sw.js")).filter(used::add).forEach(toRead::add);
            }
        }
        Set<String> kept = new TreeSet<>(filesNamedIn("/gate-sw.js"));
        kept.add("/gate.html"); // không khớp mẫu .js/.css ở trên
        assertThat(Files.readString(STATIC.resolve("gate-sw.js"))).contains("'/gate.html'");
        assertThat(kept).isEqualTo(used);
        // Worker chỉ đi qua service worker khi đường dẫn của nó nằm trong phạm vi đăng ký
        assertThat(used).contains("/gate-decode.js");
    }
}
