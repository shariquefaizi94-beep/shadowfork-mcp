package io.github.shariquefaizi.shadowfork;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.shariquefaizi.shadowfork.ingest.Scrubber;
import io.github.shariquefaizi.shadowfork.ingest.TrafficIngestor;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficCorpus;
import io.github.shariquefaizi.shadowfork.model.ShadowForkModels.TrafficFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class TrafficIngestorTest {

    private final TrafficIngestor ingestor = new TrafficIngestor();

    @Test
    void detectsNdjsonAndScrubsHeadersAndNestedFields() {
        TrafficCorpus corpus = ingestor.ingest("""
                {"id":"a","method":"post","path":"/orders?token=t0psecret&page=2","headers":{"authorization":"Bearer x","COOKIE":"s=1","X-Api-Key":"k","Accept":"application/json"},"body":{"customerEmail":"ava@example.com","items":[{"card_number":"4111","sku":"A"}],"auth":{"password":"p","Token":{"raw":"r"}}}}

                {"method":"GET","path":"/health"}
                """, null);

        assertThat(corpus.format()).isEqualTo(TrafficFormat.NDJSON);
        assertThat(corpus.summary().requestCount()).isEqualTo(2);
        assertThat(corpus.summary().headersStripped()).isEqualTo(3);
        assertThat(corpus.summary().fieldsRedacted()).isEqualTo(5);

        var request = corpus.requests().get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.target()).isEqualTo("/orders?token=%5BREDACTED%5D&page=2");
        assertThat(request.headers()).containsOnlyKeys("Accept");
        assertThat(request.body())
                .contains("\"customerEmail\":\"[REDACTED]\"", "\"card_number\":\"[REDACTED]\"", "\"sku\":\"A\"")
                .doesNotContain("ava@example.com", "4111", "\"raw\"");
        assertThat(corpus.requests().get(1).id()).isEqualTo("req-0002");
    }

    @Test
    void detectsHarAndDropsTheCapturedHost() {
        TrafficCorpus corpus = ingestor.ingest("""
                {"log":{"version":"1.2","entries":[{"request":{
                  "method":"POST","url":"https://prod.example.com/api/pay?cvv=123",
                  "headers":[{"name":":authority","value":"prod.example.com"},{"name":"Host","value":"prod.example.com"},
                             {"name":"X-Auth-Token","value":"abc"},{"name":"X-Tenant","value":"t1"}],
                  "postData":{"mimeType":"application/x-www-form-urlencoded","text":"phone=555&amount=10"}}}]}}
                """, null);

        assertThat(corpus.format()).isEqualTo(TrafficFormat.HAR);
        var request = corpus.requests().get(0);
        assertThat(request.target()).isEqualTo("/api/pay?cvv=%5BREDACTED%5D");
        assertThat(request.headers()).containsOnlyKeys("X-Tenant");
        assertThat(request.body()).isEqualTo("phone=%5BREDACTED%5D&amount=10");
        assertThat(corpus.summary().headersStripped()).isEqualTo(1);
        assertThat(corpus.summary().fieldsRedacted()).isEqualTo(2);
    }

    @Test
    void scrubsPrefixedCredentialNamesButKeepsFlagsAndPaging() {
        for (String header : List.of("X-CSRF-Token", "X-Amz-Security-Token", "X-Goog-Api-Key", "Client-Secret")) {
            assertThat(Scrubber.isSensitiveHeader(header)).as(header).isTrue();
        }
        for (String field : List.of("access_token", "refreshToken", "client_secret", "userEmail", "phoneNumber",
                "newPassword", "x-api-key")) {
            assertThat(Scrubber.isSensitiveField(field)).as(field).isTrue();
        }
        for (String field : List.of("nextPageToken", "page_token", "maxTokens", "headphone", "emailVerified")) {
            assertThat(Scrubber.isSensitiveField(field)).as(field).isFalse();
        }
        var corpus = ingestor.ingest("{\"path\":\"/n\",\"body\":{\"sendEmail\":true}}", null);
        assertThat(corpus.requests().get(0).body()).isEqualTo("{\"sendEmail\":true}");
    }

    @Test
    void rejectsBadInputWithoutEchoingIt() {
        assertThatThrownBy(() -> ingestor.ingest("{\"path\":\"/ok\"}\nBearer sk-live-123", null))
                .hasMessageContaining("Line 2").hasMessageNotContaining("sk-live-123");
        assertThatThrownBy(() -> ingestor.ingest("  ", null)).hasMessageContaining("empty");
        assertThatThrownBy(() -> ingestor.ingest("{\"path\":\"@evil.example/x\"}", null))
                .hasMessageContaining("Line 1");
    }
}
