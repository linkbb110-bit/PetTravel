package com.nfu.pettravel.ai.knowledge.managed;

import org.junit.jupiter.api.Test;
import com.github.dockerjava.api.model.ExposedPort;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class QdrantKnowledgeStoreTest {
    @Container
    static final GenericContainer<?> QDRANT = new GenericContainer<>("qdrant/qdrant:v1.16.3")
            .withExposedPorts(6333).withEnv("QDRANT__TELEMETRY_DISABLED", "true").waitingFor(Wait.forHttp("/readyz"));

    @Test
    void filtersPersistsAndDeletesByExactVersion() {
        var store = store();
        var profile = new VectorProfile("synthetic:fixture-v1", 3, "chunks-1");
        UUID book = UUID.randomUUID();
        UUID document = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        UUID generation = UUID.randomUUID();
        UUID chunk = UUID.randomUUID();
        var point = new QdrantKnowledgeStore.Point(chunk, book, document, version, generation, new float[]{1, 0, 0});
        store.upsert(profile, List.of(point, new QdrantKnowledgeStore.Point(UUID.randomUUID(), book, document,
                UUID.randomUUID(), UUID.randomUUID(), new float[]{1, 0, 0})));
        store.upsert(profile, List.of(point));
        assertThat(store.count(profile, generation)).isEqualTo(1);
        assertThat(store.search(profile, new float[]{1, 0, 0}, List.of(generation), 4, .6))
                .extracting(QdrantKnowledgeStore.Hit::chunk).containsExactly(chunk);
        QDRANT.getDockerClient().restartContainerCmd(QDRANT.getContainerId()).exec();
        var binding = QDRANT.getDockerClient().inspectContainerCmd(QDRANT.getContainerId()).exec()
                .getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(6333))[0];
        var restored = address(binding.getHostPortSpec());
        var until = java.time.Instant.now().plusSeconds(15);
        while (!restored.healthy() && java.time.Instant.now().isBefore(until)) {
            try { Thread.sleep(200); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
        }
        assertThat(restored.count(profile, generation)).isEqualTo(1);
        assertThat(restored.count(new VectorProfile("synthetic:other", 3, "chunks-1"), generation)).isZero();
        restored.deleteVersion(profile, document, version, generation);
        assertThat(restored.count(profile, generation)).isZero();
        assertThatThrownBy(() -> store.upsert(profile, List.of(new QdrantKnowledgeStore.Point(chunk, book, document,
                version, generation, new float[]{1, 0})))).isInstanceOf(IllegalArgumentException.class);
        assertThat(restored.healthy()).isTrue();
    }

    private static QdrantKnowledgeStore store() {
        return address(QDRANT.getMappedPort(6333).toString());
    }

    private static QdrantKnowledgeStore address(String port) {
        return new QdrantKnowledgeStore(URI.create("http://" + QDRANT.getHost() + ":" + port), "");
    }
}
