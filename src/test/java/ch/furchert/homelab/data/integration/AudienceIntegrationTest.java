package ch.furchert.homelab.data.integration;

import ch.furchert.homelab.data.AbstractIntegrationTest;
import ch.furchert.homelab.data.support.TestJwks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The decoder requires {@code aud} to contain {@code furchert-ch} (#25), with the value from the production
 * {@code application.yaml}. Interim: auth-service sets {@code aud} to the requesting client's id for
 * {@code client_credentials} tokens, so the value names the caller, not this service (homelab-auth-service#101).
 * Both APIs share the decoder. Real RS256 JWTs against the test JWKS.
 */
class AudienceIntegrationTest extends AbstractIntegrationTest {

    private static final String NETMON_STATUS = "/api/netmon/status";
    private static final String WEBANALYTICS_STATUS = "/api/webanalytics/status";

    @Autowired
    MockMvc mockMvc;

    /** All claims of the token auth-service issues to furchert-ch today: one scope per token, no role, no azp. */
    private static String liveFurchertChToken(String scope) {
        return TestJwks.token(c -> c
                .audience(List.of("furchert-ch"))
                .claim("scope", List.of(scope))
                .notBefore(Instant.now())
                .id(UUID.randomUUID().toString()));
    }

    private ResultActions call(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    @ParameterizedTest
    @CsvSource({NETMON_STATUS + ",netmon:read", WEBANALYTICS_STATUS + ",analytics:read"})
    void liveFurchertChToken_isAccepted(String path, String scope) throws Exception {
        call(path, liveFurchertChToken(scope)).andExpect(status().isOk());
    }

    @Test
    void oneOfSeveralAudiencesMatches_isAccepted() throws Exception {
        String token = TestJwks.token(c -> c.audience(List.of("https://other.example", "furchert-ch")));
        call(NETMON_STATUS, token).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"grafana", "device-service", "data-service", "https://mcp.furchert.ch/mcp"})
    void otherAudience_is401(String audience) throws Exception {
        // Scope and sub would pass; aud alone decides.
        String token = TestJwks.token(c -> c.audience(List.of(audience)));
        call(NETMON_STATUS, token)
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthorized"))
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void missingAudience_is401() throws Exception {
        String token = TestJwks.token(c -> c.claims(claims -> claims.remove("aud")));
        call(NETMON_STATUS, token).andExpect(status().isUnauthorized());
    }

    @Test
    void otherOrMissingAudience_onWebAnalytics_is401() throws Exception {
        String other = TestJwks.token(c -> c.claim("scope", List.of("analytics:read")).audience(List.of("grafana")));
        String missing = TestJwks.token(c -> c.claim("scope", List.of("analytics:read"))
                .claims(claims -> claims.remove("aud")));
        call(WEBANALYTICS_STATUS, other).andExpect(status().isUnauthorized());
        call(WEBANALYTICS_STATUS, missing).andExpect(status().isUnauthorized());
    }
}
