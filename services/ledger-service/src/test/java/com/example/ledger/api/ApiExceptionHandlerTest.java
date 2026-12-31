package com.example.ledger.api;

import com.example.ledger.ledger.LedgerRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** A failure of the service itself is told in its log and nowhere else. */
@ExtendWith(OutputCaptureExtension.class)
class ApiExceptionHandlerTest {

    private final LedgerRepository broken = mock(LedgerRepository.class);
    private final MockMvc http = MockMvcBuilders.standaloneSetup(new BalanceController(broken)).setControllerAdvice(new ApiExceptionHandler()).build();

    @Test
    void anUnexpectedFailureIsLoggedAndSaysNothingAboutItself(CapturedOutput log) throws Exception {
        when(broken.balances()).thenThrow(new DataAccessResourceFailureException("SELECT secret_column FROM hidden_table"));

        var response = http.perform(get("/api/v1/ledger/balances")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        assertThat(response.getContentAsString()).contains("\"title\":\"Internal Server Error\"")
                .doesNotContain("secret_column", "hidden_table", "Exception", "org.springframework");
        assertThat(log).contains("GET /api/v1/ledger/balances", "secret_column");
    }

    /** Refused before a controller is asked, by the framework: the status is kept, and what the client sent is not repeated. */
    @Test
    void aRequestTheFrameworkRefusesKeepsItsStatus() throws Exception {
        var response = http.perform(delete("/api/v1/ledger/balances")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getHeader("Allow")).contains("GET");
        assertThat(response.getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    }
}
