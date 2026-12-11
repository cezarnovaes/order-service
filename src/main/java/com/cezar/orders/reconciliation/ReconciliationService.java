package com.cezar.orders.reconciliation;

import com.cezar.orders.shared.DomainException;
import com.cezar.orders.shared.Hashing;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Compares what we recorded with what the gateway says it settled. The file is loaded into a table and the
 * database compares both sides in one statement, instead of one lookup per line.
 */
@Service
class ReconciliationService {

    enum Kind {
        /** The gateway settled a charge we never heard of: a webhook was lost. */
        MISSING_PAYMENT,
        /** We recorded a charge the gateway did not settle. */
        MISSING_IN_SETTLEMENT,
        AMOUNT_MISMATCH,
        /** Settled, but we could not apply it to an order: the customer must be refunded. */
        REFUND_DUE,
        /** The same charge in the files of two different periods: we were paid twice, or will be asked for it back. */
        SETTLED_TWICE
    }

    record Discrepancy(long id, String gatewayReference, UUID orderId, Kind kind, BigDecimal recordedAmount, BigDecimal settledAmount) {
    }

    record Run(long id, Instant from, Instant to, int lines, int discrepancyCount, List<Discrepancy> discrepancies) {
    }

    private static final long LOCK_ID = 7_301_003;

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;
    private final TransactionTemplate transaction;
    /**
     * Uploads wait their turn here, in memory, before taking a connection: twenty uploads waiting on the database lock
     * would hold the whole pool, and the shop with it. Across instances the database lock below still decides.
     */
    private final Semaphore oneAtATime = new Semaphore(1, true);

    ReconciliationService(JdbcClient jdbc, JdbcTemplate batch, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.batch = batch;
        this.transaction = transaction;
    }

    /**
     * One run per period. A corrected file replaces the previous one; the same file again is only compared again,
     * because a late webhook may have fixed something since.
     */
    Run reconcile(Instant from, Instant to, byte[] content) {
        List<SettlementFile.Line> lines = SettlementFile.parse(content); // before a connection is taken from the pool
        String checksum = Hashing.sha256(content);
        try {
            if (!oneAtATime.tryAcquire(2, TimeUnit.MINUTES)) {
                throw busy();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw busy();
        }
        try {
            return transaction.execute(status -> reconcile(from, to, checksum, lines));
        } finally {
            oneAtATime.release();
        }
    }

    private static DomainException busy() {
        return new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "BUSY", "Other settlement files are being reconciled; try again");
    }

    private Run reconcile(Instant from, Instant to, String checksum, List<SettlementFile.Line> lines) {
        record Upload(long id, boolean changed) {
        }
        // One upload at a time: two files that share a charge must see each other, or neither would report it.
        // The pool's lock and statement timeouts apply to this lock too, and a large file can take longer than 5 seconds:
        // the next upload must wait its turn, not fail. SET LOCAL ends with this transaction.
        jdbc.sql("set local lock_timeout = '2min'").update();
        jdbc.sql("set local statement_timeout = '3min'").update();
        jdbc.sql("select pg_advisory_xact_lock(:id)").param("id", LOCK_ID).query(row -> { });
        Upload upload = jdbc.sql("""
                        insert into settlement_runs (checksum, period_from, period_to, line_count)
                        values (:checksum, :from, :to, :count)
                        on conflict (period_from, period_to) do update
                            set checksum = excluded.checksum, line_count = excluded.line_count
                        returning id, old.checksum is distinct from new.checksum as changed""")
                .param("checksum", checksum)
                .param("from", Timestamp.from(from))
                .param("to", Timestamp.from(to))
                .param("count", lines.size())
                .query(Upload.class)
                .single();
        // A file can change another day's answer: Tuesday's file settles Monday's 23:59 charge, or repeats one of its lines.
        // So the other days that share a charge with this file, before and after the change, are compared again too.
        Set<Long> others = new TreeSet<>();
        if (upload.changed()) {
            others.addAll(daysSharingCharges(upload.id(), from, to));
            jdbc.sql("delete from settlement_lines where run_id = :run").param("run", upload.id()).update();
            load(upload.id(), lines);
        }
        others.addAll(daysSharingCharges(upload.id(), from, to));
        compare(upload.id());
        others.forEach(this::compare);
        return read(upload.id(), 0); // no other upload can change it now: this one holds the lock
    }

