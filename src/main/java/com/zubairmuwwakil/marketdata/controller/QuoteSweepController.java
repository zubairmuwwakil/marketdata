package com.zubairmuwwakil.marketdata.controller;

import com.zubairmuwwakil.marketdata.service.quote.QuoteRefreshJob;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lets an external scheduler drive the warm sweep over HTTP.
 *
 * <p><strong>Why this exists.</strong> {@link QuoteRefreshJob#refreshTrackedSymbols()}
 * is annotated {@code @Scheduled}, and on a free-plan host that spins down when
 * idle that annotation is decorative: a sleeping container runs no timers. The
 * job that was supposed to guarantee "the first consumer of the day never pays a
 * live fetch" had, in practice, never run in production. In Unity's QStash
 * schedule now POSTs here shortly before its own price cron, so the cache is
 * already correct by the time anyone reads it.
 *
 * <p>Sits under {@code /api/v1/admin/**}, which ApiKeyAuthFilter does not treat as
 * public — an API key is required.
 *
 * <p>Answers 503 when the sweep warmed nothing, so a failure is a failed HTTP call
 * the scheduler retries and the caller can alert on, rather than a log line nobody
 * reads.
 */
@RestController
@RequestMapping("/api/v1/admin")
@Profile("!demo")
public class QuoteSweepController {

    private final QuoteRefreshJob refreshJob;

    public QuoteSweepController(QuoteRefreshJob refreshJob) {
        this.refreshJob = refreshJob;
    }

    @PostMapping("/quote-sweep")
    public ResponseEntity<Map<String, Object>> sweep() {
        QuoteRefreshJob.SweepReport report = refreshJob.refreshTrackedSymbols();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", report.ok());
        body.put("symbols", report.symbols());
        body.put("fresh", report.fresh());
        body.put("stale", report.stale());
        body.put("unavailable", report.unavailable());
        body.put("causes", report.causes());

        return ResponseEntity.status(report.ok() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }
}
