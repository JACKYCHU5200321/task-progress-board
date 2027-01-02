package com.example.backend;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(
        locations = "classpath:application-test.properties",
        properties = "app.security.access-token=actiduo-test-secret-2027"
)
class ApiAuthSecurityTests {

    private static final String VALID_BEARER = "Bearer actiduo-test-secret-2027";

    @Autowired
    private MockMvc mockMvc;

    @Test
    void whitelistedEndpointsBypassAuthAndAuthStatusReflectsHeader() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/auth/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authRequired").value(true))
                .andExpect(jsonPath("$.authenticated").value(false));

        mockMvc.perform(get("/api/auth/status")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authRequired").value(true))
                .andExpect(jsonPath("$.authenticated").value(true));

        mockMvc.perform(options("/api/tasks"))
                .andExpect(status().isOk());
    }

    @Test
    void verifyEndpointRejectsInvalidTokenAndAcceptsValidToken() throws Exception {
        mockMvc.perform(post("/api/auth/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"wrong-token\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.valid").value(false));

        mockMvc.perform(post("/api/auth/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"actiduo-test-secret-2027\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true));
    }

    @Test
    void protectedEndpointsReturn401WithoutValidBearerAnd200WithValidBearer() throws Exception {
        mockMvc.perform(get("/api/projects"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/tasks")
                        .header("Authorization", "Bearer invalid-secret"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/trash"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/agent/messages"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/agent/actions/pending"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/agent/memories"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/projects")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/tasks")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/trash")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/agent/messages")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/agent/actions/pending")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/agent/memories")
                        .header("Authorization", VALID_BEARER))
                .andExpect(status().isOk());
    }
}
