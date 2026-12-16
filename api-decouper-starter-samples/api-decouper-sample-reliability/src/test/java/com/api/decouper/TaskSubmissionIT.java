package com.api.decouper;

import static org.junit.jupiter.api.Assertions.*;

import com.api.decouper.api.*;
import com.api.decouper.core.*;
import com.api.decouper.samples.support.MySqlFixture;
import java.util.concurrent.atomic.AtomicInteger;
import com.api.decouper.autoconfigure.DecouperProperties;
import com.api.decouper.observability.RuntimeSignals;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import java.util.function.BooleanSupplier;

class TaskSubmissionIT extends MySqlFixture {
  private void awaitSignal(BooleanSupplier ready) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
    assertTrue(ready.getAsBoolean());
  }

  TaskRequest request() {
    return new TaskRequest("PAY", 1, "order1", "PAY:order1", "{}", 1);
  }

  @Test
  void mandatoryTransactionAndAtomicRollback() {
    TaskSubmissionService s =
        new TaskSubmissionService(repo, null, new com.api.decouper.observability.RuntimeSignals());
    assertThrows(IllegalStateException.class, () -> s.submit(request()));
    assertThrows(
        IllegalStateException.class,
        () ->
            tx.execute(
                st -> {
                  jdbc.update("INSERT INTO sample_order VALUES('order1','NEW')");
                  s.submit(request());
                  throw new IllegalStateException();
                }));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM local_task", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM local_task_event", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sample_order", Integer.class));
  }

  @Test
  void realIdAfterCommitAndMqFailureDoesNotLoseTask() throws Exception {
    AtomicInteger sent = new AtomicInteger();
    TaskSubmissionService s =
        new TaskSubmissionService(
            repo,
            id -> {
              sent.incrementAndGet();
              throw new Exception("unavailable");
            },
            new com.api.decouper.observability.RuntimeSignals());
    long id =
        tx.execute(
            st -> {
              long n = s.submit(request());
              assertEquals(0, sent.get());
              return n;
            });
    assertTrue(id > 0);
    assertNotNull(repo.findById(id));
    awaitSignal(() -> sent.get() == 1);
    assertEquals(id, tx.execute(st -> s.submit(request())).longValue());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            tx.execute(
                st -> s.submit(new TaskRequest("PAY", 1, "order1", "PAY:order1", "different", 1))));
    s.close();
  }

  @Test
  void blockedSenderAndFullQueueCannotBlockCommit() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    RuntimeSignals signals = new RuntimeSignals();
    DecouperProperties options = new DecouperProperties();
    options.setMqWorkers(1);
    options.setMqQueueCapacity(1);
    options.setMqTimeoutMillis(5000);
    TaskMessagePublisher slow = id -> {
      entered.countDown();
      release.await(8, TimeUnit.SECONDS);
    };
    try (TaskSubmissionService service =
        new TaskSubmissionService(repo, slow, null, signals, options)) {
      long first = tx.execute(st -> service.submit(request()));
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      tx.execute(st -> service.submit(request()));
      tx.execute(st -> service.submit(request()));
      assertEquals(1, signals.mqRejected.get());
      assertEquals(0, signals.mqConfirmed.get());
      try (TaskExecutorService engine = new TaskExecutorService(repo,
          (type, version, context) -> new TaskExecutionIT.Payment(), options, signals);
          TaskScheduler scheduler = new TaskScheduler(repo, engine, options, signals)) {
        scheduler.scan();
        awaitSignal(() -> repo.findById(first).getStatus() == com.api.decouper.entity.TaskStatus.DONE);
      }
      assertEquals(1, release.getCount());
    } finally {
      release.countDown();
    }
  }

  @Test
  void asyncFailureAndLateConfirmationAreNotSuccess() throws Exception {
    RuntimeSignals signals = new RuntimeSignals();
    DecouperProperties options = new DecouperProperties();
    options.setMqTimeoutMillis(500);
    CompletableFuture<Void> failed = new CompletableFuture<>();
    CompletableFuture<Void> late = new CompletableFuture<>();
    AtomicInteger calls = new AtomicInteger();
    AsyncTaskMessagePublisher publisher = id -> calls.incrementAndGet() == 1 ? failed : late;
    try (TaskSubmissionService service =
        new TaskSubmissionService(repo, null, publisher, signals, options)) {
      tx.execute(st -> service.submit(request()));
      awaitSignal(() -> calls.get() == 1);
      assertEquals(0, signals.mqConfirmed.get());
      failed.completeExceptionally(new IllegalStateException("broker unavailable"));
      awaitSignal(() -> signals.mqFailed.get() == 1);
      tx.execute(st -> service.submit(request()));
      awaitSignal(() -> signals.mqTimedOut.get() == 1);
      late.complete(null);
      assertEquals(0, signals.mqConfirmed.get());
      assertTrue(signals.mqFailureSince.get() > 0);
    }
  }

  @Test
  void foreignDatasourceTransactionRejected() {
    TaskSubmissionService s =
        new TaskSubmissionService(repo, null, new com.api.decouper.observability.RuntimeSignals());
    org.springframework.jdbc.datasource.DriverManagerDataSource other =
        new org.springframework.jdbc.datasource.DriverManagerDataSource(
            ds.getUrl(), settings.getUsername(), settings.getPassword());
    TransactionTemplateOther.run(
        other, () -> assertThrows(IllegalStateException.class, () -> s.submit(request())));
  }

  static class TransactionTemplateOther {
    static void run(javax.sql.DataSource ds, Runnable r) {
      new org.springframework.transaction.support.TransactionTemplate(
              new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds))
          .execute(
              s -> {
                r.run();
                return null;
              });
    }
  }

  @Test
  void caughtSubmissionConflictStillMarksBusinessTransactionRollbackOnly() {
    TaskSubmissionService service =
        new TaskSubmissionService(repo, null, new com.api.decouper.observability.RuntimeSignals());
    tx.execute(st -> service.submit(request()));
    assertThrows(
        org.springframework.transaction.UnexpectedRollbackException.class,
        () ->
            tx.execute(
                st -> {
                  jdbc.update("INSERT INTO sample_order VALUES('conflict','NEW')");
                  try {
                    service.submit(new TaskRequest("PAY", 1, "different", "PAY:order1", "{}", 1));
                  } catch (IllegalArgumentException ignored) {
                  }
                  return null;
                }));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sample_order", Integer.class));
  }
}
