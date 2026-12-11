package com.cezar.orders.demo;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Fills an empty database with two years of a real shop's sales (see resources/demo/README.md). COPY streams
 * the files straight into PostgreSQL, so three quarters of a million rows take about a minute. This happens
 * before the web server starts, so nobody sees a shop without its data.
 */
@Component
@Profile("demo")
class DemoData implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(DemoData.class);
    static final String PASSWORD = "demo1234";
    static final java.util.List<String> LOGINS = java.util.List.of("admin@example.com", "ana@example.com", "bruno@example.com");

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;

    DemoData(JdbcTemplate jdbc, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.passwords = passwords;
    }

    @Override
    @Transactional
    public void afterSingletonsInstantiated() {
        jdbc.execute("set local lock_timeout = 0");
        jdbc.execute("set local statement_timeout = 0"); // the bulk insert of two years of sales takes longer than the pool allows
        jdbc.execute("select pg_advisory_xact_lock(7301002)"); // two instances starting together load it once
        if (Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from accounts)", Boolean.class))) {
            return;
        }
        log.info("Loading two years of sales, which takes about a minute. The page opens when it is done.");
        long start = System.nanoTime();
        jdbc.execute("create temporary table stage_products (sku text, name text, price numeric) on commit drop");
        jdbc.execute("create temporary table stage_orders (invoice text, customer int, at timestamp, cancelled int) on commit drop");
        jdbc.execute("create temporary table stage_items (invoice text, sku text, quantity int, price numeric) on commit drop");
        jdbc.execute("create temporary table stage_password (hash text, unknown text) on commit drop");
        jdbc.update("insert into stage_password values (?, ?)", passwords.encode(PASSWORD), passwords.encode(UUID.randomUUID().toString()));
        copy("products");
        copy("orders");
        copy("items");
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("demo/load.sql"));
            return null;
        });
        log.info("Demo data loaded in {} ms", (System.nanoTime() - start) / 1_000_000);
    }

    private void copy(String name) {
        jdbc.execute((ConnectionCallback<Long>) connection -> {
            try (InputStream csv = new GZIPInputStream(new ClassPathResource("demo/" + name + ".csv.gz").getInputStream())) {
                return connection.unwrap(PGConnection.class).getCopyAPI()
                        .copyIn("copy stage_" + name + " from stdin with (format csv, header)", csv);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read demo data", e);
            }
        });
    }
}
