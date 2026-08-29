package com.zubairmuwwakil.marketdata.service.quote;

import com.zubairmuwwakil.marketdata.model.AssetClass;
import com.zubairmuwwakil.marketdata.model.dto.QuoteBatch;
import com.zubairmuwwakil.marketdata.model.dto.QuoteStatus;
import com.zubairmuwwakil.marketdata.model.dto.SymbolQuote;
import com.zubairmuwwakil.marketdata.repository.TrackedSymbolRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The sweep is the mechanism that makes "cache last-known" a guarantee instead of
 * a hope, so its outcome has to be observable by whoever triggers it.
 *
 * <p>It was previously {@code void} and fire-and-forget on an {@code @Scheduled}
 * timer — which on a spun-down free-plan instance never fired at all. Nobody
 * noticed for weeks, because a sweep that never runs and a sweep that runs
 * perfectly look identical from outside.
 */
class QuoteRefreshJobTest {

    private QuoteService quoteService;
    private TrackedSymbolRepository tracked;
    private QuoteRefreshJob job;

    @BeforeEach
    void setUp() {
        quoteService = mock(QuoteService.class);
        tracked = mock(TrackedSymbolRepository.class);
        job = new QuoteRefreshJob(quoteService, tracked, 90, 50);
    }

    private TrackedSymbolRepository.TrackedSymbol symbol(String symbol) {
        return new TrackedSymbolRepository.TrackedSymbol(
                symbol, "EQUITY", Instant.EPOCH, Instant.EPOCH, 1L, Instant.EPOCH, "FRESH");
    }

    private SymbolQuote quote(String symbol, QuoteStatus status, String reason) {
        return new SymbolQuote(symbol, status, new BigDecimal("1.00"), "USD",
                LocalDate.of(2026, 8, 13), "YAHOO", null, 0, reason);
    }

    @Test
    void aSweepReportsWhatItWarmedSoTheTriggerCanTellItWorked() {
        when(tracked.findForRefresh(anyInt())).thenReturn(List.of(
                symbol("AAPL"),
                symbol("VFV.TO")));
        when(quoteService.quote(any(), any(AssetClass.class), anyBoolean())).thenReturn(new QuoteBatch(
                "daily-close", LocalDate.of(2026, 8, 13),
                List.of(quote("AAPL", QuoteStatus.FRESH, null),
                        quote("VFV.TO", QuoteStatus.FRESH, null)),
                List.of()));

        QuoteRefreshJob.SweepReport report = job.refreshTrackedSymbols();

        assertThat(report.symbols()).isEqualTo(2);
        assertThat(report.fresh()).isEqualTo(2);
        assertThat(report.stale()).isZero();
        assertThat(report.ok()).isTrue();
    }

    @Test
    void aSweepThatResolvedNothingReportsNotOkWithTheCausesThatExplainWhy() {
        when(tracked.findForRefresh(anyInt())).thenReturn(List.of(
                symbol("AAPL")));
        when(quoteService.quote(any(), any(AssetClass.class), anyBoolean())).thenReturn(new QuoteBatch(
                "daily-close", LocalDate.of(2026, 8, 13),
                List.of(quote("AAPL", QuoteStatus.STALE, "provider_deadline_exceeded")),
                List.of()));

        QuoteRefreshJob.SweepReport report = job.refreshTrackedSymbols();

        assertThat(report.ok()).isFalse();
        assertThat(report.stale()).isEqualTo(1);
        assertThat(report.causes()).containsEntry("provider_deadline_exceeded", 1);
    }

    @Test
    void anEmptyDemandSetIsHealthyRatherThanAFailure() {
        when(tracked.findForRefresh(anyInt())).thenReturn(List.of());

        QuoteRefreshJob.SweepReport report = job.refreshTrackedSymbols();

        assertThat(report.symbols()).isZero();
        assertThat(report.ok()).isTrue();
    }

    @Test
    void theTimerEntrypointIsVoidAndStillRunsTheSweep() {
        when(tracked.findForRefresh(anyInt())).thenReturn(List.of(symbol("AAPL")));
        when(quoteService.quote(any(), any(AssetClass.class), anyBoolean())).thenReturn(new QuoteBatch(
                "daily-close", LocalDate.of(2026, 8, 13),
                List.of(quote("AAPL", QuoteStatus.FRESH, null)), List.of()));

        // Spring's @Scheduled contract is a void, no-arg method. Keeping the timer
        // on its own wrapper means the reporting method is free to return a value
        // for the HTTP trigger without anyone gambling on how tolerant Spring is.
        job.scheduledRefresh();

        verify(quoteService).quote(List.of("AAPL"), AssetClass.EQUITY, true);
    }

    @Test
    void theSweepForcesAProviderCallSoAWrongCacheCanRepairItself() {
        when(tracked.findForRefresh(anyInt())).thenReturn(List.of(symbol("AAPL")));
        when(quoteService.quote(any(), any(AssetClass.class), anyBoolean())).thenReturn(new QuoteBatch(
                "daily-close", LocalDate.of(2026, 8, 13),
                List.of(quote("AAPL", QuoteStatus.FRESH, null)), List.of()));

        job.refreshTrackedSymbols();

        // Not the cache-first overload: a sweep that defers to the cache cannot fix
        // a cache holding an intraday price as the day's close.
        verify(quoteService).quote(List.of("AAPL"), AssetClass.EQUITY, true);
    }
}
