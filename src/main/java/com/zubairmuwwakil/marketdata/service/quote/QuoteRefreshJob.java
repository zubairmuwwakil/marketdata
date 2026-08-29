package com.zubairmuwwakil.marketdata.service.quote;

import com.zubairmuwwakil.marketdata.model.AssetClass;
import com.zubairmuwwakil.marketdata.model.dto.QuoteBatch;
import com.zubairmuwwakil.marketdata.model.dto.QuoteStatus;
import com.zubairmuwwakil.marketdata.repository.TrackedSymbolRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps demand-registered symbols warm so "cache last-known" is a real guarantee
 * rather than a hopeful one.
 *
 * <p>Without this, a symbol is only ever as fresh as the last time somebody asked
 * about it, and the first consumer of the day always pays a live fetch — exactly
 * the hard dependency on a live fetch that E4 forbids. Runs after the US close,
 * in batches sized to the per-request cap.
 */
@Service
@Profile("!demo")
public class QuoteRefreshJob {

    private static final Logger log = LoggerFactory.getLogger(QuoteRefreshJob.class);

    private final QuoteService quoteService;
    private final TrackedSymbolRepository trackedSymbolRepository;
    private final int maxSymbols;
    private final int retentionDays;

    public QuoteRefreshJob(QuoteService quoteService,
                           TrackedSymbolRepository trackedSymbolRepository,
                           @Value("${marketdata.retention.tracked-symbol-days:90}") int retentionDays,
                           @Value("${marketdata.providers.yahoo.max-symbols-per-request:50}") int maxSymbols) {
        this.quoteService = quoteService;
        this.trackedSymbolRepository = trackedSymbolRepository;
        this.retentionDays = retentionDays;
        this.maxSymbols = maxSymbols;
    }

    /**
     * What one sweep achieved.
     *
     * <p>Returned rather than logged because the timer below cannot be trusted to
     * fire: on a free-plan instance that spins down when idle, a container asleep
     * at 22:30 UTC runs no {@code @Scheduled} method, and a sweep that never ran
     * is indistinguishable from one that ran perfectly. The HTTP trigger in
     * QuoteSweepController exists so an external scheduler can drive this and read
     * back proof it worked.
     *
     * @param causes histogram of why non-FRESH symbols were not fresh, keyed by the
     *               {@code CAUSE_*} vocabulary in QuoteService
     */
    public record SweepReport(int symbols, int fresh, int stale, int unavailable, Map<String, Integer> causes) {
        /** A sweep is healthy when it warmed everything it was asked to warm. */
        public boolean ok() {
            return symbols == 0 || fresh == symbols;
        }
    }

    /**
     * Timer entrypoint: 22:30 UTC, after the US close and before the retention
     * sweep at 02:30.
     *
     * <p><strong>Treat this as a fallback, not the mechanism.</strong> On a host
     * that spins down when idle, a sleeping container fires no timers, so this
     * method did not run in production at all between deploy and 2026-08-27. The
     * load-bearing trigger is {@code POST /api/v1/admin/quote-sweep}, driven by an
     * external scheduler that notices when it fails.
     *
     * <p>Void and no-arg because that is Spring's {@code @Scheduled} contract;
     * {@link #refreshTrackedSymbols()} carries the return value for HTTP callers.
     */
    @Scheduled(cron = "${marketdata.providers.refresh-cron:0 30 22 * * *}")
    public void scheduledRefresh() {
        refreshTrackedSymbols();
    }

    /** Warms every demand-registered symbol and reports what it achieved. */
    public SweepReport refreshTrackedSymbols() {
        List<TrackedSymbolRepository.TrackedSymbol> tracked =
                trackedSymbolRepository.findForRefresh(Integer.MAX_VALUE);
        if (tracked.isEmpty()) {
            log.info("[quote-sweep] no demand-registered symbols; nothing to warm");
            return new SweepReport(0, 0, 0, 0, Map.of());
        }

        Map<AssetClass, List<String>> byAssetClass = new LinkedHashMap<>();
        for (TrackedSymbolRepository.TrackedSymbol symbol : tracked) {
            AssetClass assetClass = AssetClass.EQUITY;
            if (symbol.assetClass() != null) {
                try {
                    assetClass = AssetClass.valueOf(symbol.assetClass().toUpperCase());
                } catch (IllegalArgumentException ignored) {}
            }
            byAssetClass.computeIfAbsent(assetClass, k -> new ArrayList<>()).add(symbol.symbol());
        }

        int fresh = 0;
        int stale = 0;
        int unavailable = 0;
        Map<String, Integer> causes = new LinkedHashMap<>();

        for (var entry : byAssetClass.entrySet()) {
            AssetClass assetClass = entry.getKey();
            List<String> symbols = entry.getValue();

            for (int start = 0; start < symbols.size(); start += maxSymbols) {
                List<String> batch = symbols.subList(start, Math.min(start + maxSymbols, symbols.size()));
                // Forced: the sweep exists to correct the cache, so it must not ask the
                // cache for permission to run. See QuoteService#quote(..., forceRefresh).
                QuoteBatch result = quoteService.quote(batch, assetClass, true);
                for (var quote : result.quotes()) {
                    if (quote.status() == QuoteStatus.FRESH) fresh++;
                    if (quote.status() == QuoteStatus.STALE) stale++;
                    if (quote.status() == QuoteStatus.UNAVAILABLE) unavailable++;
                    if (quote.status() != QuoteStatus.FRESH && quote.reason() != null) {
                        causes.merge(quote.reason(), 1, Integer::sum);
                    }
                }
            }
        }

        SweepReport report = new SweepReport(tracked.size(), fresh, stale, unavailable, Map.copyOf(causes));
        log.info("[quote-sweep] {} symbols swept across {} asset classes, {} fresh, {} stale, {} unavailable, causes={}",
                tracked.size(), byAssetClass.size(), fresh, stale, unavailable, causes);
        if (!report.ok()) {
            log.warn("[quote-sweep] {}/{} symbol(s) not warmed — consumers will see STALE. Causes: {}",
                    tracked.size() - fresh, tracked.size(), causes);
        }
        return report;
    }

    /** Retires symbols nobody has asked about in a long time. The demand set should
     *  reflect current interest, not accumulate forever. */
    @Scheduled(cron = "0 45 2 * * *")
    public void retireStaleSymbols() {
        int removed = trackedSymbolRepository.retireUnrequestedBefore(LocalDate.now().minusDays(retentionDays));
        if (removed > 0) {
            log.info("[quote-sweep] retired {} symbols unrequested for {} days", removed, retentionDays);
        }
    }
}
