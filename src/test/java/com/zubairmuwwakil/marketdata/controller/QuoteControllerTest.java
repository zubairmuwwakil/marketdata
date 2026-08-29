package com.zubairmuwwakil.marketdata.controller;

import com.zubairmuwwakil.marketdata.model.AssetClass;
import com.zubairmuwwakil.marketdata.model.dto.QuoteBatch;
import com.zubairmuwwakil.marketdata.repository.TrackedSymbolRepository;
import com.zubairmuwwakil.marketdata.service.quote.QuoteService;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * `refresh=true` is how a consumer warms the symbols it is about to read.
 *
 * <p>It lives here, on the ordinary quotes endpoint, rather than on the
 * admin-only global sweep, because warming your own symbols is a consumer
 * operation and requires no elevated role. The global sweep touches the shared
 * demand set and spends shared provider budget, so it stays ADMIN.
 */
class QuoteControllerTest {

    private final QuoteService quoteService = mock(QuoteService.class);
    private final TrackedSymbolRepository tracked = mock(TrackedSymbolRepository.class);
    private final QuoteController controller = new QuoteController(quoteService, tracked);

    private void stub() {
        when(quoteService.quote(any(), any(AssetClass.class), anyBoolean()))
                .thenReturn(new QuoteBatch("daily-close", LocalDate.of(2026, 8, 13), List.of(), List.of()));
    }

    @Test
    void readsAreCacheFirstByDefault() {
        stub();

        controller.quotes("AAPL,MSFT", AssetClass.EQUITY, false);

        verify(quoteService).quote(List.of("AAPL", "MSFT"), AssetClass.EQUITY, false);
    }

    @Test
    void refreshTrueForcesAProviderCallForTheCallersOwnSymbols() {
        stub();

        controller.quotes("AAPL", AssetClass.EQUITY, true);

        verify(quoteService).quote(List.of("AAPL"), AssetClass.EQUITY, true);
    }
}
