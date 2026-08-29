package com.zubairmuwwakil.marketdata.controller;

import com.zubairmuwwakil.marketdata.service.quote.QuoteRefreshJob;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The HTTP door onto the warm sweep.
 *
 * <p>It exists because {@code @Scheduled} is not a scheduler on a free-plan
 * instance that spins down when idle — a sleeping container fires no timers. An
 * external scheduler (QStash, from In Unity) drives this instead, which also gives
 * the sweep something {@code @Scheduled} never had: a caller who finds out when it
 * fails.
 */
class QuoteSweepControllerTest {

    private final QuoteRefreshJob job = mock(QuoteRefreshJob.class);
    private final QuoteSweepController controller = new QuoteSweepController(job);

    @Test
    void aHealthySweepAnswers200SoTheSchedulerStopsRetrying() {
        when(job.refreshTrackedSymbols())
                .thenReturn(new QuoteRefreshJob.SweepReport(4, 4, 0, 0, Map.of()));

        ResponseEntity<Map<String, Object>> response = controller.sweep();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("ok", true).containsEntry("fresh", 4);
        verify(job).refreshTrackedSymbols();
    }

    @Test
    void aSweepThatWarmedNothingAnswers503SoTheFailureIsLoudNotLogged() {
        when(job.refreshTrackedSymbols()).thenReturn(new QuoteRefreshJob.SweepReport(
                4, 0, 4, 0, Map.of("provider_deadline_exceeded", 4)));

        ResponseEntity<Map<String, Object>> response = controller.sweep();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody())
                .containsEntry("ok", false)
                .containsEntry("causes", Map.of("provider_deadline_exceeded", 4));
    }
}
