package com.cezar.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.cezar.orders.support.Containers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * compose.yaml is where Dependabot updates the images. The tests, CI and the server's start-up script name some of the
 * same images, and nothing updates those, so this fails the build when they drift apart: otherwise the tests would
 * prove one Kafka while the demo runs another.
 */
class ImageVersionsTest {

    private static final Pattern IMAGE = Pattern.compile("(?:postgres|apache/kafka|prom/prometheus|prom/alertmanager)"
            + ":[\\w.-]+@sha256:[0-9a-f]{64}");

    @Test
    void the_tests_run_the_same_postgres_and_kafka_as_compose() throws IOException {
        var compose = images("compose.yaml");

        assertThat(compose).anyMatch(image -> image.startsWith(Containers.POSTGRES + "@"));
        assertThat(compose).anyMatch(image -> image.startsWith(Containers.KAFKA + "@"));
    }

    @Test
    void ci_and_the_server_pin_the_same_digests_as_compose() throws IOException {
        var compose = images("compose.yaml");

        assertThat(compose).containsAll(images(".github/workflows/ci.yml"));
        assertThat(compose).containsAll(images("infra/user-data.sh"));
        assertThat(images(".github/workflows/ci.yml")).hasSize(2);
        assertThat(images("infra/user-data.sh")).hasSize(1);
    }

    private static Set<String> images(String file) throws IOException {
        var found = new TreeSet<String>();
        IMAGE.matcher(Files.readString(Path.of(file))).results().forEach(match -> found.add(match.group()));
        return found;
    }
}
