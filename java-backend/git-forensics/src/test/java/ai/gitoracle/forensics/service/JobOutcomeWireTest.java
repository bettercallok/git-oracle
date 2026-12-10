package ai.gitoracle.forensics.service;

import ai.gitoracle.core.kafka.KafkaTopics;
import ai.gitoracle.core.kafka.event.JobOutcomeEvent;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.io.InputStream;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The orchestrator sends JobOutcomeEvent with Spring's JsonSerializer (type in a header); this
 * service reads it with a JsonDeserializer limited to the packages its application.yml trusts.
 * A new event class outside them would be refused at runtime, one message at a time.
 */
class JobOutcomeWireTest {

    @Test
    void theOrchestratorsEventDeserializesHereWithTheConfiguredTrustedPackages() throws Exception {
        String trusted;
        try (InputStream yml = getClass().getResourceAsStream("/application.yml")) {
            String text = new String(yml.readAllBytes());
            int at = text.indexOf("spring.json.trusted.packages:");
            trusted = text.substring(at + "spring.json.trusted.packages:".length(), text.indexOf('\n', at)).strip();
        }
        JobOutcomeEvent sent = JobOutcomeEvent.builder().jobId(UUID.randomUUID()).tenantId(UUID.randomUUID())
            .repoUrl("https://github.com/o/r").state("PR_MERGED").prUrl("https://github.com/o/r/pull/1")
            .rootCommit("abc").patch("--- a/x\n+++ b/x\n").changedAtMillis(42).build();

        RecordHeaders headers = new RecordHeaders();
        byte[] bytes;
        try (JsonSerializer<Object> serializer = new JsonSerializer<>()) {
            bytes = serializer.serialize(KafkaTopics.JOB_OUTCOME, headers, sent);
        }
        try (JsonDeserializer<Object> deserializer = new JsonDeserializer<>()) {
            deserializer.configure(Map.of(JsonDeserializer.TRUSTED_PACKAGES, trusted), false);
            Object received = deserializer.deserialize(KafkaTopics.JOB_OUTCOME, headers, bytes);
            assertThat(received).isInstanceOf(JobOutcomeEvent.class).isEqualTo(sent);
        }
    }
}