    /**
     * Runs of other periods that settle one of this run's charges, or during which one of them was made. The period is
     * passed as constants rather than joined, which keeps PostgreSQL from misjudging how many rows each side has.
     */
    private List<Long> daysSharingCharges(long runId, Instant from, Instant to) {
        return jdbc.sql("""
                        with mine as (select gateway_reference from settlement_lines where run_id = :run)
                        select s.run_id from mine
                        join settlement_lines s using (gateway_reference)
                        join settlement_runs r on r.id = s.run_id
                        where s.run_id <> :run and (r.period_to <= :from or r.period_from >= :to)
                        union
                        select r.id from mine
                        join payments p using (gateway_reference)
                        join settlement_runs r on p.occurred_at >= r.period_from and p.occurred_at < r.period_to
                        where (p.occurred_at < :from or p.occurred_at >= :to) and (r.period_to <= :from or r.period_from >= :to)""")
                .param("run", runId)
                .param("from", Timestamp.from(from))
                .param("to", Timestamp.from(to))
                .query(Long.class)
                .list();
    }

    /** Several queries, one moment: a corrected file arriving in between must not mix into the answer. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Run get(long runId, long after) {
        return read(runId, after);
    }

    private Run read(long runId, long after) {
        record Header(Instant from, Instant to, int lines) {
        }
        Header header = jdbc.sql("select period_from, period_to, line_count from settlement_runs where id = :id")
                .param("id", runId)
                .query((rs, n) -> new Header(rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant(), rs.getInt(3)))
                .optional()
                .orElseThrow(() -> DomainException.notFound("Reconciliation"));
        int count = jdbc.sql("select count(*) from settlement_discrepancies where run_id = :id")
                .param("id", runId)
                .query(Integer.class)
                .single();
        List<Discrepancy> found = jdbc.sql("""
                        select id, gateway_reference, order_id, kind, recorded_amount, settled_amount
                        from settlement_discrepancies where run_id = :id and id > :after order by id limit 500""")
                .param("id", runId)
                .param("after", after)
                .query((rs, n) -> new Discrepancy(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID.class),
                        Kind.valueOf(rs.getString(4)), rs.getBigDecimal(5), rs.getBigDecimal(6)))
                .list();
        return new Run(runId, header.from(), header.to(), header.lines(), count, found);
    }

    private void load(long runId, List<SettlementFile.Line> lines) {
        batch.batchUpdate("insert into settlement_lines (run_id, gateway_reference, amount) values (?, ?, ?)",
                lines.stream().map(line -> new Object[]{runId, line.gatewayReference(), line.amount()}).toList());
    }

    /**
     * Midnight is the trap: a charge made at 23:59 is often settled in the next day's file. So a line is looked up
     * among all our payments, whatever their date, and a payment is missing only if no other day's file has it either.
     * Only files of separate periods are looked at: a weekly file naturally repeats the daily ones.
     */
    private void compare(long runId) {
        jdbc.sql("delete from settlement_discrepancies where run_id = :run").param("run", runId).update();
        jdbc.sql("""
                        insert into settlement_discrepancies
                            (run_id, gateway_reference, order_id, kind, recorded_amount, settled_amount)
                        with candidates as (
                            select gateway_reference from settlement_lines where run_id = :run
                            union
                            select p.gateway_reference
                            from settlement_runs r
                            join payments p on p.occurred_at >= r.period_from and p.occurred_at < r.period_to
                            where r.id = :run),
                        other_days as (
                            select distinct c.gateway_reference
                            from candidates c
                            join settlement_lines s on s.gateway_reference = c.gateway_reference
                            join settlement_runs o on o.id = s.run_id
                            join settlement_runs r on o.period_to <= r.period_from or o.period_from >= r.period_to
                            where r.id = :run),
                        compared as (
                            select s.gateway_reference, p.order_id, p.amount as recorded, s.amount as settled, case
                                when p.id is null then 'MISSING_PAYMENT'
                                when o.gateway_reference is not null then 'SETTLED_TWICE'
                                when p.status = 'REVIEW' and p.resolved_at is null then 'REFUND_DUE'
                                when p.amount <> s.amount then 'AMOUNT_MISMATCH' end as kind
                            from settlement_lines s
                            left join payments p on p.gateway_reference = s.gateway_reference
                            left join other_days o on o.gateway_reference = s.gateway_reference
                            where s.run_id = :run
                            union all
                            select p.gateway_reference, p.order_id, p.amount, null, 'MISSING_IN_SETTLEMENT'
                            from settlement_runs r
                            join payments p on p.occurred_at >= r.period_from and p.occurred_at < r.period_to
                            left join settlement_lines s on s.run_id = r.id and s.gateway_reference = p.gateway_reference
                            left join other_days o on o.gateway_reference = p.gateway_reference
                            where r.id = :run and s.run_id is null and o.gateway_reference is null)
                        select :run, gateway_reference, order_id, kind, recorded, settled
                        from compared where kind is not null""")
                .param("run", runId)
                .update();
    }
}
