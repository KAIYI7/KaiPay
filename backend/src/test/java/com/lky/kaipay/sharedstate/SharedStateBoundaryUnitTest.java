package com.lky.kaipay.sharedstate;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/** Money never waits for Redis: only sign-in, API keys and payer links know that shared state exists. */
class SharedStateBoundaryUnitTest {
    private static final Path MAIN = Path.of("src/main/java/com/lky/kaipay");

    private static Set<String> packagesThatName(String... names) throws IOException {
        var found = new TreeSet<String>();
        try (var files = Files.walk(MAIN)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (List.of(names).stream().anyMatch(source::contains)) found.add(MAIN.relativize(file).getParent().toString().replace('\\', '/'));
            }
        }
        return found;
    }

    @Test void onlyThisPackageUsesRedis() throws IOException {
        assertThat(packagesThatName("io.lettuce", "org.springframework.data.redis", "org.springframework.session")).containsExactly("sharedstate");
    }
    @Test void onlySignInApiKeysAndPayerLinksUseThisPackage() throws IOException {
        assertThat(packagesThatName("com.lky.kaipay.sharedstate")).containsExactly("integration", "security", "sharedstate");
    }
}
