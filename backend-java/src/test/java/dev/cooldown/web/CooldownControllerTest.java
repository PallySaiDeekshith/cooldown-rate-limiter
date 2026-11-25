package dev.cooldown.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class CooldownControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void healthAndApisReturnExpectedJavaMetadataAndFivePresets() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.runtimeVersion", startsWith("Java")))
                .andExpect(jsonPath("$.apiCount").value(5));

        mockMvc.perform(get("/api/game/apis"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.apis", hasSize(5)))
                .andExpect(jsonPath("$.apis[0].preset.id").value("matchmaking"))
                .andExpect(jsonPath("$.apis[4].preset.id").value("chat"));
    }

    @Test
    void enforcesPerPlayerIsolationHeadersAndResetEndpoint() throws Exception {
        // Clear state first
        mockMvc.perform(post("/api/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope\":\"all\"}"))
                .andExpect(status().isOk());

        // Reward claim default: limit 3 / 10s
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/game/rewards/claim")
                            .header("x-player-id", "alice")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("RateLimit-Limit", "3"))
                    .andExpect(header().string("RateLimit-Remaining", String.valueOf(2 - i)));
        }

        // 4th request for alice returns 429 with Retry-After
        mockMvc.perform(post("/api/game/rewards/claim")
                        .header("x-player-id", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("RateLimit-Remaining", "0"))
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        // Bob is completely unaffected
        mockMvc.perform(post("/api/game/rewards/claim")
                        .header("x-player-id", "bob")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        // Reset only alice
        mockMvc.perform(post("/api/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope\":\"player\",\"apiId\":\"rewards\",\"playerId\":\"alice\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cleared").value(true));

        // Alice allowed again; reset full session afterward
        mockMvc.perform(post("/api/game/rewards/claim")
                        .header("x-player-id", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/reset")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope\":\"all\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void boundaryBurstEndpointReturnsExactTenFiveSixCounts() throws Exception {
        mockMvc.perform(post("/api/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"boundary-burst\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("boundary-burst"))
                .andExpect(jsonPath("$.results[?(@.algorithm=='fixed-window')].allowed").value(contains(10)))
                .andExpect(jsonPath("$.results[?(@.algorithm=='sliding-window-counter')].allowed").value(contains(5)))
                .andExpect(jsonPath("$.results[?(@.algorithm=='token-bucket')].allowed").value(contains(6)));
    }

    @Test
    void botAttackBlocksBotWhileNormalPlayersAreUnaffected() throws Exception {
        mockMvc.perform(post("/api/simulate/bot-attack")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiId\":\"matchmaking\",\"algorithm\":\"sliding-window-counter\",\"botRequests\":15,\"normalRequestsPerPlayer\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.simulated").value(true))
                .andExpect(jsonPath("$.players[?(@.role=='bot')].blocked").value(contains(greaterThan(0))))
                .andExpect(jsonPath("$.players[?(@.role=='normal')].blocked").value(everyItem(equalTo(0))));
    }

    @Test
    void rejectsInvalidPolicyUpdatesAndSupportsDeterministicBenchmarks() throws Exception {
        mockMvc.perform(patch("/api/game/apis/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"config\":{\"limit\":0}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_CONFIG"));

        String benchBody = "{\"requestCount\":50,\"limit\":5,\"windowMs\":10000,\"pattern\":\"boundary-clustered\",\"seed\":42,\"tokenBucketCapacity\":5,\"tokenBucketRefillRatePerSecond\":0.5,\"includeNaiveBaseline\":true,\"clientCount\":1}";
        mockMvc.perform(post("/api/benchmark/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(benchBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results", hasSize(4)));
    }

    @Test
    void adminResetClearsAllStateAndDemoTrafficDoesNotPileUp() throws Exception {
        // Generate demo traffic twice and verify totals stay identical (never pile up).
        mockMvc.perform(post("/api/demo-traffic")).andExpect(status().isOk());
        mockMvc.perform(post("/api/demo-traffic")).andExpect(status().isOk());

        mockMvc.perform(get("/api/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRequests").value(70))
                .andExpect(jsonPath("$.simulatedRequests").value(70));

        // Add a benchmark history run.
        String benchBody = "{\"requestCount\":50,\"limit\":5,\"windowMs\":10000,\"pattern\":\"uniform\",\"seed\":42,\"tokenBucketCapacity\":5,\"tokenBucketRefillRatePerSecond\":0.5,\"includeNaiveBaseline\":true,\"clientCount\":1}";
        mockMvc.perform(post("/api/benchmark/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(benchBody))
                .andExpect(status().isOk());

        // Admin reset clears everything.
        mockMvc.perform(post("/api/admin/reset"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mockMvc.perform(get("/api/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRequests").value(0))
                .andExpect(jsonPath("$.realRequests").value(0))
                .andExpect(jsonPath("$.simulatedRequests").value(0))
                .andExpect(jsonPath("$.activeClients").value(0))
                .andExpect(jsonPath("$.trafficSeries", hasSize(0)));

        mockMvc.perform(get("/api/benchmark/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.history", hasSize(0)));
    }
}
