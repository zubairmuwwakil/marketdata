package com.zubairmuwwakil.marketdata.repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Which database we are actually talking to.
 *
 * <p>Exists because upsert syntax differs and the demo profile runs H2 with no
 * Postgres at all — a first-class product mode here, not a test convenience.
 *
 * <p>Public because every writer that upserts needs it, not only this package:
 * QuotaService lived outside it, missed the split, and threw on every single
 * quota consumption under H2 for as long as the demo profile has existed.
 */
public final class DatabaseDialect {

    private DatabaseDialect() {}

    public static boolean isH2(DataSource dataSource) {
        if (dataSource == null) {
            return false;
        }
        try (Connection connection = dataSource.getConnection()) {
            return connection.getMetaData().getDatabaseProductName().toLowerCase().contains("h2");
        } catch (SQLException ignored) {
            return false;
        }
    }
}
