package com.cezar.orders.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cezar.orders.reconciliation.ReconciliationService.Discrepancy;
import com.cezar.orders.reconciliation.ReconciliationService.Kind;
import com.cezar.orders.support.IntegrationTest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class ReconciliationTest extends IntegrationTest {

    @Autowired
    ReconciliationService service;
    @Autowired
    TransactionTemplate transaction;

    private Instant from;
    private Instant to;
    private String prefix;

    private static final AtomicInteger NEXT_DAY = new AtomicInteger();

    /** A different day for each test, long ago, so payments of other tests are never inside the period. */
    @BeforeEach
    void pickAPeriod() {
        from = Instant.parse("2000-01-01T00:00:00Z").plus(Duration.ofDays(NEXT_DAY.addAndGet(5)));
        to = from.plus(Duration.ofDays(1));
        prefix = UUID.randomUUID() + "-";
    }

    private void payment(String reference, String amount, String status, Instant at) {
        jdbc.sql("""
                        insert into payments (event_id, gateway_reference, order_id, amount, status, review_reason, occurred_at)
                        values (:ref, :ref, :order, :amount, :status, :reason, :at)""")
                .param("ref", prefix + reference)
                .param("order", UUID.randomUUID())
                .param("amount", new BigDecimal(amount))
                .param("status", status)
                .param("reason", status.equals("REVIEW") ? "ORDER_CANCELLED" : null)
                .param("at", Timestamp.from(at))
                .update();
    }

    private byte[] file(String... rows) {
        var text = new StringBuilder("gateway_reference,amount\n");
        for (String row : rows) {
            text.append(prefix).append(row).append('\n');
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void finds_one_problem_of_each_kind_and_ignores_what_matches() {
        payment("good", "10.00", "APPLIED", from);
        payment("unsettled", "20.00", "APPLIED", from);
        payment("mismatch", "30.00", "APPLIED", from);
        payment("refund", "40.00", "REVIEW", from);

        var run = service.reconcile(from, to, file("good,10.00", "mismatch,35.00", "refund,40.00", "lost,50.00"));

        assertThat(run.lines()).isEqualTo(4);
        assertThat(run.discrepancies()).extracting(Discrepancy::gatewayReference, Discrepancy::kind).containsExactlyInAnyOrder(
                tuple(prefix + "unsettled", Kind.MISSING_IN_SETTLEMENT),
                tuple(prefix + "mismatch", Kind.AMOUNT_MISMATCH),
                tuple(prefix + "refund", Kind.REFUND_DUE),
                tuple(prefix + "lost", Kind.MISSING_PAYMENT));
    }

    /** The same two days, but the second file is loaded first. */
    @Test
    void a_charge_settled_in_the_next_days_file_is_not_missing_from_its_own_day() {
        payment("late", "10.00", "APPLIED", to.minusSeconds(60));
        service.reconcile(to, to.plus(Duration.ofDays(1)), file("late,10.00"));
        assertThat(service.reconcile(from, to, file()).discrepancies()).isEmpty();
    }

    @Test
    void the_next_days_file_clears_a_charge_its_own_day_had_reported_missing() {
        payment("late", "10.00", "APPLIED", to.minusSeconds(60));
        var monday = service.reconcile(from, to, file());
        assertThat(monday.discrepancies()).extracting(Discrepancy::kind).containsExactly(Kind.MISSING_IN_SETTLEMENT);

        service.reconcile(to, to.plus(Duration.ofDays(1)), file("late,10.00"));
        assertThat(service.get(monday.id(), 0).discrepancies()).isEmpty();
    }

    @Test
    void a_charge_settled_on_two_days_is_reported_on_both() {
        payment("twice", "10.00", "APPLIED", from);
        var first = service.reconcile(from, to, file("twice,10.00"));
        service.reconcile(to, to.plus(Duration.ofDays(1)), file("twice,10.00"));
        assertThat(service.get(first.id(), 0).discrepancies()).extracting(Discrepancy::kind).containsExactly(Kind.SETTLED_TWICE);

        // the second file is corrected: the first day is clean again
        service.reconcile(to, to.plus(Duration.ofDays(1)), file());
        assertThat(service.get(first.id(), 0).discrepancies()).isEmpty();
    }

    @Test
    void a_charge_settled_on_two_days_is_noticed_but_a_corrected_file_is_not_mistaken_for_one() {
        payment("twice", "10.00", "APPLIED", from);
        service.reconcile(from, to, file("twice,9.00"));
        assertThat(service.reconcile(from, to, file("twice,10.00")).discrepancies()).isEmpty();

        assertThat(service.reconcile(to, to.plus(Duration.ofDays(1)), file("twice,10.00")).discrepancies())
                .extracting(Discrepancy::kind).containsExactly(Kind.SETTLED_TWICE);
    }

    @Test
    void long_lists_of_problems_come_in_pages() throws Exception {
        String[] rows = IntStream.range(0, 501).mapToObj(n -> "unknown" + n + ",1.00").toArray(String[]::new);
        var run = service.reconcile(from, to, file(rows));
        assertThat(run.discrepancyCount()).isEqualTo(501);
        assertThat(run.discrepancies()).hasSize(500);
        mvc.perform(get("/api/v1/reconciliations/{id}", run.id()).with(admin())
                        .param("after", Long.toString(run.discrepancies().getLast().id())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancies.length()").value(1));
    }

    @Test
    void two_uploads_for_one_day_take_turns() throws Exception {
        List<Callable<ReconciliationService.Run>> uploads = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            byte[] file = file("a" + i + ",1.00", "b" + i + ",1.00");
            uploads.add(() -> service.reconcile(from, to, file));
        }
        var attempts = race(uploads);
        assertThat(attempts).allMatch(Attempt::succeeded);
        assertThat(service.get(attempts.getFirst().value().id(), 0).discrepancies()).hasSize(2); // the last one, whole
    }

    /**
     * The lock is held here, as a large file would hold it, for longer than the pool's lock timeout. Without the lock the
     * upload would finish at once; with the pool's timeout it would fail after five seconds.
     */
    @Test
    void an_upload_waits_for_the_one_in_progress_however_long_it_takes() throws Exception {
        byte[] file = file("waiting,1.00");
        CompletableFuture<ReconciliationService.Run> upload = transaction.execute(status -> {
            jdbc.sql("select pg_advisory_xact_lock(7301003)").query(row -> { });
            var waiting = CompletableFuture.supplyAsync(() -> service.reconcile(from, to, file));
            pause(Duration.ofSeconds(6));
            assertThat(waiting).isNotDone();
            return waiting;
        });
        assertThat(upload.get(10, TimeUnit.SECONDS).lines()).isEqualTo(1);
    }

    /** Uploads queue in memory, so at most one per instance holds a connection while waiting for the database lock. */
    @Test
    void uploads_waiting_their_turn_do_not_hold_connections() throws Exception {
        byte[] file = file("queued,1.00");
        List<CompletableFuture<ReconciliationService.Run>> uploads = transaction.execute(status -> {
            jdbc.sql("select pg_advisory_xact_lock(7301003)").query(row -> { }); // another instance's upload
            var started = IntStream.range(0, 5).mapToObj(n -> CompletableFuture.supplyAsync(() -> service.reconcile(from, to, file))).toList();
            pause(Duration.ofSeconds(2));
            long waitingInDatabase = jdbc.sql("select count(*) from pg_locks where locktype = 'advisory' and objid = 7301003 and not granted")
                    .query(Long.class).single();
            assertThat(waitingInDatabase).isEqualTo(1);
            return started;
        });
        for (var upload : uploads) {
            assertThat(upload.get(30, TimeUnit.SECONDS).lines()).isEqualTo(1);
        }
    }

    private static void pause(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void files_of_two_days_loaded_at_once_still_notice_a_charge_settled_in_both() throws Exception {
        String[] rows = IntStream.range(0, 300).mapToObj(n -> "both" + n + ",1.00").toArray(String[]::new);
        for (int n = 0; n < 300; n++) {
            payment("both" + n, "1.00", "APPLIED", from);
        }
        byte[] file = file(rows);
        var attempts = race(List.<Callable<ReconciliationService.Run>>of(
                () -> service.reconcile(from, to, file),
                () -> service.reconcile(to, to.plus(Duration.ofDays(1)), file)));
        assertThat(attempts).allMatch(Attempt::succeeded);
        assertThat(attempts.stream().mapToInt(a -> a.value().discrepancyCount())).containsExactlyInAnyOrder(0, 300);
    }

    /** A line listed by mistake and then corrected must leave no trace. */
    @Test
    void a_corrected_file_replaces_the_previous_one_completely() {
        Instant nextDay = to.plus(Duration.ofDays(1));
        payment("moved", "10.00", "APPLIED", from);
        service.reconcile(from, to, file("moved,10.00"));
        service.reconcile(from, to, file());
        assertThat(service.reconcile(to, nextDay, file("moved,10.00")).discrepancies()).isEmpty();

        service.reconcile(to, nextDay, file());
        assertThat(service.reconcile(from, to, file()).discrepancies())
                .extracting(Discrepancy::kind).containsExactly(Kind.MISSING_IN_SETTLEMENT);
    }

    @Test
    void a_refund_is_due_even_when_the_amount_is_wrong_too() {
        payment("both", "40.00", "REVIEW", from);
        assertThat(service.reconcile(from, to, file("both,45.00")).discrepancies())
                .extracting(Discrepancy::kind).containsExactly(Kind.REFUND_DUE);
    }

    @Test
    void a_charge_made_just_before_midnight_and_settled_the_next_day_is_not_lost() {
        payment("late", "10.00", "APPLIED", from.minusSeconds(60));
        assertThat(service.reconcile(from, to, file("late,10.00")).discrepancies()).isEmpty();
    }

    @Test
    void the_period_includes_its_start_and_excludes_its_end() {
        payment("start", "1.00", "APPLIED", from);
        payment("end", "1.00", "APPLIED", to);
        assertThat(service.reconcile(from, to, file()).discrepancies())
                .extracting(Discrepancy::gatewayReference).containsExactly(prefix + "start");
    }

    @Test
    void sending_the_file_again_reuses_the_run_and_sees_payments_that_arrived_since() {
        byte[] file = file("slow,10.00");
        var first = service.reconcile(from, to, file);
        assertThat(first.discrepancyCount()).isEqualTo(1);

        payment("slow", "10.00", "APPLIED", from);
        var second = service.reconcile(from, to, file);

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.discrepancyCount()).isZero();
    }

    @Test
    void works_over_http_for_admins_only() throws Exception {
        var request = post("/api/v1/reconciliations").param("from", from.toString()).param("to", to.toString())
                .contentType("text/csv").content(file("x,1.00"));
        mvc.perform(request.with(customer(newCustomer()))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/reconciliations").param("from", from.toString()).param("to", to.toString())
                        .contentType("text/csv").content(file("x,1.00")).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancies[0].kind").value("MISSING_PAYMENT"));
        mvc.perform(post("/api/v1/reconciliations").param("from", to.toString()).param("to", from.toString())
                .contentType("text/csv").content(file()).with(admin())).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/reconciliations").param("from", "-200000-01-01T00:00:00Z").param("to", to.toString())
                .contentType("text/csv").content(file()).with(admin())).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/reconciliations/{id}", Long.MAX_VALUE).with(admin())).andExpect(status().isNotFound());
    }
}
