package com.zubairmuwwakil.marketdata.service.quote;

import com.zubairmuwwakil.marketdata.config.MarketCalendarProperties;
import com.zubairmuwwakil.marketdata.config.ProviderProperties;
import com.zubairmuwwakil.marketdata.model.AssetClass;
import com.zubairmuwwakil.marketdata.model.KeySource;
import com.zubairmuwwakil.marketdata.model.dto.*;
import com.zubairmuwwakil.marketdata.repository.LatestCandleRepository;
import com.zubairmuwwakil.marketdata.repository.PriceCandleUpsertRepository;
import com.zubairmuwwakil.marketdata.repository.TrackedSymbolRepository;
import com.zubairmuwwakil.marketdata.security.ProviderCredentials;
import com.zubairmuwwakil.marketdata.service.calendar.MarketCalendarService;
import com.zubairmuwwakil.marketdata.service.ingestion.LatestQuoteProvider;
import com.zubairmuwwakil.marketdata.service.ingestion.MarketDataProviderRegistry;
import com.zubairmuwwakil.marketdata.service.ingestion.QuotaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The invariant under test throughout: valuation never hard-depends on a live
 * fetch. Cache last-known, label staleness, fail closed rather than fabricate.
 */
class QuoteServiceTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    /** Thursday 2026-08-13, 17:00 New York — after the close. */
    private static final Instant AFTER_CLOSE =
            ZonedDateTime.of(2026, 8, 13, 17, 0, 0, 0, NY).toInstant();
    /** Same day, 11:00 New York — before the close, so the latest close is Wednesday. */
    private static final Instant BEFORE_CLOSE =
            ZonedDateTime.of(2026, 8, 13, 11, 0, 0, 0, NY).toInstant();

    private LatestCandleRepository latestCandles;
    private PriceCandleUpsertRepository upserts;
    private TrackedSymbolRepository tracked;
    private QuotaService quota;
    private MarketDataProviderRegistry registry;
    private LatestQuoteProvider provider;
    private ProviderProperties providerProperties;
    private MarketCalendarService calendar;

    @BeforeEach
    void setUp() {
        latestCandles = mock(LatestCandleRepository.class);
        upserts = mock(PriceCandleUpsertRepository.class);
        tracked = mock(TrackedSymbolRepository.class);
        quota = mock(QuotaService.class);
        registry = mock(MarketDataProviderRegistry.class);
        provider = mock(LatestQuoteProvider.class);
        providerProperties = new ProviderProperties();
        calendar = new MarketCalendarService(new MarketCalendarProperties());

        when(provider.sourceName()).thenReturn("YAHOO");
        when(registry.quoteProvider(any())).thenReturn(provider);
        when(quota.tryConsumeOneCall(anyString(), anyInt())).thenReturn(true);
    }

    private QuoteService serviceAt(Instant now) {
        return new QuoteService(registry, latestCandles, upserts, tracked, calendar, quota,
                providerProperties, Clock.fixed(now, ZoneOffset.UTC));
    }

    private LatestCandleRepository.LatestCandle cached(String symbol, LocalDate date, String close, String ccy) {
        return new LatestCandleRepository.LatestCandle(symbol, date, new BigDecimal(close), ccy, "YAHOO");
    }

    @Test
    void expectedSessionIsYesterdayBeforeTodaysBellAndTodayAfterIt() {
        assertThat(serviceAt(BEFORE_CLOSE).lastClosedSession()).isEqualTo(LocalDate.of(2026, 8, 12));
        assertThat(serviceAt(AFTER_CLOSE).lastClosedSession()).isEqualTo(LocalDate.of(2026, 8, 13));
    }

    @Test
    void freshCacheIsServedWithoutCallingTheProviderAtAll() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 13), "310.03", "USD")));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.staleTradingDays()).isZero();
            assertThat(q.currency()).isEqualTo("USD");
        });
        verify(provider, never()).fetchLatestClose(anyString());
    }

    @Test
    void providerFailureDegradesToCachedLastKnownLabelledWithItsAge() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("VFV.TO", cached("VFV.TO", LocalDate.of(2026, 8, 10), "142.30", "CAD")));
        when(provider.fetchLatestClose("VFV.TO")).thenThrow(new RuntimeException("Yahoo 503"));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("VFV.TO"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.STALE);
            assertThat(q.close()).isEqualByComparingTo("142.30");
            // Aug 10 Mon -> Aug 13 Thu inclusive of 11, 12, 13.
            assertThat(q.staleTradingDays()).isEqualTo(3);
        });
    }

    @Test
    void nothingCachedAndNothingFetchedFailsClosedWithANullPrice() {
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());
        when(provider.fetchLatestClose("ZZZZ")).thenReturn(Optional.empty());

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("ZZZZ"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.UNAVAILABLE);
            assertThat(q.close()).isNull();
            assertThat(q.currency()).isNull();
            assertThat(q.reason()).isEqualTo("no_data");
        });
    }

    @Test
    void aRefreshThatResolvesNothingWritesNothing() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 10), "300.00", "USD")));
        when(provider.fetchLatestClose("AAPL")).thenReturn(Optional.empty());

        serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        // Mirrors the FX cron rule: an empty fetch must never overwrite good data.
        verify(upserts, never()).upsertAll(anyString(), anyList(), anyBoolean(), anyString(), any());
    }

    @Test
    void exhaustedBudgetServesCacheInsteadOfFailingTheRequest() {
        when(quota.tryConsumeOneCall(anyString(), anyInt())).thenReturn(false);
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 12), "308.00", "USD")));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.STALE);
            assertThat(q.close()).isEqualByComparingTo("308.00");
        });
        verify(provider, never()).fetchLatestClose(anyString());
    }

    @Test
    void aSuccessfulRefreshPersistsTheCandleWithItsCurrency() {
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());
        when(provider.fetchLatestClose("VFV.TO")).thenReturn(Optional.of(new QuotedCandle(
                "VFV.TO",
                new DailyCandle(LocalDate.of(2026, 8, 13), new BigDecimal("143.00"), new BigDecimal("145.00"),
                        new BigDecimal("142.00"), new BigDecimal("144.55"), 100L),
                "CAD", "YAHOO")));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("VFV.TO"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.currency()).isEqualTo("CAD");
            assertThat(q.source()).isEqualTo("YAHOO");
            // Keyless provider: reported as NONE so unlicensed provenance is visible.
            assertThat(q.keySource()).isEqualTo(KeySource.NONE);
        });
        verify(upserts).upsertAll(eq("VFV.TO"), anyList(), eq(false), eq("YAHOO"), eq("CAD"));
    }

    @Test
    void oversizedBatchesReportWhatWasDroppedRatherThanTrimmingSilently() {
        providerProperties.getYahoo().setMaxSymbolsPerRequest(2);
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());
        when(provider.fetchLatestClose(anyString())).thenReturn(Optional.empty());

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("A", "B", "C", "D"), AssetClass.EQUITY);

        assertThat(batch.quotes()).hasSize(2);
        assertThat(batch.truncated()).containsExactly("C", "D");
    }

    @Test
    void symbolsAreDemandRegisteredOnEveryRequest() {
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());
        when(provider.fetchLatestClose(anyString())).thenReturn(Optional.empty());

        serviceAt(AFTER_CLOSE).quote(List.of("aapl", " msft "), AssetClass.EQUITY);

        verify(tracked).touch("AAPL", "EQUITY");
        verify(tracked).touch("MSFT", "EQUITY");
    }

    @Test
    void thePayloadLabelsItselfAsDailyCloseNeverRealTime() {
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());
        when(provider.fetchLatestClose(anyString())).thenReturn(Optional.empty());

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        assertThat(batch.pricing()).isEqualTo("daily-close");
        assertThat(batch.expectedSession()).isEqualTo(LocalDate.of(2026, 8, 13));
    }

    @Test
    void noQuoteProviderForTheAssetClassStillServesCacheRatherThanErroring() {
        when(registry.quoteProvider(any())).thenThrow(new IllegalStateException("no crypto provider registered"));
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("BTC", cached("BTC", LocalDate.of(2026, 8, 11), "89644.00", "CAD")));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("BTC"), AssetClass.CRYPTO);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.STALE);
            assertThat(q.close()).isEqualByComparingTo("89644.00");
        });
    }

    @Test
    void cryptoQuotesUseUtcSessionAndBinanceProvider() {
        LatestQuoteProvider cryptoProvider = mock(LatestQuoteProvider.class);
        when(cryptoProvider.sourceName()).thenReturn("BINANCE");
        when(registry.quoteProvider(eq(AssetClass.CRYPTO))).thenReturn(cryptoProvider);
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());

        QuotedCandle btcCandle = new QuotedCandle("BTC",
                new DailyCandle(LocalDate.of(2026, 8, 13),
                        new BigDecimal("61000"), new BigDecimal("63000"),
                        new BigDecimal("60500"), new BigDecimal("62500"), 10000L),
                "USDT", "BINANCE");
        when(cryptoProvider.fetchLatestClose(eq("BTC"))).thenReturn(Optional.of(btcCandle));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("BTC"), AssetClass.CRYPTO);

        assertThat(batch.expectedSession()).isEqualTo(LocalDate.of(2026, 8, 13));
        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.symbol()).isEqualTo("BTC");
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.currency()).isEqualTo("USDT");
            assertThat(q.source()).isEqualTo("BINANCE");
            assertThat(q.keySource()).isEqualTo(KeySource.NONE);
            assertThat(q.close()).isEqualByComparingTo("62500");
        });
    }

    @Test
    void userKeyedProviderWinsWhenCallerSuppliesXProviderKey() {
        LatestQuoteProvider avProvider = mock(LatestQuoteProvider.class);
        when(avProvider.sourceName()).thenReturn("ALPHAVANTAGE");
        when(registry.findQuoteProvider(eq("ALPHAVANTAGE"), eq(AssetClass.EQUITY)))
                .thenReturn(Optional.of(avProvider));
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());

        QuotedCandle avCandle = new QuotedCandle("AAPL",
                new DailyCandle(LocalDate.of(2026, 8, 13),
                        new BigDecimal("225"), new BigDecimal("230"),
                        new BigDecimal("224"), new BigDecimal("228"), 50000L),
                "USD", "ALPHAVANTAGE");
        when(avProvider.fetchLatestClose(eq("AAPL"))).thenReturn(Optional.of(avCandle));

        QuoteBatch batch = ProviderCredentials.callWith(Map.of("ALPHAVANTAGE", "user-secret-key"), () ->
                serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY));

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.symbol()).isEqualTo("AAPL");
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.currency()).isEqualTo("USD");
            assertThat(q.source()).isEqualTo("ALPHAVANTAGE");
            assertThat(q.keySource()).isEqualTo(KeySource.USER);
            assertThat(q.close()).isEqualByComparingTo("228");
        });
        verify(avProvider).fetchLatestClose("AAPL");
        verify(provider, never()).fetchLatestClose("AAPL");
    }

    @Test
    void userKeyedProviderFallsBackToDefaultWhenUserFetchFails() {
        LatestQuoteProvider avProvider = mock(LatestQuoteProvider.class);
        when(avProvider.sourceName()).thenReturn("ALPHAVANTAGE");
        when(registry.findQuoteProvider(eq("ALPHAVANTAGE"), eq(AssetClass.EQUITY)))
                .thenReturn(Optional.of(avProvider));
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());
        when(avProvider.fetchLatestClose(eq("AAPL"))).thenThrow(new RuntimeException("Rate limit on user key"));

        QuotedCandle yahooCandle = new QuotedCandle("AAPL",
                new DailyCandle(LocalDate.of(2026, 8, 13),
                        new BigDecimal("225"), new BigDecimal("230"),
                        new BigDecimal("224"), new BigDecimal("228.50"), 50000L),
                "USD", "YAHOO");
        when(provider.fetchLatestClose(eq("AAPL"))).thenReturn(Optional.of(yahooCandle));

        QuoteBatch batch = ProviderCredentials.callWith(Map.of("ALPHAVANTAGE", "user-secret-key"), () ->
                serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY));

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.symbol()).isEqualTo("AAPL");
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.currency()).isEqualTo("USD");
            assertThat(q.source()).isEqualTo("YAHOO");
            assertThat(q.keySource()).isEqualTo(KeySource.NONE);
            assertThat(q.close()).isEqualByComparingTo("228.50");
        });
        verify(avProvider).fetchLatestClose("AAPL");
        verify(provider).fetchLatestClose("AAPL");
    }

    @Test
    void questradeUserKeyResolvesQuoteWithUserKeySource() {
        LatestQuoteProvider qtProvider = mock(LatestQuoteProvider.class);
        when(qtProvider.sourceName()).thenReturn("QUESTRADE");
        when(registry.findQuoteProvider(eq("QUESTRADE"), eq(AssetClass.EQUITY)))
                .thenReturn(Optional.of(qtProvider));
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());

        QuotedCandle vfvCandle = new QuotedCandle("VFV.TO",
                new DailyCandle(LocalDate.of(2026, 8, 13),
                        new BigDecimal("141.50"), new BigDecimal("143.00"),
                        new BigDecimal("141.00"), new BigDecimal("142.50"), 100000L),
                "CAD", "QUESTRADE");
        when(qtProvider.fetchLatestClose(eq("VFV.TO"))).thenReturn(Optional.of(vfvCandle));

        QuoteBatch batch = ProviderCredentials.callWith(Map.of("QUESTRADE", "oauth-token"), () ->
                serviceAt(AFTER_CLOSE).quote(List.of("VFV.TO"), AssetClass.EQUITY));

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.symbol()).isEqualTo("VFV.TO");
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.currency()).isEqualTo("CAD");
            assertThat(q.source()).isEqualTo("QUESTRADE");
            assertThat(q.keySource()).isEqualTo(KeySource.USER);
            assertThat(q.close()).isEqualByComparingTo("142.50");
        });
        verify(qtProvider).fetchLatestClose("VFV.TO");
    }

    // ---------------------------------------------------------------------
    // Why a quote is not FRESH.
    //
    // Regression cover for the 2026-08 outage: In Unity's nightly cron recorded
    // PARTIAL valuations for weeks because a cached candle served after a failed
    // fan-out is byte-identical to one served because the market genuinely has no
    // newer close. Without a cause on the quote, the consumer cannot tell "we
    // could not reach the provider" from "there is nothing newer to have", and
    // the operator has nothing to alert on.
    // ---------------------------------------------------------------------

    @Test
    void aFanOutThatBlowsItsDeadlineSaysSoRatherThanLookingLikeMissingMarketData() {
        providerProperties.getYahoo().setFanOutDeadline(Duration.ofMillis(50));
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 12), "310.03", "USD")));
        when(provider.fetchLatestClose("AAPL")).thenAnswer(invocation -> {
            Thread.sleep(2_000);
            return Optional.empty();
        });

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.STALE);
            assertThat(q.close()).isEqualByComparingTo("310.03");
            assertThat(q.reason()).isEqualTo("provider_deadline_exceeded");
        });
    }

    @Test
    void aProviderThatThrowsIsReportedAsAnErrorNotAsAnAbsentClose() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("VFV.TO", cached("VFV.TO", LocalDate.of(2026, 8, 10), "142.30", "CAD")));
        when(provider.fetchLatestClose("VFV.TO")).thenThrow(new RuntimeException("Yahoo 503"));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("VFV.TO"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement()
                .satisfies(q -> assertThat(q.reason()).isEqualTo("provider_error"));
    }

    @Test
    void anExhaustedBudgetIsNamedSoTheCauseIsNotMistakenForAnOutage() {
        when(quota.tryConsumeOneCall(anyString(), anyInt())).thenReturn(false);
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 12), "308.00", "USD")));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement()
                .satisfies(q -> assertThat(q.reason()).isEqualTo("budget_exhausted"));
    }

    @Test
    void aCacheHitThatNeededNoRefreshCarriesNoCause() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 13), "310.03", "USD")));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.reason()).isNull();
        });
    }

    // ---------------------------------------------------------------------
    // A close is a close.
    //
    // Yahoo's daily series includes the session currently trading, so a fetch at
    // 11am returns a candle dated today whose "close" is simply the price at 11am.
    // Storing it also freezes it: the cache-miss test is
    // `cachedTradeDate.isBefore(expectedSession)`, so a candle already dated today
    // is never refreshed again today, and the intraday number becomes the day's
    // official close forever.
    // ---------------------------------------------------------------------

    @Test
    void aCandleFromTheSessionStillTradingIsNotStoredAsThatDaysClose() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 11), "300.00", "USD")));
        // 11:00 New York on Aug 13: the last closed session is Aug 12, and Yahoo is
        // happily offering a half-finished Aug 13 bar.
        when(provider.fetchLatestClose("AAPL")).thenReturn(Optional.of(new QuotedCandle(
                "AAPL",
                new DailyCandle(LocalDate.of(2026, 8, 13), new BigDecimal("311.00"), new BigDecimal("315.00"),
                        new BigDecimal("310.00"), new BigDecimal("312.75"), 100L),
                "USD", "YAHOO")));

        QuoteBatch batch = serviceAt(BEFORE_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.tradeDate()).isEqualTo(LocalDate.of(2026, 8, 11));
            assertThat(q.close()).isEqualByComparingTo("300.00");
            assertThat(q.reason()).isEqualTo("session_in_progress");
        });
        verify(upserts, never()).upsertAll(anyString(), anyList(), anyBoolean(), anyString(), any());
    }

    @Test
    void cryptoStillAcceptsTheCurrentUtcDayBecauseItNeverStopsTrading() {
        LatestQuoteProvider cryptoProvider = mock(LatestQuoteProvider.class);
        when(cryptoProvider.sourceName()).thenReturn("BINANCE");
        when(registry.quoteProvider(eq(AssetClass.CRYPTO))).thenReturn(cryptoProvider);
        when(latestCandles.findLatestFor(any())).thenReturn(Map.of());
        when(cryptoProvider.fetchLatestClose("BTC")).thenReturn(Optional.of(new QuotedCandle(
                "BTC",
                new DailyCandle(LocalDate.of(2026, 8, 13), new BigDecimal("61000"), new BigDecimal("63000"),
                        new BigDecimal("60500"), new BigDecimal("62500"), 10L),
                "USDT", "BINANCE")));

        QuoteBatch batch = serviceAt(BEFORE_CLOSE).quote(List.of("BTC"), AssetClass.CRYPTO);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.close()).isEqualByComparingTo("62500");
        });
    }

    // ---------------------------------------------------------------------
    // The sweep must be able to overwrite the cache, not defer to it.
    //
    // The read path is cache-first, and rightly so. But the cache-miss test is
    // `cachedTradeDate.isBefore(expectedSession)`, so a candle already dated at the
    // expected session is never re-fetched — including one captured mid-session
    // before the in-progress guard existed. Gating the warm sweep on the same test
    // makes it a no-op in exactly the case where the cache is wrong, which is the
    // only case that matters.
    // ---------------------------------------------------------------------

    @Test
    void aForcedRefreshCallsTheProviderEvenWhenTheCacheAlreadyLooksFresh() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 13), "310.03", "USD")));
        when(provider.fetchLatestClose("AAPL")).thenReturn(Optional.of(new QuotedCandle(
                "AAPL",
                new DailyCandle(LocalDate.of(2026, 8, 13), new BigDecimal("311.00"), new BigDecimal("315.00"),
                        new BigDecimal("310.00"), new BigDecimal("312.75"), 100L),
                "USD", "YAHOO")));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY, true);

        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.FRESH);
            assertThat(q.close()).isEqualByComparingTo("312.75");
        });
        verify(provider).fetchLatestClose("AAPL");
        verify(upserts).upsertAll(eq("AAPL"), anyList(), eq(false), eq("YAHOO"), eq("USD"));
    }

    @Test
    void aForcedRefreshThatLearnsNothingStillLeavesTheCachedPriceStanding() {
        when(latestCandles.findLatestFor(any()))
                .thenReturn(Map.of("AAPL", cached("AAPL", LocalDate.of(2026, 8, 13), "310.03", "USD")));
        when(provider.fetchLatestClose("AAPL")).thenThrow(new RuntimeException("Yahoo 503"));

        QuoteBatch batch = serviceAt(AFTER_CLOSE).quote(List.of("AAPL"), AssetClass.EQUITY, true);

        // E4: a refresh that learns nothing changes nothing.
        assertThat(batch.quotes()).singleElement().satisfies(q -> {
            assertThat(q.close()).isEqualByComparingTo("310.03");
            assertThat(q.reason()).isEqualTo("provider_error");
        });
        verify(upserts, never()).upsertAll(anyString(), anyList(), anyBoolean(), anyString(), any());
    }
}
