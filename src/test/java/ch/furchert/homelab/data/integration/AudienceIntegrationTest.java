package ch.furchert.homelab.data.integration;

import ch.furchert.homelab.data.AbstractIntegrationTest;
import ch.furchert.homelab.data.support.TestJwks;
import ch.furchert.homelab.data.support.WebAnalyticsFixtures;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Access-token contract (docs/054 §2 to §4): the decoder requires {@code aud} to contain
 * {@code https://data.furchert.ch}, with the value from the production {@code application.yaml}; then each scope opens
 * only its own endpoints. Both APIs share the decoder. Real RS256 JWTs against the test JWKS.
 */
class AudienceIntegrationTest extends AbstractIntegrationTest {

    private static final String NETMON_STATUS = "/api/netmon/status";
    private static final String WEBANALYTICS_STATUS = "/api/webanalytics/status";

    @Autowired
    MockMvc mockMvc;

    /** All claims of a furchert-ch service token (docs/054 §3): one scope per token, no role, no azp. */
    private static String serviceToken(String scope) {
        return TestJwks.token(c -> c
                .claim("scope", List.of(scope))
                .notBefore(Instant.now())
                .id(UUID.randomUUID().toString()));
    }

    private static String tokenWithAudience(String scope, String... audience) {
        return TestJwks.token(c -> c.claim("scope", List.of(scope)).audience(List.of(audience)));
    }

    private ResultActions call(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private ResultActions write(String token) throws Exception {
        return mockMvc.perform(post(WebAnalyticsFixtures.EVENTS).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(WebAnalyticsFixtures.batch(List.of())));
    }

    @ParameterizedTest
    @CsvSource({"netmon:read,200,403,403", "analytics:read,403,200,403", "analytics:write,403,403,200"})
    void eachScopeOpensOnlyItsOwnEndpoints(String scope, int netmon, int read, int write) throws Exception {
        String token = serviceToken(scope);
        call(NETMON_STATUS, token).andExpect(status().is(netmon));
        call(WEBANALYTICS_STATUS, token).andExpect(status().is(read));
        write(token).andExpect(status().is(write));
    }

    @Test
    void ownAudienceAsTheOnlyValue_isAccepted() throws Exception {
        call(NETMON_STATUS, tokenWithAudience("netmon:read", TestJwks.AUDIENCE)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @CsvSource({NETMON_STATUS + ",netmon:read", WEBANALYTICS_STATUS + ",analytics:read"})
    void clientIdAloneAsAudience_is401(String path, String scope) throws Exception {
        call(path, tokenWithAudience(scope, "furchert-ch"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unauthorized"))
                .andExpect(header().string("Cache-Control", "no-store"));
        write(tokenWithAudience("analytics:write", "furchert-ch")).andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {"data-service", "https://data.furchert.ch/", "https://device.furchert.ch",
            "https://auth.furchert.ch/api/v1", "https://mcp.furchert.ch/mcp"})
    void otherAudience_is401(String audience) throws Exception {
        call(NETMON_STATUS, tokenWithAudience("netmon:read", audience)).andExpect(status().isUnauthorized());
        call(WEBANALYTICS_STATUS, tokenWithAudience("analytics:read", audience)).andExpect(status().isUnauthorized());
    }

    @Test
    void missingAudience_is401() throws Exception {
        String netmon = TestJwks.token(c -> c.claims(claims -> claims.remove("aud")));
        String analytics = TestJwks.token(c -> c.claim("scope", List.of("analytics:read"))
                .claims(claims -> claims.remove("aud")));
        call(NETMON_STATUS, netmon).andExpect(status().isUnauthorized());
        call(WEBANALYTICS_STATUS, analytics).andExpect(status().isUnauthorized());
    }

    @Test
    void rightAudienceWithoutTheScope_is403() throws Exception {
        String token = serviceToken("openid");
        call(NETMON_STATUS, token).andExpect(status().isForbidden());
        call(WEBANALYTICS_STATUS, token).andExpect(status().isForbidden());
        write(token).andExpect(status().isForbidden());
    }

    @Test
    void roleBearingTokenWithAnalyticsScopes_is403() throws Exception {
        String read = TestJwks.token(c -> c.claim("role", "USER").claim("scope", List.of("analytics:read")));
        String write = TestJwks.token(c -> c.claim("role", "USER").claim("scope", List.of("analytics:write")));
        call(WEBANALYTICS_STATUS, read).andExpect(status().isForbidden());
        write(write).andExpect(status().isForbidden());
    }
}
