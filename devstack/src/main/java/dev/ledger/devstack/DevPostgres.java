package dev.ledger.devstack;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Development-only PostgreSQL 17 server.
 *
 * <p>Runs the real PostgreSQL binaries shipped by zonky with a persistent data directory, so a
 * developer without Docker gets a genuine database. It creates the {@code ledger} role and
 * database on first start. Local connections use trust authentication, which is acceptable only
 * because the server binds to localhost and holds synthetic data.
 *
 * <p>Stop it gracefully by creating the file named by {@code <dataDir>.stop}, or with Ctrl+C.
 */
public final class DevPostgres {

    private DevPostgres() {
    }

    public static void main(String[] args) throws Exception {
        Path dataDir = Path.of(args.length > 0 ? args[0] : ".devdata/postgres").toAbsolutePath();
        int port = Integer.parseInt(args.length > 1 ? args[1] : "5432");
        Path stopFile = Path.of(dataDir + ".stop");
        Files.createDirectories(dataDir.getParent());
        Files.deleteIfExists(stopFile);

        EmbeddedPostgres pg = EmbeddedPostgres.builder()
                .setPort(port)
                .setDataDirectory(dataDir)
                .setCleanDataDirectory(false)
                .setServerConfig("max_connections", "200")
                .setServerConfig("listen_addresses", "localhost")
                .setServerConfig("timezone", "UTC")
                .start();

        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("select 1 from pg_roles where rolname = 'ledger'")) {
                if (!rs.next()) {
                    s.execute("create role ledger login password 'ledger'");
                }
            }
            try (ResultSet rs = s.executeQuery("select 1 from pg_database where datname = 'ledger'")) {
                if (!rs.next()) {
                    s.execute("create database ledger owner ledger");
                }
            }
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> closeQuietly(pg), "devpostgres-shutdown"));
        System.out.printf("DevPostgres ready on localhost:%d (database=ledger user=ledger) data=%s%n", port, dataDir);
        System.out.printf("Create %s to stop gracefully.%n", stopFile);

        while (!Files.exists(stopFile)) {
            Thread.sleep(500);
        }
        Files.deleteIfExists(stopFile);
        System.out.println("Stop file found, shutting down PostgreSQL.");
        System.exit(0);
    }

    private static void closeQuietly(EmbeddedPostgres pg) {
        try {
            pg.close();
        } catch (Exception e) {
            System.err.println("PostgreSQL shutdown failed: " + e.getMessage());
        }
    }
}
